use crate::{
    Result,
    sources::{Kind, Source, client, document, identifier, json_body, send},
};
use axum::{
    Router,
    body::Body,
    extract::{Path, State},
    http::StatusCode,
    routing::get,
};
use reqwest::Url;
use serde::{Deserialize, Serialize};
use serde_json::{Value, json};
use std::sync::Arc;
use tokio::{net::TcpListener, sync::oneshot};
use uuid::Uuid;

#[derive(Clone, Debug, Deserialize, PartialEq, Serialize)]
pub struct Quality {
    resolution: String,
    bitrate: u64,
}

pub struct Transcode {
    pub address: String,
    _close: oneshot::Sender<()>,
}

/// 仅使用已配置来源自己的影视授权，不读取浏览器会话或向前端透传响应。
async fn native(source: &Source, secret: &str, path: &str, body: Value) -> Result<Value> {
    if source.kind != Kind::Fn || secret.is_empty() {
        return Err("invalid".into());
    }
    let request = client()?
        .post(format!("{}v/api/v1/{path}", source.endpoint))
        .header("Authorization", secret)
        .json(&body);
    native_data(json_body(request).await?)
}

/// 区分接口验签失败与正常的空档位，不向前端转发服务端原文。
fn native_data(mut reply: Value) -> Result<Value> {
    if reply["code"] == 5000 && reply["msg"] == "invalid sign" {
        return Err("qualityAuthorization".into());
    }
    if reply["code"] != 0 {
        return Err("qualityUnavailable".into());
    }
    if !reply["data"].is_object() {
        return Err("protocol".into());
    }
    Ok(reply["data"].take())
}

/// 保留实际提供的分辨率和码率组合，同一分辨率可以有多档。
fn profiles(info: &Value) -> Vec<Quality> {
    let mut result = Vec::new();
    for entry in info["qualities"].as_array().into_iter().flatten().take(64) {
        let Ok(choice) = serde_json::from_value::<Quality>(entry.clone()) else {
            continue;
        };
        let label = choice.resolution.to_ascii_lowercase();
        let valid = matches!(label.as_str(), "4k" | "8k")
            || label
                .strip_suffix('p')
                .unwrap_or(&label)
                .parse::<u16>()
                .is_ok_and(|height| (100..=4320).contains(&height));
        if valid && choice.bitrate > 0 && !result.contains(&choice) {
            result.push(choice);
        }
    }
    result.sort_by_key(|entry| std::cmp::Reverse(entry.bitrate));
    result
}

/// 仅在打开画面菜单或实际切档时查询，原画首帧不等待转码接口。
async fn streams(source: &Source, secret: &str, key: &str) -> Result<Value> {
    let media = identifier(key.strip_prefix("video:").ok_or("invalid")?)?;
    native(
        source,
        secret,
        "stream",
        json!({
            "media_guid":media, "level":1, "ip":source.id,
            "header":{"User-Agent":["WaveFlow"]}
        }),
    )
    .await
}

/// 其他协议只显示自己的片源版本，不调用飞牛服务。
pub async fn choices(source: &Source, secret: &str, key: &str) -> Result<Vec<Quality>> {
    if source.kind != Kind::Fn {
        return Ok(Vec::new());
    }
    Ok(profiles(&streams(source, secret, key).await?))
}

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

/// 仅重建可完整定位的点播时间轴，不向播放器暴露上游地址、查询参数和未知指令。
fn playlist(base: &Url, text: &str) -> Result<(String, Vec<Url>)> {
    if !text.starts_with("#EXTM3U") {
        return Err("protocol".into());
    }
    let mut segments = Vec::new();
    let mut body = String::new();
    let mut duration = None;
    let mut longest = 1.0_f64;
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
    Ok((
        format!(
            "#EXTM3U\n#EXT-X-VERSION:3\n#EXT-X-TARGETDURATION:{}\n{body}#EXT-X-ENDLIST\n",
            longest.ceil()
        ),
        segments,
    ))
}

/// 分片只接受已登记的本机序号，按需读取，不预下载整片。
async fn segment(
    State(segments): State<Arc<Vec<Url>>>,
    Path(name): Path<String>,
) -> std::result::Result<Body, StatusCode> {
    let url = name
        .strip_suffix(".ts")
        .and_then(|value| value.parse::<usize>().ok())
        .and_then(|index| segments.get(index))
        .ok_or(StatusCode::NOT_FOUND)?;
    let http = client().map_err(|_| StatusCode::BAD_GATEWAY)?;
    let reply = send(http.get(url.clone()))
        .await
        .map_err(|_| StatusCode::BAD_GATEWAY)?;
    Ok(Body::from_stream(reply.bytes_stream()))
}

/// 只转发固定播放清单，切片或退出时释放本机监听和对应转码任务。
async fn serve(base: Url, link: &str, close: oneshot::Sender<()>) -> Result<Transcode> {
    let url = media_url(&base, link)?;
    let data = document(client()?.get(url.clone())).await?;
    let (manifest, segments) = playlist(&url, std::str::from_utf8(&data).map_err(|_| "protocol")?)?;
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
        .with_state(Arc::new(segments));
    let (stop, stopped) = oneshot::channel();
    tokio::spawn(async move {
        let _ = axum::serve(listener, router)
            .with_graceful_shutdown(async move {
                let _ = stopped.await;
            })
            .await;
        drop(close);
    });
    Ok(Transcode {
        address,
        _close: stop,
    })
}

/// 切档前重新核对服务端档位，完整时间轴从零开始，定位和暂停由播放器恢复。
pub async fn start(
    source: &Source,
    secret: &str,
    key: &str,
    quality: &Quality,
) -> Result<Transcode> {
    let info = streams(source, secret, key).await?;
    if !profiles(&info).contains(quality) {
        return Err("qualityUnavailable".into());
    }
    let video = info["video_stream"]["guid"].as_str().ok_or("protocol")?;
    let tracks = info["audio_streams"].as_array();
    let audio = tracks
        .and_then(|entries| {
            entries
                .iter()
                .find(|track| track["is_default"] == 1)
                .or(entries.first())
        })
        .and_then(|track| track["guid"].as_str())
        .unwrap_or_default();
    let result=native(source,secret,"play/play",json!({
        "media_guid":key.strip_prefix("video:"),"video_guid":video,"audio_guid":audio,
        "subtitle_guid":"_no_display_","channels":2,"audio_encoder":"aac","video_encoder":"h264",
        "resolution":quality.resolution,"bitrate":quality.bitrate,"startTimestamp":0
    })).await?;
    let link = result["play_link"].as_str().ok_or("protocol")?;
    let (close, closed) = oneshot::channel();
    let cleanup = json!({"req":"media.quit","reqid":Uuid::new_v4().to_string(),"playLink":link});
    let owner = source.clone();
    let auth = secret.to_owned();
    tokio::spawn(async move {
        let _ = closed.await;
        let _ = native(&owner, &auth, "media/p", cleanup).await;
    });
    let base = Url::parse(&source.endpoint).map_err(|_| "invalid")?;
    serve(base, link, close).await
}

#[cfg(test)]
mod tests {
    use super::*;

    /// 同一业务码可能是普通拒绝，只有明确的签名错误才提示画质授权失败。
    #[test]
    fn quality_authorization() {
        assert_eq!(
            native_data(json!({"code":5000,"msg":"invalid sign"})).unwrap_err(),
            "qualityAuthorization"
        );
        assert_eq!(
            native_data(json!({"code":5000})).unwrap_err(),
            "qualityUnavailable"
        );
        let data = native_data(json!({"code":0,"data":{"qualities":[]}})).unwrap();
        assert!(profiles(&data).is_empty());
        assert!(native_data(json!({"code":0,"data":null})).is_err());
    }

    /// 不生成服务器未声明的码率，也不合并同分辨率的不同码率。
    #[test]
    fn offered_profiles() {
        let info = json!({"qualities":[{"resolution":"720p","bitrate":1500000},{"resolution":"720p","bitrate":2500000},{"resolution":"4K","bitrate":0}]});
        assert_eq!(profiles(&info).len(), 2);
        assert_eq!(profiles(&info)[0].bitrate, 2500000);
    }

    /// 清单不得透传上游地址或参数，无法定位的直播清单必须回退。
    #[test]
    fn bounded_manifest() {
        let base = Url::parse("https://server.invalid/hls/index.m3u8").unwrap();
        let valid = "#EXTM3U\n#EXTINF:3.5,\nsegment.ts?part=2\n#EXT-X-ENDLIST";
        let (manifest, urls) = playlist(&base, valid).unwrap();
        assert_eq!(urls.len(), 1);
        assert!(!manifest.contains("part="));
        assert!(
            playlist(
                &base,
                &valid.replace("segment.ts", "https://other.invalid/a.ts")
            )
            .is_err()
        );
        assert!(playlist(&base, &valid.replace("#EXT-X-ENDLIST", "")).is_err());
    }
}
