use super::http::{dav_url, identifier};
use super::model::*;
use crate::Result;
use percent_encoding::percent_decode_str;
use reqwest::Url;
use serde_json::Value;
use std::path::Path;

/// 只有季和集使用序号，电影的占位序号不能遮掉发行年份。
pub(super) fn item_detail(item: &Value, kind: &str) -> String {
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
pub(super) fn merge_episodes(items: Vec<Item>) -> Vec<Item> {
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
    pub(super) fn parse(item: &Value) -> Option<Self> {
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
pub(super) struct DirectoryMetadata {
    pending: Option<tokio::task::JoinHandle<Vec<Feature>>>,
}

#[cfg(feature = "desktop")]
impl DirectoryMetadata {
    /// 仅后台解析当前大页中已验证且去重的行，下一页网络请求仍然串行。
    pub(super) fn start(&mut self, body: Value, rows: Vec<usize>) {
        self.pending = Some(tokio::task::spawn_blocking(move || {
            let entries = &body["Items"];
            rows.into_iter()
                .map(|index| Feature::from_item(&entries[index]))
                .collect()
        }));
    }

    /// 写入下一批条目前按原始顺序补齐上一页，失败时不发布残缺目录。
    pub(super) async fn finish(&mut self, items: &mut [Item]) -> Result<()> {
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
    pub(super) fn from_item(item: &Value) -> Self {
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

/// 展示短文本，不把媒体地址、查询串和路径带到客户端。
pub(super) fn display_text(field: &Value) -> Option<String> {
    let text = field.as_str()?.trim();
    if text.is_empty() || text.len() > 256 || text.contains(['/', '\\', '?', '#']) {
        return None;
    }
    Some(text.to_owned())
}

/// 兼容纯文本及带 Name 的厂牌、地区列表，保留服务端顺序。
pub(super) fn display_names(field: &Value) -> Vec<String> {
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
pub(super) fn media_info(item: &Value, source: &Value) -> MediaInfo {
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
pub(super) fn fn_subtitles(root: &str, id: &str, source: &Value) -> Vec<Sidecar> {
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
pub(super) fn dav_sidecar(base: &Url, stem: &str, href: &str) -> Option<Sidecar> {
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

/// 电影的字标按首个媒体源标识读取，与兼容条目 ID 区分开。
pub(super) fn movie_source_id(body: &Value) -> Option<&str> {
    body["MediaSources"]
        .as_array()
        .into_iter()
        .flatten()
        .find_map(|entry| identifier(entry["Id"].as_str()?).ok())
}

/// 只接受标为 Logo 的图片条目，忽略海报、背景和无效版本号。
pub(super) fn listed_logo(images: &Value) -> Option<String> {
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

pub(super) fn dav_subtitles_from_xml(parent: &Url, stem: &str, xml: &[u8]) -> Result<Vec<Sidecar>> {
    let list: Listing = quick_xml::de::from_reader(xml).map_err(|_| "protocol")?;
    Ok(list
        .response
        .iter()
        .filter_map(|resource| dav_sidecar(parent, stem, &resource.href))
        .take(32)
        .collect())
}
