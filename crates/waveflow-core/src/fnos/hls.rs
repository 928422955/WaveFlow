use super::playback::{Quality, Session, Transcode};
use crate::{
    Result,
    sources::{client, document, send},
};
use axum::{
    Router,
    body::Body,
    extract::{Path, State},
    http::StatusCode,
    routing::get,
};
use reqwest::Url;
use std::sync::{Arc, Mutex};
use std::time::Duration;
use tokio::{net::TcpListener, sync::oneshot};
use uuid::Uuid;

/// 仅识别本地中转器生成的清单形态，普通媒体不得启用嵌套资源加载。
pub(crate) fn is_local_playlist(location: &str) -> bool {
    let Some((port, path)) = location
        .strip_prefix("http://127.0.0.1:")
        .and_then(|value| value.split_once('/'))
    else {
        return false;
    };
    port.parse::<u16>().is_ok_and(|port| port > 0)
        && path
            .strip_suffix("/video.m3u8")
            .is_some_and(|key| Uuid::try_parse(key).is_ok())
}

/// 转码清单与分片必须同源，不接受内嵌凭据或其他协议。
fn media_url(base: &Url, path: &str) -> Result<Url> {
    let url = base.join(path).map_err(|_| "protocol")?;
    if url.origin() != base.origin()
        || !url.username().is_empty()
        || url.password().is_some()
        || url.fragment().is_some()
    {
        return Err("protocol".into());
    }
    Ok(url)
}

/// 允许宽银幕裁边和竖屏；清单明确超出选择的档位时不可替换当前流。
fn within_profile(attributes: &str, quality: &Quality) -> Result<bool> {
    let Some(size) = attributes
        .split(',')
        .find_map(|entry| entry.trim().strip_prefix("RESOLUTION="))
    else {
        return Ok(true);
    };
    let (width, height) = size.split_once('x').ok_or("protocol")?;
    let width = width.parse::<u16>().map_err(|_| "protocol")?;
    let height = height.parse::<u16>().map_err(|_| "protocol")?;
    let edge = width.min(height);
    Ok(edge > 0 && edge <= quality.short_edge().ok_or("protocol")?)
}

/// 仅跟随一层同源主清单；多档必须唯一匹配，不能擅自提升码率。
fn variant(base: &Url, text: &str, quality: &Quality) -> Result<Option<Url>> {
    if !text.starts_with("#EXTM3U") {
        return Err("protocol".into());
    }
    let mut candidates = Vec::new();
    let mut lines = text.lines().map(str::trim).filter(|line| !line.is_empty());
    while let Some(line) = lines.next() {
        if let Some(attributes) = line.strip_prefix("#EXT-X-STREAM-INF:") {
            let path = lines
                .next()
                .filter(|path| !path.starts_with('#'))
                .ok_or("protocol")?;
            let bitrate = attributes.split(',').find_map(|attribute| {
                attribute
                    .trim()
                    .strip_prefix("BANDWIDTH=")?
                    .parse::<u64>()
                    .ok()
            });
            candidates.push((
                bitrate,
                media_url(base, path)?,
                within_profile(attributes, quality)?,
            ));
        }
    }
    if candidates.is_empty() {
        return Ok(None);
    }
    let single = candidates.len() == 1;
    let mut matches = candidates
        .into_iter()
        .filter(|(rate, _, fits)| *fits && (single || *rate == Some(quality.bitrate)));
    let (_, url, _) = matches.next().ok_or("protocol")?;
    if matches.next().is_some() {
        return Err("protocol".into());
    }
    Ok(Some(url))
}

struct Playlist {
    manifest: String,
    segments: Vec<Url>,
    start: usize,
    duration: f64,
}

/// 仅重建可完整定位的点播时间轴，不向播放器暴露上游地址、查询参数和未知指令。
fn playlist(base: &Url, text: &str, position: u64) -> Result<Playlist> {
    if !text.starts_with("#EXTM3U") {
        return Err("protocol".into());
    }
    let mut segments = Vec::new();
    let mut body = String::new();
    let mut duration = None;
    let mut longest = 1.0_f64;
    let mut elapsed = 0.0;
    let mut start = 0;
    let mut ended = false;
    for line in text.lines().map(str::trim) {
        if let Some(value) = line.strip_prefix("#EXTINF:") {
            duration = value
                .split(',')
                .next()
                .and_then(|part| part.parse::<f64>().ok())
                .filter(|seconds| *seconds > 0.0 && *seconds <= 3600.0);
            continue;
        }
        if line == "#EXT-X-ENDLIST" {
            ended = true;
            break;
        }
        if line == "#EXT-X-DISCONTINUITY" {
            body.push_str("#EXT-X-DISCONTINUITY\n");
        }
        if line.starts_with("#EXT-X-KEY")
            || line.starts_with("#EXT-X-MAP")
            || line.starts_with("#EXT-X-BYTERANGE")
        {
            return Err("protocol".into());
        }
        if line.is_empty() || line.starts_with('#') {
            continue;
        }
        let seconds = duration.take().ok_or("protocol")?;
        if elapsed <= position as f64 {
            start = segments.len();
        }
        elapsed += seconds;
        longest = longest.max(seconds);
        body.push_str(&format!(
            "#EXTINF:{seconds},\nsegments/{}.ts\n",
            segments.len()
        ));
        segments.push(media_url(base, line)?);
    }
    if !ended || segments.is_empty() || duration.is_some() {
        return Err("protocol".into());
    }
    Ok(Playlist {
        manifest: format!(
            "#EXTM3U\n#EXT-X-VERSION:3\n#EXT-X-TARGETDURATION:{}\n{body}#EXT-X-ENDLIST\n",
            longest.ceil()
        ),
        segments,
        start,
        duration: elapsed,
    })
}

struct Segments {
    urls: Vec<Url>,
    start: usize,
    ready: Mutex<Option<Body>>,
}

/// 验证目标分片的 TS 同步字，保留已读取的响应供播放器首次使用，避免重复下载。
async fn prime(url: &Url) -> Result<Body> {
    let mut response = send(client()?.get(url.clone())).await?;
    let mut prefix = Vec::new();
    while prefix.len() < 377 {
        let bytes = response
            .chunk()
            .await
            .map_err(|_| "network")?
            .ok_or("protocol")?;
        prefix.extend_from_slice(&bytes);
    }
    if [0, 188, 376].iter().any(|offset| prefix[*offset] != 0x47) {
        return Err("protocol".into());
    }
    let bytes = axum::body::Bytes::from(prefix);
    let first = futures_util::stream::once(async move { Ok::<_, reqwest::Error>(bytes) });
    Ok(Body::from_stream(futures_util::StreamExt::chain(
        first,
        response.bytes_stream(),
    )))
}

/// 分片只接受已登记的本机序号，按需读取，不预下载整片。
async fn segment(
    State(segments): State<Arc<Segments>>,
    Path(name): Path<String>,
) -> std::result::Result<Body, StatusCode> {
    let index = name
        .strip_suffix(".ts")
        .and_then(|value| value.parse::<usize>().ok())
        .ok_or(StatusCode::NOT_FOUND)?;
    if index == segments.start
        && let Some(body) = segments
            .ready
            .lock()
            .map_err(|_| StatusCode::INTERNAL_SERVER_ERROR)?
            .take()
    {
        return Ok(body);
    }
    let url = segments.urls.get(index).ok_or(StatusCode::NOT_FOUND)?;
    let http = client().map_err(|_| StatusCode::BAD_GATEWAY)?;
    let reply = send(http.get(url.clone()))
        .await
        .map_err(|_| StatusCode::BAD_GATEWAY)?;
    Ok(Body::from_stream(reply.bytes_stream()))
}

/// 只转发固定播放清单，切片或退出时释放本机监听和对应转码任务。
pub(super) async fn serve(
    base: Url,
    session: Arc<Session>,
    quality: Quality,
    seconds: u64,
) -> Result<Transcode> {
    let url = media_url(&base, &session.link)?;
    let data = document(client()?.get(url.clone())).await?;
    let text = std::str::from_utf8(&data).map_err(|_| "protocol")?;
    let Playlist {
        manifest,
        segments,
        start,
        duration,
    } = match variant(&url, text, &quality)? {
        Some(child) => {
            let bytes = document(client()?.get(child.clone())).await?;
            playlist(
                &child,
                std::str::from_utf8(&bytes).map_err(|_| "protocol")?,
                seconds,
            )?
        }
        None => playlist(&url, text, seconds)?,
    };
    let original = session.original_duration;
    if seconds as f64 >= duration || (original > 0.0 && (duration - original).abs() > 2.0) {
        return Err("protocol".into());
    }
    let first = tokio::time::timeout(Duration::from_secs(8), prime(&segments[start]))
        .await
        .map_err(|_| "network")??;
    let listener = TcpListener::bind("127.0.0.1:0")
        .await
        .map_err(|_| "network")?;
    let prefix = format!("/{}", Uuid::new_v4());
    let address = format!(
        "http://{}{prefix}/video.m3u8",
        listener.local_addr().map_err(|_| "network")?
    );
    let router = Router::new()
        .route(
            &format!("{prefix}/video.m3u8"),
            get(async move || {
                (
                    [("Content-Type", "application/vnd.apple.mpegurl")],
                    manifest,
                )
            }),
        )
        .route(&format!("{prefix}/segments/{{name}}"), get(segment))
        .with_state(Arc::new(Segments {
            urls: segments,
            start,
            ready: Mutex::new(Some(first)),
        }));
    let (stop, stopped) = oneshot::channel();
    tokio::spawn(async move {
        let _ = axum::serve(listener, router)
            .with_graceful_shutdown(async move {
                let _ = stopped.await;
            })
            .await;
    });
    Ok(Transcode {
        address,
        _stop: Arc::new(stop),
        session,
        quality,
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    /// 主清单按请求档位解析，不允许跨源、模糊选择或重复跳转。
    #[test]
    fn select_variant() {
        let base = Url::parse("https://server.invalid/hls/preset.m3u8").unwrap();
        let text = "#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=600000\nlow.m3u8\n#EXT-X-STREAM-INF:BANDWIDTH=900000\nmain.m3u8";
        let quality = Quality {
            resolution: "360p".into(),
            bitrate: 900000,
        };
        assert_eq!(
            variant(&base, text, &quality).unwrap().unwrap().path(),
            "/hls/main.m3u8"
        );
        assert!(variant(&base, &text.replace("600000", "900000"), &quality).is_err());
        assert!(
            variant(
                &base,
                &text.replace("main.m3u8", "//other.invalid/segment"),
                &quality
            )
            .is_err()
        );
        assert!(playlist(&base, text, 0).is_err());
    }

    /// 画质档位是上限，不给裁边、竖屏或没有尺寸声明的清单制造误判。
    #[test]
    fn declared_resolution() {
        let base = Url::parse("https://server.invalid/master.m3u8").unwrap();
        let quality = Quality {
            resolution: "4K".into(),
            bitrate: 9000000,
        };
        for size in ["3840x1616", "2160x3840", "3840x2160"] {
            assert!(within_profile(&format!("RESOLUTION={size}"), &quality).unwrap());
        }
        let text = "#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=9000000,RESOLUTION=7680x4320\nbig.m3u8";
        assert!(variant(&base, text, &quality).is_err());
        let mixed =
            format!("{text}\n#EXT-X-STREAM-INF:BANDWIDTH=9000000,RESOLUTION=3840x2160\nmatch.m3u8");
        assert_eq!(
            variant(&base, &mixed, &quality).unwrap().unwrap().path(),
            "/match.m3u8"
        );
    }

    /// 清单不得透传上游地址或参数，无法定位的直播清单必须回退。
    #[test]
    fn bounded_manifest() {
        let base = Url::parse("https://server.invalid/hls/index.m3u8").unwrap();
        let valid = "#EXTM3U\n#EXTINF:3.5,\nsegment.ts?part=2\n#EXT-X-ENDLIST";
        let parsed = playlist(&base, valid, 0).unwrap();
        assert_eq!(parsed.segments.len(), 1);
        assert!(!parsed.manifest.contains("part="));
        let multiple = valid.replace("#EXT-X-ENDLIST", "#EXTINF:5,\nnext.ts\n#EXT-X-ENDLIST");
        assert_eq!(playlist(&base, &multiple, 4).unwrap().start, 1);
        assert!(
            playlist(
                &base,
                &valid.replace("segment.ts", "https://other.invalid/a.ts"),
                0
            )
            .is_err()
        );
        assert!(playlist(&base, &valid.replace("#EXT-X-ENDLIST", ""), 0).is_err());
    }
}
