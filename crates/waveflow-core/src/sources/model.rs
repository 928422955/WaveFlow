use reqwest::{RequestBuilder, Url};
use serde::{Deserialize, Serialize};
use serde_json::Value;

#[derive(Clone, Serialize, Deserialize, PartialEq, Debug)]
#[serde(rename_all = "camelCase")]
pub enum Kind {
    Local,
    Fn,
    Emby,
    Jellyfin,
    Dav,
    #[cfg(any(feature = "desktop", feature = "mobile-streaming"))]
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
    pub(super) fn from_item(item: &Value, kind: &str) -> Option<Self> {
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

#[derive(Clone, Serialize)]
pub struct Sidecar {
    pub title: String,
    pub lang: String,
    pub forced: bool,
    pub(super) format: String,
    #[serde(skip)]
    pub(super) urls: Vec<Url>,
}

impl Sidecar {
    /// 原生下载器沿用来源生成的候选地址，不使用服务端提供的任意字幕路径。
    pub fn candidates(&self) -> &[Url] {
        &self.urls
    }
}

/// 字标引用只把不透明版本号交给前端，飞牛原生路径保留在后端。
#[derive(Clone, Debug)]
pub struct Logo {
    pub tag: String,
    pub native: Option<String>,
}

#[derive(Deserialize)]
pub(super) struct Listing {
    #[serde(default)]
    pub(super) response: Vec<Resource>,
}

#[derive(Deserialize)]
pub(super) struct Resource {
    pub(super) href: String,
    #[serde(default)]
    pub(super) propstat: Vec<Properties>,
}

#[derive(Deserialize)]
pub(super) struct Properties {
    pub(super) prop: Property,
}

#[derive(Deserialize)]
pub(super) struct Property {
    pub(super) resourcetype: Option<ResourceType>,
}

#[derive(Deserialize)]
pub(super) struct ResourceType {
    pub(super) collection: Option<()>,
}
