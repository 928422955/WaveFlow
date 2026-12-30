use reqwest::RequestBuilder;
use sources::{CheckIn, Input, Kind, RemoteProgress, Source, Target, Version};
use std::sync::Arc;
use url::Url;

mod sources;

#[allow(dead_code, unexpected_cfgs)]
#[path = "../../../../crates/waveflow-core/src/fnos/client.rs"]
mod fnos;

type Result<T, E = String> = std::result::Result<T, E>;

uniffi::setup_scaffolding!();

#[derive(Debug, thiserror::Error, uniffi::Error)]
pub enum MediaError {
    #[error("auth")]
    Auth,
    #[error("network")]
    Network,
    #[error("missing")]
    Missing,
    #[error("invalid")]
    Invalid,
    #[error("server")]
    Server,
}

impl From<String> for MediaError {
    /// 只把有限的业务原因交给 Android，不附带请求、凭据或服务地址。
    fn from(code: String) -> Self {
        match code.as_str() {
            "auth" => Self::Auth,
            "network" => Self::Network,
            "missing" => Self::Missing,
            "invalid" => Self::Invalid,
            _ => Self::Server,
        }
    }
}

#[derive(uniffi::Record)]
pub struct LibraryEntry {
    pub key: String,
    pub name: String,
    pub folder: bool,
    pub detail: String,
    pub cover_tag: String,
    pub backdrop_tag: String,
    pub overview: String,
    pub genres: Vec<String>,
    pub rating: Option<f64>,
    pub minutes: i32,
    pub position: i32,
    pub finished: bool,
    pub updated: String,
    pub version: Option<String>,
}

#[derive(uniffi::Record)]
pub struct SeriesCast {
    pub name: String,
    pub role: String,
    pub director: bool,
    pub id: Option<String>,
    pub tag: Option<String>,
}

#[derive(uniffi::Record)]
pub struct SeriesDetails {
    pub entry: LibraryEntry,
    pub people: Vec<SeriesCast>,
    pub logo: Option<String>,
}

#[derive(uniffi::Record)]
pub struct MediaTrack {
    pub label: String,
    pub language: String,
    pub codec: String,
    pub profile: String,
    pub channels: Option<i32>,
}

#[derive(uniffi::Record)]
pub struct EpisodeMedia {
    pub title: String,
    pub format: String,
    pub video: String,
    pub file_name: String,
    pub added_date: String,
    pub resolution: String,
    pub video_codec: String,
    pub dynamic_range: String,
    pub frame_rate: Option<f64>,
    pub video_bitrate: Option<i64>,
    pub bytes: Option<i64>,
    pub audio: Vec<MediaTrack>,
    pub subtitles: Vec<MediaTrack>,
}

#[derive(uniffi::Record)]
pub struct MovieDetails {
    pub has_trailer: bool,
    pub entry: Option<LibraryEntry>,
    pub people: Vec<SeriesCast>,
    pub logo: Option<String>,
    pub classification: String,
    pub countries: Vec<String>,
    pub versions: Vec<Original>,
    pub media: std::collections::HashMap<String, EpisodeMedia>,
}

#[derive(Clone, uniffi::Record)]
pub struct PlaybackChapter {
    pub second: i32,
    pub title: String,
}

/// 只解析服务端给出的有效章节时间，不从简介或总时长猜片头。
fn playback_chapters(body: &serde_json::Value) -> Vec<PlaybackChapter> {
    body["Chapters"]
        .as_array()
        .into_iter()
        .flatten()
        .take(256)
        .filter_map(|chapter| {
            let ticks = chapter["StartPositionTicks"].as_u64()?;
            let second = i32::try_from(ticks / 10_000_000).ok()?;
            let title = chapter["MarkerType"]
                .as_str()
                .filter(|kind| {
                    matches!(
                        *kind,
                        "IntroStart" | "IntroEnd" | "CreditsStart" | "CreditsEnd"
                    )
                })
                .or_else(|| chapter["Name"].as_str())
                .unwrap_or_default()
                .chars()
                .take(96)
                .collect();
            Some(PlaybackChapter { second, title })
        })
        .collect()
}

/// 版本与续播位置统一由同一份原片响应推导，不能跨版本套用进度。
fn original_versions(body: &serde_json::Value) -> Result<Vec<Original>, MediaError> {
    let (progress, versions) = sources::originals(body)?;
    let chapters = playback_chapters(body);
    Ok(versions
        .into_iter()
        .map(|(entry, bytes)| {
            let remote = progress.as_ref();
            let baseline = remote.and_then(|value| snapshot(value, &entry.id));
            let resume_at = remote
                .filter(|value| baseline.is_some() && !value.finished)
                .and_then(|value| i32::try_from(value.position).ok())
                .unwrap_or_default();
            Original {
                id: entry.id,
                title: entry.title,
                baseline,
                resume_at,
                bytes,
                chapters: chapters.clone(),
            }
        })
        .collect())
}

#[derive(uniffi::Record)]
pub struct HomeItem {
    pub entry: LibraryEntry,
    pub work: Option<String>,
    pub library: String,
    pub date: String,
    pub progress: i32,
    pub people: Vec<String>,
    pub collection: Option<String>,
    pub original_title: String,
}

#[derive(uniffi::Record)]
pub struct CatalogPage {
    pub items: Vec<HomeItem>,
    pub folders: Vec<String>,
    pub next: Option<i32>,
}

impl From<sources::Item> for LibraryEntry {
    /// 目录与首页共用精简元数据，播放时再查询文件版本。
    fn from(item: sources::Item) -> Self {
        let feature = item.feature.unwrap_or_default();
        let remote = feature.remote;
        Self {
            key: item.key,
            name: item.name,
            folder: item.folder,
            detail: item.detail,
            cover_tag: feature.tags[0].clone(),
            backdrop_tag: feature.tags[1].clone(),
            overview: feature.overview.chars().take(2000).collect(),
            genres: feature.genres,
            rating: feature.rating,
            minutes: feature
                .minutes
                .and_then(|value| value.try_into().ok())
                .unwrap_or_default(),
            position: remote
                .as_ref()
                .and_then(|value| value.position.try_into().ok())
                .unwrap_or_default(),
            finished: remote.as_ref().is_some_and(|value| value.finished),
            updated: remote
                .as_ref()
                .and_then(|value| value.updated.clone())
                .unwrap_or_default(),
            version: remote.and_then(|value| value.version),
        }
    }
}

#[derive(uniffi::Record)]
pub struct Original {
    pub id: String,
    pub title: String,
    pub baseline: Option<String>,
    pub resume_at: i32,
    pub bytes: Option<i64>,
    pub chapters: Vec<PlaybackChapter>,
}

#[derive(uniffi::Record)]
pub struct LocalWatch {
    pub key: String,
    pub version: String,
    pub baseline: String,
    pub position: i32,
    pub duration: i32,
    pub finished: bool,
}

#[derive(uniffi::Record)]
pub struct Caption {
    pub title: String,
    pub language: String,
    pub candidates: Vec<String>,
}

#[derive(uniffi::Record)]
pub struct TransferRequest {
    pub address: String,
    pub headers: std::collections::HashMap<String, String>,
    pub server: String,
    pub account: String,
    pub captions: Vec<Caption>,
}

#[derive(uniffi::Object)]
pub struct MediaLibrary {
    source: Source,
    secret: String,
    logos: std::sync::Mutex<std::collections::HashMap<String, String>>,
}

/// 网络来源复用桌面协议，设备文件由 Android 系统选择器授权。
#[uniffi::export(async_runtime = "tokio")]
pub async fn connect_source(
    provider: String,
    endpoint: String,
    username: String,
    password: String,
) -> Result<Arc<MediaLibrary>, MediaError> {
    let kind = match provider.as_str() {
        "fn" => Kind::Fn,
        "emby" => Kind::Emby,
        "jellyfin" => Kind::Jellyfin,
        "dav" => Kind::Dav,
        "http" => Kind::Http,
        _ => return Err(MediaError::Invalid),
    };
    let (mut source, secret) = Source::connect(Input {
        name: provider,
        kind,
        endpoint,
        username: username.clone(),
        password,
    })
    .await?;
    if source.kind == Kind::Dav {
        source.account = username;
    }
    if source.kind == Kind::Http {
        let url = Url::parse(&source.endpoint).map_err(|_| MediaError::Invalid)?;
        source.name = url
            .path_segments()
            .and_then(|mut segments| segments.next_back())
            .filter(|segment| !segment.is_empty())
            .unwrap_or("HTTP")
            .to_owned();
    }
    Ok(Arc::new(MediaLibrary {
        source,
        secret,
        logos: Default::default(),
    }))
}

/// 只接受 Android 解密后的媒体会话，保留登录时的设备标识。
#[uniffi::export]
pub fn restore_source(
    provider: String,
    address: String,
    session: String,
) -> Result<Arc<MediaLibrary>, MediaError> {
    let (source, secret): (Source, String) =
        serde_json::from_str(&session).map_err(|_| MediaError::Invalid)?;
    sources::validate_session(&source, &provider, &address)?;
    if secret.is_empty() {
        return Err(MediaError::Invalid);
    }
    Ok(Arc::new(MediaLibrary {
        source,
        secret,
        logos: Default::default(),
    }))
}

/// 指定文件版本必须仍存在且确实被选中，不能接受在线播放的首版本回退。
fn ensure_version(versions: &[Version], requested: &str) -> Result<(), MediaError> {
    if requested.is_empty()
        || !versions
            .iter()
            .any(|item| item.active && item.id == requested)
    {
        return Err(MediaError::Missing);
    }
    Ok(())
}

/// 授权头只能发往原服务的协议、主机、端口及根目录。
fn check_destination(endpoint: &str, target: &Url) -> Result<(), MediaError> {
    let base = Url::parse(endpoint).map_err(|_| MediaError::Invalid)?;
    if base.origin() != target.origin()
        || !target.username().is_empty()
        || target.password().is_some()
        || !base.path().ends_with('/')
        || !target.path().starts_with(base.path())
    {
        return Err(MediaError::Invalid);
    }
    Ok(())
}

/// 未知时长、版本不明或时间越界的记录不能作为离线写回基线。
fn snapshot(remote: &RemoteProgress, version: &str) -> Option<String> {
    if remote.version.as_deref() != Some(version)
        || !remote.duration.is_finite()
        || remote.duration <= 0.0
        || remote.position as f64 > remote.duration + 1.0
    {
        return None;
    }
    Some(format!(
        "{}:{}:{}:{}:{}",
        version,
        remote.position,
        remote.duration,
        remote.finished,
        remote.updated.as_deref().unwrap_or_default()
    ))
}

/// 远端已变更时即使本机秒数更大也不覆盖；重看和主动回退允许小于基线。
fn can_upload(local: &LocalWatch, remote: &RemoteProgress) -> bool {
    local.duration > 0
        && local.position > 0
        && local.position <= local.duration
        && local.finished == (local.position == local.duration)
        && (remote.duration - f64::from(local.duration)).abs() <= 2.0
        && snapshot(remote, &local.version).as_deref() == Some(local.baseline.as_str())
}

/// 服务端已经持有本机目标进度时只确认，不重复发送播放事件。
fn acknowledged(local: &LocalWatch, remote: &RemoteProgress) -> Option<String> {
    if remote.finished != local.finished
        || (!local.finished && remote.position != u64::try_from(local.position).ok()?)
        || (remote.duration - f64::from(local.duration)).abs() > 2.0
    {
        return None;
    }
    snapshot(remote, &local.version)
}

impl MediaLibrary {
    /// 记录飞牛原生字标路径，供后续图片请求直接复用而不重复查询详情。
    fn cache_logo(&self, key: &str, logo: Option<&sources::Logo>) {
        let Some(path) = logo.and_then(|logo| logo.native.as_deref()) else {
            return;
        };
        if let Ok(mut logos) = self.logos.lock() {
            logos.insert(key.to_owned(), path.to_owned());
        }
    }

    /// 只读取当前账号已查到的原生字标路径，缺失时由调用方重新查询。
    fn cached_logo(&self, key: &str) -> Option<String> {
        self.logos
            .lock()
            .ok()
            .and_then(|logos| logos.get(key).cloned())
    }

    /// 旧飞牛下载沿用原标识，其余协议即使共用地址和账号也不能串用断点。
    fn scope_server(&self) -> String {
        let endpoint = &self.source.endpoint;
        match self.source.kind {
            Kind::Fn => endpoint.clone(),
            Kind::Emby => format!("emby:{endpoint}"),
            Kind::Jellyfin => format!("jellyfin:{endpoint}"),
            Kind::Dav => format!("dav:{endpoint}"),
            Kind::Http => format!("http:{endpoint}"),
            Kind::Local => unreachable!(),
        }
    }

    /// 同源请求仅交给原生传输层，图片与视频使用相同的授权检查。
    fn authorized(
        &self,
        builder: RequestBuilder,
        captions: Vec<Caption>,
    ) -> Result<TransferRequest, MediaError> {
        let request = builder.build().map_err(|_| MediaError::Invalid)?;
        if self.source.kind == Kind::Http {
            if request.url().as_str() != self.source.endpoint {
                return Err(MediaError::Invalid);
            }
        } else {
            check_destination(&self.source.endpoint, request.url())?;
        }
        let mut headers = std::collections::HashMap::new();
        for (name, value) in request.headers() {
            headers.insert(
                name.as_str().to_owned(),
                value.to_str().map_err(|_| MediaError::Invalid)?.to_owned(),
            );
        }
        Ok(TransferRequest {
            address: request.url().to_string(),
            headers,
            server: self.scope_server(),
            account: self.source.account.clone(),
            captions,
        })
    }
}

#[uniffi::export]
impl MediaLibrary {
    /// 仅允许媒体服务器令牌交给系统密钥库加密，不导出 WebDAV 基本认证。
    pub fn session_data(&self) -> Result<String, MediaError> {
        if !self.source.kind.is_media_server() || self.secret.is_empty() {
            return Err(MediaError::Invalid);
        }
        serde_json::to_string(&(&self.source, &self.secret)).map_err(|_| MediaError::Invalid)
    }

    /// 仅用于本机计算任务标识，重登后先匹配来源和账号再解析原片。
    pub fn download_scope(&self) -> String {
        format!("{}\0{}", self.scope_server(), self.source.account)
    }
}

#[uniffi::export(async_runtime = "tokio")]
impl MediaLibrary {
    /// 只接收片库条目标识和图片版本，不接收任意 URL。
    pub async fn poster(
        &self,
        key: String,
        tag: String,
        wide: bool,
    ) -> Result<TransferRequest, MediaError> {
        let request = match key.strip_prefix("logo:") {
            Some(key) => {
                let mut native = self.cached_logo(key);
                if self.source.kind == Kind::Fn && native.is_none() {
                    let logo = sources::lookup_logo(&self.source, &self.secret, key)
                        .await
                        .ok()
                        .flatten();
                    self.cache_logo(key, logo.as_ref());
                    native = logo.and_then(|logo| logo.native);
                }
                match native {
                    Some(path) => fnos::native_image_request(&self.source, &self.secret, &path)?,
                    None => sources::title_logo(&self.source, &self.secret, key, &tag)?,
                }
            }
            None => self
                .source
                .artwork_request(&self.secret, &key, wide, &tag)?,
        };
        self.authorized(request, Vec::new())
    }

    /// 以空键打开根目录，子层只传已返回的条目键。
    pub async fn children(&self, key: String) -> Result<Vec<LibraryEntry>, MediaError> {
        let entries = self.source.browse(&self.secret, &key).await?;
        Ok(entries.into_iter().map(LibraryEntry::from).collect())
    }

    /// 只在字标缺失时查询当前作品的图片目录，不请求整部影片。
    pub async fn logo_tag(&self, key: String) -> Result<Option<String>, MediaError> {
        let logo = sources::lookup_logo(&self.source, &self.secret, &key).await?;
        self.cache_logo(&key, logo.as_ref());
        Ok(logo.map(|logo| logo.tag))
    }

    /// 剧级简介、背景与演职人员按需补齐，缺失时由客户端保留片架信息。
    pub async fn series_details(&self, key: String) -> Result<SeriesDetails, MediaError> {
        let id = key.strip_prefix("series:").ok_or(MediaError::Invalid)?;
        let body = self.source.media_metadata(&self.secret, id).await?;
        if body["Id"] != id || body["Type"] != "Series" {
            return Err(MediaError::Invalid);
        }
        let logo = sources::series_logo(&self.source, &self.secret, id, &body).await;
        self.cache_logo(&key, logo.as_ref());
        Ok(sources::series_details(
            &body,
            key,
            logo.map(|logo| logo.tag),
        )?)
    }

    /// 仅用户展开分集资料时读取原片参数，不向界面传递文件路径和认证信息。
    pub async fn episode_media(&self, key: String) -> Result<Vec<EpisodeMedia>, MediaError> {
        let id = key.strip_prefix("video:").ok_or(MediaError::Invalid)?;
        let body = self.source.media_metadata(&self.secret, id).await?;
        if body["Id"] != id {
            return Err(MediaError::Invalid);
        }
        Ok(sources::episode_media(&body))
    }

    /// 每次只读取一个账号的一页，页面切换或断网时由客户端停止翻页。
    pub async fn catalog_page(
        &self,
        parent: String,
        start: i32,
    ) -> Result<CatalogPage, MediaError> {
        Ok(sources::catalog_page(&self.source, &self.secret, &parent, start).await?)
    }

    /// 只使用服务器声明的本地预告，不解析外站链接。
    pub async fn trailers(&self, key: String) -> Result<Vec<LibraryEntry>, MediaError> {
        let id = key.strip_prefix("video:").ok_or(MediaError::Invalid)?;
        Ok(sources::trailers(&self.source, &self.secret, id).await?)
    }

    /// 首页按类型读取有限的最近条目，单个片架超时不拖住其他来源。
    pub async fn home_items(&self, section: String) -> Result<Vec<HomeItem>, MediaError> {
        Ok(sources::home_items(&self.source, &self.secret, &section).await?)
    }

    /// 只返回服务器现有原片，不把多个文件误标为转码清晰度。
    pub async fn originals(&self, key: String) -> Result<Vec<Original>, MediaError> {
        if !self.source.kind.is_media_server() {
            return Ok(vec![Original {
                id: "file".into(),
                title: "Original".into(),
                baseline: None,
                resume_at: 0,
                bytes: None,
                chapters: Vec::new(),
            }]);
        }
        let id = key.strip_prefix("video:").ok_or(MediaError::Invalid)?;
        let body = self.source.media_metadata(&self.secret, id).await?;
        if body["Id"] != id {
            return Err(MediaError::Server);
        }
        original_versions(&body)
    }

    /// 详情复用原片元数据；可选的海报和演职员缺失不能阻塞播放。
    pub async fn movie_details(&self, key: String) -> Result<MovieDetails, MediaError> {
        if !self.source.kind.is_media_server() {
            return Err(MediaError::Invalid);
        }
        let id = key.strip_prefix("video:").ok_or(MediaError::Invalid)?;
        let body = self.source.media_metadata(&self.secret, id).await?;
        if body["Id"] != id {
            return Err(MediaError::Server);
        }
        let logo = sources::movie_logo(&self.source, &self.secret, &body).await;
        self.cache_logo(&key, logo.as_ref());
        let versions = original_versions(&body)?;
        Ok(sources::movie_details(
            &body,
            key,
            versions,
            logo.map(|logo| logo.tag),
        ))
    }

    /// 用户主动同步时重新取会话，写入前核对进度，写后回读确认；冲突返回空值。
    pub async fn sync_progress(&self, local: LocalWatch) -> Result<Option<String>, MediaError> {
        if !self.source.kind.is_media_server() {
            return Ok(None);
        }
        let target = self
            .source
            .resolve(&self.secret, &local.key, Some(&local.version))
            .await?;
        let Target::Network(_, _, versions) = target else {
            return Err(MediaError::Invalid);
        };
        ensure_version(&versions, &local.version)?;
        let (feature, _) = self.source.item_details(&self.secret, &local.key).await?;
        let Some(remote) = feature.remote else {
            return Ok(None);
        };
        if let Some(known) = acknowledged(&local, &remote) {
            return Ok(Some(known));
        }
        if !can_upload(&local, &remote) {
            return Ok(None);
        }
        let Some(session) = versions
            .into_iter()
            .find(|entry| entry.active)
            .and_then(|entry| entry.session)
        else {
            return Ok(None);
        };
        let mut event = CheckIn {
            key: local.key.clone(),
            version: local.version.clone(),
            session,
            position: f64::from(local.position),
            paused: false,
            transcoding: false,
            event: "Start",
        };
        self.source.check_in(&self.secret, &event).await?;
        event.event = "Stop";
        self.source.check_in(&self.secret, &event).await?;
        let (feature, _) = self.source.item_details(&self.secret, &local.key).await?;
        Ok(feature
            .remote
            .and_then(|value| acknowledged(&local, &value)))
    }

    /// 只交给原生传输层在内存中使用，不把认证头写入队列或界面。
    pub async fn transfer(
        &self,
        key: String,
        version: String,
    ) -> Result<TransferRequest, MediaError> {
        if !self.source.kind.is_media_server() {
            if version != "file" || (self.source.kind == Kind::Http && key != "stream") {
                return Err(MediaError::Missing);
            }
            let Target::Network(builder, _, _) =
                self.source.resolve(&self.secret, &key, None).await?
            else {
                return Err(MediaError::Invalid);
            };
            return self.authorized(*builder, Vec::new());
        }
        let target = self
            .source
            .resolve(&self.secret, &key, Some(&version))
            .await?;
        let Target::Network(builder, sidecars, versions) = target else {
            return Err(MediaError::Invalid);
        };
        ensure_version(&versions, &version)?;
        let mut captions = Vec::new();
        for sidecar in sidecars {
            let mut candidates = Vec::new();
            for url in sources::subtitle_urls(&sidecar) {
                check_destination(&self.source.endpoint, url)?;
                candidates.push(url.to_string());
            }
            captions.push(Caption {
                title: sidecar.title,
                language: sidecar.lang,
                candidates,
            });
        }
        self.authorized(*builder, captions)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    /// 恢复保留原设备和账号；不得跨协议、跨主机或导出基本认证信息。
    #[test]
    fn restore_only_matching_media_sessions() {
        let address = "https://example.org/media/";
        let mut library = MediaLibrary {
            source: Source {
                id: uuid::Uuid::new_v4().to_string(),
                name: "emby".into(),
                kind: Kind::Emby,
                endpoint: address.into(),
                account: "user1".into(),
                secured: true,
            },
            secret: "fixture".into(),
            logos: Default::default(),
        };
        let data = library.session_data().unwrap();
        let first = restore_source("emby".into(), address.into(), data.clone()).unwrap();
        assert_eq!(first.download_scope(), library.download_scope());
        assert_eq!(first.source.id, library.source.id);
        assert!(restore_source("fn".into(), address.into(), data.clone()).is_err());
        assert!(restore_source("emby".into(), "https://other.org/".into(), data).is_err());
        library.source.account = "user2".into();
        assert_ne!(first.download_scope(), library.download_scope());
        library.source.kind = Kind::Dav;
        assert!(library.session_data().is_err());
    }

    /// 主动回退可同步，异端快进、同秒更新和换版必须阻止。
    #[test]
    fn compare_before_uploading_offline_progress() {
        let mut remote = RemoteProgress {
            version: Some("hd".into()),
            position: 50,
            duration: 100.0,
            finished: false,
            updated: Some("before".into()),
        };
        let local = LocalWatch {
            key: "video:movie".into(),
            version: "hd".into(),
            baseline: snapshot(&remote, "hd").unwrap(),
            position: 20,
            duration: 100,
            finished: false,
        };
        assert!(can_upload(&local, &remote));
        remote.updated = Some("later".into());
        assert!(!can_upload(&local, &remote));
        remote.position = 80;
        assert!(!can_upload(&local, &remote));
        remote.position = 20;
        assert!(acknowledged(&local, &remote).is_some());
        remote.version = Some("other".into());
        assert!(acknowledged(&local, &remote).is_none());
        remote.version = None;
        assert!(snapshot(&remote, "hd").is_none());
    }

    /// 同名目录与相似域名都不是原服务，不能携带认证头。
    #[test]
    fn restrict_transfer_to_library_root() {
        let base = "https://nas.example/media/";
        let valid = Url::parse("https://nas.example:443/media/Videos/1/stream").unwrap();
        assert!(check_destination(base, &valid).is_ok());
        for address in [
            "https://nas.example.net/media/",
            "https://nas.example:8443/media/",
            "http://nas.example/media/",
            "https://nas.example/media2/",
            "https://nas.example/media/../private/",
        ] {
            assert!(check_destination(base, &Url::parse(address).unwrap()).is_err());
        }
    }

    /// 服务端标记优先于展示名，时间无效的章节不得生成跳转按钮。
    #[test]
    fn chapter_marker_boundaries() {
        let body = serde_json::json!({
            "Chapters": [
                {"Name": "Chapter 1", "StartPositionTicks": 0, "MarkerType": "IntroStart"},
                {"Name": "IntroEnd", "StartPositionTicks": 125000000},
                {"Name": "Credits", "StartPositionTicks": -1},
                {"Name": "IntroStart"}
            ]
        });
        let chapters = playback_chapters(&body);
        assert_eq!(chapters.len(), 2);
        assert_eq!(chapters[0].title, "IntroStart");
        assert_eq!(chapters[1].second, 12);
    }

    /// 详情按版本标识关联音轨，不因缺失条目串到其他原片。
    #[test]
    fn movie_details_match_original_ids() {
        let body = serde_json::json!({
            "Name": "Sample", "Type": "Movie", "ImageTags": {"Logo": "tag_1"},
            "People": [{"Name": "Actor", "Type": "Actor", "Role": "Lead"}],
            "MediaSources": [
                {"Name": "Missing id"},
                {"Id": "one", "Container": "mkv"},
                {"Id": "two", "MediaStreams": [{"Type": "Audio", "Codec": "aac"}]}
            ]
        });
        let versions = original_versions(&body).unwrap();
        let info = sources::movie_details(&body, "video:demo".into(), versions, None);
        assert_eq!(info.versions.len(), 2);
        assert_eq!(info.media["one"].format, "MKV");
        assert_eq!(info.media["two"].audio[0].label, "AAC");
        assert_eq!(info.logo.as_deref(), Some("tag_1"));
        assert_eq!(info.people[0].role, "Lead");
        assert!(!info.entry.unwrap().folder);
    }

    /// 播放可回退到存在的第一版，下载绝不能把回退版本拼接进旧文件。
    #[test]
    fn download_requires_an_exact_active_version() {
        let body = serde_json::json!({"MediaSources": [{"Id": "original", "Size": 100}]});
        let (_, mut files) = sources::originals(&body).unwrap();
        let (mut original, size) = files.pop().unwrap();
        assert_eq!(size, Some(100));
        assert!(ensure_version(std::slice::from_ref(&original), "original").is_ok());
        assert!(ensure_version(std::slice::from_ref(&original), "removed").is_err());
        original.active = false;
        assert!(ensure_version(&[original], "original").is_err());
    }
}
