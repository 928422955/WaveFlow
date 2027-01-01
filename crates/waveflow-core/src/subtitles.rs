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

pub mod alignment;
mod inspection;
mod public;
mod retime;
mod transcript;
pub use inspection::inspect_subtitles;
#[cfg(debug_assertions)]
use public::fixture_port;
pub use public::{PublicProvider, PublicSubtitle, search_public};
#[cfg(test)]
use public::{open_candidate, public_term, valid_imdb, xunlei_candidate};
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
mod tests;
