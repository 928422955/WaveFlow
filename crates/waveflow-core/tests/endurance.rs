#![cfg(windows)]

mod support;
use support::Surface;

use serde::Serialize;
use std::{
    env, fs,
    mem::size_of,
    path::Path,
    thread,
    time::{Duration, Instant, SystemTime, UNIX_EPOCH},
};
use waveflow_core::player::{Control, Player};
use windows_sys::Win32::System::{
    ProcessStatus::{GetProcessMemoryInfo, PROCESS_MEMORY_COUNTERS},
    Threading::GetCurrentProcess,
};

#[derive(Default, Serialize)]
#[serde(rename_all = "camelCase")]
struct Metrics {
    elapsed_seconds: u64,
    playback_seconds: f64,
    samples: u64,
    cycles: u64,
    av_samples: u64,
    av_over_50ms: u64,
    max_av_ms: f64,
    subtitle_checks: u64,
    subtitle_mismatch: u64,
    dropped: u64,
    decoder_dropped: u64,
    working_set_mb: Vec<usize>,
    decoder: String,
    complete: bool,
}

/// 工作集仅采样本进程，不能代表独立显存或整个桌面应用占用。
fn memory() -> usize {
    let mut stats = PROCESS_MEMORY_COUNTERS::default();
    unsafe {
        GetProcessMemoryInfo(
            GetCurrentProcess(),
            &mut stats,
            size_of::<PROCESS_MEMORY_COUNTERS>() as u32,
        );
    }
    stats.WorkingSetSize / 1024 / 1024
}

/// 读取墙钟秒数，支持指定绝对停止时间以避免跨越用户授权窗口。
fn epoch() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .unwrap()
        .as_secs()
}

/// 在已知的字幕窗口内验证状态，对显示和隐藏边界各留 150 毫秒采样余量。
fn expected_subtitle(time: f64, continuous: bool) -> Option<bool> {
    if continuous {
        let index = (time / 10.0).floor() as u64;
        let phase = time % 10.0;
        let begin = 1.0 + (index % 3) as f64;
        let end = 6.0 + (index % 2) as f64;
        if (phase - begin).abs() < 0.15 || (phase - end).abs() < 0.15 {
            return None;
        }
        return Some(phase > begin && phase < end);
    }
    if (1.0..12.7).contains(&time) || (13.3..15.7).contains(&time) || (16.3..23.5).contains(&time) {
        return Some(!(13.0..=16.0).contains(&time));
    }
    None
}

/// 重复开片或持续播放静音 4K Main 10 样片，单独记录累计丢帧与工作集。
#[test]
#[ignore = "需要已生成的 4K NVENC 静音样片和 D3D11 设备"]
fn gpu_endurance() {
    let root = Path::new(env!("CARGO_MANIFEST_DIR"))
        .join("../../.local")
        .canonicalize()
        .unwrap();
    let seconds = env::var("WAVEFLOW_GPU_SECONDS")
        .ok()
        .and_then(|value| value.parse::<u64>().ok())
        .unwrap_or(120);
    assert!((15..=14400).contains(&seconds));
    let deadline = env::var("WAVEFLOW_STOP_EPOCH")
        .ok()
        .and_then(|value| value.parse::<u64>().ok())
        .unwrap_or(epoch() + seconds + 20);
    let continuous = env::var("WAVEFLOW_TIMELINE").as_deref() == Ok("1");
    let report = root.join(if continuous {
        "timeline.json"
    } else {
        "gpu-endurance.json"
    });
    let start = Instant::now();
    let window = Surface::new();
    let mut player = Player::new(&root.join("libmpv-2.dll"), Some(window.0 as usize)).unwrap();
    let path = root.join(if continuous { "timeline.mkv" } else { "4k.mkv" });
    let mut stats = Metrics::default();
    let mut checkpoint = 0;
    let mut advanced = Instant::now();
    let mut prior = 0.0;
    let mut finished = 0.0;
    let mut previous_drops = (0, 0);
    player.open(path.to_str().unwrap()).unwrap();
    while start.elapsed().as_secs() < seconds && epoch() < deadline {
        window.pump();
        thread::sleep(Duration::from_millis(200));
        let state = player.snapshot();
        assert!(!state.failed);
        assert!(
            advanced.elapsed() < Duration::from_secs(10),
            "clock stalled"
        );
        if !state.loaded || state.seeking || state.position < 0.05 {
            continue;
        }
        if state.position > prior {
            advanced = Instant::now();
        }
        prior = state.position;
        stats.elapsed_seconds = start.elapsed().as_secs();
        stats.playback_seconds = finished + state.position;
        stats.samples += 1;
        if state.position > 0.8 {
            assert!(
                state
                    .tracks
                    .iter()
                    .any(|track| track.kind == "sub" && track.selected),
                "no active subtitle track at {:.3}s",
                state.position
            );
            assert!(
                state.decoder.contains("d3d11va") && state.codec == "hevc" && state.width == 3840
            );
            stats.decoder.clone_from(&state.decoder);
        }
        if let Some(sync) = state.avsync
            && state.position > 1.0
            && !state.ended
        {
            let ms = sync.abs() * 1000.0;
            stats.av_samples += 1;
            stats.max_av_ms = stats.max_av_ms.max(ms);
            stats.av_over_50ms += u64::from(ms > 50.0);
        }
        if let Some(expected) = expected_subtitle(state.position, continuous) {
            stats.subtitle_checks += 1;
            stats.subtitle_mismatch += u64::from(state.subtitle_visible != expected);
        }
        stats.dropped += state.dropped.saturating_sub(previous_drops.0);
        stats.decoder_dropped += state.decoder_dropped.saturating_sub(previous_drops.1);
        previous_drops = (state.dropped, state.decoder_dropped);
        if stats.elapsed_seconds >= checkpoint {
            stats.working_set_mb.push(memory());
            fs::write(&report, serde_json::to_vec(&stats).unwrap()).unwrap();
            checkpoint = stats.elapsed_seconds + 30;
        }
        if state.ended {
            assert!(!continuous, "unexpected end of timeline");
            finished += state.position;
            stats.cycles += 1;
            prior = 0.0;
            previous_drops = (0, 0);
            player.open(path.to_str().unwrap()).unwrap();
        }
    }
    player.control(Control::Stop).unwrap();
    stats.complete = stats.elapsed_seconds >= seconds.saturating_sub(2);
    fs::write(report, serde_json::to_vec(&stats).unwrap()).unwrap();
    println!("{}", serde_json::to_string(&stats).unwrap());
    assert!(
        stats.elapsed_seconds >= seconds.saturating_sub(2)
            && stats.av_samples > 20
            && stats.subtitle_checks > 20
    );
    assert!(stats.av_over_50ms * 100 < stats.av_samples);
    assert!(stats.av_samples * 10 > stats.samples * 9);
    assert!(stats.playback_seconds >= seconds as f64 * 0.95);
    assert_eq!(stats.subtitle_mismatch, 0);
}
