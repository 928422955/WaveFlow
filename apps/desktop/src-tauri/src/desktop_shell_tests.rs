use super::desktop_shell::*;

#[test]
fn restores_in_visible_work_area_at_new_dpi() {
    let saved = Placement {
        monitor: "old".into(),
        x: 1800.,
        y: -300.,
        width: 1180.,
        height: 760.,
        maximized: true,
    };
    let area = WorkArea {
        left: -1600,
        top: 0,
        width: 1600,
        height: 940,
        scale: 1.25,
    };
    assert_eq!(fit(&saved, area), (-1475, 0, 1475, 940));
    let small = WorkArea {
        width: 800,
        height: 580,
        scale: 2.,
        ..area
    };
    assert_eq!(fit(&saved, small), (-1600, 0, 800, 580));
}

#[test]
fn tray_only_intercepts_an_ordinary_close_when_available() {
    assert!(!hide_on_close(true, true, true));
    assert!(!hide_on_close(true, false, false));
    assert!(!hide_on_close(false, false, true));
    assert!(hide_on_close(true, false, true));
}

#[test]
fn associates_only_supported_media_without_setting_defaults() {
    let hooks = include_str!("../associations.nsh");
    let config: serde_json::Value =
        serde_json::from_str(include_str!("../tauri.conf.json")).unwrap();
    assert_eq!(
        config["bundle"]["windows"]["nsis"]["installerHooks"],
        "associations.nsh"
    );
    assert!(!hooks.contains("UserChoice"));
    assert!(hooks.contains("OpenWithProgids"));
    assert!(hooks.contains(r#""$INSTDIR\${MAINBINARYNAME}.exe" "%1""#));
    let registered = hooks
        .lines()
        .filter_map(|line| line.trim().strip_prefix("!insertmacro ${action} "))
        .collect::<Vec<_>>();
    assert_eq!(registered, EXTENSIONS);
}

#[test]
fn accepts_ordered_local_files_and_disc_folders() {
    let directory = tempfile::tempdir().unwrap();
    let root = directory.path();
    let disc = root.join("蓝光 1/BDMV");
    std::fs::create_dir_all(disc.join("PLAYLIST")).unwrap();
    std::fs::create_dir_all(disc.join("STREAM")).unwrap();
    let files = [
        root.join("第 1 集.MKV"),
        root.join("ep 2.mp4"),
        disc.join("index.bdmv"),
        disc.join("PLAYLIST/00001.mpls"),
    ];
    for path in &files {
        std::fs::write(path, []).unwrap();
    }
    let paths = launch_media([
        files[0].clone(),
        files[1].clone(),
        files[1].clone(),
        root.join("蓝光 1"),
        files[3].clone(),
        root.to_owned(),
    ]);
    assert_eq!(
        paths
            .into_iter()
            .map(std::path::PathBuf::from)
            .collect::<Vec<_>>(),
        files
    );
}

#[test]
fn opens_real_local_video_but_not_remote_paths() {
    let video = std::path::PathBuf::from(std::env::var_os("WINDIR").unwrap()).join(
        "SystemApps/Microsoft.Windows.CloudExperienceHost_cw5n1h2txyewy/media/oobe-intro.mp4",
    );
    if video.is_file() {
        let expected = video.display().to_string();
        let paths = launch_media([
            video.clone(),
            video,
            "\\\\external.invalid\\share\\movie.mkv".into(),
            "missing.mp4".into(),
        ]);
        assert_eq!(paths, [expected]);
    }
}
