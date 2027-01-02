use crate::*;

/// 首次进入片库时在隐藏的子窗口预热渲染器，不读取媒体，也不改变当前播放代次。
#[tauri::command]
pub(crate) async fn prepare_player(state: State<'_, Desktop>) -> Result<()> {
    state.ensure_player(None).await.map(|_| ())
}

/// 仅在原生时钟确认本集结束后，允许当前连播队列发起一次有限预读。
#[tauri::command]
pub(crate) fn prime_next(state: State<'_, Desktop>, generation: u64, key: String) -> Result<()> {
    let mut session = state.session.lock().map_err(|_| "storage")?;
    if state.generation.load(Ordering::SeqCst) != generation
        || !session
            .player
            .as_mut()
            .is_some_and(|player| player.snapshot().ended)
    {
        return Err("cancelled".into());
    }
    let trigger = session
        .next
        .as_mut()
        .filter(|entry| entry.key == key && entry.started.elapsed() < Duration::from_secs(60))
        .and_then(|entry| entry.trigger.take())
        .ok_or("cancelled")?;
    trigger.send(()).map_err(|_| "cancelled".into())
}

/// 先交付播放信息，只有明确开启且进入连播倒计时才预读首段，不延迟手动切集。
#[tauri::command]
pub(crate) fn prefetch_next(
    state: State<'_, Desktop>,
    generation: u64,
    key: Option<String>,
    version: Option<String>,
    preload: Option<bool>,
) -> Result<()> {
    let (mut sender, result) = oneshot::channel();
    let (trigger, start) = oneshot::channel();
    let (mut deliver, opening) = oneshot::channel();
    let preload = preload.unwrap_or(false);
    let (owner, key) = {
        let mut session = state.session.lock().map_err(|_| "storage")?;
        if state.generation.load(Ordering::SeqCst) != generation {
            return Err("cancelled".into());
        }
        session.next = None;
        let Some(key) = key else {
            return Ok(());
        };
        if !key.starts_with("video:") || key == session.media_key {
            return Err("invalid".into());
        }
        let owner = session.owner.clone().ok_or("missing")?;
        session.next = Some(NextMedia {
            key: key.clone(),
            version: version.clone(),
            started: Instant::now(),
            result,
            trigger: preload.then_some(trigger),
            opening,
        });
        (owner, key)
    };
    let catalog = Arc::clone(&state.catalog);
    tauri::async_runtime::spawn(async move {
        let (source, secret) = catalog.get(&owner)?;
        if !matches!(source.kind, Kind::Fn | Kind::Emby | Kind::Jellyfin) {
            return Err("invalid".into());
        }
        let target = tokio::select! {
            biased;
            _ = sender.closed() => Err("cancelled".into()),
            _ = tokio::time::sleep(Duration::from_secs(4)) => Err("network".into()),
            target = source.resolve(&secret, &key, version.as_deref()) => target,
        }?;
        let request = match &target {
            Target::Network(request, _, _) if preload => request.try_clone(),
            _ => None,
        };
        sender.send(target).map_err(|_| "cancelled")?;
        if let Some(request) = request {
            tokio::select! {
                biased;
                _ = deliver.closed() => return Ok(()),
                _ = tokio::time::sleep(Duration::from_secs(60)) => return Ok(()),
                result = start => result.map_err(|_| "cancelled")?,
            }
            tokio::select! {
                biased;
                _ = deliver.closed() => return Ok(()),
                bytes = Opening::read(request) => {
                    if let Some(bytes) = bytes {
                        let _ = deliver.send(bytes);
                    }
                }
            }
        }
        Ok::<(), String>(())
    });
    Ok(())
}

/// 解析文件或受控的网络流，丢弃被之后的选片、停止操作取代的请求。
#[tauri::command]
pub(crate) async fn play(
    state: State<'_, Desktop>,
    id: Option<String>,
    key: String,
    version: Option<String>,
    hold: Option<bool>,
    prepared_for: Option<(u64, Quality)>,
    quality_from: Option<u64>,
    buffer_mib: Option<u16>,
    before_play_ms: Option<u64>,
    view_ms: Option<u64>,
    presentation: Option<Presentation>,
    sharpen: Option<u8>,
) -> Result<(u64, Vec<Version>, bool, bool)> {
    let started = Instant::now();
    state.cancel_shelf();
    state.advance_scan();
    state.scraping.fetch_add(1, Ordering::SeqCst);
    let waiting = Instant::now();
    let session_wait_ms;
    let (current, transcode, next, opening, timelines) = {
        let mut session = state.session.lock().map_err(|_| "storage")?;
        session_wait_ms = waiting.elapsed().as_millis() as u64;
        let switching = prepared_for
            .as_ref()
            .map(|(previous, _)| *previous)
            .or(quality_from);
        if let Some(previous) = switching {
            if previous != state.generation.load(Ordering::SeqCst)
                || session.owner != id
                || session.media_key != key
                || version.is_none()
                || session.version.as_ref().map(|entry| &entry.id) != version.as_ref()
            {
                return Err("cancelled".into());
            }
        }
        let prepared = if let Some((_, quality)) = prepared_for {
            if !session
                .prepared_transcode
                .as_ref()
                .is_some_and(|(stream, _)| stream.matches(&quality))
            {
                return Err("cancelled".into());
            }
            session.prepared_transcode.take()
        } else {
            None
        };
        state.openings.fetch_add(1, Ordering::SeqCst);
        let current = state.generation.fetch_add(1, Ordering::SeqCst) + 1;
        let next = session
            .next
            .take()
            .filter(|entry| {
                session.owner == id
                    && entry.key == key
                    && entry.version == version
                    && entry.started.elapsed() < Duration::from_secs(60)
            })
            .map(|mut entry| (entry.result.try_recv().ok(), entry.opening.try_recv().ok()))
            .unwrap_or_default();
        let timelines = if switching.is_some() {
            session.take_timelines()
        } else {
            Vec::new()
        };
        session.stop()?;
        match prepared {
            Some((stream, target)) => (current, Some(stream), Some(target), None, timelines),
            None => (current, None, next.0, next.1, timelines),
        }
    };
    let prefetched = next.is_some();
    let resolving = Instant::now();
    let target = match (&id, next) {
        (_, Some(target)) => target,
        (Some(source_id), None) => {
            let (source, secret) = state.catalog.get(source_id)?;
            source.resolve(&secret, &key, version.as_deref()).await?
        }
        (None, None) => {
            let path = Path::new(&key);
            if !path.is_absolute() || !(media(path) || disc::candidate(path)) {
                return Err("missing".into());
            }
            Target::File(key.clone())
        }
    };
    let resolve_ms = resolving.elapsed().as_millis() as u64;
    let (path, relay, sidecars, versions, pending_bitmap) = match target {
        Target::File(path) if disc::candidate(Path::new(&path)) => {
            let selected = version.clone();
            let location = tokio::task::spawn_blocking(move || {
                disc::location(Path::new(&path), selected.as_deref())
            })
            .await
            .map_err(|_| "playback")??;
            (location, None, Vec::new(), Vec::new(), Vec::new())
        }
        Target::File(path) => {
            let movie = PathBuf::from(&path);
            if !movie.is_file() {
                return Err("missing".into());
            }
            let pending = tokio::task::spawn_blocking(move || pgs::siblings(&movie))
                .await
                .unwrap_or_default();
            (path, None, Vec::new(), Vec::new(), pending)
        }
        Target::Network(request, sidecars, versions) => {
            if key.starts_with("video:")
                && let Some(requested) = &version
                && !versions
                    .iter()
                    .any(|entry| entry.active && &entry.id == requested)
            {
                return Err("versionUnavailable".into());
            }
            if let Some(stream) = &transcode {
                (stream.address.clone(), None, sidecars, versions, Vec::new())
            } else {
                let relay = if prefetched {
                    Relay::with_opening(*request, opening).await?
                } else {
                    Relay::start(*request).await?
                };
                (
                    relay.address.clone(),
                    Some(relay),
                    sidecars,
                    versions,
                    Vec::new(),
                )
            }
        }
    };
    let engine_started = Instant::now();
    let engine_reused = state.ensure_player(Some(current)).await?;
    let engine_ms = engine_started.elapsed().as_millis() as u64;
    let active_shaders = state.shaders.lock().map_err(|_| "storage")?.active();
    let mut session = state.session.lock().map_err(|_| "storage")?;
    if state.generation.load(Ordering::SeqCst) != current {
        return Err("cancelled".into());
    }
    let before_play_ms = before_play_ms.unwrap_or_default().min(60000);
    let timing = Startup {
        session_wait_ms,
        before_play_ms,
        view_ms: view_ms.unwrap_or_default().min(before_play_ms),
        resolve_ms,
        engine_reused,
        engine_ms,
        ..Default::default()
    };
    let player = session.player.as_mut().ok_or("engineInit")?;
    let network = relay.is_some() || transcode.is_some();
    let rate = versions
        .iter()
        .find(|entry| entry.active)
        .and_then(|entry| entry.bitrate)
        .filter(|_| transcode.is_none());
    let mut buffer = buffering::PlaybackBuffer::new(
        started,
        timing,
        network.then_some(buffer_mib.unwrap_or_default()),
        rate,
    );
    buffer.configure(player)?;
    player.configure_video(presentation.unwrap_or_default())?;
    player.configure_shaders(sharpen.unwrap_or_default(), active_shaders.clone());
    player.open_with_pause(&path, hold.unwrap_or_default())?;
    session.active_shaders = active_shaders;
    buffer.dispatched();
    session.buffer = Some(buffer);
    session.pending_bitmap = pending_bitmap;
    session.relay = relay;
    let transcoding = transcode.is_some();
    session.transcode = transcode;
    if let Some(owner) = &id {
        session.tracker = state.reports.track(owner, &key, &versions, transcoding);
    }
    session.owner = id;
    let disc = path.starts_with("bluray://");
    session.local_file = (!network && !disc && waveflow_core::is_local_disk_path(Path::new(&path)))
        .then(|| PathBuf::from(&path));
    session.version = versions.iter().find(|entry| entry.active).cloned();
    if session.version.as_ref().map(|entry| &entry.id) == version.as_ref() {
        session.pending_timelines = timelines;
    }
    session.preview = preview::Reader::new(path);
    session.media_key = key;
    session.sidecars = sidecars;
    Ok((current, versions, transcoding, disc))
}

/// 画质请求只使用当前会话的来源与媒体标识，不接受前端指定的地址。
pub(crate) fn quality_context(
    state: &Desktop,
    generation: u64,
) -> Result<(Source, String, String, Version)> {
    let (owner, key, version) = {
        let session = state.session.lock().map_err(|_| "storage")?;
        if generation != state.generation.load(Ordering::SeqCst) {
            return Err("cancelled".into());
        }
        (
            session.owner.clone().ok_or("missing")?,
            session.media_key.clone(),
            session.version.clone().ok_or("missing")?,
        )
    };
    let (source, secret) = state.catalog.get(&owner)?;
    Ok((source, secret, key, version))
}

/// 切档前先取得并校验清单；协商失败不停止原播放，也不结束进度会话。
#[tauri::command]
pub(crate) async fn prepare_quality(
    state: State<'_, Desktop>,
    generation: u64,
    quality: Quality,
    stereo: bool,
    sdr: bool,
) -> Result<()> {
    let (source, secret, key, version) = quality_context(&state, generation)?;
    if source.kind != Kind::Fn {
        return Err("invalid".into());
    }
    let target = source.resolve(&secret, &key, Some(&version.id)).await?;
    let Target::Network(_, _, versions) = &target else {
        return Err("missing".into());
    };
    let refreshed = versions
        .iter()
        .find(|entry| entry.active)
        .ok_or("missing")?;
    if refreshed.id != version.id {
        return Err("qualityIncompatible".into());
    }
    let (current, seconds, output) = {
        let mut session = state.session.lock().map_err(|_| "storage")?;
        if generation != state.generation.load(Ordering::SeqCst) {
            return Err("cancelled".into());
        }
        let player = session.player.as_mut().ok_or("playback")?;
        let snap = player.snapshot();
        if !snap.loaded || snap.failed || snap.seeking || !snap.position.is_finite() {
            return Err("playback".into());
        }
        let map_hdr = sdr && matches!(player.signal().transfer.as_str(), "pq" | "hlg");
        let output = Output::from_snapshot(&snap, stereo, map_hdr);
        (
            session.transcode.clone(),
            snap.position.max(0.0) as u64,
            output,
        )
    };
    let stream = fn_quality::prepare(
        &source,
        &secret,
        &key,
        fn_quality::Selection {
            previous: &version,
            refreshed,
            current: current.as_ref(),
            quality: &quality,
            seconds,
            output: &output,
        },
    )
    .await
    .inspect_err(|error| quality_warning("prepare", error))?;
    let mut session = state.session.lock().map_err(|_| "storage")?;
    if generation != state.generation.load(Ordering::SeqCst) {
        return Err("cancelled".into());
    }
    session.prepared_transcode = Some((stream, target));
    Ok(())
}

/// 只查询当前媒体的清晰度和目标码率，旧会话的结果不进入新面板。
#[tauri::command]
pub(crate) async fn quality_choices(
    state: State<'_, Desktop>,
    generation: u64,
) -> Result<Vec<Quality>> {
    let (source, secret, key, version) = quality_context(&state, generation)?;
    let choices = fn_quality::version_choices(&source, &secret, &key, &version)
        .await
        .inspect_err(|error| quality_warning("choices", error))?;
    if generation != state.generation.load(Ordering::SeqCst) {
        return Err("cancelled".into());
    }
    Ok(choices)
}

/// 画质失败只记录阶段和固定原因，不输出服务地址、影片信息或响应正文。
pub(crate) fn quality_warning(stage: &'static str, error: &str) {
    let reason = match error {
        "cancelled" => return,
        "qualityIncompatible" => "Incompatible",
        "qualityAuthorization" => "Denied",
        "qualityUnavailable" => "Unavailable",
        "qualityRejected" => "Rejected",
        "qualityRollback" => "Rollback",
        "network" => "Network",
        "track" => "Track",
        _ => "Protocol",
    };
    log::warn!(target: "waveflow::quality", "quality_failed {stage} {reason}");
}

/// 片段查询绑定当前播放会话；切片后拒绝返回旧时间轴。
#[tauri::command]
pub(crate) async fn media_segments(
    state: State<'_, Desktop>,
    generation: u64,
    community: bool,
    local: Option<bool>,
) -> Result<Vec<Segment>> {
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
    let segments = if local == Some(true) && source.kind == Kind::Local {
        let catalog = Arc::clone(&state.catalog);
        tauri::async_runtime::spawn_blocking(move || catalog.local_opening(&owner, &key))
            .await
            .map_err(|_| "storage")??
            .into_iter()
            .collect()
    } else {
        source.segments(&secret, &key, community).await?
    };
    if generation != state.generation.load(Ordering::SeqCst) {
        return Err("cancelled".into());
    }
    Ok(segments)
}

/// 仅在片库空闲时开始分析；传空来源只负责取消旧任务。
#[tauri::command]
pub(crate) async fn analyze_openings(state: State<'_, Desktop>, id: Option<String>) -> Result<()> {
    let serial = Arc::clone(&state.openings);
    let revision = serial.fetch_add(1, Ordering::SeqCst) + 1;
    let Some(id) = id else {
        return Ok(());
    };
    if !state
        .session
        .lock()
        .map_err(|_| "storage")?
        .media_key
        .is_empty()
    {
        return Ok(());
    }
    let catalog = Arc::clone(&state.catalog);
    tauri::async_runtime::spawn_blocking(move || {
        catalog.analyze_openings(&id, || serial.load(Ordering::SeqCst) == revision)
    })
    .await
    .map_err(|_| "storage")?
}

/// 读已有轨道清单，只有 WebDAV 才需在首帧后额外请求一次同目录文件。
#[tauri::command]
pub(crate) async fn source_subtitles(
    state: State<'_, Desktop>,
    generation: u64,
) -> Result<Vec<Sidecar>> {
    let (owner, key) = {
        let session = state.session.lock().map_err(|_| "storage")?;
        if generation != state.generation.load(Ordering::SeqCst) {
            return Err("cancelled".into());
        }
        let Some(owner) = session.owner.clone() else {
            return Ok(Vec::new());
        };
        if !session.sidecars.is_empty() {
            return Ok(session.sidecars.clone());
        }
        (owner, session.media_key.clone())
    };
    let (source, secret) = state.catalog.get(&owner)?;
    if source.kind != Kind::Dav {
        return Ok(Vec::new());
    }
    let sidecars = source.dav_subtitles(&secret, &key).await?;
    let mut session = state.session.lock().map_err(|_| "storage")?;
    if generation != state.generation.load(Ordering::SeqCst) {
        return Err("cancelled".into());
    }
    session.sidecars = sidecars.clone();
    Ok(sidecars)
}

/// 通过服务端清单索引选字幕，下载期间切片或用户改选轨道均取消旧请求。
#[tauri::command]
pub(crate) async fn source_subtitle_apply(
    state: State<'_, Desktop>,
    generation: u64,
    index: usize,
    automatic: bool,
    secondary: Option<bool>,
) -> Result<i32> {
    let secondary = secondary.unwrap_or_default();
    let (owner, sidecar, choice) = {
        let mut session = state.session.lock().map_err(|_| "storage")?;
        if generation != state.generation.load(Ordering::SeqCst) {
            return Err("cancelled".into());
        }
        let sidecar = session.sidecars.get(index).ok_or("invalid")?.clone();
        let choice = session.subtitle_choice.begin(automatic)?;
        if let Some(&(track, _)) = session.files.get(&index) {
            let action = if secondary {
                Control::SecondarySubtitle(track)
            } else {
                Control::Subtitle(track)
            };
            session.control_track(action)?;
            return Ok(track);
        }
        (session.owner.clone().ok_or("missing")?, sidecar, choice)
    };
    let (source, secret) = state.catalog.get(&owner)?;
    let file = source.materialize(&secret, &sidecar).await?;
    let mut session = state.session.lock().map_err(|_| "storage")?;
    if generation != state.generation.load(Ordering::SeqCst)
        || !session.subtitle_choice.current(choice)
    {
        return Err("cancelled".into());
    }
    let player = session.player.as_mut().ok_or("playback")?;
    let path = file.path().to_str().ok_or("storage")?;
    let track = if secondary {
        player.attach_secondary(path, &sidecar.title, &sidecar.lang)?
    } else {
        player.attach_named(path, &sidecar.title, &sidecar.lang)?
    };
    session.files.insert(index, (track, file));
    session.restore_timeline(track, &sidecar.title, &sidecar.lang, secondary);
    Ok(track)
}
