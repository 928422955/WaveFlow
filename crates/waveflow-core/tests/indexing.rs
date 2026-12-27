use serde_json::json;
use std::{fs, time::Instant};
use waveflow_core::{
    catalog::Catalog,
    sources::{Kind, Source},
};

/// 万条占位文件均由临时目录托管；计时不含创建样本，绝不读取用户目录。
#[test]
#[ignore = "需要本机临时空间和文件系统"]
fn large_index() {
    let dir = tempfile::tempdir().unwrap();
    let root = dir.path().join("movies");
    fs::create_dir(&root).unwrap();
    for number in 0..10000 {
        fs::write(root.join(format!("Tide {number:05}.2025.1080p.mkv")), []).unwrap();
    }
    let catalog = Catalog::open(dir.path().join("app"), "test-index".into()).unwrap();
    catalog
        .add(
            Source {
                id: "local".into(),
                kind: Kind::Local,
                name: "Local".into(),
                endpoint: root.to_string_lossy().into_owned(),
                account: String::new(),
                secured: false,
            },
            String::new(),
        )
        .unwrap();
    let start = Instant::now();
    let initial = catalog.scan("local").unwrap();
    let cold = start.elapsed().as_millis();
    assert_eq!(initial.updated, 10000);
    assert_eq!(initial.entries.len(), 10000);
    let start = Instant::now();
    assert_eq!(catalog.cached("local").unwrap().len(), 10000);
    let cached = start.elapsed().as_millis();
    fs::write(
        root.join("Tide 00042.2025.1080p.nfo"),
        "<movie><title>Harbor</title></movie>",
    )
    .unwrap();
    let start = Instant::now();
    let incremental = catalog.scan("local").unwrap();
    let warm = start.elapsed().as_millis();
    assert_eq!(incremental.updated, 1);
    let start = Instant::now();
    assert_eq!(catalog.search_titles("harbor").unwrap().len(), 1);
    let search = start.elapsed().as_millis();
    println!(
        "{}",
        json!({"entries":10000,"initialMs":cold,"cachedMs":cached,"oneChangedMs":warm,"searchMs":search})
    );
}
