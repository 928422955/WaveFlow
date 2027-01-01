use super::*;
use crate::sources::Source;
use base64::{Engine, engine::general_purpose::STANDARD};
use std::cell::Cell;
use std::fs;

/// 原盘目录按电影入库，保留独立 M2TS 和镜像，不把播放列表或分片当作续集。
#[test]
fn disc_library() {
    let dir = tempfile::tempdir().unwrap();
    let files = tempfile::tempdir().unwrap();
    let root = files.path();
    let movie = root.join("海边 2026");
    let disc = movie.join("BDMV");
    fs::create_dir_all(disc.join("STREAM")).unwrap();
    fs::create_dir_all(disc.join("PLAYLIST")).unwrap();
    fs::write(disc.join("index.bdmv"), b"INDX0200").unwrap();
    fs::write(disc.join("STREAM/00001.m2ts"), []).unwrap();
    fs::write(disc.join("STREAM/00002.m2ts"), []).unwrap();
    fs::write(
        movie.join("movie.nfo"),
        "<movie><title>测试电影</title></movie>",
    )
    .unwrap();
    let poster = [255, 216, 255, 224];
    fs::write(movie.join("poster.jpg"), poster).unwrap();
    fs::write(root.join("Other.iso"), []).unwrap();
    fs::write(root.join("Single.m2ts"), []).unwrap();
    let catalog = Catalog::open(dir.path().into(), "test".into()).unwrap();
    catalog
        .add(
            Source {
                id: "disk".into(),
                name: "disk".into(),
                kind: Kind::Local,
                secured: false,
                account: String::new(),
                endpoint: root.to_string_lossy().into_owned(),
            },
            String::new(),
        )
        .unwrap();
    catalog.scan("disk").unwrap();
    let rows = catalog.cached("disk").unwrap();
    assert_eq!(rows.len(), 3);
    let film = rows.iter().find(|row| row.title == "测试电影").unwrap();
    assert_eq!(film.item.name, "海边 2026");
    assert!(Path::new(&film.item.key).ends_with("BDMV/index.bdmv"));
    let tag = &film.item.feature.as_ref().unwrap().tags[0];
    assert_eq!(
        read_art(root.to_str().unwrap(), &film.item.key, tag).unwrap(),
        poster
    );
    assert_eq!(catalog.scan("disk").unwrap().updated, 0);
    assert!(rows.iter().any(|row| row.item.key == "Other.iso"));
    assert!(rows.iter().any(|row| row.item.key == "Single.m2ts"));
}

/// 取消发生在文件遍历或数据库写入期间时，旧索引仍可完整浏览。
#[test]
fn cancel_scan_preserves_index() {
    let dir = tempfile::tempdir().unwrap();
    let files = tempfile::tempdir().unwrap();
    let catalog = Catalog::open(dir.path().into(), "test".into()).unwrap();
    catalog
        .add(
            Source {
                id: "disk".into(),
                name: "disk".into(),
                kind: Kind::Local,
                secured: false,
                account: String::new(),
                endpoint: files.path().to_string_lossy().into_owned(),
            },
            String::new(),
        )
        .unwrap();
    fs::write(files.path().join("before.mkv"), []).unwrap();
    catalog.scan("disk").unwrap();
    fs::rename(
        files.path().join("before.mkv"),
        files.path().join("after.mkv"),
    )
    .unwrap();
    let checks = Cell::new(0);
    let result = catalog.scan_while("disk", || {
        checks.set(checks.get() + 1);
        checks.get() < 3
    });
    assert_eq!(result.err().as_deref(), Some("cancelled"));
    let previous = catalog.signatures("disk").unwrap();
    checks.set(0);
    let result = catalog.finish_scan("disk", Vec::new(), previous, 0, || {
        checks.set(checks.get() + 1);
        checks.get() < 3
    });
    assert_eq!(result.err().as_deref(), Some("cancelled"));
    let saved = catalog.cached("disk").unwrap();
    assert_eq!(saved.len(), 1);
    assert_eq!(saved[0].item.key, "before.mkv");
    assert_eq!(
        catalog.scan("disk").unwrap().entries[0].item.key,
        "after.mkv"
    );
}

/// 本机选图独立于媒体索引；失效、撤销和移除来源都不删除文件。
#[test]
fn custom_artwork() {
    let dir = tempfile::tempdir().unwrap();
    let store = Catalog::open(dir.path().into(), "test".into()).unwrap();
    store
        .add(
            Source {
                id: "disk".into(),
                name: "Disk".into(),
                endpoint: dir.path().to_string_lossy().into_owned(),
                kind: Kind::Local,
                secured: false,
                account: String::new(),
            },
            String::new(),
        )
        .unwrap();
    let path = dir.path().join("poster.png");
    let bytes = STANDARD.decode("iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII=").unwrap();
    fs::write(&path, &bytes).unwrap();
    store
        .set_custom_art("disk", "movie", false, Some(&path))
        .unwrap();
    store.scan("disk").unwrap();
    let reopened = Catalog::open(dir.path().into(), "test".into()).unwrap();
    assert_eq!(reopened.custom_art("disk", "movie", false).unwrap(), bytes);
    assert!(store.custom_art("other", "movie", false).is_err());
    assert!(store.custom_art("disk", "movie", true).is_err());
    let bad = dir.path().join("bad.jpg");
    fs::write(&bad, b"<html>").unwrap();
    assert!(
        store
            .set_custom_art("disk", "movie", false, Some(&bad))
            .is_err()
    );
    let mut large = bytes.clone();
    large[16..20].copy_from_slice(&99999_u32.to_be_bytes());
    fs::write(&bad, large).unwrap();
    assert!(
        store
            .set_custom_art("disk", "movie", false, Some(&bad))
            .is_err()
    );
    assert_eq!(store.custom_art("disk", "movie", false).unwrap(), bytes);
    fs::rename(&path, &bad).unwrap();
    assert!(store.custom_art("disk", "movie", false).is_err());
    store.set_custom_art("disk", "movie", false, None).unwrap();
    assert!(store.custom_art_keys().unwrap().is_empty());
    store
        .set_custom_art("disk", "movie", true, Some(&bad))
        .unwrap();
    store.remove("disk").unwrap();
    assert!(store.custom_art_keys().unwrap().is_empty());
    assert_eq!(fs::read(bad).unwrap(), bytes);
}

/// 本地演员和厂牌来自对应 NFO，不把演员名当作可联网查询的服务器 ID。
#[test]
fn local_film_credits() {
    let temp = tempfile::tempdir().unwrap();
    let sidecar = temp.path().join("Harbour.nfo");
    fs::write(&sidecar, "<movie><title>Harbour</title><director>Lin</director><actor><name>Chen</name><role>Captain</role></actor><studio>North</studio><country>China</country></movie>").unwrap();
    let feature = identify(Path::new("Harbour.mkv"), &sidecar)
        .item
        .feature
        .unwrap();
    assert_eq!(feature.studios, ["North"]);
    assert!(feature.credits[0].director);
    assert_eq!(feature.credits[1].role, "Captain");
    assert!(feature.credits[1].id.is_none());
}

/// 常见 NFO 独立编号字段与带类型的 uniqueid 都可识别，剧集不借用电影编号。
#[test]
fn movie_sidecar_ids() {
    let temp = tempfile::tempdir().unwrap();
    let sidecar = temp.path().join("Harbour.nfo");
    for set in ["Port", "<name>Port</name><overview>Story</overview>"] {
        fs::write(
            &sidecar,
            format!("<movie><title>Harbour</title><set>{set}</set></movie>"),
        )
        .unwrap();
        let film = identify(Path::new("Harbour.mkv"), &sidecar);
        assert_eq!(film.item.feature.unwrap().film_set.as_deref(), Some("Port"));
    }
    fs::write(
            &sidecar,
            r#"<movie><title>Harbour</title><imdbid>tt1234567</imdbid><uniqueid type="tmdb" default="true">321</uniqueid></movie>"#,
        )
        .unwrap();
    let movie = identify(Path::new("Harbour.mkv"), &sidecar);
    let ids = movie.item.feature.unwrap().movie_ids.unwrap();
    assert_eq!(ids.imdb.as_deref(), Some("tt1234567"));
    assert_eq!(ids.tmdb, Some(321));
    let episode = identify(Path::new("Harbour.S01E02.mkv"), &sidecar);
    assert!(episode.item.feature.unwrap().movie_ids.is_none());
}

/// 覆盖分散季、非连续季号、中文季目录和电影年份。
#[test]
fn titles() {
    for (path, name, season, episode) in [
        ("Dark.S01/01.mkv", "Dark", 1, 1),
        ("Dark/Season 03/S03E09.1080p.mkv", "Dark", 3, 9),
        ("风骚律师.第六季/第03集.mp4", "风骚律师", 6, 3),
        ("Series.Name.S05E01.2160p.mkv", "Series Name", 5, 1),
        ("Coast/Specials/02.mkv", "Coast", 0, 2),
        ("Coast/番外/第03集.mkv", "Coast", 0, 3),
        ("Coast.SP01.mkv", "Coast", 0, 1),
        ("海岸.特别篇02.mkv", "海岸", 0, 2),
        ("Coast/Season 01/Coast.SP03.mkv", "Coast", 0, 3),
    ] {
        let media = identify(Path::new(path), Path::new("missing-fixture.nfo"));
        assert_eq!(media.title, name);
        assert_eq!((media.season, media.episode), (Some(season), Some(episode)));
    }
    let movie = identify(
        Path::new("Movie.Title.2023.1080p.mkv"),
        Path::new("missing-fixture.nfo"),
    );
    assert_eq!(movie.title, "Movie Title");
    assert_eq!(movie.year, Some(2023));
}

/// 只有整剧 NFO 可以给单集提供整剧编号，移除后增量扫描必须撤销归组。
#[test]
fn show_sidecars() {
    let home = tempfile::tempdir().unwrap();
    let files = tempfile::tempdir().unwrap();
    let catalog = Catalog::open(home.path().into(), "test".into()).unwrap();
    catalog
        .add(
            Source {
                id: "disk".into(),
                name: "Shows".into(),
                kind: Kind::Local,
                endpoint: files.path().to_string_lossy().into_owned(),
                secured: false,
                account: String::new(),
            },
            String::new(),
        )
        .unwrap();
    let season = files.path().join("Harbour").join("Season 01");
    fs::create_dir_all(&season).unwrap();
    let show = season.parent().unwrap().join("tvshow.nfo");
    fs::write(
        &show,
        "<tvshow><title>Harbour</title><tmdbid>123</tmdbid></tvshow>",
    )
    .unwrap();
    for number in [1, 2] {
        let episode = season.join(format!("Harbour.S01E{number:02}.mkv"));
        fs::write(&episode, []).unwrap();
        fs::write(
            episode.with_extension("nfo"),
            "<episodedetails><title>Episode</title><tmdbid>999</tmdbid></episodedetails>",
        )
        .unwrap();
    }
    let indexed = catalog.scan("disk").unwrap();
    assert_eq!(indexed.entries.len(), 2);
    for record in indexed.entries {
        let feature = record.item.feature.unwrap();
        assert_eq!(feature.show_ids.unwrap().tmdb, Some(123));
        assert!(feature.movie_ids.is_none());
    }
    assert_eq!(catalog.movie_library().unwrap().len(), 1);
    assert_eq!(catalog.scan("disk").unwrap().updated, 0);
    fs::remove_file(show).unwrap();
    let refreshed = catalog.scan("disk").unwrap();
    assert_eq!(refreshed.updated, 2);
    assert!(
        refreshed.entries.iter().all(|entry| entry
            .item
            .feature
            .as_ref()
            .unwrap()
            .show_ids
            .is_none())
    );
}

/// 元数据文件变化会单独触发更新，移除来源不会删除原文件。
#[test]
fn incremental() {
    let dir = tempfile::tempdir().unwrap();
    let files = tempfile::tempdir().unwrap();
    let movie = files.path().join("sample.mkv");
    fs::write(&movie, []).unwrap();
    let catalog = Catalog::open(dir.path().into(), "test".into()).unwrap();
    catalog
        .add(
            Source {
                id: "one".into(),
                name: "test".into(),
                endpoint: files.path().to_string_lossy().into_owned(),
                kind: Kind::Local,
                secured: false,
                account: String::new(),
            },
            String::new(),
        )
        .unwrap();
    assert_eq!(catalog.scan("one").unwrap().updated, 1);
    assert_eq!(catalog.scan("one").unwrap().updated, 0);
    fs::write(
        movie.with_extension("nfo"),
        "<movie><title>Movie A</title><year>2023</year></movie>",
    )
    .unwrap();
    let result = catalog.scan("one").unwrap();
    assert_eq!(result.updated, 1);
    assert_eq!(result.entries[0].title, "Movie A");
    fs::write(files.path().join("poster.jpg"), [1, 2, 3]).unwrap();
    fs::write(movie.with_extension("nfo"),"<movie><title>Movie A</title><plot>Story</plot><genre>Mystery</genre><rating>8.4</rating></movie>").unwrap();
    let result = catalog.scan("one").unwrap();
    let feature = result.entries[0].item.feature.as_ref().unwrap();
    assert_eq!(feature.overview, "Story");
    assert_eq!(feature.rating, Some(8.4));
    assert!(feature.cover);
    let root = files.path().to_str().unwrap();
    assert!(read_art(root, "sample.mkv", &feature.tags[0]).is_err());
    fs::write(files.path().join("poster.jpg"), [255, 216, 255, 224]).unwrap();
    assert_eq!(
        read_art(root, "sample.mkv", &feature.tags[0]).unwrap(),
        vec![255, 216, 255, 224]
    );
    assert!(read_art(root, "sample.mkv", "local:1:2:../other.jpg").is_err());
    let second = files.path().join("second.mkv");
    fs::write(&second, []).unwrap();
    assert_eq!(catalog.scan("one").unwrap().entries.len(), 2);
    fs::remove_file(&second).unwrap();
    let remaining = catalog.scan("one").unwrap().entries;
    assert_eq!(remaining.len(), 1);
    assert_eq!(remaining[0].item.key, "sample.mkv");
    assert!(
        catalog
            .correct_title("one", "absent.mkv", Some("No"), None)
            .is_err()
    );
    assert!(
        catalog
            .correct_title("one", "sample.mkv", Some(" "), None)
            .is_err()
    );
    catalog
        .correct_title("one", "sample.mkv", Some("High tide"), Some(2022))
        .unwrap();
    let updated = catalog.scan("one").unwrap();
    assert_eq!(updated.entries[0].title, "High tide");
    assert_eq!(updated.entries[0].year, Some(2022));
    assert!(updated.entries[0].corrected);
    assert_eq!(catalog.search_titles("high tide").unwrap().len(), 1);
    catalog
        .correct_title("one", "sample.mkv", None, None)
        .unwrap();
    assert_eq!(catalog.cached("one").unwrap()[0].title, "Movie A");
    catalog.remove("one").unwrap();
    assert!(movie.exists());
    assert!(catalog.cached("one").unwrap().is_empty());
}
