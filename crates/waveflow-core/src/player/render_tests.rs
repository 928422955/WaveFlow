#[path = "../../tests/support/mod.rs"]
mod support;

use super::*;
use std::fs;
use std::process::Command;
use support::Surface;

#[test]
#[ignore = "Windows hidden GPU rotation and FFmpeg"]
fn live_framing_reset() {
    let temp = tempfile::tempdir().unwrap();
    let video = temp.path().join("frame.mkv");
    let status=Command::new("ffmpeg").args(["-v","error","-f","lavfi","-i","color=gray:s=1280x720:d=3,drawbox=x=0:y=0:w=640:h=720:color=white:t=fill,drawbox=x=0:y=0:w=50:h=720:color=black:t=fill","-c:v","ffv1"]).arg(&video).status().unwrap();
    assert!(status.success());
    let surface = Surface::new();
    let mut player = open_video(0, &surface, &video);
    let change = |player: &mut Player, zoom: f64, rotation: i32, crop: u8| {
        let action=serde_json::from_value(serde_json::json!({"type":"framing","value":{"zoom":zoom,"panX":0.0,"panY":0.0,"rotate":rotation,"cropX":crop,"cropY":crop}})).unwrap();
        player.control(action)
    };
    let sample = |player: &Player, name: &str| {
        for _ in 0..10 {
            surface.pump();
            std::thread::sleep(Duration::from_millis(20));
        }
        eprintln!(
            "crop={} rotate={} view={}x{}",
            player.read("video-crop"),
            player.read("video-rotate"),
            player.read("dwidth"),
            player.read("dheight")
        );
        let frame = temp.path().join(name);
        player
            .run(&["screenshot-to-file", frame.to_str().unwrap(), "window"])
            .unwrap();
        let pixels = Command::new("ffmpeg")
            .args(["-v", "error", "-i"])
            .arg(frame)
            .args(["-pix_fmt", "gray", "-f", "rawvideo", "-"])
            .output()
            .unwrap()
            .stdout;
        assert_eq!(pixels.len(), 1280 * 720);
        let values = [
            pixels[360 * 1280 + 20],
            pixels[100 * 1280 + 640],
            pixels[620 * 1280 + 640],
        ];
        eprintln!("{name}: {values:?}");
        values
    };
    let original = sample(&player, "before.png");
    assert!(original[0] < 10);
    change(&mut player, 1., 0, 8).unwrap();
    assert!(sample(&player, "cropped.png")[0] > 235);
    change(&mut player, 1.2, 90, 0).unwrap();
    let rotated = sample(&player, "rotated.png");
    assert!(rotated[1] > 235 && rotated[2] < 170, "{rotated:?}");
    assert!(change(&mut player, 10., 91, 60).is_err());
    change(&mut player, 1., 0, 0).unwrap();
    assert_eq!(sample(&player, "reset.png"), original);
    assert!(player.snapshot().paused);
    drop(player);
    let portrait = temp.path().join("portrait.mp4");
    let encoded = temp.path().join("encoded.mp4");
    assert!(
        Command::new("ffmpeg")
            .args(["-v", "error", "-i"])
            .arg(video)
            .args(["-c:v", "libx264", "-preset", "ultrafast"])
            .arg(&encoded)
            .status()
            .unwrap()
            .success()
    );
    assert!(
        Command::new("ffmpeg")
            .args(["-v", "error", "-display_rotation:v:0", "90", "-i"])
            .arg(encoded)
            .args(["-c", "copy"])
            .arg(&portrait)
            .status()
            .unwrap()
            .success()
    );
    let mut player = open_video(0, &surface, &portrait);
    let initial = sample(&player, "portrait.png");
    assert!(initial[1].abs_diff(initial[2]) > 90);
    let rotation = player.snapshot().source_rotation;
    assert!(matches!(rotation, 90 | 270), "{rotation}");
    change(&mut player, 1., 90, 0).unwrap();
    let landscape = sample(&player, "landscape.png");
    assert!(landscape[1].abs_diff(landscape[2]) < 10);
    assert_eq!(player.snapshot().source_rotation, rotation);
    change(&mut player, 1., 0, 0).unwrap();
    assert_eq!(sample(&player, "restored.png"), initial);
}

fn open_video(strength: u8, surface: &Surface, video: &Path) -> Player {
    let dll = Path::new(env!("CARGO_MANIFEST_DIR"))
        .join("../../.local/libmpv-2.dll")
        .canonicalize()
        .unwrap();
    let mut player = Player::new(&dll, Some(surface.0 as usize)).unwrap();
    player.configure_shaders(strength, Vec::new());
    player
        .open_with_pause(video.to_str().unwrap(), true)
        .unwrap();
    let start = Instant::now();
    loop {
        surface.pump();
        let state = player.snapshot();
        assert!(!state.failed && start.elapsed() < Duration::from_secs(8));
        if state.frame_ready {
            break;
        }
        std::thread::sleep(Duration::from_millis(20));
    }
    assert!(!player.shader_failed());
    player
}

fn render(strength: u8, surface: &Surface, video: &Path, frame: &Path) -> Vec<u8> {
    let player = open_video(strength, surface, video);
    edge_pixels(&player, frame)
}

fn edge_pixels(player: &Player, frame: &Path) -> Vec<u8> {
    player
        .run(&["screenshot-to-file", frame.to_str().unwrap(), "window"])
        .unwrap();
    let pixels = Command::new("ffmpeg")
        .args(["-v", "error", "-i"])
        .arg(frame)
        .args([
            "-vf",
            "crop=16:1:632:360",
            "-pix_fmt",
            "gray",
            "-f",
            "rawvideo",
            "-",
        ])
        .output()
        .unwrap();
    assert!(
        pixels.status.success(),
        "{}",
        String::from_utf8_lossy(&pixels.stderr)
    );
    assert_eq!(pixels.stdout.len(), 16);
    pixels.stdout
}

#[test]
#[ignore = "Windows hidden GPU subtitle rendering and FFmpeg"]
fn caption_colors_follow_override_policy() {
    let temp = tempfile::tempdir().unwrap();
    let video = temp.path().join("blank.mkv");
    let status = Command::new("ffmpeg")
        .args([
            "-v",
            "error",
            "-f",
            "lavfi",
            "-i",
            "color=c=black:s=1280x720:d=10",
            "-c:v",
            "ffv1",
        ])
        .arg(&video)
        .status()
        .unwrap();
    assert!(status.success());
    let plain = temp.path().join("plain.srt");
    let styled = temp.path().join("styled.ass");
    fs::write(&plain, "1\n00:00:00,000 --> 00:00:09,000\nPlain caption\n").unwrap();
    fs::write(&styled, caption_tests::STYLED).unwrap();
    let surface = Surface::new();
    let mut player = open_video(0, &surface, &video);
    let text = player
        .attach_named(plain.to_str().unwrap(), "SRT", "eng")
        .unwrap();
    let ass = player
        .attach_named(styled.to_str().unwrap(), "ASS", "eng")
        .unwrap();
    for (track, force, green) in [(text, false, false), (ass, false, true), (ass, true, false)] {
        player.control(Control::Subtitle(track)).unwrap();
        let action=serde_json::from_value(serde_json::json!({"type":"subStyle","value":{
            "font":"WaveFlow Missing Font","color":"#ff0000","bold":false,"outline":1.0,"border":"#000000",
            "shadow":"#000000","offset":0,"background":"#00000000","force":force
        }})).unwrap();
        player.control(action).unwrap();
        let target = player.snapshot().position + 0.25;
        player.control(Control::Pause(false)).unwrap();
        let start = Instant::now();
        while player.snapshot().position < target {
            surface.pump();
            assert!(start.elapsed() < Duration::from_secs(5));
            std::thread::sleep(Duration::from_millis(10));
        }
        player.control(Control::Pause(true)).unwrap();
        let frame = temp.path().join(format!("caption-{track}-{force}.png"));
        player
            .run(&["screenshot-to-file", frame.to_str().unwrap(), "window"])
            .unwrap();
        let image = Command::new("ffmpeg")
            .args(["-v", "error", "-i"])
            .arg(frame)
            .args(["-pix_fmt", "rgb24", "-f", "rawvideo", "-"])
            .output()
            .unwrap();
        assert!(image.status.success());
        let red_pixels = image
            .stdout
            .chunks_exact(3)
            .filter(|pixel| pixel[0] > 160 && pixel[1] < 40)
            .count();
        let green_pixels = image
            .stdout
            .chunks_exact(3)
            .filter(|pixel| pixel[1] > 160 && pixel[0] < 40)
            .count();
        eprintln!("track={track} force={force} red={red_pixels} green={green_pixels}");
        if green {
            assert!(green_pixels > 100 && red_pixels < 10);
        } else {
            assert!(red_pixels > 100 && green_pixels < 10);
        }
    }
}

#[test]
#[ignore = "Windows hidden GPU output and FFmpeg"]
fn sharpen_edge_contrast() {
    let temp = tempfile::tempdir().unwrap();
    let video = temp.path().join("edge.mkv");
    let generated = Command::new("ffmpeg")
        .args([
            "-v",
            "error",
            "-f",
            "lavfi",
            "-i",
            "color=c=0x505050:s=1280x720:d=3,drawbox=x=640:y=0:w=640:h=720:color=0xaaaaaa:t=fill",
            "-c:v",
            "ffv1",
        ])
        .arg(&video)
        .status()
        .unwrap();
    assert!(generated.success());
    let surface = Surface::new();
    let mut live = open_video(0, &surface, &video);
    for mode in ["bt.2390", "spline", "auto"] {
        live.control(Control::ToneMapping(mode.into())).unwrap();
        assert_eq!(live.read("tone-mapping"), mode);
    }
    assert!(
        live.control(Control::ToneMapping("unknown".into()))
            .is_err()
    );
    let position = live.snapshot().position;
    let original_frame = edge_pixels(&live, &temp.path().join("before.png"));
    live.preview_shaders(80, vec![]).unwrap();
    let after = edge_pixels(&live, &temp.path().join("after.png"));
    assert!(after[8].abs_diff(after[7]) > original_frame[8].abs_diff(original_frame[7]) + 8);
    live.preview_shaders(10, vec![]).unwrap();
    let soft = edge_pixels(&live, &temp.path().join("soft.png"));
    assert!(soft[8].abs_diff(soft[7]) + 8 < after[8].abs_diff(after[7]));
    let status = live.snapshot();
    assert!(status.paused && (status.position - position).abs() < 0.001);
    let opened = live.loaded_at();
    for paused in [true, false] {
        live.control(Control::Pause(paused)).unwrap();
        let start = live.snapshot().position;
        for strength in 1..=30 {
            live.preview_shaders(strength, vec![]).unwrap();
            surface.pump();
            std::thread::sleep(Duration::from_millis(15));
            let state = live.snapshot();
            assert!(state.paused == paused && !state.failed && !state.ended);
            assert_eq!(live.loaded_at(), opened);
            assert_eq!(live.signal().sharpen, strength);
        }
        let delta = live.snapshot().position - start;
        if paused {
            assert!(delta.abs() < 0.001);
        } else {
            assert!(delta > 0.1);
        }
    }
    drop(live);
    let contrast = |pixels: Vec<u8>| {
        eprintln!("edge={pixels:?}");
        pixels[8].abs_diff(pixels[7])
    };
    let original = contrast(render(
        0,
        &surface,
        &video,
        &temp.path().join("original.png"),
    ));
    let sharp = contrast(render(80, &surface, &video, &temp.path().join("sharp.png")));
    assert!(sharp > original + 8, "original={original} sharp={sharp}");
}
