use super::model::{Item, Listing, Target};
use crate::Result;
use percent_encoding::percent_decode_str;
use reqwest::{Client, RequestBuilder, Response, StatusCode, Url, redirect::Policy};
use serde_json::Value;
use std::{fs, io::Read, path::Path, sync::LazyLock, time::Duration};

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
pub(super) fn local_target(root: &str, key: &str) -> Result<Target> {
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
    playlist(&text)
}

#[cfg(feature = "desktop")]
pub(super) async fn dav_playlist(request: RequestBuilder) -> Result<Target> {
    let mut response = send(request.timeout(Duration::from_secs(8))).await?;
    let mut data = Vec::new();
    while let Some(bytes) = response.chunk().await.map_err(|_| "network")? {
        if data.len() + bytes.len() > 16384 {
            return Err("tooLarge".into());
        }
        data.extend_from_slice(&bytes);
    }
    playlist(std::str::from_utf8(&data).map_err(|_| "invalid")?)
}

fn playlist(text: &str) -> Result<Target> {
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
pub(super) fn endpoint(raw: &str, directory: bool) -> Result<Url> {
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
pub(super) fn required(value: &Value) -> Result<&str> {
    value
        .as_str()
        .filter(|text| !text.is_empty())
        .ok_or_else(|| "protocol".into())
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
pub(super) fn local_items(root: &str, key: &str) -> Result<Vec<Item>> {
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
pub(super) fn with_auth(request: RequestBuilder, secret: &str) -> RequestBuilder {
    if secret.is_empty() {
        return request;
    }
    request.header("Authorization", secret)
}

/// 请求前重新验证 DAV 的来源与路径，防止服务端链接把凭据带往其他主机。
pub(super) fn dav_url(root: &str, key: &str) -> Result<Url> {
    let base = endpoint(root, true)?;
    let target = base.join(key).map_err(|_| "invalid")?;
    let clean = endpoint(target.as_str(), false)?;
    if clean.origin() != base.origin() || !clean.path().starts_with(base.path()) {
        return Err("invalid".into());
    }
    Ok(clean)
}

/// 过滤当前目录自身和站外资源；只解码显示名称，保留可请求的原始路径。
pub(super) fn dav_items(base: &Url, xml: &[u8]) -> Result<Vec<Item>> {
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
        if folder
            || media(Path::new(&name))
            || (cfg!(feature = "desktop") && name.to_ascii_lowercase().ends_with(".strm"))
        {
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
