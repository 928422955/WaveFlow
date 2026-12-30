use crate::{
    Result,
    catalog::Catalog,
    sources::{self, Source, identifier, subtitle_format},
};
use encoding_rs::{BIG5, Encoding, GB18030, UTF_16BE, UTF_16LE};
use regex::Regex;
use reqwest::{Client, Url, redirect::Policy};
use serde::{Deserialize, Serialize};
use serde_json::Value;
use std::{
    collections::HashSet,
    fs,
    io::Write,
    path::{Path, PathBuf},
    sync::LazyLock,
    time::Duration,
};
use tempfile::NamedTempFile;
use uuid::Uuid;
use walkdir::WalkDir;

mod inspection;
mod retime;
mod transcript;
pub use inspection::inspect_subtitles;
pub use retime::{Shift, retime};
pub use transcript::{Cue, transcript};

const SERVICE: &str = "assrt-api";
const MAX_BYTES: usize = 4 * 1024 * 1024;

#[derive(Serialize, Debug)]
pub struct Candidate {
    id: u64,
    name: String,
    release: String,
    language: String,
}

#[derive(Serialize, Debug)]
pub struct SubtitleFile {
    index: usize,
    name: String,
}

/// 只允许文本字幕，排除压缩包、清单和可执行附件。
fn extension(name: &str) -> Option<String> {
    let suffix = Path::new(name).extension()?.to_str()?.to_ascii_lowercase();
    matches!(suffix.as_str(), "srt" | "ass" | "ssa" | "vtt").then_some(suffix)
}

#[derive(Serialize)]
pub struct LocalSubtitle {
    path: PathBuf,
    name: String,
}

/// 忽略文件名分隔符，允许用户用片名、字幕组或两者组合匹配。
fn normalized(value: &str) -> String {
    value
        .chars()
        .filter(|ch| ch.is_alphanumeric())
        .flat_map(char::to_lowercase)
        .collect()
}

/// 只搜索用户选定的目录，不跟随链接；限制遍历和返回条数，跳过明确不匹配的季集。
pub fn search_folder(
    root: &Path,
    query: &str,
    episode: Option<(u16, u16)>,
) -> Result<Vec<LocalSubtitle>> {
    if !root.is_absolute() || !root.is_dir() || root.is_symlink() || query.len() > 768 {
        return Err("invalid".into());
    }
    let terms: Vec<_> = query
        .split_whitespace()
        .map(normalized)
        .filter(|term| !term.is_empty())
        .collect();
    if terms.is_empty() {
        return Err("invalid".into());
    }
    let mut matches = Vec::new();
    for result in WalkDir::new(root)
        .follow_root_links(false)
        .max_depth(8)
        .into_iter()
        .take(50000)
    {
        let entry = match result {
            Ok(entry) => entry,
            Err(error) if error.depth() == 0 => return Err("missing".into()),
            Err(_) => continue,
        };
        if !entry.file_type().is_file() {
            continue;
        }
        let Some(name) = entry.file_name().to_str() else {
            continue;
        };
        if extension(name).is_none() {
            continue;
        }
        let relative = entry
            .path()
            .strip_prefix(root)
            .map_err(|_| "invalid")?
            .to_string_lossy();
        let key = normalized(&relative);
        if !terms.iter().all(|part| key.contains(part)) {
            continue;
        }
        if let (Some(expected), Some(actual)) = (episode, episode_tag(&relative))
            && expected != actual
        {
            continue;
        }
        matches.push(LocalSubtitle {
            name: name.into(),
            path: entry.into_path(),
        });
        if matches.len() == 300 {
            break;
        }
    }
    matches.sort_by(|left, right| left.name.cmp(&right.name));
    Ok(matches)
}

static EPISODE_TAG: LazyLock<Regex> =
    LazyLock::new(|| Regex::new(r"(?i)s([0-9]{1,3})[ ._-]*e([0-9]{1,4})").expect("episode tag"));

/// 只在标题含明确季集时限制匹配，不误伤无标记的版本。
fn episode_tag(value: &str) -> Option<(u16, u16)> {
    let tag = EPISODE_TAG.captures(value)?;
    Some((tag[1].parse().ok()?, tag[2].parse().ok()?))
}

/// 将服务返回的临时下载地址约束在 ASSRT 域内，禁止携带用户凭据。
fn link(raw: &str) -> Result<Url> {
    let mut url = Url::parse(raw).map_err(|_| "protocol")?;
    let host = url.domain().ok_or("protocol")?;
    if !(host == "assrt.net" || host.ends_with(".assrt.net"))
        || url.port().is_some()
        || !url.username().is_empty()
        || url.password().is_some()
        || !matches!(url.scheme(), "http" | "https")
    {
        return Err("protocol".into());
    }
    url.set_scheme("https").map_err(|_| "protocol")?;
    Ok(url)
}

/// 只提取展示字段，排除失效条目和授权下载 URL。
fn candidates(data: &Value) -> Vec<Candidate> {
    data["sub"]["subs"]
        .as_array()
        .into_iter()
        .flatten()
        .filter_map(|entry| {
            let release = entry["videoname"].as_str().unwrap_or_default().to_owned();
            let name = entry["native_name"].as_str().unwrap_or(&release).to_owned();
            if name.is_empty() {
                return None;
            }
            Some(Candidate {
                id: entry["id"].as_u64()?,
                name,
                release,
                language: entry["lang"]["desc"]
                    .as_str()
                    .unwrap_or_default()
                    .to_owned(),
            })
        })
        .collect()
}

/// 仅保留可信字幕文件，原始索引在过滤后依然对应详情中的目标。
fn files(data: &Value) -> Vec<SubtitleFile> {
    data["sub"]["subs"][0]["filelist"]
        .as_array()
        .into_iter()
        .flatten()
        .enumerate()
        .filter_map(|(index, entry)| {
            let name = entry["f"].as_str()?;
            extension(name)?;
            link(entry["url"].as_str()?).ok()?;
            Some(SubtitleFile {
                index,
                name: name.into(),
            })
        })
        .collect()
}

/// 公网字幕服务使用独立超时和代理策略，不携带任何媒体源授权。
fn client() -> Result<Client> {
    Client::builder()
        .timeout(Duration::from_secs(12))
        .redirect(Policy::none())
        .build()
        .map_err(|_| "network".into())
}

/// 限制服务响应大小，不信任缺失或不准确的 Content-Length。
async fn bytes(request: reqwest::RequestBuilder) -> Result<Vec<u8>> {
    read_bytes(request.send().await.map_err(|_| "network")?).await
}

/// 只接受成功的完整响应，保留网络和服务状态以便重试。
async fn read_bytes(mut response: reqwest::Response) -> Result<Vec<u8>> {
    match response.status().as_u16() {
        200 => {}
        401 | 403 => return Err("credentials".into()),
        429 => return Err("quota".into()),
        _ => return Err("server".into()),
    }
    let mut body = Vec::new();
    while let Some(chunk) = response.chunk().await.map_err(|_| "network")? {
        if body.len() + chunk.len() > MAX_BYTES {
            return Err("tooLarge".into());
        }
        body.extend_from_slice(&chunk);
    }
    Ok(body)
}

#[derive(Clone, Serialize)]
pub struct RemoteSubtitle {
    pub id: u64,
    pub name: String,
    language: String,
    service: String,
    release: String,
    #[serde(skip)]
    server_id: String,
}

/// 兼容聚合服务的提供商和作者分开显示，内部下载标识不能进入前端或缓存文件名。
fn remote_candidate(item: &Value, language: &str) -> Option<RemoteSubtitle> {
    let key = item["Id"].as_str()?;
    if key.is_empty()
        || key.len() > 1024
        || key.contains(['/', '\\', '?', '#'])
        || matches!(key, "." | "..")
        || key.chars().any(char::is_control)
    {
        return None;
    }
    let name = item["Name"].as_str()?.trim();
    if name.is_empty() || name.len() > 1024 {
        return None;
    }
    let format = item["Format"]
        .as_str()
        .and_then(subtitle_format)
        .or_else(|| {
            name.rsplit_once('.')
                .and_then(|(_, suffix)| subtitle_format(suffix))
        })?;
    let title = if extension(name).as_deref() == Some(format) {
        name.to_owned()
    } else {
        format!("{name}.{format}")
    };
    let field = |key: &str| {
        item[key]
            .as_str()
            .map(str::trim)
            .filter(|value| !value.is_empty())
    };
    Some(RemoteSubtitle {
        id: (Uuid::new_v4().as_u128() >> 76) as u64,
        server_id: key.into(),
        name: title,
        service: field("ProviderName")
            .unwrap_or_default()
            .chars()
            .take(60)
            .collect(),
        language: field("Language")
            .or_else(|| field("ThreeLetterISOLanguageName"))
            .unwrap_or(language)
            .into(),
        release: field("Author")
            .unwrap_or_default()
            .chars()
            .take(80)
            .collect(),
    })
}

impl Source {
    /// 只向当前兼容服务器请求当前版本的指定语言，返回 HTML 时视为不支持此功能。
    pub async fn remote_subtitles(
        &self,
        secret: &str,
        key: &str,
        version: &str,
        language: &str,
    ) -> Result<Vec<RemoteSubtitle>> {
        if !self.kind.is_media_server()
            || language.len() != 3
            || !language.bytes().all(|byte| byte.is_ascii_lowercase())
        {
            return Err("invalid".into());
        }
        let id = identifier(key.strip_prefix("video:").ok_or("invalid")?)?;
        let request = sources::client()?
            .get(format!(
                "{}Items/{id}/RemoteSearch/Subtitles/{language}",
                self.endpoint
            ))
            .query(&[("MediaSourceId", identifier(version)?)])
            .timeout(Duration::from_secs(6));
        let body = bytes(self.media_request(request, secret)).await?;
        let entries: Vec<Value> = serde_json::from_slice(&body).map_err(|_| "protocol")?;
        Ok(entries
            .iter()
            .filter_map(|entry| remote_candidate(entry, language))
            .take(300)
            .collect())
    }
}

impl Catalog {
    /// 只处理缓存根目录中由播放器命名的普通文件，不递归、不跟随链接或用户字幕目录。
    pub fn subtitle_cache_bytes(&self, clear: bool) -> Result<u64> {
        static NAME: LazyLock<Regex> = LazyLock::new(|| {
            Regex::new(
                r"^(?:(?:remote|xunlei|[0-9]+)-[0-9]+\.(?:srt|vtt|ass|ssa)|open-[0-9]+\.srt)$",
            )
            .unwrap()
        });
        let dir = self.subtitle_dir();
        match dir.symlink_metadata() {
            Ok(meta) if meta.is_dir() => {}
            Err(error) if error.kind() == std::io::ErrorKind::NotFound => return Ok(0),
            _ => return Err("storage".into()),
        }
        let mut total = 0;
        for entry in fs::read_dir(dir).map_err(|_| "storage")? {
            let entry = entry.map_err(|_| "storage")?;
            if !entry
                .file_name()
                .to_str()
                .is_some_and(|name| NAME.is_match(name))
            {
                continue;
            }
            let meta = entry.path().symlink_metadata().map_err(|_| "storage")?;
            if !meta.is_file() {
                continue;
            }
            if clear {
                fs::remove_file(entry.path()).map_err(|_| "storage")?;
                continue;
            }
            total += meta.len();
        }
        Ok(total)
    }

    /// 缓存命名只包含客户端生成的数字和已验证的文本格式。
    fn remote_path(&self, id: u64, name: &str) -> Result<PathBuf> {
        let suffix = extension(name).ok_or("invalid")?;
        Ok(self.subtitle_dir().join(format!("remote-{id}.{suffix}")))
    }

    /// 复播不联网，不跟随被替换的缓存链接。
    pub fn cached_remote(&self, id: u64, name: &str) -> Result<PathBuf> {
        let path = self.remote_path(id, name)?;
        let meta = path.symlink_metadata().map_err(|_| "missing")?;
        if !meta.is_file() || meta.len() == 0 || meta.len() > MAX_BYTES as u64 {
            return Err("invalid".into());
        }
        Ok(path)
    }

    /// 只读下载已搜索到的候选，不请求服务器写入字幕，也不访问其返回的第三方链接。
    pub async fn download_remote(&self, owner: &str, item: &RemoteSubtitle) -> Result<PathBuf> {
        let (source, secret) = self.get(owner)?;
        if !source.kind.is_media_server() {
            return Err("invalid".into());
        }
        let path = self.remote_path(item.id, &item.name)?;
        if path.exists() {
            return self.cached_remote(item.id, &item.name);
        }
        let mut url = Url::parse(&source.endpoint).map_err(|_| "invalid")?;
        url.path_segments_mut()
            .map_err(|_| "invalid")?
            .pop_if_empty()
            .extend(["Providers", "Subtitles", "Subtitles", &item.server_id]);
        let request = sources::client()?.get(url).timeout(Duration::from_secs(12));
        let data = bytes(source.media_request(request, &secret)).await?;
        self.cache_text(path, data, &item.language)
    }
}

#[derive(Clone, Copy, Deserialize, Hash, PartialEq, Eq)]
#[serde(rename_all = "lowercase")]
pub enum PublicProvider {
    Open,
    Xunlei,
}

#[derive(Clone, Serialize)]
pub struct PublicSubtitle {
    pub id: u64,
    pub name: String,
    language: String,
    release: String,
    #[serde(rename = "durationMs", skip_serializing_if = "Option::is_none")]
    duration_ms: Option<u64>,
    #[serde(skip)]
    url: Url,
    #[serde(skip)]
    provider: PublicProvider,
}

impl PublicSubtitle {
    /// 只在本次检索中为迅雷同名同语种文件保留最多三个副本，不替换已匹配的时间轴。
    pub fn download_candidates(entries: &[Self], id: u64, name: &str) -> Result<Vec<Self>> {
        let selected = entries
            .iter()
            .find(|entry| entry.id == id && entry.name == name)
            .ok_or("missing")?;
        let mut candidates = vec![selected.clone()];
        if selected.provider != PublicProvider::Xunlei {
            return Ok(candidates);
        }
        let mut copies: Vec<_> = entries
            .iter()
            .filter(|entry| {
                entry.provider == selected.provider
                    && entry.id != id
                    && entry.name == name
                    && entry.language == selected.language
                    && (selected.duration_ms.is_none() || entry.duration_ms == selected.duration_ms)
            })
            .collect();
        copies.sort_by_key(|entry| entry.duration_ms.is_none());
        candidates.extend(copies.into_iter().take(3).cloned());
        Ok(candidates)
    }
}

/// 字幕地址仅留在本次播放会话，下载域名和协议不受前端控制。
fn open_candidate(entry: &Value) -> Option<PublicSubtitle> {
    let url = Url::parse(entry["url"].as_str()?).ok()?;
    let server = url
        .domain()?
        .strip_prefix("subs")?
        .strip_suffix(".strem.io")?;
    if url.scheme() != "https"
        || !server.bytes().all(|digit| digit.is_ascii_digit())
        || url.port().is_some()
        || !url.username().is_empty()
        || url.password().is_some()
    {
        return None;
    }
    let name = entry["subtitleFileName"].as_str()?;
    extension(name)?;
    Some(PublicSubtitle {
        provider: PublicProvider::Open,
        duration_ms: None,
        id: entry["id"].as_str()?.parse().ok()?,
        name: name.into(),
        language: entry["lang"].as_str()?.into(),
        release: entry["movieReleaseName"]
            .as_str()
            .unwrap_or_default()
            .into(),
        url,
    })
}

/// 公网只接受片名或编号，绝不发送目录、链接或多行内容。
fn public_term(query: &str) -> Result<&str> {
    let term = query.trim();
    if term.is_empty()
        || term.len() > 512
        || term.contains(['/', '\\'])
        || query.chars().any(char::is_control)
    {
        return Err("invalid".into());
    }
    Ok(term)
}

/// 按完整内容编号重建可信地址，仅用前 52 位作为可复用的 JS 安全缓存编号。
fn xunlei_candidate(entry: &Value, episode: Option<(u16, u16)>) -> Option<PublicSubtitle> {
    let cid = entry["cid"].as_str()?;
    if cid.len() != 40 || !cid.bytes().all(|byte| byte.is_ascii_hexdigit()) {
        return None;
    }
    let name = entry["name"].as_str()?.trim();
    if name.is_empty() || name.len() > 1024 || name.chars().any(char::is_control) {
        return None;
    }
    if let (Some(expected), Some(actual)) = (episode, episode_tag(name))
        && expected != actual
    {
        return None;
    }
    let suffix = extension(name)?;
    let expected = format!(
        "https://subtitle.v.geilijiasu.com/{}/{}/{cid}.{suffix}",
        &cid[..2],
        &cid[2..4]
    );
    if entry["url"].as_str()? != expected || entry["ext"].as_str()? != suffix {
        return None;
    }
    let language = entry["languages"]
        .as_array()
        .into_iter()
        .flatten()
        .filter_map(Value::as_str)
        .take(8)
        .collect::<Vec<_>>()
        .join("&");
    Some(PublicSubtitle {
        provider: PublicProvider::Xunlei,
        duration_ms: entry["duration"].as_u64().filter(|duration| *duration > 0),
        id: u64::from_str_radix(&cid[..13], 16).ok()?,
        name: name.to_owned(),
        language,
        release: String::new(),
        url: Url::parse(&expected).ok()?,
    })
}

/// 只补一次季集，手填的明确季集优先；相同内容只保留一条。
async fn search_xunlei(
    term: &str,
    episode: Option<(u16, u16)>,
) -> Result<(String, Vec<PublicSubtitle>)> {
    let explicit = episode_tag(term);
    let title = match (explicit, episode) {
        (None, Some((season, number))) => format!("{term} S{season:02}E{number:02}"),
        _ => term.to_owned(),
    };
    let endpoint = "https://api-shoulei-ssl.xunlei.com/oracle/subtitle";
    #[cfg(debug_assertions)]
    let endpoint = fixture_port()
        .map(|port| format!("http://127.0.0.1:{port}/search"))
        .unwrap_or_else(|| endpoint.into());
    let request = client()?.get(endpoint).query(&[("name", &title)]);
    let data: Value = serde_json::from_slice(&bytes(request).await?).map_err(|_| "protocol")?;
    if data["code"].as_i64() != Some(0) {
        return Err("server".into());
    }
    let mut seen = HashSet::new();
    let entries = data["data"]
        .as_array()
        .ok_or("protocol")?
        .iter()
        .filter_map(|entry| xunlei_candidate(entry, explicit.or(episode)))
        .filter(|hit| seen.insert(hit.url.clone()))
        .take(300)
        .collect::<Vec<_>>();
    #[cfg(debug_assertions)]
    let entries = if let Some(port) = fixture_port() {
        let mut local = entries;
        for entry in &mut local {
            entry.url = Url::parse(&format!("http://127.0.0.1:{port}{}", entry.url.path()))
                .map_err(|_| "protocol")?;
        }
        local
    } else {
        entries
    };
    Ok((title, entries))
}

/// 只在隔离调试进程允许回环服务，端口零表示禁止访问公网字幕服务。
#[cfg(debug_assertions)]
fn fixture_port() -> Option<u16> {
    std::env::var_os("WAVEFLOW_E2E")?;
    std::env::var("WAVEFLOW_TEST_SUBTITLE_PORT")
        .ok()
        .map(|port| port.parse().unwrap_or(0))
}

/// 迅雷按片名检索，OpenSubtitles 按 IMDb 编号和季集检索。
pub async fn search_public(
    provider: PublicProvider,
    query: &str,
    episode: Option<(u16, u16)>,
) -> Result<(String, Vec<PublicSubtitle>)> {
    let term = public_term(query)?;
    #[cfg(debug_assertions)]
    if fixture_port().is_some_and(|port| port == 0 || provider != PublicProvider::Xunlei) {
        return Ok((term.into(), Vec::new()));
    }
    if provider == PublicProvider::Xunlei {
        if valid_imdb(term) {
            return Ok((String::new(), Vec::new()));
        }
        return search_xunlei(term, episode).await;
    }
    let kind = if episode.is_some() { "series" } else { "movie" };
    let http = client()?;
    let (title, id) = if valid_imdb(term) {
        (term.to_owned(), term.to_owned())
    } else {
        let mut url = Url::parse(&format!("https://v3-cinemeta.strem.io/catalog/{kind}/top/"))
            .map_err(|_| "protocol")?;
        url.path_segments_mut()
            .map_err(|_| "protocol")?
            .pop_if_empty()
            .push(&format!("search={term}.json"));
        let data: Value =
            serde_json::from_slice(&bytes(http.get(url)).await?).map_err(|_| "protocol")?;
        let entries = data["metas"].as_array().ok_or("protocol")?;
        let matched = entries
            .iter()
            .find(|entry| {
                entry["name"]
                    .as_str()
                    .is_some_and(|name| name.eq_ignore_ascii_case(term))
            })
            .or_else(|| entries.first());
        let Some(item) = matched else {
            return Ok((String::new(), Vec::new()));
        };
        let id = item["imdb_id"]
            .as_str()
            .or(item["id"].as_str())
            .filter(|value| valid_imdb(value))
            .ok_or("protocol")?;
        (item["name"].as_str().unwrap_or(term).into(), id.into())
    };
    let video = match episode {
        Some((season, number)) => format!("{id}:{season}:{number}"),
        None => id,
    };
    let url = format!("https://opensubtitles-v3.strem.io/subtitles/{kind}/{video}.json");
    let data: Value =
        serde_json::from_slice(&bytes(http.get(url)).await?).map_err(|_| "protocol")?;
    let entries = data["subtitles"].as_array().ok_or("protocol")?;
    Ok((
        title,
        entries
            .iter()
            .filter_map(open_candidate)
            .take(1200)
            .collect(),
    ))
}

/// 只允许标准影片编号进入资源路径。
fn valid_imdb(value: &str) -> bool {
    (9..=12).contains(&value.len())
        && value
            .strip_prefix("tt")
            .is_some_and(|digits| digits.bytes().all(|digit| digit.is_ascii_digit()))
}

/// 严格转码；仅容忍带 BOM 的 UTF-16 完整换行后被分发服务多写一个单字节 LF。
fn subtitle_utf8(data: Vec<u8>, language: &str) -> Result<Vec<u8>> {
    if std::str::from_utf8(&data).is_ok() {
        return Ok(data);
    }
    let (encoding, offset) = match Encoding::for_bom(&data) {
        Some(pair) => pair,
        None if language.contains('繁') || matches!(language, "cht" | "zh-TW" | "zh-Hant") => {
            (BIG5, 0)
        }
        None if language.contains(['简', '簡'])
            || matches!(language, "chs" | "zh-CN" | "zh-Hans" | "chi" | "zho" | "zh") =>
        {
            (GB18030, 0)
        }
        _ => return Err("protocol".into()),
    };
    let mut body = &data[offset..];
    if body.len() % 2 == 1
        && ((encoding == UTF_16LE && body.ends_with(b"\n\0\n"))
            || (encoding == UTF_16BE && body.ends_with(b"\0\n\n")))
    {
        body = &body[..body.len() - 1];
    }
    let text = encoding
        .decode_without_bom_handling_and_without_replacement(body)
        .ok_or("protocol")?;
    if text.len() > MAX_BYTES {
        return Err("tooLarge".into());
    }
    Ok(text.into_owned().into_bytes())
}

/// 解析常见字幕时码为毫秒，兼容无小时的 WebVTT 和百分秒 ASS。
fn cue_time(value: &str) -> Option<u64> {
    let (clock, fraction) = value.trim().split_once(['.', ','])?;
    if !(1..=3).contains(&fraction.len()) || !fraction.bytes().all(|byte| byte.is_ascii_digit()) {
        return None;
    }
    let mut units = clock.rsplit(':');
    let seconds = units.next()?;
    let minutes = units.next()?;
    let hours = units.next().unwrap_or("0");
    if units.next().is_some()
        || hours.len() > 6
        || minutes.len() > 2
        || seconds.len() > 2
        || ![seconds, minutes, hours]
            .iter()
            .all(|part| part.bytes().all(|byte| byte.is_ascii_digit()))
    {
        return None;
    }
    let seconds = seconds.parse::<u64>().ok()?;
    let minutes = minutes.parse::<u64>().ok()?;
    if seconds >= 60 || minutes >= 60 {
        return None;
    }
    let millis = fraction.parse::<u64>().ok()? * 10_u64.pow(3 - fraction.len() as u32);
    Some(((hours.parse::<u64>().ok()? * 60 + minutes) * 60 + seconds) * 1000 + millis)
}

/// 至少需要一条可播放的正时长字幕，允许其他行包含格式注释。
fn valid_interval(start: &str, end: &str) -> bool {
    matches!((cue_time(start), cue_time(end)), (Some(from), Some(to)) if from < to)
}

/// 仅接受有时间轴的文本字幕；脚本字幕还要包含事件段与对白。
fn validate_public(data: &[u8], suffix: &str) -> Result<()> {
    let text = std::str::from_utf8(data)
        .map_err(|_| "protocol")?
        .trim_start_matches('\u{feff}')
        .trim_start();
    if text.starts_with('<') || text.contains('\0') || text.starts_with("PK\u{3}\u{4}") {
        return Err("protocol".into());
    }
    let valid = match suffix {
        "ass" | "ssa" => {
            text.starts_with("[Script Info]")
                && text.split_once("[Events]").is_some_and(|(_, events)| {
                    events.lines().any(|line| {
                        let Some(dialogue) = line.trim_start().strip_prefix("Dialogue:") else {
                            return false;
                        };
                        let mut fields = dialogue.splitn(10, ',').skip(1);
                        matches!((fields.next(), fields.next()), (Some(start), Some(end))
                            if valid_interval(start, end) && fields.count() == 7)
                    })
                })
        }
        "srt" | "vtt" => text.lines().any(|line| {
            line.split_once("-->").is_some_and(|(start, end)| {
                end.split_whitespace()
                    .next()
                    .is_some_and(|stop| valid_interval(start, stop))
            })
        }),
        _ => false,
    };
    valid.then_some(()).ok_or_else(|| "protocol".into())
}

/// 只对成功读完的正文进行解码与格式判断，不包含网络和存储操作。
fn validated_text(file: &Path, data: Vec<u8>, language: &str) -> Result<Vec<u8>> {
    let content = subtitle_utf8(data, language)?;
    validate_public(
        &content,
        file.extension()
            .and_then(|ext| ext.to_str())
            .ok_or("invalid")?,
    )?;
    Ok(content)
}

impl Catalog {
    /// OpenSubtitles 统一下发 SRT；迅雷保留原始格式，缓存目录不接受前端路径。
    fn public_path(&self, provider: PublicProvider, id: u64, name: &str) -> Result<PathBuf> {
        let file = match provider {
            PublicProvider::Open => format!("open-{id}.srt"),
            PublicProvider::Xunlei => format!("xunlei-{id}.{}", extension(name).ok_or("invalid")?),
        };
        Ok(self.subtitle_dir().join(file))
    }

    /// 复播仅访问本机文件，不跟随缓存链接或发起网络请求。
    pub fn cached_public(&self, provider: PublicProvider, id: u64, name: &str) -> Result<PathBuf> {
        let path = self.public_path(provider, id, name)?;
        let meta = path.symlink_metadata().map_err(|_| "missing")?;
        if !meta.is_file() || meta.len() == 0 || meta.len() > MAX_BYTES as u64 {
            return Err("invalid".into());
        }
        Ok(path)
    }

    /// 仅正文损坏时尝试同版本副本，限流、网络和存储错误立即返回；缓存使用真实内容编号。
    pub async fn download_public(
        &self,
        candidates: &[PublicSubtitle],
        rejected: &mut HashSet<Url>,
    ) -> Result<(PathBuf, u64)> {
        for entry in candidates {
            match self.download_copy(entry).await {
                Ok(file) => return Ok((file, entry.id)),
                Err(error) if error == "invalidContent" => {
                    if entry.provider == PublicProvider::Xunlei {
                        rejected.insert(entry.url.clone());
                    }
                }
                Err(error) => return Err(error),
            }
        }
        Err("protocol".into())
    }

    /// 只下载当前会话查到的文件，校验通过后才原子发布。
    async fn download_copy(&self, entry: &PublicSubtitle) -> Result<PathBuf> {
        if let Ok(path) = self.cached_public(entry.provider, entry.id, &entry.name) {
            return Ok(path);
        }
        let file = self.public_path(entry.provider, entry.id, &entry.name)?;
        let response = client()?
            .get(entry.url.clone())
            .send()
            .await
            .map_err(|_| "network")?;
        if entry.provider == PublicProvider::Xunlei
            && response.status().as_u16() == 200
            && (response
                .headers()
                .contains_key(reqwest::header::CONTENT_RANGE)
                || response
                    .headers()
                    .get(reqwest::header::CONTENT_ENCODING)
                    .is_some_and(|value| value != "identity"))
        {
            return Err("server".into());
        }
        let data = read_bytes(response).await?;
        let content = validated_text(&file, data, &entry.language).map_err(|error| {
            if error == "protocol" {
                "invalidContent".to_string()
            } else {
                error
            }
        })?;
        self.store_text(file, content)
    }

    /// 服务器与公开源共用编码转换和格式检查，仅把有效的 UTF-8 字幕原子写入缓存。
    fn cache_text(&self, file: PathBuf, data: Vec<u8>, language: &str) -> Result<PathBuf> {
        let content = validated_text(&file, data, language)?;
        self.store_text(file, content)
    }

    /// 原子落盘与内容验证分开，磁盘故障不能让有效字幕进入坏文件集合。
    fn store_text(&self, file: PathBuf, content: Vec<u8>) -> Result<PathBuf> {
        let dir = self.subtitle_dir();
        fs::create_dir_all(&dir).map_err(|_| "storage")?;
        let mut temp = NamedTempFile::new_in(dir).map_err(|_| "storage")?;
        temp.write_all(&content).map_err(|_| "storage")?;
        temp.persist(&file).map_err(|_| "storage")?;
        Ok(file)
    }

    /// 存储独立字幕密钥，传空值只删除当前服务的凭据。
    pub fn configure_assrt(&self, token: &str) -> Result<()> {
        let entry = self.credential(SERVICE)?;
        if token.is_empty() {
            return match entry.delete_credential() {
                Ok(()) | Err(keyring::Error::NoEntry) => Ok(()),
                Err(_) => Err("credentials".into()),
            };
        }
        if token.len() != 32 || !token.bytes().all(|byte| byte.is_ascii_alphanumeric()) {
            return Err("invalid".into());
        }
        entry.set_password(token).map_err(|_| "credentials".into())
    }

    /// 前端只获知是否已配置，不读取密钥。
    pub fn assrt_available(&self) -> bool {
        #[cfg(debug_assertions)]
        if fixture_port().is_some() {
            return false;
        }
        self.credential(SERVICE)
            .and_then(|entry| entry.get_password().map_err(|_| "credentials".into()))
            .is_ok()
    }

    /// 仅向固定服务端发送 Bearer；业务错误与网络失败分别处理。
    async fn request_assrt(&self, action: &str, params: &[(&str, &str)]) -> Result<Value> {
        let token = self
            .credential(SERVICE)?
            .get_password()
            .map_err(|_| "credentials")?;
        let request = client()?
            .get(format!("https://api.assrt.net/v1/sub/{action}"))
            .bearer_auth(token)
            .query(params);
        let data: Value = serde_json::from_slice(&bytes(request).await?).map_err(|_| "protocol")?;
        match data["status"].as_i64() {
            Some(0) => Ok(data),
            Some(30900) => Err("quota".into()),
            Some(1 | 20001) => Err("credentials".into()),
            Some(20400) => Err("protocol".into()),
            Some(20900) => Ok(Value::Null),
            _ => Err("server".into()),
        }
    }

    /// 只传用户允许的搜索词，不外发目录或本地地址。
    pub async fn search_assrt(&self, query: &str) -> Result<Vec<Candidate>> {
        if query.trim().chars().count() < 3 || query.len() > 512 || query.contains(['\\', '/', '?'])
        {
            return Err("invalid".into());
        }
        let data = self
            .request_assrt("search", &[("q", query.trim()), ("cnt", "12")])
            .await?;
        Ok(candidates(&data))
    }

    /// 先获取字幕包内容供用户选择，不持久化临时下载地址。
    pub async fn assrt_files(&self, id: u64) -> Result<Vec<SubtitleFile>> {
        let data = self
            .request_assrt("detail", &[("id", &id.to_string())])
            .await?;
        Ok(files(&data))
    }

    /// 缓存只使用固定目录、服务编号、文件索引和受限扩展名。
    fn assrt_path(&self, id: u64, index: usize, name: &str) -> Result<PathBuf> {
        let suffix = extension(name).ok_or("invalid")?;
        Ok(self.subtitle_dir().join(format!("{id}-{index}.{suffix}")))
    }

    /// 恢复用户已选字幕只查本机，缓存丢失或指向链接时不发起下载。
    pub fn cached_assrt(&self, id: u64, index: usize, name: &str) -> Result<PathBuf> {
        let path = self.assrt_path(id, index, name)?;
        let meta = path.symlink_metadata().map_err(|_| "missing")?;
        if !meta.is_file() || meta.len() == 0 || meta.len() > MAX_BYTES as u64 {
            return Err("invalid".into());
        }
        Ok(path)
    }

    /// 仅对用户明确选定的字幕执行下载，拒绝可疑响应。
    pub async fn download_assrt(&self, id: u64, index: usize, name: &str) -> Result<PathBuf> {
        let dir = self.subtitle_dir();
        let file = self.assrt_path(id, index, name)?;
        if file.exists() {
            return self.cached_assrt(id, index, name);
        }
        let data = self
            .request_assrt("detail", &[("id", &id.to_string())])
            .await?;
        let entry = &data["sub"]["subs"][0]["filelist"][index];
        if entry["f"] != name {
            return Err("protocol".into());
        }
        let url = link(entry["url"].as_str().ok_or("protocol")?)?;
        let content = bytes(client()?.get(url)).await?;
        let prefix =
            String::from_utf8_lossy(&content[..content.len().min(256)]).to_ascii_lowercase();
        if content.is_empty()
            || prefix.contains("<html")
            || prefix.contains("<!doctype")
            || content.starts_with(b"PK\x03\x04")
        {
            return Err("protocol".into());
        }
        fs::create_dir_all(&dir).map_err(|_| "storage")?;
        let mut temp = NamedTempFile::new_in(&dir).map_err(|_| "storage")?;
        temp.write_all(&content).map_err(|_| "storage")?;
        temp.persist(&file).map_err(|_| "storage")?;
        Ok(file)
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;

    /// 迅雷下载必须与内容编号、文件格式和当前季集一致，不能向界面泄漏链接。
    #[test]
    fn xunlei_scope() {
        let cid = "ABCDE12345ABCDE12345ABCDE12345ABCDE12345";
        let url = format!("https://subtitle.v.geilijiasu.com/AB/CD/{cid}.ass");
        let mut entry = json!({"cid":cid,"name":"Show.S03E01.FIX字幕侠.ass","languages":["简体&英语"],"url":url,"ext":"ass"});
        entry["duration"] = json!(1_740_000);
        let hit = xunlei_candidate(&entry, Some((3, 1))).unwrap();
        assert_eq!(serde_json::to_value(&hit).unwrap()["durationMs"], 1_740_000);
        assert_eq!(hit.language, "简体&英语");
        assert!(hit.id < (1 << 53));
        assert_eq!(hit.id, xunlei_candidate(&entry, None).unwrap().id);
        let mut sparse = entry.clone();
        sparse["languages"] = Value::Null;
        sparse["duration"] = json!(0);
        let missing = xunlei_candidate(&sparse, None).unwrap();
        assert!(missing.duration_ms.is_none() && missing.language.is_empty());
        assert!(!serde_json::to_string(&hit).unwrap().contains(cid));
        assert!(xunlei_candidate(&entry, Some((3, 2))).is_none());
        for bad in [
            url.replace("https:", "http:"),
            url.replace(".com/", ".com.invalid/"),
            format!("{url}?file=x"),
            url.replace(".ass", ".zip"),
        ] {
            entry["url"] = json!(bad);
            assert!(xunlei_candidate(&entry, None).is_none());
        }
        assert!(public_term("C:/film/episode").is_err());
        assert!(public_term("episode\n").is_err());
    }

    /// 同名结果优先尝试有时间轴的副本，不跨语言、剧集或已知时长。
    #[test]
    fn subtitle_copies() {
        let cid = "ABCDE12345ABCDE12345ABCDE12345ABCDE12345";
        let url = format!("https://subtitle.v.geilijiasu.com/AB/CD/{cid}.ass");
        let name = "Show.S02E03.ass";
        let entry = json!({"cid":cid,"name":name,"languages":[""],"url":url,"ext":"ass"});
        let mut hits = vec![xunlei_candidate(&entry, None).unwrap(); 8];
        for (index, hit) in hits.iter_mut().enumerate() {
            hit.id = index as u64;
        }
        hits[1].language = "eng".into();
        hits[2].name = "Show.S02E04.ass".into();
        hits[5].duration_ms = Some(3_157_690);
        hits[6].duration_ms = Some(3_157_690);
        hits[7].duration_ms = Some(2_000_000);
        let copies = PublicSubtitle::download_candidates(&hits, 0, name).unwrap();
        assert_eq!(
            copies.iter().map(|hit| hit.id).collect::<Vec<_>>(),
            [0, 5, 6, 7]
        );
        let matched = PublicSubtitle::download_candidates(&hits, 5, name).unwrap();
        assert_eq!(matched.iter().map(|hit| hit.id).collect::<Vec<_>>(), [5, 6]);
        assert!(PublicSubtitle::download_candidates(&hits, 2, name).is_err());
    }

    /// 修正分发服务追加的换行，不截断正常正文或吞掉其他残缺字节。
    #[test]
    fn subtitle_utf16_transport_newline() {
        let ass = "[Script Info]\r\n[Events]\r\nDialogue: 0,0:00:01.00,0:00:02.00,Default,,0,0,0,,字幕\r\n";
        for little_endian in [true, false] {
            let mut bytes: Vec<_> = std::iter::once(0xfeff)
                .chain(ass.encode_utf16())
                .flat_map(|unit| {
                    if little_endian {
                        unit.to_le_bytes()
                    } else {
                        unit.to_be_bytes()
                    }
                })
                .collect();
            assert_eq!(subtitle_utf8(bytes.clone(), "").unwrap(), ass.as_bytes());
            bytes.push(b'\n');
            let decoded = subtitle_utf8(bytes.clone(), "").unwrap();
            assert_eq!(decoded, ass.as_bytes());
            validate_public(&decoded, "ass").unwrap();
            bytes.pop();
            bytes.push(b'X');
            assert!(subtitle_utf8(bytes, "").is_err());
        }
        assert!(subtitle_utf8(vec![255, 254, 65, 0, 10], "").is_err());
    }

    /// 未指定中文编码的二进制内容不能当作中文字幕回退。
    #[test]
    fn subtitle_legacy_encoding() {
        for (encoding, language, text) in [
            (GB18030, "简体", "简体中文字幕"),
            (BIG5, "繁體", "繁體中文字幕"),
        ] {
            let (data, _, failed) = encoding.encode(text);
            assert!(!failed);
            assert_eq!(
                subtitle_utf8(data.to_vec(), language).unwrap(),
                text.as_bytes()
            );
            assert!(subtitle_utf8(data.to_vec(), "eng").is_err());
        }
        assert_eq!(subtitle_utf8(vec![255, 254, 65, 0], "eng").unwrap(), b"A");
        assert!(subtitle_utf8(vec![255], "简体").is_err());
    }

    /// 区分网页和字幕正文，缓存恢复必须同时匹配服务与扩展名。
    #[test]
    fn public_formats_and_cache() {
        let ass = "[Script Info]\n[Events]\nDialogue: 0,0:00:01.00,0:00:02.00,Default,,0,0,0,,test";
        assert!(validate_public(ass.as_bytes(), "ass").is_ok());
        assert!(
            validate_public(
                b"WEBVTT\n\n00:01.000 --> 00:05.300 align:start\ntest",
                "vtt"
            )
            .is_ok()
        );
        for bad in [
            "a:b --> c:d",
            "00:61:00,000 --> 00:62:00,000",
            "00:00:01,000 --> 00:00:00,500",
            "00:00:01,000 --> 00:00:01,000",
            "00:00:01,000 --> 00:00:01,XXX",
        ] {
            assert!(validate_public(bad.as_bytes(), "srt").is_err());
        }
        let reversed = ass.replace("0:00:01.00", "0:00:03.00");
        assert!(validate_public(reversed.as_bytes(), "ass").is_err());
        assert!(validate_public(b"1\n00:00:01,000 --> 00:00:02,000\ntest", "srt").is_ok());
        for bad in ["<html><!-- -->", "[Script Info]\nDialogue:", "a\0b", ""] {
            assert!(validate_public(bad.as_bytes(), "ass").is_err());
            assert!(validate_public(bad.as_bytes(), "srt").is_err());
        }
        let temp = tempfile::tempdir().unwrap();
        let catalog = Catalog::open(temp.path().into(), "test".into()).unwrap();
        fs::create_dir_all(catalog.subtitle_dir()).unwrap();
        let file = catalog.subtitle_dir().join("xunlei-42.ass");
        fs::write(&file, ass).unwrap();
        assert_eq!(
            catalog
                .cached_public(PublicProvider::Xunlei, 42, "demo.ass")
                .unwrap(),
            file
        );
        assert!(
            catalog
                .cached_public(PublicProvider::Xunlei, 42, "demo.srt")
                .is_err()
        );
        assert!(
            catalog
                .cached_public(PublicProvider::Open, 42, "demo.ass")
                .is_err()
        );
    }

    /// 只允许服务器候选 ID 作为单个路径片段，显示来源而不泄漏服务器令牌或地址。
    #[test]
    fn remote_candidate_is_scoped() {
        let mut item = json!({"Id":"internal:123","ProviderName":"字幕库","Format":"SubRip","Name":"demo","Language":"zh-CN","Url":"https://example.invalid"});
        let hit = remote_candidate(&item, "chi").unwrap();
        assert_eq!(hit.name, "demo.srt");
        assert_eq!(hit.service, "字幕库");
        assert_eq!(hit.language, "zh-CN");
        let body = serde_json::to_string(&hit).unwrap();
        assert!(!body.contains("internal") && !body.contains("example.invalid"));
        item["Id"] = json!("../outside");
        assert!(remote_candidate(&item, "chi").is_none());
        item["Id"] = json!("another");
        item["Format"] = json!("zip");
        assert!(remote_candidate(&item, "chi").is_none());
    }

    /// 离线目录允许用字幕组与片名组合筛选，但同名的其他集和非字幕附件不能混入。
    #[test]
    fn local_subtitles_by_episode() {
        let temp = tempfile::tempdir().unwrap();
        let folder = temp.path().join("字幕侠");
        fs::create_dir(&folder).unwrap();
        for name in [
            "Wave.Flow.S01E02.zh.ass",
            "Wave.Flow.S01E03.srt",
            "Wave.Flow.S01E02.zip",
        ] {
            fs::write(folder.join(name), "fixture").unwrap();
        }
        let found = search_folder(temp.path(), "waveflow 字幕侠", Some((1, 2))).unwrap();
        assert_eq!(found.len(), 1);
        assert_eq!(found[0].name, "Wave.Flow.S01E02.zh.ass");
        assert!(search_folder(temp.path(), " ", None).is_err());
    }

    /// 原始下载链接不进入 IPC，拒绝任意主机和伪造编号。
    #[test]
    fn open_candidates() {
        let mut entry = json!({"id":"12","subtitleFileName":"sample.srt","lang":"zho","url":"https://subs5.strem.io/a"});
        let candidate = open_candidate(&entry).unwrap();
        assert!(
            serde_json::to_value(candidate)
                .unwrap()
                .get("url")
                .is_none()
        );
        for url in [
            "https://subs5.strem.io.invalid/a",
            "http://subs5.strem.io/a",
            "https://example.org",
        ] {
            entry["url"] = json!(url);
            assert!(open_candidate(&entry).is_none());
        }
        assert!(valid_imdb("tt0816692"));
        assert!(!valid_imdb("tt1234567/"));
    }

    /// 不配置服务令牌也可以离线恢复；缺失文件与不支持的扩展名不走网络。
    #[test]
    fn cached_selection() {
        let temp = tempfile::tempdir().unwrap();
        let catalog = Catalog::open(temp.path().into(), "test".into()).unwrap();
        fs::create_dir_all(catalog.subtitle_dir()).unwrap();
        let file = catalog.subtitle_dir().join("42-1.srt");
        fs::write(&file, b"fixture").unwrap();
        assert_eq!(catalog.cached_assrt(42, 1, "sample.srt").unwrap(), file);
        assert!(catalog.cached_assrt(42, 2, "sample.srt").is_err());
        assert!(catalog.cached_assrt(42, 1, "sample.zip").is_err());
    }

    /// 保证不同来源的地址不会被误信任，明文服务地址只允许升级到 HTTPS。
    #[test]
    fn subtitle_host() {
        assert!(link("https://assrt.net.invalid/demo").is_err());
        assert!(link("file:///C:/temp").is_err());
        assert_eq!(
            link("http://file0.assrt.net/item").unwrap().scheme(),
            "https"
        );
    }

    /// 兼容包内多个文件，同时过滤不可播放的内容与第三方地址。
    #[test]
    fn file_list() {
        let data = json!({"sub":{"subs":[{"id":23,"videoname":"Sample S01E01","filelist":[
            {"f":"movie.rar","url":"https://file0.assrt.net/a"},
            {"f":"movie.zh.srt","url":"https://file0.assrt.net/b"},
            {"f":"movie.en.srt","url":"https://example.org/c"}
        ]}]}});
        assert_eq!(candidates(&data)[0].name, "Sample S01E01");
        let found = files(&data);
        assert_eq!(found.len(), 1);
        assert_eq!(found[0].index, 1);
    }
}
