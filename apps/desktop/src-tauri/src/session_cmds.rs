use crate::*;

pub(crate) struct SnapshotState {
    pub(crate) reply: SnapshotReply,
    #[cfg(debug_assertions)]
    pub(crate) lock_wait: Duration,
}

fn check_control_generation(state: &Desktop, generation: Option<u64>, opened: u64) -> Result<()> {
    let current = state.generation.load(Ordering::SeqCst);
    if current != opened || generation.is_some_and(|id| id != current) {
        return Err("cancelled".into());
    }
    Ok(())
}

#[tauri::command]
pub(crate) async fn audio_sidecar(
    state: State<'_, Desktop>,
    generation: u64,
    path: Option<String>,
    remove: Option<i32>,
    select: Option<bool>,
    delay: Option<f64>,
) -> Result<i32> {
    let _serial = state.controls.lock().await;
    let mut session = state.session.lock().map_err(|_| "storage")?;
    check_control_generation(&state, Some(generation), generation)?;
    let player = session.player.as_mut().ok_or("playback")?;
    match (path, remove) {
        (Some(path), None) => player.mount_audio(
            Path::new(&path),
            select.unwrap_or(true),
            delay.unwrap_or_default(),
        ),
        (None, Some(id)) => player.remove_audio(id).map(|_| id),
        _ => Err("invalid".into()),
    }
}

/// 图片目录和唯一文件名由原生端决定，不允许页面传入写入路径；失败清理空文件。
#[tauri::command]
pub(crate) async fn capture_frame(
    app: tauri::AppHandle,
    state: State<'_, Desktop>,
    generation: u64,
) -> Result<()> {
    let folder = if cfg!(debug_assertions) && std::env::var_os("WAVEFLOW_E2E").is_some() {
        std::env::temp_dir().join(format!("WaveFlow-test-{}", std::process::id()))
    } else {
        app.path().picture_dir().map_err(|_| "storage")?
    }
    .join("WaveFlow");
    std::fs::create_dir_all(&folder).map_err(|_| "storage")?;
    let stamp = std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map_err(|_| "storage")?
        .as_millis();
    let path = tempfile::Builder::new()
        .prefix(&format!("WaveFlow-{stamp}-"))
        .suffix(".jpg")
        .tempfile_in(folder)
        .map_err(|_| "storage")?
        .into_temp_path();
    {
        let session = state.session.lock().map_err(|_| "storage")?;
        if generation != state.generation.load(Ordering::SeqCst) {
            return Err("cancelled".into());
        }
        session
            .player
            .as_ref()
            .ok_or("playback")?
            .export_frame(&path)?;
    }
    if std::fs::metadata(&path).map_err(|_| "storage")?.len() == 0 {
        return Err("storage".into());
    }
    path.keep().map_err(|_| "storage")?;
    Ok(())
}

/// 起播无法核对断点或断流重开时，撤销旧会话；正常重开不记异常。
#[tauri::command]
pub(crate) fn retire_progress(
    state: State<'_, Desktop>,
    generation: u64,
    resume_unavailable: Option<bool>,
) -> Result<()> {
    let mut session = state.session.lock().map_err(|_| "storage")?;
    if generation != state.generation.load(Ordering::SeqCst) {
        return Err("cancelled".into());
    }
    if let Some(tracker) = session.tracker.take() {
        if resume_unavailable == Some(true) {
            tracker.block_resume();
        }
        tracker.retire();
    }
    Ok(())
}

/// 所有控制动作由 Rust 白名单校验，停止时清理流和媒体状态。
#[tauri::command]
pub(crate) async fn control(
    state: State<'_, Desktop>,
    action: Control,
    generation: Option<u64>,
    restore: Option<bool>,
) -> Result<Option<progress::Clock>> {
    #[cfg(debug_assertions)]
    let wait_started = Instant::now();
    let _serial = state.controls.lock().await;
    #[cfg(debug_assertions)]
    state.ipc.control(wait_started.elapsed());
    let opened = state.generation.load(Ordering::SeqCst);
    if let Control::Seek(position) = &action {
        let position = *position;
        loop {
            let delay = {
                let mut session = state.session.lock().map_err(|_| "storage")?;
                check_control_generation(&state, generation, opened)?;
                session
                    .player
                    .as_mut()
                    .ok_or("playback")?
                    .track_change_delay()
            };
            match delay {
                Some(delay) => tokio::time::sleep(delay).await,
                None => break,
            }
        }
        let mut session = state.session.lock().map_err(|_| "storage")?;
        check_control_generation(&state, generation, opened)?;
        session
            .player
            .as_mut()
            .ok_or("playback")?
            .control(Control::Seek(position))?;
        session
            .network_clock
            .command(network_clock::Change::Seek(position), Instant::now());
        return Ok(None);
    }
    let mut session = state.session.lock().map_err(|_| "storage")?;
    check_control_generation(&state, generation, opened)?;
    if matches!(action, Control::Stop) {
        state.generation.fetch_add(1, Ordering::SeqCst);
        return session.stop();
    }
    if let Control::RemoveSubtitle(track) = action {
        if generation.is_none() {
            return Err("invalid".into());
        }
        session.control_track(action)?;
        session.subtitle_choice.begin(false)?;
        session.external.retain(|_, id| *id != track);
        session.files.retain(|_, (id, _)| *id != track);
        return Ok(None);
    }
    if matches!(action, Control::Subtitle(_)) {
        session.subtitle_choice.begin(restore == Some(true))?;
    }
    if matches!(action, Control::SecondarySubtitle(_)) {
        session.subtitle_choice.cancel_pending();
    }
    let change = network_clock::Change::from_control(&action);
    session.control_track(action)?;
    if let Some(change) = change {
        session.network_clock.command(change, Instant::now());
    }
    Ok(None)
}

/// 仅从用户选取的本地字幕文件挂载轨道。
#[tauri::command]
pub(crate) async fn attach(
    state: State<'_, Desktop>,
    path: String,
    generation: Option<u64>,
    restore: Option<bool>,
) -> Result<i32> {
    let file = Path::new(&path);
    let ext = file
        .extension()
        .and_then(|value| value.to_str())
        .unwrap_or_default()
        .to_lowercase();
    if !file.is_absolute()
        || !file.is_file()
        || !matches!(ext.as_str(), "srt" | "ass" | "ssa" | "vtt" | "sup" | "idx")
    {
        return Err("invalid".into());
    }
    let name = file
        .file_name()
        .and_then(|name| name.to_str())
        .ok_or("invalid")?;
    let (revision, choice) = {
        let mut session = state.session.lock().map_err(|_| "storage")?;
        let revision = state.generation.load(Ordering::SeqCst);
        if generation.is_some_and(|id| id != revision) {
            return Err("cancelled".into());
        }
        let choice = session.subtitle_choice.begin(restore == Some(true))?;
        if ext != "sup" || session.external.contains_key(file) {
            return session.select_file(file, name);
        }
        (revision, choice)
    };
    let original = file.to_owned();
    let prepared = tokio::task::spawn_blocking(move || pgs::prepare(&original))
        .await
        .map_err(|_| "storage")?;
    let mut session = state.session.lock().map_err(|_| "storage")?;
    if revision != state.generation.load(Ordering::SeqCst)
        || !session.subtitle_choice.current(choice)
    {
        return Err("cancelled".into());
    }
    let Ok(indexed) = prepared else {
        return session.select_file(file, name);
    };
    let Ok(track) = session.select_file(indexed.path(), name) else {
        return session.select_file(file, name);
    };
    session.external.insert(file.to_owned(), track);
    session.bitmap_files.push(indexed);
    Ok(track)
}

/// 只在本地原盘就绪时取一次内核目录，不参与远程版本或清晰度协商。
#[tauri::command]
pub(crate) async fn disc_playlists(
    state: State<'_, Desktop>,
    generation: u64,
) -> Result<Vec<Version>> {
    let session = state.session.lock().map_err(|_| "storage")?;
    if generation != state.generation.load(Ordering::SeqCst) {
        return Err("cancelled".into());
    }
    Ok(session.player.as_ref().ok_or("playback")?.disc_playlists())
}

/// 章节仅在当前代次准备好后读取，不缓存上一部影片的目录。
#[tauri::command]
pub(crate) async fn chapters(state: State<'_, Desktop>, generation: u64) -> Result<Vec<Chapter>> {
    let session = state.session.lock().map_err(|_| "storage")?;
    if generation != state.generation.load(Ordering::SeqCst) {
        return Err("cancelled".into());
    }
    Ok(session.player.as_ref().ok_or("playback")?.chapters())
}

/// 返回当前引擎可用的音频输出端点，切片后不能从旧菜单修改新实例。
#[tauri::command]
pub(crate) async fn audio_devices(
    state: State<'_, Desktop>,
    generation: Option<u64>,
) -> Result<(String, Vec<(String, String)>)> {
    let session = state.session.lock().map_err(|_| "storage")?;
    if generation.is_some_and(|id| state.generation.load(Ordering::SeqCst) != id) {
        return Err("cancelled".into());
    }
    Ok(session.player.as_ref().ok_or("playback")?.audio_devices())
}

/// 测试与 UI 共用相同状态，不为测试伪造解码数据。
#[tauri::command]
pub(crate) async fn snapshot(
    state: State<'_, Desktop>,
    opening: Option<bool>,
    target_ready: Option<u64>,
    details: Option<bool>,
    display_info: Option<bool>,
    sync_generation: Option<u64>,
    seeked: Option<bool>,
    base_revision: Option<u64>,
) -> Result<SnapshotReply> {
    #[cfg(debug_assertions)]
    let started = Instant::now();
    let result = snapshot_state(
        &state,
        opening,
        target_ready,
        details,
        display_info,
        sync_generation,
        seeked,
        base_revision,
    );
    #[cfg(debug_assertions)]
    state.ipc.snapshot(
        started,
        result
            .as_ref()
            .map(|outcome| outcome.lock_wait)
            .unwrap_or_default(),
    );
    result.map(|outcome| outcome.reply)
}

pub(crate) fn snapshot_state(
    state: &Desktop,
    opening: Option<bool>,
    target_ready: Option<u64>,
    details: Option<bool>,
    display_info: Option<bool>,
    sync_generation: Option<u64>,
    seeked: Option<bool>,
    base_revision: Option<u64>,
) -> Result<SnapshotState> {
    #[cfg(debug_assertions)]
    let started = Instant::now();
    let mut session = state.session.lock().map_err(|_| "storage")?;
    #[cfg(debug_assertions)]
    let lock_wait = started.elapsed();
    let status = collect_snapshot(
        state,
        &mut session,
        opening,
        target_ready,
        details,
        display_info,
        sync_generation,
        seeked,
    )?;
    let reply = session.snapshots.reply(&status, base_revision)?;
    Ok(SnapshotState {
        reply,
        #[cfg(debug_assertions)]
        lock_wait,
    })
}

fn collect_snapshot(
    state: &Desktop,
    session: &mut Session,
    opening: Option<bool>,
    target_ready: Option<u64>,
    details: Option<bool>,
    display_info: Option<bool>,
    sync_generation: Option<u64>,
    seeked: Option<bool>,
) -> Result<Snapshot> {
    if session.media_key.is_empty() {
        return Ok(Snapshot::default());
    }
    let mut status = session
        .player
        .as_mut()
        .map(Player::snapshot)
        .unwrap_or_default();
    if status.loaded && !session.pending_bitmap.is_empty() {
        for (original, indexed) in std::mem::take(&mut session.pending_bitmap) {
            let player = session.player.as_mut().ok_or("playback")?;
            if let Ok(id) = player.index_sidecar(&original, indexed.path()) {
                session.external.insert(original, id);
                session.bitmap_files.push(indexed);
            }
        }
        status = session.player.as_mut().ok_or("playback")?.snapshot();
    }
    session.project_subtitles(&mut status);
    if !session.active_shaders.is_empty()
        && session
            .player
            .as_ref()
            .is_some_and(Player::custom_shaders_rejected)
    {
        let failed = std::mem::take(&mut session.active_shaders);
        let shaders = Arc::clone(&state.shaders);
        tauri::async_runtime::spawn_blocking(move || {
            if let Ok(mut library) = shaders.lock() {
                library.disable(&failed);
            }
        });
    }
    if details == Some(true) && status.loaded {
        status.signal = session.player.as_ref().map(Player::signal);
    }
    if opening == Some(true) && status.loaded && status.signal.is_none() {
        status.source_fps = session.player.as_ref().and_then(Player::source_fps);
    }
    status.network = session.relay.is_some() || session.transcode.is_some();
    let ready = target_ready == Some(state.generation.load(Ordering::SeqCst));
    let Session {
        buffer,
        player,
        relay,
        ..
    } = &mut *session;
    if let (Some(buffer), Some(player)) = (buffer, player) {
        buffer.observe(
            player,
            &mut status,
            ready,
            relay.as_ref().and_then(Relay::first_byte_ms),
        );
    }
    if session
        .transcode
        .as_ref()
        .is_some_and(|stream| stream.exceeds_profile(&status))
    {
        status.failed = true;
        return Ok(status);
    }
    if session.relay.as_ref().is_some_and(Relay::stale_opening) {
        status.stale_opening = true;
        return Ok(status);
    }
    if let Some(target) = session.network_clock.observe(&mut status, Instant::now())
        && let Some(player) = session.player.as_mut()
        && player.control(Control::Seek(target)).is_err()
    {
        status.failed = true;
    }
    if let Some(signal) = status.signal.as_mut() {
        signal.transcoding = session.transcode.is_some();
        signal.network |= session.relay.is_some() || signal.transcoding;
    }
    if sync_generation == Some(state.generation.load(Ordering::SeqCst)) {
        if let Some(tracker) = session.tracker.as_mut() {
            tracker.observe(&mut status, seeked.unwrap_or(false));
        } else {
            status.sync_failed = true;
        }
    }
    if display_info == Some(true)
        && let Some(signal) = &mut status.signal
    {
        signal.display_hdr = display::color(state.surface);
    }
    Ok(status)
}
