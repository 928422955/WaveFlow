use super::effects::equalizer;
use super::*;
use std::process::Command;

#[test]
#[ignore = "Windows local A/V and null output"]
fn live_audio_sequence() {
    let media = PathBuf::from(std::env::var_os("WINDIR").unwrap()).join(
        "SystemApps/Microsoft.Windows.CloudExperienceHost_cw5n1h2txyewy/media/oobe-intro.mp4",
    );
    let dll = Path::new(env!("CARGO_MANIFEST_DIR"))
        .join("../../.local/libmpv-2.dll")
        .canonicalize()
        .unwrap();
    let mut player = Player::new(&dll, None).unwrap();
    player
        .open_with_pause(media.to_str().unwrap(), true)
        .unwrap();
    let start = Instant::now();
    while !player.snapshot().loaded || player.read("audio-params/samplerate").is_empty() {
        assert!(start.elapsed() < Duration::from_secs(8));
        std::thread::sleep(Duration::from_millis(10));
    }
    let loaded = player.loaded_at();
    let file = tempfile::Builder::new().suffix(".srt").tempfile().unwrap();
    std::fs::write(file.path(), "1\n00:00:00,000 --> 00:00:02,000\nTesting\n").unwrap();
    let track = player
        .attach_named(file.path().to_str().unwrap(), "Test", "en")
        .unwrap();
    player.control(Control::Subtitle(track)).unwrap();
    for paused in [true, false] {
        player.control(Control::Pause(paused)).unwrap();
        let before = player.snapshot().position;
        let mut timings = Vec::new();
        for index in 0..30 {
            let enabled = index % 2 == 0;
            let route = AudioRoute {
                device: "auto".into(),
                eq: if enabled {
                    [0, 0, 0, 1, 2, 3, 2, 1, 0, 0]
                } else {
                    [0; 10]
                },
                replay_gain: enabled,
                ..Default::default()
            };
            let now = Instant::now();
            player.control(Control::AudioRoute(route)).unwrap();
            timings.push(now.elapsed().as_micros());
            assert_eq!(player.read("af").contains("@waveflow-eq:"), enabled);
            assert_eq!(
                player.read("replaygain"),
                if enabled { "track" } else { "no" }
            );
            std::thread::sleep(Duration::from_millis(15));
            let status = player.snapshot();
            assert!(!status.failed && status.paused == paused && !status.ended);
            assert_eq!(loaded, player.loaded_at());
        }
        let first = timings.remove(0);
        timings.sort();
        let status = player.snapshot();
        let delta = status.position - before;
        eprintln!(
            "audio paused={paused} first_us={first} hot_median_us={} delta={delta} avsync={:?}",
            timings[14], status.avsync
        );
        if paused {
            assert!(delta.abs() < 0.001);
        } else {
            assert!(delta > 0.1);
        }
    }
    let restored = player.snapshot().position;
    let settling = Instant::now();
    loop {
        let state = player.snapshot();
        assert!(
            !state.failed && !state.ended && settling.elapsed() < Duration::from_secs(3),
            "{state:?}"
        );
        if !state.seeking
            && !state.buffering
            && state.position > restored + 0.2
            && state.avsync.is_some_and(|offset| offset.abs() <= 0.1)
        {
            break;
        }
        std::thread::sleep(Duration::from_millis(10));
    }
    player.control(Control::Pause(true)).unwrap();
    let status = player.snapshot();
    assert!(
        status.paused && player.dialogue_clock(track).is_some(),
        "{status:?}"
    );
    assert!(player.dialogue_clock(track + 1).is_none());
    player.control(Control::Stop).unwrap();
    assert!(player.dialogue_clock(track).is_none());
}

#[test]
#[ignore = "Windows local A/V and null output"]
fn real_audio_clock_with_leveling() {
    let media = PathBuf::from(std::env::var_os("WINDIR").unwrap()).join(
        "SystemApps/Microsoft.Windows.CloudExperienceHost_cw5n1h2txyewy/media/oobe-intro.mp4",
    );
    let dll = Path::new(env!("CARGO_MANIFEST_DIR"))
        .join("../../.local/libmpv-2.dll")
        .canonicalize()
        .unwrap();
    let mut player = Player::new(&dll, None).unwrap();
    for level in [false, true] {
        player
            .open_with_pause(media.to_str().unwrap(), true)
            .unwrap();
        let opened = Instant::now();
        while !player.snapshot().loaded {
            assert!(opened.elapsed() < Duration::from_secs(8));
            std::thread::sleep(Duration::from_millis(10));
        }
        let route = AudioRoute {
            device: "auto".into(),
            profile: if level {
                SoundProfile::Level
            } else {
                SoundProfile::Original
            },
            replay_gain: level,
            eq: if level {
                [0, 0, 0, 0, 0, 3, 0, 0, 0, 0]
            } else {
                [0; 10]
            },
            ..Default::default()
        };
        player.control(Control::AudioRoute(route)).unwrap();
        assert_eq!(player.read("replaygain"), "no");
        assert_eq!(player.read("af").contains("@waveflow-level:"), level);
        let resumed = Instant::now();
        player.control(Control::Pause(false)).unwrap();
        let mut clock = None;
        let mut offsets = Vec::new();
        loop {
            let state = player.snapshot();
            assert!(!state.failed && resumed.elapsed() < Duration::from_secs(8));
            if state.position > 0.05 && clock.is_none() {
                clock = Some(resumed.elapsed());
            }
            if state.position > 0.6
                && let Some(offset) = state.avsync
            {
                offsets.push(offset.abs() * 1000.);
            }
            if state.position > 2.6 {
                break;
            }
            std::thread::sleep(Duration::from_millis(25));
        }
        assert!(offsets.len() > 20);
        offsets.sort_by(f64::total_cmp);
        let p95 = offsets[offsets.len() * 95 / 100];
        eprintln!(
            "level={level} clock_50ms={:?} avsync_p95_ms={p95:.2}",
            clock.unwrap()
        );
        assert!(p95 < 80.);
        player.control(Control::Stop).unwrap();
        assert!(!player.read("af").contains("@waveflow-"));
    }
}

#[test]
#[ignore = "local FFmpeg"]
fn pink_noise_and_step_levels() {
    let graph = equalizer(&[12; 10], 48000).unwrap();
    for signal in [
        "anoisesrc=color=pink:seed=73:duration=1:sample_rate=48000",
        "aevalsrc=sin(2*PI*1000*t)*(0.02+0.9*gte(t\\,0.5)):s=48000:d=1",
    ] {
        let output = Command::new("ffmpeg")
            .args([
                "-v", "error", "-f", "lavfi", "-i", signal, "-af", &graph, "-f", "f32le", "-",
            ])
            .output()
            .unwrap();
        assert!(
            output.status.success(),
            "{}",
            String::from_utf8_lossy(&output.stderr)
        );
        let samples: Vec<_> = output
            .stdout
            .chunks_exact(4)
            .map(|bytes| f32::from_le_bytes(bytes.try_into().unwrap()).abs())
            .collect();
        assert_eq!(samples.len(), 48000);
        assert!(
            samples
                .iter()
                .all(|sample| sample.is_finite() && *sample < 1.0)
        );
        let peak = |samples: &[f32]| samples.iter().copied().fold(0., f32::max);
        let first = peak(&samples[8000..22000]);
        let last = peak(&samples[32000..]);
        eprintln!("first peak={first:.3}, last peak={last:.3}");
        assert!(first > 0.001 && last > 0.001);
        if signal.starts_with("aevalsrc") {
            assert!(last > first * 5.);
        }
    }
}

#[test]
#[ignore = "local FFmpeg"]
fn frequency_response_and_headroom() {
    let curve = [0, 0, 0, 0, 0, 9, 0, 0, 0, 0];
    let graph = equalizer(&curve, 48000).unwrap();
    let measure = |frequency: u32| {
        let signal = format!("aevalsrc=0.9*sin(2*PI*{frequency}*t):d=0.2:s=48000");
        let output = Command::new("ffmpeg")
            .args([
                "-v", "error", "-f", "lavfi", "-i", &signal, "-af", &graph, "-f", "f32le", "-",
            ])
            .output()
            .unwrap();
        assert!(output.status.success());
        output.stdout[16000..]
            .chunks_exact(4)
            .map(|sample| f32::from_le_bytes(sample.try_into().unwrap()).abs())
            .fold(0.0, f32::max)
    };
    let mid = measure(1000);
    assert!(mid > measure(125) * 2.0 && mid < 1.0);
    assert!(!equalizer(&[4; 10], 16000).unwrap().contains("f=16000:"));
}

#[test]
#[ignore = "Windows system sound and local libmpv"]
fn real_audio_processing() {
    let path = PathBuf::from(std::env::var_os("WINDIR").unwrap()).join("Media/recycle.wav");
    let dll = Path::new(env!("CARGO_MANIFEST_DIR"))
        .join("../../.local/libmpv-2.dll")
        .canonicalize()
        .unwrap();
    let mut player = Player::new(&dll, None).unwrap();
    player
        .open_with_pause(path.to_str().unwrap(), true)
        .unwrap();
    for _ in 0..100 {
        if player.snapshot().loaded && !player.read("audio-params/samplerate").is_empty() {
            break;
        }
        std::thread::sleep(Duration::from_millis(20));
    }
    assert!(player.snapshot().loaded);
    let route = AudioRoute {
        device: "auto".into(),
        profile: SoundProfile::Bass,
        night: true,
        replay_gain: true,
        eq: [0, 0, 0, 0, 0, 4, 0, 0, 0, 0],
        ..Default::default()
    };
    player.control(Control::AudioRoute(route)).unwrap();
    let filters = player.read("af");
    assert!(
        filters.contains("@waveflow-eq:") && filters.contains("@waveflow-night:"),
        "{filters}"
    );
    assert_eq!(player.read("replaygain"), "track");
    player.reset_output().unwrap();
    assert!(!player.read("af").contains("@waveflow-"));
    assert_eq!(player.read("replaygain"), "no");
}
