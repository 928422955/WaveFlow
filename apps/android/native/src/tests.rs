use super::originals::{playback_chapters, snapshot};
use super::sources::RemoteProgress;
use super::transfer::check_destination;
use super::*;

/// 恢复保留原设备和账号；不得跨协议、跨主机或导出基本认证信息。
#[test]
fn restore_only_matching_media_sessions() {
    let address = "https://example.org/media/";
    let mut library = MediaLibrary {
        source: Source {
            id: uuid::Uuid::new_v4().to_string(),
            name: "emby".into(),
            kind: Kind::Emby,
            endpoint: address.into(),
            account: "user1".into(),
            secured: true,
        },
        secret: "fixture".into(),
        logos: Default::default(),
        transcodes: Default::default(),
    };
    let data = library.session_data().unwrap();
    let first = restore_source("emby".into(), address.into(), data.clone()).unwrap();
    assert_eq!(first.download_scope(), library.download_scope());
    assert_eq!(first.source.id, library.source.id);
    assert!(restore_source("fn".into(), address.into(), data.clone()).is_err());
    assert!(restore_source("emby".into(), "https://other.org/".into(), data).is_err());
    library.source.account = "user2".into();
    assert_ne!(first.download_scope(), library.download_scope());
    library.source.kind = Kind::Dav;
    assert!(library.session_data().is_err());
}

/// 主动回退可同步，异端快进、同秒更新和换版必须阻止。
#[test]
fn compare_before_uploading_offline_progress() {
    let mut remote = RemoteProgress {
        version: Some("hd".into()),
        position: 50,
        duration: 100.0,
        finished: false,
        updated: Some("before".into()),
    };
    let local = LocalWatch {
        key: "video:movie".into(),
        version: "hd".into(),
        baseline: snapshot(&remote, "hd").unwrap(),
        position: 20,
        duration: 100,
        finished: false,
    };
    assert!(can_upload(&local, &remote));
    remote.updated = Some("later".into());
    assert!(!can_upload(&local, &remote));
    remote.position = 80;
    assert!(!can_upload(&local, &remote));
    remote.position = 20;
    assert!(acknowledged(&local, &remote).is_some());
    remote.version = Some("other".into());
    assert!(acknowledged(&local, &remote).is_none());
    remote.version = None;
    assert!(snapshot(&remote, "hd").is_none());
}

/// 同名目录与相似域名都不是原服务，不能携带认证头。
#[test]
fn restrict_transfer_to_library_root() {
    let base = "https://nas.example/media/";
    let valid = Url::parse("https://nas.example:443/media/Videos/1/stream").unwrap();
    assert!(check_destination(base, &valid).is_ok());
    for address in [
        "https://nas.example.net/media/",
        "https://nas.example:8443/media/",
        "http://nas.example/media/",
        "https://nas.example/media2/",
        "https://nas.example/media/../private/",
    ] {
        assert!(check_destination(base, &Url::parse(address).unwrap()).is_err());
    }
}

/// 服务端标记优先于展示名，时间无效的章节不得生成跳转按钮。
#[test]
fn chapter_marker_boundaries() {
    let body = serde_json::json!({
        "Chapters": [
            {"Name": "Chapter 1", "StartPositionTicks": 0, "MarkerType": "IntroStart"},
            {"Name": "IntroEnd", "StartPositionTicks": 125000000},
            {"Name": "Credits", "StartPositionTicks": -1},
            {"Name": "IntroStart"}
        ]
    });
    let chapters = playback_chapters(&body);
    assert_eq!(chapters.len(), 2);
    assert_eq!(chapters[0].title, "IntroStart");
    assert_eq!(chapters[1].second, 12);
}

/// 详情按版本标识关联音轨，不因缺失条目串到其他原片。
#[test]
fn movie_details_match_original_ids() {
    let body = serde_json::json!({
        "Name": "Sample", "Type": "Movie", "ImageTags": {"Logo": "tag_1"},
        "People": [{"Name": "Actor", "Type": "Actor", "Role": "Lead"}],
        "MediaSources": [
            {"Name": "Missing id"},
            {"Id": "one", "Container": "mkv"},
            {"Id": "two", "MediaStreams": [{"Type": "Audio", "Codec": "aac"}]}
        ]
    });
    let versions = original_versions(&body).unwrap();
    let info = sources::movie_details(&body, "video:demo".into(), versions, None);
    assert_eq!(info.versions.len(), 2);
    assert_eq!(info.media["one"].format, "MKV");
    assert_eq!(info.media["two"].audio[0].label, "AAC");
    assert_eq!(info.logo.as_deref(), Some("tag_1"));
    assert_eq!(info.people[0].role, "Lead");
    assert!(!info.entry.unwrap().folder);
}

/// 播放可回退到存在的第一版，下载绝不能把回退版本拼接进旧文件。
#[test]
fn download_requires_an_exact_active_version() {
    let body = serde_json::json!({"MediaSources": [{"Id": "original", "Size": 100}]});
    let (_, mut files) = sources::originals(&body).unwrap();
    let (mut original, size) = files.pop().unwrap();
    assert_eq!(size, Some(100));
    assert!(ensure_version(std::slice::from_ref(&original), "original").is_ok());
    assert!(ensure_version(std::slice::from_ref(&original), "removed").is_err());
    original.active = false;
    assert!(ensure_version(&[original], "original").is_err());
}
