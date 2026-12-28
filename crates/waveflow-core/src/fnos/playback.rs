pub(crate) use super::hls::is_local_playlist;
use super::{client::native, hls};
use crate::{
    Result,
    player::Snapshot,
    sources::{Kind, Source, identifier},
};
use reqwest::Url;
use serde::{Deserialize, Serialize};
use serde_json::{Value, json};
use std::{sync::Arc, time::Duration};
use tokio::sync::{Mutex, oneshot};
use uuid::Uuid;

#[derive(Clone, Debug, Deserialize, PartialEq, Serialize)]
pub struct Quality {
    pub(super) resolution: String,
    pub(super) bitrate: u64,
}

impl Quality {
    /// 将服务端的档位名称换算成短边上限，保留原始名称用于请求。
    pub(super) fn short_edge(&self) -> Option<u16> {
        let label = self.resolution.to_ascii_lowercase();
        match label.as_str() {
            "4k" => Some(2160),
            "8k" => Some(4320),
            _ => label
                .strip_suffix('p')
                .unwrap_or(&label)
                .parse()
                .ok()
                .filter(|height| (100..=4320).contains(height)),
        }
    }
}

#[derive(Clone)]
pub struct Transcode {
    pub address: String,
    pub(super) _stop: Arc<oneshot::Sender<()>>,
    pub(super) session: Arc<Session>,
    pub(super) quality: Quality,
}

pub(super) struct Session {
    pub(super) link: String,
    pub(super) original_duration: f64,
    _close: oneshot::Sender<()>,
    changes: Mutex<()>,
}

impl Transcode {
    /// 新旧本地清单共享同一服务端任务，最后一份引用释放时才停止转码。
    fn session(&self) -> Arc<Session> {
        self.session.clone()
    }

    /// 仅对实际准备好的档位生效，禁止并发请求互换准备结果。
    pub fn matches(&self, quality: &Quality) -> bool {
        &self.quality == quality
    }
}

/// 保留实际提供的分辨率和码率组合，同一分辨率可以有多档。
fn profiles(info: &Value) -> Vec<Quality> {
    let mut result = Vec::new();
    let entries = info.as_array().or_else(|| info["qualities"].as_array());
    for entry in entries.into_iter().flatten().take(64) {
        let Ok(choice) = serde_json::from_value::<Quality>(entry.clone()) else {
            continue;
        };
        if choice.short_edge().is_some() && choice.bitrate > 0 && !result.contains(&choice) {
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

/// 仅在独立画质接口不存在时读取旧版流描述，拒绝或超时不触发其他协议请求。
async fn offered(
    source: &Source,
    secret: &str,
    key: &str,
) -> Result<(Vec<Quality>, Option<Value>)> {
    if source.kind != Kind::Fn {
        return Ok((Vec::new(), None));
    }
    let media = identifier(key.strip_prefix("video:").ok_or("invalid")?)?;
    match native(source, secret, "play/quality", json!({"media_guid":media})).await {
        Ok(data) => Ok((profiles(&data), None)),
        Err(error) if error == "missing" => {
            let description = streams(source, secret, key).await?;
            Ok((profiles(&description), Some(description)))
        }
        Err(error) => Err(error),
    }
}

/// 画面菜单只传出服务器提供的档位，不向前端返回流描述。
pub async fn choices(source: &Source, secret: &str, key: &str) -> Result<Vec<Quality>> {
    Ok(offered(source, secret, key).await?.0)
}

#[derive(Debug, Default)]
pub struct Output {
    original_duration: f64,
    audio: Option<TrackChoice>,
    subtitle: Option<TrackChoice>,
    pub stereo: bool,
    pub sdr: bool,
}

#[derive(Debug)]
struct TrackChoice {
    index: Option<u32>,
    ordinal: usize,
}

impl Output {
    /// 仅映射原片内封轨。外挂字幕继续交给本机渲染，避免使用转码后的轨号反查原片。
    pub fn from_snapshot(snapshot: &Snapshot, stereo: bool, sdr: bool) -> Self {
        let selected = |kind: &str| {
            snapshot
                .tracks
                .iter()
                .filter(|track| track.kind == kind && !track.external)
                .enumerate()
                .find(|(_, track)| track.selected)
                .map(|(ordinal, track)| TrackChoice {
                    index: track.stream_index,
                    ordinal,
                })
        };
        Self {
            original_duration: snapshot.duration,
            audio: selected("audio"),
            subtitle: snapshot.sub_enabled.then(|| selected("sub")).flatten(),
            stereo,
            sdr,
        }
    }
}

/// 优先以文件内流索引匹配，缺少索引时才使用同类轨序号。
fn select<'entry>(
    tracks: &'entry [Value],
    choice: Option<&TrackChoice>,
) -> Result<Option<&'entry Value>> {
    let Some(choice) = choice else {
        return Ok(tracks
            .iter()
            .find(|track| track["is_default"] == 1)
            .or(tracks.first()));
    };
    if let Some(index) = choice.index
        && tracks.iter().any(|track| track["index"].is_u64())
    {
        return tracks
            .iter()
            .find(|track| track["index"] == index)
            .map(Some)
            .ok_or("track".into());
    }
    tracks.get(choice.ordinal).map(Some).ok_or("track".into())
}

/// 创建转码任务时携带真实文件轨道、播放时钟和输出偏好，不向服务器提交本地字幕。
fn request_body(
    media: &str,
    info: &Value,
    quality: &Quality,
    seconds: u64,
    output: &Output,
) -> Result<Value> {
    let video = &info["video_stream"];
    let video_guid = video["guid"]
        .as_str()
        .filter(|value| !value.is_empty())
        .ok_or("protocol")?;
    let audio_tracks = info["audio_streams"]
        .as_array()
        .map(Vec::as_slice)
        .unwrap_or_default();
    let audio = select(audio_tracks, output.audio.as_ref())?;
    let audio_guid = match audio {
        Some(track) => track["guid"]
            .as_str()
            .filter(|value| !value.is_empty())
            .ok_or("track")?,
        None => "",
    };
    let channels = audio
        .and_then(|track| track["channels"].as_u64())
        .unwrap_or(2);
    let target_channels = if !output.stereo && channels >= 6 {
        6
    } else {
        2
    };
    let codec = audio
        .and_then(|track| track["codec_name"].as_str())
        .unwrap_or_default()
        .to_ascii_lowercase();
    let encoder = if channels <= target_channels && matches!(codec.as_str(), "ac3" | "eac3") {
        codec.as_str()
    } else {
        "aac"
    };
    let subtitles = info["subtitle_streams"]
        .as_array()
        .map(Vec::as_slice)
        .unwrap_or_default();
    let subtitle = match &output.subtitle {
        Some(choice) => select(subtitles, Some(choice))?
            .and_then(|track| track["guid"].as_str())
            .filter(|value| !value.is_empty())
            .ok_or("track")?,
        None => "_no_display_",
    };
    let mut body = json!({
        "media_guid":media,"video_guid":video_guid,"audio_guid":audio_guid,
        "video_encoder":"h264","audio_encoder":encoder,"channels":target_channels,
        "subtitle_guid":subtitle,"resolution":quality.resolution,"bitrate":quality.bitrate,
        "startTimestamp":seconds
    });
    if output.sdr {
        body["forced_sdr"] = json!(1);
    }
    Ok(body)
}

/// 任务释放后限次重试临时失败，不对失效的授权重复发送请求。
async fn quit(source: Source, secret: String, link: String) {
    let body = json!({"req":"media.quit","reqid":Uuid::new_v4().to_string(),"playLink":link});
    for delay in [0, 250, 750] {
        if delay > 0 {
            tokio::time::sleep(Duration::from_millis(delay)).await;
        }
        match native(&source, &secret, "media/p", body.clone()).await {
            Ok(data) if data["result"] == "succ" => return,
            Err(error) if !matches!(error.as_str(), "network" | "server") => return,
            _ => {}
        }
    }
}

/// 取得播放链接就登记清理，后续清单校验失败、切片或取消时也能释放任务。
fn register(source: &Source, secret: &str, link: &str, original_duration: f64) -> Arc<Session> {
    let (close, closed) = oneshot::channel();
    let owner = source.clone();
    let auth = secret.to_owned();
    let address = link.to_owned();
    tokio::spawn(async move {
        let _ = closed.await;
        quit(owner, auth, address).await;
    });
    Arc::new(Session {
        link: link.into(),
        original_duration,
        _close: close,
        changes: Mutex::new(()),
    })
}

/// 首次切档先确认画质属于当前文件，再创建任务；拒绝带有转换错误的响应。
pub async fn start(
    source: &Source,
    secret: &str,
    key: &str,
    quality: &Quality,
    seconds: u64,
    output: &Output,
) -> Result<Transcode> {
    let (available, description) = offered(source, secret, key).await?;
    if !available.contains(quality) {
        return Err("qualityUnavailable".into());
    }
    let info = match description {
        Some(info) => info,
        None => streams(source, secret, key).await?,
    };
    let media = identifier(key.strip_prefix("video:").ok_or("invalid")?)?;
    let body = request_body(media, &info, quality, seconds, output)?;
    let result = native(source, secret, "play/play", body).await?;
    let link = result["play_link"]
        .as_str()
        .filter(|link| !link.is_empty())
        .ok_or("protocol")?;
    let session = register(source, secret, link, output.original_duration);
    let warning = &result["non_fatal_errno"];
    if !(warning.is_null()
        || warning == 0
        || warning == ""
        || warning.as_array().is_some_and(Vec::is_empty))
    {
        return Err("qualityRejected".into());
    }
    let base = Url::parse(&source.endpoint).map_err(|_| "invalid")?;
    hls::serve(base, session, quality.clone(), seconds).await
}

/// 复用已有转码会话并刷新本地清单，避免旧缓存和新档位共用分片地址。
pub async fn change(
    source: &Source,
    secret: &str,
    key: &str,
    current: &Transcode,
    quality: &Quality,
    seconds: u64,
) -> Result<Transcode> {
    let session = current.session();
    let _change = session.changes.try_lock().map_err(|_| "cancelled")?;
    if !choices(source, secret, key).await?.contains(quality) {
        return Err("qualityUnavailable".into());
    }
    let base = Url::parse(&source.endpoint).map_err(|_| "invalid")?;
    reset(source, secret, &session.link, quality, seconds).await?;
    match hls::serve(base, session.clone(), quality.clone(), seconds).await {
        Ok(stream) => Ok(stream),
        Err(error) => {
            reset(source, secret, &session.link, &current.quality, seconds)
                .await
                .map_err(|_| "qualityRollback")?;
            Err(error)
        }
    }
}

/// 只有服务端确认播放清单已更新时才能使用新的码率标签。
async fn reset(
    source: &Source,
    secret: &str,
    link: &str,
    quality: &Quality,
    seconds: u64,
) -> Result<()> {
    let reply = native(
        source,
        secret,
        "media/p",
        json!({
            "req":"media.resetQuality","reqid":Uuid::new_v4().to_string(),"playLink":link,
            "quality":quality,"startTimestamp":seconds,"clearCache":true
        }),
    )
    .await?;
    if reply["updateM3u8"] != true {
        return Err("qualityRejected".into());
    }
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::fnos::client::native_data;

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

    /// 数组型独立接口与嵌套型流接口使用相同的档位校验。
    #[test]
    fn quality_array() {
        let data = native_data(json!({"code":0,"data":[{"resolution":"1080","bitrate":4000000}]}))
            .unwrap();
        assert_eq!(profiles(&data), profiles(&json!({"qualities":data})));
    }

    /// 索引优先于轨道顺序；原片声道、SDR 设置及字幕选择跟随当前会话。
    #[test]
    fn selected_streams() {
        let info = json!({"video_stream":{"guid":"v"},"audio_streams":[
            {"guid":"default","is_default":1,"index":2},
            {"guid":"other","codec_name":"EAC3","channels":6,"index":1}],
            "subtitle_streams":[{"guid":"sub","index":7}]});
        let quality = Quality {
            resolution: "720p".into(),
            bitrate: 3000000,
        };
        let mut output = Output {
            original_duration: 120.0,
            audio: Some(TrackChoice {
                index: Some(1),
                ordinal: 0,
            }),
            subtitle: Some(TrackChoice {
                index: Some(7),
                ordinal: 0,
            }),
            sdr: true,
            stereo: false,
        };
        let body = request_body("film", &info, &quality, 98, &output).unwrap();
        assert_eq!(body["audio_guid"], "other");
        assert_eq!(body["audio_encoder"], "eac3");
        assert_eq!(body["channels"], 6);
        assert_eq!(body["startTimestamp"], 98);
        assert_eq!(body["forced_sdr"], 1);
        assert_eq!(body["subtitle_guid"], "sub");
        output.stereo = true;
        output.subtitle = None;
        let stereo = request_body("film", &info, &quality, 99, &output).unwrap();
        assert_eq!(stereo["channels"], 2);
        assert_eq!(stereo["audio_encoder"], "aac");
        assert_eq!(stereo["subtitle_guid"], "_no_display_");
        output.audio.as_mut().unwrap().index = Some(55);
        assert!(request_body("film", &info, &quality, 100, &output).is_err());
    }
}
