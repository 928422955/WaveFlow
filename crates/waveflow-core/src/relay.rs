use crate::Result;
use axum::{
    Router,
    body::Body,
    extract::State,
    http::{HeaderMap, Method, StatusCode, header},
    response::Response,
    routing::get,
};
use reqwest::RequestBuilder;
use std::{
    sync::{Arc, Mutex},
    time::Duration,
};
use tokio::{net::TcpListener, sync::oneshot};
use uuid::Uuid;

pub struct Relay {
    pub address: String,
    _shutdown: oneshot::Sender<()>,
}

type Upstream = Arc<Mutex<RequestBuilder>>;

/// 只处理播放器会使用的单段区间，保留开放尾端，不把未知偏移当成零。
fn requested_range(headers: &HeaderMap) -> Option<(u64, Option<u64>)> {
    let range = headers
        .get(header::RANGE)?
        .to_str()
        .ok()?
        .strip_prefix("bytes=")?;
    let (start, end) = range.split_once('-')?;
    let start = start.parse().ok()?;
    if end.is_empty() {
        return Some((start, None));
    }
    let end = end.parse().ok()?;
    (end >= start).then_some((start, Some(end)))
}

/// 核对响应偏移与长度；忽略非零定位并从头回传的服务器不能当作定位成功。
fn valid_segment(headers: &HeaderMap, expected: (u64, Option<u64>)) -> Option<()> {
    let value = headers
        .get(header::CONTENT_RANGE)?
        .to_str()
        .ok()?
        .strip_prefix("bytes ")?;
    let (span, size) = value.split_once('/')?;
    let (start, end) = span.split_once('-')?;
    let start = start.parse::<u64>().ok()?;
    let end = end.parse::<u64>().ok()?;
    if start != expected.0 || end < start || expected.1.is_some_and(|limit| end > limit) {
        return None;
    }
    if size != "*" && end >= size.parse::<u64>().ok()? {
        return None;
    }
    if let Some(length) = headers.get(header::CONTENT_LENGTH)
        && length.to_str().ok()?.parse::<u64>().ok()? != (end - start).checked_add(1)?
    {
        return None;
    }
    Some(())
}

/// 短暂网关错误仅重试一次，已开始传输的正文不在中途拼接。
async fn fetch(
    request: RequestBuilder,
    method: &Method,
) -> std::result::Result<reqwest::Response, StatusCode> {
    let (client, built) = request.build_split();
    let mut request = built.map_err(|_| StatusCode::BAD_GATEWAY)?;
    *request.method_mut() = method.clone();
    let retry = request.try_clone();
    let first = client.execute(request).await;
    let temporary = match &first {
        Ok(response) => matches!(
            response.status(),
            StatusCode::BAD_GATEWAY | StatusCode::SERVICE_UNAVAILABLE | StatusCode::GATEWAY_TIMEOUT
        ),
        Err(error) => error.is_connect() && !error.is_timeout(),
    };
    if temporary && let Some(next) = retry {
        drop(first);
        tokio::time::sleep(Duration::from_millis(150)).await;
        return client
            .execute(next)
            .await
            .map_err(|_| StatusCode::BAD_GATEWAY);
    }
    first.map_err(|_| StatusCode::BAD_GATEWAY)
}

/// 仅转发播放需要的字节区间，不代理任意 URL、Cookie 或重定向。
async fn forward(
    State(source): State<Upstream>,
    method: Method,
    headers: HeaderMap,
) -> std::result::Result<Response, StatusCode> {
    let mut request = source
        .lock()
        .map_err(|_| StatusCode::INTERNAL_SERVER_ERROR)?
        .try_clone()
        .ok_or(StatusCode::INTERNAL_SERVER_ERROR)?;
    let expected = requested_range(&headers);
    if let Some(range) = headers.get(header::RANGE) {
        if expected.is_none() {
            return Err(StatusCode::RANGE_NOT_SATISFIABLE);
        }
        request = request.header(header::RANGE, range);
    }
    let upstream = fetch(request, &method).await?;
    match upstream.status() {
        StatusCode::OK if expected.is_none_or(|(start, _)| start == 0) => {}
        StatusCode::PARTIAL_CONTENT
            if expected
                .and_then(|range| valid_segment(upstream.headers(), range))
                .is_some() => {}
        status if status.is_client_error() || status.is_server_error() => return Err(status),
        _ => return Err(StatusCode::BAD_GATEWAY),
    }
    if upstream
        .headers()
        .get(header::CONTENT_TYPE)
        .is_some_and(|value| {
            value
                .as_bytes()
                .get(..9)
                .is_some_and(|mime| mime.eq_ignore_ascii_case(b"text/html"))
        })
    {
        return Err(StatusCode::BAD_GATEWAY);
    }
    let mut response = Response::builder().status(upstream.status());
    for key in [
        header::ACCEPT_RANGES,
        header::CONTENT_TYPE,
        header::CONTENT_RANGE,
        header::CONTENT_LENGTH,
    ] {
        if let Some(value) = upstream.headers().get(&key) {
            response = response.header(key, value);
        }
    }
    let body = match method {
        Method::HEAD => Body::empty(),
        _ => Body::from_stream(upstream.bytes_stream()),
    };
    response.body(body).map_err(|_| StatusCode::BAD_GATEWAY)
}

impl Relay {
    /// 为单个授权资源建立随机本机地址，释放实例后停止接收新连接。
    pub async fn start(source: RequestBuilder) -> Result<Self> {
        let listener = TcpListener::bind("127.0.0.1:0")
            .await
            .map_err(|_| "network")?;
        let path = format!("/{}", Uuid::new_v4());
        let address = format!(
            "http://{}{path}",
            listener.local_addr().map_err(|_| "network")?
        );
        let router = Router::new()
            .route(&path, get(forward))
            .with_state(Arc::new(Mutex::new(source)));
        let (shutdown, closed) = oneshot::channel();
        tokio::spawn(async move {
            let _ = axum::serve(listener, router)
                .with_graceful_shutdown(async move {
                    let _ = closed.await;
                })
                .await;
        });
        Ok(Self {
            address,
            _shutdown: shutdown,
        })
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::sources::client;
    use std::sync::atomic::{AtomicUsize, Ordering};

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
}
