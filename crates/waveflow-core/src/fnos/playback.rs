pub(crate) use super::hls::is_local_playlist;
use super::{client::native, hls};
use crate::{
    Result,
    player::Snapshot,
    sources::{Kind, Source, Version, identifier},
};
use serde::{Deserialize, Serialize};
use serde_json::{Value, json};
use std::{fmt, sync::Arc, time::Duration};
use tokio::sync::{Mutex, oneshot};
use uuid::Uuid;

#[derive(Clone)]
pub(crate) struct HlsOffer(String);

impl fmt::Debug for HlsOffer {
    /// 清单可能带临时参数，调试输出只保留协议类型。
    fn fmt(&self, formatter: &mut fmt::Formatter<'_>) -> fmt::Result {
        formatter.write_str("HLS")
    }
}

impl HlsOffer {
    /// 仅使用兼容接口明确提供的 HLS 地址，能力标记本身不构成可播放档位。
    pub(crate) fn from_source(source: &Value) -> Option<Self> {
        if source["SupportsTranscoding"] == false {
            return None;
        }
        let link = source["TranscodingUrl"].as_str()?.trim();
        let declared = source["TranscodingSubProtocol"].as_str();
        let is_hls = match declared {
            Some(protocol) => protocol.eq_ignore_ascii_case("hls"),
            None => link
                .split('?')
                .next()?
                .to_ascii_lowercase()
                .ends_with(".m3u8"),
        };
        (is_hls && !link.is_empty()).then(|| Self(link.to_owned()))
    }
}

#[derive(Clone, Debug, Deserialize, PartialEq, Serialize)]
pub struct Quality {
    pub(super) resolution: String,
    pub(super) bitrate: u64,
}

impl Quality {
    /// 只接受服务端可表达的档位，拒绝空分辨率和零码率。
    pub fn new(resolution: String, bitrate: u64) -> Result<Self> {
        let quality = Self {
            resolution,
            bitrate,
        };
        if quality.short_edge().is_none() || quality.bitrate == 0 {
            return Err("qualityUnavailable".into());
        }
        Ok(quality)
    }

    pub fn resolution(&self) -> &str {
        &self.resolution
    }

    pub fn bitrate(&self) -> u64 {
        self.bitrate
    }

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
    pub(super) session: Option<Arc<Session>>,
    pub(super) quality: Quality,
}

pub(super) struct Session {
    pub(super) link: String,
    pub(super) original: Output,
    media: String,
    _close: oneshot::Sender<()>,
    changes: Mutex<()>,
}

impl Transcode {
    /// 仅对实际准备好的档位生效，禁止并发请求互换准备结果。
    pub fn matches(&self, quality: &Quality) -> bool {
        &self.quality == quality
    }

    /// 清单可能没有标注分辨率，等内核取得实际尺寸后再核对档位上限。
    pub fn exceeds_profile(&self, snapshot: &Snapshot) -> bool {
        snapshot.loaded
            && !snapshot.seeking
            && self
                .quality
                .short_edge()
                .is_some_and(|limit| snapshot.width.min(snapshot.height) > u32::from(limit))
    }
}

/// 统一读取服务端的整数和整数字符串，不接受负值或小数。
fn unsigned(value: &Value) -> Option<u64> {
    value.as_u64().or_else(|| value.as_str()?.parse().ok())
}

/// 保留实际提供的分辨率和码率组合，同一分辨率可以有多档。
fn profiles(info: &Value) -> Vec<Quality> {
    let mut result = Vec::new();
    let entries = info.as_array().or_else(|| info["qualities"].as_array());
    for entry in entries.into_iter().flatten().take(64) {
        let resolution = match &entry["resolution"] {
            Value::String(label) => label.clone(),
            Value::Number(height) if height.is_u64() => height.to_string(),
            _ => continue,
        };
        let Some(bitrate) = unsigned(&entry["bitrate"]) else {
            continue;
        };
        let choice = Quality {
            resolution,
            bitrate,
        };
        if choice.short_edge().is_some() && choice.bitrate > 0 && !result.contains(&choice) {
            result.push(choice);
        }
    }
    result.sort_by_key(|entry| std::cmp::Reverse(entry.bitrate));
    result
}

/// 使用原画播放路径中的文件标识，而非兼容协议的 MediaSourceId。
fn file_id(key: &str) -> Result<&str> {
    identifier(key.strip_prefix("video:").ok_or("invalid")?)
}

/// 优先使用同一文件的轨道和档位描述，服务未提供档位时才查询独立接口。
async fn offered(source: &Source, secret: &str, media: &str) -> Result<(Vec<Quality>, Value)> {
    let description = native(
        source,
        secret,
        "stream",
        json!({
            "media_guid":media, "level":1, "ip":source.id,
            "header":{"User-Agent":["WaveFlow"]}
        }),
    )
    .await?;
    if !description.is_object() || description.get("media_guid").is_some_and(|id| id != media) {
        return Err("protocol".into());
    }
    let mut choices = profiles(&description);
    if description["qualities"].is_null()
        || description["qualities"]
            .as_array()
            .is_some_and(Vec::is_empty)
    {
        let data = native(source, secret, "play/quality", json!({"media_guid":media})).await?;
        choices = profiles(&data);
    }
    Ok((choices, description))
}

/// 画面菜单只传出服务器提供的档位，不向前端返回流描述。
pub async fn choices(source: &Source, secret: &str, key: &str) -> Result<Vec<Quality>> {
    if source.kind != Kind::Fn {
        return Ok(Vec::new());
    }
    Ok(offered(source, secret, file_id(key)?).await?.0)
}

/// 菜单优先读取正在播放的文件所声明的清单，不在请求被拒后改走其他接口。
pub async fn version_choices(
    source: &Source,
    secret: &str,
    key: &str,
    version: &Version,
) -> Result<Vec<Quality>> {
    if source.kind == Kind::Fn
        && let Some(offer) = &version.hls
    {
        return hls::advertised(source, secret, &offer.0).await;
    }
    choices(source, secret, key).await
}

pub struct Selection<'play> {
    pub previous: &'play Version,
    pub refreshed: &'play Version,
    pub current: Option<&'play Transcode>,
    pub quality: &'play Quality,
    pub seconds: u64,
    pub output: &'play Output,
}

/// 仅在新旧版本都提供兼容清单时使用兼容播放；禁止切档途中更换协议。
pub async fn prepare(
    source: &Source,
    secret: &str,
    key: &str,
    selection: Selection<'_>,
) -> Result<Transcode> {
    let Selection {
        previous,
        refreshed,
        current,
        quality,
        seconds,
        output,
    } = selection;
    if source.kind != Kind::Fn
        || !previous.active
        || !refreshed.active
        || previous.id != refreshed.id
    {
        return Err("missing".into());
    }
    match (&previous.hls, &refreshed.hls) {
        (Some(_), Some(offer)) => {
            hls::open_advertised(source, secret, &offer.0, quality, seconds, output.duration).await
        }
        (None, None) => match current {
            Some(active) => change(source, secret, key, active, quality, seconds).await,
            None => start(source, secret, key, quality, seconds, output).await,
        },
        _ => Err("qualityRejected".into()),
    }
}

#[derive(Clone, Debug, Default)]
pub struct Output {
    pub(super) duration: f64,
    audio: Option<TrackChoice>,
    subtitle: Option<TrackChoice>,
    pub stereo: bool,
    pub sdr: bool,
}

#[derive(Clone, Debug)]
struct TrackChoice {
    index: Option<u32>,
    ordinal: usize,
}

impl Output {
    /// 原生播放器只提供已解析的轨道索引与序号，外挂字幕继续留在本机。
    pub fn from_tracks(
        duration: f64,
        audio_index: Option<u32>,
        audio_ordinal: u32,
        subtitle_index: Option<u32>,
        subtitle_ordinal: u32,
        subtitle_enabled: bool,
        stereo: bool,
        sdr: bool,
    ) -> Self {
        let audio = Some(TrackChoice {
            index: audio_index,
            ordinal: audio_ordinal as usize,
        });
        let subtitle = subtitle_enabled.then(|| TrackChoice {
            index: subtitle_index,
            ordinal: subtitle_ordinal as usize,
        });
        Self {
            duration,
            audio,
            subtitle,
            stereo,
            sdr,
        }
    }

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
            duration: snapshot.duration,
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
            .find(|track| unsigned(&track["is_default"]) == Some(1))
            .or(tracks.first()));
    };
    if let Some(index) = choice.index
        && tracks
            .iter()
            .any(|track| unsigned(&track["index"]).is_some())
    {
        return tracks
            .iter()
            .find(|track| unsigned(&track["index"]) == Some(u64::from(index)))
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
        .and_then(|track| unsigned(&track["channels"]))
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
fn register(
    source: &Source,
    secret: &str,
    link: &str,
    media: &str,
    original: &Output,
) -> Arc<Session> {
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
        original: original.clone(),
        media: media.into(),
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
    let media = file_id(key)?;
    let (available, info) = offered(source, secret, media).await?;
    if !available.contains(quality) {
        return Err("qualityUnavailable".into());
    }
    let body = request_body(media, &info, quality, seconds, output)?;
    create(source, secret, body, quality, seconds, output, None).await
}

/// 新任务必须使用独立播放链接；准备失败只清理新任务，不误停当前视频。
async fn create(
    source: &Source,
    secret: &str,
    body: Value,
    quality: &Quality,
    seconds: u64,
    output: &Output,
    previous: Option<&str>,
) -> Result<Transcode> {
    let media = body["media_guid"].as_str().ok_or("invalid")?.to_owned();
    let result = native(source, secret, "play/play", body).await?;
    let link = result["play_link"]
        .as_str()
        .filter(|link| !link.is_empty())
        .ok_or("protocol")?;
    if previous == Some(link) {
        return Err("qualityRejected".into());
    }
    let session = register(source, secret, link, &media, output);
    let warning = &result["non_fatal_errno"];
    if !(warning.is_null()
        || warning == 0
        || warning == ""
        || warning.as_array().is_some_and(Vec::is_empty))
    {
        return Err("qualityRejected".into());
    }
    hls::serve(source, secret, session, quality.clone(), seconds).await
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
    let session = current.session.as_ref().ok_or("cancelled")?;
    let _change = session.changes.try_lock().map_err(|_| "cancelled")?;
    let media = file_id(key)?;
    if media != session.media {
        return Err("cancelled".into());
    }
    let (available, info) = offered(source, secret, media).await?;
    if !available.contains(quality) {
        return Err("qualityUnavailable".into());
    }
    match reset(source, secret, &session.link, quality, seconds).await {
        Ok(()) => {}
        Err(error) if error == "missing" => {
            let body = request_body(media, &info, quality, seconds, &session.original)?;
            return create(
                source,
                secret,
                body,
                quality,
                seconds,
                &session.original,
                Some(&session.link),
            )
            .await;
        }
        Err(error) => return Err(error),
    }
    match hls::serve(source, secret, session.clone(), quality.clone(), seconds).await {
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
    if reply["result"] != "succ" {
        return Err("qualityRejected".into());
    }
    tokio::time::sleep(Duration::from_millis(350)).await;
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::fnos::client::native_data;

    /// 同一业务码的请求不兼容不能误报为用户无权限或无画质选项。
    #[test]
    fn quality_authorization() {
        assert_eq!(
            native_data(json!({"code":5000,"msg":"invalid sign"})).unwrap_err(),
            "qualityIncompatible"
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
        assert_eq!(
            profiles(&data),
            profiles(&json!([{"resolution":"1080","bitrate":"4000000"}]))
        );
        assert_eq!(
            profiles(&data),
            profiles(&json!([{"resolution":1080,"bitrate":4000000}]))
        );
        assert!(profiles(&json!([{"resolution":1080.5,"bitrate":4000000}])).is_empty());
    }

    /// 索引优先于轨道顺序；原片声道、SDR 设置及字幕选择跟随当前会话。
    #[test]
    fn selected_streams() {
        let info = json!({"video_stream":{"guid":"v"},"audio_streams":[
            {"guid":"default","is_default":"1","index":"2"},
            {"guid":"other","codec_name":"EAC3","channels":"6","index":"1"}],
            "subtitle_streams":[{"guid":"sub","index":7}]});
        let quality = Quality {
            resolution: "720p".into(),
            bitrate: 3000000,
        };
        let mut output = Output {
            duration: 120.0,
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
