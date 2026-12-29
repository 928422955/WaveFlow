use std::{collections::HashSet, path::PathBuf};
#[cfg(windows)]
use std::{
    env, fs,
    path::Path,
    time::{Duration, Instant},
};
#[cfg(windows)]
use waveflow_core::{
    fn_quality::{Output, Quality, Selection},
    player::{Control, Player, Snapshot},
    relay::Relay,
};
#[cfg(windows)]
mod support;
use waveflow_core::{
    Result,
    catalog::Catalog,
    sources::{Item, Kind, Source, Target},
};

/// 通过已有来源打开片库，不发起新登录或更改配置。
async fn library() -> Result<(Source, String, Vec<Item>)> {
    let dir =
        PathBuf::from(std::env::var_os("APPDATA").ok_or("storage")?).join("dev.waveflow.desktop");
    let catalog = Catalog::open(dir, "WaveFlow".into())?;
    let entry = catalog
        .list()?
        .into_iter()
        .find(|entry| entry.kind == Kind::Fn)
        .ok_or("missing")?;
    let (source, secret) = catalog.get(&entry.id)?;
    let root = source.browse(&secret, "").await?;
    let folder = root.first().ok_or("missing")?;
    let mut titles = source.browse(&secret, &folder.key).await?;
    if let Ok(excluded) = std::env::var("WAVEFLOW_FN_EXCLUDE") {
        titles.retain(|item| allowed_movie(item, &excluded));
    }
    Ok((source, secret, titles))
}

/// 限定实测范围时只选可辨认的独立电影，排除剧集、未知标题和指定别名。
fn allowed_movie(item: &Item, excluded: &str) -> bool {
    let name = item.name.trim().to_lowercase();
    !name.is_empty()
        && !item.folder
        && item.key.starts_with("video:")
        && item
            .feature
            .as_ref()
            .is_some_and(|feature| feature.series_name.is_none() && feature.season_number.is_none())
        && excluded
            .split('|')
            .all(|alias| !name.contains(&alias.trim().to_lowercase()))
}

/// 只读核对允许的电影断点，不解析原片、不创建会话，不输出片名。
#[tokio::test]
#[ignore = "需要已保存的飞牛来源和排除名单"]
async fn read_shelf_progress() -> Result<()> {
    std::env::var("WAVEFLOW_FN_EXCLUDE").map_err(|_| "missingExclusions")?;
    let (source, secret, titles) = library().await?;
    let movie = titles
        .iter()
        .find(|item| {
            item.feature
                .as_ref()
                .and_then(|feature| feature.remote.as_ref())
                .is_some_and(|remote| !remote.finished && remote.position >= 5)
        })
        .ok_or("noAllowedResume")?;
    let listed = source.shelf_progress(&secret, &[]).await?;
    let known = source
        .shelf_progress(&secret, std::slice::from_ref(&movie.key))
        .await?;
    let (detail, _) = source.item_details(&secret, &movie.key).await?;
    let progress = known
        .iter()
        .find(|item| item.key == movie.key)
        .and_then(|item| item.feature.as_ref())
        .and_then(|feature| feature.remote.as_ref())
        .ok_or("missingProgress")?;
    println!(
        "listed={} timestamp={} version={} duration={}",
        listed.iter().any(|item| item.key == movie.key),
        progress.updated.is_some(),
        progress.version.is_some(),
        progress.duration > 0.0
    );
    if detail.remote.as_ref() != Some(progress) {
        return Err("detailMismatch".into());
    }
    Ok(())
}

/// 使用用户已有的飞牛来源，只读核验目录、断点和详情，不输出影片或凭据。
#[tokio::test]
#[ignore = "requires an existing Windows WaveFlow fnOS source"]
async fn read_library() -> Result<()> {
    let (source, secret, titles) = library().await?;
    let has_story = |item: &&Item| {
        item.feature
            .as_ref()
            .is_some_and(|feature| !feature.overview.is_empty())
    };
    let resumable = titles
        .iter()
        .filter(|item| {
            !item.folder
                && item
                    .feature
                    .as_ref()
                    .and_then(|feature| feature.remote.as_ref())
                    .is_some_and(|remote| {
                        !remote.finished
                            && remote.position >= 5
                            && (remote.position as f64) < remote.duration * 0.96
                    })
        })
        .collect::<Vec<_>>();
    let movie = resumable
        .first()
        .copied()
        .or_else(|| titles.iter().find(|item| !item.folder))
        .ok_or("missing")?;
    let (feature, versions) = source.item_details(&secret, &movie.key).await?;
    let Target::Network(_, _, playback) = source.resolve(&secret, &movie.key, None).await? else {
        return Err("stream".into());
    };
    println!(
        "play_session={} rated={} with_runtime={} with_year={} with_genre={} progress_timestamp={}",
        playback
            .iter()
            .any(|entry| entry.active && entry.session.is_some()),
        titles
            .iter()
            .filter(|item| item
                .feature
                .as_ref()
                .is_some_and(|data| data.rating.is_some()))
            .count(),
        titles
            .iter()
            .filter(|item| item
                .feature
                .as_ref()
                .is_some_and(|data| data.minutes.is_some()))
            .count(),
        titles
            .iter()
            .filter(|item| item.detail.parse::<u16>().is_ok())
            .count(),
        titles
            .iter()
            .filter(|item| item
                .feature
                .as_ref()
                .is_some_and(|data| !data.genres.is_empty()))
            .count(),
        feature
            .remote
            .as_ref()
            .is_some_and(|remote| remote.updated.is_some())
    );
    println!(
        "credits={} cast_images={}",
        feature.credits.len(),
        feature
            .credits
            .iter()
            .filter(|credit| credit.tag.is_some() && credit.id.is_some())
            .count()
    );
    let matched = feature.remote.as_ref().is_some_and(|remote| {
        versions
            .iter()
            .any(|version| Some(&version.id) == remote.version.as_ref())
    });
    let mut episodes = Vec::new();
    if let Some(show) = titles.iter().find(|item| item.key.starts_with("series:")) {
        let depth = source.series_depth(&secret, &show.key).await?;
        let seasons = source.browse(&secret, &show.key).await?;
        if let Some(season) = seasons.first() {
            episodes = source.browse(&secret, &season.key).await?;
        }
        let expected = if seasons.len() == 1 {
            episodes.len()
        } else {
            seasons.len()
        };
        assert_eq!(depth as usize, expected.min(3));
        println!("verified_stack_depth={depth}");
    }
    println!(
        "shows={} stacked={} episode_series={} episode_season={}",
        titles
            .iter()
            .filter(|item| item.key.starts_with("series:"))
            .count(),
        titles
            .iter()
            .filter(|item| item.key.starts_with("series:")
                && item
                    .feature
                    .as_ref()
                    .is_some_and(|data| data.parts.is_some()))
            .count(),
        episodes
            .iter()
            .filter(|item| item
                .feature
                .as_ref()
                .is_some_and(|data| data.series_name.is_some()))
            .count(),
        episodes
            .iter()
            .filter(|item| item
                .feature
                .as_ref()
                .is_some_and(|data| data.season_number.is_some()))
            .count()
    );
    println!(
        "items={} synopsis={} resumable={} detail={} matched={} episodes={} episode_synopsis={}",
        titles.len(),
        titles.iter().filter(has_story).count(),
        resumable.len(),
        !feature.overview.is_empty(),
        matched,
        episodes.len(),
        episodes.iter().filter(has_story).count()
    );
    Ok(())
}

/// 所有实机播放与画质检查都要求排除名单，并额外排除指定剧目和非电影条目。
async fn playback_samples() -> Result<(Source, String, Vec<Item>)> {
    std::env::var("WAVEFLOW_FN_EXCLUDE").map_err(|_| "missingExclusions")?;
    let (source, secret, mut titles) = library().await?;
    let mut seen = HashSet::new();
    titles
        .retain(|item| allowed_movie(item, "暗黑|闇黑|黑暗|dark") && seen.insert(item.key.clone()));
    if titles.is_empty() {
        return Err("missing".into());
    }
    Ok((source, secret, titles))
}

/// 真实来源必须返回至少一个可用档位；不启动转码、不上报进度、不输出媒体信息。
#[tokio::test]
#[ignore = "需要已授权的飞牛来源和可转码影片"]
async fn read_quality() -> Result<()> {
    let (source, secret, titles) = playback_samples().await?;
    let movie = &titles[0];
    let choices = waveflow_core::fn_quality::choices(&source, &secret, &movie.key).await?;
    if choices.is_empty() {
        return Err("noQualityProfiles".into());
    }
    Ok(())
}

/// 单独检查正常播放的 GET 响应；未返回地址时不能判定转码可用。
#[tokio::test]
#[ignore = "需要已授权的飞牛来源及限定的电影范围"]
async fn direct_offer() -> Result<()> {
    let (source, secret, titles) = playback_samples().await?;
    let movie = &titles[0];
    let offer = waveflow_core::fnos::direct_offer(&source, &secret, &movie.key).await?;
    println!("{offer:?}");
    if !offer.has_transcoding_url {
        return Err("noTranscodingUrlInGet".into());
    }
    Ok(())
}

/// 抽查最多五部不同电影的默认版本，只统计播放描述，不拉流或上报进度。
#[tokio::test]
#[ignore = "需要授权只读飞牛来源并指定排除名单"]
async fn sample_playback_offers() -> Result<()> {
    let (source, secret, titles) = playback_samples().await?;
    let samples = titles.len().min(5);
    let mut declared = 0;
    let mut supported = 0;
    let mut urls = 0;
    let mut hls = 0;
    for movie in &titles[..samples] {
        let offer = waveflow_core::fnos::direct_offer(&source, &secret, &movie.key).await?;
        declared += usize::from(offer.supports_transcoding.is_some());
        supported += usize::from(offer.supports_transcoding == Some(true));
        urls += usize::from(offer.has_transcoding_url);
        hls += usize::from(offer.declares_hls);
    }
    println!("samples={samples} declared={declared} supported={supported} urls={urls} hls={hls}");
    if urls == 0 {
        return Err("noTranscodingUrlInSample".into());
    }
    Ok(())
}

/// 使用影视来源的兼容播放协商接口，只统计转码能力，不取流、不写回、不输出地址。
#[tokio::test]
#[ignore = "需要已授权的飞牛来源"]
async fn compatible_quality() -> Result<()> {
    let (source, secret, titles) = playback_samples().await?;
    let movie = &titles[0];
    let offered = waveflow_core::fnos::compatible_quality(&source, &secret, &movie.key).await?;
    println!("transcode_url={offered}");
    Ok(())
}

/// 只核对兼容主清单格式，不请求子清单或写入播放进度。
#[tokio::test]
#[ignore = "需要已授权的飞牛来源及限定的电影范围"]
async fn compatible_manifest() -> Result<()> {
    let (source, secret, titles) = playback_samples().await?;
    let movie = &titles[0];
    waveflow_core::fnos::compatible_manifest(&source, &secret, &movie.key).await
}

/// 用本机临时字幕建立已知显隐窗口，原片只从现有授权来源读取。
#[cfg(windows)]
#[tokio::test(flavor = "multi_thread")]
#[ignore = "需要已授权的飞牛来源及 D3D11 设备"]
async fn read_stream() -> Result<()> {
    let seconds = env::var("WAVEFLOW_FN_SECONDS")
        .ok()
        .and_then(|value| value.parse::<u64>().ok())
        .unwrap_or(180);
    assert!((30..=1800).contains(&seconds));
    let (source, secret, titles) = playback_samples().await?;
    let movie = &titles[0];
    let temp = tempfile::tempdir().map_err(|_| "storage")?;
    let subtitle = temp.path().join("clock.srt");
    let mut cues = String::new();
    for index in 0..=(seconds.max(120) / 10) + 1 {
        let minute = index / 6;
        let digit = index % 6;
        cues.push_str(&format!(
            "{}\n00:{minute:02}:{digit}1,000 --> 00:{minute:02}:{digit}6,000\nWaveFlow\n\n",
            index + 1
        ));
    }
    fs::write(&subtitle, cues).map_err(|_| "storage")?;
    let started = Instant::now();
    let Target::Network(request, _, _) = source.resolve(&secret, &movie.key, None).await? else {
        return Err("stream".into());
    };
    let relay = Relay::start(*request).await?;
    let resolve_ms = started.elapsed().as_millis();
    let dll = Path::new(env!("CARGO_MANIFEST_DIR")).join("../../.local/libmpv-2.dll");
    let surface = support::Surface::new();
    let mut player = Player::new(&dll, Some(surface.0 as usize))?;
    player.control(Control::Mute(true))?;
    player.open(&relay.address)?;
    let mut first_clock_ms = None;
    let mut prior = 0.0;
    let mut first_drop = None;
    let mut steady_drops = None;
    let mut advanced = started;
    let mut track = None;
    let mut shown = 0;
    let mut hidden = 0;
    let mut mismatch = 0;
    let mut samples = 0;
    let mut max_ms = 0.0_f64;
    let mut over_budget = 0;
    let mut max_at = 0.0;
    let mut cache_at_peak = 0.0;
    let mut buffered = 0;
    let mut measured_input = false;
    let mut measured_buffer = false;
    let mut last_signal = started;
    let mut last_end = None;
    let mut drops = (0u64, 0u64);
    let mut last_drops = (0, 0);
    let mut seek_times = Vec::new();
    let mut seeks = [72.0, 18.0, 92.0, 38.0, 62.0, 8.0, 112.0, 48.0].into_iter();
    let mut target: Option<f64> = None;
    let mut continuous = true;
    let mut seek_start = started;
    loop {
        surface.pump();
        let interval = if first_clock_ms.is_none() || target.is_some() {
            20
        } else {
            100
        };
        tokio::time::sleep(Duration::from_millis(interval)).await;
        let state = player.snapshot();
        assert!(!state.failed && !state.ended && state.muted);
        if state.loaded
            && !state.seeking
            && !state.buffering
            && state.width > 0
            && state.position > 0.0
        {
            first_clock_ms.get_or_insert_with(|| started.elapsed().as_millis());
        }
        buffered += usize::from(continuous && state.buffering);
        if state.dropped > last_drops.0 {
            first_drop.get_or_insert(state.position);
        }
        drops.0 += state.dropped.saturating_sub(last_drops.0);
        drops.1 += state.decoder_dropped.saturating_sub(last_drops.1);
        last_drops = (state.dropped, state.decoder_dropped);
        assert!(advanced.elapsed().as_secs() < 15, "playback stalled");
        if !state.loaded || state.seeking || state.buffering || state.position < 0.25 {
            continue;
        }
        let position = state.position;
        if track.is_none() {
            assert!(state.duration > seconds.max(120) as f64 + 2.0);
            track =
                Some(player.attach_named(subtitle.to_str().ok_or("storage")?, "clock", "en")?);
            continue;
        }
        if let Some(expected) = target {
            if position < expected
                || position > expected + 1.0
                || state.subtitle_visible != (expected % 10.0 < 6.0)
            {
                continue;
            }
            seek_times.push(seek_start.elapsed().as_millis());
            target = None;
            advanced = Instant::now();
        } else {
            assert!(position + 0.1 >= prior, "unexpected rewind");
            if position > prior {
                advanced = Instant::now();
            }
        }
        prior = position;
        if position < 1.0 {
            continue;
        }
        assert!(state.decoder.starts_with("d3d11va"));
        assert!(
            state
                .tracks
                .iter()
                .any(|item| item.selected && item.kind == "sub" && Some(item.id) == track)
        );
        if continuous && position < seconds as f64 {
            if last_signal.elapsed() >= Duration::from_millis(750) {
                let signal = player.signal();
                measured_input |= signal.bytes_per_second.is_some_and(|speed| speed > 0);
                measured_buffer |= signal
                    .cache_end
                    .zip(last_end)
                    .is_some_and(|(end, prior)| end > prior);
                last_end = signal.cache_end;
                last_signal = Instant::now();
            }
            if let Some(sync) = state.avsync {
                samples += 1;
                let ms = sync.abs() * 1000.0;
                over_budget += usize::from(ms > 50.0);
                if ms > max_ms {
                    max_ms = ms;
                    max_at = position;
                    cache_at_peak = state.cache;
                }
            }
            let phase = position % 10.0;
            if (phase - 1.0).abs() > 0.15 && (phase - 6.0).abs() > 0.15 {
                let visible = (1.0..6.0).contains(&phase);
                shown += usize::from(visible);
                hidden += usize::from(!visible);
                mismatch += usize::from(visible != state.subtitle_visible);
            }
            continue;
        }
        steady_drops.get_or_insert(drops.0);
        if let Some(next) = seeks.next() {
            continuous = false;
            target = Some(next);
            seek_start = Instant::now();
            player.control(Control::Seek(next))?;
            continue;
        }
        let signal = player.signal();
        let first_clock_ms = first_clock_ms.expect("missing decoded clock");
        let max_seek_ms = seek_times.iter().copied().max().unwrap_or_default();
        println!("resolve_ms={resolve_ms} first_clock_ms={first_clock_ms} seeks_ms={seek_times:?}");
        println!(
            "fps={:?} display={:?} transfer={} first_drop={first_drop:?} steady_drops={steady_drops:?}",
            signal.fps, signal.display_hz, signal.transfer
        );
        println!(
            "video={}x{} codec={} decoder={} seconds={seconds} av_samples={samples} max_av_ms={max_ms:.3} peak_at={max_at:.2} cache_at_peak={cache_at_peak:.2} over_50={over_budget} buffering_samples={buffered} shown={shown} hidden={hidden} mismatch={mismatch} dropped={} decoder_dropped={} max_seek_ms={max_seek_ms}",
            state.width, state.height, state.codec, state.decoder, drops.0, drops.1
        );
        assert!(samples > 0 && shown > 0 && hidden > 0);
        assert!(measured_input, "missing input throughput");
        assert!(measured_buffer, "missing read-ahead progression");
        assert_eq!(mismatch, 0);
        assert!(max_ms <= 50.0);
        assert_eq!(steady_drops, Some(0));
        assert_eq!(seek_times.len(), 8);
        assert!(first_clock_ms <= 2000, "startup exceeded 2s");
        assert!(max_seek_ms <= 1000, "seek exceeded 1s");
        return player.control(Control::Stop);
    }
}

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

/// 重新解析并选中当前版本，避免把其他剪辑的档位算进切换。
#[cfg(windows)]
async fn active_version(
    source: &Source,
    secret: &str,
    key: &str,
    preferred: &str,
) -> Result<waveflow_core::sources::Version> {
    let Target::Network(_, _, versions) = source.resolve(secret, key, Some(preferred)).await?
    else {
        return Err("stream".into());
    };
    versions
        .into_iter()
        .find(|entry| entry.active)
        .ok_or_else(|| "missing".into())
}
