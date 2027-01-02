use super::http::{
    client, dav_items, dav_url, document, endpoint, identifier, json_body, local_items, required,
    with_auth,
};
use super::model::{Feature, Input, Item, Kind, Source};
#[cfg(feature = "desktop")]
use super::parse::DirectoryMetadata;
use super::parse::item_detail;
#[cfg(not(feature = "desktop"))]
use super::parse::merge_episodes;
use crate::Result;
use base64::{Engine, engine::general_purpose::STANDARD};
#[cfg(feature = "desktop")]
use futures_util::{StreamExt, stream};
use reqwest::{Method, RequestBuilder};
use serde_json::{Value, json};
use std::time::Duration;
use uuid::Uuid;

#[cfg(any(feature = "desktop", feature = "mobile-streaming"))]
use super::dlna;

impl Source {
    /// 各协议使用各自的鉴权头，媒体地址和查询参数不携带令牌。
    pub(crate) fn media_request(&self, request: RequestBuilder, secret: &str) -> RequestBuilder {
        let identity = format!(
            r#"Client="WaveFlow", Device="{}", DeviceId="{}", Version="{}""#,
            std::env::consts::OS,
            self.id,
            env!("CARGO_PKG_VERSION")
        );
        let request = match self.kind {
            Kind::Jellyfin => {
                let mut value = format!("MediaBrowser {identity}");
                if !secret.is_empty() {
                    value.push_str(&format!(r#", Token="{secret}""#));
                }
                return request.header("Authorization", value);
            }
            Kind::Emby if !secret.is_empty() => request.header(
                "Authorization",
                format!(r#"Emby UserId="{}", {identity}"#, self.account),
            ),
            Kind::Emby => request.header("Authorization", format!("Emby {identity}")),
            Kind::Fn => request.header("X-Emby-Authorization", format!("MediaBrowser {identity}")),
            _ => return request,
        };
        if secret.is_empty() {
            return request;
        }
        request.header("X-Emby-Token", secret)
    }

    /// 新建来源，媒体服务器只保留会话凭据，WebDAV 使用独立的凭据条目。
    pub async fn connect(input: Input) -> Result<(Self, String)> {
        if input.endpoint.trim().is_empty() {
            return Err("invalid".into());
        }
        let address = match input.kind {
            Kind::Local => input.endpoint.trim().to_owned(),
            #[cfg(any(feature = "desktop", feature = "mobile-streaming"))]
            Kind::Dlna => endpoint(&input.endpoint, false)?.to_string(),
            _ => endpoint(&input.endpoint, input.kind != Kind::Http)?.to_string(),
        };
        let mut source = Self {
            id: Uuid::new_v4().to_string(),
            name: input.name.trim().to_owned(),
            kind: input.kind,
            endpoint: address,
            account: String::new(),
            secured: false,
        };
        #[cfg(any(feature = "desktop", feature = "mobile-streaming"))]
        if source.kind == Kind::Dlna {
            dlna::validate(&mut source).await?;
            return Ok((source, String::new()));
        }
        if source.name.is_empty() {
            return Err("invalid".into());
        }
        let secret = match source.kind {
            Kind::Fn | Kind::Emby | Kind::Jellyfin => {
                let (account, secret) = source.sign_in(&input.username, &input.password).await?;
                source.account = account;
                secret
            }
            #[cfg(all(feature = "desktop", windows))]
            Kind::Local if !input.username.is_empty() => {
                super::share::root(&source.endpoint)?;
                if input.username.contains('\0')
                    || input.password.is_empty()
                    || input.password.contains('\0')
                {
                    return Err("invalid".into());
                }
                source.account = input.username;
                input.password
            }
            Kind::Dav if !input.username.is_empty() => {
                format!(
                    "Basic {}",
                    STANDARD.encode(format!("{}:{}", input.username, input.password))
                )
            }
            _ => String::new(),
        };
        source.secured = !secret.is_empty();
        Ok((source, secret))
    }

    /// 登录仅使用已验证的服务器根地址和当前来源的设备标识。
    pub(crate) async fn sign_in(&self, username: &str, password: &str) -> Result<(String, String)> {
        if !self.kind.is_media_server() || username.trim().is_empty() || password.is_empty() {
            return Err("invalid".into());
        }
        let request = self
            .media_request(
                client()?.post(format!("{}Users/AuthenticateByName", self.endpoint)),
                "",
            )
            .json(&json!({"Username":username,"Pw":password}));
        let response = json_body(request).await?;
        let account = identifier(required(&response["User"]["Id"])?)?;
        Ok((account.into(), required(&response["AccessToken"])?.into()))
    }

    /// 读取当前层，文件系统操作放到阻塞线程，避免离线共享阻塞其他来源。
    pub async fn browse(&self, secret: &str, key: &str) -> Result<Vec<Item>> {
        match self.kind {
            Kind::Local => {
                #[cfg(all(feature = "desktop", windows))]
                self.connect_share(secret).await?;
                let root = self.endpoint.clone();
                let key = key.to_owned();
                tokio::task::spawn_blocking(move || local_items(&root, &key))
                    .await
                    .map_err(|_| "storage")?
            }
            Kind::Fn | Kind::Emby | Kind::Jellyfin => self.media_items(secret, key).await,
            #[cfg(any(feature = "desktop", feature = "mobile-streaming"))]
            Kind::Dlna => dlna::browse(self, key).await,
            Kind::Dav => {
                let url = dav_url(&self.endpoint, key)?;
                let request = client()?.request(Method::from_bytes(b"PROPFIND").unwrap(),url.clone())
                    .header("Depth","1").header("Content-Type","application/xml")
                    .body(r#"<?xml version="1.0"?><propfind xmlns="DAV:"><prop><resourcetype/><getcontentlength/></prop></propfind>"#);
                let data = document(with_auth(request, secret)).await?;
                dav_items(&url, &data)
            }
            Kind::Http => Ok(vec![Item {
                feature: None,
                key: "stream".into(),
                name: self.name.clone(),
                folder: false,
                detail: "HTTP".into(),
            }]),
        }
    }

    /// 人物查询单独限定当前账号、服务端人物编号和职务，不能将虚拟结果写入目录索引。
    pub async fn person_titles(
        &self,
        secret: &str,
        person: &str,
        director: bool,
    ) -> Result<Vec<Item>> {
        if !self.kind.is_media_server() {
            return Err("invalid".into());
        }
        let role = if director { "Director" } else { "Actor" };
        self.media_items(secret, &format!("person:{role}:{}", identifier(person)?))
            .await
    }

    /// 非首屏请求不推送中间结果，目录交给调用方一次性发布。
    pub(super) async fn media_items(&self, secret: &str, key: &str) -> Result<Vec<Item>> {
        self.collect_media(secret, key, None, false).await
    }

    /// 首次打开文件夹时回传已校验的首批，完整目录仍须所有分页成功。
    #[cfg(feature = "desktop")]
    pub async fn preview_folder(
        &self,
        secret: &str,
        key: &str,
        preview: impl FnOnce(&[Item]) + Send,
    ) -> Result<Vec<Item>> {
        if !self.kind.is_media_server() || !key.starts_with("folder:") {
            return Err("invalid".into());
        }
        self.collect_media(secret, key, Some(Box::new(preview)), false)
            .await
    }

    #[cfg(feature = "desktop")]
    pub async fn inspect_season_folder(&self, secret: &str, key: &str) -> Result<Vec<Item>> {
        if !self.kind.is_media_server() || !key.starts_with("folder:") {
            return Err("invalid".into());
        }
        self.collect_media(secret, key, None, true).await
    }

    /// 服务器拒绝大页时从相同偏移恢复小页，季和人物查询保持原策略。
    async fn collect_media(
        &self,
        secret: &str,
        key: &str,
        mut preview: Option<Box<dyn FnOnce(&[Item]) + Send + '_>>,
        single_page: bool,
    ) -> Result<Vec<Item>> {
        let user = &self.account;
        let parts: Vec<_> = key.split(':').collect();
        let route = match parts.as_slice() {
            [""] if self.kind == Kind::Jellyfin => format!("UserViews?userId={user}"),
            [""] => format!("Users/{user}/Views"),
            ["person", role @ ("Actor" | "Director"), id] => {
                let base = if self.kind == Kind::Jellyfin {
                    format!("Items?UserId={user}&EnableUserData=true")
                } else {
                    format!("Users/{user}/Items?EnableUserData=true")
                };
                format!(
                    "{base}&PersonIds={}&PersonTypes={role}&IncludeItemTypes=Movie,Series&Recursive=true&Limit=100&Fields=People,Genres,ProviderIds,ChildCount&SortBy=ProductionYear&SortOrder=Descending",
                    identifier(id)?
                )
            }
            ["folder", id] if self.kind == Kind::Jellyfin => format!(
                "Items?UserId={user}&ParentId={}&Fields=MediaSources,Overview,Genres,ChildCount,ProviderIds,OriginalTitle&EnableUserData=true",
                identifier(id)?
            ),
            ["folder", id] => format!(
                "Users/{user}/Items?ParentId={}&Fields=MediaSources,Overview,Genres,UserData,ChildCount,RecursiveItemCount,ProviderIds,OriginalTitle",
                identifier(id)?
            ),
            ["series", id] => format!("Shows/{}/Seasons?UserId={user}", identifier(id)?),
            ["season", show, id] if self.kind == Kind::Jellyfin => format!(
                "Shows/{}/Episodes?UserId={user}&SeasonId={}&Fields=MediaSources,Overview,Genres&EnableUserData=true",
                identifier(show)?,
                identifier(id)?
            ),
            ["season", show, id] => format!(
                "Shows/{}/Episodes?UserId={user}&SeasonId={}&Fields=MediaSources,Overview,Genres,UserData",
                identifier(show)?,
                identifier(id)?
            ),
            _ => return Err("invalid".into()),
        };
        let http = client()?;
        let mut offset = 0;
        let mut season_total = None;
        let mut limit = 200;
        let mut seen = std::collections::HashSet::new();
        let mut items = Vec::new();
        #[cfg(feature = "desktop")]
        let mut metadata = DirectoryMetadata::default();
        loop {
            let mut request = http.get(format!("{}{route}", self.endpoint));
            if parts[0] == "folder" {
                request = request.query(&[("Limit", limit)]);
            }
            if offset > 0 {
                request = request.query(&[("StartIndex", offset)]);
            }
            let body = match json_body(self.media_request(request, secret)).await {
                Err(error)
                    if limit > 200
                        && matches!(error.as_str(), "server" | "tooLarge" | "protocol") =>
                {
                    limit = 200;
                    continue;
                }
                result => result?,
            };
            if limit > 200
                && (body["Items"].as_array().is_none_or(Vec::is_empty)
                    || body["TotalRecordCount"].as_u64().is_none())
            {
                limit = 200;
                continue;
            }
            let list = body["Items"].as_array().ok_or("protocol")?;
            if single_page
                && (list.len() > 200
                    || body["TotalRecordCount"]
                        .as_u64()
                        .is_some_and(|total| total != list.len() as u64))
            {
                return Ok(Vec::new());
            }
            #[cfg(feature = "desktop")]
            metadata.finish(&mut items).await?;
            if parts[0] == "folder"
                && offset == 0
                && list.len() == 200
                && body["TotalRecordCount"]
                    .as_u64()
                    .is_some_and(|total| total >= 1000)
            {
                limit = 800;
            }
            if parts[0] == "person"
                && !list.is_empty()
                && !list.iter().any(|item| item["People"].is_array())
            {
                return Err("protocol".into());
            }
            let before = seen.len();
            #[cfg(feature = "desktop")]
            let mut rows = Vec::with_capacity(if limit > 200 { list.len() } else { 0 });
            for (_index, item) in list.iter().enumerate() {
                if parts[0] == "person"
                    && !matches!(item["Type"].as_str(), Some("Movie" | "Series"))
                {
                    continue;
                }
                let id = identifier(required(&item["Id"])?)?;
                if !seen.insert(id.to_owned()) {
                    continue;
                }
                if let ["person", role, person] = parts.as_slice()
                    && !item["People"].as_array().is_some_and(|credits| {
                        credits.iter().any(|entry| {
                            entry["Id"].as_str() == Some(*person)
                                && entry["Type"].as_str() == Some(*role)
                        })
                    })
                {
                    continue;
                }
                let name = required(&item["Name"])?.to_string();
                let kind = item["Type"].as_str().unwrap_or_default();
                let key = match kind {
                    "Series" => format!("series:{id}"),
                    "Season" if parts.len() == 2 => format!("season:{}:{id}", parts[1]),
                    "Movie" | "Episode" | "Video" => format!("video:{id}"),
                    _ if item["IsFolder"] == true || key.is_empty() => format!("folder:{id}"),
                    _ => continue,
                };
                let detail = item_detail(item, kind);
                #[cfg(feature = "desktop")]
                let feature = if limit > 200 {
                    rows.push(_index);
                    None
                } else {
                    Some(Feature::from_item(item))
                };
                #[cfg(not(feature = "desktop"))]
                let feature = Some(Feature::from_item(item));
                items.push(Item {
                    feature,
                    folder: !key.starts_with("video:"),
                    key,
                    name,
                    detail,
                });
            }
            offset += list.len() as u64;
            if parts[0] == "season" {
                let total = body["TotalRecordCount"].as_u64();
                if season_total.is_some() && total != season_total {
                    return Err("protocol".into());
                }
                season_total = total;
                if items.len() as u64 != offset
                    || total
                        .is_some_and(|count| offset > count || list.is_empty() && offset < count)
                {
                    return Err("protocol".into());
                }
            }
            let complete = !matches!(parts[0], "folder" | "person" | "season")
                || list.is_empty()
                || offset >= body["TotalRecordCount"].as_u64().unwrap_or(offset);
            #[cfg(feature = "desktop")]
            if !rows.is_empty() {
                metadata.start(body, rows);
            }
            if complete {
                break;
            }
            if let Some(send) = preview.take()
                && !items.is_empty()
            {
                #[cfg(feature = "desktop")]
                metadata.finish(&mut items).await?;
                send(&items[..items.len().min(128)]);
            }
            if parts[0] == "person" && offset >= 1000 {
                break;
            }
            let max_rows = if cfg!(feature = "desktop") && parts[0] == "folder" {
                100_000
            } else {
                50_000
            };
            if seen.len() == before || offset >= max_rows {
                return Err("tooLarge".into());
            }
        }
        #[cfg(feature = "desktop")]
        metadata.finish(&mut items).await?;
        #[cfg(not(feature = "desktop"))]
        if parts[0] == "season" {
            return Ok(merge_episodes(items));
        }
        Ok(items)
    }

    /// 只读可见剧集的前几项，仅区分单部、两部、三部及以上，不拉取整季详情。
    pub async fn series_depth(&self, secret: &str, key: &str) -> Result<u8> {
        if !self.kind.is_media_server() {
            return Err("invalid".into());
        }
        let series = identifier(key.strip_prefix("series:").ok_or("invalid")?)?;
        let user = identifier(&self.account)?;
        let http = client()?;
        let request = |route: &str| {
            self.media_request(
                http.get(format!("{}Shows/{series}/{route}", self.endpoint))
                    .query(&[("UserId", user), ("Limit", "3")])
                    .timeout(Duration::from_secs(4)),
                secret,
            )
        };
        let body = json_body(request("Seasons")).await?;
        let seasons = body["Items"].as_array().ok_or("protocol")?;
        if seasons.len() != 1 {
            return Ok(seasons.len().min(3) as u8);
        }
        let season = identifier(required(&seasons[0]["Id"])?)?;
        let body = json_body(request("Episodes").query(&[("SeasonId", season)])).await?;
        let entries = body["Items"].as_array().ok_or("protocol")?;
        Ok(entries.len().min(3) as u8)
    }

    /// 续播列表可能包含整剧或无进度的占位项；单片详情允许复用本机标题。
    #[cfg(feature = "desktop")]
    pub(super) fn progress_item(item: &Value, expected: Option<&str>) -> Option<Item> {
        let id = identifier(item["Id"].as_str()?).ok()?;
        let kind = item["Type"].as_str()?;
        if expected.is_some_and(|known| known != id)
            || !matches!(kind, "Movie" | "Episode" | "Video")
            || item["IsFolder"] == true
        {
            return None;
        }
        let feature = Feature::from_item(item);
        let progress = feature.remote.as_ref()?;
        let name = item["Name"].as_str().unwrap_or_default().trim();
        if (!progress.finished && progress.position < 5)
            || (expected.is_none() && (name.is_empty() || progress.duration <= 0.0))
        {
            return None;
        }
        Some(Item {
            key: format!("video:{id}"),
            name: name.to_owned(),
            folder: false,
            detail: item_detail(item, kind),
            feature: Some(feature),
        })
    }

    /// 只读当前账户的续播列表，服务不支持时按近期记录补查，完播不能从列表缺失推断。
    #[cfg(feature = "desktop")]
    pub async fn shelf_progress(&self, secret: &str, keys: &[String]) -> Result<Vec<Item>> {
        if !self.kind.is_media_server() {
            return Err("invalid".into());
        }
        let user = identifier(&self.account)?;
        let route = match self.kind {
            Kind::Jellyfin => format!("UserItems/Resume?UserId={user}"),
            _ => format!("Users/{user}/Items/Resume"),
        };
        let request = client()?.get(format!("{}{route}", self.endpoint)).query(&[
            ("Limit", "100"),
            ("MediaTypes", "Video"),
            ("Fields", "MediaSources"),
            ("EnableUserData", "true"),
            ("EnableTotalRecordCount", "false"),
        ]);
        let read = json_body(self.media_request(request, secret));
        let mut items: Vec<Item> =
            match tokio::time::timeout(Duration::from_millis(1500), read).await {
                Ok(Ok(body)) => body["Items"]
                    .as_array()
                    .into_iter()
                    .flatten()
                    .take(100)
                    .filter_map(|item| Self::progress_item(item, None))
                    .collect(),
                Ok(Err(error)) if error == "auth" => return Err(error),
                _ => Vec::new(),
            };
        let mut seen = std::collections::HashSet::new();
        for item in &items {
            if let Some(remote) = item
                .feature
                .as_ref()
                .and_then(|feature| feature.remote.as_ref())
                && remote.version.is_some()
                && remote.updated.is_some()
            {
                seen.insert(item.key.clone());
            }
        }
        let missing = keys
            .iter()
            .filter(|key| seen.insert((*key).clone()))
            .filter_map(|key| key.strip_prefix("video:"))
            .take(200)
            .map(str::to_owned)
            .collect::<Vec<_>>();
        let mut requests = stream::iter(missing)
            .map(|id| async move {
                let body = tokio::time::timeout(
                    Duration::from_millis(1200),
                    self.media_metadata(secret, &id),
                )
                .await
                .ok()?
                .ok()?;
                Self::progress_item(&body, Some(&id))
            })
            .buffer_unordered(3);
        let deadline = tokio::time::Instant::now() + Duration::from_secs(3);
        while let Ok(Some(result)) = tokio::time::timeout_at(deadline, requests.next()).await {
            items.extend(result);
        }
        Ok(items)
    }

    /// 按服务器路由获取元数据，不把原始响应传给界面。
    pub(crate) async fn media_metadata(&self, secret: &str, id: &str) -> Result<Value> {
        let user = identifier(&self.account)?;
        let id = identifier(id)?;
        let route = match self.kind {
            Kind::Jellyfin => format!("Items/{id}?UserId={user}"),
            _ => format!("Users/{user}/Items/{id}"),
        };
        let request = client()?.get(format!("{}{route}", self.endpoint));
        json_body(self.media_request(request, secret)).await
    }

    /// 只取片库已知的电影原名或剧级原名，在本地核验不同语言的发布名。
    pub async fn original_title(&self, secret: &str, key: &str) -> Result<String> {
        if !self.kind.is_media_server() {
            return Err("invalid".into());
        }
        let id = identifier(key.strip_prefix("video:").ok_or("invalid")?)?;
        let item = self.media_metadata(secret, id).await?;
        if item["Id"] != id {
            return Err("protocol".into());
        }
        let metadata = match item["Type"].as_str() {
            Some("Movie") => item,
            Some("Episode") => {
                let series_id = required(&item["SeriesId"])?;
                let series = self.media_metadata(secret, series_id).await?;
                if series["Type"] != "Series" || series["Id"] != series_id {
                    return Err("protocol".into());
                }
                series
            }
            _ => return Err("missing".into()),
        };
        Ok(required(&metadata["OriginalTitle"])?.to_owned())
    }
}
