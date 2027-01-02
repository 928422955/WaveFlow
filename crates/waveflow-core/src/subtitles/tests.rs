use super::*;
use serde_json::json;

/// 迅雷下载必须与内容编号、文件格式和当前季集一致，不能向界面泄漏链接。
#[test]
fn xunlei_scope() {
    let cid = "ABCDE12345ABCDE12345ABCDE12345ABCDE12345";
    let url = format!("https://subtitle.v.geilijiasu.com/AB/CD/{cid}.ass");
    let mut entry = json!({"cid":cid,"name":"Show.S03E01.FIX字幕侠.ass","languages":["简体&英语"],"url":url,"ext":"ass"});
    entry["duration"] = json!(1_740_000);
    let hit = xunlei_candidate(&entry, Some((3, 1))).unwrap();
    assert_eq!(serde_json::to_value(&hit).unwrap()["durationMs"], 1_740_000);
    assert_eq!(hit.language, "简体&英语");
    assert!(hit.id < (1 << 53));
    assert_eq!(hit.id, xunlei_candidate(&entry, None).unwrap().id);
    let mut uppercase = entry.clone();
    uppercase["ext"] = json!("ASS");
    uppercase["name"] = json!("[zmk.pw]Coast.2026.ASS");
    assert_eq!(xunlei_candidate(&uppercase, None).unwrap().id, hit.id);
    uppercase["ext"] = json!("SRT");
    assert!(xunlei_candidate(&uppercase, None).is_none());
    let mut sparse = entry.clone();
    sparse["languages"] = Value::Null;
    sparse["duration"] = json!(0);
    let missing = xunlei_candidate(&sparse, None).unwrap();
    assert!(missing.duration_ms.is_none() && missing.language.is_empty());
    assert!(!serde_json::to_string(&hit).unwrap().contains(cid));
    assert!(xunlei_candidate(&entry, Some((3, 2))).is_none());
    for bad in [
        url.replace("https:", "http:"),
        url.replace(".com/", ".com.invalid/"),
        format!("{url}?file=x"),
        url.replace(".ass", ".zip"),
    ] {
        entry["url"] = json!(bad);
        assert!(xunlei_candidate(&entry, None).is_none());
    }
    assert!(public_term("C:/film/episode").is_err());
    assert!(public_term("episode\n").is_err());
}

/// 同名结果优先尝试有时间轴的副本，不跨语言、剧集或已知时长。
#[test]
fn subtitle_copies() {
    let cid = "ABCDE12345ABCDE12345ABCDE12345ABCDE12345";
    let url = format!("https://subtitle.v.geilijiasu.com/AB/CD/{cid}.ass");
    let name = "Show.S02E03.ass";
    let entry = json!({"cid":cid,"name":name,"languages":[""],"url":url,"ext":"ass"});
    let mut hits = vec![xunlei_candidate(&entry, None).unwrap(); 8];
    for (index, hit) in hits.iter_mut().enumerate() {
        hit.id = index as u64;
    }
    hits[1].language = "eng".into();
    hits[2].name = "Show.S02E04.ass".into();
    hits[5].duration_ms = Some(3_157_690);
    hits[6].duration_ms = Some(3_157_690);
    hits[7].duration_ms = Some(2_000_000);
    let copies = PublicSubtitle::download_candidates(&hits, 0, name).unwrap();
    assert_eq!(
        copies.iter().map(|hit| hit.id).collect::<Vec<_>>(),
        [0, 5, 6, 7]
    );
    let matched = PublicSubtitle::download_candidates(&hits, 5, name).unwrap();
    assert_eq!(matched.iter().map(|hit| hit.id).collect::<Vec<_>>(), [5, 6]);
    assert!(PublicSubtitle::download_candidates(&hits, 2, name).is_err());
}

/// 修正分发服务追加的换行，不截断正常正文或吞掉其他残缺字节。
#[test]
fn subtitle_utf16_transport_newline() {
    let ass =
        "[Script Info]\r\n[Events]\r\nDialogue: 0,0:00:01.00,0:00:02.00,Default,,0,0,0,,字幕\r\n";
    for little_endian in [true, false] {
        let mut bytes: Vec<_> = std::iter::once(0xfeff)
            .chain(ass.encode_utf16())
            .flat_map(|unit| {
                if little_endian {
                    unit.to_le_bytes()
                } else {
                    unit.to_be_bytes()
                }
            })
            .collect();
        assert_eq!(subtitle_utf8(bytes.clone(), "").unwrap(), ass.as_bytes());
        bytes.push(b'\n');
        let decoded = subtitle_utf8(bytes.clone(), "").unwrap();
        assert_eq!(decoded, ass.as_bytes());
        validate_public(&decoded, "ass").unwrap();
        bytes.pop();
        bytes.push(b'X');
        assert!(subtitle_utf8(bytes, "").is_err());
    }
    assert!(subtitle_utf8(vec![255, 254, 65, 0, 10], "").is_err());
}

/// 未指定中文编码的二进制内容不能当作中文字幕回退。
#[test]
fn subtitle_legacy_encoding() {
    for (encoding, language, text) in [
        (GB18030, "简体", "简体中文字幕"),
        (BIG5, "繁體", "繁體中文字幕"),
    ] {
        let (data, _, failed) = encoding.encode(text);
        assert!(!failed);
        assert_eq!(
            subtitle_utf8(data.to_vec(), language).unwrap(),
            text.as_bytes()
        );
        assert!(subtitle_utf8(data.to_vec(), "eng").is_err());
    }
    assert_eq!(subtitle_utf8(vec![255, 254, 65, 0], "eng").unwrap(), b"A");
    assert!(subtitle_utf8(vec![255], "简体").is_err());
}

/// 区分网页和字幕正文，缓存恢复必须同时匹配服务与扩展名。
#[test]
fn public_formats_and_cache() {
    let ass = "[Script Info]\n[Events]\nDialogue: 0,0:00:01.00,0:00:02.00,Default,,0,0,0,,test";
    assert!(validate_public(ass.as_bytes(), "ass").is_ok());
    assert!(
        validate_public(
            b"WEBVTT\n\n00:01.000 --> 00:05.300 align:start\ntest",
            "vtt"
        )
        .is_ok()
    );
    for bad in [
        "a:b --> c:d",
        "00:61:00,000 --> 00:62:00,000",
        "00:00:01,000 --> 00:00:00,500",
        "00:00:01,000 --> 00:00:01,000",
        "00:00:01,000 --> 00:00:01,XXX",
    ] {
        assert!(validate_public(bad.as_bytes(), "srt").is_err());
    }
    let reversed = ass.replace("0:00:01.00", "0:00:03.00");
    assert!(validate_public(reversed.as_bytes(), "ass").is_err());
    assert!(validate_public(b"1\n00:00:01,000 --> 00:00:02,000\ntest", "srt").is_ok());
    for bad in ["<html><!-- -->", "[Script Info]\nDialogue:", "a\0b", ""] {
        assert!(validate_public(bad.as_bytes(), "ass").is_err());
        assert!(validate_public(bad.as_bytes(), "srt").is_err());
    }
    let temp = tempfile::tempdir().unwrap();
    let catalog = Catalog::open(temp.path().into(), "test".into()).unwrap();
    fs::create_dir_all(catalog.subtitle_dir()).unwrap();
    let file = catalog.subtitle_dir().join("xunlei-42.ass");
    fs::write(&file, ass).unwrap();
    assert_eq!(
        catalog
            .cached_public(PublicProvider::Xunlei, 42, "demo.ass")
            .unwrap(),
        file
    );
    assert!(
        catalog
            .cached_public(PublicProvider::Xunlei, 42, "demo.srt")
            .is_err()
    );
    assert!(
        catalog
            .cached_public(PublicProvider::Open, 42, "demo.ass")
            .is_err()
    );
}

/// 只允许服务器候选 ID 作为单个路径片段，显示来源而不泄漏服务器令牌或地址。
#[test]
fn remote_candidate_is_scoped() {
    let mut item = json!({"Id":"internal:123","ProviderName":"字幕库","Format":"SubRip","Name":"demo","Language":"zh-CN","Url":"https://example.invalid"});
    let hit = remote_candidate(&item, "chi").unwrap();
    assert_eq!(hit.name, "demo.srt");
    assert_eq!(hit.service, "字幕库");
    assert_eq!(hit.language, "zh-CN");
    let body = serde_json::to_string(&hit).unwrap();
    assert!(!body.contains("internal") && !body.contains("example.invalid"));
    item["Id"] = json!("../outside");
    assert!(remote_candidate(&item, "chi").is_none());
    item["Id"] = json!("another");
    item["Format"] = json!("zip");
    assert!(remote_candidate(&item, "chi").is_none());
}

/// 离线目录允许用字幕组与片名组合筛选，但同名的其他集和非字幕附件不能混入。
#[test]
fn local_subtitles_by_episode() {
    let temp = tempfile::tempdir().unwrap();
    let folder = temp.path().join("字幕侠");
    fs::create_dir(&folder).unwrap();
    for name in [
        "Wave.Flow.S01E02.zh.ass",
        "Wave.Flow.S01E03.srt",
        "Wave.Flow.S01E02.zip",
    ] {
        fs::write(folder.join(name), "fixture").unwrap();
    }
    let found = search_folder(temp.path(), "waveflow 字幕侠", Some((1, 2))).unwrap();
    assert_eq!(found.len(), 1);
    assert_eq!(found[0].name, "Wave.Flow.S01E02.zh.ass");
    assert!(search_folder(temp.path(), " ", None).is_err());
}

/// 原始下载链接不进入 IPC，拒绝任意主机和伪造编号。
#[test]
fn open_candidates() {
    let mut entry = json!({"id":"12","subtitleFileName":"sample.srt","lang":"zho","url":"https://subs5.strem.io/a"});
    let candidate = open_candidate(&entry).unwrap();
    assert!(
        serde_json::to_value(candidate)
            .unwrap()
            .get("url")
            .is_none()
    );
    for url in [
        "https://subs5.strem.io.invalid/a",
        "http://subs5.strem.io/a",
        "https://example.org",
    ] {
        entry["url"] = json!(url);
        assert!(open_candidate(&entry).is_none());
    }
    assert!(valid_imdb("tt0816692"));
    assert!(!valid_imdb("tt1234567/"));
}

/// 不配置服务令牌也可以离线恢复；缺失文件与不支持的扩展名不走网络。
#[test]
fn cached_selection() {
    let temp = tempfile::tempdir().unwrap();
    let catalog = Catalog::open(temp.path().into(), "test".into()).unwrap();
    fs::create_dir_all(catalog.subtitle_dir()).unwrap();
    let file = catalog.subtitle_dir().join("42-1.srt");
    fs::write(&file, b"fixture").unwrap();
    assert_eq!(catalog.cached_assrt(42, 1, "sample.srt").unwrap(), file);
    assert!(catalog.cached_assrt(42, 2, "sample.srt").is_err());
    assert!(catalog.cached_assrt(42, 1, "sample.zip").is_err());
}

/// 保证不同来源的地址不会被误信任，明文服务地址只允许升级到 HTTPS。
#[test]
fn subtitle_host() {
    assert!(link("https://assrt.net.invalid/demo").is_err());
    assert!(link("file:///C:/temp").is_err());
    assert_eq!(
        link("http://file0.assrt.net/item").unwrap().scheme(),
        "https"
    );
}

/// 兼容包内多个文件，同时过滤不可播放的内容与第三方地址。
#[test]
fn file_list() {
    let data = json!({"sub":{"subs":[{"id":23,"videoname":"Sample S01E01","filelist":[
        {"f":"movie.rar","url":"https://file0.assrt.net/a"},
        {"f":"movie.zh.srt","url":"https://file0.assrt.net/b"},
        {"f":"movie.en.srt","url":"https://example.org/c"}
    ]}]}});
    assert_eq!(candidates(&data)[0].name, "Sample S01E01");
    let found = files(&data);
    assert_eq!(found.len(), 1);
    assert_eq!(found[0].index, 1);
}
