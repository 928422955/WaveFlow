use super::{Catalog, PublicProvider, PublicSubtitle, client, extension};
use futures_util::{StreamExt, stream};
use reqwest::{Client, Url, header};
use std::{collections::HashSet, time::Duration};

const HEAD_BYTES: usize = 18;
const MAX_CHECKS: usize = 24;

/// 只识别已写入两个替换字符、随后仍为交错零字节的原始文件头。
fn broken_header(data: &[u8]) -> bool {
    data.len() >= HEAD_BYTES
        && data.starts_with(b"\xef\xbf\xbd\xef\xbf\xbd")
        && [6, 7].into_iter().any(|offset| {
            data[offset..HEAD_BYTES]
                .iter()
                .step_by(2)
                .all(|byte| *byte == 0)
        })
}

impl PublicSubtitle {
    /// 仅供原生会话按完整的已验证地址区分副本，不把下载地址传给渲染层。
    pub fn content_key(&self) -> &Url {
        &self.url
    }
}

impl Catalog {
    /// 只检查手动搜索中的无时长候选，优先 ASS/SSA；本地可用缓存不参与远端筛除。
    pub fn inspection_batch(&self, entries: &[PublicSubtitle]) -> Vec<PublicSubtitle> {
        let mut pending: Vec<_> = entries
            .iter()
            .filter(|entry| entry.provider == PublicProvider::Xunlei && entry.duration_ms.is_none())
            .collect();
        pending
            .sort_by_key(|entry| !matches!(extension(&entry.name).as_deref(), Some("ass" | "ssa")));
        pending
            .into_iter()
            .filter(|entry| {
                self.cached_public(entry.provider, entry.id, &entry.name)
                    .is_err()
            })
            .take(MAX_CHECKS)
            .cloned()
            .collect()
    }
}

/// 服务器可忽略 Range，但部分响应必须声明起点为零，且至少覆盖所需字节。
fn starts_at_zero(response: &reqwest::Response) -> bool {
    if !matches!(response.status().as_u16(), 200 | 206) {
        return false;
    }
    if response
        .headers()
        .get(header::CONTENT_ENCODING)
        .is_some_and(|value| value != "identity")
    {
        return false;
    }
    let Some(range) = response.headers().get(header::CONTENT_RANGE) else {
        return response.status().as_u16() == 200;
    };
    let Some((end, size)) = range
        .to_str()
        .ok()
        .and_then(|value| value.strip_prefix("bytes 0-"))
        .and_then(|value| value.split_once('/'))
    else {
        return false;
    };
    end.parse::<u64>().is_ok_and(|last| {
        last >= 17 && (size == "*" || size.parse::<u64>().is_ok_and(|total| total > last))
    })
}

enum Verdict {
    Keep,
    Broken,
    Limited,
}

/// 只拷贝前 18 字节，即使服务端返回整个文件也不等待尾部。
async fn inspect_one(http: &Client, entry: &PublicSubtitle) -> Verdict {
    let Ok(mut response) = http
        .get(entry.url.clone())
        .header(header::RANGE, "bytes=0-17")
        .header(header::ACCEPT_ENCODING, "identity")
        .send()
        .await
    else {
        return Verdict::Keep;
    };
    if response.status().as_u16() == 429 {
        return Verdict::Limited;
    }
    if !starts_at_zero(&response) {
        return Verdict::Keep;
    }
    let mut head = [0; HEAD_BYTES];
    let mut read = 0;
    while let Ok(Some(chunk)) = response.chunk().await {
        let count = chunk.len().min(HEAD_BYTES - read);
        head[read..read + count].copy_from_slice(&chunk[..count]);
        read += count;
        if read == HEAD_BYTES {
            return if broken_header(&head) {
                Verdict::Broken
            } else {
                Verdict::Keep
            };
        }
    }
    Verdict::Keep
}

/// 取消或到期会直接释放在途请求；限流后不再补位，未确定的条目保留。
async fn inspect_headers(entries: &[PublicSubtitle], budget: Duration) -> HashSet<Url> {
    let mut broken = HashSet::new();
    let Ok(http) = client() else {
        return broken;
    };
    let batch = entries
        .iter()
        .filter(|entry| entry.provider == PublicProvider::Xunlei)
        .take(MAX_CHECKS)
        .cloned()
        .collect::<Vec<_>>();
    let mut tasks = stream::iter(batch)
        .map(|entry| {
            let client = http.clone();
            async move {
                let verdict = inspect_one(&client, &entry).await;
                (entry, verdict)
            }
        })
        .buffer_unordered(3);
    let _ = tokio::time::timeout(budget, async {
        while let Some((entry, verdict)) = tasks.next().await {
            match verdict {
                Verdict::Limited => break,
                Verdict::Broken => {
                    broken.insert(entry.url);
                }
                Verdict::Keep => {}
            }
        }
    })
    .await;
    broken
}

/// 输入只能来自原生候选池；预检期间若副本已被完整下载并缓存，则保留本机版本。
pub async fn inspect_subtitles(catalog: &Catalog, entries: &[PublicSubtitle]) -> HashSet<Url> {
    let mut broken = inspect_headers(entries, Duration::from_millis(6500)).await;
    for entry in entries {
        if broken.contains(&entry.url)
            && catalog
                .cached_public(entry.provider, entry.id, &entry.name)
                .is_ok()
        {
            broken.remove(&entry.url);
        }
    }
    broken
}

#[cfg(test)]
mod tests {
    use super::*;
    use axum::{Router, body::Body, http::HeaderMap, response::Response, routing::get};
    use futures_util::{StreamExt, stream};
    use std::convert::Infallible;
    use std::fs;
    use std::sync::{
        Arc,
        atomic::{AtomicUsize, Ordering},
    };
    use tokio::net::TcpListener;

    const BROKEN: &[u8] = b"\xef\xbf\xbd\xef\xbf\xbd[\0S\0c\0r\0i\0p\0";
    const VALID: &[u8] =
        b"[Script Info]\n[Events]\nDialogue: 0,0:00:01.00,0:00:02.00,Default,,0,0,0,,hello\n";

    /// 合成候选只指向测试监听器，不接受前端提供的地址。
    fn entry(base: &str, path: &str, id: u64) -> PublicSubtitle {
        PublicSubtitle {
            id,
            provider: PublicProvider::Xunlei,
            url: format!("{base}/{path}").parse().unwrap(),
            name: "Harbour.ass".into(),
            release: String::new(),
            language: String::new(),
            duration_ms: None,
        }
    }

    /// 两处特征必须同时出现，字节不足和正常 BOM 都不能删。
    #[test]
    fn header_signature() {
        assert!(broken_header(BROKEN));
        assert!(broken_header(b"\xef\xbf\xbd\xef\xbf\xbd\0[\0S\0c\0r\0i\0p"));
        for size in 0..18 {
            assert!(!broken_header(&BROKEN[..size]));
        }
        for bytes in [
            &b"\xff\xfe[\0S\0c\0r\0i\0p\0t\0 \0"[..],
            b"\xfe\xff\0[\0S\0c\0r\0i\0p\0t\0 ",
            b"\xef\xbb\xbf[Script Info]\n[Events]",
            b"\xef\xbf\xbd\xef\xbf\xbd[Script Info]",
            b"\xef\xbf\xbd\xef\xbf\xbd[\0S\0c\0r\0i\0px",
        ] {
            assert!(!broken_header(bytes));
        }
    }

    /// 优先无时长脚本字幕，跳过其他服务、已缓存和时长有效的文件。
    #[test]
    fn bounded_candidates() {
        let temp = tempfile::tempdir().unwrap();
        let catalog = Catalog::open(temp.path().into(), "test".into()).unwrap();
        let mut rows: Vec<_> = (0..32)
            .map(|id| entry("http://127.0.0.1", &id.to_string(), id))
            .collect();
        rows[0].name = "Harbour.srt".into();
        rows[1].provider = PublicProvider::Open;
        rows[2].duration_ms = Some(120);
        rows[3].name = "Harbour.SSA".into();
        fs::create_dir_all(catalog.subtitle_dir()).unwrap();
        fs::write(catalog.subtitle_dir().join("xunlei-4.ass"), VALID).unwrap();
        let batch = catalog.inspection_batch(&rows);
        assert_eq!(batch.len(), 24);
        assert_eq!(batch[0].id, 3);
        assert_eq!(batch[1].id, 5);
        assert_eq!(batch.last().unwrap().id, 27);
    }

    /// 头部分片发送后永不结束，必须在 18 字节处停读；异常响应和偏移错误均保留。
    #[tokio::test]
    async fn partial_reads() {
        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let base = format!("http://{}", listener.local_addr().unwrap());
        let router = Router::new().route("/{kind}",get(|axum::extract::Path(kind):axum::extract::Path<String>, headers:HeaderMap| async move {
            assert_eq!(headers["range"],"bytes=0-17");
            assert_eq!(headers["accept-encoding"],"identity");
            let reply = Response::builder();
            let response = match kind.as_str() {
                "whole" => reply.status(200),
                "partial" => reply.status(206).header("content-range","bytes 0-17/501"),
                "offset" => reply.status(206).header("content-range","bytes 1-18/501"),
                "short" => return reply.status(200).body(Body::from(&BROKEN[..17])).unwrap(),
                "limited" => return reply.status(429).body(Body::empty()).unwrap(),
                "unavailable" => return reply.status(503).body(Body::from(BROKEN)).unwrap(),
                _ => reply.status(206),
            };
            let chunks = stream::iter([Ok::<_,Infallible>(&BROKEN[..5]),Ok(&BROKEN[5..])]).chain(stream::pending());
            response.body(Body::from_stream(chunks)).unwrap()
        }));
        let server = tokio::spawn(async move { axum::serve(listener, router).await.unwrap() });
        let rows: Vec<_> = [
            "whole",
            "partial",
            "offset",
            "short",
            "unavailable",
            "missing",
        ]
        .iter()
        .enumerate()
        .map(|(index, path)| entry(&base, path, index as u64))
        .collect();
        let rejected = tokio::time::timeout(
            Duration::from_secs(2),
            inspect_headers(&rows, Duration::from_secs(6)),
        )
        .await
        .unwrap();
        assert_eq!(rejected.len(), 2);
        assert!(rejected.contains(&rows[0].url) && rejected.contains(&rows[1].url));
        server.abort();
    }

    /// 构造同名的 23 份副本，逐个核对完整地址，而不是只比较聚合后的行数。
    #[tokio::test]
    async fn mixed_copies_before_aggregation() {
        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let base = format!("http://{}", listener.local_addr().unwrap());
        let router = Router::new().route(
            "/{index}",
            get(
                |axum::extract::Path(index): axum::extract::Path<usize>| async move {
                    if index < 20 && index % 2 == 0 {
                        return BROKEN.to_vec();
                    }
                    match index % 3 {
                        0 => VALID[..18].to_vec(),
                        1 => b"\xff\xfe[\0S\0c\0r\0i\0p\0t\0 \0".to_vec(),
                        _ => b"\xfe\xff\0[\0S\0c\0r\0i\0p\0t\0 ".to_vec(),
                    }
                },
            ),
        );
        let server = tokio::spawn(async move { axum::serve(listener, router).await.unwrap() });
        let temp = tempfile::tempdir().unwrap();
        let catalog = Catalog::open(temp.path().into(), "test".into()).unwrap();
        let entries = (0..23)
            .map(|index| entry(&base, &index.to_string(), index))
            .collect::<Vec<_>>();
        let batch = catalog.inspection_batch(&entries);
        let broken = inspect_subtitles(&catalog, &batch).await;
        server.abort();
        let kept = entries
            .iter()
            .filter(|entry| !broken.contains(entry.content_key()))
            .map(|entry| entry.id)
            .collect::<Vec<_>>();
        assert_eq!(broken.len(), 10);
        assert_eq!(kept, [1, 3, 5, 7, 9, 11, 13, 15, 17, 19, 20, 21, 22]);
    }

    /// 限流立即停止追加，超时只保留已确认的损坏，不派发超额请求。
    #[tokio::test]
    async fn quota_and_deadline() {
        let reads = Arc::new(AtomicUsize::new(0));
        let counter = reads.clone();
        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let base = format!("http://{}", listener.local_addr().unwrap());
        let router = Router::new().fallback(move |uri: axum::http::Uri| {
            counter.fetch_add(1, Ordering::SeqCst);
            async move {
                match uri.path() {
                    "/limit" => (axum::http::StatusCode::TOO_MANY_REQUESTS, &b""[..]),
                    "/broken" => (axum::http::StatusCode::OK, BROKEN),
                    _ => std::future::pending().await,
                }
            }
        });
        let server = tokio::spawn(async move { axum::serve(listener, router).await.unwrap() });
        let mut rows: Vec<_> = (0..30).map(|id| entry(&base, "stall", id)).collect();
        rows[0] = entry(&base, "limit", 0);
        let limit = Duration::from_millis(450);
        assert!(inspect_headers(&rows, limit).await.is_empty());
        assert!((1..=3).contains(&reads.swap(0, Ordering::SeqCst)));
        rows[0] = entry(&base, "broken", 0);
        assert_eq!(inspect_headers(&rows, limit).await.len(), 1);
        assert_eq!(reads.load(Ordering::SeqCst), 4);
        server.abort();
    }

    /// 完整正文损坏才标记；传输及落盘失败可重试，成功回退返回真实缓存编号。
    #[tokio::test]
    async fn download_outcomes() {
        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let base = format!("http://{}", listener.local_addr().unwrap());
        let router = Router::new()
            .route("/good", get(|| async { VALID }))
            .route(
                "/incomplete",
                get(|| async { ([("content-range", "bytes 0-17/512")], &VALID[..18]) }),
            )
            .route("/bad", get(|| async { "[Script Info]\n[Events]\ninvalid" }))
            .route(
                "/retry",
                get(|| async { axum::http::StatusCode::SERVICE_UNAVAILABLE }),
            );
        let server = tokio::spawn(async move { axum::serve(listener, router).await.unwrap() });
        let temp = tempfile::tempdir().unwrap();
        let catalog = Catalog::open(temp.path().into(), "test".into()).unwrap();
        let bad = entry(&base, "bad", 1);
        let good = entry(&base, "good", 2);
        let mut rejected = HashSet::new();
        let copies = [bad.clone(), good.clone()];
        let (file, id) = catalog
            .download_public(&copies, &mut rejected)
            .await
            .unwrap();
        assert_eq!(id, 2);
        assert_eq!(fs::read(file).unwrap(), VALID);
        assert_eq!(rejected, HashSet::from([bad.url.clone()]));
        rejected.clear();
        let retry = entry(&base, "retry", 3);
        assert_eq!(
            catalog
                .download_public(&[retry, good.clone()], &mut rejected)
                .await
                .unwrap_err(),
            "server"
        );
        assert!(rejected.is_empty());
        let incomplete = entry(&base, "incomplete", 8);
        assert!(
            catalog
                .download_public(&[incomplete], &mut rejected)
                .await
                .is_err()
        );
        assert!(rejected.is_empty());
        let other = tempfile::tempdir().unwrap();
        let blocked = Catalog::open(other.path().into(), "test".into()).unwrap();
        fs::write(blocked.subtitle_dir(), b"not a directory").unwrap();
        assert_eq!(
            blocked
                .download_public(&[good], &mut rejected)
                .await
                .unwrap_err(),
            "storage"
        );
        assert!(rejected.is_empty());
        server.abort();
    }
}
