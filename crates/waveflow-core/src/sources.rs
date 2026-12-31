use crate::Result;
use base64::{Engine, engine::general_purpose::STANDARD};
#[cfg(feature = "desktop")]
use futures_util::{StreamExt, stream};
use percent_encoding::percent_decode_str;
use reqwest::{Client, Method, RequestBuilder, Response, StatusCode, Url, redirect::Policy};
use serde::{Deserialize, Serialize};
use serde_json::{Value, json};
use std::{
    fs,
    io::{Read, Write},
    path::Path,
    sync::LazyLock,
    time::Duration,
};
use tempfile::{Builder, NamedTempFile};
use uuid::Uuid;

#[cfg(feature = "desktop")]
pub(crate) mod dlna;

#[derive(Clone, Serialize, Deserialize, PartialEq, Debug)]
#[serde(rename_all = "camelCase")]
pub enum Kind {
    Local,
    Fn,
    Emby,
    Jellyfin,
    Dav,
    #[cfg(feature = "desktop")]
    Dlna,
    Http,
}

impl Kind {
    /// 只有媒体服务器提供原生片库、会话和远程进度。
    pub fn is_media_server(&self) -> bool {
        matches!(self, Self::Fn | Self::Emby | Self::Jellyfin)
    }
}

#[derive(Deserialize)]
pub struct Input {
    pub name: String,
    pub kind: Kind,
    pub endpoint: String,
    pub username: String,
    pub password: String,
}

#[derive(Serialize, Deserialize, Clone)]
pub struct Source {
    pub id: String,
    pub name: String,
    pub kind: Kind,
    pub endpoint: String,
    pub account: String,
    pub secured: bool,
}

#[derive(Serialize, Deserialize, Clone, Debug, PartialEq)]
pub struct Item {
    pub key: String,
    pub name: String,
    pub folder: bool,
    pub detail: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub feature: Option<Feature>,
}

#[derive(Serialize, Deserialize, Clone, Debug, PartialEq, Default)]
pub struct MovieIds {
    pub imdb: Option<String>,
    pub tmdb: Option<u32>,
}

impl MovieIds {
    /// 只接受影片库的公开编号。重复且相互矛盾的声明不能作为跨来源合并依据。
    pub(crate) fn parse<'id, Text: AsRef<str>>(
        pairs: impl IntoIterator<Item = (&'id str, Text)>,
    ) -> Option<Self> {
        let mut ids = Self::default();
        for (provider, raw) in pairs {
            let value = raw.as_ref().trim();
            match provider.to_ascii_lowercase().as_str() {
                "imdb" => {
                    let Some(digits) = value.strip_prefix("tt") else {
                        continue;
                    };
                    if !(7..=8).contains(&digits.len())
                        || !digits.bytes().all(|byte| byte.is_ascii_digit())
                        || digits.bytes().all(|byte| byte == b'0')
                    {
                        continue;
                    }
                    if ids.imdb.as_deref().is_some_and(|prior| prior != value) {
                        return None;
                    }
                    ids.imdb = Some(value.into());
                }
                "tmdb" => {
                    let Ok(number) = value.parse::<u32>() else {
                        continue;
                    };
                    if number == 0 || !value.bytes().all(|byte| byte.is_ascii_digit()) {
                        continue;
                    }
                    if ids.tmdb.is_some_and(|prior| prior != number) {
                        return None;
                    }
                    ids.tmdb = Some(number);
                }
                _ => {}
            }
        }
        (ids.imdb.is_some() || ids.tmdb.is_some()).then_some(ids)
    }

    /// 电影与整剧使用独立编号空间，季和单集不能提供整剧编号。
    fn from_item(item: &Value, kind: &str) -> Option<Self> {
        if item["Type"] != kind {
            return None;
        }
        let fields = item["ProviderIds"].as_object()?;
        let pairs = fields.iter().filter_map(|(name, value)| {
            if !name.eq_ignore_ascii_case("imdb") && !name.eq_ignore_ascii_case("tmdb") {
                return None;
            }
            let text = match value {
                Value::String(text) => text.clone(),
                Value::Number(number) => number.to_string(),
                _ => return None,
            };
            Some((name.as_str(), text))
        });
        Self::parse(pairs)
    }
}

#[derive(Serialize, Deserialize, Clone, Debug, PartialEq, Default)]
pub struct Feature {
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub aliases: Vec<String>,
    #[serde(default, rename = "movieIds", skip_serializing_if = "Option::is_none")]
    pub movie_ids: Option<MovieIds>,
    #[serde(default, rename = "showIds", skip_serializing_if = "Option::is_none")]
    pub show_ids: Option<MovieIds>,
    #[serde(default, rename = "filmSet", skip_serializing_if = "Option::is_none")]
    pub film_set: Option<String>,
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub credits: Vec<Credit>,
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub studios: Vec<String>,
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub countries: Vec<String>,
    #[serde(default, rename = "ageRating", skip_serializing_if = "Option::is_none")]
    pub age_rating: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub premiered: Option<String>,
    #[serde(
        default,
        rename = "seriesName",
        skip_serializing_if = "Option::is_none"
    )]
    pub series_name: Option<String>,
    #[serde(
        default,
        rename = "seasonNumber",
        skip_serializing_if = "Option::is_none"
    )]
    pub season_number: Option<u64>,
    #[serde(default, rename = "seasonKey", skip_serializing_if = "Option::is_none")]
    pub season_key: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub parts: Option<u64>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub remote: Option<RemoteProgress>,
    pub overview: String,
    pub genres: Vec<String>,
    pub rating: Option<f64>,
    pub minutes: Option<u64>,
    pub cover: bool,
    pub backdrop: bool,
    #[serde(default)]
    pub tags: [String; 2],
}

#[derive(Serialize, Deserialize, Clone, Debug, PartialEq)]
#[serde(rename_all = "camelCase")]
pub struct RemoteProgress {
    pub position: u64,
    pub duration: f64,
    pub finished: bool,
    pub updated: Option<String>,
    pub version: Option<String>,
}

#[derive(Serialize, Deserialize, Clone, Debug, PartialEq)]
pub struct Credit {
    pub name: String,
    pub role: String,
    pub director: bool,
    pub id: Option<String>,
    pub tag: Option<String>,
}

/// 只有季和集使用序号，电影的占位序号不能遮掉发行年份。
fn item_detail(item: &Value, kind: &str) -> String {
    if matches!(kind, "Season" | "Episode") {
        return item["IndexNumber"]
            .as_u64()
            .map(|index| format!("#{index:02}"))
            .unwrap_or_default();
    }
    item["ProductionYear"]
        .as_u64()
        .filter(|year| (1000..=9999).contains(year))
        .or_else(|| {
            item["PremiereDate"]
                .as_str()?
                .get(..4)?
                .parse::<u64>()
                .ok()
                .filter(|year| (1000..=9999).contains(year))
        })
        .map(|year| year.to_string())
        .unwrap_or_default()
}

/// 同一集在媒体服务器上可能对应多条文件记录，按集号合并并优先保留进度与详情完整的条目。
#[cfg(not(feature = "desktop"))]
fn merge_episodes(items: Vec<Item>) -> Vec<Item> {
    let mut merged: Vec<Item> = Vec::with_capacity(items.len());
    for item in items {
        if item.detail.is_empty() {
            merged.push(item);
            continue;
        }
        let Some(index) = merged.iter().position(|entry| entry.detail == item.detail) else {
            merged.push(item);
            continue;
        };
        if episode_score(&merged[index]) < episode_score(&item) {
            merged[index] = item;
        }
    }
    merged
}

/// 仅用于合并同集重复项：有远端进度优先，其次保留带时长和简介的记录。
#[cfg(not(feature = "desktop"))]
fn episode_score(item: &Item) -> u32 {
    let Some(feature) = item.feature.as_ref() else {
        return 0;
    };
    u32::from(feature.remote.is_some()) * 4
        + u32::from(feature.minutes.is_some()) * 2
        + u32::from(!feature.overview.is_empty())
}

/// 飞牛目录的条目时长可能与原片不一致，优先使用匹配版本的真实时长。
fn runtime(item: &Value, version: Option<&str>) -> Option<u64> {
    let source = item["MediaSources"].as_array().and_then(|list| {
        list.iter()
            .find(|entry| version.is_none_or(|id| entry["Id"] == id))
    });
    source
        .and_then(|entry| entry["RunTimeTicks"].as_u64())
        .filter(|ticks| *ticks > 0)
        .or_else(|| item["RunTimeTicks"].as_u64())
}

impl RemoteProgress {
    /// 多版本未指明记录归属时不向各版本分发同一断点。
    fn parse(item: &Value) -> Option<Self> {
        let data = &item["UserData"];
        let sources = item["MediaSources"].as_array();
        let version = data["MediaSourceId"]
            .as_str()
            .or_else(|| sources.filter(|list| list.len() == 1)?[0]["Id"].as_str())
            .and_then(|id| identifier(id).ok());
        if sources.is_some_and(|list| list.len() > 1) && version.is_none() {
            return None;
        }
        let finished = data["Played"].as_bool().unwrap_or(false);
        let ticks = data["PlaybackPositionTicks"]
            .as_u64()
            .or(finished.then_some(0))?;
        Some(Self {
            position: ticks / 10_000_000,
            duration: runtime(item, version).unwrap_or_default() as f64 / 10_000_000.0,
            finished,
            updated: data["LastPlayedDate"].as_str().map(str::to_owned),
            version: version.map(str::to_owned),
        })
    }
}

#[cfg(feature = "desktop")]
#[derive(Default)]
struct DirectoryMetadata {
    pending: Option<tokio::task::JoinHandle<Vec<Feature>>>,
}

#[cfg(feature = "desktop")]
impl DirectoryMetadata {
    /// 仅后台解析当前大页中已验证且去重的行，下一页网络请求仍然串行。
    fn start(&mut self, body: Value, rows: Vec<usize>) {
        self.pending = Some(tokio::task::spawn_blocking(move || {
            let entries = &body["Items"];
            rows.into_iter()
                .map(|index| Feature::from_item(&entries[index]))
                .collect()
        }));
    }

    /// 写入下一批条目前按原始顺序补齐上一页，失败时不发布残缺目录。
    async fn finish(&mut self, items: &mut [Item]) -> Result<()> {
        if let Some(task) = self.pending.take() {
            let features = task.await.map_err(|_| "cancelled")?;
            let start = items.len().checked_sub(features.len()).ok_or("protocol")?;
            for (entry, feature) in items[start..].iter_mut().zip(features) {
                entry.feature = Some(feature);
            }
        }
        Ok(())
    }
}

impl Feature {
    /// 只返回展示所需的元数据，远端地址及鉴权信息由 Rust 管理。
    fn from_item(item: &Value) -> Self {
        let genres = item["GenreItems"]
            .as_array()
            .into_iter()
            .flatten()
            .chain(item["Genres"].as_array().into_iter().flatten())
            .filter_map(|genre| genre["Name"].as_str().or(genre.as_str()).map(str::to_owned))
            .fold(Vec::new(), |mut names, name| {
                if names.len() < 3 && !names.contains(&name) {
                    names.push(name);
                }
                names
            });
        Self {
            aliases: display_text(&item["OriginalTitle"])
                .filter(|name| item["Name"] != *name)
                .into_iter()
                .collect(),
            movie_ids: MovieIds::from_item(item, "Movie"),
            show_ids: MovieIds::from_item(item, "Series"),
            film_set: ["CollectionName", "BoxSetName"]
                .iter()
                .filter(|_| item["Type"] == "Movie")
                .filter_map(|key| item[*key].as_str().map(str::trim))
                .find(|name| !name.is_empty() && name.len() <= 512)
                .map(str::to_owned),
            credits: Vec::new(),
            studios: Vec::new(),
            countries: Vec::new(),
            age_rating: None,
            premiered: None,
            series_name: item["SeriesName"]
                .as_str()
                .map(str::trim)
                .filter(|title| !title.is_empty())
                .map(str::to_owned),
            season_number: item["ParentIndexNumber"].as_u64(),
            season_key: match (item["SeriesId"].as_str(), item["SeasonId"].as_str()) {
                (Some(show), Some(season))
                    if item["Type"] == "Episode"
                        && identifier(show).is_ok()
                        && identifier(season).is_ok() =>
                {
                    Some(format!("season:{show}:{season}"))
                }
                _ => None,
            },
            parts: match item["Type"].as_str() {
                Some("Series") => item["ChildCount"]
                    .as_u64()
                    .max(item["RecursiveItemCount"].as_u64())
                    .max(item["UserData"]["UnplayedItemCount"].as_u64()),
                Some("Movie") => item["MediaSources"]
                    .as_array()
                    .map(|list| list.len() as u64),
                _ => None,
            }
            .filter(|count| *count > 1),
            remote: RemoteProgress::parse(item),
            tags: [&item["ImageTags"]["Primary"], &item["BackdropImageTags"][0]].map(|value| {
                value
                    .as_str()
                    .and_then(|tag| identifier(tag).ok())
                    .unwrap_or_default()
                    .to_owned()
            }),
            overview: item["Overview"].as_str().unwrap_or_default().into(),
            genres,
            rating: item["CommunityRating"]
                .as_f64()
                .filter(|score| *score > 0.0),
            minutes: runtime(item, None)
                .map(|ticks| ticks / 600_000_000)
                .filter(|minutes| *minutes > 0),
            cover: item["ImageTags"]["Primary"].as_str().is_some(),
            backdrop: item["BackdropImageTags"]
                .as_array()
                .is_some_and(|tags| !tags.is_empty()),
        }
    }
}

#[derive(Clone)]
pub struct CheckIn {
    pub transcoding: bool,
    pub key: String,
    pub version: String,
    pub session: String,
    pub position: f64,
    pub paused: bool,
    pub event: &'static str,
}

pub enum Target {
    File(String),
    Network(Box<RequestBuilder>, Vec<Sidecar>, Vec<Version>),
}

#[derive(Serialize, Clone, Debug, Default)]
#[serde(rename_all = "camelCase")]
pub struct MediaInfo {
    pub filename: Option<String>,
    pub container: Option<String>,
    pub added: Option<String>,
    pub bit_depth: Option<u64>,
    pub range: Option<String>,
    pub fps: Option<f64>,
    pub audio: Vec<String>,
    pub subtitles: Vec<String>,
}

/// 展示短文本，不把媒体地址、查询串和路径带到客户端。
fn display_text(field: &Value) -> Option<String> {
    let text = field.as_str()?.trim();
    if text.is_empty() || text.len() > 256 || text.contains(['/', '\\', '?', '#']) {
        return None;
    }
    Some(text.to_owned())
}

/// 兼容纯文本及带 Name 的厂牌、地区列表，保留服务端顺序。
fn display_names(field: &Value) -> Vec<String> {
    let mut names = Vec::new();
    for entry in field.as_array().into_iter().flatten().take(32) {
        if let Some(name) = display_text(&entry["Name"]).or_else(|| display_text(entry))
            && !names.contains(&name)
        {
            names.push(name);
        }
    }
    names
}

/// 只显示文件名，网络地址及带查询参数的资源不展示。
fn media_filename(field: &Value) -> Option<String> {
    let path = field.as_str()?;
    if path.contains("://") || path.contains(['?', '#']) {
        return None;
    }
    let name = path.rsplit(['/', '\\']).next()?.trim();
    (!name.is_empty() && name.len() <= 512).then(|| name.to_owned())
}

/// 仅在详情页解析版本对应的媒体轨，不使用其他版本的数据推测当前版本。
fn media_info(item: &Value, source: &Value) -> MediaInfo {
    let single = item["MediaSources"]
        .as_array()
        .is_none_or(|sources| sources.len() < 2);
    let streams = source["MediaStreams"]
        .as_array()
        .filter(|rows| !rows.is_empty())
        .or_else(|| item["MediaStreams"].as_array().filter(|_| single));
    let mut info = MediaInfo {
        filename: media_filename(&source["Path"])
            .or_else(|| media_filename(&item["Path"]).filter(|_| single)),
        container: display_text(&source["Container"]).map(|name| name.to_ascii_uppercase()),
        added: display_text(&item["DateCreated"])
            .and_then(|date| date.get(..10).map(str::to_owned)),
        ..MediaInfo::default()
    };
    for stream in streams.into_iter().flatten().take(256) {
        let audio = match stream["Type"].as_str() {
            Some("Video") => {
                info.bit_depth = stream["BitDepth"].as_u64().filter(|bits| *bits > 0);
                info.range = display_text(&stream["VideoRangeType"])
                    .or_else(|| display_text(&stream["VideoRange"]));
                info.fps = stream["RealFrameRate"]
                    .as_f64()
                    .or_else(|| stream["AverageFrameRate"].as_f64())
                    .filter(|fps| *fps > 0.0);
                continue;
            }
            Some("Audio") => true,
            Some("Subtitle") => false,
            _ => continue,
        };
        let mut parts = Vec::new();
        if let Some(title) = display_text(&stream["DisplayTitle"]) {
            parts.push(title);
        } else {
            parts.extend(display_text(&stream["Language"]));
            parts.extend(display_text(&stream["Codec"]).map(|name| name.to_ascii_uppercase()));
            if audio {
                parts.extend(display_text(&stream["ChannelLayout"]));
            }
        }
        if audio && let Some(hz) = stream["SampleRate"].as_u64().filter(|hz| *hz > 0) {
            parts.push(format!("{} kHz", hz as f64 / 1000.0));
        }
        if !parts.is_empty() {
            let rows = if audio {
                &mut info.audio
            } else {
                &mut info.subtitles
            };
            rows.push(parts.join(" · "));
        }
    }
    info
}

#[derive(Serialize, Clone, Debug)]
pub struct Version {
    #[cfg(any(feature = "desktop", feature = "mobile-streaming"))]
    #[serde(skip)]
    pub(crate) hls: Option<crate::fnos::playback::HlsOffer>,
    #[serde(skip)]
    pub session: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub info: Option<MediaInfo>,
    pub size: Option<u64>,
    pub id: String,
    pub title: String,
    pub active: bool,
    pub width: Option<u64>,
    pub height: Option<u64>,
    pub bitrate: Option<u64>,
    pub codec: Option<String>,
}

/// 以服务端稳定标识选原片；记忆的版本已被移除时回退到第一份可用原片。
pub(crate) fn choose_version<'a>(
    body: &'a Value,
    preferred: Option<&str>,
) -> Result<(&'a Value, Vec<Version>)> {
    let sources = body["MediaSources"].as_array().ok_or("protocol")?;
    let valid = sources.iter().filter(|source| {
        source["Id"]
            .as_str()
            .is_some_and(|id| identifier(id).is_ok())
    });
    let selected = valid
        .clone()
        .find(|source| source["Id"].as_str() == preferred)
        .or_else(|| valid.clone().next())
        .ok_or("missing")?;
    let versions = valid
        .enumerate()
        .map(|(index, source)| {
            let label = source["DisplayTitle"]
                .as_str()
                .or(source["Name"].as_str())
                .unwrap_or_default();
            let video = source["MediaStreams"]
                .as_array()
                .into_iter()
                .flatten()
                .find(|stream| stream["Type"] == "Video")
                .unwrap_or(&Value::Null);
            let width = video["Width"].as_u64().or_else(|| source["Width"].as_u64());
            let height = video["Height"]
                .as_u64()
                .or_else(|| source["Height"].as_u64());
            let bitrate = source["Bitrate"]
                .as_u64()
                .or_else(|| video["BitRate"].as_u64());
            let codec = video["Codec"].as_str().map(str::to_ascii_uppercase);
            let resolution = height
                .filter(|value| *value > 0)
                .map(|value| format!(" · {value}p"))
                .unwrap_or_default();
            Version {
                #[cfg(any(feature = "desktop", feature = "mobile-streaming"))]
                hls: crate::fnos::playback::HlsOffer::from_source(source),
                size: source["Size"].as_u64().filter(|size| *size > 0),
                info: None,
                width,
                height,
                bitrate,
                codec,
                session: body["PlaySessionId"]
                    .as_str()
                    .and_then(|id| identifier(id).ok())
                    .map(str::to_owned),
                id: source["Id"].as_str().unwrap_or_default().into(),
                title: format!("#{} {}{}", index + 1, label, resolution),
                active: source["Id"] == selected["Id"],
            }
        })
        .collect();
    Ok((selected, versions))
}

#[derive(Clone, Serialize)]
pub struct Sidecar {
    pub title: String,
    pub lang: String,
    pub forced: bool,
    format: String,
    #[serde(skip)]
    urls: Vec<Url>,
}

impl Sidecar {
    /// 原生下载器沿用来源生成的候选地址，不使用服务端提供的任意字幕路径。
    pub fn candidates(&self) -> &[Url] {
        &self.urls
    }
}

/// 文本字幕按服务格式读取，位图字幕和未知格式不尝试强制转换。
pub(crate) fn subtitle_format(codec: &str) -> Option<&'static str> {
    match codec.to_ascii_lowercase().as_str() {
        "srt" | "subrip" => Some("srt"),
        "ass" | "ssa" => Some("ass"),
        "vtt" | "webvtt" => Some("vtt"),
        _ => None,
    }
}

/// 只构造同源的标准字幕接口，忽略远端元数据中不可信的任意下载路径。
fn fn_subtitles(root: &str, id: &str, source: &Value) -> Vec<Sidecar> {
    let Some(media_id) = source["Id"]
        .as_str()
        .and_then(|value| identifier(value).ok())
    else {
        return Vec::new();
    };
    source["MediaStreams"]
        .as_array()
        .into_iter()
        .flatten()
        .filter_map(|stream| {
            if stream["Type"] != "Subtitle" || stream["IsExternal"] != true {
                return None;
            }
            let index = stream["Index"].as_u64()?;
            let format = subtitle_format(stream["Codec"].as_str()?)?;
            let lang = stream["Language"].as_str().unwrap_or_default();
            let title = stream["DisplayTitle"]
                .as_str()
                .or(stream["Title"].as_str())
                .unwrap_or(format);
            let base = format!("{root}Videos/{id}/{media_id}/Subtitles/{index}");
            let urls = [
                format!("{base}/0/Stream.{format}"),
                format!("{base}/Stream.{format}"),
            ]
            .into_iter()
            .filter_map(|address| Url::parse(&address).ok())
            .collect();
            Some(Sidecar {
                title: title.into(),
                lang: lang.into(),
                forced: stream["IsForced"] == true,
                format: format.into(),
                urls,
            })
        })
        .take(32)
        .collect()
}

/// 同目录命名必须从完整片名加分隔符开始，避免把第十集字幕挂给第一集。
fn dav_sidecar(base: &Url, stem: &str, href: &str) -> Option<Sidecar> {
    let url = dav_url(base.as_str(), href).ok()?;
    let name = percent_decode_str(url.path_segments()?.next_back()?)
        .decode_utf8()
        .ok()?;
    let file = Path::new(name.as_ref());
    let format = subtitle_format(file.extension()?.to_str()?)?;
    let label = file.file_stem()?.to_str()?.to_lowercase();
    let tail = label.strip_prefix(&stem.to_lowercase())?;
    if !tail.is_empty() && !tail.starts_with(['.', ' ', '-', '_']) {
        return None;
    }
    let lang = tail
        .trim_matches(['.', ' ', '-', '_'])
        .split('.')
        .next()
        .unwrap_or_default();
    Some(Sidecar {
        title: name.to_string(),
        lang: lang.into(),
        forced: tail.contains("forced"),
        format: format.into(),
        urls: vec![url],
    })
}

/// 区分服务器、授权与网络错误，绝不传播底层的含路径错误文本。
pub async fn send(request: RequestBuilder) -> Result<Response> {
    let response = request.send().await.map_err(|_| "network")?;
    match response.status() {
        StatusCode::UNAUTHORIZED | StatusCode::FORBIDDEN => Err("auth".into()),
        StatusCode::NOT_FOUND => Err("missing".into()),
        status if status.is_success() => Ok(response),
        _ => Err("server".into()),
    }
}

/// 禁止隐式代理和重定向携带源授权，原片只限定单次读超时。
pub fn client() -> Result<Client> {
    static HTTP: LazyLock<Result<Client>> = LazyLock::new(|| {
        Client::builder()
            .no_proxy()
            .redirect(Policy::none())
            .connect_timeout(Duration::from_secs(6))
            .read_timeout(Duration::from_secs(20))
            .build()
            .map_err(|_| "network".into())
    });
    HTTP.clone()
}

/// 限制元数据体积，流式播放不经过本函数。
pub(crate) async fn document(request: RequestBuilder) -> Result<Vec<u8>> {
    let mut response = send(request.timeout(Duration::from_secs(15))).await?;
    let mut data = Vec::new();
    while let Some(chunk) = response.chunk().await.map_err(|_| "network")? {
        if data.len() + chunk.len() > 16 * 1024 * 1024 {
            return Err("tooLarge".into());
        }
        data.extend_from_slice(&chunk);
    }
    Ok(data)
}

/// 读取 JSON 协议体，格式异常不能误报成空片库。
pub(crate) async fn json_body(request: RequestBuilder) -> Result<Value> {
    serde_json::from_slice(&document(request).await?).map_err(|_| "protocol".into())
}

/// 统一过滤常用视频扩展名，避免将字幕、清单或任意协议当作视频。
pub fn media(path: &Path) -> bool {
    let extension = path
        .extension()
        .and_then(|value| value.to_str())
        .unwrap_or_default();
    matches!(
        extension.to_ascii_lowercase().as_str(),
        "mkv"
            | "mp4"
            | "m4v"
            | "mov"
            | "avi"
            | "webm"
            | "ts"
            | "m2ts"
            | "mts"
            | "mpg"
            | "mpeg"
            | "flv"
            | "wmv"
    )
}

/// 桌面本地片库允许 STRM；不扩展 WebDAV、系统打开和视频解码器的文件白名单。
pub(crate) fn local_media(path: &Path) -> bool {
    #[cfg(feature = "desktop")]
    if crate::disc::candidate(path) {
        return true;
    }
    media(path)
        || cfg!(feature = "desktop")
            && path
                .extension()
                .is_some_and(|ext| ext.eq_ignore_ascii_case("strm"))
}

/// 仅在播放时展开来源目录内的单行 STRM，使用匿名 HTTP 请求，不给播放器传入清单或自定义请求头。
fn local_target(root: &str, key: &str) -> Result<Target> {
    let path = local_path(root, key)?;
    if !local_media(&path) || !path.is_file() {
        return Err("invalid".into());
    }
    #[cfg(feature = "desktop")]
    if crate::disc::candidate(&path) {
        if let Some(folder) = crate::disc::root(&path) {
            let source = Path::new(root).canonicalize().map_err(|_| "missing")?;
            if !folder.starts_with(source) {
                return Err("invalid".into());
            }
        }
        return Ok(Target::File(path.to_string_lossy().into_owned()));
    }
    if media(&path) {
        return Ok(Target::File(path.to_string_lossy().into_owned()));
    }
    let mut text = String::new();
    fs::File::open(path)
        .map_err(|_| "missing")?
        .take(16385)
        .read_to_string(&mut text)
        .map_err(|_| "invalid")?;
    if text.len() > 16384 {
        return Err("tooLarge".into());
    }
    let raw = text.trim_start_matches('\u{feff}').trim();
    if raw.contains(['|', '\\']) || raw.chars().any(char::is_control) {
        return Err("invalid".into());
    }
    let url = endpoint(raw, false)?;
    if !media(Path::new(url.path())) {
        return Err("invalid".into());
    }
    Ok(Target::Network(
        Box::new(client()?.get(url)),
        Vec::new(),
        Vec::new(),
    ))
}

/// 固定服务根路径，登录和签名信息不得混入持久化地址。
fn endpoint(raw: &str, directory: bool) -> Result<Url> {
    let mut url = Url::parse(raw.trim()).map_err(|_| "invalid")?;
    if !matches!(url.scheme(), "http" | "https")
        || !url.username().is_empty()
        || url.password().is_some()
        || url.query().is_some()
        || url.fragment().is_some()
    {
        return Err("invalid".into());
    }
    if directory && !url.path().ends_with('/') {
        url.path_segments_mut().map_err(|_| "invalid")?.push("");
    }
    Ok(url)
}

/// 只接受服务端的不透明标识，不能拼接额外路径或查询参数。
pub(crate) fn identifier(value: &str) -> Result<&str> {
    if value.is_empty()
        || !value
            .bytes()
            .all(|byte| byte.is_ascii_alphanumeric() || matches!(byte, b'-' | b'_'))
    {
        return Err("protocol".into());
    }
    Ok(value)
}

/// 读取不可缺少的协议字符串字段。
fn required(value: &Value) -> Result<&str> {
    value
        .as_str()
        .filter(|text| !text.is_empty())
        .ok_or_else(|| "protocol".into())
}

impl Source {
    /// 各协议使用各自的鉴权头，媒体地址和查询参数不携带令牌。
    pub(crate) fn media_request(&self, request: RequestBuilder, secret: &str) -> RequestBuilder {
        let identity = format!(
            r#"Client="WaveFlow", Device="{}", DeviceId="{}", Version="{}""#,
            std::env::consts::OS,
            self.id,
            env!("CARGO_PKG_VERSION")
        );
        let request = match self.kind {
            Kind::Jellyfin => {
                let mut value = format!("MediaBrowser {identity}");
                if !secret.is_empty() {
                    value.push_str(&format!(r#", Token="{secret}""#));
                }
                return request.header("Authorization", value);
            }
            Kind::Emby if !secret.is_empty() => request.header(
                "Authorization",
                format!(r#"Emby UserId="{}", {identity}"#, self.account),
            ),
            Kind::Emby => request.header("Authorization", format!("Emby {identity}")),
            Kind::Fn => request.header("X-Emby-Authorization", format!("MediaBrowser {identity}")),
            _ => return request,
        };
        if secret.is_empty() {
            return request;
        }
        request.header("X-Emby-Token", secret)
    }

    /// 新建来源，媒体服务器只保留会话凭据，WebDAV 使用独立的凭据条目。
    pub async fn connect(input: Input) -> Result<(Self, String)> {
        if input.endpoint.trim().is_empty() {
            return Err("invalid".into());
        }
        let address = match input.kind {
            Kind::Local => input.endpoint.trim().to_owned(),
            #[cfg(feature = "desktop")]
            Kind::Dlna => endpoint(&input.endpoint, false)?.to_string(),
            _ => endpoint(&input.endpoint, input.kind != Kind::Http)?.to_string(),
        };
        let mut source = Self {
            id: Uuid::new_v4().to_string(),
            name: input.name.trim().to_owned(),
            kind: input.kind,
            endpoint: address,
            account: String::new(),
            secured: false,
        };
        #[cfg(feature = "desktop")]
        if source.kind == Kind::Dlna {
            dlna::validate(&mut source).await?;
            return Ok((source, String::new()));
        }
        if source.name.is_empty() {
            return Err("invalid".into());
        }
        let secret = match source.kind {
            Kind::Fn | Kind::Emby | Kind::Jellyfin => {
                let (account, secret) = source.sign_in(&input.username, &input.password).await?;
                source.account = account;
                secret
            }
            Kind::Dav if !input.username.is_empty() => {
                format!(
                    "Basic {}",
                    STANDARD.encode(format!("{}:{}", input.username, input.password))
                )
            }
            _ => String::new(),
        };
        source.secured = !secret.is_empty();
        Ok((source, secret))
    }

    /// 登录仅使用已验证的服务器根地址和当前来源的设备标识。
    pub(crate) async fn sign_in(&self, username: &str, password: &str) -> Result<(String, String)> {
        if !self.kind.is_media_server() || username.trim().is_empty() || password.is_empty() {
            return Err("invalid".into());
        }
        let request = self
            .media_request(
                client()?.post(format!("{}Users/AuthenticateByName", self.endpoint)),
                "",
            )
            .json(&json!({"Username":username,"Pw":password}));
        let response = json_body(request).await?;
        let account = identifier(required(&response["User"]["Id"])?)?;
        Ok((account.into(), required(&response["AccessToken"])?.into()))
    }

    /// 读取当前层，文件系统操作放到阻塞线程，避免离线共享阻塞其他来源。
    pub async fn browse(&self, secret: &str, key: &str) -> Result<Vec<Item>> {
        match self.kind {
            Kind::Local => {
                let root = self.endpoint.clone();
                let key = key.to_owned();
                tokio::task::spawn_blocking(move || local_items(&root, &key))
                    .await
                    .map_err(|_| "storage")?
            }
            Kind::Fn | Kind::Emby | Kind::Jellyfin => self.media_items(secret, key).await,
            #[cfg(feature = "desktop")]
            Kind::Dlna => dlna::browse(self, key).await,
            Kind::Dav => {
                let url = dav_url(&self.endpoint, key)?;
                let request = client()?.request(Method::from_bytes(b"PROPFIND").unwrap(),url.clone())
                    .header("Depth","1").header("Content-Type","application/xml")
                    .body(r#"<?xml version="1.0"?><propfind xmlns="DAV:"><prop><resourcetype/><getcontentlength/></prop></propfind>"#);
                let data = document(with_auth(request, secret)).await?;
                dav_items(&url, &data)
            }
            Kind::Http => Ok(vec![Item {
                feature: None,
                key: "stream".into(),
                name: self.name.clone(),
                folder: false,
                detail: "HTTP".into(),
            }]),
        }
    }

    /// 人物查询单独限定当前账号、服务端人物编号和职务，不能将虚拟结果写入目录索引。
    pub async fn person_titles(
        &self,
        secret: &str,
        person: &str,
        director: bool,
    ) -> Result<Vec<Item>> {
        if !self.kind.is_media_server() {
            return Err("invalid".into());
        }
        let role = if director { "Director" } else { "Actor" };
        self.media_items(secret, &format!("person:{role}:{}", identifier(person)?))
            .await
    }

    /// 非首屏请求不推送中间结果，目录交给调用方一次性发布。
    async fn media_items(&self, secret: &str, key: &str) -> Result<Vec<Item>> {
        self.collect_media(secret, key, None).await
    }

    /// 首次打开文件夹时回传已校验的首批，完整目录仍须所有分页成功。
    #[cfg(feature = "desktop")]
    pub async fn preview_folder(
        &self,
        secret: &str,
        key: &str,
        preview: impl FnOnce(&[Item]) + Send,
    ) -> Result<Vec<Item>> {
        if !self.kind.is_media_server() || !key.starts_with("folder:") {
            return Err("invalid".into());
        }
        self.collect_media(secret, key, Some(Box::new(preview)))
            .await
    }

    /// 服务器拒绝大页时从相同偏移恢复小页，季和人物查询保持原策略。
    async fn collect_media(
        &self,
        secret: &str,
        key: &str,
        mut preview: Option<Box<dyn FnOnce(&[Item]) + Send + '_>>,
    ) -> Result<Vec<Item>> {
        let user = &self.account;
        let parts: Vec<_> = key.split(':').collect();
        let route = match parts.as_slice() {
            [""] if self.kind == Kind::Jellyfin => format!("UserViews?userId={user}"),
            [""] => format!("Users/{user}/Views"),
            ["person", role @ ("Actor" | "Director"), id] => {
                let base = if self.kind == Kind::Jellyfin {
                    format!("Items?UserId={user}&EnableUserData=true")
                } else {
                    format!("Users/{user}/Items?EnableUserData=true")
                };
                format!(
                    "{base}&PersonIds={}&PersonTypes={role}&IncludeItemTypes=Movie,Series&Recursive=true&Limit=100&Fields=People,Genres,ProviderIds,ChildCount&SortBy=ProductionYear&SortOrder=Descending",
                    identifier(id)?
                )
            }
            ["folder", id] if self.kind == Kind::Jellyfin => format!(
                "Items?UserId={user}&ParentId={}&Fields=MediaSources,Overview,Genres,ChildCount,ProviderIds,OriginalTitle&EnableUserData=true",
                identifier(id)?
            ),
            ["folder", id] => format!(
                "Users/{user}/Items?ParentId={}&Fields=MediaSources,Overview,Genres,UserData,ChildCount,RecursiveItemCount,ProviderIds,OriginalTitle",
                identifier(id)?
            ),
            ["series", id] => format!("Shows/{}/Seasons?UserId={user}", identifier(id)?),
            ["season", show, id] if self.kind == Kind::Jellyfin => format!(
                "Shows/{}/Episodes?UserId={user}&SeasonId={}&Fields=MediaSources,Overview,Genres&EnableUserData=true",
                identifier(show)?,
                identifier(id)?
            ),
            ["season", show, id] => format!(
                "Shows/{}/Episodes?UserId={user}&SeasonId={}&Fields=MediaSources,Overview,Genres,UserData",
                identifier(show)?,
                identifier(id)?
            ),
            _ => return Err("invalid".into()),
        };
        let http = client()?;
        let mut offset = 0;
        let mut season_total = None;
        let mut limit = 200;
        let mut seen = std::collections::HashSet::new();
        let mut items = Vec::new();
        #[cfg(feature = "desktop")]
        let mut metadata = DirectoryMetadata::default();
        loop {
            let mut request = http.get(format!("{}{route}", self.endpoint));
            if parts[0] == "folder" {
                request = request.query(&[("Limit", limit)]);
            }
            if offset > 0 {
                request = request.query(&[("StartIndex", offset)]);
            }
            let body = match json_body(self.media_request(request, secret)).await {
                Err(error)
                    if limit > 200
                        && matches!(error.as_str(), "server" | "tooLarge" | "protocol") =>
                {
                    limit = 200;
                    continue;
                }
                result => result?,
            };
            if limit > 200
                && (body["Items"].as_array().is_none_or(Vec::is_empty)
                    || body["TotalRecordCount"].as_u64().is_none())
            {
                limit = 200;
                continue;
            }
            let list = body["Items"].as_array().ok_or("protocol")?;
            #[cfg(feature = "desktop")]
            metadata.finish(&mut items).await?;
            if parts[0] == "folder"
                && offset == 0
                && list.len() == 200
                && body["TotalRecordCount"]
                    .as_u64()
                    .is_some_and(|total| total >= 1000)
            {
                limit = 800;
            }
            if parts[0] == "person"
                && !list.is_empty()
                && !list.iter().any(|item| item["People"].is_array())
            {
                return Err("protocol".into());
            }
            let before = seen.len();
            #[cfg(feature = "desktop")]
            let mut rows = Vec::with_capacity(if limit > 200 { list.len() } else { 0 });
            for (_index, item) in list.iter().enumerate() {
                if parts[0] == "person"
                    && !matches!(item["Type"].as_str(), Some("Movie" | "Series"))
                {
                    continue;
                }
                let id = identifier(required(&item["Id"])?)?;
                if !seen.insert(id.to_owned()) {
                    continue;
                }
                if let ["person", role, person] = parts.as_slice()
                    && !item["People"].as_array().is_some_and(|credits| {
                        credits.iter().any(|entry| {
                            entry["Id"].as_str() == Some(*person)
                                && entry["Type"].as_str() == Some(*role)
                        })
                    })
                {
                    continue;
                }
                let name = required(&item["Name"])?.to_string();
                let kind = item["Type"].as_str().unwrap_or_default();
                let key = match kind {
                    "Series" => format!("series:{id}"),
                    "Season" if parts.len() == 2 => format!("season:{}:{id}", parts[1]),
                    "Movie" | "Episode" | "Video" => format!("video:{id}"),
                    _ if item["IsFolder"] == true || key.is_empty() => format!("folder:{id}"),
                    _ => continue,
                };
                let detail = item_detail(item, kind);
                #[cfg(feature = "desktop")]
                let feature = if limit > 200 {
                    rows.push(_index);
                    None
                } else {
                    Some(Feature::from_item(item))
                };
                #[cfg(not(feature = "desktop"))]
                let feature = Some(Feature::from_item(item));
                items.push(Item {
                    feature,
                    folder: !key.starts_with("video:"),
                    key,
                    name,
                    detail,
                });
            }
            offset += list.len() as u64;
            if parts[0] == "season" {
                let total = body["TotalRecordCount"].as_u64();
                if season_total.is_some() && total != season_total {
                    return Err("protocol".into());
                }
                season_total = total;
                if items.len() as u64 != offset
                    || total
                        .is_some_and(|count| offset > count || list.is_empty() && offset < count)
                {
                    return Err("protocol".into());
                }
            }
            let complete = !matches!(parts[0], "folder" | "person" | "season")
                || list.is_empty()
                || offset >= body["TotalRecordCount"].as_u64().unwrap_or(offset);
            #[cfg(feature = "desktop")]
            if !rows.is_empty() {
                metadata.start(body, rows);
            }
            if complete {
                break;
            }
            if let Some(send) = preview.take()
                && !items.is_empty()
            {
                #[cfg(feature = "desktop")]
                metadata.finish(&mut items).await?;
                send(&items[..items.len().min(128)]);
            }
            if parts[0] == "person" && offset >= 1000 {
                break;
            }
            let max_rows = if cfg!(feature = "desktop") && parts[0] == "folder" {
                100_000
            } else {
                50_000
            };
            if seen.len() == before || offset >= max_rows {
                return Err("tooLarge".into());
            }
        }
        #[cfg(feature = "desktop")]
        metadata.finish(&mut items).await?;
        #[cfg(not(feature = "desktop"))]
        if parts[0] == "season" {
            return Ok(merge_episodes(items));
        }
        Ok(items)
    }

    /// 只读可见剧集的前几项，仅区分单部、两部、三部及以上，不拉取整季详情。
    pub async fn series_depth(&self, secret: &str, key: &str) -> Result<u8> {
        if !self.kind.is_media_server() {
            return Err("invalid".into());
        }
        let series = identifier(key.strip_prefix("series:").ok_or("invalid")?)?;
        let user = identifier(&self.account)?;
        let http = client()?;
        let request = |route: &str| {
            self.media_request(
                http.get(format!("{}Shows/{series}/{route}", self.endpoint))
                    .query(&[("UserId", user), ("Limit", "3")])
                    .timeout(Duration::from_secs(4)),
                secret,
            )
        };
        let body = json_body(request("Seasons")).await?;
        let seasons = body["Items"].as_array().ok_or("protocol")?;
        if seasons.len() != 1 {
            return Ok(seasons.len().min(3) as u8);
        }
        let season = identifier(required(&seasons[0]["Id"])?)?;
        let body = json_body(request("Episodes").query(&[("SeasonId", season)])).await?;
        let entries = body["Items"].as_array().ok_or("protocol")?;
        Ok(entries.len().min(3) as u8)
    }

    /// 续播列表可能包含整剧或无进度的占位项；单片详情允许复用本机标题。
    #[cfg(feature = "desktop")]
    fn progress_item(item: &Value, expected: Option<&str>) -> Option<Item> {
        let id = identifier(item["Id"].as_str()?).ok()?;
        let kind = item["Type"].as_str()?;
        if expected.is_some_and(|known| known != id)
            || !matches!(kind, "Movie" | "Episode" | "Video")
            || item["IsFolder"] == true
        {
            return None;
        }
        let feature = Feature::from_item(item);
        let progress = feature.remote.as_ref()?;
        let name = item["Name"].as_str().unwrap_or_default().trim();
        if (!progress.finished && progress.position < 5)
            || (expected.is_none() && (name.is_empty() || progress.duration <= 0.0))
        {
            return None;
        }
        Some(Item {
            key: format!("video:{id}"),
            name: name.to_owned(),
            folder: false,
            detail: item_detail(item, kind),
            feature: Some(feature),
        })
    }

    /// 只读当前账户的续播列表，服务不支持时按近期记录补查，完播不能从列表缺失推断。
    #[cfg(feature = "desktop")]
    pub async fn shelf_progress(&self, secret: &str, keys: &[String]) -> Result<Vec<Item>> {
        if !self.kind.is_media_server() {
            return Err("invalid".into());
        }
        let user = identifier(&self.account)?;
        let route = match self.kind {
            Kind::Jellyfin => format!("UserItems/Resume?UserId={user}"),
            _ => format!("Users/{user}/Items/Resume"),
        };
        let request = client()?.get(format!("{}{route}", self.endpoint)).query(&[
            ("Limit", "100"),
            ("MediaTypes", "Video"),
            ("Fields", "MediaSources"),
            ("EnableUserData", "true"),
            ("EnableTotalRecordCount", "false"),
        ]);
        let read = json_body(self.media_request(request, secret));
        let mut items: Vec<Item> =
            match tokio::time::timeout(Duration::from_millis(1500), read).await {
                Ok(Ok(body)) => body["Items"]
                    .as_array()
                    .into_iter()
                    .flatten()
                    .take(100)
                    .filter_map(|item| Self::progress_item(item, None))
                    .collect(),
                Ok(Err(error)) if error == "auth" => return Err(error),
                _ => Vec::new(),
            };
        let mut seen = std::collections::HashSet::new();
        for item in &items {
            if let Some(remote) = item
                .feature
                .as_ref()
                .and_then(|feature| feature.remote.as_ref())
                && remote.version.is_some()
                && remote.updated.is_some()
            {
                seen.insert(item.key.clone());
            }
        }
        let missing = keys
            .iter()
            .filter(|key| seen.insert((*key).clone()))
            .filter_map(|key| key.strip_prefix("video:"))
            .take(200)
            .map(str::to_owned)
            .collect::<Vec<_>>();
        let mut requests = stream::iter(missing)
            .map(|id| async move {
                let body = tokio::time::timeout(
                    Duration::from_millis(1200),
                    self.media_metadata(secret, &id),
                )
                .await
                .ok()?
                .ok()?;
                Self::progress_item(&body, Some(&id))
            })
            .buffer_unordered(3);
        let deadline = tokio::time::Instant::now() + Duration::from_secs(3);
        while let Ok(Some(result)) = tokio::time::timeout_at(deadline, requests.next()).await {
            items.extend(result);
        }
        Ok(items)
    }

    /// 按服务器路由获取元数据，不把原始响应传给界面。
    pub(crate) async fn media_metadata(&self, secret: &str, id: &str) -> Result<Value> {
        let user = identifier(&self.account)?;
        let id = identifier(id)?;
        let route = match self.kind {
            Kind::Jellyfin => format!("Items/{id}?UserId={user}"),
            _ => format!("Users/{user}/Items/{id}"),
        };
        let request = client()?.get(format!("{}{route}", self.endpoint));
        json_body(self.media_request(request, secret)).await
    }

    /// 只取片库已知的电影原名或剧级原名，在本地核验不同语言的发布名。
    pub async fn original_title(&self, secret: &str, key: &str) -> Result<String> {
        if !self.kind.is_media_server() {
            return Err("invalid".into());
        }
        let id = identifier(key.strip_prefix("video:").ok_or("invalid")?)?;
        let item = self.media_metadata(secret, id).await?;
        if item["Id"] != id {
            return Err("protocol".into());
        }
        let metadata = match item["Type"].as_str() {
            Some("Movie") => item,
            Some("Episode") => {
                let series_id = required(&item["SeriesId"])?;
                let series = self.media_metadata(secret, series_id).await?;
                if series["Type"] != "Series" || series["Id"] != series_id {
                    return Err("protocol".into());
                }
                series
            }
            _ => return Err("missing".into()),
        };
        Ok(required(&metadata["OriginalTitle"])?.to_owned())
    }

    /// 按需补齐单片简介和账户进度，不向前端传递原片路径或会话标识。
    pub async fn item_details(&self, secret: &str, key: &str) -> Result<(Feature, Vec<Version>)> {
        if !self.kind.is_media_server() {
            return Err("invalid".into());
        }
        let series = key.strip_prefix("series:");
        let id = identifier(
            series
                .or_else(|| key.strip_prefix("video:"))
                .ok_or("invalid")?,
        )?;
        let body = self.media_metadata(secret, id).await?;
        if body["Id"] != id || series.is_some() && body["Type"] != "Series" {
            return Err("protocol".into());
        }
        let mut versions = choose_version(&body, None)
            .map(|(_, list)| list)
            .unwrap_or_default();
        for version in &mut versions {
            if let Some(source) = body["MediaSources"]
                .as_array()
                .into_iter()
                .flatten()
                .find(|source| source["Id"] == version.id)
            {
                version.info = Some(media_info(&body, source));
            }
        }
        let mut feature = Feature::from_item(&body);
        feature.studios = display_names(&body["Studios"]);
        feature.countries = display_names(&body["ProductionLocations"]);
        feature.age_rating = display_text(&body["OfficialRating"]);
        feature.premiered =
            display_text(&body["PremiereDate"]).and_then(|date| date.get(..10).map(str::to_owned));
        feature.credits = body["People"]
            .as_array()
            .into_iter()
            .flatten()
            .filter_map(|person| {
                let director = match person["Type"].as_str()? {
                    "Director" => true,
                    "Actor" => false,
                    _ => return None,
                };
                Some(Credit {
                    name: required(&person["Name"]).ok()?.to_owned(),
                    role: person["Role"].as_str().unwrap_or_default().to_owned(),
                    director,
                    id: person["Id"]
                        .as_str()
                        .and_then(|id| identifier(id).ok())
                        .map(str::to_owned),
                    tag: person["PrimaryImageTag"]
                        .as_str()
                        .or_else(|| person["ImageTags"]["Primary"].as_str())
                        .and_then(|tag| identifier(tag).ok())
                        .map(str::to_owned),
                })
            })
            .take(60)
            .collect();
        Ok((feature, versions))
    }

    /// 仅向当前来源提交播放会话，禁止任意路径；拒绝把登录页面当作成功。
    pub async fn check_in(&self, secret: &str, event: &CheckIn) -> Result<()> {
        if !self.kind.is_media_server() {
            return Err("invalid".into());
        }
        let suffix = match event.event {
            "Start" => "",
            "Stop" => "/Stopped",
            "Pause" | "Unpause" | "TimeUpdate" => "/Progress",
            _ => return Err("invalid".into()),
        };
        let mut payload = json!({
            "ItemId": identifier(event.key.strip_prefix("video:").ok_or("invalid")?)?,
            "MediaSourceId": identifier(&event.version)?,
            "PlaySessionId": identifier(&event.session)?,
            "PositionTicks": (event.position * 10_000_000.0).round() as u64,
            "IsPaused": event.paused,
            "CanSeek": true,
            "PlayMethod": if event.transcoding { "Transcode" } else { "DirectPlay" }
        });
        if suffix == "/Progress" {
            payload["EventName"] = event.event.into();
        }
        let request = client()?
            .post(format!("{}Sessions/Playing{suffix}", self.endpoint))
            .timeout(Duration::from_secs(3))
            .json(&payload);
        let response = send(self.media_request(request, secret)).await?;
        if response
            .headers()
            .get("content-type")
            .is_some_and(|value| value.as_bytes().starts_with(b"text/html"))
        {
            return Err("protocol".into());
        }
        Ok(())
    }

    /// 仅生成标准同源图片请求，移动端可将实际传输绑定到获准的网络。
    pub fn artwork_request(
        &self,
        secret: &str,
        key: &str,
        wide: bool,
        tag: &str,
    ) -> Result<RequestBuilder> {
        if !self.kind.is_media_server() {
            return Err("invalid".into());
        }
        let id = identifier(key.rsplit(':').next().ok_or("invalid")?)?;
        let suffix = if wide { "Backdrop" } else { "Primary" };
        let request = client()?
            .get(format!("{}Items/{id}/Images/{suffix}", self.endpoint))
            .query(&[
                ("tag", identifier(tag)?),
                ("maxWidth", if wide { "1600" } else { "420" }),
                ("quality", "90"),
            ]);
        Ok(self.media_request(request, secret))
    }

    /// 查询当前作品的艺术字标题；飞牛优先取原生字标，再回退兼容图片目录。
    pub async fn logo_tag(&self, secret: &str, key: &str) -> Result<Option<Logo>> {
        if !self.kind.is_media_server() {
            return Err("invalid".into());
        }
        let (series, id) = match key.strip_prefix("series:") {
            Some(id) => (true, identifier(id)?),
            None => (
                false,
                identifier(key.strip_prefix("video:").ok_or("invalid")?)?,
            ),
        };
        #[cfg(feature = "desktop")]
        if self.kind == Kind::Fn {
            let native = if series {
                crate::fnos::native_logo_path(self, secret, id)
                    .await
                    .ok()
                    .flatten()
            } else {
                let guid = match self.media_metadata(secret, id).await {
                    Ok(body) => movie_source_id(&body).map(str::to_owned),
                    Err(_) => None,
                };
                match guid {
                    Some(guid) => crate::fnos::native_logo_path(self, secret, &guid)
                        .await
                        .ok()
                        .flatten(),
                    None => None,
                }
            };
            if let Some(path) = native {
                return Ok(Some(Logo {
                    tag: crate::fnos::artwork_tag(&path),
                    native: Some(path),
                }));
            }
        }
        let route = format!("{}Items/{id}/Images", self.endpoint);
        let images = json_body(self.media_request(client()?.get(route), secret)).await?;
        Ok(listed_logo(&images).map(|tag| Logo { tag, native: None }))
    }

    /// 读取字标图片；原生路径与兼容接口都不接受任意 URL 或未校验内容。
    pub async fn logo(&self, secret: &str, key: &str, logo: &Logo) -> Result<Vec<u8>> {
        #[cfg(feature = "desktop")]
        if let Some(path) = &logo.native {
            let request = crate::fnos::native_image_request(self, secret, path)?;
            return checked_artwork(document(request).await?);
        }
        let id = identifier(key.rsplit(':').next().ok_or("invalid")?)?;
        let mut request = client()?
            .get(format!("{}Items/{id}/Images/Logo", self.endpoint))
            .query(&[("maxWidth", "960"), ("quality", "90")]);
        if logo.tag != "~" {
            request = request.query(&[("tag", identifier(&logo.tag)?)]);
        }
        checked_artwork(document(self.media_request(request, secret)).await?)
    }

    /// 限于当前服务器的标准图片接口，拒绝 HTML、SVG 和无法识别的响应。
    pub async fn artwork(&self, secret: &str, key: &str, wide: bool, tag: &str) -> Result<Vec<u8>> {
        #[cfg(feature = "desktop")]
        if self.kind == Kind::Dlna {
            if wide {
                return Err("missing".into());
            }
            return dlna::artwork(self, key, tag).await;
        }
        let data = document(self.artwork_request(secret, key, wide, tag)?).await?;
        checked_artwork(data)
    }

    /// 仅在开始播放后查询 WebDAV 同目录字幕，不扫描整个服务器。
    pub async fn dav_subtitles(&self, secret: &str, key: &str) -> Result<Vec<Sidecar>> {
        if self.kind != Kind::Dav {
            return Ok(Vec::new());
        }
        let url = dav_url(&self.endpoint, key)?;
        let parent = url.join(".").map_err(|_| "invalid")?;
        let name = percent_decode_str(url.path())
            .decode_utf8()
            .map_err(|_| "invalid")?;
        let stem = Path::new(name.as_ref())
            .file_stem()
            .and_then(|value| value.to_str())
            .ok_or("invalid")?;
        let request = client()?
            .request(Method::from_bytes(b"PROPFIND").unwrap(), parent.clone())
            .header("Depth", "1")
            .header("Content-Type", "application/xml")
            .body(r#"<propfind xmlns="DAV:"><prop><resourcetype/></prop></propfind>"#);
        let xml = document(with_auth(request, secret)).await?;
        let list: Listing = quick_xml::de::from_reader(xml.as_slice()).map_err(|_| "protocol")?;
        Ok(list
            .response
            .iter()
            .filter_map(|resource| dav_sidecar(&parent, stem, &resource.href))
            .take(32)
            .collect())
    }

    /// 只从来源实例自己的主机下载字幕；返回的临时文件与播放会话共存。
    pub async fn materialize(&self, secret: &str, sidecar: &Sidecar) -> Result<NamedTempFile> {
        let base = endpoint(&self.endpoint, true)?;
        for url in &sidecar.urls {
            if base.origin() != url.origin() {
                return Err("invalid".into());
            }
            let request = client()?.get(url.clone());
            let authorized = match self.kind {
                #[cfg(feature = "desktop")]
                Kind::Dlna => request,
                _ if !url.path().starts_with(base.path()) => return Err("invalid".into()),
                Kind::Fn | Kind::Emby | Kind::Jellyfin => self.media_request(request, secret),
                Kind::Dav => with_auth(request, secret),
                _ => return Err("invalid".into()),
            };
            let Ok(data) = document(authorized).await else {
                continue;
            };
            let prefix = String::from_utf8_lossy(&data[..data.len().min(512)]).to_ascii_lowercase();
            if data.is_empty()
                || data.len() > 4 * 1024 * 1024
                || prefix.contains("<html")
                || prefix.contains("<!doctype")
            {
                continue;
            }
            let mut file = Builder::new()
                .prefix("waveflow-")
                .suffix(&format!(".{}", sidecar.format))
                .tempfile()
                .map_err(|_| "storage")?;
            file.write_all(&data).map_err(|_| "storage")?;
            return Ok(file);
        }
        Err("missing".into())
    }

    /// 播放与只读能力检查使用相同的 GET 描述，不请求媒体流。
    pub(crate) async fn playback_info(&self, secret: &str, id: &str) -> Result<Value> {
        let id = identifier(id)?;
        let request = client()?
            .get(format!("{}Items/{id}/PlaybackInfo", self.endpoint))
            .query(&[("UserId", &self.account)]);
        json_body(self.media_request(request, secret)).await
    }

    /// 点击播放时才解析原片。飞牛的影片 ID 与媒体源 ID 不可混用。
    pub async fn resolve(&self, secret: &str, key: &str, version: Option<&str>) -> Result<Target> {
        let http = client()?;
        let request = match self.kind {
            Kind::Local => {
                let root = self.endpoint.clone();
                let key = key.to_owned();
                return tokio::task::spawn_blocking(move || local_target(&root, &key))
                    .await
                    .map_err(|_| "storage")?;
            }
            Kind::Fn | Kind::Emby | Kind::Jellyfin => {
                let id = key.strip_prefix("video:").ok_or("invalid")?;
                let body = self.playback_info(secret, id).await?;
                let (selected, mut versions) = choose_version(&body, version)?;
                if matches!(self.kind, Kind::Emby | Kind::Jellyfin) {
                    for entry in &mut versions {
                        if entry.active && entry.session.is_none() {
                            entry.session = Some(Uuid::new_v4().simple().to_string());
                        }
                    }
                }
                let source = required(&selected["Id"])?;
                let subtitles = fn_subtitles(&self.endpoint, id, selected);
                let mut stream = self
                    .media_request(
                        http.get(format!("{}Videos/{id}/stream", self.endpoint)),
                        secret,
                    )
                    .query(&[("Static", "true"), ("MediaSourceId", source)]);
                if matches!(self.kind, Kind::Emby | Kind::Jellyfin)
                    && let Some(session) = versions
                        .iter()
                        .find(|entry| entry.active)
                        .and_then(|entry| entry.session.as_deref())
                {
                    stream = stream.query(&[("PlaySessionId", session)]);
                }
                return Ok(Target::Network(Box::new(stream), subtitles, versions));
            }
            Kind::Dav => with_auth(http.get(dav_url(&self.endpoint, key)?), secret),
            #[cfg(feature = "desktop")]
            Kind::Dlna => return dlna::resolve(self, key).await,
            Kind::Http => http.get(&self.endpoint),
        };
        Ok(Target::Network(Box::new(request), Vec::new(), Vec::new()))
    }
}

/// 字标引用只把不透明版本号交给前端，飞牛原生路径保留在后端。
#[derive(Clone, Debug)]
pub struct Logo {
    pub tag: String,
    pub native: Option<String>,
}

/// 电影的字标按首个媒体源标识读取，与兼容条目 ID 区分开。
fn movie_source_id(body: &Value) -> Option<&str> {
    body["MediaSources"]
        .as_array()
        .into_iter()
        .flatten()
        .find_map(|entry| identifier(entry["Id"].as_str()?).ok())
}

/// 只接受标为 Logo 的图片条目，忽略海报、背景和无效版本号。
fn listed_logo(images: &Value) -> Option<String> {
    images.as_array()?.iter().find_map(|image| {
        if image["ImageType"] != "Logo" {
            return None;
        }
        match image.get("ImageTag").or_else(|| image.get("Tag")) {
            Some(tag) => identifier(tag.as_str()?).ok().map(str::to_owned),
            None => Some("~".to_owned()),
        }
    })
}

/// 统一校验封面文件头，拒绝伪装成图片的文档与脚本。
pub(crate) fn checked_artwork(data: Vec<u8>) -> Result<Vec<u8>> {
    if data.starts_with(&[255, 216, 255])
        || data.starts_with(b"\x89PNG\r\n\x1a\n")
        || (data.starts_with(b"RIFF") && data.get(8..12) == Some(b"WEBP"))
    {
        return Ok(data);
    }
    Err("protocol".into())
}

/// 验证最终路径位于来源根目录内，拒绝越界链接和父目录跳转。
pub(crate) fn local_path(root: &str, key: &str) -> Result<std::path::PathBuf> {
    let root = Path::new(root).canonicalize().map_err(|_| "missing")?;
    let path = root.join(key).canonicalize().map_err(|_| "missing")?;
    if !path.starts_with(&root) {
        return Err("invalid".into());
    }
    Ok(path)
}

/// 只列出一级目录和支持的视频，跳过无权限及符号链接。
fn local_items(root: &str, key: &str) -> Result<Vec<Item>> {
    let directory = local_path(root, key)?;
    let mut items = Vec::new();
    for entry in fs::read_dir(&directory).map_err(|_| "missing")?.flatten() {
        let Ok(kind) = entry.file_type() else {
            continue;
        };
        if !kind.is_dir() && (!kind.is_file() || !local_media(&entry.path())) {
            continue;
        }
        let name = entry.file_name().to_string_lossy().into_owned();
        let child = Path::new(key).join(&name);
        #[cfg(feature = "desktop")]
        if kind.is_dir() && crate::disc::index(&entry.path()).is_some() {
            let title = directory
                .file_name()
                .unwrap_or_else(|| "Blu-ray".as_ref())
                .to_string_lossy();
            items.push(Item {
                feature: None,
                key: child.join("index.bdmv").to_string_lossy().into_owned(),
                name: title.into_owned(),
                folder: false,
                detail: "Blu-ray".into(),
            });
            continue;
        }
        items.push(Item {
            feature: None,
            key: child.to_string_lossy().into_owned(),
            name,
            folder: kind.is_dir(),
            detail: String::new(),
        });
    }
    items.sort_by_key(|item| (!item.folder, item.name.to_lowercase()));
    Ok(items)
}

/// 匿名 WebDAV 不发送空授权头。
fn with_auth(request: RequestBuilder, secret: &str) -> RequestBuilder {
    if secret.is_empty() {
        return request;
    }
    request.header("Authorization", secret)
}

/// 请求前重新验证 DAV 的来源与路径，防止服务端链接把凭据带往其他主机。
fn dav_url(root: &str, key: &str) -> Result<Url> {
    let base = endpoint(root, true)?;
    let target = base.join(key).map_err(|_| "invalid")?;
    let clean = endpoint(target.as_str(), false)?;
    if clean.origin() != base.origin() || !clean.path().starts_with(base.path()) {
        return Err("invalid".into());
    }
    Ok(clean)
}

#[derive(Deserialize)]
struct Listing {
    #[serde(default)]
    response: Vec<Resource>,
}

#[derive(Deserialize)]
struct Resource {
    href: String,
    #[serde(default)]
    propstat: Vec<Properties>,
}

#[derive(Deserialize)]
struct Properties {
    prop: Property,
}

#[derive(Deserialize)]
struct Property {
    resourcetype: Option<ResourceType>,
}

#[derive(Deserialize)]
struct ResourceType {
    collection: Option<()>,
}

/// 过滤当前目录自身和站外资源；只解码显示名称，保留可请求的原始路径。
fn dav_items(base: &Url, xml: &[u8]) -> Result<Vec<Item>> {
    let response: Listing = quick_xml::de::from_reader(xml).map_err(|_| "protocol")?;
    let mut items = Vec::new();
    for entry in response.response {
        let Ok(mut url) = dav_url(base.as_str(), &entry.href) else {
            continue;
        };
        if url.path().trim_end_matches('/') == base.path().trim_end_matches('/') {
            continue;
        }
        let folder = url.path().ends_with('/')
            || entry.propstat.iter().any(|stat| {
                stat.prop
                    .resourcetype
                    .as_ref()
                    .is_some_and(|kind| kind.collection.is_some())
            });
        if folder && !url.path().ends_with('/') {
            url.path_segments_mut().map_err(|_| "invalid")?.push("");
        }
        let part = url
            .path()
            .trim_end_matches('/')
            .rsplit('/')
            .next()
            .unwrap_or_default();
        let name = percent_decode_str(part).decode_utf8_lossy().into_owned();
        if folder || media(Path::new(&name)) {
            items.push(Item {
                feature: None,
                key: url.path().into(),
                name,
                folder,
                detail: String::new(),
            });
        }
    }
    items.sort_by_key(|item| (!item.folder, item.name.to_lowercase()));
    Ok(items)
}

#[cfg(test)]
mod tests {
    use super::*;
    #[cfg(feature = "desktop")]
    use axum::{Json, Router, routing::get};
    #[cfg(feature = "desktop")]
    use tokio::net::TcpListener;

    /// 第二页含重复和不展示的条目，末页不足一页，海报必须与保留下来的影片逐一对应。
    #[cfg(feature = "desktop")]
    #[tokio::test]
    async fn directory_metadata_survives_page_filtering() {
        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let source = Source {
            id: "fixture".into(),
            name: "fixture".into(),
            account: "test".into(),
            endpoint: format!("http://{}/", listener.local_addr().unwrap()),
            secured: false,
            kind: Kind::Jellyfin,
        };
        let router = Router::new().route(
            "/Items",
            get(|query: axum::extract::Query<std::collections::HashMap<String, String>>| async move {
                let start = query.get("StartIndex").map_or(0, |value| value.parse::<usize>().unwrap());
                let limit = query["Limit"].parse::<usize>().unwrap();
                let rows = (start..(start + limit).min(1003))
                    .map(|index| json!({
                        "Type": if index == 235 { "Audio" } else { "Movie" },
                        "Id": if index == 200 { "199".to_string() } else { index.to_string() },
                        "Name": format!("电影 {index}"),
                        "ImageTags": {"Primary": format!("tag{index}")}
                    }))
                    .collect::<Vec<_>>();
                Json(json!({"TotalRecordCount":1003,"Items":rows}))
            }),
        );
        let server = tokio::spawn(async move { axum::serve(listener, router).await.unwrap() });
        let items = source.media_items("", "folder:films").await.unwrap();
        server.abort();
        assert_eq!(items.len(), 1001);
        let expected = (0..1003).filter(|index| !matches!(index, 200 | 235));
        for (item, index) in items.iter().zip(expected) {
            assert_eq!(item.key, format!("video:{index}"));
            let feature = item.feature.as_ref().unwrap();
            assert_eq!(feature.tags[0], format!("tag{index}"));
        }
    }

    /// 从真实的目录解析入口验证，不能在连播判重之前丢掉同集的其他剪辑或番外。
    #[cfg(feature = "desktop")]
    #[tokio::test]
    async fn episode_identity() {
        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let endpoint = format!("http://{}/", listener.local_addr().unwrap());
        let router = Router::new().route(
            "/Shows/show/Episodes",
            get(|| async {
                Json(json!({"TotalRecordCount":3,"Items":[
                    {"Type":"Episode","Id":"one","IndexNumber":2,"Name":"海风"},
                    {"Type":"Episode","Id":"two","IndexNumber":2,"Name":"海风"},
                    {"Type":"Episode","Id":"extra","IndexNumber":2,"Name":"番外：海风"}
                ]}))
            }),
        );
        let server = tokio::spawn(async move { axum::serve(listener, router).await.unwrap() });
        for kind in [Kind::Jellyfin, Kind::Emby, Kind::Fn] {
            let source = Source {
                id: "fixture".into(),
                name: "fixture".into(),
                account: "test".into(),
                endpoint: endpoint.clone(),
                secured: false,
                kind,
            };
            let rows = source.media_items("", "season:show:s1").await.unwrap();
            let keys: Vec<_> = rows.iter().map(|item| item.key.as_str()).collect();
            assert_eq!(keys, ["video:one", "video:two", "video:extra"]);
        }
        server.abort();
    }

    /// 只传播已校验的电影编号，不将剧集、损坏数据或其他服务字段送入归组逻辑。
    #[test]
    fn movie_identifiers() {
        let mut item = serde_json::json!({"Type":"Movie","ProviderIds":{
            "IMDb":"tt1234567","Tmdb":32,"Other":"ignored"
        }});
        let ids = Feature::from_item(&item).movie_ids.unwrap();
        assert_eq!(ids.imdb.as_deref(), Some("tt1234567"));
        assert_eq!(ids.tmdb, Some(32));
        item["CollectionName"] = serde_json::json!("Harbour");
        assert_eq!(
            Feature::from_item(&item).film_set.as_deref(),
            Some("Harbour")
        );
        item["Type"] = serde_json::json!("Series");
        let series = Feature::from_item(&item);
        assert_eq!(series.show_ids, Some(ids));
        assert!(series.movie_ids.is_none() && series.film_set.is_none());
        item["Type"] = serde_json::json!("Episode");
        assert!(Feature::from_item(&item).show_ids.is_none());
        assert!(Feature::from_item(&item).movie_ids.is_none());
        assert!(MovieIds::parse([("imdb", "tt0000000"), ("tmdb", "0")]).is_none());
        assert!(MovieIds::parse([("imdb", "tt1234567/path"), ("tmdb", "-7")]).is_none());
        assert!(MovieIds::parse([("tmdb", "32"), ("Tmdb", "78")]).is_none());
    }

    /// 续播列表支持独立单集；错片、整剧、无明确版本的多版本记录一律跳过。
    #[cfg(feature = "desktop")]
    #[test]
    fn progress_shelf_items() {
        let mut episode = json!({
            "Id":"ep2","Type":"Episode","SeriesId":"show","SeasonId":"season1",
            "Name":"Alpha","IndexNumber":2,"RunTimeTicks":300000000,
            "UserData":{"PlaybackPositionTicks":70000000}
        });
        let entry = Source::progress_item(&episode, None).unwrap();
        assert_eq!(entry.detail, "#02");
        assert_eq!(
            entry.feature.unwrap().season_key.as_deref(),
            Some("season:show:season1")
        );
        assert!(Source::progress_item(&episode, Some("ep3")).is_none());
        episode["Type"] = json!("Series");
        assert!(Source::progress_item(&episode, None).is_none());
        episode["Type"] = json!("Movie");
        episode["MediaSources"] = json!([{"Id":"first"},{"Id":"second"}]);
        assert!(Source::progress_item(&episode, None).is_none());
        episode["UserData"] = json!({"Played":true,"MediaSourceId":"first"});
        assert!(
            Source::progress_item(&episode, Some("ep2"))
                .unwrap()
                .feature
                .unwrap()
                .remote
                .unwrap()
                .finished
        );
    }

    /// 剧名和季号与显示标题分开取，单个文件或普通目录不展示堆叠。
    #[test]
    fn series_context() {
        let episode = Feature::from_item(
            &json!({"Type":"Episode","SeriesName":"Sample","ParentIndexNumber":3,"Name":"#02"}),
        );
        assert_eq!(episode.series_name.as_deref(), Some("Sample"));
        assert_eq!(episode.season_number, Some(3));
        for (kind, count, expected) in [
            ("Series", 1, None),
            ("Series", 5, Some(5)),
            ("Folder", 9, None),
        ] {
            assert_eq!(
                Feature::from_item(&json!({"Type":kind,"ChildCount":count})).parts,
                expected
            );
        }
    }

    /// 影片优先使用年份，集号零仍是有效的特别篇编号。
    #[test]
    fn display_year_or_episode() {
        let item = json!({"IndexNumber":0, "ProductionYear":2014, "PremiereDate":"2015-02-03"});
        assert_eq!(item_detail(&item, "Movie"), "2014");
        assert_eq!(item_detail(&item, "Episode"), "#00");
        assert_eq!(
            item_detail(&json!({"PremiereDate":"2020-02-03"}), "Series"),
            "2020"
        );
        assert_eq!(item_detail(&json!({"ProductionYear":0}), "Movie"), "");
    }

    /// 验证时间单位、多版本归属以及播放会话不进入 WebView。
    #[test]
    fn remote_progress_is_version_scoped() {
        let mut body = json!({
            "MediaSources":[{"Id":"A","RunTimeTicks":900_000_000}],"PlaySessionId":"hidden","Genres":["Drama"],
            "RunTimeTicks":90_000_000,"UserData":{"PlaybackPositionTicks":123_400_000}
        });
        let feature = Feature::from_item(&body);
        assert_eq!(feature.genres, ["Drama"]);
        let remote = feature.remote.unwrap();
        assert_eq!(remote.position, 12);
        assert_eq!(remote.duration, 90.0);
        assert_eq!(remote.version.as_deref(), Some("A"));
        body["UserData"] = json!({"Played":true});
        assert!(RemoteProgress::parse(&body).unwrap().finished);
        body["MediaSources"] = json!([{"Id":"B"},{"Id":"A"}]);
        assert!(RemoteProgress::parse(&body).is_none());
        let (_, versions) = choose_version(&body, None).unwrap();
        assert!(!serde_json::to_string(&versions).unwrap().contains("hidden"));
    }

    /// 不向界面暴露服务器原路径、会话、其他版本轨道或直链。
    #[test]
    fn safe_media_info() {
        let body = json!({"MediaSources":[{"Id":"A"},{"Id":"B"}],"Path":"C:\\Media\\other.mkv",
            "MediaStreams":[{"Type":"Audio","Codec":"aac"}]});
        let source = json!({"Path":"/volume1/private/Harbour.mkv","MediaStreams":[
            {"Type":"Video","BitDepth":10,"VideoRangeType":"HDR10","RealFrameRate":23.976},
            {"Type":"Audio","Language":"eng","Codec":"truehd","ChannelLayout":"7.1","SampleRate":48000},
            {"Type":"Subtitle","DisplayTitle":"中文"}]});
        let info = media_info(&body, &source);
        assert_eq!(info.filename.as_deref(), Some("Harbour.mkv"));
        assert_eq!(info.bit_depth, Some(10));
        assert_eq!(info.range.as_deref(), Some("HDR10"));
        assert_eq!(info.audio, ["eng · TRUEHD · 7.1 · 48 kHz"]);
        assert_eq!(info.subtitles, ["中文"]);
        let other = media_info(
            &body,
            &json!({"Path":"https://example.org/video?key=private"}),
        );
        assert!(other.filename.is_none() && other.audio.is_empty());
        assert_eq!(
            display_names(&json!([{"Name":"Studio A"},"Studio A","Studio B"])),
            ["Studio A", "Studio B"]
        );
    }

    /// 只转交无凭据的画质参数，视频轨提供编码，优先读整个媒体源的码率。
    #[test]
    fn version_metadata() {
        let body = json!({"MediaSources":[{"Id":"A","Bitrate":8560000,"MediaStreams":[
            {"Type":"Audio","Codec":"aac"},{"Type":"Video","Width":3840,"Height":1920,"Codec":"hevc","BitRate":8000000}
        ]}]});
        let (_, versions) = choose_version(&body, None).unwrap();
        let first = &versions[0];
        assert_eq!((first.width, first.height), (Some(3840), Some(1920)));
        assert_eq!(first.bitrate, Some(8560000));
        assert_eq!(first.codec.as_deref(), Some("HEVC"));
    }

    /// 版本列表顺序变更后仍应按 ID 选中；缺失时回退并返回真实选中状态。
    #[test]
    fn stable_version_selection() {
        let body = json!({"MediaSources":[{"Id":"A"},{"Id":"B","DisplayTitle":"Director"}]});
        let (selected, versions) = choose_version(&body, Some("B")).unwrap();
        assert_eq!(selected["Id"], "B");
        assert!(versions[1].active && !versions[0].active);
        assert_eq!(choose_version(&body, Some("removed")).unwrap().0["Id"], "A");
        assert!(choose_version(&json!({"MediaSources":[]}), None).is_err());
    }

    /// 同前缀不同集号、非字幕文件和跨站路径都不能纳入候选。
    #[test]
    fn dav_subtitles_bound_to_video() {
        let root = endpoint("https://example.org/dav/", true).unwrap();
        let sidecar = dav_sidecar(&root, "S01E1", "S01E1.zh-Hans.srt").unwrap();
        assert_eq!(sidecar.lang, "zh-hans");
        for href in [
            "S01E10.zh.srt",
            "S01E1.nfo",
            "../S01E1.ass",
            "https://other.example/S01E1.ass",
        ] {
            assert!(dav_sidecar(&root, "S01E1", href).is_none());
        }
    }

    /// 排除内嵌轨、图片轨和未标明类型的轨道，保留真实索引。
    #[test]
    fn external_text_only() {
        let body = json!({"Id":"stream-A","MediaStreams":[
            {"Type":"Subtitle","Index":1,"IsExternal":false,"Codec":"srt"},
            {"Type":"Subtitle","Index":2,"IsExternal":true,"Codec":"pgssub"},
            {"Type":"Subtitle","Index":8,"IsExternal":true,"Codec":"subrip","Language":"zho"}
        ]});
        let subtitles = fn_subtitles("https://example.org/api/", "film", &body);
        assert_eq!(subtitles.len(), 1);
        assert_eq!(
            subtitles[0].urls[0].path(),
            "/api/Videos/film/stream-A/Subtitles/8/0/Stream.srt"
        );
    }

    /// 同时覆盖命名空间、自身目录、编码、跨站过滤和返回无尾斜杠的集合。
    #[test]
    fn dav_directory() {
        let root = endpoint("https://example.org/library", true).unwrap();
        let xml = br#"<D:multistatus xmlns:D="DAV:">
        <D:response><D:href>/library/</D:href></D:response>
        <D:response><D:href>/library/S01</D:href><D:propstat><D:prop><D:resourcetype><D:collection/></D:resourcetype></D:prop></D:propstat></D:response>
        <D:response><D:href>/library/a%20b.MKV</D:href></D:response>
        <D:response><D:href>https://other.example/library/a.mp4</D:href></D:response>
        <D:response><D:href>/library/a.srt</D:href></D:response>
        </D:multistatus>"#;
        let items = dav_items(&root, xml).unwrap();
        assert_eq!(items.len(), 2);
        assert_eq!(items[0].key, "/library/S01/");
        assert_eq!(items[1].name, "a b.MKV");
        assert!(dav_url(root.as_str(), "../private").is_err());
        assert!(dav_url(root.as_str(), "//someone@example.org/library/").is_err());
    }

    /// 禁止将敏感查询参数、用户名密码和脚本地址写入本地来源配置。
    #[test]
    fn safe_address() {
        for value in [
            "https://user:pw@localhost",
            "http://localhost/?token=secret",
            "file:///tmp",
        ] {
            assert!(endpoint(value, false).is_err());
        }
    }

    /// 临时目录内只显示视频和目录，拒绝读取来源外的数据。
    #[test]
    fn local_scope() {
        let dir = tempfile::tempdir().unwrap();
        let root = dir.path().to_str().unwrap();
        fs::create_dir(dir.path().join("Season")).unwrap();
        fs::write(dir.path().join("a.mkv"), []).unwrap();
        fs::write(dir.path().join("a.txt"), []).unwrap();
        let items = local_items(root, "").unwrap();
        assert_eq!(items.len(), 2);
        assert!(items[0].folder);
        assert!(local_items(root, "..").is_err());
    }

    /// 原盘根目录作为来源时也应能直接选片，不允许从 BDMV 内部越出来源根。
    #[cfg(feature = "desktop")]
    #[test]
    fn disc_source() {
        let folder = tempfile::tempdir().unwrap();
        let root = folder.path().to_str().unwrap();
        let bdmv = folder.path().join("BDMV");
        fs::create_dir_all(bdmv.join("PLAYLIST")).unwrap();
        fs::create_dir_all(bdmv.join("STREAM")).unwrap();
        fs::write(bdmv.join("index.bdmv"), b"INDX0200").unwrap();
        let items = local_items(root, "").unwrap();
        assert_eq!(items.len(), 1);
        assert!(!items[0].folder);
        assert_eq!(items[0].detail, "Blu-ray");
        assert!(matches!(
            local_target(root, &items[0].key),
            Ok(Target::File(_))
        ));
        assert!(local_target(bdmv.to_str().unwrap(), "index.bdmv").is_err());
    }

    /// 只允许本地单行 HTTP 直链；扫描不展开文件，拒绝播放列表、认证信息和越界路径。
    #[cfg(feature = "desktop")]
    #[test]
    fn local_stream_links() {
        let folder = tempfile::tempdir().unwrap();
        let root = folder.path().to_str().unwrap();
        let key = "Film.STRM";
        let file = folder.path().join(key);
        fs::write(&file, "\u{feff}https://example.invalid/movie.mp4\r\n").unwrap();
        let items = local_items(root, "").unwrap();
        assert_eq!(items.len(), 1);
        assert_eq!(items[0].key, key);
        assert!(!media(&file));
        let Target::Network(request, _, _) = local_target(root, key).unwrap() else {
            panic!("expected a network stream");
        };
        let request = request.build().unwrap();
        assert_eq!(request.url().path(), "/movie.mp4");
        assert!(!request.headers().contains_key("authorization"));
        for bad in [
            "file:///movie.mp4",
            "https://example.invalid/movie.mp4\nhttp://example.invalid/second.mp4",
            "https://user@example.invalid/movie.mp4",
            "https://example.invalid/file?key=private",
            "http://example.invalid/list.m3u8",
            "http://example.invalid/folder/file.strm",
            "#EXTM3U\nhttps://example.invalid/movie.mp4",
            "http://example.invalid/movie.mkv|User-Agent=abc",
            "../movie.mkv",
        ] {
            fs::write(&file, bad).unwrap();
            assert!(local_target(root, key).is_err());
        }
        fs::write(&file, " ".repeat(16385)).unwrap();
        assert!(local_target(root, key).is_err());
        assert!(local_target(root, "..").is_err());
    }
}
