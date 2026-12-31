use crate::Result;
use axum::{
    Router,
    body::{Body, Bytes},
    extract::State,
    http::{HeaderMap, HeaderValue, Method, StatusCode, header},
    response::Response,
    routing::get,
};
use futures_util::{StreamExt, TryStreamExt, stream};
use reqwest::RequestBuilder;
use std::{
    sync::{
        Arc, Mutex, OnceLock,
        atomic::{AtomicBool, Ordering},
    },
    time::{Duration, Instant},
};
use tokio::{net::TcpListener, sync::watch};
use uuid::Uuid;

pub struct Relay {
    timing: Arc<FirstByte>,
    pub address: String,
    revision: Option<Arc<OpeningRevision>>,
    _shutdown: watch::Sender<()>,
}

struct OpeningRevision {
    validator: Option<HeaderValue>,
    stale: AtomicBool,
}

impl OpeningRevision {
    /// 失效的预取地址只重新解析一次；临时网络故障仍交给常规重试。
    fn outdated(&self, method: &Method, response: &reqwest::Response) -> bool {
        if matches!(
            response.status(),
            StatusCode::UNAUTHORIZED
                | StatusCode::FORBIDDEN
                | StatusCode::NOT_FOUND
                | StatusCode::GONE
        ) {
            return true;
        }
        method == Method::GET
            && response.status().is_success()
            && self
                .validator
                .as_ref()
                .is_some_and(|expected| strong_validator(response.headers()) != Some(expected))
    }
}

#[derive(Default)]
struct FirstByte {
    requested: OnceLock<Instant>,
    received: OnceLock<Option<Duration>>,
}

#[derive(Clone)]
struct Upstream {
    timing: Arc<FirstByte>,
    request: Arc<Mutex<RequestBuilder>>,
    closed: watch::Receiver<()>,
    opening: Arc<Mutex<Option<Opening>>>,
    revision: Option<Arc<OpeningRevision>>,
}

pub struct Opening {
    bytes: Bytes,
    validator: HeaderValue,
    mime: HeaderValue,
    total: u64,
}

/// 仅在字节位置和版本都能核对时允许衔接两个独立响应。
fn strong_validator(headers: &HeaderMap) -> Option<&HeaderValue> {
    headers.get(header::ETAG).filter(|tag| {
        let bytes = tag.as_bytes();
        bytes.len() >= 2
            && bytes.starts_with(b"\"")
            && bytes.ends_with(b"\"")
            && bytes[1..bytes.len() - 1]
                .iter()
                .all(|byte| matches!(byte, 0x21 | 0x23..=0x7e | 0x80..=0xff))
            && headers.get_all(header::ETAG).iter().nth(1).is_none()
    })
}

impl Opening {
    /// 只尝试一次有界首段；未返回精确区间、强 ETag 或明确视频类型则走普通播放。
    pub async fn read(request: RequestBuilder) -> Option<Self> {
        const LIMIT: u64 = 1024 * 1024;
        let response = request
            .header(header::RANGE, format!("bytes=0-{}", LIMIT - 1))
            .timeout(Duration::from_secs(3))
            .send()
            .await
            .ok()?;
        let headers = response.headers();
        if response.status() != StatusCode::PARTIAL_CONTENT
            || headers.contains_key(header::CONTENT_ENCODING)
            || response.content_length() != Some(LIMIT)
        {
            return None;
        }
        valid_segment(headers, (0, Some(LIMIT - 1)))?;
        let total = headers
            .get(header::CONTENT_RANGE)?
            .to_str()
            .ok()?
            .split_once('/')?
            .1
            .parse::<u64>()
            .ok()?;
        let validator = strong_validator(headers)?.clone();
        let mime = headers.get(header::CONTENT_TYPE)?.clone();
        let kind = mime
            .to_str()
            .ok()?
            .split(';')
            .next()?
            .trim()
            .to_ascii_lowercase();
        if total <= LIMIT || !(kind.starts_with("video/") || kind == "application/octet-stream") {
            return None;
        }
        let bytes = response.bytes().await.ok()?;
        if bytes.len() as u64 != LIMIT {
            return None;
        }
        Some(Self {
            bytes,
            validator,
            mime,
            total,
        })
    }

    /// 首次从零播放时消费内存首段；播放真正开始后才拉取剩余字节，版本不符即中止。
    fn response(self, source: Upstream, ranged: bool) -> std::result::Result<Response, StatusCode> {
        let end = self.total - 1;
        let offset = self.bytes.len() as u64;
        let mut reply = Response::builder()
            .header(header::CONTENT_TYPE, self.mime)
            .header(header::ACCEPT_RANGES, "bytes")
            .header(header::CONTENT_LENGTH, self.total);
        if ranged {
            reply = reply.status(206).header(
                header::CONTENT_RANGE,
                format!("bytes 0-{end}/{}", self.total),
            );
        }
        let first = stream::iter([Ok::<_, std::io::Error>(self.bytes)]);
        let rest = stream::once(Self::remaining(source, offset, self.total, self.validator))
            .map_ok(|body| body.into_data_stream().map_err(std::io::Error::other))
            .try_flatten();
        reply
            .body(Body::from_stream(first.chain(rest)))
            .map_err(|_| StatusCode::BAD_GATEWAY)
    }

    /// 从首段末尾衔接同一文件的剩余内容，切片或退出后不再等待上游。
    async fn remaining(
        source: Upstream,
        offset: u64,
        total: u64,
        validator: HeaderValue,
    ) -> std::io::Result<Body> {
        let end = total - 1;
        let request = source
            .request
            .lock()
            .ok()
            .and_then(|request| request.try_clone())
            .ok_or(std::io::ErrorKind::InvalidInput)?
            .header(header::RANGE, format!("bytes={offset}-{end}"))
            .header(header::IF_RANGE, validator.clone());
        let mut closed = source.closed.clone();
        let upstream = tokio::select! {
            biased;
            _ = closed.changed() => return Err(std::io::ErrorKind::Interrupted.into()),
            result = fetch(request, &Method::GET) => result.map_err(|_| std::io::ErrorKind::UnexpectedEof)?,
        };
        if !same_segment(&upstream, &validator, offset, total)
            || upstream.headers()[header::CONTENT_RANGE] != format!("bytes {offset}-{end}/{total}")
        {
            if let Some(revision) = &source.revision {
                revision.stale.store(true, Ordering::Relaxed);
            }
            return Err(std::io::ErrorKind::InvalidData.into());
        }
        Ok(Transfer::body(source, upstream, offset))
    }
}

/// 预读衔接和异常续传共用版本、区间、长度检查，不能拼入转码或压缩响应。
fn same_segment(
    response: &reqwest::Response,
    validator: &HeaderValue,
    offset: u64,
    limit: u64,
) -> bool {
    response.status() == StatusCode::PARTIAL_CONTENT
        && strong_validator(response.headers()) == Some(validator)
        && !response.headers().contains_key(header::CONTENT_ENCODING)
        && response.content_length() == Some(limit - offset)
        && valid_segment(response.headers(), (offset, Some(limit - 1))).is_some()
}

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

/// 短暂网关错误仅重试一次，不重试鉴权和协议错误。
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

struct Transfer {
    source: Upstream,
    response: reqwest::Response,
    validator: HeaderValue,
    offset: u64,
    limit: u64,
    attempts: usize,
}

impl Transfer {
    /// 只续传长度已知、未压缩且带强 ETag 的原片；没有可靠版本标识时交给播放器处理。
    fn body(source: Upstream, response: reqwest::Response, offset: u64) -> Body {
        let validator = strong_validator(response.headers());
        let limit = response
            .content_length()
            .and_then(|length| offset.checked_add(length));
        let Some((validator, limit)) = validator.cloned().zip(limit) else {
            return Body::from_stream(response.bytes_stream());
        };
        if response.headers().contains_key(header::CONTENT_ENCODING) {
            return Body::from_stream(response.bytes_stream());
        }
        let transfer = Self {
            source,
            response,
            validator,
            offset,
            limit,
            attempts: 0,
        };
        Body::from_stream(stream::try_unfold(transfer, |mut transfer| async move {
            loop {
                if transfer.offset == transfer.limit {
                    return Ok::<_, std::io::Error>(None);
                }
                let mut closed = transfer.source.closed.clone();
                tokio::select! {
                    biased;
                    _ = closed.changed() => return Err(std::io::ErrorKind::Interrupted.into()),
                    chunk = transfer.response.chunk() => {
                        if let Ok(Some(bytes)) = chunk {
                            let length = bytes.len() as u64;
                            if length > transfer.limit - transfer.offset {
                                return Err(std::io::ErrorKind::InvalidData.into());
                            }
                            transfer.offset += length;
                            return Ok(Some((bytes, transfer)));
                        }
                    }
                }
                tokio::select! {
                    biased;
                    _ = closed.changed() => return Err(std::io::ErrorKind::Interrupted.into()),
                    result = transfer.resume() => result?,
                }
            }
        }))
    }

    /// 续传使用原授权和精确剩余区间；版本变化、返回整片或区间错误时中止。
    async fn resume(&mut self) -> std::io::Result<()> {
        let end = self.limit - 1;
        while let Some(delay) = [150, 500, 1500].get(self.attempts) {
            self.attempts += 1;
            tokio::time::sleep(Duration::from_millis(*delay)).await;
            let request = self
                .source
                .request
                .lock()
                .ok()
                .and_then(|request| request.try_clone())
                .ok_or(std::io::ErrorKind::InvalidInput)?;
            let result = request
                .header(header::RANGE, format!("bytes={}-{end}", self.offset))
                .header(header::IF_RANGE, self.validator.clone())
                .send()
                .await;
            let Ok(response) = result else {
                continue;
            };
            if matches!(response.status().as_u16(), 502..=504) {
                continue;
            }
            if !same_segment(&response, &self.validator, self.offset, self.limit) {
                if let Some(revision) = &self.source.revision {
                    revision.stale.store(true, Ordering::Relaxed);
                }
                return Err(std::io::ErrorKind::InvalidData.into());
            }
            self.response = response;
            return Ok(());
        }
        Err(std::io::ErrorKind::UnexpectedEof.into())
    }
}

/// 仅转发播放需要的字节区间，不代理任意 URL、Cookie 或重定向。
async fn forward(
    State(source): State<Upstream>,
    method: Method,
    headers: HeaderMap,
) -> std::result::Result<Response, StatusCode> {
    if source
        .revision
        .as_ref()
        .is_some_and(|revision| revision.stale.load(Ordering::Relaxed))
    {
        return Err(StatusCode::PRECONDITION_FAILED);
    }
    let mut request = source
        .request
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
    if method == Method::GET && (expected.is_none() || expected == Some((0, None))) {
        let opening = source
            .opening
            .lock()
            .map_err(|_| StatusCode::INTERNAL_SERVER_ERROR)?
            .take();
        if let Some(opening) = opening {
            let _ = source.timing.received.set(None);
            return opening.response(source, expected.is_some());
        }
    }
    if method == Method::GET {
        source.timing.requested.get_or_init(Instant::now);
    }
    let upstream = fetch(request, &method).await?;
    if let Some(revision) = &source.revision
        && revision.outdated(&method, &upstream)
    {
        revision.stale.store(true, Ordering::Relaxed);
        return Err(StatusCode::PRECONDITION_FAILED);
    }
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
        _ => {
            let timing = source.timing.clone();
            let body = Transfer::body(source, upstream, expected.map_or(0, |range| range.0));
            if timing.received.get().is_some() {
                body
            } else {
                Body::from_stream(body.into_data_stream().inspect_ok(move |chunk| {
                    if !chunk.is_empty()
                        && let Some(start) = timing.requested.get()
                    {
                        timing.received.get_or_init(|| Some(start.elapsed()));
                    }
                }))
            }
        }
    };
    response.body(body).map_err(|_| StatusCode::BAD_GATEWAY)
}

impl Relay {
    /// 从原片 GET 到首个非空响应体；预取命中不伪造一次网络耗时。
    pub fn first_byte_ms(&self) -> Option<u64> {
        self.timing
            .received
            .get()
            .and_then(Option::as_ref)
            .map(|delay| delay.as_millis() as u64)
    }

    /// 预取地址失效或首段不再匹配时，通知播放器丢弃本次预取并重新解析。
    pub fn stale_opening(&self) -> bool {
        self.revision
            .as_ref()
            .is_some_and(|revision| revision.stale.load(Ordering::Relaxed))
    }

    /// 为单个授权资源建立随机本机地址，释放实例后停止接收新连接。
    pub async fn start(source: RequestBuilder) -> Result<Self> {
        Self::serve(source, None, None).await
    }

    /// 即使没有预读字节，预取的播放地址也可能在切集前失效。
    pub async fn with_opening(source: RequestBuilder, opening: Option<Opening>) -> Result<Self> {
        let revision = Arc::new(OpeningRevision {
            validator: opening.as_ref().map(|entry| entry.validator.clone()),
            stale: AtomicBool::new(false),
        });
        Self::serve(source, opening, Some(revision)).await
    }

    /// 普通播放不持有预取标记，重新解析后再次失败不能继续循环重开。
    async fn serve(
        source: RequestBuilder,
        opening: Option<Opening>,
        revision: Option<Arc<OpeningRevision>>,
    ) -> Result<Self> {
        let listener = TcpListener::bind("127.0.0.1:0")
            .await
            .map_err(|_| "network")?;
        let path = format!("/{}", Uuid::new_v4());
        let address = format!(
            "http://{}{path}",
            listener.local_addr().map_err(|_| "network")?
        );
        let (shutdown, mut closed) = watch::channel(());
        let timing = Arc::new(FirstByte::default());
        let router = Router::new()
            .route(&path, get(forward))
            .with_state(Upstream {
                timing: timing.clone(),
                request: Arc::new(Mutex::new(source)),
                opening: Arc::new(Mutex::new(opening)),
                revision: revision.clone(),
                closed: closed.clone(),
            });
        tokio::spawn(async move {
            let _ = axum::serve(listener, router)
                .with_graceful_shutdown(async move {
                    let _ = closed.changed().await;
                })
                .await;
        });
        Ok(Self {
            timing,
            address,
            revision,
            _shutdown: shutdown,
        })
    }
}

#[cfg(test)]
mod tests {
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
}
