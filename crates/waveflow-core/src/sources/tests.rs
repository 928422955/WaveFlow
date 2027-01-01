use super::*;
#[cfg(feature = "desktop")]
use axum::{Json, Router, routing::get};
use serde_json::json;
use std::fs;
#[cfg(feature = "desktop")]
use tokio::net::TcpListener;

/// 第二页含重复和不展示的条目，末页不足一页，海报必须与保留下来的影片逐一对应。
#[cfg(feature = "desktop")]
#[tokio::test]
async fn directory_metadata_survives_page_filtering() {
    let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
    let source = Source {
        id: "fixture".into(),
        name: "fixture".into(),
        account: "test".into(),
        endpoint: format!("http://{}/", listener.local_addr().unwrap()),
        secured: false,
        kind: Kind::Jellyfin,
    };
    let router = Router::new().route(
        "/Items",
        get(
            |query: axum::extract::Query<std::collections::HashMap<String, String>>| async move {
                let start = query
                    .get("StartIndex")
                    .map_or(0, |value| value.parse::<usize>().unwrap());
                let limit = query["Limit"].parse::<usize>().unwrap();
                let rows = (start..(start + limit).min(1003))
                    .map(|index| {
                        json!({
                            "Type": if index == 235 { "Audio" } else { "Movie" },
                            "Id": if index == 200 { "199".to_string() } else { index.to_string() },
                            "Name": format!("电影 {index}"),
                            "ImageTags": {"Primary": format!("tag{index}")}
                        })
                    })
                    .collect::<Vec<_>>();
                Json(json!({"TotalRecordCount":1003,"Items":rows}))
            },
        ),
    );
    let server = tokio::spawn(async move { axum::serve(listener, router).await.unwrap() });
    let items = source.media_items("", "folder:films").await.unwrap();
    server.abort();
    assert_eq!(items.len(), 1001);
    let expected = (0..1003).filter(|index| !matches!(index, 200 | 235));
    for (item, index) in items.iter().zip(expected) {
        assert_eq!(item.key, format!("video:{index}"));
        let feature = item.feature.as_ref().unwrap();
        assert_eq!(feature.tags[0], format!("tag{index}"));
    }
}

/// 从真实的目录解析入口验证，不能在连播判重之前丢掉同集的其他剪辑或番外。
#[cfg(feature = "desktop")]
#[tokio::test]
async fn episode_identity() {
    let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
    let endpoint = format!("http://{}/", listener.local_addr().unwrap());
    let router = Router::new().route(
        "/Shows/show/Episodes",
        get(|| async {
            Json(json!({"TotalRecordCount":3,"Items":[
                {"Type":"Episode","Id":"one","IndexNumber":2,"Name":"海风"},
                {"Type":"Episode","Id":"two","IndexNumber":2,"Name":"海风"},
                {"Type":"Episode","Id":"extra","IndexNumber":2,"Name":"番外：海风"}
            ]}))
        }),
    );
    let server = tokio::spawn(async move { axum::serve(listener, router).await.unwrap() });
    for kind in [Kind::Jellyfin, Kind::Emby, Kind::Fn] {
        let source = Source {
            id: "fixture".into(),
            name: "fixture".into(),
            account: "test".into(),
            endpoint: endpoint.clone(),
            secured: false,
            kind,
        };
        let rows = source.media_items("", "season:show:s1").await.unwrap();
        let keys: Vec<_> = rows.iter().map(|item| item.key.as_str()).collect();
        assert_eq!(keys, ["video:one", "video:two", "video:extra"]);
    }
    server.abort();
}

/// 只传播已校验的电影编号，不将剧集、损坏数据或其他服务字段送入归组逻辑。
#[test]
fn movie_identifiers() {
    let mut item = serde_json::json!({"Type":"Movie","ProviderIds":{
        "IMDb":"tt1234567","Tmdb":32,"Other":"ignored"
    }});
    let ids = Feature::from_item(&item).movie_ids.unwrap();
    assert_eq!(ids.imdb.as_deref(), Some("tt1234567"));
    assert_eq!(ids.tmdb, Some(32));
    item["CollectionName"] = serde_json::json!("Harbour");
    assert_eq!(
        Feature::from_item(&item).film_set.as_deref(),
        Some("Harbour")
    );
    item["Type"] = serde_json::json!("Series");
    let series = Feature::from_item(&item);
    assert_eq!(series.show_ids, Some(ids));
    assert!(series.movie_ids.is_none() && series.film_set.is_none());
    item["Type"] = serde_json::json!("Episode");
    assert!(Feature::from_item(&item).show_ids.is_none());
    assert!(Feature::from_item(&item).movie_ids.is_none());
    assert!(MovieIds::parse([("imdb", "tt0000000"), ("tmdb", "0")]).is_none());
    assert!(MovieIds::parse([("imdb", "tt1234567/path"), ("tmdb", "-7")]).is_none());
    assert!(MovieIds::parse([("tmdb", "32"), ("Tmdb", "78")]).is_none());
}

/// 续播列表支持独立单集；错片、整剧、无明确版本的多版本记录一律跳过。
#[cfg(feature = "desktop")]
#[test]
fn progress_shelf_items() {
    let mut episode = json!({
        "Id":"ep2","Type":"Episode","SeriesId":"show","SeasonId":"season1",
        "Name":"Alpha","IndexNumber":2,"RunTimeTicks":300000000,
        "UserData":{"PlaybackPositionTicks":70000000}
    });
    let entry = Source::progress_item(&episode, None).unwrap();
    assert_eq!(entry.detail, "#02");
    assert_eq!(
        entry.feature.unwrap().season_key.as_deref(),
        Some("season:show:season1")
    );
    assert!(Source::progress_item(&episode, Some("ep3")).is_none());
    episode["Type"] = json!("Series");
    assert!(Source::progress_item(&episode, None).is_none());
    episode["Type"] = json!("Movie");
    episode["MediaSources"] = json!([{"Id":"first"},{"Id":"second"}]);
    assert!(Source::progress_item(&episode, None).is_none());
    episode["UserData"] = json!({"Played":true,"MediaSourceId":"first"});
    assert!(
        Source::progress_item(&episode, Some("ep2"))
            .unwrap()
            .feature
            .unwrap()
            .remote
            .unwrap()
            .finished
    );
}

/// 剧名和季号与显示标题分开取，单个文件或普通目录不展示堆叠。
#[test]
fn series_context() {
    let episode = Feature::from_item(
        &json!({"Type":"Episode","SeriesName":"Sample","ParentIndexNumber":3,"Name":"#02"}),
    );
    assert_eq!(episode.series_name.as_deref(), Some("Sample"));
    assert_eq!(episode.season_number, Some(3));
    for (kind, count, expected) in [
        ("Series", 1, None),
        ("Series", 5, Some(5)),
        ("Folder", 9, None),
    ] {
        assert_eq!(
            Feature::from_item(&json!({"Type":kind,"ChildCount":count})).parts,
            expected
        );
    }
}

/// 影片优先使用年份，集号零仍是有效的特别篇编号。
#[test]
fn display_year_or_episode() {
    let item = json!({"IndexNumber":0, "ProductionYear":2014, "PremiereDate":"2015-02-03"});
    assert_eq!(item_detail(&item, "Movie"), "2014");
    assert_eq!(item_detail(&item, "Episode"), "#00");
    assert_eq!(
        item_detail(&json!({"PremiereDate":"2020-02-03"}), "Series"),
        "2020"
    );
    assert_eq!(item_detail(&json!({"ProductionYear":0}), "Movie"), "");
}

/// 验证时间单位、多版本归属以及播放会话不进入 WebView。
#[test]
fn remote_progress_is_version_scoped() {
    let mut body = json!({
        "MediaSources":[{"Id":"A","RunTimeTicks":900_000_000}],"PlaySessionId":"hidden","Genres":["Drama"],
        "RunTimeTicks":90_000_000,"UserData":{"PlaybackPositionTicks":123_400_000}
    });
    let feature = Feature::from_item(&body);
    assert_eq!(feature.genres, ["Drama"]);
    let remote = feature.remote.unwrap();
    assert_eq!(remote.position, 12);
    assert_eq!(remote.duration, 90.0);
    assert_eq!(remote.version.as_deref(), Some("A"));
    body["UserData"] = json!({"Played":true});
    assert!(RemoteProgress::parse(&body).unwrap().finished);
    body["MediaSources"] = json!([{"Id":"B"},{"Id":"A"}]);
    assert!(RemoteProgress::parse(&body).is_none());
    let (_, versions) = choose_version(&body, None).unwrap();
    assert!(!serde_json::to_string(&versions).unwrap().contains("hidden"));
}

/// 不向界面暴露服务器原路径、会话、其他版本轨道或直链。
#[test]
fn safe_media_info() {
    let body = json!({"MediaSources":[{"Id":"A"},{"Id":"B"}],"Path":"C:\\Media\\other.mkv",
        "MediaStreams":[{"Type":"Audio","Codec":"aac"}]});
    let source = json!({"Path":"/volume1/private/Harbour.mkv","MediaStreams":[
        {"Type":"Video","BitDepth":10,"VideoRangeType":"HDR10","RealFrameRate":23.976},
        {"Type":"Audio","Language":"eng","Codec":"truehd","ChannelLayout":"7.1","SampleRate":48000},
        {"Type":"Subtitle","DisplayTitle":"中文"}]});
    let info = media_info(&body, &source);
    assert_eq!(info.filename.as_deref(), Some("Harbour.mkv"));
    assert_eq!(info.bit_depth, Some(10));
    assert_eq!(info.range.as_deref(), Some("HDR10"));
    assert_eq!(info.audio, ["eng · TRUEHD · 7.1 · 48 kHz"]);
    assert_eq!(info.subtitles, ["中文"]);
    let other = media_info(
        &body,
        &json!({"Path":"https://example.org/video?key=private"}),
    );
    assert!(other.filename.is_none() && other.audio.is_empty());
    assert_eq!(
        display_names(&json!([{"Name":"Studio A"},"Studio A","Studio B"])),
        ["Studio A", "Studio B"]
    );
}

/// 只转交无凭据的画质参数，视频轨提供编码，优先读整个媒体源的码率。
#[test]
fn version_metadata() {
    let body = json!({"MediaSources":[{"Id":"A","Bitrate":8560000,"MediaStreams":[
        {"Type":"Audio","Codec":"aac"},{"Type":"Video","Width":3840,"Height":1920,"Codec":"hevc","BitRate":8000000}
    ]}]});
    let (_, versions) = choose_version(&body, None).unwrap();
    let first = &versions[0];
    assert_eq!((first.width, first.height), (Some(3840), Some(1920)));
    assert_eq!(first.bitrate, Some(8560000));
    assert_eq!(first.codec.as_deref(), Some("HEVC"));
}

/// 版本列表顺序变更后仍应按 ID 选中；缺失时回退并返回真实选中状态。
#[test]
fn stable_version_selection() {
    let body = json!({"MediaSources":[{"Id":"A"},{"Id":"B","DisplayTitle":"Director"}]});
    let (selected, versions) = choose_version(&body, Some("B")).unwrap();
    assert_eq!(selected["Id"], "B");
    assert!(versions[1].active && !versions[0].active);
    assert_eq!(choose_version(&body, Some("removed")).unwrap().0["Id"], "A");
    assert!(choose_version(&json!({"MediaSources":[]}), None).is_err());
}

/// 同前缀不同集号、非字幕文件和跨站路径都不能纳入候选。
#[test]
fn dav_subtitles_bound_to_video() {
    let root = endpoint("https://example.org/dav/", true).unwrap();
    let sidecar = dav_sidecar(&root, "S01E1", "S01E1.zh-Hans.srt").unwrap();
    assert_eq!(sidecar.lang, "zh-hans");
    for href in [
        "S01E10.zh.srt",
        "S01E1.nfo",
        "../S01E1.ass",
        "https://other.example/S01E1.ass",
    ] {
        assert!(dav_sidecar(&root, "S01E1", href).is_none());
    }
}

/// 排除内嵌轨、图片轨和未标明类型的轨道，保留真实索引。
#[test]
fn external_text_only() {
    let body = json!({"Id":"stream-A","MediaStreams":[
        {"Type":"Subtitle","Index":1,"IsExternal":false,"Codec":"srt"},
        {"Type":"Subtitle","Index":2,"IsExternal":true,"Codec":"pgssub"},
        {"Type":"Subtitle","Index":8,"IsExternal":true,"Codec":"subrip","Language":"zho"}
    ]});
    let subtitles = fn_subtitles("https://example.org/api/", "film", &body);
    assert_eq!(subtitles.len(), 1);
    assert_eq!(
        subtitles[0].urls[0].path(),
        "/api/Videos/film/stream-A/Subtitles/8/0/Stream.srt"
    );
}

/// 同时覆盖命名空间、自身目录、编码、跨站过滤和返回无尾斜杠的集合。
#[test]
#[cfg(feature = "desktop")]
fn dav_links_do_not_expand_while_browsing() {
    let root = endpoint("https://example.invalid/library", true).unwrap();
    let xml = br#"<D:multistatus xmlns:D="DAV:">
        <D:response><D:href>/library/Movie%201.STRM</D:href></D:response>
        <D:response><D:href>/library/invalid.m3u</D:href></D:response>
        <D:response><D:href>https://other.invalid/library/film.strm</D:href></D:response>
    </D:multistatus>"#;
    let entries = dav_items(&root, xml).unwrap();
    assert_eq!(entries.len(), 1);
    assert_eq!(entries[0].name, "Movie 1.STRM");
}

#[test]
fn dav_directory() {
    let root = endpoint("https://example.org/library", true).unwrap();
    let xml = br#"<D:multistatus xmlns:D="DAV:">
    <D:response><D:href>/library/</D:href></D:response>
    <D:response><D:href>/library/S01</D:href><D:propstat><D:prop><D:resourcetype><D:collection/></D:resourcetype></D:prop></D:propstat></D:response>
    <D:response><D:href>/library/a%20b.MKV</D:href></D:response>
    <D:response><D:href>https://other.example/library/a.mp4</D:href></D:response>
    <D:response><D:href>/library/a.srt</D:href></D:response>
    </D:multistatus>"#;
    let items = dav_items(&root, xml).unwrap();
    assert_eq!(items.len(), 2);
    assert_eq!(items[0].key, "/library/S01/");
    assert_eq!(items[1].name, "a b.MKV");
    assert!(dav_url(root.as_str(), "../private").is_err());
    assert!(dav_url(root.as_str(), "//someone@example.org/library/").is_err());
}

/// 禁止将敏感查询参数、用户名密码和脚本地址写入本地来源配置。
#[test]
fn safe_address() {
    for value in [
        "https://user:pw@localhost",
        "http://localhost/?token=secret",
        "file:///tmp",
    ] {
        assert!(endpoint(value, false).is_err());
    }
}

/// 临时目录内只显示视频和目录，拒绝读取来源外的数据。
#[test]
fn local_scope() {
    let dir = tempfile::tempdir().unwrap();
    let root = dir.path().to_str().unwrap();
    fs::create_dir(dir.path().join("Season")).unwrap();
    fs::write(dir.path().join("a.mkv"), []).unwrap();
    fs::write(dir.path().join("a.txt"), []).unwrap();
    let items = local_items(root, "").unwrap();
    assert_eq!(items.len(), 2);
    assert!(items[0].folder);
    assert!(local_items(root, "..").is_err());
}

/// 原盘根目录作为来源时也应能直接选片，不允许从 BDMV 内部越出来源根。
#[cfg(feature = "desktop")]
#[test]
fn disc_source() {
    let folder = tempfile::tempdir().unwrap();
    let root = folder.path().to_str().unwrap();
    let bdmv = folder.path().join("BDMV");
    fs::create_dir_all(bdmv.join("PLAYLIST")).unwrap();
    fs::create_dir_all(bdmv.join("STREAM")).unwrap();
    fs::write(bdmv.join("index.bdmv"), b"INDX0200").unwrap();
    let items = local_items(root, "").unwrap();
    assert_eq!(items.len(), 1);
    assert!(!items[0].folder);
    assert_eq!(items[0].detail, "Blu-ray");
    assert!(matches!(
        local_target(root, &items[0].key),
        Ok(Target::File(_))
    ));
    assert!(local_target(bdmv.to_str().unwrap(), "index.bdmv").is_err());
}

/// 只允许本地单行 HTTP 直链；扫描不展开文件，拒绝播放列表、认证信息和越界路径。
#[cfg(feature = "desktop")]
#[test]
fn local_stream_links() {
    let folder = tempfile::tempdir().unwrap();
    let root = folder.path().to_str().unwrap();
    let key = "Film.STRM";
    let file = folder.path().join(key);
    fs::write(&file, "\u{feff}https://example.invalid/movie.mp4\r\n").unwrap();
    let items = local_items(root, "").unwrap();
    assert_eq!(items.len(), 1);
    assert_eq!(items[0].key, key);
    assert!(!media(&file));
    let Target::Network(request, _, _) = local_target(root, key).unwrap() else {
        panic!("expected a network stream");
    };
    let request = request.build().unwrap();
    assert_eq!(request.url().path(), "/movie.mp4");
    assert!(!request.headers().contains_key("authorization"));
    for bad in [
        "file:///movie.mp4",
        "https://example.invalid/movie.mp4\nhttp://example.invalid/second.mp4",
        "https://user@example.invalid/movie.mp4",
        "https://example.invalid/file?key=private",
        "http://example.invalid/list.m3u8",
        "http://example.invalid/folder/file.strm",
        "#EXTM3U\nhttps://example.invalid/movie.mp4",
        "http://example.invalid/movie.mkv|User-Agent=abc",
        "../movie.mkv",
    ] {
        fs::write(&file, bad).unwrap();
        assert!(local_target(root, key).is_err());
    }
    fs::write(&file, " ".repeat(16385)).unwrap();
    assert!(local_target(root, key).is_err());
    assert!(local_target(root, "..").is_err());
}
