use super::{MAX_SIZE, failure, network_reason};
use reqwest::{
    Client, Response, StatusCode, Url,
    header::{ACCEPT, ACCEPT_ENCODING, CONTENT_RANGE, RANGE},
};
use std::time::{Duration, Instant};
use waveflow_core::Result;

#[derive(Debug)]
struct Fault {
    reason: &'static str,
    status: Option<u16>,
}

impl Fault {
    /// 只重试传输中断、超时和短暂的服务端错误，不重试证书或安装包校验错误。
    fn retryable(&self) -> bool {
        match self.reason {
            "http" => matches!(self.status, Some(408 | 500 | 502 | 503 | 504)),
            "range" | "size" | "certificate" | "redirect" | "client" => false,
            _ => true,
        }
    }
}

impl From<reqwest::Error> for Fault {
    /// 保留固定错误类别，丢弃可能携带签名参数的请求地址。
    fn from(error: reqwest::Error) -> Self {
        let fallback = match () {
            _ if error.is_timeout() => "timeout",
            _ if error.is_connect() => "connect",
            _ if error.is_redirect() => "redirect",
            _ if error.is_builder() => "client",
            _ => "body",
        };
        Self {
            reason: network_reason(&error, fallback),
            status: error.status().map(|value| value.as_u16()),
        }
    }
}

#[derive(Default)]
struct Transfer {
    bytes: Vec<u8>,
    total: Option<u64>,
}

/// 必须从断点开始、覆盖至包末尾，且总长与首次响应一致，才能拼接。
fn remaining(header: &str, offset: u64, expected: Option<u64>) -> Option<u64> {
    let (range, size) = header.strip_prefix("bytes ")?.split_once('/')?;
    let (start, end) = range.split_once('-')?;
    let total = size.parse::<u64>().ok()?;
    if start.parse::<u64>().ok()? != offset
        || total <= offset
        || end.parse::<u64>().ok()?.checked_add(1)? != total
        || expected.is_some_and(|value| value != total)
    {
        return None;
    }
    Some(total)
}

impl Transfer {
    /// 服务端忽略 Range 返回整包时丢弃旧前缀；异常区间绝不追加。
    fn begin(&mut self, response: &Response) -> std::result::Result<(), Fault> {
        let status = Some(response.status().as_u16());
        let offset = self.bytes.len() as u64;
        match response.status() {
            StatusCode::OK => {
                self.bytes.clear();
                self.total = response.content_length();
            }
            StatusCode::PARTIAL_CONTENT if offset > 0 => {
                let size = response
                    .headers()
                    .get(CONTENT_RANGE)
                    .and_then(|value| value.to_str().ok())
                    .and_then(|value| remaining(value, offset, self.total))
                    .filter(|size| {
                        response
                            .content_length()
                            .is_none_or(|length| length == size - offset)
                    })
                    .ok_or(Fault {
                        reason: "range",
                        status,
                    })?;
                self.total = Some(size);
            }
            _ => {
                return Err(Fault {
                    reason: "http",
                    status,
                });
            }
        }
        if self.total.is_some_and(|size| size == 0 || size > MAX_SIZE) {
            return Err(Fault {
                reason: "size",
                status,
            });
        }
        Ok(())
    }

    /// 每次从清单里的原始地址请求，重试时由发行服务重新生成跳转地址。
    async fn receive(
        &mut self,
        client: &Client,
        url: &Url,
        progress: &mut impl FnMut(u64, Option<u64>),
    ) -> std::result::Result<(), Fault> {
        let mut request = client
            .get(url.clone())
            .header(ACCEPT, "application/octet-stream")
            .header(ACCEPT_ENCODING, "identity");
        if !self.bytes.is_empty() {
            request = request.header(RANGE, format!("bytes={}-", self.bytes.len()));
        }
        let mut response = request.send().await?;
        self.begin(&response)?;
        let status = Some(response.status().as_u16());
        let mut last = None;
        while let Some(chunk) = response.chunk().await? {
            let received = self.bytes.len() as u64 + chunk.len() as u64;
            if received > self.total.unwrap_or(MAX_SIZE) {
                return Err(Fault {
                    reason: "size",
                    status,
                });
            }
            self.bytes.extend_from_slice(&chunk);
            let now = Instant::now();
            if last.is_none_or(|when| now.duration_since(when) >= Duration::from_millis(200)) {
                progress(received, self.total);
                last = Some(now);
            }
        }
        if self.bytes.is_empty()
            || self
                .total
                .is_some_and(|size| size != self.bytes.len() as u64)
        {
            return Err(Fault {
                reason: "incomplete",
                status,
            });
        }
        Ok(())
    }
}

/// 只在本轮检查期间保留断点，不将半包落盘。完整结果仍须交给 Tauri 验签。
pub(super) async fn fetch(
    url: &Url,
    mut progress: impl FnMut(u64, Option<u64>),
) -> Result<Vec<u8>> {
    let loopback = url.scheme() == "http" && url.host_str() == Some("127.0.0.1");
    let mut builder = Client::builder()
        .user_agent(concat!("WaveFlow/", env!("CARGO_PKG_VERSION")))
        .https_only(!loopback)
        .connect_timeout(Duration::from_secs(15))
        .read_timeout(Duration::from_secs(30))
        .timeout(Duration::from_secs(3600));
    if loopback {
        builder = builder
            .no_proxy()
            .redirect(reqwest::redirect::Policy::none());
    }
    let client = builder.build().map_err(|error| {
        let fault = Fault::from(error);
        failure("download", fault.reason, fault.status, 0, None);
        "download"
    })?;
    let mut transfer = Transfer::default();
    for attempt in 0..3 {
        if attempt != 0 {
            tokio::time::sleep(Duration::from_millis(500 * attempt)).await;
        }
        match transfer.receive(&client, url, &mut progress).await {
            Ok(()) => return Ok(transfer.bytes),
            Err(fault) => {
                failure(
                    "download",
                    fault.reason,
                    fault.status,
                    transfer.bytes.len() as u64,
                    transfer.total,
                );
                if !fault.retryable() {
                    break;
                }
            }
        }
    }
    Err("download".into())
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::{
        io::{BufRead, BufReader, Write},
        net::TcpListener,
        thread,
    };

    /// 回环服务在首包中途断流，第二次核对客户端确实从断点请求。
    fn interrupted(second: &'static str) -> Result<Vec<u8>> {
        let _ = rustls::crypto::ring::default_provider().install_default();
        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let url = Url::parse(&format!("http://{}/test", listener.local_addr().unwrap())).unwrap();
        let server = thread::spawn(move || {
            for (index, reply) in ["200 OK\r\nContent-Length: 8\r\n\r\nabc", second]
                .iter()
                .enumerate()
            {
                let (mut socket, _) = listener.accept().unwrap();
                socket
                    .set_read_timeout(Some(Duration::from_secs(4)))
                    .unwrap();
                let lines = BufReader::new(&socket)
                    .lines()
                    .map_while(std::result::Result::ok)
                    .take_while(|line| !line.is_empty())
                    .collect::<Vec<_>>();
                assert_eq!(
                    lines
                        .iter()
                        .any(|line| line.eq_ignore_ascii_case("range: bytes=3-")),
                    index == 1
                );
                write!(socket, "HTTP/1.1 {reply}").unwrap();
                thread::sleep(Duration::from_millis(50));
            }
        });
        let result = tauri::async_runtime::block_on(fetch(&url, |_, _| {}));
        server.join().unwrap();
        result
    }

    /// 正确续传及忽略范围的整包都不能重复拼入前三个字节。
    #[test]
    fn resume_or_restart() {
        let partial =
            "206 Partial Content\r\nContent-Range: bytes 3-7/8\r\nContent-Length: 5\r\n\r\ndefgh";
        assert_eq!(interrupted(partial).unwrap(), b"abcdefgh");
        assert_eq!(
            interrupted("200 OK\r\nContent-Length: 8\r\n\r\nABCDEFGH").unwrap(),
            b"ABCDEFGH"
        );
    }

    /// 错位、截断、超限响应不交给验签流程；证书错误不反复重试。
    #[test]
    fn reject_invalid_transfer() {
        assert!(interrupted("206 Partial Content\r\nContent-Range: bytes 2-7/8\r\nContent-Length: 6\r\n\r\ncdefgh").is_err());
        assert!(interrupted("200 OK\r\nContent-Length: 268435457\r\n\r\n").is_err());
        assert!(remaining("bytes 3-6/8", 3, Some(8)).is_none());
        assert!(remaining("bytes 3-8/9", 3, Some(8)).is_none());
        assert!(
            !Fault {
                reason: "certificate",
                status: None
            }
            .retryable()
        );
        assert!(
            !Fault {
                reason: "http",
                status: Some(404)
            }
            .retryable()
        );
        assert!(
            Fault {
                reason: "http",
                status: Some(503)
            }
            .retryable()
        );
    }
}
