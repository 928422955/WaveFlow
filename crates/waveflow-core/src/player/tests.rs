use super::*;
use std::process::Command;

#[test]
fn shader_cache_reuses_only_valid_directories() {
    let temp = tempfile::tempdir().unwrap();
    let directory = temp.path().join("着色器 缓存");
    assert_eq!(shader_directory(Path::new("relative")), None);
    assert_eq!(shader_directory(&directory), directory.to_str());
    let file = directory.join("sample");
    std::fs::write(&file, b"existing").unwrap();
    assert_eq!(shader_directory(&directory), directory.to_str());
    assert_eq!(shader_directory(&file), None);
    assert_eq!(shader_directory(&file.join("nested")), None);
    assert_eq!(std::fs::read(&file).unwrap(), b"existing");
}

/// 测量稳定区间的峰值，不经扬声器输出，也不将合成测试信号落盘。
fn filtered_peak(amplitude: f32) -> f32 {
    let signal = format!("aevalsrc={amplitude}*sin(2*PI*1000*t):s=48000:d=1");
    let output = Command::new("ffmpeg")
        .args(["-v", "error", "-f", "lavfi", "-i", &signal])
        .args(["-af", NIGHT_FILTER, "-f", "f32le", "-"])
        .output()
        .unwrap();
    assert!(output.status.success());
    assert_eq!(output.stdout.len(), 48000 * 4);
    output.stdout[24000 * 4..]
        .chunks_exact(4)
        .map(|bytes| f32::from_le_bytes(bytes.try_into().unwrap()).abs())
        .fold(0.0, f32::max)
}

/// 夜间模式保留低电平信号，衰减高电平信号，不能以整体降低音量代替。
#[test]
#[ignore = "需要本机 FFmpeg 的 acompressor 滤镜"]
fn night_mode_dynamics() {
    let quiet = filtered_peak(0.02);
    let loud = filtered_peak(0.8);
    assert!((quiet - 0.02).abs() < 0.001, "quiet={quiet}");
    assert!((0.1..0.24).contains(&loud), "loud={loud}");
}

/// 轨道元数据不能改变原生浮层的排版或注入 ASS 事件。
#[test]
fn diagnostics_strip_ass_tags() {
    let data = diagnostic_osd(&[["帧率".into(), "24 fps\n{\\pos(1,2)}".into()]]);
    assert_eq!(data.lines().count(), 3);
    assert_eq!(data.matches(r"\p1").count(), 1);
    assert!(data.contains("24 fps"));
    assert!(!data.contains(r"\pos(1,2)"));
}

/// 只有一条无标签的普通字幕可以兜底选中，不能越过强制、显式语言和已选轨。
#[test]
fn subtitle_fallback_is_narrow() {
    let mut track = Track {
        id: 7,
        stream_index: None,
        external: false,
        calibrated: false,
        kind: "sub".into(),
        lang: "und".into(),
        title: String::new(),
        selected: false,
        forced: false,
        codec: "subrip".into(),
        channels: None,
    };
    assert_eq!(unlabelled_subtitle(std::slice::from_ref(&track)), Some(7));
    assert_eq!(unlabelled_subtitle(&[track.clone(), track.clone()]), None);
    track.forced = true;
    assert_eq!(unlabelled_subtitle(std::slice::from_ref(&track)), None);
    track.forced = false;
    track.lang = "eng".into();
    assert_eq!(unlabelled_subtitle(std::slice::from_ref(&track)), None);
    track.lang.clear();
    track.selected = true;
    assert_eq!(unlabelled_subtitle(&[track]), None);
}
