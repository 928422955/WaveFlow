#![cfg(windows)]
mod support;
use std::{
    fs,
    path::Path,
    process::Command,
    thread,
    time::{Duration, Instant},
};
use support::Surface;
use waveflow_core::player::{Control, Player};

#[test]
#[ignore = "Windows real video with D3D11"]
fn live_shader_rollback() {
    let dll = Path::new(env!("CARGO_MANIFEST_DIR"))
        .join("../../.local/libmpv-2.dll")
        .canonicalize()
        .unwrap();
    let media = std::path::PathBuf::from(std::env::var_os("WINDIR").unwrap()).join(
        "SystemApps/Microsoft.Windows.CloudExperienceHost_cw5n1h2txyewy/media/oobe-intro.mp4",
    );
    let temp = tempfile::tempdir().unwrap();
    let looped = temp.path().join("looped.mp4");
    assert!(
        Command::new("ffmpeg")
            .args(["-v", "error", "-stream_loop", "5", "-i"])
            .arg(media)
            .args(["-c", "copy"])
            .arg(&looped)
            .status()
            .unwrap()
            .success()
    );
    let surface = Surface::new();
    let mut player = Player::new(&dll, Some(surface.0 as usize)).unwrap();
    let valid = temp.path().join("good.glsl");
    let invalid = temp.path().join("bad.glsl");
    for (path, body) in [
        (&valid, "HOOKED_tex(HOOKED_pos)"),
        (&invalid, "INVALID_TOKEN"),
    ] {
        fs::write(
            path,
            format!("//!HOOK MAIN\n//!BIND HOOKED\nvec4 hook() {{return {body};}}"),
        )
        .unwrap();
    }
    player
        .open_with_pause(looped.to_str().unwrap(), true)
        .unwrap();
    let start = Instant::now();
    while !player.snapshot().frame_ready {
        surface.pump();
        assert!(start.elapsed() < Duration::from_secs(8));
        thread::sleep(Duration::from_millis(15));
    }
    player.control(Control::Mute(true)).unwrap();
    let loaded = player.loaded_at();
    for paused in [true, false] {
        player.control(Control::Pause(paused)).unwrap();
        let before = player.snapshot().position;
        let mut timings = vec![];
        for strength in 1..=30 {
            let begin = Instant::now();
            player
                .preview_shaders(strength, vec![valid.clone()])
                .unwrap();
            surface.pump();
            timings.push(begin.elapsed().as_micros());
            thread::sleep(Duration::from_millis(12));
            let state = player.snapshot();
            assert_eq!(player.loaded_at(), loaded);
            assert!(
                !state.failed && state.paused == paused && player.signal().sharpen == strength,
                "paused={paused} strength={strength} position={} failed={} reverted={}",
                state.position,
                state.failed,
                player.preview_reverted()
            );
        }
        let first = timings.remove(0);
        timings.sort();
        eprintln!(
            "paused={paused} first submit {first}us hot median {}us",
            timings[14]
        );
        let delta = player.snapshot().position - before;
        assert!(if paused {
            delta.abs() < 0.001
        } else {
            delta > 0.1
        });
        if paused {
            player
                .preview_shaders(77, vec![valid.clone(), invalid.clone()])
                .unwrap();
            let until = Instant::now();
            while !player.preview_reverted() {
                surface.pump();
                thread::sleep(Duration::from_millis(16));
                assert!(player.snapshot().paused && until.elapsed() < Duration::from_secs(3));
            }
            assert_eq!(player.signal().sharpen, 30);
            assert_eq!(player.signal().shader_count, 1);
            assert!(!player.custom_shaders_rejected());
        }
    }
}

#[test]
#[ignore = "Windows real local video and hidden GPU output"]
fn real_video_shader_recovery() {
    let dll = Path::new(env!("CARGO_MANIFEST_DIR"))
        .join("../../.local/libmpv-2.dll")
        .canonicalize()
        .unwrap();
    let media = std::path::PathBuf::from(std::env::var_os("WINDIR").unwrap()).join(
        "SystemApps/Microsoft.Windows.CloudExperienceHost_cw5n1h2txyewy/media/oobe-intro.mp4",
    );
    let temp = tempfile::tempdir().unwrap();
    let surface = Surface::new();
    let mut player = Player::new(&dll, Some(surface.0 as usize)).unwrap();
    for broken in [false, true] {
        let shader = temp.path().join(format!("trial-{broken}.glsl"));
        let body = if broken {
            "INVALID_TOKEN"
        } else {
            "HOOKED_tex(HOOKED_pos)"
        };
        fs::write(
            &shader,
            format!("//!HOOK MAIN\n//!BIND HOOKED\nvec4 hook() {{ return {body}; }}"),
        )
        .unwrap();
        player.configure_shaders(40, vec![shader.clone()]);
        player
            .open_with_pause(media.to_str().unwrap(), true)
            .unwrap();
        player.control(Control::Mute(true)).unwrap();
        player.control(Control::Pause(false)).unwrap();
        let start = Instant::now();
        loop {
            surface.pump();
            thread::sleep(Duration::from_millis(20));
            let state = player.snapshot();
            assert!(
                !state.failed && start.elapsed() < Duration::from_secs(8),
                "{state:?}"
            );
            if state.frame_ready && state.position > 0.6 {
                let signal = player.signal();
                eprintln!(
                    "{}x{} {} {} {} sharp={} shaders={} failed={}",
                    state.width,
                    state.height,
                    state.codec,
                    state.decoder,
                    state.renderer,
                    signal.sharpen,
                    signal.shader_count,
                    signal.shader_failed
                );
                assert_eq!(state.width, 4500);
                assert_eq!(signal.shader_failed, broken);
                assert_eq!(player.custom_shaders_rejected(), broken);
                assert_eq!(signal.shader_count, usize::from(!broken));
                assert_eq!(signal.sharpen, 40);
                break;
            }
        }
        player.control(Control::Stop).unwrap();
        player.configure_shaders(0, vec![]);
    }
}
