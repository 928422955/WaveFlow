use super::*;
use crate::sources::client;
use std::sync::atomic::{AtomicUsize, Ordering};

/// 仅预取结果失效时要求重新解析，普通播放不能因此进入循环。
#[tokio::test]
async fn expired_prefetch() {
    let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
    let endpoint = format!("http://{}", listener.local_addr().unwrap());
    let mut router = Router::new();
    for code in [401, 403, 404, 410, 500] {
        let status = StatusCode::from_u16(code).unwrap();
        router = router.route(&format!("/{code}"), get(move || async move { status }));
    }
    let server = tokio::spawn(async move { axum::serve(listener, router).await.unwrap() });
    let http = client().unwrap();
    for code in [401, 403, 404, 410, 500] {
        let url = format!("{endpoint}/{code}");
        let prepared = Relay::with_opening(http.get(&url), None).await.unwrap();
        let reply = http.get(&prepared.address).send().await.unwrap();
        assert_eq!(prepared.stale_opening(), code != 500);
        assert_eq!(
            reply.status().as_u16(),
            if code == 500 { code } else { 412 }
        );
        let direct = Relay::start(http.get(&url)).await.unwrap();
        let reply = http.get(&direct.address).send().await.unwrap();
        assert_eq!(reply.status().as_u16(), code);
        assert!(!direct.stale_opening());
    }
    server.abort();
}

/// 首段只读一次；续传必须从下一字节开始，文件变更时绝不拼接。
#[tokio::test]
async fn opening_range() {
    for replaced in [false, true] {
        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let endpoint = format!("http://{}/film", listener.local_addr().unwrap());
        let router = Router::new().route(
            "/film",
            get(move |headers: HeaderMap| async move {
                let reply = Response::builder()
                    .status(206)
                    .header(header::CONTENT_TYPE, "video/mp4");
                if headers[header::RANGE] == "bytes=0-1048575" {
                    return reply
                        .header(header::ETAG, "\"one\"")
                        .header(header::CONTENT_RANGE, "bytes 0-1048575/1048579")
                        .body(Body::from(vec![1_u8; 1048576]))
                        .unwrap();
                }
                assert_eq!(headers[header::RANGE], "bytes=1048576-1048578");
                assert_eq!(headers[header::IF_RANGE], "\"one\"");
                reply
                    .header(header::ETAG, if replaced { "\"two\"" } else { "\"one\"" })
                    .header(header::CONTENT_RANGE, "bytes 1048576-1048578/1048579")
                    .body(Body::from("end"))
                    .unwrap()
            }),
        );
        let service = tokio::spawn(async move { axum::serve(listener, router).await.unwrap() });
        let http = client().unwrap();
        let opening = Opening::read(http.get(&endpoint)).await.unwrap();
        let relay = Relay::with_opening(http.get(&endpoint), Some(opening))
            .await
            .unwrap();
        let response = http
            .get(&relay.address)
            .header(header::RANGE, "bytes=0-")
            .send()
            .await
            .unwrap();
        assert_eq!(response.status(), 206);
        assert_eq!(
            response.headers()[header::CONTENT_RANGE],
            "bytes 0-1048578/1048579"
        );
        let bytes = response.bytes().await;
        assert_eq!(relay.stale_opening(), replaced);
        if replaced {
            assert!(bytes.is_err());
            let blocked = http
                .get(&relay.address)
                .header(header::RANGE, "bytes=4-")
                .send()
                .await
                .unwrap();
            assert_eq!(blocked.status(), StatusCode::PRECONDITION_FAILED);
        } else {
            let bytes = bytes.unwrap();
            assert!(bytes[..1048576].iter().all(|byte| *byte == 1));
            assert_eq!(&bytes[1048576..], b"end");
        }
        service.abort();
    }
}

/// 不接纳全量响应、弱版本标识、错误页与错误长度。
#[tokio::test]
async fn invalid_opening() {
    for (status, tag, mime, length) in [
        (200, "\"one\"", "video/mp4", 1048576),
        (206, "W/\"one\"", "video/mp4", 1048576),
        (206, "\"one\", \"two\"", "video/mp4", 1048576),
        (206, "\"one\"", "text/html", 1048576),
        (206, "\"one\"", "video/mp4", 1048575),
    ] {
        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let endpoint = format!("http://{}/film", listener.local_addr().unwrap());
        let router = Router::new().route(
            "/film",
            get(move || async move {
                Response::builder()
                    .status(status)
                    .header(header::ETAG, tag)
                    .header(header::CONTENT_TYPE, mime)
                    .header(header::CONTENT_RANGE, "bytes 0-1048575/1048579")
                    .body(Body::from(vec![1_u8; length]))
                    .unwrap()
            }),
        );
        let service = tokio::spawn(async move { axum::serve(listener, router).await.unwrap() });
        assert!(
            Opening::read(client().unwrap().get(endpoint))
                .await
                .is_none()
        );
        service.abort();
    }
}

/// 模拟非零定位后的半包、临时 503 和文件替换，确认从准确偏移续读且不拼接新版本。
#[tokio::test]
async fn interrupted_body() {
    for replacement in [false, true] {
        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let endpoint = format!("http://{}/film", listener.local_addr().unwrap());
        let count = Arc::new(AtomicUsize::new(0));
        let counter = count.clone();
        let router = Router::new().route(
            "/film",
            get(move |headers: HeaderMap| async move {
                let attempt = counter.fetch_add(1, Ordering::SeqCst);
                let reply = Response::builder().status(206);
                if attempt == 0 {
                    assert_eq!(headers[header::RANGE], "bytes=3-9");
                    let chunks = stream::once(async { Ok("345") }).chain(stream::once(async {
                        tokio::time::sleep(Duration::from_millis(40)).await;
                        Err(std::io::Error::from(std::io::ErrorKind::ConnectionReset))
                    }));
                    return reply
                        .header(header::ETAG, "\"one\"")
                        .header(header::CONTENT_RANGE, "bytes 3-9/10")
                        .header(header::CONTENT_LENGTH, "7")
                        .body(Body::from_stream(chunks))
                        .unwrap();
                }
                assert_eq!(headers[header::RANGE], "bytes=6-9");
                assert_eq!(headers[header::IF_RANGE], "\"one\"");
                if attempt == 1 {
                    return reply.status(503).body(Body::empty()).unwrap();
                }
                reply
                    .header(
                        header::ETAG,
                        if replacement { "\"two\"" } else { "\"one\"" },
                    )
                    .header(header::CONTENT_RANGE, "bytes 6-9/10")
                    .body(Body::from("6789"))
                    .unwrap()
            }),
        );
        let service = tokio::spawn(async move { axum::serve(listener, router).await.unwrap() });
        let http = client().unwrap();
        let relay = Relay::start(http.get(endpoint)).await.unwrap();
        let bytes = http
            .get(&relay.address)
            .header(header::RANGE, "bytes=3-9")
            .send()
            .await
            .unwrap()
            .bytes()
            .await;
        if replacement {
            assert!(bytes.is_err());
        } else {
            assert_eq!(bytes.unwrap(), "3456789");
        }
        assert_eq!(count.load(Ordering::SeqCst), 3);
        service.abort();
    }
}

/// 模拟短暂不可用、错误区间、忽略区间和拒绝访问，不向播放器返回错误页。
#[tokio::test]
async fn range_recovery() {
    let count = Arc::new(AtomicUsize::new(0));
    let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
    let endpoint = format!("http://{}/film", listener.local_addr().unwrap());
    let counter = count.clone();
    let router = Router::new().route(
        "/film",
        get(move |method: Method, headers: HeaderMap| async move {
            let attempt = counter.fetch_add(1, Ordering::SeqCst);
            if method == Method::HEAD {
                return Response::builder()
                    .header("content-length", "100")
                    .body(Body::empty())
                    .unwrap();
            }
            assert_eq!(headers[header::RANGE], "bytes=7-9");
            let (status, range) = match attempt {
                0 => (503, ""),
                1 => (206, "bytes 7-9/10"),
                2 => (206, "bytes 6-8/10"),
                3 => (206, "bytes 7-8/10"),
                4 => (206, "bytes 7-9/9"),
                5 => (200, ""),
                _ => (401, ""),
            };
            Response::builder()
                .status(status)
                .header(header::CONTENT_RANGE, range)
                .body(Body::from("789"))
                .unwrap()
        }),
    );
    let service = tokio::spawn(async move { axum::serve(listener, router).await.unwrap() });
    let http = client().unwrap();
    let relay = Relay::start(http.get(endpoint)).await.unwrap();
    for status in [206, 502, 502, 502, 502, 401] {
        let response = http
            .get(&relay.address)
            .header(header::RANGE, "bytes=7-9")
            .send()
            .await
            .unwrap();
        assert_eq!(response.status(), status);
        assert_eq!(
            response.text().await.unwrap(),
            if status == 206 { "789" } else { "" }
        );
    }
    let head = http.head(&relay.address).send().await.unwrap();
    assert_eq!(head.headers()[header::CONTENT_LENGTH], "100");
    assert_eq!(count.load(Ordering::SeqCst), 8);
    service.abort();
}

/// 模拟只接受带授权请求的远端媒体，校验定位和响应头过滤。
async fn media(headers: HeaderMap) -> Response {
    assert_eq!(headers[header::RANGE], "bytes=7-9");
    assert_eq!(headers[header::AUTHORIZATION], "fixture");
    Response::builder()
        .status(206)
        .header(header::CONTENT_RANGE, "bytes 7-9/10")
        .header(header::SET_COOKIE, "private")
        .body(Body::from("789"))
        .unwrap()
}

/// 使用真实回环连接，确认 Range、响应字节和会话销毁行为。
#[tokio::test]
async fn byte_range() {
    let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
    let endpoint = format!("http://{}/movie", listener.local_addr().unwrap());
    tokio::spawn(async move {
        axum::serve(listener, Router::new().route("/movie", get(media)))
            .await
            .unwrap();
    });
    let http = client().unwrap();
    let relay = Relay::start(http.get(endpoint).header(header::AUTHORIZATION, "fixture"))
        .await
        .unwrap();
    let address = relay.address.clone();
    let response = http
        .get(&address)
        .header(header::RANGE, "bytes=7-9")
        .send()
        .await
        .unwrap();
    assert_eq!(response.status(), 206);
    assert_eq!(response.headers()[header::CONTENT_RANGE], "bytes 7-9/10");
    assert!(!response.headers().contains_key(header::SET_COOKIE));
    assert_eq!(response.text().await.unwrap(), "789");
    drop(relay);
    tokio::time::sleep(std::time::Duration::from_millis(100)).await;
    assert!(client().unwrap().get(address).send().await.is_err());
}
