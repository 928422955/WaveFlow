use super::*;

use super::quality::playback_samples;
use std::fs;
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
