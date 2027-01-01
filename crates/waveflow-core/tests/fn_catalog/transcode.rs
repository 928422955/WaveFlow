use super::quality::playback_samples;
use super::version::active_version;
use super::*;

/// 读取服务端档位的分辨率与码率，供验收记录使用，不输出媒体信息。
#[cfg(windows)]
fn quality_fields(quality: &Quality) -> (String, u64) {
    let value = serde_json::to_value(quality).unwrap_or_default();
    (
        value["resolution"].as_str().unwrap_or("?").to_owned(),
        value["bitrate"].as_u64().unwrap_or(0),
    )
}

/// 档位短边上限与核心选择规则一致，缺失声明时回退到原片尺寸。
#[cfg(windows)]
fn quality_limit(quality: &Quality, fallback: u32) -> u32 {
    let label = quality_fields(quality).0.to_ascii_lowercase();
    let limit = match label.as_str() {
        "4k" => Some(2160),
        "8k" => Some(4320),
        _ => label
            .strip_suffix('p')
            .unwrap_or(&label)
            .parse::<u32>()
            .ok(),
    };
    limit
        .filter(|value| (100..=4320).contains(value))
        .unwrap_or(fallback)
}

/// 只汇总轨道类型与选中状态，避免把字幕标题或影片信息写入记录。
#[cfg(windows)]
fn track_summary(state: &Snapshot) -> String {
    let audio = state
        .tracks
        .iter()
        .filter(|track| track.kind == "audio")
        .count();
    let selected_audio = state
        .tracks
        .iter()
        .any(|track| track.kind == "audio" && track.selected);
    let subtitle = state
        .tracks
        .iter()
        .filter(|track| track.kind == "sub")
        .count();
    format!("audio={audio}/{selected_audio} sub={subtitle}")
}

/// 等待播放器加载完成，失败或超时直接返回固定原因。
#[cfg(windows)]
async fn wait_loaded(
    surface: &support::Surface,
    player: &mut Player,
    seconds: u64,
) -> Result<Snapshot> {
    let started = Instant::now();
    loop {
        surface.pump();
        tokio::time::sleep(Duration::from_millis(60)).await;
        let state = player.snapshot();
        if state.failed {
            return Err("playbackFailed".into());
        }
        if state.loaded && !state.seeking {
            return Ok(state);
        }
        if started.elapsed().as_secs() >= seconds {
            return Err("loadTimeout".into());
        }
    }
}

/// 保持暂停并定位到目标时钟，等待稳定帧和实际解码尺寸。
#[cfg(windows)]
async fn seek_paused(
    surface: &support::Surface,
    player: &mut Player,
    target: f64,
) -> Result<Snapshot> {
    player.control(Control::Pause(true))?;
    player.control(Control::Seek(target))?;
    let started = Instant::now();
    loop {
        surface.pump();
        tokio::time::sleep(Duration::from_millis(60)).await;
        let state = player.snapshot();
        if state.failed {
            return Err("playbackFailed".into());
        }
        if state.loaded
            && !state.seeking
            && !state.buffering
            && state.paused
            && state.width > 0
            && state.height > 0
            && (state.position - target).abs() < 1.5
        {
            return Ok(state);
        }
        if started.elapsed().as_secs() >= 20 {
            return Err("seekTimeout".into());
        }
    }
}

/// 恢复播放并确认时钟越过起点，避免把暂停首帧误当播放成功。
#[cfg(windows)]
async fn resume_clock(
    surface: &support::Surface,
    player: &mut Player,
    from: f64,
) -> Result<Snapshot> {
    player.control(Control::Pause(false))?;
    let started = Instant::now();
    loop {
        surface.pump();
        tokio::time::sleep(Duration::from_millis(60)).await;
        let state = player.snapshot();
        if state.failed {
            return Err("playbackFailed".into());
        }
        if state.loaded
            && !state.paused
            && !state.seeking
            && !state.buffering
            && state.position > from + 0.3
        {
            return Ok(state);
        }
        if started.elapsed().as_secs() >= 20 {
            return Err("playTimeout".into());
        }
    }
}

/// 真实飞牛转码切档验收：原画 → 低档（暂停切换）→ 高档（播放切换）→ 原画。
#[cfg(windows)]
#[tokio::test(flavor = "multi_thread")]
#[ignore = "需要已授权的飞牛来源、排除名单和 WAVEFLOW_FN_TRANSCODE=yes"]
async fn transcode_switch() -> Result<()> {
    if env::var("WAVEFLOW_FN_TRANSCODE").as_deref() != Ok("yes") {
        return Err("missingTranscodeAuthorization".into());
    }
    let result = run_transcode_switch().await;
    tokio::time::sleep(Duration::from_secs(2)).await;
    result
}

/// 顺序验证真实转码的档位、解码尺寸、暂停与播放切换、原画恢复和任务释放。
#[cfg(windows)]
async fn run_transcode_switch() -> Result<()> {
    let (source, secret, titles) = playback_samples().await?;
    let movie = &titles[0];
    let Target::Network(request, _, versions) = source.resolve(&secret, &movie.key, None).await?
    else {
        return Err("stream".into());
    };
    let active = versions
        .into_iter()
        .find(|entry| entry.active)
        .ok_or("missing")?;
    let choices =
        waveflow_core::fn_quality::version_choices(&source, &secret, &movie.key, &active).await?;
    if choices.is_empty() {
        return Err("noQualityProfiles".into());
    }
    let mut sorted: Vec<_> = choices
        .iter()
        .map(|quality| (quality_fields(quality).1, quality.clone()))
        .collect();
    sorted.sort_by_key(|(bitrate, _)| *bitrate);
    let lower = sorted.first().ok_or("noQualityProfiles")?.1.clone();
    let higher = sorted.last().ok_or("noQualityProfiles")?.1.clone();
    let labels: Vec<_> = choices
        .iter()
        .map(|quality| {
            let (resolution, bitrate) = quality_fields(quality);
            format!("{resolution}:{bitrate}")
        })
        .collect();
    println!("profiles={}", labels.join(","));

    let dll = Path::new(env!("CARGO_MANIFEST_DIR")).join("../../.local/libmpv-2.dll");
    let surface = support::Surface::new();
    let mut player = Player::new(&dll, Some(surface.0 as usize))?;
    player.control(Control::Mute(true))?;
    let relay = Relay::start(*request).await?;
    player.open_with_pause(&relay.address, true)?;
    wait_loaded(&surface, &mut player, 30).await?;
    let original = seek_paused(&surface, &mut player, 12.0).await?;
    let original_dims = (original.width, original.height);
    let original_edge = original.width.min(original.height);
    let output = Output::from_snapshot(&original, false, false);
    println!(
        "original={}x{} duration={:.1} {}",
        original.width,
        original.height,
        original.duration,
        track_summary(&original)
    );

    let refreshed = active_version(&source, &secret, &movie.key, &active.id).await?;
    let lower_stream = waveflow_core::fn_quality::prepare(
        &source,
        &secret,
        &movie.key,
        Selection {
            previous: &active,
            refreshed: &refreshed,
            current: None,
            quality: &lower,
            seconds: 12,
            output: &output,
        },
    )
    .await
    .map_err(|error| {
        println!("first_failure=prepare-lower:{error}");
        error
    })?;
    player.open_with_pause(&lower_stream.address, true)?;
    wait_loaded(&surface, &mut player, 45).await?;
    let lower_state = seek_paused(&surface, &mut player, 12.0).await?;
    let lower_edge = lower_state.width.min(lower_state.height);
    if lower_edge > quality_limit(&lower, original_edge) {
        println!("first_failure=lower-exceeds-profile");
        return Err("transcodeExceedsProfile".into());
    }
    let (lower_resolution, lower_bitrate) = quality_fields(&lower);
    println!(
        "lower={lower_resolution}:{lower_bitrate} decoded={}x{} pos={:.2} paused={} {}",
        lower_state.width,
        lower_state.height,
        lower_state.position,
        lower_state.paused,
        track_summary(&lower_state)
    );
    let moving = resume_clock(&surface, &mut player, 12.0).await?;
    let switch_seconds = moving.position.max(0.0) as u64;
    println!("lower_playing_pos={:.2}", moving.position);

    let higher_stream = if higher == lower {
        None
    } else {
        let refreshed = active_version(&source, &secret, &movie.key, &active.id).await?;
        let higher_stream = waveflow_core::fn_quality::prepare(
            &source,
            &secret,
            &movie.key,
            Selection {
                previous: &active,
                refreshed: &refreshed,
                current: Some(&lower_stream),
                quality: &higher,
                seconds: switch_seconds,
                output: &output,
            },
        )
        .await
        .map_err(|error| {
            println!("first_failure=prepare-higher:{error}");
            error
        })?;
        player.open_with_pause(&higher_stream.address, true)?;
        wait_loaded(&surface, &mut player, 45).await?;
        let higher_state = seek_paused(&surface, &mut player, switch_seconds as f64).await?;
        let higher_edge = higher_state.width.min(higher_state.height);
        if higher_edge > quality_limit(&higher, original_edge) {
            println!("first_failure=higher-exceeds-profile");
            return Err("transcodeExceedsProfile".into());
        }
        let (resolution, bitrate) = quality_fields(&higher);
        println!(
            "higher={resolution}:{bitrate} decoded={}x{} pos={:.2} paused={} {}",
            higher_state.width,
            higher_state.height,
            higher_state.position,
            higher_state.paused,
            track_summary(&higher_state)
        );
        let resumed = resume_clock(&surface, &mut player, switch_seconds as f64).await?;
        println!("higher_resumed_pos={:.2}", resumed.position);
        Some(higher_stream)
    };

    let current_position = match higher_stream {
        Some(_) => switch_seconds as f64 + 2.0,
        None => {
            let current = resume_clock(&surface, &mut player, 12.0).await?;
            current.position
        }
    };
    let return_state = seek_paused(&surface, &mut player, current_position + 2.0).await?;
    let return_position = return_state.position;
    drop(higher_stream);
    drop(lower_stream);

    let Target::Network(original_request, _, _) = source
        .resolve(&secret, &movie.key, Some(&active.id))
        .await?
    else {
        return Err("stream".into());
    };
    let original_relay = Relay::start(*original_request).await?;
    player.open_with_pause(&original_relay.address, true)?;
    wait_loaded(&surface, &mut player, 30).await?;
    let restored = seek_paused(&surface, &mut player, return_position).await?;
    if (restored.width, restored.height) != original_dims {
        println!(
            "first_failure=original-dimensions:{}x{}",
            restored.width, restored.height
        );
        return Err("originalMismatch".into());
    }
    println!(
        "original_back={}x{} pos={:.2} paused={} {}",
        restored.width,
        restored.height,
        restored.position,
        restored.paused,
        track_summary(&restored)
    );
    drop(original_relay);
    drop(player);
    Ok(())
}
