use super::playback::{Quality, Session, Transcode};
use crate::{
    Result,
    sources::{Source, client, document, send},
};
use axum::{
    Router,
    body::Body,
    extract::{Path, State},
    http::StatusCode,
    routing::get,
};
use reqwest::header::{HeaderMap, HeaderValue};
use reqwest::{RequestBuilder, Url};
use std::collections::BTreeMap;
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

/// 只解析未被引号包裹的属性名，避免把编解码器列表中的逗号误当分隔符。
fn attribute<'text>(attributes: &'text str, name: &str) -> Option<&'text str> {
    let mut quoted = false;
    attributes
        .split(|character| {
            if character == '"' {
                quoted = !quoted;
            }
            character == ',' && !quoted
        })
        .find_map(|entry| entry.trim().strip_prefix(name))
}

/// 裁边与竖屏按短边判定，缺少声明的清单不推测分辨率。
fn short_edge(attributes: &str) -> Result<Option<u16>> {
    let Some(size) = attribute(attributes, "RESOLUTION=") else {
        return Ok(None);
    };
    let (width, height) = size.split_once('x').ok_or("protocol")?;
    let width = width.parse::<u16>().map_err(|_| "protocol")?;
    let height = height.parse::<u16>().map_err(|_| "protocol")?;
    let edge = width.min(height);
    if edge == 0 {
        return Err("protocol".into());
    }
    Ok(Some(edge))
}

struct Rendition {
    rate: Option<u64>,
    edge: Option<u16>,
    url: Url,
}

/// 统一解析同源主清单；不支持独立音频组时禁止把无声视频列为可用档位。
fn renditions(base: &Url, text: &str) -> Result<Vec<Rendition>> {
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
            if candidates.len() >= 128 || attribute(attributes, "AUDIO=").is_some() {
                return Err("protocol".into());
            }
            candidates.push(Rendition {
                rate: attribute(attributes, "BANDWIDTH=").and_then(|value| value.parse().ok()),
                edge: short_edge(attributes)?,
                url: media_url(base, path)?,
            });
        }
    }
    Ok(candidates)
}

/// 原生任务的单档码率可包含音频开销，仍应限制输出分辨率。
fn variant(base: &Url, text: &str, quality: &Quality) -> Result<Option<Url>> {
    let candidates = renditions(base, text)?;
    if candidates.is_empty() {
        return Ok(None);
    }
    let single = candidates.len() == 1;
    let limit = quality.short_edge().ok_or("protocol")?;
    let mut matches = candidates.into_iter().filter(|item| {
        item.edge.is_none_or(|edge| edge <= limit) && (single || item.rate == Some(quality.bitrate))
    });
    let url = matches.next().ok_or("protocol")?.url;
    if matches.next().is_some() {
        return Err("protocol".into());
    }
    Ok(Some(url))
}

/// 兼容清单只接受明确且唯一的分辨率与码率组合，不按列表位置猜选。
fn profiles(base: &Url, text: &str) -> Result<Vec<(Quality, Url)>> {
    let mut unique = BTreeMap::new();
    for entry in renditions(base, text)? {
        let (Some(edge @ 100..=4320), Some(bitrate @ 1..)) = (entry.edge, entry.rate) else {
            continue;
        };
        if u32::try_from(bitrate).is_err() {
            continue;
        }
        unique
            .entry((bitrate, edge))
            .and_modify(|url| *url = None)
            .or_insert(Some(entry.url));
    }
    Ok(unique
        .into_iter()
        .rev()
        .filter_map(|((bitrate, edge), url)| {
            let quality = Quality {
                resolution: format!("{edge}p"),
                bitrate,
            };
            Some((quality, url?))
        })
        .collect())
}

struct Access {
    base: Url,
    headers: HeaderMap,
}

impl Access {
    /// 仅保留当前来源播放所需的请求头，所有分片复用同一组认证信息。
    fn new(source: &Source, secret: &str) -> Result<Self> {
        let base = Url::parse(&source.endpoint).map_err(|_| "invalid")?;
        let mut request = source
            .media_request(client()?.get(base.clone()), secret)
            .build()
            .map_err(|_| "invalid")?;
        let mut headers = std::mem::take(request.headers_mut());
        let token = headers
            .get_mut("X-Emby-Token")
            .ok_or("qualityAuthorization")?;
        token.set_sensitive(true);
        Ok(Self { base, headers })
    }

    /// 原生转码清单与分片沿用当前会话的 Authorization，不把令牌写入地址。
    fn native(source: &Source, secret: &str) -> Result<Self> {
        let base = Url::parse(&source.endpoint).map_err(|_| "invalid")?;
        let mut token = HeaderValue::from_str(secret).map_err(|_| "invalid")?;
        token.set_sensitive(true);
        let mut headers = HeaderMap::new();
        headers.insert("Authorization", token);
        Ok(Self { base, headers })
    }
}

/// 兼容流使用当前来源自己的登录，仅对来源根路径内的已校验地址附带授权。
fn request(url: &Url, access: Option<&Access>) -> Result<RequestBuilder> {
    let request = client()?.get(url.clone());
    let Some(access) = access else {
        return Ok(request);
    };
    if access.base.origin() != url.origin() || !url.path().starts_with(access.base.path()) {
        return Err("protocol".into());
    }
    Ok(request.headers(access.headers.clone()))
}

/// 菜单与切档均按新鲜主清单取值，拒绝无效会话，不尝试其他协议。
async fn load_profiles(access: &Access, link: &str) -> Result<Vec<(Quality, Url)>> {
    let url = media_url(&access.base, link)?;
    let data = document(request(&url, Some(access))?)
        .await
        .map_err(quality_error)?;
    profiles(&url, std::str::from_utf8(&data).map_err(|_| "protocol")?)
}

/// 保持授权错误分类与原生播放一致。
fn quality_error(error: String) -> String {
    match error.as_str() {
        "auth" => "qualityAuthorization".into(),
        _ => error,
    }
}

/// 只向菜单返回实际声明的档位，不传递带查询参数的地址。
pub(super) async fn advertised(source: &Source, secret: &str, link: &str) -> Result<Vec<Quality>> {
    let access = Access::new(source, secret)?;
    Ok(load_profiles(&access, link)
        .await?
        .into_iter()
        .map(|(quality, _)| quality)
        .collect())
}

/// 精确匹配用户选择，档位撤回时保留旧播放器，不自动选取剩余单档。
pub(super) async fn open_advertised(
    source: &Source,
    secret: &str,
    link: &str,
    quality: &Quality,
    seconds: u64,
    duration: f64,
) -> Result<Transcode> {
    let access = Access::new(source, secret)?;
    let (_, url) = load_profiles(&access, link)
        .await?
        .into_iter()
        .find(|(entry, _)| entry == quality)
        .ok_or("qualityRejected")?;
    let data = document(request(&url, Some(&access))?)
        .await
        .map_err(quality_error)?;
    let text = std::str::from_utf8(&data).map_err(|_| "protocol")?;
    let media = playlist(&url, text, seconds)?;
    serve_playlist(
        media,
        None,
        Some(access),
        quality.clone(),
        seconds,
        duration,
    )
    .await
    .map_err(quality_error)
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
    access: Option<Access>,
    urls: Vec<Url>,
    start: usize,
    ready: Mutex<Option<Body>>,
}

/// 验证目标分片的 TS 同步字，保留已读取的响应供播放器首次使用，避免重复下载。
async fn prime(url: &Url, access: Option<&Access>) -> Result<Body> {
    let mut response = send(request(url, access)?).await?;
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
    let upstream = request(url, segments.access.as_ref()).map_err(|_| StatusCode::BAD_GATEWAY)?;
    let reply = send(upstream).await.map_err(|_| StatusCode::BAD_GATEWAY)?;
    Ok(Body::from_stream(reply.bytes_stream()))
}

/// 只转发固定播放清单，切片或退出时释放本机监听和对应转码任务。
pub(super) async fn serve(
    source: &Source,
    secret: &str,
    session: Arc<Session>,
    quality: Quality,
    seconds: u64,
) -> Result<Transcode> {
    let access = Access::native(source, secret)?;
    let url = media_url(&access.base, &session.link)?;
    let data = document(request(&url, Some(&access))?).await?;
    let text = std::str::from_utf8(&data).map_err(|_| "protocol")?;
    let media = match variant(&url, text, &quality)? {
        Some(child) => {
            let bytes = document(request(&child, Some(&access))?).await?;
            playlist(
                &child,
                std::str::from_utf8(&bytes).map_err(|_| "protocol")?,
                seconds,
            )?
        }
        None => playlist(&url, text, seconds)?,
    };
    let original = session.original.duration;
    serve_playlist(
        media,
        Some(session),
        Some(access),
        quality,
        seconds,
        original,
    )
    .await
}

/// 两类清单共用相同的时长、定位和分片预检，只对原生任务维护停止句柄。
async fn serve_playlist(
    media: Playlist,
    session: Option<Arc<Session>>,
    access: Option<Access>,
    quality: Quality,
    seconds: u64,
    original: f64,
) -> Result<Transcode> {
    let Playlist {
        manifest,
        segments,
        start,
        duration,
    } = media;
    if seconds as f64 >= duration || (original > 0.0 && (duration - original).abs() > 2.0) {
        return Err("protocol".into());
    }
    let first = tokio::time::timeout(
        Duration::from_secs(8),
        prime(&segments[start], access.as_ref()),
    )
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
            access,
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

    /// 仅保留无歧义的档位，同分辨率不同码率分别显示，缺失尺寸不猜测。
    #[test]
    fn compatible_profiles() {
        let base = Url::parse("https://server.invalid/library/master.m3u8").unwrap();
        let text = concat!(
            "#EXTM3U\n",
            "#EXT-X-STREAM-INF:BANDWIDTH=400000,RESOLUTION=640x360\nlow.m3u8\n",
            "#EXT-X-STREAM-INF:BANDWIDTH=400000,RESOLUTION=640x360\nduplicate.m3u8\n",
            "#EXT-X-STREAM-INF:BANDWIDTH=500000\nunknown.m3u8\n",
            "#EXT-X-STREAM-INF:BANDWIDTH=600000,RESOLUTION=360x640\nportrait.m3u8\n",
            "#EXT-X-STREAM-INF:CODECS=\"avc1,mp4a\",BANDWIDTH=800000,RESOLUTION=640x360\nwide.m3u8"
        );
        let choices = profiles(&base, text).unwrap();
        assert_eq!(choices.len(), 2);
        assert_eq!(choices[0].0.bitrate, 800000);
        assert_eq!(choices[1].0.bitrate, 600000);
        assert!(
            choices
                .iter()
                .all(|(quality, _)| quality.resolution == "360p")
        );
        assert!(profiles(&base, &text.replace("low.m3u8", "//other.invalid/low.m3u8")).is_err());
        assert!(profiles(&base, &text.replace("CODECS=", "AUDIO=")).is_err());
    }

    /// 反向代理中的其他应用不可收到当前来源的认证头。
    #[test]
    fn compatible_scope() {
        let access = Access {
            base: Url::parse("https://server.invalid/library/").unwrap(),
            headers: HeaderMap::new(),
        };
        for path in [
            "../other/stream.ts",
            "https://other.invalid/library/stream.ts",
        ] {
            let url = access.base.join(path).unwrap();
            assert!(request(&url, Some(&access)).is_err());
        }
    }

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
            assert!(short_edge(&format!("RESOLUTION={size}")).unwrap() <= quality.short_edge());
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
