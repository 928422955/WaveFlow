use originals::{acknowledged, can_upload, original_versions};
use reqwest::RequestBuilder;
use sources::{CheckIn, Input, Kind, Source, Target, Version};
use std::{
    collections::HashMap,
    sync::{Arc, Mutex},
};
use stream_options::{non_negative, stream_output, stream_quality};
use transfer::{caption_requests, check_source_destination, ensure_version};
use url::Url;

mod fnos;
mod originals;
mod player;
mod sources;
mod stream_options;
mod transfer;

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
    #[error("quality-incompatible")]
    QualityIncompatible,
    #[error("quality-denied")]
    QualityDenied,
    #[error("quality-unavailable")]
    QualityUnavailable,
    #[error("quality-rejected")]
    QualityRejected,
}

impl From<String> for MediaError {
    /// 只把有限的业务原因交给 Android，不附带请求、凭据或服务地址。
    fn from(code: String) -> Self {
        match code.as_str() {
            "auth" => Self::Auth,
            "network" => Self::Network,
            "missing" => Self::Missing,
            "invalid" => Self::Invalid,
            "qualityIncompatible" => Self::QualityIncompatible,
            "qualityAuthorization" => Self::QualityDenied,
            "qualityUnavailable" => Self::QualityUnavailable,
            "qualityRejected" | "qualityRollback" => Self::QualityRejected,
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
    pub season_key: Option<String>,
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

#[derive(Clone, Debug, PartialEq, uniffi::Record)]
pub struct StreamQuality {
    pub resolution: String,
    pub bitrate: i64,
}

#[derive(uniffi::Record)]
pub struct StreamOutput {
    pub duration: f64,
    pub audio_index: Option<i32>,
    pub audio_ordinal: i32,
    pub subtitle_index: Option<i32>,
    pub subtitle_ordinal: i32,
    pub subtitle_enabled: bool,
    pub stereo: bool,
    pub sdr: bool,
}

#[derive(uniffi::Record)]
pub struct TranscodeStream {
    pub id: String,
    pub address: String,
}

#[derive(uniffi::Object)]
pub struct MediaLibrary {
    source: Source,
    secret: String,
    logos: std::sync::Mutex<std::collections::HashMap<String, String>>,
    transcodes: Mutex<HashMap<String, Arc<fnos::playback::Transcode>>>,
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
        "dlna" => Kind::Dlna,
        "http" => Kind::Http,
        _ => return Err(MediaError::Invalid),
    };
    let (mut source, secret) = Source::connect(Input {
        name: if kind == Kind::Dlna {
            String::new()
        } else {
            provider
        },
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
        transcodes: Default::default(),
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
        transcodes: Default::default(),
    }))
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
            Kind::Dlna => format!("dlna:{endpoint}"),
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
        check_source_destination(&self.source, request.url())?;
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

    pub fn is_fn(&self) -> bool {
        self.source.kind == Kind::Fn
    }

    pub fn stop_transcode(&self, id: String) {
        if let Ok(mut streams) = self.transcodes.lock() {
            streams.remove(&id);
        }
    }
}

#[uniffi::export(async_runtime = "tokio")]
impl MediaLibrary {
    /// 只读取当前版本声明的档位，不伪造服务端未提供的清晰度。
    pub async fn stream_qualities(
        &self,
        key: String,
        version: String,
    ) -> Result<Vec<StreamQuality>, MediaError> {
        if !self.is_fn() {
            return Ok(Vec::new());
        }
        let active = self.active_version(&key, &version).await?;
        let choices =
            fnos::playback::version_choices(&self.source, &self.secret, &key, &active).await?;
        Ok(choices
            .into_iter()
            .filter_map(|quality| {
                let bitrate = i64::try_from(quality.bitrate()).ok()?;
                Some(StreamQuality {
                    resolution: quality.resolution().to_owned(),
                    bitrate,
                })
            })
            .collect())
    }

    /// 首次切档创建新会话，调用方在播放器交接成功后再释放旧会话。
    pub async fn start_transcode(
        &self,
        id: String,
        key: String,
        version: String,
        quality: StreamQuality,
        seconds: i64,
        output: StreamOutput,
    ) -> Result<TranscodeStream, MediaError> {
        if !self.is_fn() {
            return Err(MediaError::Invalid);
        }
        let active = self.active_version(&key, &version).await?;
        let quality = stream_quality(quality)?;
        let seconds = non_negative(seconds)?;
        let output = stream_output(output)?;
        let stream = fnos::playback::prepare(
            &self.source,
            &self.secret,
            &key,
            fnos::playback::Selection {
                previous: &active,
                refreshed: &active,
                current: None,
                quality: &quality,
                seconds,
                output: &output,
            },
        )
        .await?;
        let address = stream.address.clone();
        self.store_transcode(id.clone(), stream)?;
        Ok(TranscodeStream { id, address })
    }

    /// 新档位先保持旧会话可回退，交接完成后再由调用方停止旧会话。
    pub async fn change_transcode(
        &self,
        id: String,
        previous_id: String,
        key: String,
        version: String,
        quality: StreamQuality,
        seconds: i64,
        output: StreamOutput,
    ) -> Result<TranscodeStream, MediaError> {
        if !self.is_fn() {
            return Err(MediaError::Invalid);
        }
        let previous = self
            .transcodes
            .lock()
            .map_err(|_| MediaError::Server)?
            .get(&previous_id)
            .cloned()
            .ok_or(MediaError::Missing)?;
        let active = self.active_version(&key, &version).await?;
        let quality = stream_quality(quality)?;
        let seconds = non_negative(seconds)?;
        let output = stream_output(output)?;
        let stream = fnos::playback::prepare(
            &self.source,
            &self.secret,
            &key,
            fnos::playback::Selection {
                previous: &active,
                refreshed: &active,
                current: Some(previous.as_ref()),
                quality: &quality,
                seconds,
                output: &output,
            },
        )
        .await?;
        let address = stream.address.clone();
        self.store_transcode(id.clone(), stream)?;
        Ok(TranscodeStream { id, address })
    }
}

impl MediaLibrary {
    async fn active_version(&self, key: &str, requested: &str) -> Result<Version, MediaError> {
        let target = self
            .source
            .resolve(&self.secret, key, Some(requested))
            .await?;
        let Target::Network(_, _, versions) = target else {
            return Err(MediaError::Invalid);
        };
        ensure_version(&versions, requested)?;
        versions
            .into_iter()
            .find(|entry| entry.active && entry.id == requested)
            .ok_or(MediaError::Missing)
    }

    fn store_transcode(
        &self,
        id: String,
        stream: fnos::playback::Transcode,
    ) -> Result<(), MediaError> {
        self.transcodes
            .lock()
            .map_err(|_| MediaError::Server)?
            .insert(id, Arc::new(stream));
        Ok(())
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
            None if self.source.kind == Kind::Dlna => {
                if wide {
                    return Err(MediaError::Missing);
                }
                let url = sources::dlna::artwork_url(&self.source, &key, &tag)
                    .await
                    .map_err(|code: String| MediaError::from(code))?;
                sources::client()?.get(url)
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
            let Target::Network(builder, sidecars, _) =
                self.source.resolve(&self.secret, &key, None).await?
            else {
                return Err(MediaError::Invalid);
            };
            let captions = caption_requests(&self.source, sidecars)?;
            return self.authorized(*builder, captions);
        }
        let target = self
            .source
            .resolve(&self.secret, &key, Some(&version))
            .await?;
        let Target::Network(builder, sidecars, versions) = target else {
            return Err(MediaError::Invalid);
        };
        ensure_version(&versions, &version)?;
        let captions = caption_requests(&self.source, sidecars)?;
        self.authorized(*builder, captions)
    }
}

#[cfg(test)]
mod tests;
