use std::hint::black_box;
use std::path::Path;
use std::thread::sleep;
use std::time::{Duration, Instant};
use waveflow_core::player::{Control, Player, Preview, Snapshot};

/// 等待原生状态切换，超时只报告非敏感诊断数据。
fn until(player: &mut Player, ready: impl Fn(&Snapshot) -> bool) -> Snapshot {
    let deadline = Instant::now() + Duration::from_secs(8);
    loop {
        let state = player.snapshot();
        if ready(&state) {
            return state;
        }
        assert!(Instant::now() < deadline, "{state:?}");
        sleep(Duration::from_millis(40));
    }
}

/// 外挂允许卸载再挂载，不能移除内嵌字幕或删除用户文件。
#[test]
#[ignore = "需要已校验的 libmpv 和本地生成的样片"]
fn remove_external_subtitle() {
    let folder = Path::new(env!("CARGO_MANIFEST_DIR"))
        .join("../../.local")
        .canonicalize()
        .unwrap();
    let mut player = Player::new(&folder.join("libmpv-2.dll"), None).unwrap();
    player
        .open(folder.join("fixture/WaveFlow 01.mkv").to_str().unwrap())
        .unwrap();
    until(&mut player, |state| state.loaded && state.tracks.len() == 4);
    assert!(player.control(Control::RemoveSubtitle(1)).is_err());
    let path = folder.join("fixture/en.srt");
    for _ in 0..2 {
        let id = player
            .attach_named(path.to_str().unwrap(), "Test", "en")
            .unwrap();
        until(&mut player, |state| {
            state
                .tracks
                .iter()
                .any(|track| track.external && track.id == id)
        });
        player.control(Control::RemoveSubtitle(id)).unwrap();
        until(&mut player, |state| state.tracks.len() == 4);
        assert!(player.control(Control::RemoveSubtitle(id)).is_err());
        assert!(path.is_file());
    }
}

/// 独立于桌面窗口验证真实解码、字幕时轴、轨道与异常恢复。
#[test]
#[ignore = "需要已校验的 libmpv 和本地生成的样片"]
fn native_playback() {
    let folder = Path::new(env!("CARGO_MANIFEST_DIR"))
        .join("../../.local")
        .canonicalize()
        .unwrap();
    let mut player = Player::new(&folder.join("libmpv-2.dll"), None).unwrap();
    let path = folder.join("fixture/WaveFlow 01.mkv");
    player
        .open(folder.join("missing.mkv").to_str().unwrap())
        .unwrap();
    until(&mut player, |state| state.failed);
    player.open(path.to_str().unwrap()).unwrap();
    let loaded = until(&mut player, |state| state.loaded && state.position > 0.5);
    assert_eq!(loaded.width, 1280);
    assert!(loaded.subtitle_visible);
    assert_eq!(loaded.tracks.len(), 4);
    player.control(Control::SecondarySubtitle(2)).unwrap();
    let dual = until(&mut player, |snap| snap.secondary_subtitle == 2);
    assert!(
        dual.tracks
            .iter()
            .any(|track| track.kind == "sub" && track.id == 1 && track.selected)
    );
    assert!(player.control(Control::SecondarySubtitle(1)).is_err());
    assert!(
        player
            .control(Control::AudioDevice("missing-device".into()))
            .is_err()
    );
    player.control(Control::SecondarySubtitle(0)).unwrap();
    player.control(Control::SubEnabled(false)).unwrap();
    let hidden = player.snapshot();
    assert!(!hidden.sub_enabled && !hidden.subtitle_visible);
    assert!(
        hidden
            .tracks
            .iter()
            .any(|track| track.kind == "sub" && track.selected)
    );
    player.control(Control::SubEnabled(true)).unwrap();
    player.control(Control::SubPosition(84.0)).unwrap();
    player.control(Control::Scale(1.25)).unwrap();
    let restored = player.snapshot();
    assert!(restored.subtitle_visible);
    assert_eq!(restored.sub_position, 84.0);
    assert_eq!(restored.sub_scale, 1.25);
    let chapters = player.chapters();
    assert_eq!(chapters.len(), 3);
    assert_eq!(chapters[1].title, "The harbour");
    assert!((chapters[1].time - 10.0).abs() < 0.05);
    player.control(Control::Pause(true)).unwrap();
    player.control(Control::Seek(14.0)).unwrap();
    until(&mut player, |state| {
        !state.seeking
            && state.paused
            && (state.position - 14.0).abs() < 0.1
            && !state.subtitle_visible
    });
    player.control(Control::Subtitle(2)).unwrap();
    player.control(Control::Audio(2)).unwrap();
    player.control(Control::Seek(18.0)).unwrap();
    let result = until(&mut player, |state| {
        !state.seeking && state.subtitle_visible && (state.position - 18.0).abs() < 0.1
    });
    assert_eq!(
        result
            .tracks
            .iter()
            .filter(|track| track.id == 2 && track.selected)
            .count(),
        2
    );
    player.control(Control::FrameForward).unwrap();
    let advanced = until(&mut player, |state| {
        state.paused && !state.seeking && state.position > result.position + 0.02
    });
    assert!((advanced.position - result.position - 1.0 / 24.0).abs() < 0.01);
    player.control(Control::FrameBack).unwrap();
    until(&mut player, |state| {
        state.paused && !state.seeking && (state.position - result.position).abs() < 0.01
    });
    player.control(Control::Stop).unwrap();
    assert!(!player.snapshot().loaded);
}

/// 在首帧保持暂停，模拟等待续播决定；恢复静音设置并放行后时钟必须正常推进。
#[test]
#[ignore = "需要本地 libmpv 与静音样片"]
fn hold_before_resume() {
    let folder = Path::new(env!("CARGO_MANIFEST_DIR"))
        .join("../../.local")
        .canonicalize()
        .unwrap();
    let mut player = Player::new(&folder.join("libmpv-2.dll"), None).unwrap();
    player
        .open_with_pause(
            folder.join("fixture/WaveFlow 01.mkv").to_str().unwrap(),
            true,
        )
        .unwrap();
    let initial = until(&mut player, |state| state.loaded && !state.seeking);
    assert!(initial.paused && initial.position < 0.1);
    sleep(Duration::from_millis(340));
    assert!(player.snapshot().position < 0.1);
    player.control(Control::Mute(true)).unwrap();
    player.control(Control::Pause(false)).unwrap();
    let playing = until(&mut player, |state| state.position > 0.5);
    assert!(playing.muted && !playing.paused);
}

/// 暂停时反复切换音轨、字幕后立即精确定位；要求轨道和显隐均恢复，不只看时钟。
#[test]
#[ignore = "需要本地 libmpv 与静音样片"]
fn switch_and_seek() {
    let folder = Path::new(env!("CARGO_MANIFEST_DIR"))
        .join("../../.local")
        .canonicalize()
        .unwrap();
    let mut player = Player::new(&folder.join("libmpv-2.dll"), None).unwrap();
    player
        .open(folder.join("fixture/WaveFlow 01.mkv").to_str().unwrap())
        .unwrap();
    until(&mut player, |state| {
        state.position > 0.5 && state.subtitle_visible
    });
    player.control(Control::Pause(true)).unwrap();
    let mut timings = Vec::new();
    for round in 0..60 {
        let track = if round % 2 == 0 { 2 } else { 1 };
        let target = [18.0, 14.0, 6.0, 26.0, 21.0, 10.0][round % 6];
        let expected = !(13.0..16.0).contains(&target) && target < 25.0;
        let start = Instant::now();
        if round % 4 < 2 {
            player.control(Control::Subtitle(track)).unwrap();
            player.control(Control::Audio(track)).unwrap();
        } else {
            player.control(Control::Audio(track)).unwrap();
            player.control(Control::Subtitle(track)).unwrap();
        }
        player.control(Control::Seek(target)).unwrap();
        loop {
            let state = player.snapshot();
            if state.paused
                && !state.seeking
                && (state.position - target).abs() < 0.12
                && state.subtitle_visible == expected
                && state
                    .tracks
                    .iter()
                    .filter(|item| item.selected && item.id == track)
                    .count()
                    == 2
            {
                timings.push(start.elapsed().as_millis());
                break;
            }
            assert!(
                start.elapsed() < Duration::from_secs(3),
                "round={round} target={target} state={state:?}"
            );
            sleep(Duration::from_millis(2));
        }
    }
    timings.sort_unstable();
    println!(
        "{}",
        serde_json::json!({"operations":timings.len(),"p50Ms":timings[30],"p95Ms":timings[57]})
    );
}

/// 固定静音样片上测量状态读取、开片和定位延迟，单独输出可比较的分位数。
#[test]
#[ignore = "需要本地 libmpv 与静音样片"]
fn performance() {
    let folder = Path::new(env!("CARGO_MANIFEST_DIR"))
        .join("../../.local")
        .canonicalize()
        .unwrap();
    let path = folder.join("fixture/WaveFlow 01.mkv");
    let mut player = Player::new(&folder.join("libmpv-2.dll"), None).unwrap();
    let start = Instant::now();
    player.open(path.to_str().unwrap()).unwrap();
    until(&mut player, |state| {
        state.loaded && state.width > 0 && state.position > 0.0
    });
    let opened = start.elapsed().as_millis();
    player.control(Control::Pause(true)).unwrap();
    until(&mut player, |state| state.paused);
    let mut snapshots = Vec::new();
    for _ in 0..500 {
        let before = Instant::now();
        black_box(player.snapshot());
        snapshots.push(before.elapsed().as_micros());
    }
    snapshots.sort_unstable();
    let mut seek_times = Vec::new();
    for target in [12.0, 23.0, 4.0, 17.0, 8.0] {
        let before = Instant::now();
        player.control(Control::Seek(target)).unwrap();
        loop {
            let state = player.snapshot();
            if !state.seeking && (state.position - target).abs() < 0.1 {
                break;
            }
            assert!(before.elapsed() < Duration::from_secs(5));
            sleep(Duration::from_millis(2));
        }
        seek_times.push(before.elapsed().as_millis());
    }
    println!(
        "{}",
        serde_json::json!({"openToClockMs":opened,"snapshotP50us":snapshots[250],"snapshotP95us":snapshots[475],"seekMs":seek_times})
    );
}

/// 同一预览实例的两个时间点必须解码出不同的真实帧。
#[test]
#[ignore = "需要本地 libmpv 与生成样片"]
fn preview_frames() {
    let folder = Path::new(env!("CARGO_MANIFEST_DIR"))
        .join("../../.local")
        .canonicalize()
        .unwrap();
    let mut preview = Preview::open(
        &folder.join("libmpv-2.dll"),
        folder.join("fixture/WaveFlow 01.mkv").to_str().unwrap(),
    )
    .unwrap();
    let first = preview.frame(2.0).unwrap();
    let second = preview.frame(15.0).unwrap();
    assert!(first.len() > 512 && first != second);
    assert!(preview.frame(f64::INFINITY).is_err());
}
