use crate::*;

/// 只列出已经自选图片的作品，不暴露本机路径。
#[tauri::command]
pub(crate) async fn custom_art_keys(
    state: State<'_, Desktop>,
) -> Result<Vec<(String, String, bool)>> {
    let catalog = Arc::clone(&state.catalog);
    tauri::async_runtime::spawn_blocking(move || catalog.custom_art_keys())
        .await
        .map_err(|_| "storage")?
}

/// 生产环境只允许通过原生选择器指定图片，不接收前端传来的路径。
pub(crate) fn pick_picture(window: &tauri::WebviewWindow) -> Result<Option<PathBuf>> {
    #[cfg(debug_assertions)]
    if std::env::var_os("WAVEFLOW_E2E").is_some() {
        return Ok(std::env::var_os("WAVEFLOW_E2E_ARTWORK").map(PathBuf::from));
    }
    window
        .dialog()
        .file()
        .set_parent(window)
        .add_filter("JPEG / PNG / WebP", &["jpg", "jpeg", "png", "webp"])
        .blocking_pick_file()
        .map(|file| file.into_path().map_err(|_| "invalid".into()))
        .transpose()
}

/// 取消选择不影响旧图；撤销只移除引用。
#[tauri::command]
pub(crate) async fn change_art(
    window: tauri::WebviewWindow,
    state: State<'_, Desktop>,
    id: String,
    key: String,
    wide: bool,
    reset: bool,
) -> Result<bool> {
    let catalog = Arc::clone(&state.catalog);
    tauri::async_runtime::spawn_blocking(move || {
        let path = if reset {
            None
        } else {
            let Some(path) = pick_picture(&window)? else {
                return Ok(false);
            };
            Some(path)
        };
        catalog.set_custom_art(&id, &key, wide, path.as_deref())?;
        Ok(true)
    })
    .await
    .map_err(|_| "storage")?
}

/// 已绑定的作品直接从本机读图，不触发服务器登录或下载。
#[tauri::command]
pub(crate) async fn custom_art(
    state: State<'_, Desktop>,
    id: String,
    key: String,
    wide: bool,
) -> Result<tauri::ipc::Response> {
    let catalog = Arc::clone(&state.catalog);
    let bytes = tauri::async_runtime::spawn_blocking(move || catalog.custom_art(&id, &key, wide))
        .await
        .map_err(|_| "storage")??;
    Ok(tauri::ipc::Response::new(bytes))
}

/// 以二进制响应提供图片，避免编码为大型 JSON 或在 WebView 拼接令牌。
#[tauri::command]
pub(crate) async fn artwork(
    state: State<'_, Desktop>,
    id: String,
    key: String,
    wide: bool,
    tag: String,
    cached_only: Option<bool>,
) -> Result<tauri::ipc::Response> {
    let (source, secret) = state.catalog.get(&id)?;
    if matches!(source.kind, Kind::Local | Kind::Dav)
        && (tag.starts_with("tmdb:") || tag.starts_with("bgm:"))
    {
        return Ok(tauri::ipc::Response::new(
            state.catalog.metadata_image(&id, &tag, wide).await?,
        ));
    }
    if source.kind == Kind::Local {
        let bytes =
            tauri::async_runtime::spawn_blocking(move || read_art(&source.endpoint, &key, &tag))
                .await
                .map_err(|_| "storage")??;
        return Ok(tauri::ipc::Response::new(bytes));
    }
    let catalog = Arc::clone(&state.catalog);
    let lookup = (id.clone(), key.clone(), tag.clone());
    let cached = tauri::async_runtime::spawn_blocking(move || {
        catalog.cached_artwork(&lookup.0, &lookup.1, wide, &lookup.2)
    })
    .await;
    if let Ok(Ok(Some(bytes))) = cached {
        return Ok(tauri::ipc::Response::new(bytes));
    }
    if cached_only == Some(true) {
        return Err("missing".into());
    }
    let bytes = source.artwork(&secret, &key, wide, &tag).await?;
    static WRITES: tokio::sync::Semaphore = tokio::sync::Semaphore::const_new(8);
    if bytes.len() > waveflow_core::search::MAX_CACHED_ARTWORK_BYTES || tag.is_empty() {
        return Ok(tauri::ipc::Response::new(bytes));
    }
    let permit = WRITES.acquire().await.map_err(|_| "cancelled")?;
    let catalog = Arc::clone(&state.catalog);
    let image = bytes.clone();
    tauri::async_runtime::spawn_blocking(move || {
        let _ = catalog.remember_artwork(&id, &key, wide, &tag, &image);
        drop(permit);
    });
    Ok(tauri::ipc::Response::new(bytes))
}

/// 返回当前作品的艺术字标题，按字标版本缓存并复用最近一次成功结果。
#[tauri::command]
pub(crate) async fn title_logo(
    state: State<'_, Desktop>,
    id: String,
    key: String,
    cached_only: Option<bool>,
) -> Result<tauri::ipc::Response> {
    let cache = (id.clone(), key.clone());
    let catalog = Arc::clone(&state.catalog);
    let lookup = cache.clone();
    let saved =
        tauri::async_runtime::spawn_blocking(move || catalog.cached_logo(&lookup.0, &lookup.1))
            .await
            .map_err(|_| "storage")?
            .ok()
            .flatten();
    if cached_only == Some(true) {
        return match saved {
            Some(bytes) => Ok(tauri::ipc::Response::new(bytes)),
            None => Err("missing".into()),
        };
    }
    let (source, secret) = state.catalog.get(&id)?;
    if !source.kind.is_media_server() {
        return Err("missing".into());
    }
    let known = state
        .logos
        .lock()
        .map_err(|_| "storage")?
        .get(&cache)
        .cloned();
    let entry = match known {
        Some(entry) => entry,
        None => match source.logo_tag(&secret, &key).await {
            Ok(entry) => {
                if let Ok(mut logos) = state.logos.lock() {
                    logos.insert(cache.clone(), entry.clone());
                }
                entry
            }
            Err(error) => {
                return match saved {
                    Some(bytes) => Ok(tauri::ipc::Response::new(bytes)),
                    None => Err(error),
                };
            }
        },
    };
    let Some(logo) = entry else {
        return Err("missing".into());
    };
    let tag = format!("logo:{}", logo.tag);
    let cached = {
        let catalog = Arc::clone(&state.catalog);
        let lookup = (id.clone(), key.clone(), tag.clone());
        tauri::async_runtime::spawn_blocking(move || {
            catalog.cached_artwork(&lookup.0, &lookup.1, false, &lookup.2)
        })
        .await
    };
    if let Ok(Ok(Some(bytes))) = cached {
        return Ok(tauri::ipc::Response::new(bytes));
    }
    let bytes = source.logo(&secret, &key, &logo).await?;
    static LOGO_WRITES: tokio::sync::Semaphore = tokio::sync::Semaphore::const_new(4);
    if bytes.len() <= waveflow_core::search::MAX_CACHED_ARTWORK_BYTES {
        let permit = LOGO_WRITES.acquire().await.map_err(|_| "cancelled")?;
        let catalog = Arc::clone(&state.catalog);
        let image = bytes.clone();
        let store = (id.clone(), key.clone(), tag);
        tauri::async_runtime::spawn_blocking(move || {
            let _ = catalog.remember_artwork(&store.0, &store.1, false, &store.2, &image);
            drop(permit);
        });
    }
    Ok(tauri::ipc::Response::new(bytes))
}

/// 查询某个本地目录的授权状态；远端片库不重复刮削。
#[tauri::command]
pub(crate) async fn metadata_status(
    state: State<'_, Desktop>,
    id: String,
) -> Result<Option<&'static str>> {
    if !matches!(state.catalog.get(&id)?.0.kind, Kind::Local | Kind::Dav) {
        return Ok(None);
    }
    Ok(state.catalog.metadata_provider(&id))
}

/// 修改本机识别词时取消原刮削队列，新资料按修正后的片名匹配。
#[tauri::command]
pub(crate) async fn correct_title(
    state: State<'_, Desktop>,
    id: String,
    key: String,
    title: Option<String>,
    year: Option<u16>,
) -> Result<()> {
    state.scraping.fetch_add(1, Ordering::SeqCst);
    state
        .catalog
        .correct_title(&id, &key, title.as_deref(), year)
}

/// 授权限定到来源，空值撤销后续访问。
#[tauri::command]
pub(crate) async fn metadata_configure(
    state: State<'_, Desktop>,
    id: String,
    token: String,
    provider: Option<String>,
) -> Result<()> {
    state.scraping.fetch_add(1, Ordering::SeqCst);
    if !matches!(state.catalog.get(&id)?.0.kind, Kind::Local | Kind::Dav) {
        return Err("invalid".into());
    }
    match provider.as_deref() {
        Some("bangumi") if token.is_empty() => state.catalog.enable_bangumi(&id),
        Some("tmdb") | None => state.catalog.configure_metadata(&id, token.trim()),
        _ => Err("invalid".into()),
    }
}

/// 切换浏览上下文时中止刮削任务，已写入的缓存仍然有效。
#[tauri::command]
pub(crate) fn metadata_cancel(state: State<Desktop>) {
    state.scraping.fetch_add(1, Ordering::SeqCst);
}

/// 每次授权任务只读取一次片库，增量汇报计数，不向页面发送查询词。
#[tauri::command]
pub(crate) async fn metadata_refresh(
    state: State<'_, Desktop>,
    id: String,
    language: String,
    progress: tauri::ipc::Channel<(usize, usize, usize)>,
) -> Result<usize> {
    let revision = state.scraping.fetch_add(1, Ordering::SeqCst) + 1;
    state
        .catalog
        .scrape(
            &id,
            &language,
            || state.scraping.load(Ordering::SeqCst) == revision,
            |done, total, matched| progress.send((done, total, matched)).is_ok(),
        )
        .await
}

#[derive(Deserialize)]
#[serde(rename_all = "lowercase")]
pub(crate) enum CacheKind {
    Artwork,
    Subtitles,
}

/// 限定缓存类别，不接受前端路径；磁盘统计和清理都不占用界面线程。
#[tauri::command]
pub(crate) async fn cache_bytes(
    state: State<'_, Desktop>,
    kind: CacheKind,
    clear: bool,
) -> Result<u64> {
    let catalog = Arc::clone(&state.catalog);
    tauri::async_runtime::spawn_blocking(move || match kind {
        CacheKind::Artwork => catalog.artwork_cache_bytes(clear),
        CacheKind::Subtitles => catalog.subtitle_cache_bytes(clear),
    })
    .await
    .map_err(|_| "storage")?
}

/// 索引读取只使用本地数据库，不因共享目录暂时离线而阻塞。
#[tauri::command]
pub(crate) async fn indexed(state: State<'_, Desktop>, id: String) -> Result<Vec<Indexed>> {
    let catalog = Arc::clone(&state.catalog);
    tauri::async_runtime::spawn_blocking(move || catalog.cached(&id))
        .await
        .map_err(|_| "storage")?
}

/// 取消本地或 WebDAV 扫描，保留上次完整目录。
#[tauri::command]
pub(crate) fn scan_cancel(state: State<Desktop>) {
    state.advance_scan();
}

/// 远端按目录读取并在播放或切源时取消。
#[tauri::command]
pub(crate) async fn scan_dav(
    state: State<'_, Desktop>,
    id: String,
    progress: tauri::ipc::Channel<(usize, usize)>,
    silent: Option<bool>,
) -> Result<Listing> {
    let revision = state.advance_scan();
    let mut cancelled = state.scanning.subscribe();
    if *cancelled.borrow() != revision {
        return Err("cancelled".into());
    }
    tokio::select! {
        biased;
        _ = cancelled.changed() => Err("cancelled".into()),
        result = state.catalog.scan_dav(
            &id,
            || *state.scanning.borrow() == revision,
            |folders, videos| silent == Some(true) || progress.send((folders, videos)).is_ok(),
        ) => result,
    }
}

/// 文件系统遍历使用单独阻塞线程，不阻塞界面。
#[tauri::command]
pub(crate) async fn scan(state: State<'_, Desktop>, id: String) -> Result<Listing> {
    let revision = state.advance_scan();
    let scanning = state.scanning.subscribe();
    let catalog = Arc::clone(&state.catalog);
    tauri::async_runtime::spawn_blocking(move || {
        catalog.scan_while(&id, || *scanning.borrow() == revision)
    })
    .await
    .map_err(|_| "storage")?
}
