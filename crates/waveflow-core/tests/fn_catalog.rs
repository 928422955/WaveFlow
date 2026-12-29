use std::{collections::HashSet, path::PathBuf};
#[cfg(windows)]
use std::{
    env, fs,
    path::Path,
    time::{Duration, Instant},
};
#[cfg(windows)]
use waveflow_core::{
    player::{Control, Player},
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
