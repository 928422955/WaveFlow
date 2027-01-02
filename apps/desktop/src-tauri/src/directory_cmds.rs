use crate::*;

#[tauri::command]
pub(crate) async fn inspect_season_folder(
    state: State<'_, Desktop>,
    id: String,
    key: String,
) -> Result<Vec<Item>> {
    let (source, secret) = state.catalog.get(&id)?;
    source.inspect_season_folder(&secret, &key).await
}

#[tauri::command]
pub(crate) async fn library_picks(
    state: State<'_, Desktop>,
    filter: serde_json::Value,
    offset: u32,
    overlay: Option<Vec<serde_json::Value>>,
) -> Result<Vec<serde_json::Value>> {
    let catalog = state.catalog.clone();
    tauri::async_runtime::spawn_blocking(move || {
        catalog.picks(filter, offset, overlay.unwrap_or_default())
    })
    .await
    .map_err(|_| "storage")?
}

/// 批量检查仅访问季目录；限制并发、拦截窗口重载时的重复请求并响应取消。
#[tauri::command]
pub(crate) async fn browse(
    state: State<'_, Desktop>,
    id: String,
    key: String,
    batch: Option<u64>,
    request: Option<String>,
) -> Result<tauri::ipc::Response> {
    browse_directory(state, id, key, batch, request, None).await
}

/// 只给未建库的前台目录开通预览通道，历史和后台调用维持原参数。
#[tauri::command]
pub(crate) async fn browse_first(
    state: State<'_, Desktop>,
    id: String,
    key: String,
    request: String,
    preview: tauri::ipc::Channel<Vec<Item>>,
) -> Result<tauri::ipc::Response> {
    browse_directory(state, id, key, None, Some(request), Some(preview)).await
}

/// 普通浏览和预览共享取消、分页与完整目录写入逻辑。
pub(crate) async fn browse_directory(
    state: State<'_, Desktop>,
    id: String,
    key: String,
    batch: Option<u64>,
    request: Option<String>,
    preview: Option<tauri::ipc::Channel<Vec<Item>>>,
) -> Result<tauri::ipc::Response> {
    let (source, secret) = state.catalog.get(&id)?;
    let windowed = request.is_some() && key.starts_with("folder:") && source.kind.is_media_server();
    let items = if let Some(batch) = batch {
        let mut check = state.season_batch.subscribe();
        if !source.kind.is_media_server() || !key.starts_with("season:") {
            return Err("invalid".into());
        }
        let request = (batch, key.clone());
        {
            let mut active = state.season_requests.lock().map_err(|_| "storage")?;
            if batch == 0 || *check.borrow() != batch {
                return Err("cancelled".into());
            }
            active.retain(|(revision, _)| *revision == batch);
            if active.len() >= 2 || !active.insert(request.clone()) {
                return Err("cancelled".into());
            }
        }
        let result = tokio::select! {
            biased;
            _ = check.changed() => Err("cancelled".into()),
            result = source.browse(&secret, &key) => result,
        };
        state
            .season_requests
            .lock()
            .map_err(|_| "storage")?
            .remove(&request);
        result?
    } else {
        state.advance_scan();
        state
            .directory_requests
            .run(Some((id.clone(), key.clone())), request, async {
                if windowed && let Some(channel) = preview {
                    return source
                        .preview_folder(&secret, &key, |entries| {
                            let _ = channel.send(entries.to_vec());
                        })
                        .await;
                }
                source.browse(&secret, &key).await
            })
            .await?
    };
    let items = Arc::new(items);
    if windowed {
        let encoded = if items.len() < 10_000 {
            Some(directory::encode(items.clone()).await?)
        } else {
            None
        };
        if encoded
            .as_ref()
            .is_none_or(|data| data.len() > 8 * 1024 * 1024)
        {
            let catalog = state.catalog.clone();
            let guard = state.directory_updates.clone().lock_owned().await;
            return tauri::async_runtime::spawn_blocking(move || {
                let _guard = guard;
                catalog.remember_directory(&id, &key, &items)?;
                let page = catalog.directory_page(&id, &key, &DirectoryQuery::default())?;
                let Some(page) = page else {
                    return encoded
                        .map(tauri::ipc::Response::new)
                        .ok_or_else(|| "storage".into());
                };
                let mut progress = items
                    .iter()
                    .filter_map(|item| {
                        let remote = item.feature.as_ref()?.remote.as_ref()?;
                        (remote.finished || remote.position >= 5)
                            .then_some((remote.updated.as_deref(), item))
                    })
                    .collect::<Vec<_>>();
                progress.sort_unstable_by(|left, right| right.0.cmp(&left.0));
                let progress = progress
                    .into_iter()
                    .take(200)
                    .map(|(_, item)| item)
                    .collect();
                let data = serde_json::to_string(&directory::LivePage { page, progress })
                    .map_err(|_| "storage")?;
                Ok(tauri::ipc::Response::new(data))
            })
            .await
            .map_err(|_| "storage")?;
        }
        cache_directory(&state, id, key, &items, batch).await?;
        return Ok(tauri::ipc::Response::new(encoded.ok_or("storage")?));
    }
    cache_directory(&state, id, key, &items, batch).await?;
    Ok(tauri::ipc::Response::new(directory::encode(items).await?))
}

/// 首次接入与日常刷新使用同一写入队列，离线快照读取仍等待已提交的写入。
pub(crate) async fn cache_directory(
    state: &Desktop,
    id: String,
    key: String,
    items: &Arc<Vec<Item>>,
    batch: Option<u64>,
) -> Result<()> {
    let catalog = Arc::clone(&state.catalog);
    let update = state.directory_updates.clone().lock_owned().await;
    if batch.is_some_and(|batch| *state.season_batch.borrow() != batch) {
        return Err("cancelled".into());
    }
    let directory = Arc::clone(items);
    tauri::async_runtime::spawn_blocking(move || {
        let _ = catalog.remember_directory(&id, &key, &directory);
        drop(update);
    });
    Ok(())
}

/// 在网络异常时单独读取最近一次成功的目录，绝不把离线记录当成实时进度。
#[tauri::command]
pub(crate) async fn directory_snapshot(
    state: State<'_, Desktop>,
    id: String,
    key: String,
) -> Result<Option<directory::Snapshot>> {
    let catalog = Arc::clone(&state.catalog);
    let guard = state.directory_updates.clone().lock_owned().await;
    tauri::async_runtime::spawn_blocking(move || {
        let _guard = guard;
        if let Some(items) = catalog.directory_snapshot(&id, &key)? {
            return Ok(Some(directory::Snapshot::Items(items)));
        }
        Ok(catalog
            .directory_page(&id, &key, &DirectoryQuery::default())?
            .map(directory::Snapshot::Page))
    })
    .await
    .map_err(|_| "storage")?
}

/// 只读已提交的目录版本，不等待后台网络和其他来源的索引写入。
#[tauri::command]
pub(crate) async fn directory_page(
    state: State<'_, Desktop>,
    id: String,
    key: String,
    query: DirectoryQuery,
) -> Result<Option<DirectoryPage>> {
    let catalog = state.catalog.clone();
    tauri::async_runtime::spawn_blocking(move || catalog.directory_page(&id, &key, &query))
        .await
        .map_err(|_| "storage")?
}

/// 限制可见海报的补充请求，不触发目录刷新、历史写入或自动刮削。
#[tauri::command]
pub(crate) async fn series_depth(state: State<'_, Desktop>, id: String, key: String) -> Result<u8> {
    static REQUESTS: tokio::sync::Semaphore = tokio::sync::Semaphore::const_new(2);
    let _permit = REQUESTS.acquire().await.map_err(|_| "cancelled")?;
    let (source, secret) = state.catalog.get(&id)?;
    source.series_depth(&secret, &key).await
}

/// 影片详情独立加载；远端暂时不可用不影响原片解析与本地断点。
#[tauri::command]
pub(crate) async fn item_details(
    state: State<'_, Desktop>,
    id: String,
    key: String,
    request: Option<String>,
) -> Result<(Feature, Vec<Version>)> {
    let (source, secret) = state.catalog.get(&id)?;
    let details = state
        .directory_requests
        .run(None, request, source.item_details(&secret, &key))
        .await?;
    let (feature, versions) = details.clone();
    let catalog = state.catalog.clone();
    tauri::async_runtime::spawn_blocking(move || {
        let _ = catalog.index_details(&id, &key, &feature, &versions);
    });
    Ok(details)
}

/// 只释放当前详情页的读取任务，不影响其他来源的目录和进度读取。
#[tauri::command]
pub(crate) fn cancel_detail(state: State<'_, Desktop>, request: String) -> Result<()> {
    state.directory_requests.finish(None, &request)
}

/// 片库按来源拉取账户进度，不创建播放会话，也不改写本机断点。
#[tauri::command]
pub(crate) async fn shelf_progress(
    state: State<'_, Desktop>,
    id: String,
    keys: Vec<String>,
) -> Result<Vec<Item>> {
    let (signal, cancelled) = oneshot::channel();
    *state.shelf_query.lock().map_err(|_| "storage")? = Some(signal);
    let (source, secret) = state.catalog.get(&id)?;
    tokio::select! {
        biased;
        _ = cancelled => Err("cancelled".into()),
        result = source.shelf_progress(&secret, &keys) => result,
    }
}

/// 只读取指定来源和版本的本机断点及更新时间。
#[tauri::command]
pub(crate) async fn saved_progress(
    state: State<'_, Desktop>,
    id: String,
    key: String,
    version: Option<String>,
) -> Result<Option<SavedTitle>> {
    state.catalog.saved_progress(&id, &key, version.as_deref())
}

/// 阻塞线程生成 UTF-8 数组 [片库、等待毫秒、读取毫秒]，避免主线程再次序列化整座片库。
#[tauri::command]
pub(crate) async fn movie_library(
    state: State<'_, Desktop>,
    shared: Option<bool>,
) -> Result<tauri::ipc::Response> {
    let start = Instant::now();
    let catalog = Arc::clone(&state.catalog);
    let _ready = state.directory_updates.lock().await;
    let read = Instant::now();
    tauri::async_runtime::spawn_blocking(move || {
        let mut data = vec![b'['];
        if shared == Some(true) {
            catalog.write_shared_library(&mut data)?;
        } else {
            catalog.write_movie_library(&mut data)?;
        }
        let wait_ms = read.duration_since(start).as_millis();
        let index_ms = read.elapsed().as_millis();
        data.extend_from_slice(format!(",{wait_ms},{index_ms}]").as_bytes());
        Ok(tauri::ipc::Response::new(data))
    })
    .await
    .map_err(|_| "storage")?
}

/// 搜索只运行在本机阻塞线程，不发送检索词到 NAS 或刮削服务。
#[tauri::command]
pub(crate) async fn search_titles(state: State<'_, Desktop>, term: String) -> Result<Vec<Hit>> {
    let catalog = Arc::clone(&state.catalog);
    let _ready = state.directory_updates.lock().await;
    tauri::async_runtime::spawn_blocking(move || catalog.search_titles(&term))
        .await
        .map_err(|_| "storage")?
}
