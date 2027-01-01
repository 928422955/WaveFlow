use crate::{
    Result,
    sources::{Credit, Feature, Item, MovieIds, local_media},
};
use regex::Regex;
use rusqlite::Connection;
use serde::{Deserialize, Serialize};
use std::{
    collections::HashMap,
    fs,
    io::Read,
    path::{Path, PathBuf},
    sync::LazyLock,
    time::UNIX_EPOCH,
};

static EPISODE: LazyLock<Regex> = LazyLock::new(|| {
    Regex::new(
    r"(?i)(?:^|[. _\-\[])(?:S(\d{1,3})[. _\-]*)?E(?:P)?[. _\-]*(\d{1,4})(?:\D|$)|第\s*(\d{1,4})\s*[集话話]").unwrap()
});
pub(super) static SEASON: LazyLock<Regex> = LazyLock::new(|| {
    Regex::new(
    r"(?i)(?:^|[. _\-\[])(?:S|Season[. _\-]*)(\d{1,3})(?:\D|$)|第\s*([一二三四五六七八九十\d]+)\s*季").unwrap()
});
static RELEASE: LazyLock<Regex> = LazyLock::new(|| {
    Regex::new(
    r"(?i)[. _\-\[(]+((?:19|20)\d{2}|480p|720p|1080[pi]|2160p|4320p|4k|8k|web[-. ]?dl|bluray|remux|uhd|hdr|x26[45]|hevc)(?:[^a-z0-9]|$)").unwrap()
});
static NUMBER: LazyLock<Regex> = LazyLock::new(|| Regex::new(r"^(\d{1,3})(?:$|[. _\-])").unwrap());
static SPECIAL: LazyLock<Regex> = LazyLock::new(|| {
    Regex::new(r"(?i)(?:^|[. _\-\[])(?:SP|Specials?|特别篇|特別篇|番外篇?)[. _\-]*(\d{1,3})(?:$|[. _\-\]])").unwrap()
});
pub(super) static SPECIAL_FOLDER: LazyLock<Regex> =
    LazyLock::new(|| Regex::new(r"(?i)^(?:specials?|特别篇|特別篇|番外篇?)$").unwrap());

#[derive(Serialize, Deserialize, Clone, Debug)]
pub struct Indexed {
    #[serde(default)]
    pub corrected: bool,
    pub title: String,
    pub year: Option<u16>,
    pub season: Option<u16>,
    pub episode: Option<u16>,
    pub item: Item,
}

#[derive(Serialize)]
pub struct Listing {
    pub entries: Vec<Indexed>,
    pub skipped: usize,
    pub updated: usize,
}

/// 解析常见的中文季序号与阿拉伯数字，未知格式保留为未识别。
fn ordinal(value: &str) -> Option<u16> {
    if let Ok(number) = value.parse() {
        return Some(number);
    }
    let digit = |part: &str| {
        "〇一二三四五六七八九"
            .chars()
            .position(|ch| part == ch.to_string())
            .map(|value| value as u16)
    };
    if let Some((left, right)) = value.split_once('十') {
        let tens = if left.is_empty() { 1 } else { digit(left)? };
        let units = if right.is_empty() { 0 } else { digit(right)? };
        return Some(10 * tens + units);
    }
    digit(value)
}

/// 截取标题并清理常见分隔符，不直接修改用户文件名。
fn title(name: &str, cut: usize) -> String {
    name[..cut]
        .trim_matches(['.', ' ', '-', '_', '[', '('])
        .replace(['.', '_'], " ")
        .split_whitespace()
        .collect::<Vec<_>>()
        .join(" ")
}

#[derive(Deserialize, Default)]
#[serde(default)]
pub(super) struct Info {
    title: String,
    originaltitle: String,
    sorttitle: String,
    actor: Vec<Actor>,
    director: Vec<String>,
    studio: Vec<String>,
    country: Vec<String>,
    mpaa: Option<String>,
    premiered: Option<String>,
    year: Option<u16>,
    plot: String,
    genre: Vec<String>,
    runtime: Option<u64>,
    rating: Option<f64>,
    imdbid: String,
    tmdbid: String,
    uniqueid: Vec<UniqueId>,
    set: FilmSet,
}

#[derive(Deserialize, Default)]
#[serde(default)]
struct Actor {
    name: String,
    role: String,
}

#[derive(Deserialize, Default)]
#[serde(default)]
struct FilmSet {
    name: String,
    #[serde(rename = "$text")]
    text: String,
}

#[derive(Deserialize, Default)]
#[serde(default)]
struct UniqueId {
    #[serde(rename = "@type")]
    provider: String,
    #[serde(rename = "$text")]
    value: String,
}

/// 读取同名 NFO 的受限文本字段，忽略超大、损坏或指向外部的文件。
pub(super) fn nfo(path: &Path) -> Option<Info> {
    let metadata = path.symlink_metadata().ok()?;
    if !metadata.is_file() || metadata.len() > 1024 * 1024 {
        return None;
    }
    let info: Info = quick_xml::de::from_reader(fs::read(path).ok()?.as_slice()).ok()?;
    if info.title.trim().is_empty() {
        return None;
    }
    Some(info)
}

/// 只解析当前 NFO 声明的唯一编号；调用方区分整剧与电影，不将单集编号上推。
pub(super) fn provider_ids(info: &Info) -> Option<MovieIds> {
    let named = [
        ("imdb", info.imdbid.as_str()),
        ("tmdb", info.tmdbid.as_str()),
    ];
    let unique = info
        .uniqueid
        .iter()
        .map(|entry| (entry.provider.as_str(), entry.value.as_str()));
    MovieIds::parse(named.into_iter().chain(unique))
}

/// 根据文件、季目录及父目录推断片名，不依靠一个文件夹只放一部电影的假设。
pub(super) fn identify(relative: &Path, sidecar: &Path) -> Indexed {
    let stem = relative.file_stem().unwrap_or_default().to_string_lossy();
    let captures = EPISODE.captures(&stem);
    let mut season = captures
        .as_ref()
        .and_then(|caps| caps.get(1))
        .and_then(|part| ordinal(part.as_str()));
    let mut episode = captures
        .as_ref()
        .and_then(|caps| caps.get(2).or(caps.get(3)))
        .and_then(|part| ordinal(part.as_str()));
    let mut cut = captures
        .as_ref()
        .and_then(|caps| caps.get(0))
        .map_or(stem.len(), |part| part.start());
    let mut year = None;
    if season.is_none()
        && episode.is_none()
        && let Some(extra) = SPECIAL.captures(&stem)
    {
        season = Some(0);
        episode = extra[1].parse().ok();
        cut = extra.get(0).unwrap().start();
    }
    if let Some(release) = RELEASE.captures(&stem) {
        cut = cut.min(release.get(0).unwrap().start());
        year = release[1]
            .parse::<u16>()
            .ok()
            .filter(|number| (1900..=2099).contains(number));
    }
    if let Some(info) = SEASON.captures(&stem) {
        cut = cut.min(info.get(0).unwrap().start());
        season = season.or_else(|| {
            info.get(1)
                .or(info.get(2))
                .and_then(|value| ordinal(value.as_str()))
        });
    }
    let mut name = title(&stem, cut);
    for parent in relative.ancestors().skip(1).take(3) {
        let Some(part) = parent.file_name() else {
            break;
        };
        let folder = part.to_string_lossy();
        if SPECIAL_FOLDER.is_match(&folder) && season.is_none_or(|number| number == 0) {
            season = Some(0);
            name.clear();
            continue;
        }
        if let Some(info) = SEASON.captures(&folder) {
            season = season.or_else(|| {
                info.get(1)
                    .or(info.get(2))
                    .and_then(|value| ordinal(value.as_str()))
            });
            let series = title(&folder, info.get(0).unwrap().start());
            if !series.is_empty() {
                name = series;
                break;
            }
            if season.is_some() {
                name = String::new();
            }
            continue;
        }
        if name.is_empty() && season.is_some() {
            name = title(&folder, folder.len());
            break;
        }
    }
    if season.is_some() && episode.is_none() {
        episode = NUMBER.captures(&stem).and_then(|caps| caps[1].parse().ok());
    }
    let info = if sidecar.as_os_str().is_empty() {
        Info::default()
    } else {
        nfo(sidecar).unwrap_or_default()
    };
    if season.is_none() && episode.is_none() && !info.title.is_empty() {
        name = info.title.clone();
        year = info.year.or(year);
    }
    if name.is_empty() {
        name = stem.into_owned();
    }
    let detail = match (season, episode) {
        (Some(season), Some(episode)) => format!("S{season:02}E{episode:02}"),
        (Some(season), None) => format!("S{season:02}"),
        (None, Some(episode)) => format!("E{episode:02}"),
        _ => year.map(|date| date.to_string()).unwrap_or_default(),
    };
    let movie_ids = if season.is_none() && episode.is_none() {
        provider_ids(&info)
    } else {
        None
    };
    Indexed {
        corrected: false,
        title: name,
        year,
        season,
        episode,
        item: Item {
            feature: (!info.title.is_empty()).then_some(Feature {
                aliases: [info.originaltitle, info.sorttitle]
                    .into_iter()
                    .filter(|name| !name.trim().is_empty() && name.len() <= 360)
                    .collect(),
                movie_ids,
                credits: info
                    .director
                    .into_iter()
                    .map(|name| (name, String::new(), true))
                    .chain(
                        info.actor
                            .into_iter()
                            .map(|actor| (actor.name, actor.role, false)),
                    )
                    .filter(|(name, _, _)| !name.trim().is_empty())
                    .take(60)
                    .map(|(name, role, director)| Credit {
                        name,
                        role,
                        director,
                        id: None,
                        tag: None,
                    })
                    .collect(),
                studios: info.studio,
                countries: info.country,
                age_rating: info.mpaa,
                premiered: info.premiered,
                film_set: [info.set.name, info.set.text]
                    .into_iter()
                    .map(|name| name.trim().to_owned())
                    .find(|name| {
                        season.is_none()
                            && episode.is_none()
                            && !name.is_empty()
                            && name.len() <= 512
                    }),
                overview: info.plot,
                genres: info.genre,
                rating: info.rating,
                minutes: info.runtime,
                ..Feature::default()
            }),
            key: relative.to_string_lossy().into_owned(),
            name: if episode.is_some() && !info.title.is_empty() {
                info.title
            } else {
                relative
                    .file_name()
                    .unwrap_or_default()
                    .to_string_lossy()
                    .into_owned()
            },
            folder: false,
            detail,
        },
    }
}

/// 仅使用大小和修改时间做增量判断，不读取影片内容。
pub(super) fn signature(path: &Path) -> String {
    let Ok(meta) = path.symlink_metadata() else {
        return "-".into();
    };
    stamp_for(&meta)
}

/// 复用枚举目录时已经得到的文件属性，避免 Windows 共享上的额外往返。
pub(super) fn stamp_for(meta: &fs::Metadata) -> String {
    let stamp = meta
        .modified()
        .ok()
        .and_then(|value| value.duration_since(UNIX_EPOCH).ok())
        .map(|value| value.as_nanos())
        .unwrap_or_default();
    format!("{}:{stamp}", meta.len())
}

/// 使用同名海报和背景图；仅单影片目录允许通用 poster、fanart 文件。
pub(super) fn artwork_paths(
    video: &Path,
    single: bool,
    extras: &HashMap<String, PathBuf>,
) -> [Option<String>; 2] {
    let parent = video.parent().unwrap_or(Path::new(""));
    let stem = video.file_stem().unwrap_or_default().to_string_lossy();
    ["poster", "fanart"].map(|kind| {
        let mut names = vec![format!("{stem}-{kind}")];
        if kind == "poster" {
            names.push(stem.to_string());
        }
        if single {
            names.push(kind.into());
        }
        for base in names {
            for extension in ["jpg", "png", "jpeg", "webp"] {
                let key = parent
                    .join(format!("{base}.{extension}"))
                    .to_string_lossy()
                    .to_lowercase();
                if let Some(path) = extras.get(&key) {
                    return Some(format!(
                        "local:{}:{}",
                        signature(path),
                        path.file_name()?.to_string_lossy()
                    ));
                }
            }
        }
        None
    })
}

/// 本地图片必须与影片同目录且位于来源根目录内，不接受任意路径或超大文件。
pub fn read_art(root: &str, key: &str, tag: &str) -> Result<Vec<u8>> {
    let video = crate::sources::local_path(root, key)?;
    let name = tag.splitn(4, ':').nth(3).ok_or("invalid")?;
    if !local_media(&video) || name.contains(['/', '\\', ':']) {
        return Err("invalid".into());
    }
    let parent = if let Some(folder) = crate::disc::root(&video) {
        if !folder.starts_with(Path::new(root).canonicalize().map_err(|_| "missing")?) {
            return Err("invalid".into());
        }
        folder
    } else {
        video.parent().ok_or("invalid")?
    };
    read_picture(&parent.join(name))
}

/// 文件头和大小都需通过检查，读取期间增长也不能突破上限。
fn read_picture(file: &Path) -> Result<Vec<u8>> {
    const LIMIT: u64 = 16 * 1024 * 1024;
    let ext = file
        .extension()
        .unwrap_or_default()
        .to_string_lossy()
        .to_ascii_lowercase();
    let meta = file.symlink_metadata().map_err(|_| "missing")?;
    if !meta.is_file()
        || meta.len() > LIMIT
        || !matches!(ext.as_str(), "png" | "jpg" | "jpeg" | "webp")
    {
        return Err("invalid".into());
    }
    let mut bytes = Vec::with_capacity(meta.len() as usize);
    fs::File::open(file)
        .map_err(|_| "missing")?
        .take(LIMIT + 1)
        .read_to_end(&mut bytes)
        .map_err(|_| "missing")?;
    if bytes.len() as u64 > LIMIT {
        return Err("invalid".into());
    }
    crate::sources::checked_artwork(bytes)
}

/// 选图和再次读取都限制解码尺寸，防止替换为超大图片。
pub(super) fn selected_picture(path: &Path) -> Result<Vec<u8>> {
    let bytes = read_picture(path)?;
    let size = imagesize::blob_size(&bytes).map_err(|_| "invalid")?;
    if !(1..=8192).contains(&size.width)
        || !(1..=8192).contains(&size.height)
        || size.width * size.height > 24_000_000
    {
        return Err("invalid".into());
    }
    Ok(bytes)
}

/// 写入时分类：损坏的 JSON 为 -1，仅供搜索的单集等为 0，电影和整剧为 1。
pub(crate) const LIBRARY_CLASS: &str = "CASE WHEN NOT json_valid(item) THEN -1
    WHEN parent NOT LIKE 'season:%' AND (json_extract(item,'$.folder')=0 OR media LIKE 'series:%')
    AND json_extract(item,'$.key')=media THEN 1 ELSE 0 END";

/// 打开独立索引连接，失败时保留直接浏览和播放能力。
pub(crate) fn database(path: PathBuf) -> Result<Connection> {
    let connection = Connection::open(path).map_err(|_| "storage")?;
    connection
        .execute_batch(&format!(
            "PRAGMA journal_mode=WAL;
        CREATE TABLE IF NOT EXISTS videos (
            source TEXT NOT NULL, path TEXT NOT NULL, stamp TEXT NOT NULL,
            metadata TEXT NOT NULL, PRIMARY KEY (source,path)
        );
        CREATE TABLE IF NOT EXISTS public_metadata (
            source TEXT PRIMARY KEY, provider TEXT NOT NULL
        );
        CREATE TABLE IF NOT EXISTS opening_audio (
            source TEXT NOT NULL, path TEXT NOT NULL, stamp TEXT NOT NULL,
            signature BLOB NOT NULL, PRIMARY KEY (source,path)
        );
        CREATE TABLE IF NOT EXISTS matches (
            source TEXT NOT NULL, identity TEXT NOT NULL, data TEXT NOT NULL,
            PRIMARY KEY (source,identity)
        );
        CREATE TABLE IF NOT EXISTS corrections (
            source TEXT NOT NULL, path TEXT NOT NULL, title TEXT NOT NULL, year INTEGER,
            PRIMARY KEY (source,path)
        );
        CREATE VIEW IF NOT EXISTS effective_videos AS
            SELECT videos.source,videos.path,videos.metadata,corrections.title,corrections.year
            FROM videos LEFT JOIN corrections USING(source,path);
        CREATE TABLE IF NOT EXISTS shelf (
            seq INTEGER PRIMARY KEY AUTOINCREMENT, source TEXT NOT NULL,
            media TEXT NOT NULL, version TEXT NOT NULL, pinned INTEGER NOT NULL,
            position INTEGER NOT NULL, title TEXT NOT NULL,
            UNIQUE(source,media,version,pinned)
        );
        CREATE INDEX IF NOT EXISTS shelf_recent ON shelf(pinned,seq);
        CREATE TABLE IF NOT EXISTS artwork_cache (
            source TEXT NOT NULL, media TEXT NOT NULL, wide INTEGER NOT NULL, tag TEXT NOT NULL,
            image BLOB NOT NULL, PRIMARY KEY (source,media,wide,tag)
        );
        CREATE TABLE IF NOT EXISTS custom_artwork (
            source TEXT NOT NULL, media TEXT NOT NULL, wide INTEGER NOT NULL, path TEXT NOT NULL,
            PRIMARY KEY (source,media,wide)
        );
        CREATE TABLE IF NOT EXISTS directory_snapshots (
            source TEXT NOT NULL, parent TEXT NOT NULL, items BLOB NOT NULL, PRIMARY KEY (source,parent)
        );
        CREATE TABLE IF NOT EXISTS directory_heads (
            source TEXT NOT NULL, parent TEXT NOT NULL, revision TEXT NOT NULL, total INTEGER NOT NULL,
            PRIMARY KEY (source,parent)
        );
        CREATE TABLE IF NOT EXISTS directory_order (
            source TEXT NOT NULL, parent TEXT NOT NULL, ordinal INTEGER NOT NULL, media TEXT NOT NULL,
            title TEXT NOT NULL, year INTEGER NOT NULL, rating REAL NOT NULL, extra TEXT NOT NULL,
            PRIMARY KEY (source,parent,ordinal)
        ) WITHOUT ROWID;
        CREATE TABLE IF NOT EXISTS pick_details (
            source TEXT NOT NULL, media TEXT NOT NULL, feature TEXT NOT NULL, versions TEXT NOT NULL,
            PRIMARY KEY(source,media)
        ) WITHOUT ROWID;
        CREATE TABLE IF NOT EXISTS discovered (
            source TEXT NOT NULL, parent TEXT NOT NULL, media TEXT NOT NULL,
            name TEXT NOT NULL, item TEXT NOT NULL, PRIMARY KEY (source,parent,media)
        );
        CREATE INDEX IF NOT EXISTS discovered_kind ON discovered(source,{LIBRARY_CLASS});
        CREATE INDEX IF NOT EXISTS discovered_imdb ON discovered(json_extract(item,'$.feature.movieIds.imdb'))
            WHERE json_valid(item) AND json_extract(item,'$.feature.movieIds') IS NOT NULL;
        CREATE INDEX IF NOT EXISTS discovered_tmdb ON discovered(json_extract(item,'$.feature.movieIds.tmdb'))
            WHERE json_valid(item) AND json_extract(item,'$.feature.movieIds') IS NOT NULL;
        CREATE INDEX IF NOT EXISTS video_imdb ON videos(json_extract(metadata,'$.item.feature.movieIds.imdb'))
            WHERE json_valid(metadata) AND json_extract(metadata,'$.item.feature.movieIds') IS NOT NULL;
        CREATE INDEX IF NOT EXISTS video_tmdb ON videos(json_extract(metadata,'$.item.feature.movieIds.tmdb'))
            WHERE json_valid(metadata) AND json_extract(metadata,'$.item.feature.movieIds') IS NOT NULL;",
        ))
        .map_err(|_| "storage")?;
    let version: i64 = connection
        .query_row("PRAGMA user_version", [], |row| row.get(0))
        .map_err(|_| "storage")?;
    if version < 1 {
        connection
            .execute_batch("BEGIN IMMEDIATE")
            .map_err(|_| "storage")?;
        let version: i64 = connection
            .query_row("PRAGMA user_version", [], |row| row.get(0))
            .map_err(|_| "storage")?;
        if version < 1 {
            let tagged: i64 = connection
                .query_row(
                    "SELECT COUNT(*) FROM pragma_table_info('artwork_cache') WHERE name='tag' AND pk>0",
                    [],
                    |row| row.get(0),
                )
                .map_err(|_| "storage")?;
            if tagged == 0 {
                connection
                    .execute_batch(
                        "ALTER TABLE artwork_cache RENAME TO artwork_cache_legacy;
                        CREATE TABLE artwork_cache (
                            source TEXT NOT NULL, media TEXT NOT NULL, wide INTEGER NOT NULL, tag TEXT NOT NULL,
                            image BLOB NOT NULL, PRIMARY KEY (source,media,wide,tag)
                        );
                        INSERT OR REPLACE INTO artwork_cache (source,media,wide,tag,image)
                            SELECT source,media,wide,tag,image FROM artwork_cache_legacy;
                        DROP TABLE artwork_cache_legacy;",
                    )
                    .map_err(|_| "storage")?;
            }
            connection
                .execute_batch("PRAGMA user_version=1")
                .map_err(|_| "storage")?;
        }
        connection.execute_batch("COMMIT").map_err(|_| "storage")?;
    }
    Ok(connection)
}

/// 读取磁盘识别结果后再叠加本机修正，保留原始文件键和真实集号。
pub(crate) fn indexed_row(row: &rusqlite::Row<'_>) -> rusqlite::Result<Indexed> {
    let raw = row.get::<_, String>(0)?;
    let mut entry: Indexed = serde_json::from_str(&raw).map_err(|error| {
        rusqlite::Error::FromSqlConversionFailure(0, rusqlite::types::Type::Text, Box::new(error))
    })?;
    if let Some(title) = row.get::<_, Option<String>>(1)? {
        entry.corrected = true;
        if let Some(feature) = entry.item.feature.as_mut() {
            feature.movie_ids = None;
            feature.aliases.clear();
            feature.film_set = None;
            feature.show_ids = None;
        }
        entry.title = title;
        if entry.season.is_none() && entry.episode.is_none() {
            entry.year = row.get(2)?;
            entry.item.detail = entry
                .year
                .map(|value| value.to_string())
                .unwrap_or_default();
        }
    }
    Ok(entry)
}
