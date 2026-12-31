use std::hint::black_box;
use std::path::Path;
use std::process::Command;
use std::thread::sleep;
use std::time::{Duration, Instant};
use waveflow_core::player::{Control, Player, Preview, Snapshot, SoundProfile};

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

/// 只用本地合成盘核对主片、花絮、单盘镜像及章节定位。
#[test]
#[ignore = "需要 WAVEFLOW_TEST_DISC 合成盘与本地 libmpv"]
fn disc_playback() {
    let Some(folder) = std::env::var_os("WAVEFLOW_TEST_DISC") else {
        return;
    };
    let root = Path::new(&folder);
    let engine = Path::new(env!("CARGO_MANIFEST_DIR"))
        .join("../../.local/libmpv-2.dll")
        .canonicalize()
        .unwrap();
    let mut player = Player::new(&engine, None).unwrap();
    for (name, version, active, count, duration, chapters) in [
        ("Film/BDMV/index.bdmv", None, "mpls:00007", 2, 25., 2),
        (
            "Film/BDMV/index.bdmv",
            Some("mpls:00008"),
            "mpls:00008",
            2,
            16.,
            1,
        ),
        (
            "Film/BDMV/PLAYLIST/00008.mpls",
            None,
            "mpls:00008",
            2,
            16.,
            1,
        ),
        ("Disc.iso", None, "mpls:00007", 1, 25., 2),
    ] {
        let location = waveflow_core::disc::location(&root.join(name), version).unwrap();
        player.open_with_pause(&location, true).unwrap();
        let loaded = until(&mut player, |snap| snap.loaded && snap.duration > 0.);
        assert!((loaded.duration - duration).abs() < 0.2, "{loaded:?}");
        let entries = player.disc_playlists();
        assert_eq!(entries.len(), count);
        assert_eq!(
            entries.iter().find(|entry| entry.active).unwrap().id,
            active
        );
        assert_eq!(player.chapters().len(), chapters);
        let mut preview = Preview::open(&engine, &location).unwrap();
        let early = preview.frame(2.).unwrap();
        let late = preview.frame(11.).unwrap();
        assert!(early.len() > 512 && early != late);
        player.control(Control::Seek(7.)).unwrap();
        until(&mut player, |snap| {
            !snap.seeking && (snap.position - 7.).abs() < 0.5
        });
    }
}

/// 检查复用同一引擎时增强开关不会影响下一次默认播放。
#[test]
#[ignore = "需要已校验的 libmpv，不打开声卡或显示器"]
fn picture_options_reset() {
    let engine = Path::new(env!("CARGO_MANIFEST_DIR"))
        .join("../../.local/libmpv-2.dll")
        .canonicalize()
        .unwrap();
    let player = Player::new(&engine, None).unwrap();
    let options = serde_json::from_str(
        r#"{"hqUpscale":true,"reduceBanding":true,"disableDeinterlace":true}"#,
    )
    .unwrap();
    player.configure_video(options).unwrap();
    let signal = player.signal();
    assert_eq!(signal.upscaler, "ewa_lanczossharp");
    assert!(signal.deband);
    assert_eq!(signal.deinterlace, "no");
    player.configure_video(Default::default()).unwrap();
    let reset = player.signal();
    assert_eq!(reset.upscaler, "lanczos");
    assert!(!reset.deband);
    assert_eq!(reset.deinterlace, "auto");
}

/// 只给本测试生成的单轨 MP4 添加轨道声明；不包含实际 RPU 或增强层数据。
fn tagged_container(source: &[u8], profile: u8) -> Vec<u8> {
    let mut bytes = source.to_vec();
    let mut end = 0;
    for kind in [
        b"moov", b"trak", b"mdia", b"minf", b"stbl", b"stsd", b"hvc1",
    ] {
        let index = bytes.windows(4).position(|entry| entry == kind).unwrap() - 4;
        let size = u32::from_be_bytes(bytes[index..index + 4].try_into().unwrap());
        end = index + size as usize;
        assert!(end <= bytes.len());
        bytes[index..index + 4].copy_from_slice(&(size + 32).to_be_bytes());
    }
    let mut record = [0u8; 32];
    record[3] = 32;
    record[4..8].copy_from_slice(if profile == 8 { b"dvvC" } else { b"dvcC" });
    record[8..13].copy_from_slice(&[
        1,
        0,
        profile << 1,
        if profile == 7 { 15 } else { 13 },
        if profile == 8 { 16 } else { 0 },
    ]);
    bytes.splice(end..end, record);
    bytes
}

/// 验证实际 libmpv 轨道属性而非从文件名猜测格式，切回无声明素材不残留旧标签。
#[test]
#[ignore = "需要已校验的 libmpv 和本机 FFmpeg，仅测试容器元数据"]
fn dynamic_range_tags() {
    let folder = tempfile::tempdir().unwrap();
    let plain = folder.path().join("Dolby.Vision.FEL.mp4");
    let result = Command::new("ffmpeg")
        .args(["-v", "error", "-f", "lavfi", "-i", "color=blue:s=320x180:d=2",
            "-pix_fmt", "yuv420p10le", "-c:v", "libx265", "-x265-params",
            "pools=2:log-level=error:colorprim=bt2020:transfer=smpte2084:colormatrix=bt2020nc:master-display=G(13250,34500)B(7500,3000)R(34000,16000)WP(15635,16450)L(10000000,1):max-cll=1000,400",
            "-vf", "setparams=color_primaries=bt2020:color_trc=smpte2084:colorspace=bt2020nc",
            "-tag:v", "hvc1", "-color_primaries", "bt2020", "-color_trc", "smpte2084", "-colorspace", "bt2020nc"])
        .arg(&plain).output().unwrap();
    assert!(
        result.status.success(),
        "{}",
        String::from_utf8_lossy(&result.stderr)
    );
    let base = std::fs::read(&plain).unwrap();
    let engine = Path::new(env!("CARGO_MANIFEST_DIR"))
        .join("../../.local/libmpv-2.dll")
        .canonicalize()
        .unwrap();
    let mut player = Player::new(&engine, None).unwrap();
    for profile in [5, 7, 8, 0] {
        let (media, expected) = if profile == 0 {
            (plain.clone(), "HDR10".to_owned())
        } else {
            let file = folder.path().join(format!("sample-{profile}.mp4"));
            std::fs::write(&file, tagged_container(&base, profile)).unwrap();
            (file, format!("Dolby Vision P{profile}"))
        };
        player.open(media.to_str().unwrap()).unwrap();
        until(&mut player, |state| state.loaded && state.position > 0.1);
        let signal = player.signal();
        assert_eq!(signal.dynamic_range, expected, "{signal:?}");
    }
}

/// 检查同一播放器跨声道选轨、关闭音效和还原延迟；全程无声卡输出。
#[test]
#[ignore = "需要已校验的 libmpv 和本机 FFmpeg，仅使用合成音轨"]
fn dialogue_track_changes() {
    let folder = tempfile::tempdir().unwrap();
    let clip = folder.path().join("tracks.mkv");
    let result = Command::new("ffmpeg")
        .args([
            "-v",
            "error",
            "-f",
            "lavfi",
            "-i",
            "color=s=320x180:d=15",
            "-f",
            "lavfi",
            "-i",
            "anullsrc=cl=5.1:r=48000",
            "-f",
            "lavfi",
            "-i",
            "anullsrc=cl=stereo:r=48000",
            "-f",
            "lavfi",
            "-i",
            "anullsrc=cl=7.1:r=48000",
            "-map",
            "0:v",
            "-map",
            "1:a",
            "-map",
            "2:a",
            "-map",
            "3:a",
            "-t",
            "15",
            "-c:v",
            "libx264",
            "-preset",
            "ultrafast",
            "-c:a",
            "flac",
        ])
        .arg(&clip)
        .output()
        .unwrap();
    assert!(
        result.status.success(),
        "{}",
        String::from_utf8_lossy(&result.stderr)
    );
    let engine = Path::new(env!("CARGO_MANIFEST_DIR"))
        .join("../../.local/libmpv-2.dll")
        .canonicalize()
        .unwrap();
    let mut player = Player::new(&engine, None).unwrap();
    player.open(clip.to_str().unwrap()).unwrap();
    until(&mut player, |state| state.loaded && state.position > 0.1);
    let action = serde_json::from_str(r#"{"type":"audioRoute","value":{"device":"auto","mode":"shared","channels":"stereo","profile":"voice","night":true,"delay":0.2}}"#).unwrap();
    player.control(action).unwrap();
    for (id, channels) in [(1, "5.1"), (2, "stereo"), (3, "7.1"), (2, "stereo")] {
        let previous = player.snapshot().position;
        if id != 1 {
            player.control(Control::Audio(id)).unwrap();
        }
        let state = until(&mut player, |state| {
            state.position > previous + 0.35 && !state.seeking
        });
        assert_eq!(state.audio_delay, 0.2);
        let signal = player.signal();
        assert_eq!(signal.audio_channels, channels, "{signal:?}");
        assert_eq!(signal.speakers, "stereo");
        assert_eq!(signal.sound_profile, SoundProfile::Voice);
        assert!(signal.night_mode);
    }
    let headphones = serde_json::from_str(r#"{"type":"audioRoute","value":{"device":"auto","mode":"shared","channels":"7.1","profile":"headphones","night":false,"delay":0}}"#).unwrap();
    player.control(headphones).unwrap();
    for (id, channels) in [(1, "5.1"), (3, "7.1"), (2, "stereo")] {
        let previous = player.snapshot().position;
        player.control(Control::Audio(id)).unwrap();
        until(&mut player, |state| {
            state.position > previous + 0.4 && !state.seeking
        });
        let signal = player.signal();
        assert_eq!(signal.audio_channels, channels);
        assert_eq!(signal.speakers, "stereo");
        assert_eq!(signal.sound_profile, SoundProfile::Headphones);
        assert!(!signal.night_mode);
    }
    let original = serde_json::from_str(r#"{"type":"audioRoute","value":{"device":"auto","mode":"shared","channels":"auto","profile":"original","night":false,"delay":0}}"#).unwrap();
    player.control(original).unwrap();
    assert_eq!(player.snapshot().audio_delay, 0.0);
    assert_eq!(player.signal().sound_profile, SoundProfile::Original);
    assert!(!player.signal().night_mode);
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

/// 索引字幕替换内核自动发现轨后，快照不能再返回已移除的旧轨 ID。
#[test]
#[ignore = "需要已校验的 libmpv 和本地生成的样片"]
fn index_sidecar_refreshes_track_cache() {
    let folder = Path::new(env!("CARGO_MANIFEST_DIR"))
        .join("../../.local")
        .canonicalize()
        .unwrap();
    let mut player = Player::new(&folder.join("libmpv-2.dll"), None).unwrap();
    player
        .open(folder.join("fixture/WaveFlow 01.mkv").to_str().unwrap())
        .unwrap();
    until(&mut player, |state| state.loaded && state.tracks.len() == 4);
    let original = folder.join("fixture/en.srt");
    let indexed = folder.join("fixture/zh.srt");
    let old_id = player
        .attach_named(original.to_str().unwrap(), "Sidecar", "en")
        .unwrap();
    until(&mut player, |state| {
        state.tracks.iter().any(|track| track.id == old_id)
    });
    let new_id = player.index_sidecar(&original, &indexed).unwrap();
    assert_ne!(old_id, new_id);
    let state = player.snapshot();
    assert!(
        state.tracks.iter().any(|track| track.id == new_id),
        "new track missing: {state:?}"
    );
    assert!(
        !state.tracks.iter().any(|track| track.id == old_id),
        "stale track returned after sub-remove: {state:?}"
    );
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
    let first_load = player.loaded_at().unwrap();
    player.control(Control::Stop).unwrap();
    let idle = player.snapshot();
    assert!(!idle.loaded && !idle.failed && !idle.frame_ready && idle.tracks.is_empty());
    assert!(player.loaded_at().is_none());
    let absent = folder.join("fixture/absent-synthetic-file.mkv");
    player
        .open_with_pause(absent.to_str().unwrap(), true)
        .unwrap();
    until(&mut player, |state| {
        state.failed && !state.loaded && !state.frame_ready
    });
    player
        .open_with_pause(
            folder.join("fixture/WaveFlow 01.mkv").to_str().unwrap(),
            true,
        )
        .unwrap();
    until(&mut player, |state| {
        state.loaded && state.paused && state.frame_ready
    });
    assert!(player.loaded_at().unwrap() > first_load);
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
