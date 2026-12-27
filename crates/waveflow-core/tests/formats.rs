#![cfg(windows)]

mod support;

use serde_json::json;
use std::{
    fs,
    path::Path,
    process::Command,
    thread,
    time::{Duration, Instant},
};
use support::Surface;
use waveflow_core::player::{Control, Player, Snapshot};

struct Format {
    name: &'static str,
    video: &'static str,
    audio: &'static str,
    subtitle: &'static str,
    channels: u32,
    options: &'static [&'static str],
}

/// 创建无版权素材、无声音内容的短片；测试封装与解码，不代表音响透传。
fn generate(folder: &Path, format: &Format) {
    let layout = if format.channels == 6 {
        "5.1"
    } else {
        "stereo"
    };
    let result = Command::new("ffmpeg")
        .current_dir(folder)
        .args([
            "-v",
            "error",
            "-nostdin",
            "-y",
            "-f",
            "lavfi",
            "-i",
            "testsrc2=size=1920x1080:rate=24:duration=9",
            "-f",
            "lavfi",
            "-i",
            &format!("anullsrc=cl={layout}:r=48000:d=9"),
            "-i",
            "fixture.srt",
            "-map",
            "0:v",
            "-map",
            "1:a",
            "-map",
            "2:s",
            "-c:v",
            format.video,
            "-g",
            "48",
        ])
        .args(format.options)
        .args([
            "-c:a",
            format.audio,
            "-c:s",
            format.subtitle,
            "-metadata:s:s:0",
            "language=zho",
            "-disposition:s:0",
            "default",
            &format!("{}.mkv", format.name),
        ])
        .status()
        .unwrap();
    assert!(result.success(), "fixture unavailable: {}", format.name);
}

/// 采样时保持 Win32 窗口正常派发事件，超时后停止而非无界等待。
fn wait_for(player: &mut Player, window: &Surface, accept: impl Fn(&Snapshot) -> bool) -> Snapshot {
    let start = Instant::now();
    loop {
        window.pump();
        thread::sleep(Duration::from_millis(25));
        let state = player.snapshot();
        assert!(
            !state.failed && start.elapsed() < Duration::from_secs(10),
            "{state:?}"
        );
        if state.loaded && !state.seeking && accept(&state) {
            return state;
        }
    }
}

/// 同一原生实例连续切换四种编码，核对选中音轨、字幕显隐和定位后的恢复。
#[test]
#[ignore = "需要 Windows、libmpv、FFmpeg 及支持 AV1 编码的 NVENC"]
fn formats() {
    let root = Path::new(env!("CARGO_MANIFEST_DIR"))
        .join("../../.local")
        .canonicalize()
        .unwrap();
    let temp = tempfile::tempdir_in(&root).unwrap();
    fs::write(temp.path().join("fixture.srt"),"1\n00:00:00,200 --> 00:00:02,500\nWaveFlow 1\n\n2\n00:00:05,000 --> 00:00:08,800\nWaveFlow 2\n").unwrap();
    let cases = [
        Format {
            name: "av1",
            video: "av1_nvenc",
            audio: "eac3",
            subtitle: "ass",
            channels: 6,
            options: &[
                "-vf",
                "format=p010le,setparams=color_primaries=bt2020:color_trc=smpte2084:colorspace=bt2020nc",
                "-preset",
                "p2",
            ],
        },
        Format {
            name: "vp9",
            video: "libvpx-vp9",
            audio: "libopus",
            subtitle: "srt",
            channels: 2,
            options: &["-deadline", "realtime", "-cpu-used", "8", "-threads", "4"],
        },
        Format {
            name: "mpeg2video",
            video: "mpeg2video",
            audio: "ac3",
            subtitle: "ass",
            channels: 6,
            options: &["-b:v", "5M"],
        },
        Format {
            name: "h264",
            video: "libx264",
            audio: "flac",
            subtitle: "srt",
            channels: 2,
            options: &["-preset", "ultrafast", "-threads", "4"],
        },
    ];
    for format in &cases {
        generate(temp.path(), format);
    }
    let window = Surface::new();
    let mut player = Player::new(&root.join("libmpv-2.dll"), Some(window.0 as usize)).unwrap();
    let mut report = Vec::new();
    for format in cases {
        let path = temp.path().join(format!("{}.mkv", format.name));
        let start = Instant::now();
        player.open(path.to_str().unwrap()).unwrap();
        let state = wait_for(&mut player, &window, |state| {
            state.position > 0.55 && state.subtitle_visible
        });
        let ready = start.elapsed().as_millis();
        let signal = player.signal();
        assert_eq!(signal.fps, Some(24.0));
        assert!(!signal.pixel_format.is_empty());
        assert!(!signal.audio_output.is_empty());
        assert!(signal.sample_rate.is_some());
        if format.name == "av1" {
            assert_eq!(signal.primaries, "bt.2020");
            assert_eq!(signal.transfer, "pq");
        }
        assert_eq!(state.codec, format.name);
        assert_eq!((state.width, state.height), (1920, 1080));
        assert!(state.position < 2.5);
        let audio = state
            .tracks
            .iter()
            .find(|track| track.kind == "audio" && track.selected)
            .unwrap();
        let sub = state
            .tracks
            .iter()
            .find(|track| track.kind == "sub" && track.selected)
            .unwrap();
        assert_eq!(audio.channels, Some(format.channels));
        assert_eq!(audio.codec, format.audio.trim_start_matches("lib"));
        assert_eq!(
            sub.codec,
            if format.subtitle == "srt" {
                "subrip"
            } else {
                "ass"
            }
        );
        player.control(Control::Pause(true)).unwrap();
        player.control(Control::Seek(3.4)).unwrap();
        wait_for(&mut player, &window, |state| {
            state.paused && (state.position - 3.4).abs() < 0.12 && !state.subtitle_visible
        });
        player.control(Control::Seek(6.0)).unwrap();
        wait_for(&mut player, &window, |state| {
            state.paused && (state.position - 6.0).abs() < 0.12 && state.subtitle_visible
        });
        player.control(Control::Pause(false)).unwrap();
        let resumed = wait_for(&mut player, &window, |state| {
            state.position > 6.8 && state.avsync.is_some()
        });
        assert!(resumed.subtitle_visible);
        let record = json!({"video":state.codec,"decoder":state.decoder,"audio":audio.codec,"signal":signal,
            "channels":audio.channels,"subtitle":sub.codec,"openTo550Ms":ready,
            "avMs":resumed.avsync.unwrap().abs()*1000.0,"decoderDropped":resumed.decoder_dropped,"dropped":resumed.dropped});
        println!("{record}");
        report.push(record);
    }
    player.control(Control::Stop).unwrap();
    fs::write(
        root.join("formats.json"),
        serde_json::to_vec(&report).unwrap(),
    )
    .unwrap();
}
