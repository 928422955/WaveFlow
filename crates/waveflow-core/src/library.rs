use crate::{
    Result,
    catalog::Catalog,
    sources::{Credit, Feature, Item, Kind, MovieIds, local_media},
};
use percent_encoding::percent_decode_str;
use regex::Regex;
use rusqlite::{Connection, params};
use serde::{Deserialize, Serialize};
use std::{
    collections::{HashMap, HashSet, VecDeque},
    fs,
    io::Read,
    path::{Path, PathBuf},
    sync::LazyLock,
    time::{Duration, UNIX_EPOCH},
};
use walkdir::WalkDir;

static EPISODE: LazyLock<Regex> = LazyLock::new(|| {
    Regex::new(
    r"(?i)(?:^|[. _\-\[])(?:S(\d{1,3})[. _\-]*)?E(?:P)?[. _\-]*(\d{1,4})(?:\D|$)|第\s*(\d{1,4})\s*[集话話]").unwrap()
});
static SEASON: LazyLock<Regex> = LazyLock::new(|| {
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
static SPECIAL_FOLDER: LazyLock<Regex> =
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
struct Info {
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
fn nfo(path: &Path) -> Option<Info> {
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
fn provider_ids(info: &Info) -> Option<MovieIds> {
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
fn identify(relative: &Path, sidecar: &Path) -> Indexed {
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
fn signature(path: &Path) -> String {
    let Ok(meta) = path.symlink_metadata() else {
        return "-".into();
    };
    stamp_for(&meta)
}

/// 复用枚举目录时已经得到的文件属性，避免 Windows 共享上的额外往返。
fn stamp_for(meta: &fs::Metadata) -> String {
    let stamp = meta
        .modified()
        .ok()
        .and_then(|value| value.duration_since(UNIX_EPOCH).ok())
        .map(|value| value.as_nanos())
        .unwrap_or_default();
    format!("{}:{stamp}", meta.len())
}

/// 使用同名海报和背景图；仅单影片目录允许通用 poster、fanart 文件。
fn artwork_paths(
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
fn selected_picture(path: &Path) -> Result<Vec<u8>> {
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

impl Catalog {
    /// 只保存系统选择器返回的文件，路径不随片库刷新而重写。
    pub fn set_custom_art(
        &self,
        id: &str,
        key: &str,
        wide: bool,
        path: Option<&Path>,
    ) -> Result<()> {
        let path = path
            .map(|file| {
                selected_picture(file)?;
                file.to_str().ok_or_else(|| "invalid".to_owned())
            })
            .transpose()?;
        let sources = self.entries.read().map_err(|_| "storage")?;
        if !sources.iter().any(|source| source.id == id) || key.is_empty() {
            return Err("missing".into());
        }
        let db = database(self.database_path())?;
        match path {
            Some(file) => db.execute(
                "INSERT OR REPLACE INTO custom_artwork (source,media,wide,path)
                 VALUES (?1,?2,?3,?4)",
                params![id, key, wide, file],
            ),
            None => db.execute(
                "DELETE FROM custom_artwork WHERE source=?1 AND media=?2 AND wide=?3",
                params![id, key, wide],
            ),
        }
        .map_err(|_| "storage")?;
        Ok(())
    }

    /// 启动只取作品键，不遍历文件系统，也不向视图层返回图片路径。
    pub fn custom_art_keys(&self) -> Result<Vec<(String, String, bool)>> {
        let db = database(self.database_path())?;
        let mut query = db
            .prepare("SELECT source,media,wide FROM custom_artwork")
            .map_err(|_| "storage")?;
        query
            .query_map([], |row| Ok((row.get(0)?, row.get(1)?, row.get(2)?)))
            .map_err(|_| "storage")?
            .collect::<rusqlite::Result<Vec<_>>>()
            .map_err(|_| "storage".into())
    }

    /// 仅读取曾为指定作品选择的图片；文件移动后由界面回退原图。
    pub fn custom_art(&self, id: &str, key: &str, wide: bool) -> Result<Vec<u8>> {
        let db = database(self.database_path())?;
        let path: String = db
            .query_row(
                "SELECT path FROM custom_artwork WHERE source=?1 AND media=?2 AND wide=?3",
                params![id, key, wide],
                |row| row.get(0),
            )
            .map_err(|_| "missing")?;
        selected_picture(Path::new(&path))
    }

    /// 只允许已索引的文件在应用内修改识别词；传空选项撤销修正，不改名或重写 NFO。
    pub fn correct_title(
        &self,
        id: &str,
        path: &str,
        title: Option<&str>,
        year: Option<u16>,
    ) -> Result<()> {
        let db = database(self.database_path())?;
        let Some(title) = title.map(str::trim) else {
            db.execute(
                "DELETE FROM corrections WHERE source=?1 AND path=?2",
                params![id, path],
            )
            .map_err(|_| "storage")?;
            return Ok(());
        };
        if title.is_empty()
            || title.len() > 360
            || title.chars().any(char::is_control)
            || year.is_some_and(|value| !(1800..=2199).contains(&value))
        {
            return Err("invalid".into());
        }
        let changed = db
            .execute(
                "INSERT OR REPLACE INTO corrections(source,path,title,year)
             SELECT source,path,?3,?4 FROM videos WHERE source=?1 AND path=?2",
                params![id, path, title, year],
            )
            .map_err(|_| "storage")?;
        if changed == 0 {
            return Err("missing".into());
        }
        Ok(())
    }

    /// 纯本地查询上次完整索引，不尝试连接离线共享。
    pub fn cached(&self, id: &str) -> Result<Vec<Indexed>> {
        let mut entries = self.raw_entries(id)?;
        crate::metadata::enrich(self, id, &mut entries)?;
        Ok(entries)
    }

    /// 保留磁盘识别的原始结果，在线刮削只作为独立的补充层。
    pub(crate) fn raw_entries(&self, id: &str) -> Result<Vec<Indexed>> {
        let connection = database(self.database_path())?;
        let mut statement = connection
            .prepare("SELECT metadata,title,year FROM effective_videos WHERE source=?1")
            .map_err(|_| "storage")?;
        let rows = statement
            .query_map([id], indexed_row)
            .map_err(|_| "storage")?;
        rows.collect::<rusqlite::Result<Vec<_>>>()
            .map_err(|_| "storage".into())
    }

    /// 删除指定媒体源的派生索引，不对来源目录执行写入。
    pub(crate) fn clear_index(&self, id: &str) -> Result<()> {
        let mut connection = database(self.database_path())?;
        let tx = connection.transaction().map_err(|_| "storage")?;
        for sql in [
            "DELETE FROM videos WHERE source=?1",
            "DELETE FROM opening_audio WHERE source=?1",
            "DELETE FROM matches WHERE source=?1",
            "DELETE FROM public_metadata WHERE source=?1",
            "DELETE FROM corrections WHERE source=?1",
            "DELETE FROM shelf WHERE source=?1",
            "DELETE FROM discovered WHERE source=?1",
            "DELETE FROM directory_snapshots WHERE source=?1",
            "DELETE FROM directory_heads WHERE source=?1",
            "DELETE FROM directory_order WHERE source=?1",
            "DELETE FROM artwork_cache WHERE source=?1",
            "DELETE FROM custom_artwork WHERE source=?1",
        ] {
            tx.execute(sql, [id]).map_err(|_| "storage")?;
        }
        tx.commit().map_err(|_| "storage")?;
        Ok(())
    }

    /// 一次读取已有签名；远端遍历不在请求等待期间占用数据库连接。
    fn signatures(&self, id: &str) -> Result<HashMap<String, String>> {
        let db = database(self.database_path())?;
        let mut find = db
            .prepare("SELECT path,stamp FROM videos WHERE source=?1")
            .map_err(|_| "storage")?;
        find.query_map([id], |row| {
            Ok((row.get::<_, String>(0)?, row.get::<_, String>(1)?))
        })
        .map_err(|_| "storage")?
        .collect::<rusqlite::Result<HashMap<_, _>>>()
        .map_err(|_| "storage".into())
    }

    /// 经用户选择后才按层读取 WebDAV 目录，不请求影片本体或同目录的其他文档。
    pub async fn scan_dav(
        &self,
        id: &str,
        active: impl Fn() -> bool,
        progress: impl Fn(usize, usize) -> bool,
    ) -> Result<Listing> {
        const MAX_DIRS: usize = 1000;
        const MAX_VIDEOS: usize = 50000;
        const MAX_DEPTH: usize = 20;
        let (source, secret) = self.get(id)?;
        if source.kind != Kind::Dav {
            return Err("invalid".into());
        }
        let mut previous = self.signatures(id)?;
        let mut pending = VecDeque::from([(String::new(), 0usize)]);
        let mut visited = HashSet::new();
        let mut videos = HashSet::new();
        let mut changed = Vec::new();
        let mut skipped = 0;
        let mut completed = 0;
        while let Some((parent, depth)) = pending.pop_front() {
            if depth > 0 {
                tokio::time::sleep(Duration::from_millis(50)).await;
            }
            if !active() {
                return Err("cancelled".into());
            }
            let items = match source.browse(&secret, &parent).await {
                Ok(items) => items,
                Err(reason) if depth == 0 || reason == "auth" || reason == "network" => {
                    return Err(reason);
                }
                Err(_) => {
                    skipped += 1;
                    continue;
                }
            };
            if !active() {
                return Err("cancelled".into());
            }
            for item in items {
                if item.folder {
                    if depth >= MAX_DEPTH || visited.len() + 1 >= MAX_DIRS {
                        skipped += 1;
                        continue;
                    }
                    if visited.insert(item.key.clone()) {
                        pending.push_back((item.key, depth + 1));
                    }
                    continue;
                }
                if !videos.insert(item.key.clone()) {
                    continue;
                }
                if videos.len() > MAX_VIDEOS {
                    return Err("tooLarge".into());
                }
                if previous.remove(&item.key).as_deref() == Some("dav:2") {
                    continue;
                }
                let path = percent_decode_str(&item.key).decode_utf8_lossy();
                let mut entry = identify(Path::new(path.as_ref()), Path::new(""));
                entry.item.key.clone_from(&item.key);
                changed.push((
                    item.key,
                    "dav:2".into(),
                    serde_json::to_string(&entry).map_err(|_| "storage")?,
                ));
            }
            completed += 1;
            if !progress(completed, videos.len()) {
                return Err("cancelled".into());
            }
        }
        if !active() {
            return Err("cancelled".into());
        }
        self.finish_scan(id, changed, previous, skipped, active)
    }

    /// 只读遍历已添加的文件源；遇到不可访问的子目录时保留旧索引，避免误删。
    pub fn scan(&self, id: &str) -> Result<Listing> {
        self.scan_while(id, || true)
    }

    /// 本地和已挂载共享目录可在遍历、解析或提交前取消，不发布部分索引。
    pub fn scan_while(&self, id: &str, active: impl Fn() -> bool) -> Result<Listing> {
        if !active() {
            return Err("cancelled".into());
        }
        let (source, _) = self.get(id)?;
        if source.kind != Kind::Local {
            return Err("invalid".into());
        }
        let root = Path::new(&source.endpoint)
            .canonicalize()
            .map_err(|_| "missing")?;
        let mut skipped = 0;
        let mut changed = Vec::new();
        let mut extras = HashMap::new();
        let mut art_folders = HashSet::new();
        let mut videos = Vec::new();
        let mut per_folder = HashMap::new();
        let mut walk = WalkDir::new(&root)
            .follow_links(false)
            .max_open(8)
            .into_iter();
        while let Some(entry) = walk.next() {
            if !active() {
                return Err("cancelled".into());
            }
            let Ok(entry) = entry else {
                skipped += 1;
                continue;
            };
            if entry.file_type().is_dir()
                && entry.depth() > 0
                && let Some(file) = crate::disc::index(entry.path())
            {
                walk.skip_current_dir();
                let folder = entry.path().parent().ok_or("invalid")?;
                *per_folder.entry(folder.to_path_buf()).or_insert(0usize) += 1;
                videos.push((file.clone(), signature(&file)));
                continue;
            }
            if !entry.file_type().is_file() {
                continue;
            }
            let path = entry.path();
            if crate::disc::root(path).is_some() {
                continue;
            }
            if local_media(path) {
                let Ok(meta) = entry.metadata() else {
                    skipped += 1;
                    continue;
                };
                *per_folder
                    .entry(path.parent().unwrap_or(&root).to_path_buf())
                    .or_insert(0usize) += 1;
                videos.push((entry.into_path(), stamp_for(&meta)));
                continue;
            }
            let ext = path
                .extension()
                .unwrap_or_default()
                .to_string_lossy()
                .to_ascii_lowercase();
            if matches!(ext.as_str(), "nfo" | "jpg" | "jpeg" | "png" | "webp") {
                if ext != "nfo" {
                    art_folders.insert(path.parent().unwrap_or(&root).to_path_buf());
                }
                extras.insert(path.to_string_lossy().to_lowercase(), entry.into_path());
            }
        }
        let mut previous = self.signatures(id)?;
        let mut shows = HashMap::new();
        for (path, signature_video) in videos {
            if !active() {
                return Err("cancelled".into());
            }
            let relative = path.strip_prefix(&root).map_err(|_| "invalid")?;
            let key = relative.to_string_lossy().into_owned();
            let disc_path = crate::disc::root(&path).map(|folder| {
                let mut title = folder.file_name().unwrap_or_default().to_owned();
                title.push(".bdmv");
                folder.join(title)
            });
            let path = disc_path.as_ref().unwrap_or(&path);
            let parent = path.parent().unwrap_or(&root);
            let single = per_folder.get(parent) == Some(&1);
            let lookup = |entry: PathBuf| extras.get(&entry.to_string_lossy().to_lowercase());
            let sidecar = lookup(path.with_extension("nfo")).or_else(|| {
                if single {
                    lookup(parent.join("movie.nfo"))
                } else {
                    None
                }
            });
            let art = if art_folders.contains(parent) {
                artwork_paths(path, single, &extras)
            } else {
                [None, None]
            };
            let show = lookup(parent.join("tvshow.nfo")).or_else(|| {
                let folder = parent.file_name()?.to_string_lossy();
                if parent == root || !(SEASON.is_match(&folder) || SPECIAL_FOLDER.is_match(&folder))
                {
                    return None;
                }
                lookup(parent.parent()?.join("tvshow.nfo"))
            });
            let mut stamp = format!(
                "3:{}:{}:{:?}",
                signature_video,
                sidecar.map_or(String::new(), |file| format!("nfo5:{}", signature(file))),
                art
            );
            if let Some(show) = show {
                let (signature, _) = shows.entry(show).or_insert_with(|| {
                    (
                        signature(show),
                        nfo(show).and_then(|info| provider_ids(&info)),
                    )
                });
                stamp.push_str(&format!(":show:{signature}"));
            }
            let old = previous.remove(&key);
            if old.as_deref() != Some(&stamp) {
                let mut record = identify(
                    path.strip_prefix(&root).map_err(|_| "invalid")?,
                    sidecar.map_or(Path::new(""), PathBuf::as_path),
                );
                if disc_path.is_some() {
                    record.item.key = key.clone();
                    record.item.name = parent
                        .file_name()
                        .unwrap_or_else(|| "Blu-ray".as_ref())
                        .to_string_lossy()
                        .into_owned();
                }
                if (record.season.is_some() || record.episode.is_some())
                    && let Some((_, Some(ids))) = show.and_then(|path| shows.get(path))
                {
                    record.item.feature.get_or_insert_default().show_ids = Some(ids.clone());
                }
                if art.iter().any(Option::is_some) {
                    let feature = record.item.feature.get_or_insert_default();
                    feature.cover = art[0].is_some();
                    feature.backdrop = art[1].is_some();
                    feature.tags = art.map(|entry| entry.unwrap_or_default());
                }
                changed.push((
                    key.clone(),
                    stamp,
                    serde_json::to_string(&record).map_err(|_| "storage")?,
                ));
            }
        }
        self.finish_scan(id, changed, previous, skipped, active)
    }

    /// 本地目录和 WebDAV 共用原子更新规则；只有完整扫描才能删除缺失的条目。
    fn finish_scan(
        &self,
        id: &str,
        changed: Vec<(String, String, String)>,
        previous: HashMap<String, String>,
        skipped: usize,
        active: impl Fn() -> bool,
    ) -> Result<Listing> {
        if !active() {
            return Err("cancelled".into());
        }
        let mut db = database(self.database_path())?;
        let entries = self.entries.read().map_err(|_| "storage")?;
        if !entries.iter().any(|source| source.id == id) {
            return Err("missing".into());
        }
        let tx = db.transaction().map_err(|_| "storage")?;
        {
            let mut insert = tx
                .prepare("INSERT OR REPLACE INTO videos VALUES (?1,?2,?3,?4)")
                .map_err(|_| "storage")?;
            for (key, stamp, record) in &changed {
                if !active() {
                    return Err("cancelled".into());
                }
                insert
                    .execute(params![id, key, stamp, record])
                    .map_err(|_| "storage")?;
            }
        }
        if skipped == 0 && !previous.is_empty() {
            let mut delete = tx
                .prepare("DELETE FROM videos WHERE source=?1 AND path=?2")
                .map_err(|_| "storage")?;
            for key in previous.keys() {
                if !active() {
                    return Err("cancelled".into());
                }
                delete.execute(params![id, key]).map_err(|_| "storage")?;
            }
            tx.execute("DELETE FROM corrections WHERE source=?1 AND path NOT IN (SELECT path FROM videos WHERE source=?1)",[id])
                .map_err(|_|"storage")?;
            tx.execute("DELETE FROM discovered WHERE source=?1 AND media NOT IN (SELECT path FROM videos WHERE source=?1)",[id]).map_err(|_|"storage")?;
            tx.execute("DELETE FROM opening_audio WHERE source=?1 AND path NOT IN (SELECT path FROM videos WHERE source=?1)",[id]).map_err(|_|"storage")?;
        }
        if !active() {
            return Err("cancelled".into());
        }
        tx.commit().map_err(|_| "storage")?;
        drop(entries);
        Ok(Listing {
            entries: self.cached(id)?,
            skipped,
            updated: changed.len(),
        })
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::sources::Source;
    use base64::{Engine, engine::general_purpose::STANDARD};
    use std::cell::Cell;

    /// 原盘目录按电影入库，保留独立 M2TS 和镜像，不把播放列表或分片当作续集。
    #[test]
    fn disc_library() {
        let dir = tempfile::tempdir().unwrap();
        let files = tempfile::tempdir().unwrap();
        let root = files.path();
        let movie = root.join("海边 2026");
        let disc = movie.join("BDMV");
        fs::create_dir_all(disc.join("STREAM")).unwrap();
        fs::create_dir_all(disc.join("PLAYLIST")).unwrap();
        fs::write(disc.join("index.bdmv"), b"INDX0200").unwrap();
        fs::write(disc.join("STREAM/00001.m2ts"), []).unwrap();
        fs::write(disc.join("STREAM/00002.m2ts"), []).unwrap();
        fs::write(
            movie.join("movie.nfo"),
            "<movie><title>测试电影</title></movie>",
        )
        .unwrap();
        let poster = [255, 216, 255, 224];
        fs::write(movie.join("poster.jpg"), poster).unwrap();
        fs::write(root.join("Other.iso"), []).unwrap();
        fs::write(root.join("Single.m2ts"), []).unwrap();
        let catalog = Catalog::open(dir.path().into(), "test".into()).unwrap();
        catalog
            .add(
                Source {
                    id: "disk".into(),
                    name: "disk".into(),
                    kind: Kind::Local,
                    secured: false,
                    account: String::new(),
                    endpoint: root.to_string_lossy().into_owned(),
                },
                String::new(),
            )
            .unwrap();
        catalog.scan("disk").unwrap();
        let rows = catalog.cached("disk").unwrap();
        assert_eq!(rows.len(), 3);
        let film = rows.iter().find(|row| row.title == "测试电影").unwrap();
        assert_eq!(film.item.name, "海边 2026");
        assert!(Path::new(&film.item.key).ends_with("BDMV/index.bdmv"));
        let tag = &film.item.feature.as_ref().unwrap().tags[0];
        assert_eq!(
            read_art(root.to_str().unwrap(), &film.item.key, tag).unwrap(),
            poster
        );
        assert_eq!(catalog.scan("disk").unwrap().updated, 0);
        assert!(rows.iter().any(|row| row.item.key == "Other.iso"));
        assert!(rows.iter().any(|row| row.item.key == "Single.m2ts"));
    }

    /// 取消发生在文件遍历或数据库写入期间时，旧索引仍可完整浏览。
    #[test]
    fn cancel_scan_preserves_index() {
        let dir = tempfile::tempdir().unwrap();
        let files = tempfile::tempdir().unwrap();
        let catalog = Catalog::open(dir.path().into(), "test".into()).unwrap();
        catalog
            .add(
                Source {
                    id: "disk".into(),
                    name: "disk".into(),
                    kind: Kind::Local,
                    secured: false,
                    account: String::new(),
                    endpoint: files.path().to_string_lossy().into_owned(),
                },
                String::new(),
            )
            .unwrap();
        fs::write(files.path().join("before.mkv"), []).unwrap();
        catalog.scan("disk").unwrap();
        fs::rename(
            files.path().join("before.mkv"),
            files.path().join("after.mkv"),
        )
        .unwrap();
        let checks = Cell::new(0);
        let result = catalog.scan_while("disk", || {
            checks.set(checks.get() + 1);
            checks.get() < 3
        });
        assert_eq!(result.err().as_deref(), Some("cancelled"));
        let previous = catalog.signatures("disk").unwrap();
        checks.set(0);
        let result = catalog.finish_scan("disk", Vec::new(), previous, 0, || {
            checks.set(checks.get() + 1);
            checks.get() < 3
        });
        assert_eq!(result.err().as_deref(), Some("cancelled"));
        let saved = catalog.cached("disk").unwrap();
        assert_eq!(saved.len(), 1);
        assert_eq!(saved[0].item.key, "before.mkv");
        assert_eq!(
            catalog.scan("disk").unwrap().entries[0].item.key,
            "after.mkv"
        );
    }

    /// 本机选图独立于媒体索引；失效、撤销和移除来源都不删除文件。
    #[test]
    fn custom_artwork() {
        let dir = tempfile::tempdir().unwrap();
        let store = Catalog::open(dir.path().into(), "test".into()).unwrap();
        store
            .add(
                Source {
                    id: "disk".into(),
                    name: "Disk".into(),
                    endpoint: dir.path().to_string_lossy().into_owned(),
                    kind: Kind::Local,
                    secured: false,
                    account: String::new(),
                },
                String::new(),
            )
            .unwrap();
        let path = dir.path().join("poster.png");
        let bytes = STANDARD.decode("iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII=").unwrap();
        fs::write(&path, &bytes).unwrap();
        store
            .set_custom_art("disk", "movie", false, Some(&path))
            .unwrap();
        store.scan("disk").unwrap();
        let reopened = Catalog::open(dir.path().into(), "test".into()).unwrap();
        assert_eq!(reopened.custom_art("disk", "movie", false).unwrap(), bytes);
        assert!(store.custom_art("other", "movie", false).is_err());
        assert!(store.custom_art("disk", "movie", true).is_err());
        let bad = dir.path().join("bad.jpg");
        fs::write(&bad, b"<html>").unwrap();
        assert!(
            store
                .set_custom_art("disk", "movie", false, Some(&bad))
                .is_err()
        );
        let mut large = bytes.clone();
        large[16..20].copy_from_slice(&99999_u32.to_be_bytes());
        fs::write(&bad, large).unwrap();
        assert!(
            store
                .set_custom_art("disk", "movie", false, Some(&bad))
                .is_err()
        );
        assert_eq!(store.custom_art("disk", "movie", false).unwrap(), bytes);
        fs::rename(&path, &bad).unwrap();
        assert!(store.custom_art("disk", "movie", false).is_err());
        store.set_custom_art("disk", "movie", false, None).unwrap();
        assert!(store.custom_art_keys().unwrap().is_empty());
        store
            .set_custom_art("disk", "movie", true, Some(&bad))
            .unwrap();
        store.remove("disk").unwrap();
        assert!(store.custom_art_keys().unwrap().is_empty());
        assert_eq!(fs::read(bad).unwrap(), bytes);
    }

    /// 本地演员和厂牌来自对应 NFO，不把演员名当作可联网查询的服务器 ID。
    #[test]
    fn local_film_credits() {
        let temp = tempfile::tempdir().unwrap();
        let sidecar = temp.path().join("Harbour.nfo");
        fs::write(&sidecar, "<movie><title>Harbour</title><director>Lin</director><actor><name>Chen</name><role>Captain</role></actor><studio>North</studio><country>China</country></movie>").unwrap();
        let feature = identify(Path::new("Harbour.mkv"), &sidecar)
            .item
            .feature
            .unwrap();
        assert_eq!(feature.studios, ["North"]);
        assert!(feature.credits[0].director);
        assert_eq!(feature.credits[1].role, "Captain");
        assert!(feature.credits[1].id.is_none());
    }

    /// 常见 NFO 独立编号字段与带类型的 uniqueid 都可识别，剧集不借用电影编号。
    #[test]
    fn movie_sidecar_ids() {
        let temp = tempfile::tempdir().unwrap();
        let sidecar = temp.path().join("Harbour.nfo");
        for set in ["Port", "<name>Port</name><overview>Story</overview>"] {
            fs::write(
                &sidecar,
                format!("<movie><title>Harbour</title><set>{set}</set></movie>"),
            )
            .unwrap();
            let film = identify(Path::new("Harbour.mkv"), &sidecar);
            assert_eq!(film.item.feature.unwrap().film_set.as_deref(), Some("Port"));
        }
        fs::write(
            &sidecar,
            r#"<movie><title>Harbour</title><imdbid>tt1234567</imdbid><uniqueid type="tmdb" default="true">321</uniqueid></movie>"#,
        )
        .unwrap();
        let movie = identify(Path::new("Harbour.mkv"), &sidecar);
        let ids = movie.item.feature.unwrap().movie_ids.unwrap();
        assert_eq!(ids.imdb.as_deref(), Some("tt1234567"));
        assert_eq!(ids.tmdb, Some(321));
        let episode = identify(Path::new("Harbour.S01E02.mkv"), &sidecar);
        assert!(episode.item.feature.unwrap().movie_ids.is_none());
    }

    /// 覆盖分散季、非连续季号、中文季目录和电影年份。
    #[test]
    fn titles() {
        for (path, name, season, episode) in [
            ("Dark.S01/01.mkv", "Dark", 1, 1),
            ("Dark/Season 03/S03E09.1080p.mkv", "Dark", 3, 9),
            ("风骚律师.第六季/第03集.mp4", "风骚律师", 6, 3),
            ("Series.Name.S05E01.2160p.mkv", "Series Name", 5, 1),
            ("Coast/Specials/02.mkv", "Coast", 0, 2),
            ("Coast/番外/第03集.mkv", "Coast", 0, 3),
            ("Coast.SP01.mkv", "Coast", 0, 1),
            ("海岸.特别篇02.mkv", "海岸", 0, 2),
            ("Coast/Season 01/Coast.SP03.mkv", "Coast", 0, 3),
        ] {
            let media = identify(Path::new(path), Path::new("missing-fixture.nfo"));
            assert_eq!(media.title, name);
            assert_eq!((media.season, media.episode), (Some(season), Some(episode)));
        }
        let movie = identify(
            Path::new("Movie.Title.2023.1080p.mkv"),
            Path::new("missing-fixture.nfo"),
        );
        assert_eq!(movie.title, "Movie Title");
        assert_eq!(movie.year, Some(2023));
    }

    /// 只有整剧 NFO 可以给单集提供整剧编号，移除后增量扫描必须撤销归组。
    #[test]
    fn show_sidecars() {
        let home = tempfile::tempdir().unwrap();
        let files = tempfile::tempdir().unwrap();
        let catalog = Catalog::open(home.path().into(), "test".into()).unwrap();
        catalog
            .add(
                Source {
                    id: "disk".into(),
                    name: "Shows".into(),
                    kind: Kind::Local,
                    endpoint: files.path().to_string_lossy().into_owned(),
                    secured: false,
                    account: String::new(),
                },
                String::new(),
            )
            .unwrap();
        let season = files.path().join("Harbour").join("Season 01");
        fs::create_dir_all(&season).unwrap();
        let show = season.parent().unwrap().join("tvshow.nfo");
        fs::write(
            &show,
            "<tvshow><title>Harbour</title><tmdbid>123</tmdbid></tvshow>",
        )
        .unwrap();
        for number in [1, 2] {
            let episode = season.join(format!("Harbour.S01E{number:02}.mkv"));
            fs::write(&episode, []).unwrap();
            fs::write(
                episode.with_extension("nfo"),
                "<episodedetails><title>Episode</title><tmdbid>999</tmdbid></episodedetails>",
            )
            .unwrap();
        }
        let indexed = catalog.scan("disk").unwrap();
        assert_eq!(indexed.entries.len(), 2);
        for record in indexed.entries {
            let feature = record.item.feature.unwrap();
            assert_eq!(feature.show_ids.unwrap().tmdb, Some(123));
            assert!(feature.movie_ids.is_none());
        }
        assert_eq!(catalog.movie_library().unwrap().len(), 1);
        assert_eq!(catalog.scan("disk").unwrap().updated, 0);
        fs::remove_file(show).unwrap();
        let refreshed = catalog.scan("disk").unwrap();
        assert_eq!(refreshed.updated, 2);
        assert!(
            refreshed.entries.iter().all(|entry| entry
                .item
                .feature
                .as_ref()
                .unwrap()
                .show_ids
                .is_none())
        );
    }

    /// 元数据文件变化会单独触发更新，移除来源不会删除原文件。
    #[test]
    fn incremental() {
        let dir = tempfile::tempdir().unwrap();
        let files = tempfile::tempdir().unwrap();
        let movie = files.path().join("sample.mkv");
        fs::write(&movie, []).unwrap();
        let catalog = Catalog::open(dir.path().into(), "test".into()).unwrap();
        catalog
            .add(
                Source {
                    id: "one".into(),
                    name: "test".into(),
                    endpoint: files.path().to_string_lossy().into_owned(),
                    kind: Kind::Local,
                    secured: false,
                    account: String::new(),
                },
                String::new(),
            )
            .unwrap();
        assert_eq!(catalog.scan("one").unwrap().updated, 1);
        assert_eq!(catalog.scan("one").unwrap().updated, 0);
        fs::write(
            movie.with_extension("nfo"),
            "<movie><title>Movie A</title><year>2023</year></movie>",
        )
        .unwrap();
        let result = catalog.scan("one").unwrap();
        assert_eq!(result.updated, 1);
        assert_eq!(result.entries[0].title, "Movie A");
        fs::write(files.path().join("poster.jpg"), [1, 2, 3]).unwrap();
        fs::write(movie.with_extension("nfo"),"<movie><title>Movie A</title><plot>Story</plot><genre>Mystery</genre><rating>8.4</rating></movie>").unwrap();
        let result = catalog.scan("one").unwrap();
        let feature = result.entries[0].item.feature.as_ref().unwrap();
        assert_eq!(feature.overview, "Story");
        assert_eq!(feature.rating, Some(8.4));
        assert!(feature.cover);
        let root = files.path().to_str().unwrap();
        assert!(read_art(root, "sample.mkv", &feature.tags[0]).is_err());
        fs::write(files.path().join("poster.jpg"), [255, 216, 255, 224]).unwrap();
        assert_eq!(
            read_art(root, "sample.mkv", &feature.tags[0]).unwrap(),
            vec![255, 216, 255, 224]
        );
        assert!(read_art(root, "sample.mkv", "local:1:2:../other.jpg").is_err());
        let second = files.path().join("second.mkv");
        fs::write(&second, []).unwrap();
        assert_eq!(catalog.scan("one").unwrap().entries.len(), 2);
        fs::remove_file(&second).unwrap();
        let remaining = catalog.scan("one").unwrap().entries;
        assert_eq!(remaining.len(), 1);
        assert_eq!(remaining[0].item.key, "sample.mkv");
        assert!(
            catalog
                .correct_title("one", "absent.mkv", Some("No"), None)
                .is_err()
        );
        assert!(
            catalog
                .correct_title("one", "sample.mkv", Some(" "), None)
                .is_err()
        );
        catalog
            .correct_title("one", "sample.mkv", Some("High tide"), Some(2022))
            .unwrap();
        let updated = catalog.scan("one").unwrap();
        assert_eq!(updated.entries[0].title, "High tide");
        assert_eq!(updated.entries[0].year, Some(2022));
        assert!(updated.entries[0].corrected);
        assert_eq!(catalog.search_titles("high tide").unwrap().len(), 1);
        catalog
            .correct_title("one", "sample.mkv", None, None)
            .unwrap();
        assert_eq!(catalog.cached("one").unwrap()[0].title, "Movie A");
        catalog.remove("one").unwrap();
        assert!(movie.exists());
        assert!(catalog.cached("one").unwrap().is_empty());
    }
}
