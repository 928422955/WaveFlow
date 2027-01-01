use super::*;

/// 续播必须定位到具体集和原片，过滤整剧、完播和无法归属的多版本断点。
#[test]
fn episode_resume_identity() {
    let mut item = serde_json::json!({
        "Id":"third", "Type":"Episode", "Name":"Chapter", "SeriesName":"Dark",
        "SeriesId":"dark","SeasonId":"third-season",
        "ParentIndexNumber":3, "IndexNumber":3, "RunTimeTicks":36000000000_u64,
        "MediaSources":[{"Id":"main"}], "UserData":{"PlaybackPositionTicks":180000000}
    });
    let episode = home_item(&item, "Resume").unwrap();
    assert_eq!(episode.entry.key, "video:third");
    assert_eq!(episode.entry.name, "Dark · S03E03 · Chapter");
    assert_eq!(
        episode.season_key.as_deref(),
        Some("season:dark:third-season")
    );
    assert_eq!(episode.entry.position, 18);
    assert_eq!(episode.entry.version.as_deref(), Some("main"));
    assert_eq!(episode.progress, 1);
    item["Type"] = serde_json::json!("Series");
    assert!(home_item(&item, "Resume").is_none());
    item["Type"] = serde_json::json!("Episode");
    item["UserData"]["Played"] = serde_json::json!(true);
    assert!(home_item(&item, "Resume").is_none());
    item["UserData"]["Played"] = serde_json::json!(false);
    item["MediaSources"] = serde_json::json!([{"Id":"main"},{"Id":"other"}]);
    assert!(home_item(&item, "Resume").is_none());
}

/// 只接受合法字标标签，文件位置与其他资源类型不参与匹配。
#[test]
fn artwork_identity() {
    let images = serde_json::json!([
        {"ImageType":"Primary","ImageTag":"poster"},
        {"ImageType":"Logo","ImageTag":"../file"},
        {"ImageType":"Logo","ImageTag":"valid_1"}
    ]);
    assert_eq!(listed_logo(&images).as_deref(), Some("valid_1"));
    let untagged = serde_json::json!([{"ImageType":"Logo","Path":"not-used"}]);
    assert_eq!(listed_logo(&untagged).as_deref(), Some("~"));
}

/// 剧级字标可独立于海报存在，缺图或异常标签不影响剧名回退。
#[test]
fn series_artwork_tag() {
    let mut body = serde_json::json!({"Name":"Sample","ImageTags":{"Logo":"logo-1"}});
    let details = series_details(&body, "series:1".into(), None).unwrap();
    assert_eq!(details.logo.as_deref(), Some("logo-1"));
    body["ImageTags"]["Logo"] = serde_json::json!("../other");
    assert!(logo_tag(&body).is_none());
    assert!(logo_tag(&serde_json::json!({})).is_none());
}

/// 显示名称不覆盖语言和音频规格，未标注语言的字幕仍计入轨道。
#[test]
fn track_metadata_by_version() {
    let body = serde_json::json!({"MediaSources":[{"MediaStreams":[
        {"Type":"Audio","DisplayTitle":"国语","Language":"chi","Codec":"dts","Channels":6},
        {"Type":"Audio","Codec":"eac3","Profile":"Dolby Atmos","Channels":2},
        {"Type":"Subtitle","Codec":"srt"}
    ]},{"MediaStreams":[]}]});
    let versions = episode_media(&body);
    let audio = &versions[0].audio;
    assert_eq!(audio[0].label, "国语");
    assert_eq!(audio[0].language, "chi");
    assert_eq!(audio[0].codec, "DTS");
    assert_eq!(audio[0].channels, Some(6));
    assert_eq!(audio[1].profile, "Dolby Atmos");
    assert_eq!(versions[0].subtitles[0].label, "SRT");
    assert!(versions[1].audio.is_empty());
}

/// 多版本各取自己的参数，文件名不包含目录、链接或授权参数。
#[test]
fn media_fields_by_version() {
    let body = serde_json::json!({
        "DateCreated": "2026-08-31T05:00:00Z", "Size": 450,
        "MediaSources": [
            {"Path": "/library/films/sample.mkv", "Size": "12500000000", "MediaStreams": [
                {"Type":"Video", "Width":3840, "Height":1600, "Codec":"hevc",
                 "VideoRange":"HDR", "RealFrameRate":0, "AverageFrameRate":23.976, "BitRate":8200000}
            ]},
            {"Path": "https://example.invalid/movie?key=private", "MediaStreams":[]},
            {"Path": "D:\\films\\second.mp4", "MediaStreams":[{"Type":"Video", "Width":0, "Height":0}]}
        ]
    });
    let rows = episode_media(&body);
    assert_eq!(rows[0].file_name, "sample.mkv");
    assert_eq!(rows[0].bytes, Some(12500000000));
    assert_eq!(rows[1].bytes, None);
    let single = serde_json::json!({"Size": 450, "MediaSources": [{"Id":"one"}]});
    assert_eq!(episode_media(&single)[0].bytes, Some(450));
    assert_eq!(rows[0].added_date, "2026-08-31");
    assert_eq!(rows[0].resolution, "3840 × 1600");
    assert_eq!(rows[0].video_codec, "HEVC");
    assert_eq!(rows[0].dynamic_range, "HDR");
    assert_eq!(rows[0].frame_rate, Some(23.976));
    assert_eq!(rows[0].video_bitrate, Some(8200000));
    assert!(rows[1].file_name.is_empty());
    assert!(rows[1].video_bitrate.is_none());
    assert_eq!(rows[2].file_name, "second.mp4");
    assert!(rows[2].resolution.is_empty());
}

/// 分页使用原始条数推进，不能因为过滤目录或附加内容而重复同一页。
#[test]
fn page_offsets_and_credits() {
    let body = serde_json::json!({"TotalRecordCount":11,"Items":[
        {"Type":"Folder","Id":"root","IsFolder":true},
        {"Type":"Movie","Id":"movie","Name":"Film","OriginalTitle":"Original","People":[{"Type":"Actor","Name":"Actor"}]},
        {"Type":"Audio","Id":"song"}
    ]});
    let page = catalog_rows(&body, 6).unwrap();
    assert_eq!(page.next, Some(9));
    assert_eq!(page.folders, ["root"]);
    assert_eq!(page.items[0].original_title, "Original");
    assert_eq!(page.items[0].people, ["Actor"]);
    assert!(catalog_rows(&body, 8).unwrap().next.is_none());
    assert!(catalog_rows(&body, i32::MAX).is_err());
}
