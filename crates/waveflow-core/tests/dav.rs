use axum::{
    Router,
    extract::State,
    http::{HeaderMap, Method, StatusCode, Uri},
};
use std::sync::{
    Arc,
    atomic::{AtomicBool, AtomicUsize, Ordering},
};
use tokio::net::TcpListener;
use waveflow_core::{
    catalog::Catalog,
    sources::{Kind, Source},
};

#[derive(Default)]
struct Storage {
    unavailable: AtomicBool,
    requests: AtomicUsize,
}

/// 只接受逐层查询，用重复目录、带空格的路径、跨站条目和不可用子目录模拟共享盘。
async fn listing(
    State(storage): State<Arc<Storage>>,
    method: Method,
    uri: Uri,
    headers: HeaderMap,
) -> (StatusCode, String) {
    assert_eq!(method.as_str(), "PROPFIND");
    assert_eq!(headers["depth"], "1");
    storage.requests.fetch_add(1, Ordering::SeqCst);
    let paths = match uri.path() {
        "/dav/" => vec![
            "/dav/",
            "/dav/Film.2023.mkv",
            "/dav/Tide%20Line/",
            "/dav/Tide%20Line/",
            "https://example.org/other/",
        ],
        "/dav/Tide%20Line/" if storage.unavailable.load(Ordering::SeqCst) => {
            return (StatusCode::SERVICE_UNAVAILABLE, String::new());
        }
        "/dav/Tide%20Line/" => vec![
            "/dav/Tide%20Line/S01E01.mkv",
            "/dav/Tide%20Line/S03E02.mkv",
            "/dav/Tide%20Line/poster.jpg",
        ],
        _ => return (StatusCode::NOT_FOUND, String::new()),
    };
    let mut xml = String::from("<d:multistatus xmlns:d=\"DAV:\">");
    for href in paths {
        xml.push_str(&format!("<d:response><d:href>{href}</d:href></d:response>"));
    }
    xml.push_str("</d:multistatus>");
    (StatusCode::MULTI_STATUS, xml)
}

/// 验证增量更新、播放键保真、撤销与部分离线时旧索引保留。
#[tokio::test]
async fn scan_dav() {
    let storage = Arc::new(Storage::default());
    let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
    let endpoint = format!("http://{}/dav/", listener.local_addr().unwrap());
    let router = Router::new().fallback(listing).with_state(storage.clone());
    let service = tokio::spawn(async move { axum::serve(listener, router).await.unwrap() });
    let temp = tempfile::tempdir().unwrap();
    let catalog = Catalog::open(temp.path().into(), "dav-fixture".into()).unwrap();
    catalog
        .add(
            Source {
                id: "dav".into(),
                kind: Kind::Dav,
                name: "Remote".into(),
                endpoint,
                account: String::new(),
                secured: false,
            },
            String::new(),
        )
        .unwrap();
    let first = catalog.scan_dav("dav", || true, |_, _| true).await.unwrap();
    assert_eq!(first.updated, 3);
    assert_eq!(first.skipped, 0);
    assert_eq!(storage.requests.load(Ordering::SeqCst), 2);
    let episode = first
        .entries
        .iter()
        .find(|item| item.season == Some(3))
        .unwrap();
    assert_eq!(episode.title, "Tide Line");
    assert_eq!(episode.item.key, "/dav/Tide%20Line/S03E02.mkv");
    assert_eq!(
        catalog
            .scan_dav("dav", || true, |_, _| true)
            .await
            .unwrap()
            .updated,
        0
    );
    assert_eq!(
        catalog
            .scan_dav("dav", || true, |_, _| false)
            .await
            .err()
            .as_deref(),
        Some("cancelled")
    );
    assert_eq!(storage.requests.load(Ordering::SeqCst), 5);
    storage.unavailable.store(true, Ordering::SeqCst);
    let partial = catalog.scan_dav("dav", || true, |_, _| true).await.unwrap();
    assert_eq!(partial.skipped, 1);
    assert_eq!(partial.entries.len(), 3);
    assert_eq!(catalog.search_titles("Tide Line").unwrap().len(), 2);
    service.abort();
}

#[tokio::test]
async fn playlist_resolves_anonymously_without_forwarding_dav_headers() {
    let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
    let endpoint = format!("http://{}/dav/", listener.local_addr().unwrap());
    let handler = |uri: Uri, headers: HeaderMap| async move {
        assert!(headers.contains_key("authorization"));
        match uri.path() {
            "/dav/film.strm" => "\u{feff}https://media.invalid/movie.mp4\n".to_owned(),
            "/dav/large.strm" => "x".repeat(16385),
            "/dav/bad.strm" => "https://media.invalid/movie.mkv\nHeader: value".to_owned(),
            _ => "file:///C:/movie.mp4".to_owned(),
        }
    };
    let service = tokio::spawn(async move {
        axum::serve(listener, Router::new().fallback(handler))
            .await
            .unwrap()
    });
    let source = Source {
        id: "dav".into(),
        kind: Kind::Dav,
        name: "DAV".into(),
        endpoint,
        account: String::new(),
        secured: false,
    };
    let waveflow_core::sources::Target::Network(request, ..) =
        source.resolve("fixture", "film.strm", None).await.unwrap()
    else {
        panic!()
    };
    let request = request.build().unwrap();
    assert_eq!(request.url().as_str(), "https://media.invalid/movie.mp4");
    assert!(!request.headers().contains_key("authorization"));
    for key in ["../film.strm", "bad.strm", "large.strm", "file.strm"] {
        assert!(source.resolve("fixture", key, None).await.is_err());
    }
    service.abort();
}
