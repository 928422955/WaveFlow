use super::http::{
    checked_artwork, client, dav_url, document, endpoint, identifier, json_body, local_target,
    required, send, with_auth,
};
use super::model::{CheckIn, Credit, Feature, Kind, Logo, Sidecar, Source, Target, Version};
use super::parse::{
    choose_version, dav_subtitles_from_xml, display_names, display_text, fn_subtitles, listed_logo,
    media_info, movie_source_id,
};
use crate::Result;
use percent_encoding::percent_decode_str;
use reqwest::{Method, RequestBuilder};
use serde_json::{Value, json};
use std::io::Write;
use std::path::Path;
use std::time::Duration;
use tempfile::{Builder, NamedTempFile};
use uuid::Uuid;

#[cfg(any(feature = "desktop", feature = "mobile-streaming"))]
use super::dlna;

impl Source {
    #[cfg(feature = "desktop")]
    pub async fn biography(&self, secret: &str, id: &str) -> Result<Value> {
        if !self.kind.is_media_server() {
            return Err("invalid".into());
        }
        let body = self.media_metadata(secret, id).await?;
        if body["Id"] != id || body["Type"] != "Person" {
            return Err("missing".into());
        }
        let bio = body["Overview"]
            .as_str()
            .map(|text| text.trim().chars().take(2400).collect::<String>());
        let born =
            display_text(&body["PremiereDate"]).and_then(|date| date.get(..10).map(str::to_owned));
        let places = display_names(&body["ProductionLocations"]);
        Ok(json!({"bio":bio,"born":born,"places":places}))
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
        #[cfg(any(feature = "desktop", feature = "mobile-streaming"))]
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
        dav_subtitles_from_xml(&parent, stem, &xml)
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
                #[cfg(any(feature = "desktop", feature = "mobile-streaming"))]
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
                #[cfg(all(feature = "desktop", windows))]
                self.connect_share(secret).await?;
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
            Kind::Dav => {
                let url = dav_url(&self.endpoint, key)?;
                let request = with_auth(http.get(url.clone()), secret);
                #[cfg(feature = "desktop")]
                if percent_decode_str(url.path())
                    .decode_utf8_lossy()
                    .to_ascii_lowercase()
                    .ends_with(".strm")
                {
                    return super::http::dav_playlist(request).await;
                }
                request
            }
            #[cfg(any(feature = "desktop", feature = "mobile-streaming"))]
            Kind::Dlna => return dlna::resolve(self, key).await,
            Kind::Http => http.get(&self.endpoint),
        };
        Ok(Target::Network(Box::new(request), Vec::new(), Vec::new()))
    }
}
