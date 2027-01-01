#![cfg(windows)]
use std::{
    fs,
    path::{Path, PathBuf},
    process::Command,
    thread,
    time::{Duration, Instant},
};
use waveflow_core::player::{Control, Player, Snapshot};

fn until(player: &mut Player, ready: impl Fn(&Snapshot) -> bool) -> Snapshot {
    let start = Instant::now();
    loop {
        let state = player.snapshot();
        if ready(&state) {
            return state;
        }
        assert!(
            !state.failed && start.elapsed() < Duration::from_secs(5),
            "{state:?}"
        );
        thread::sleep(Duration::from_millis(15));
    }
}

#[test]
#[ignore = "Windows real video and FFmpeg"]
fn real_sidecar_roundtrip() {
    let source = PathBuf::from(std::env::var_os("WINDIR").unwrap()).join(
        "SystemApps/Microsoft.Windows.CloudExperienceHost_cw5n1h2txyewy/media/oobe-intro.mp4",
    );
    let dll = Path::new(env!("CARGO_MANIFEST_DIR"))
        .join("../../.local/libmpv-2.dll")
        .canonicalize()
        .unwrap();
    let temp = tempfile::tempdir().unwrap();
    let mut player = Player::new(&dll, None).unwrap();
    player
        .open_with_pause(source.to_str().unwrap(), true)
        .unwrap();
    until(&mut player, |state| {
        state.loaded
            && state
                .tracks
                .iter()
                .any(|track| track.kind == "audio" && track.selected)
    });
    player.control(Control::AudioDelay(0.2)).unwrap();
    let corrupt = temp.path().join("broken.flac");
    fs::write(&corrupt, b"invalid").unwrap();
    assert!(player.attach_audio(&corrupt).is_err());
    assert!(player.control(Control::Audio(9999)).is_err());
    assert!(
        player
            .attach_audio(&temp.path().join("missing.ac3"))
            .is_err()
    );
    let intact = player.snapshot();
    assert!(
        intact
            .tracks
            .iter()
            .any(|track| track.kind == "audio" && track.selected && !track.external)
    );
    assert_eq!(intact.audio_delay, 0.2);
    for (ext, codec) in [
        ("aac", "copy"),
        ("m4a", "copy"),
        ("ac3", "ac3"),
        ("dts", "dca"),
        ("flac", "flac"),
    ] {
        let path = temp.path().join(format!("配音.zh.{ext}"));
        let mut ffmpeg = Command::new("ffmpeg");
        ffmpeg.args(["-v", "error"]);
        if codec == "copy" {
            ffmpeg.arg("-i").arg(&source).args(["-map", "0:a:0"]);
        } else {
            ffmpeg.args([
                "-f",
                "lavfi",
                "-i",
                "sine=frequency=660:sample_rate=48000:duration=5",
                "-ac",
                "1",
            ]);
        }
        assert!(
            ffmpeg
                .args(["-c:a", codec, "-strict", "-2"])
                .arg(&path)
                .status()
                .unwrap()
                .success()
        );
        let id = player.mount_audio(&path, false, -0.3).unwrap();
        let inactive = player.snapshot();
        assert!(
            inactive
                .tracks
                .iter()
                .any(|track| track.kind == "audio" && track.selected && !track.external)
        );
        assert_eq!(inactive.audio_delay, 0.2);
        assert_eq!(player.attach_audio(&path).unwrap(), id);
        let active = until(&mut player, |state| {
            state
                .tracks
                .iter()
                .any(|track| track.external && track.id == id && track.selected)
        });
        assert_eq!(
            active
                .tracks
                .iter()
                .filter(|track| track.kind == "audio")
                .count(),
            2
        );
        assert!(active.paused);
        assert_eq!(active.audio_delay, -0.3);
        assert!(
            active
                .tracks
                .iter()
                .any(|track| track.id == id && track.external && track.lang == "zh")
        );
        player.control(Control::AudioDelay(-0.4)).unwrap();
        player.control(Control::Speed(1.25)).unwrap();
        player.control(Control::Seek(1.0)).unwrap();
        until(&mut player, |state| !state.seeking && state.position > 0.9);
        player.control(Control::Audio(1)).unwrap();
        assert_eq!(player.snapshot().audio_delay, 0.2);
        player.control(Control::Audio(id)).unwrap();
        assert_eq!(player.snapshot().audio_delay, -0.4);
        player.remove_audio(id).unwrap();
        let original = until(&mut player, |state| {
            state.tracks.iter().all(|track| !track.external)
        });
        assert!(
            original
                .tracks
                .iter()
                .any(|track| track.id == 1 && track.selected)
        );
        assert!(original.paused && original.speed == 1.25 && original.position > 0.9);
        assert!(path.exists());
        assert!(player.remove_audio(1).is_err());
    }
    let path = temp.path().join("配音.zh.flac");
    let id = player.mount_audio(&path, true, 0.7).unwrap();
    assert_eq!(player.snapshot().audio_delay, 0.7);
    player
        .open_with_pause(source.to_str().unwrap(), true)
        .unwrap();
    let next = until(&mut player, |state| {
        state.loaded && !state.tracks.is_empty()
    });
    assert!(next.tracks.iter().all(|track| !track.external));
    assert_eq!(next.audio_delay, 0.);
    assert!(player.remove_audio(id).is_err());
    assert!(path.exists());
}
