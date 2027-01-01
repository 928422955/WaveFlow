use super::*;
use serde_json::json;

#[test]
fn follows_only_the_matching_show_and_counts_each_episode_once() {
    let dir = tempfile::tempdir().unwrap();
    let store = Catalog::open(dir.path().into(), "picks-test".into()).unwrap();
    let db = database(store.database_path()).unwrap();
    for (number, show, episode, title) in [
        (1, "one", 1, "Pilot"),
        (2, "one", 1, "Pilot HD"),
        (3, "one", 2, "Next"),
        (4, "two", 1, "Remake"),
        (5, "one", 3, "SP 03"),
    ] {
        let key = format!("video:{number}");
        let item = json!({"name":title,"folder":false,"key":key,"detail":format!("#{episode}"),"feature":{"seriesName":"Show","seasonKey":format!("season:{show}:spring"),"seasonNumber":1}});
        db.execute(
            "INSERT INTO discovered VALUES ('box','',?1,?2,?3)",
            params![key, title, item.to_string()],
        )
        .unwrap();
    }
    let results = store
        .picks(
            json!({"series":true}),
            0,
            vec![json!({"id":"box","key":"video:1","finished":true})],
        )
        .unwrap();
    assert_eq!(results.len(), 1);
    assert_eq!(results[0]["episode"], 2);
    assert_eq!(results[0]["remaining"], 1);
    assert_eq!(results[0]["latest"], 2);
}

#[test]
#[ignore = "Local SQLite library benchmark"]
fn large_picks() {
    let dir = tempfile::tempdir().unwrap();
    let store = Catalog::open(dir.path().into(), "picks-test".into()).unwrap();
    let db = database(store.database_path()).unwrap();
    db.execute_batch("WITH RECURSIVE numbers(n) AS (SELECT 1 UNION ALL SELECT n+1 FROM numbers WHERE n<10000)
        INSERT INTO discovered SELECT 'box','','video:'||n,'Title '||n,json_object('key','video:'||n,'folder',0,'detail','2025','name','Title '||n,
        'feature',json_object('rating',n%10,'minutes',80,'genres',json_array('Drama'))) FROM numbers;").unwrap();
    for filter in [
        json!({}),
        json!({"genre":"Drama","rating":7,"minutes":120}),
        json!({"tonight":true}),
    ] {
        let start = std::time::Instant::now();
        let result = store.picks(filter.clone(), 0, vec![]).unwrap();
        assert_eq!(result.len(), 61);
        println!("10000 rows: {filter} {:?}", start.elapsed());
    }
    let queue = store
        .picks(json!({"queue":true,"rating":9}), 0, vec![])
        .unwrap();
    assert_eq!(queue.len(), 1000);
    assert!(
        queue
            .iter()
            .all(|row| row["item"]["feature"]["genres"].is_null())
    );
}

#[test]
fn remote_progress_is_temporary_and_does_not_change_other_sources() {
    let dir = tempfile::tempdir().unwrap();
    let store = Catalog::open(dir.path().into(), "picks-test".into()).unwrap();
    let db = database(store.database_path()).unwrap();
    let item = json!({"name":"Film","key":"video:1","folder":false,"detail":"2026"});
    for source in ["a", "b"] {
        db.execute(
            "INSERT INTO discovered VALUES (?1,'','video:1','Film',?2)",
            params![source, item.to_string()],
        )
        .unwrap();
    }
    let overlay =
        vec![json!({"id":"b","key":"video:1","position":45,"version":"HD","updatedAt":3600})];
    let filter = json!({"status":"started"});
    let results = store.picks(filter.clone(), 0, overlay).unwrap();
    assert_eq!(results.len(), 1);
    assert_eq!(results[0]["id"], "b");
    assert_eq!(results[0]["version"], "HD");
    assert!(store.picks(filter, 0, vec![]).unwrap().is_empty());
}

#[test]
fn match_one_actual_edition_and_do_not_mix_streams() {
    let dir = tempfile::tempdir().unwrap();
    let catalog = Catalog::open(dir.path().into(), "picks-test".into()).unwrap();
    let db = database(catalog.database_path()).unwrap();
    let item = json!({"name":"Film","key":"video:1","folder":false,"detail":"HDR 4K"});
    db.execute(
        "INSERT INTO discovered VALUES ('box','','video:1','Film',?1)",
        [item.to_string()],
    )
    .unwrap();
    let feature = json!({"credits":[{"name":"Sky","director":true}],"countries":["NZ"]});
    let versions = json!([{"id":"a","height":2160,"codec":"HEVC","info":{"range":"SDR"}},{"id":"b","height":1080,"codec":"AV1","info":{"range":"HDR10"}}]);
    db.execute(
        "INSERT INTO pick_details VALUES ('box','video:1',?1,?2)",
        params![feature.to_string(), versions.to_string()],
    )
    .unwrap();
    assert!(
        query(&db, &json!({"resolution":"2160","hdr":true}), 0)
            .unwrap()
            .is_empty()
    );
    let rows=query(&db,&json!({"resolution":"1080","hdr":true,"person":"sky","country":"NZ","minutes":"","year":""}),0).unwrap();
    assert_eq!(rows[0]["version"], "b");
    assert!(
        query(&db, &json!({"person":"Sky","director":false}), 0)
            .unwrap()
            .is_empty()
    );
}

#[test]
fn filters_keep_sources_and_versions_separate() {
    let dir = tempfile::tempdir().unwrap();
    let catalog = Catalog::open(dir.path().into(), "picks-test".into()).unwrap();
    let db = database(catalog.database_path()).unwrap();
    for source in ["one", "two"] {
        let item = json!({"name":"Film","key":"Film.2160p.HDR.HEVC.mkv","folder":false,"detail":"2026","feature":{"genres":["Drama"],"countries":["CN"],"rating":8.4,"minutes":83}});
        db.execute(
            "INSERT INTO discovered VALUES (?1,'',?2,'Film',?3)",
            params![source, item["key"].as_str(), item.to_string()],
        )
        .unwrap();
    }
    db.execute("INSERT INTO shelf(source,media,version,pinned,position,title) VALUES('one','Film.2160p.HDR.HEVC.mkv','',0,0,'{\"finished\":true}')",[]).unwrap();
    let filter = json!({"genre":"Drama","country":"CN","rating":8,"minutes":90,"year":2026,"status":"new","resolution":"2160","hdr":true,"codec":"hevc"});
    let results = query(&db, &filter, 0).unwrap();
    assert_eq!(results.len(), 1);
    assert_eq!(results[0]["id"], "two");
    assert!(query(&db, &json!({"minutes":75}), 0).unwrap().is_empty());
    assert!(
        query(&db, &json!({"genre":"%' OR 1=1 --"}), 0)
            .unwrap()
            .is_empty()
    );
    assert!(query(&db, &filter, 1).unwrap().is_empty());
}

#[test]
fn episodes_respect_season_and_exclude_extras() {
    let dir = tempfile::tempdir().unwrap();
    let catalog = Catalog::open(dir.path().into(), "picks-test".into()).unwrap();
    let db = database(catalog.database_path()).unwrap();
    for (season, episode) in [(0, 1), (1, 1), (1, 3), (2, 1)] {
        let key = format!("S{season:02}E{episode:02}");
        let data = json!({"title":"Series","season":season,"episode":episode,"item":{"name":"Episode","detail":key,"key":key,"folder":false}});
        db.execute(
            "INSERT INTO videos VALUES ('a',?1,'',?2)",
            params![key, data.to_string()],
        )
        .unwrap();
    }
    db.execute("INSERT INTO shelf(source,media,version,pinned,position,title) VALUES('a','S01E01','',0,0,'{\"finished\":true}')",[]).unwrap();
    let rows = query(&db, &json!({"series":true}), 0).unwrap();
    assert_eq!(rows.len(), 2);
    assert_eq!(rows[0]["item"]["key"], "S01E03");
    assert_eq!(rows[0]["gaps"], 1);
    assert_eq!(rows[0]["remaining"], 1);
}
