use crate::*;

/// 本地指纹仅用于复用该剪辑的个人字幕评价，远端按来源与版本隔离，不额外拉流。
pub(crate) fn review_key(path: Option<&Path>, fallback: u64) -> String {
    let sample = || -> Option<u64> {
        let path = path?;
        let mut file = std::fs::File::open(path).ok()?;
        let meta = file.metadata().ok()?;
        if !meta.is_file() || meta.len() < 131072 {
            return None;
        }
        let mut hash = DefaultHasher::new();
        meta.len().hash(&mut hash);
        let mut bytes = vec![0u8; 65536];
        for offset in [0, meta.len() / 2 - 32768, meta.len() - 65536] {
            file.seek(SeekFrom::Start(offset)).ok()?;
            file.read_exact(&mut bytes).ok()?;
            hash.write(&bytes);
        }
        Some(hash.finish())
    };
    match sample() {
        Some(value) => format!("file:{value:016x}"),
        None => format!("item:{fallback:016x}"),
    }
}

/// 同文件改名不丢评价，片长和文件大小相同而中段不同的剪辑不能互相影响。
#[test]
pub(crate) fn review_key_tracks_cuts() {
    let dir = tempfile::tempdir().unwrap();
    let first = dir.path().join("first.mkv");
    let renamed = dir.path().join("renamed.mkv");
    let mut bytes = vec![0u8; 400000];
    std::fs::write(&first, &bytes).unwrap();
    let original = review_key(Some(&first), 1);
    std::fs::rename(&first, &renamed).unwrap();
    assert_eq!(review_key(Some(&renamed), 2), original);
    bytes[200000] = 1;
    std::fs::write(&first, bytes).unwrap();
    assert_ne!(review_key(Some(&first), 1), original);
    assert_ne!(review_key(None, 1), review_key(None, 2));
}

/// 只读取已经打开的影片，前端不能传路径或获得采样内容。
#[tauri::command]
pub(crate) async fn subtitle_review_key(
    state: State<'_, Desktop>,
    generation: u64,
) -> Result<String> {
    let (path, fallback) = {
        let session = state.session.lock().map_err(|_| "storage")?;
        if generation != state.generation.load(Ordering::SeqCst) || session.media_key.is_empty() {
            return Err("cancelled".into());
        }
        let mut hash = DefaultHasher::new();
        session.owner.hash(&mut hash);
        session.media_key.hash(&mut hash);
        session
            .version
            .as_ref()
            .map(|item| &item.id)
            .hash(&mut hash);
        (session.local_file.clone(), hash.finish())
    };
    let key = tauri::async_runtime::spawn_blocking(move || review_key(path.as_deref(), fallback))
        .await
        .map_err(|_| "storage")?;
    if generation != state.generation.load(Ordering::SeqCst) {
        return Err("cancelled".into());
    }
    Ok(key)
}

/// 以当前会话绑定的影片与版本查询服务器，语言切换和换片均使延迟结果失效。
#[tauri::command]
pub(crate) async fn remote_subtitles(
    state: State<'_, Desktop>,
    generation: u64,
    language: String,
) -> Result<Vec<RemoteSubtitle>> {
    let (owner, key, version, revision) = {
        let mut session = state.session.lock().map_err(|_| "storage")?;
        if generation != state.generation.load(Ordering::SeqCst) {
            return Err("cancelled".into());
        }
        session.remote_revision += 1;
        session.remote.clear();
        (
            session.owner.clone().ok_or("missing")?,
            session.media_key.clone(),
            session.version.as_ref().ok_or("missing")?.id.clone(),
            session.remote_revision,
        )
    };
    let (source, secret) = state.catalog.get(&owner)?;
    let entries = source
        .remote_subtitles(&secret, &key, &version, &language)
        .await?;
    let mut session = state.session.lock().map_err(|_| "storage")?;
    if generation != state.generation.load(Ordering::SeqCst) || session.remote_revision != revision
    {
        return Err("cancelled".into());
    }
    session.remote.clone_from(&entries);
    Ok(entries)
}

/// 原名仅用于本机比较，不把影片详情、剧集标识或服务地址交给第三方。
#[tauri::command]
pub(crate) async fn original_title(state: State<'_, Desktop>, generation: u64) -> Result<String> {
    let (owner, key) = {
        let session = state.session.lock().map_err(|_| "storage")?;
        if generation != state.generation.load(Ordering::SeqCst) {
            return Err("cancelled".into());
        }
        (
            session.owner.clone().ok_or("missing")?,
            session.media_key.clone(),
        )
    };
    let (source, secret) = state.catalog.get(&owner)?;
    source.original_title(&secret, &key).await
}

/// 仅使后台匹配失效，不能覆盖已经挂载的手选字幕。
#[tauri::command]
pub(crate) fn cancel_auto_subtitle(state: State<'_, Desktop>, generation: u64) -> Result<()> {
    let mut session = state.session.lock().map_err(|_| "storage")?;
    if generation == state.generation.load(Ordering::SeqCst) {
        session.subtitle_choice.cancel_auto();
    }
    Ok(())
}

/// 公开字幕服务仅接收用户确认过的关键词，切片后丢弃旧候选。
#[tauri::command]
pub(crate) async fn public_subtitles(
    provider: PublicProvider,
    state: State<'_, Desktop>,
    generation: u64,
    query: String,
    episode: Option<(u16, u16)>,
    request: Option<String>,
) -> Result<(String, Vec<PublicSubtitle>, bool)> {
    let manual = provider == PublicProvider::Xunlei && request.is_some();
    let (revision, broken) = {
        let mut session = state.session.lock().map_err(|_| "storage")?;
        if generation != state.generation.load(Ordering::SeqCst) {
            return Err("cancelled".into());
        }
        let search = session.online.entry(provider).or_default();
        (search.begin(request), search.broken.clone())
    };
    let (title, mut entries) = tokio::time::timeout(
        Duration::from_secs(12),
        search_public(provider, &query, episode),
    )
    .await
    .map_err(|_| "network")??;
    entries.retain(|entry| !broken.contains(entry.content_key()));
    let waiting = if manual {
        state.catalog.inspection_batch(&entries)
    } else {
        Vec::new()
    };
    let mut session = state.session.lock().map_err(|_| "storage")?;
    let search = session.online.get_mut(&provider).ok_or("cancelled")?;
    if generation != state.generation.load(Ordering::SeqCst) || search.revision != revision {
        return Err("cancelled".into());
    }
    let (visible, pending) = search.publish(entries, waiting);
    Ok((title, visible, pending))
}

/// 仅返回服务配置状态，敏感值保存在系统凭据中。
#[tauri::command]
pub(crate) async fn subtitle_available(state: State<'_, Desktop>) -> Result<bool> {
    Ok(state.catalog.assrt_available())
}

/// 更新或移除当前账号的字幕服务密钥。
#[tauri::command]
pub(crate) async fn subtitle_configure(state: State<'_, Desktop>, token: String) -> Result<()> {
    state.catalog.configure_assrt(token.trim())
}

/// 在阻塞线程访问本地字幕库，绝不把目录或关键词转发给在线服务。
#[tauri::command]
pub(crate) async fn local_subtitles(
    directory: PathBuf,
    query: String,
    episode: Option<(u16, u16)>,
) -> Result<Vec<LocalSubtitle>> {
    tauri::async_runtime::spawn_blocking(move || search_folder(&directory, &query, episode))
        .await
        .map_err(|_| "storage")?
}

/// 查询字幕候选，不自动提交影片路径或服务器信息。
#[tauri::command]
pub(crate) async fn subtitle_search(
    state: State<'_, Desktop>,
    query: String,
) -> Result<Vec<Candidate>> {
    state.catalog.search_assrt(&query).await
}

/// 只将可用的文本字幕文件暴露给前端。
#[tauri::command]
pub(crate) async fn subtitle_files(
    state: State<'_, Desktop>,
    id: u64,
) -> Result<Vec<SubtitleFile>> {
    state.catalog.assrt_files(id).await
}

/// 预览和实际加载共用同一份候选校验和缓存，预览不参与选轨竞争。
pub(crate) async fn subtitle_file(
    state: &Desktop,
    id: u64,
    index: usize,
    name: &str,
    generation: u64,
    restore: bool,
    automatic: Option<bool>,
    provider: Option<String>,
    request: Option<&str>,
) -> Result<(u64, PathBuf, Option<u64>)> {
    let remote = provider.as_deref() == Some("remote");
    let public = match provider.as_deref() {
        Some("open") => Some(PublicProvider::Open),
        Some("xunlei") => Some(PublicProvider::Xunlei),
        Some("remote") | None => None,
        _ => return Err("invalid".into()),
    };
    let (choice, candidate, server) = {
        let mut session = state.session.lock().map_err(|_| "storage")?;
        if generation != state.generation.load(Ordering::SeqCst) {
            return Err("cancelled".into());
        }
        let candidate = if let Some(provider) = public
            && !restore
        {
            let search = session.online.get(&provider).ok_or("missing")?;
            if provider == PublicProvider::Xunlei && !search.matches(request) {
                return Err("cancelled".into());
            }
            Some((
                provider,
                search.revision,
                PublicSubtitle::download_candidates(&search.entries, id, name)?,
            ))
        } else {
            None
        };
        let server = if remote && !restore {
            let hit = session
                .remote
                .iter()
                .find(|item| item.id == id && item.name == name)
                .ok_or("missing")?;
            Some((session.owner.clone().ok_or("missing")?, hit.clone()))
        } else {
            None
        };
        let choice = automatic
            .map(|auto| session.subtitle_choice.begin(restore || auto))
            .transpose()?;
        (choice, candidate, server)
    };
    let mut applied_id = id;
    let file = match (server, candidate, public, restore) {
        (Some((owner, entry)), _, _, _) => state.catalog.download_remote(&owner, &entry).await?,
        (_, Some((provider, revision, entries)), _, _) => {
            let mut broken = HashSet::new();
            let result = state.catalog.download_public(&entries, &mut broken).await;
            if provider == PublicProvider::Xunlei {
                let mut session = state.session.lock().map_err(|_| "storage")?;
                let search = session.online.get_mut(&provider).ok_or("cancelled")?;
                if generation != state.generation.load(Ordering::SeqCst)
                    || search.revision != revision
                {
                    return Err("cancelled".into());
                }
                search.reject(broken);
            }
            let (file, actual_id) = result?;
            applied_id = actual_id;
            file
        }
        (_, _, None, true) if remote => state.catalog.cached_remote(id, name)?,
        (_, _, Some(provider), true) => state.catalog.cached_public(provider, id, name)?,
        (_, _, None, true) => state.catalog.cached_assrt(id, index, name)?,
        (_, _, None, false) => state.catalog.download_assrt(id, index, name).await?,
        _ => return Err("invalid".into()),
    };
    Ok((applied_id, file, choice))
}

/// 解析操作不占用会话锁，返回前丢弃上一集的结果。
pub(crate) async fn read_dialogue(
    state: &Desktop,
    generation: u64,
    file: PathBuf,
    language: String,
) -> Result<Vec<Cue>> {
    let result = tauri::async_runtime::spawn_blocking(move || transcript(&file, &language))
        .await
        .map_err(|_| "storage")?;
    if generation != state.generation.load(Ordering::SeqCst) {
        return Err("cancelled".into());
    }
    result
}

/// 只允许按当前会话的轨道编号读取已挂载的文本字幕。
#[tauri::command]
pub(crate) async fn subtitle_dialogue(
    state: State<'_, Desktop>,
    generation: u64,
    track: i32,
    language: String,
) -> Result<Vec<Cue>> {
    let file = {
        let session = state.session.lock().map_err(|_| "storage")?;
        if generation != state.generation.load(Ordering::SeqCst) {
            return Err("cancelled".into());
        }
        session.dialogue_path(track)?
    };
    read_dialogue(&state, generation, file, language).await
}

/// 仅在用户明确选择预览时下载候选，不挂载、不改变当前选轨或偏好。
#[tauri::command]
pub(crate) async fn subtitle_preview(
    state: State<'_, Desktop>,
    generation: u64,
    id: u64,
    index: usize,
    name: String,
    provider: Option<String>,
    language: String,
    request: Option<String>,
) -> Result<(u64, Vec<Cue>)> {
    let (actual, file, _) = subtitle_file(
        &state,
        id,
        index,
        &name,
        generation,
        false,
        None,
        provider,
        request.as_deref(),
    )
    .await?;
    Ok((
        actual,
        read_dialogue(&state, generation, file, language).await?,
    ))
}

/// 下载期间发生切片则只保留缓存，绝不将旧字幕挂到新影片。
#[tauri::command]
pub(crate) async fn subtitle_apply(
    state: State<'_, Desktop>,
    id: u64,
    index: usize,
    name: String,
    generation: u64,
    cached_only: Option<bool>,
    automatic: Option<bool>,
    provider: Option<String>,
    request: Option<String>,
) -> Result<(u64, i32)> {
    let (applied_id, file, choice) = subtitle_file(
        &state,
        id,
        index,
        &name,
        generation,
        cached_only == Some(true),
        Some(automatic.unwrap_or_default()),
        provider,
        request.as_deref(),
    )
    .await?;
    let mut session = state.session.lock().map_err(|_| "storage")?;
    if generation != state.generation.load(Ordering::SeqCst)
        || !session.subtitle_choice.current(choice.ok_or("cancelled")?)
        || request.as_deref().is_some_and(|request| {
            !session
                .online
                .get(&PublicProvider::Xunlei)
                .is_some_and(|search| search.matches(Some(request)))
        })
    {
        return Err("cancelled".into());
    }
    let track = session.select_file(&file, &name)?;
    Ok((applied_id, track))
}
