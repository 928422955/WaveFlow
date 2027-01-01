use super::*;
use crate::sources::{Credit, Feature, Kind, MovieIds, RemoteProgress, Source};
use rusqlite::StatementStatus;
use std::fs;
use std::time::Instant;

/// 相同文件键只有元数据完全一致时才复用，来源和父目录始终独立。
#[test]
fn shared_library_rows() {
    let home = tempfile::tempdir().unwrap();
    let catalog = Catalog::open(home.path().into(), "test".into()).unwrap();
    for id in ["one", "two", "three"] {
        catalog
            .add(
                Source {
                    id: id.into(),
                    name: id.into(),
                    kind: Kind::Emby,
                    endpoint: String::new(),
                    account: String::new(),
                    secured: false,
                },
                String::new(),
            )
            .unwrap();
        let mut item = Item {
            key: "video:one".into(),
            name: "海港".into(),
            folder: false,
            detail: "2026".into(),
            feature: Some(Feature::default()),
        };
        if id == "three" {
            item.feature.as_mut().unwrap().aliases.push("Port".into());
        }
        catalog
            .remember_directory(id, &format!("folder:{id}"), &[item])
            .unwrap();
    }
    let mut raw = Vec::new();
    let mut compact = Vec::new();
    catalog.write_movie_library(&mut raw).unwrap();
    catalog.write_shared_library(&mut compact).unwrap();
    let rows: serde_json::Value = serde_json::from_slice(&compact).unwrap();
    assert!(compact.len() < raw.len());
    assert_eq!(rows[1][1], "folder:two");
    assert_eq!(rows[1][2][0], 0);
    assert_eq!(rows[2][2][0]["feature"]["aliases"][0], "Port");
    assert_eq!(catalog.movie_library().unwrap().len(), 3);
}

/// 同片跨目录只保留最新有效行；顺序扫描不应再为整批元数据临时排序。
#[test]
fn movie_rows_follow_source_order() {
    let home = tempfile::tempdir().unwrap();
    let catalog = Catalog::open(home.path().into(), "test".into()).unwrap();
    catalog
        .add(
            Source {
                id: "library".into(),
                name: "Library".into(),
                kind: Kind::Emby,
                endpoint: String::new(),
                account: String::new(),
                secured: false,
            },
            String::new(),
        )
        .unwrap();
    let db = database(catalog.database_path()).unwrap();
    for (parent, media, title) in [
        ("folder:old", "video:1", "Old"),
        ("folder:new", "video:2", "Other"),
        ("folder:new", "video:1", "New"),
        ("season:s:1", "video:1", "Episode"),
        ("folder:bad", "video:3", "Mismatch"),
        ("folder:\"海\\港\n", "series:1", "Show"),
    ] {
        let item = serde_json::json!({
            "key": if title == "Mismatch" { "video:4" } else { media },
            "folder": media.starts_with("series:"),
            "name": title,
            "detail": ""
        });
        db.execute(
            "INSERT INTO discovered VALUES ('library',?1,?2,?3,?4)",
            params![parent, media, title.to_lowercase(), item.to_string()],
        )
        .unwrap();
    }
    db.execute(
        "INSERT INTO discovered VALUES ('library','folder:bad','video:5','show','{')",
        [],
    )
    .unwrap();
    let hits = catalog.movie_library().unwrap();
    assert_eq!(hits[0].parent, "folder:\"海\\港\n");
    assert_eq!(catalog.search_titles("show").unwrap().len(), 1);
    assert_eq!(catalog.search_titles("episode").unwrap().len(), 1);
    let names: Vec<_> = hits
        .iter()
        .map(|hit| serde_json::to_value(hit).unwrap()["item"]["name"].clone())
        .collect();
    assert_eq!(names, ["Show", "New", "Other"]);
    let mut rows = db.prepare(&MOVIE_ROWS).unwrap();
    let keys = rows
        .query_map(["library"], |row| row.get::<_, String>(0))
        .unwrap()
        .collect::<rusqlite::Result<Vec<_>>>()
        .unwrap();
    assert_eq!(keys, ["series:1", "video:1", "video:2", "video:1"]);
    assert_eq!(rows.get_status(StatementStatus::Sort), 0);
    db.execute("UPDATE discovered SET item='{}' WHERE media='series:1'", [])
        .unwrap();
    assert_eq!(catalog.movie_library().unwrap().len(), 2);
}

/// 已有缓存首次建分类索引时不要求重新扫描，坏行不影响其余条目或旧版元数据。
#[test]
fn existing_library_is_indexed_without_rescanning() {
    let home = tempfile::tempdir().unwrap();
    let path = home.path().join("library.db");
    let legacy = Connection::open(&path).unwrap();
    legacy
        .execute_batch(
            "CREATE TABLE discovered (
                    source TEXT NOT NULL, parent TEXT NOT NULL, media TEXT NOT NULL,
                    name TEXT NOT NULL, item TEXT NOT NULL, PRIMARY KEY (source,parent,media)
                );",
        )
        .unwrap();
    let id = "库\"一";
    let item = serde_json::json!({
        "key": "video:1", "folder": false, "name": "港口", "detail": "2025",
        "extra": { "aliases": ["Harbour", "港口"] }
    });
    legacy
        .execute(
            "INSERT INTO discovered VALUES (?1,'','video:1','港口',?2),
                 (?1,'','video:2','损坏','{')",
            params![id, item.to_string()],
        )
        .unwrap();
    drop(legacy);
    for _ in 0..2 {
        let db = database(path.clone()).unwrap();
        let mut query = db.prepare(&MOVIE_ROWS).unwrap();
        let hits = query
            .query_map([id], |row| row.get::<_, String>(2))
            .unwrap()
            .collect::<rusqlite::Result<Vec<_>>>()
            .unwrap();
        assert_eq!(hits.len(), 1);
        let hit: serde_json::Value = serde_json::from_str(&hits[0]).unwrap();
        assert_eq!(hit, item);
    }
}

/// 重复刷新不重写相同索引，另一个目录刷新过同一影片后仍按最新目录展示。
#[test]
fn unchanged_directory_retains_rows_and_latest_parent() {
    let home = tempfile::tempdir().unwrap();
    let catalog = Catalog::open(home.path().into(), "test".into()).unwrap();
    catalog
        .add(
            Source {
                id: "nas".into(),
                name: "Library".into(),
                kind: Kind::Emby,
                endpoint: String::new(),
                account: String::new(),
                secured: false,
            },
            String::new(),
        )
        .unwrap();
    let db = database(catalog.database_path()).unwrap();
    db.execute_batch(
        "CREATE TABLE rewrites(media TEXT);
             CREATE TRIGGER count_rewrites AFTER INSERT ON discovered
             BEGIN INSERT INTO rewrites VALUES (new.media); END;",
    )
    .unwrap();
    let mut items = vec![Item {
        key: "video:first".into(),
        name: "港口".into(),
        folder: false,
        detail: "2026".into(),
        feature: Some(Feature::default()),
    }];
    catalog.remember_directory("nas", "a", &items).unwrap();
    items[0].feature.as_mut().unwrap().overview = "新简介".into();
    catalog.remember_directory("nas", "a", &items).unwrap();
    let count: usize = db
        .query_row("SELECT count(*) FROM rewrites", [], |row| row.get(0))
        .unwrap();
    assert_eq!(count, 1);
    let saved = catalog.directory_snapshot("nas", "a").unwrap().unwrap();
    assert_eq!(saved, items);
    catalog.remember_directory("nas", "b", &items).unwrap();
    assert_eq!(catalog.movie_library().unwrap()[0].parent, "b");
    catalog.remember_directory("nas", "a", &items).unwrap();
    assert_eq!(catalog.movie_library().unwrap()[0].parent, "a");
    items[0].name = "更新片名".into();
    catalog.remember_directory("nas", "a", &items).unwrap();
    assert_eq!(catalog.search_titles("更新片名").unwrap().len(), 1);
    let mut second = items[0].clone();
    second.key = "video:second".into();
    items.push(second);
    catalog.remember_directory("nas", "a", &items).unwrap();
    items.reverse();
    catalog.remember_directory("nas", "a", &items).unwrap();
    let reordered = catalog.movie_library().unwrap();
    assert_eq!(reordered.len(), 2);
    assert_eq!(
        serde_json::to_value(&reordered[0]).unwrap()["item"]["key"],
        "video:first"
    );
    catalog.remember_directory("nas", "a", &[]).unwrap();
    assert_eq!(catalog.movie_library().unwrap()[0].parent, "b");
}

/// 在独立的四源临时库里测完整目录替换和旧库首次建索引，不包含网络或界面耗时。
#[test]
#[ignore = "本地四万条目录写入和升级基准"]
fn benchmark_library_refresh() {
    let home = tempfile::tempdir().unwrap();
    let catalog = Catalog::open(home.path().into(), "test".into()).unwrap();
    let ids = ["one", "two", "three", "four"];
    let mut items = (1..=10_000)
        .map(|number| Item {
            key: format!("video:{number}"),
            name: format!("电影 {number}"),
            folder: false,
            detail: "2025".into(),
            feature: Some(Feature {
                movie_ids: Some(MovieIds {
                    imdb: None,
                    tmdb: Some(number),
                }),
                ..Feature::default()
            }),
        })
        .collect::<Vec<_>>();
    for id in ids {
        catalog
            .add(
                Source {
                    id: id.into(),
                    name: id.into(),
                    kind: Kind::Emby,
                    endpoint: String::new(),
                    account: String::new(),
                    secured: false,
                },
                String::new(),
            )
            .unwrap();
        catalog.remember_directory(id, "", &items).unwrap();
    }
    for round in 1..=3 {
        let db = database(catalog.database_path()).unwrap();
        db.execute_batch("DROP INDEX discovered_kind").unwrap();
        drop(db);
        let start = Instant::now();
        let upgraded = database(catalog.database_path()).unwrap();
        let upgrade = start.elapsed().as_millis();
        drop(upgraded);
        let start = Instant::now();
        let reopened = database(catalog.database_path()).unwrap();
        let reopen = start.elapsed().as_micros();
        drop(reopened);
        items[0].name = format!("更新 {round}");
        let mut writes = Vec::new();
        for id in ids {
            items[1].name = if id == "one" { "海港" } else { "Harbour" }.into();
            let start = Instant::now();
            catalog.remember_directory(id, "", &items).unwrap();
            writes.push(start.elapsed().as_millis());
        }
        assert_eq!(catalog.search_titles(&items[0].name).unwrap().len(), 4);
        assert_eq!(catalog.movie_library().unwrap().len(), 40_000);
        let mut repeated = Vec::new();
        for id in ids {
            items[1].name = if id == "one" { "海港" } else { "Harbour" }.into();
            let start = Instant::now();
            catalog.remember_directory(id, "", &items).unwrap();
            repeated.push(start.elapsed().as_millis());
        }
        println!(
            "upgrade_ms={upgrade} reopen_us={reopen} writes_ms={writes:?} repeat_ms={repeated:?}"
        );
    }
    for (term, expected) in [("电影", 160), ("9999", 4), ("海港", 4), ("无结果", 0)] {
        let mut samples = Vec::new();
        for round in 0..21 {
            let start = Instant::now();
            let hits = catalog.search_titles(term).unwrap();
            let elapsed = start.elapsed().as_micros();
            assert_eq!(hits.len(), expected);
            for id in ids {
                assert_eq!(hits.iter().filter(|hit| hit.id == id).count(), expected / 4);
            }
            if round > 0 {
                samples.push(elapsed);
            }
        }
        samples.sort_unstable();
        println!("term={term} p50_us={} p95_us={}", samples[9], samples[18]);
    }
}

/// 编号补查只回表读取命中项，两个编号指向同一行时也只返回一次。
#[test]
fn alias_lookup_uses_movie_ids() {
    let home = tempfile::tempdir().unwrap();
    let db = database(home.path().join("library.db")).unwrap();
    for number in 1..=40 {
        let item = serde_json::json!({
            "feature": {"movieIds": {"imdb": format!("tt{number}"), "tmdb": number}}
        });
        db.execute(
            "INSERT INTO discovered VALUES ('online','',?1,'',?2)",
            params![number, item.to_string()],
        )
        .unwrap();
        let metadata = serde_json::json!({"item": item, "title": "Film"});
        db.execute(
            "INSERT INTO videos VALUES ('disk',?1,'',?2)",
            params![number, metadata.to_string()],
        )
        .unwrap();
    }
    let mut query = db.prepare(MOVIE_ALIASES).unwrap();
    let hits = query
        .query_map([r#"["tt12"]"#, "[12]"], |row| row.get::<_, String>(0))
        .unwrap()
        .collect::<rusqlite::Result<Vec<_>>>()
        .unwrap();
    assert_eq!(hits, ["online", "disk"]);
    assert_eq!(query.get_status(StatementStatus::FullscanStep), 0);
}

/// 独立清除两类缓存，不进入子目录，不动未识别文件。
#[test]
fn cache_categories_are_isolated() {
    let home = tempfile::tempdir().unwrap();
    let catalog = Catalog::open(home.path().into(), "test".into()).unwrap();
    let dir = catalog.subtitle_dir();
    assert_eq!(catalog.subtitle_cache_bytes(false).unwrap(), 0);
    fs::create_dir_all(dir.join("nested")).unwrap();
    for file in [
        "12-2.srt",
        "xunlei-42.ass",
        "open-2.srt",
        "remote-9.vtt",
        "nested/remote-9.srt",
        "user.srt",
        "open-42.zip",
        "remote-manual.srt",
    ] {
        fs::write(dir.join(file), b"test").unwrap();
    }
    let db = database(catalog.database_path()).unwrap();
    db.execute("INSERT INTO artwork_cache(source,media,wide,tag,image) VALUES ('a','film',0,'tag',x'010203')", []).unwrap();
    assert_eq!(catalog.subtitle_cache_bytes(false).unwrap(), 16);
    assert_eq!(catalog.artwork_cache_bytes(false).unwrap(), 3);
    assert_eq!(catalog.artwork_cache_bytes(true).unwrap(), 0);
    assert_eq!(catalog.artwork_cache_bytes(false).unwrap(), 0);
    assert_eq!(catalog.subtitle_cache_bytes(false).unwrap(), 16);
    assert_eq!(catalog.subtitle_cache_bytes(true).unwrap(), 0);
    assert_eq!(catalog.subtitle_cache_bytes(false).unwrap(), 0);
    for file in [
        "nested/remote-9.srt",
        "user.srt",
        "open-42.zip",
        "remote-manual.srt",
    ] {
        assert_eq!(fs::read(dir.join(file)).unwrap(), b"test");
    }
}

/// 两个不同编号通过服务器的双编号关联；纠错、撤销和移除只影响对应来源。
#[test]
fn local_movie_aliases() {
    let home = tempfile::tempdir().unwrap();
    let files = tempfile::tempdir().unwrap();
    let catalog = Catalog::open(home.path().into(), "test".into()).unwrap();
    for (id, kind) in [
        ("disk", Kind::Local),
        ("nas", Kind::Fn),
        ("cloud", Kind::Emby),
    ] {
        catalog
            .add(
                Source {
                    id: id.into(),
                    name: id.into(),
                    kind,
                    endpoint: files.path().to_string_lossy().into_owned(),
                    account: String::new(),
                    secured: false,
                },
                String::new(),
            )
            .unwrap();
    }
    fs::write(files.path().join("copy.mkv"), []).unwrap();
    fs::write(
            files.path().join("copy.nfo"),
            "<movie><title>Harbour</title><originaltitle>海港</originaltitle><tmdbid>325</tmdbid></movie>",
        )
        .unwrap();
    catalog.scan("disk").unwrap();
    assert_eq!(catalog.search_titles("海港").unwrap().len(), 1);
    database(catalog.database_path())
        .unwrap()
        .execute(
            "INSERT INTO matches VALUES ('disk','false:0:harbour',?1)",
            [
                serde_json::json!({"result":{"title":"波止場","aliases":["Le Port"],"year":null,
                    "feature":Feature::default()},"language":"bangumi:zh-CN","checked":5})
                .to_string(),
            ],
        )
        .unwrap();
    assert_eq!(catalog.search_titles("波止場").unwrap().len(), 1);
    assert_eq!(catalog.search_titles("le port").unwrap().len(), 1);
    for (source, name, tmdb) in [("nas", "港口", Some(325)), ("cloud", "Porto", None)] {
        let movie = Item {
            key: "video:film".into(),
            name: name.into(),
            detail: "2026".into(),
            folder: false,
            feature: Some(Feature {
                aliases: vec!["Hafen".into()],
                movie_ids: Some(MovieIds {
                    imdb: Some("tt1234567".into()),
                    tmdb,
                }),
                ..Feature::default()
            }),
        };
        catalog
            .remember_directory(source, "folder:all", &[movie])
            .unwrap();
    }
    let library = catalog.movie_library().unwrap();
    assert_eq!(library.len(), 3);
    let cards = serde_json::to_value(library).unwrap();
    assert_eq!(cards[0]["item"]["name"], "Harbour");
    assert_eq!(cards[1]["item"]["feature"]["movieIds"]["tmdb"], 325);
    assert_eq!(catalog.search_titles("hafen").unwrap().len(), 3);
    for term in ["Harbour", "港口", "Porto"] {
        let matches = catalog.search_titles(term).unwrap();
        assert_eq!(matches.len(), 3);
        assert_eq!(matches[0].item.name, term);
    }
    catalog
        .correct_title("disk", "copy.mkv", Some("Other"), Some(2025))
        .unwrap();
    assert_eq!(catalog.search_titles("港口").unwrap().len(), 2);
    assert_eq!(catalog.search_titles("Other").unwrap().len(), 1);
    assert!(catalog.search_titles("波止場").unwrap().is_empty());
    assert!(catalog.search_titles("海港").unwrap().is_empty());
    catalog
        .correct_title("disk", "copy.mkv", None, None)
        .unwrap();
    assert_eq!(catalog.search_titles("港口").unwrap().len(), 3);
    catalog.remove("nas").unwrap();
    assert_eq!(catalog.movie_library().unwrap().len(), 2);
    assert_eq!(catalog.search_titles("Porto").unwrap().len(), 1);
    assert_eq!(catalog.search_titles("Harbour").unwrap().len(), 1);
    assert!(files.path().join("copy.mkv").is_file());
}

/// 同一目录混合精简和完整条目，快照与索引各自过滤字段，中文和转义字符不影响分界。
#[test]
fn directory_snapshot_fields() {
    let temp = tempfile::tempdir().unwrap();
    let catalog = Catalog::open(temp.path().into(), "test".into()).unwrap();
    catalog
        .add(
            Source {
                id: "nas".into(),
                name: "server".into(),
                kind: Kind::Fn,
                endpoint: String::new(),
                account: String::new(),
                secured: false,
            },
            String::new(),
        )
        .unwrap();
    let summary = Item {
        key: "video:first".into(),
        name: "海港 \"春\"".into(),
        folder: false,
        detail: String::new(),
        feature: Some(Feature {
            remote: Some(RemoteProgress {
                position: 22,
                duration: 45.0,
                finished: false,
                updated: None,
                version: None,
            }),
            ..Feature::default()
        }),
    };
    let mut full = summary.clone();
    full.key = "video:second".into();
    full.name = "潮汐".into();
    let feature = full.feature.as_mut().unwrap();
    feature.overview = "详情".into();
    feature.genres = vec!["剧情".into(); 13];
    feature.credits.push(Credit {
        name: "演员".into(),
        role: String::new(),
        director: false,
        id: None,
        tag: None,
    });
    catalog
        .remember_directory("nas", "", &[summary, full])
        .unwrap();
    let snapshot = catalog.directory_snapshot("nas", "").unwrap().unwrap();
    assert_eq!(snapshot.len(), 2);
    for item in &snapshot {
        let feature = item.feature.as_ref().unwrap();
        assert!(feature.remote.is_none() && feature.credits.is_empty());
    }
    let detail = snapshot[1].feature.as_ref().unwrap();
    assert_eq!(detail.overview, "详情");
    assert_eq!(detail.genres.len(), 13);
    assert_eq!(catalog.search_titles("海港").unwrap()[0].item, snapshot[0]);
    let hits = catalog.search_titles("潮汐").unwrap();
    let compact = hits[0].item.feature.as_ref().unwrap();
    assert!(compact.remote.is_none() && compact.overview.is_empty());
    assert_eq!(compact.credits.len(), 1);
    assert_eq!(compact.genres.len(), 12);
}

/// 同名来源各自返回结果，刷新空目录和移除来源都不能留下旧条目。
#[test]
fn offline_directories() {
    let temp = tempfile::tempdir().unwrap();
    let catalog = Catalog::open(temp.path().into(), "test".into()).unwrap();
    let item = Item {
        key: "video:42".into(),
        name: "Tide 100%".into(),
        folder: false,
        detail: "".into(),
        feature: None,
    };
    for id in ["a", "b"] {
        catalog
            .add(
                Source {
                    id: id.into(),
                    name: "server".into(),
                    kind: Kind::Fn,
                    endpoint: String::new(),
                    account: String::new(),
                    secured: false,
                },
                String::new(),
            )
            .unwrap();
        catalog
            .remember_directory(id, "folder:one", std::slice::from_ref(&item))
            .unwrap();
    }
    let mut films = Vec::new();
    for index in 0..60 {
        let mut film = item.clone();
        film.key = format!("video:{index}");
        film.name = format!("海风 \"{index}\" · 第一行\n第二行 🐚");
        films.push(film);
    }
    catalog
        .remember_directory("a", "folder:all", &films)
        .unwrap();
    catalog
        .remember_directory(
            "a",
            "season:1",
            &[Item {
                key: "video:episode".into(),
                ..item.clone()
            }],
        )
        .unwrap();
    let hits = catalog.movie_library().unwrap();
    assert_eq!(hits.len(), 61);
    let newest = hits
        .iter()
        .find(|hit| hit.id == "a" && hit.parent == "folder:all")
        .unwrap();
    let decoded = serde_json::from_str::<Item>(newest.item.get()).unwrap();
    assert_eq!(decoded, films[59]);
    catalog.remember_directory("a", "folder:all", &[]).unwrap();
    catalog.remember_directory("a", "season:1", &[]).unwrap();
    let image = [255, 216, 255, 0];
    catalog
        .remember_artwork("b", "42", false, "v1", &image)
        .unwrap();
    assert_eq!(
        catalog.cached_artwork("b", "42", false, "v1").unwrap(),
        Some(image.to_vec())
    );
    assert_eq!(catalog.cached_artwork("b", "42", true, "v1").unwrap(), None);
    assert_eq!(
        catalog.cached_artwork("b", "42", false, "v2").unwrap(),
        None
    );
    assert_eq!(
        catalog.cached_artwork("a", "42", false, "v1").unwrap(),
        None
    );
    assert_eq!(
        catalog.directory_snapshot("a", "folder:one").unwrap(),
        Some(vec![item.clone()])
    );
    assert!(
        catalog
            .directory_snapshot("a", "folder:two")
            .unwrap()
            .is_none()
    );
    assert_eq!(catalog.search_titles(" TIDE ").unwrap().len(), 2);
    assert!(catalog.search_titles("_").unwrap().is_empty());
    catalog.remember_directory("a", "folder:one", &[]).unwrap();
    assert_eq!(catalog.search_titles("100%").unwrap()[0].id, "b");
    assert_eq!(
        catalog.directory_snapshot("a", "folder:one").unwrap(),
        Some(Vec::new())
    );
    catalog.remove("b").unwrap();
    assert!(
        catalog
            .cached_artwork("b", "42", false, "v1")
            .unwrap()
            .is_none()
    );
    assert!(catalog.directory_snapshot("b", "folder:one").is_err());
    assert!(catalog.search_titles("Tide").unwrap().is_empty());
    assert!(
        catalog
            .remember_directory("b", "folder:one", &[item])
            .is_err()
    );
}
