//! 直接编译共用来源协议，不把桌面播放器、密钥环和数据库链接进 Android。
#![allow(dead_code)]

include!("../../../../crates/waveflow-core/src/sources.rs");

/// 恢复前核对来源类型、地址、设备和账号，禁止用保存的会话连接其他服务器。
pub(super) fn validate_session(source: &Source, provider: &str, address: &str) -> Result<()> {
    let expected = match source.kind {
        Kind::Fn => "fn",
        Kind::Emby => "emby",
        Kind::Jellyfin => "jellyfin",
        _ => return Err("invalid".into()),
    };
    if provider != expected
        || !source.secured
        || source.endpoint != endpoint(address, true)?.as_str()
        || Uuid::parse_str(&source.id).is_err()
    {
        return Err("invalid".into());
    }
    identifier(&source.account)?;
    Ok(())
}

/// 只返回共享协议已解析的字幕地址，调用方仍需核对同源。
pub(super) fn subtitle_urls(track: &Sidecar) -> &[Url] {
    &track.urls
}

/// 用同一次元数据请求同时读取版本、进度和可选长度，不额外探测视频。
pub(super) fn originals(
    body: &Value,
) -> Result<(Option<RemoteProgress>, Vec<(Version, Option<i64>)>)> {
    let (_, versions) = choose_version(body, None)?;
    let items = body["MediaSources"].as_array().ok_or("protocol")?;
    let files = versions
        .into_iter()
        .map(|version| {
            let size = items
                .iter()
                .find(|item| item["Id"] == version.id)
                .and_then(|item| item["Size"].as_i64())
                .filter(|size| *size > 0);
            (version, size)
        })
        .collect();
    Ok((Feature::from_item(body).remote, files))
}

/// 首页只取最近入库的电影、剧集和服务器续播，不遍历文件夹或解析视频地址。
pub(super) async fn home_items(
    source: &Source,
    secret: &str,
    section: &str,
) -> Result<Vec<super::HomeItem>> {
    if section == "Library" && source.kind.is_media_server() {
        return library_shelves(source, secret).await;
    }
    if !source.kind.is_media_server() || !matches!(section, "Movie" | "Series" | "Resume") {
        return Err("invalid".into());
    }
    let user = identifier(&source.account)?;
    let resume = section == "Resume";
    let route = match (&source.kind, resume) {
        (Kind::Jellyfin, true) => format!("UserItems/Resume?UserId={user}"),
        (Kind::Jellyfin, false) => format!("Items?UserId={user}"),
        (_, true) => format!("Users/{user}/Items/Resume"),
        (_, false) => format!("Users/{user}/Items"),
    };
    let base = client()?
        .get(format!("{}{route}", source.endpoint))
        .timeout(Duration::from_secs(5))
        .query(&[
            ("EnableUserData", "true"),
            ("Fields", "Overview,Genres,UserData,DateCreated,ProviderIds"),
            ("Limit", "48"),
        ]);
    let request = if resume {
        base.query(&[("MediaTypes", "Video")])
    } else {
        base.query(&[
            ("Recursive", "true"),
            ("IncludeItemTypes", section),
            ("SortBy", "DateCreated"),
            ("SortOrder", "Descending"),
        ])
    };
    let body = json_body(source.media_request(request, secret)).await?;
    Ok(body["Items"]
        .as_array()
        .ok_or("protocol")?
        .iter()
        .filter_map(|item| home_item(item, section))
        .take(48)
        .collect())
}

/// 飞牛的顶层 Items 只有资料库目录。带 ParentId 逐库取首页，限制每库数量、子目录深度和总请求数。
async fn library_shelves(source: &Source, secret: &str) -> Result<Vec<super::HomeItem>> {
    let roots = source.browse(secret, "").await?;
    let mut pending = std::collections::VecDeque::new();
    for root in roots {
        if let Some(id) = root.key.strip_prefix("folder:") {
            pending.push_back((identifier(id)?.to_owned(), 0, root.name));
        }
    }
    let user = identifier(&source.account)?;
    let route = if source.kind == Kind::Jellyfin {
        format!("Items?UserId={user}")
    } else {
        format!("Users/{user}/Items")
    };
    let http = client()?;
    let mut seen = std::collections::HashSet::new();
    let mut titles = Vec::new();
    let mut loaded = false;
    while let Some((parent, depth, library)) = pending.pop_front() {
        if seen.len() >= 12 || titles.len() >= 384 {
            break;
        }
        if !seen.insert(parent.clone()) {
            continue;
        }
        let request = http.get(format!("{}{route}", source.endpoint))
            .timeout(Duration::from_secs(4))
            .query(&[
                ("ParentId", parent.as_str()),
                ("Fields", "MediaSources,Overview,Genres,UserData,ChildCount,RecursiveItemCount,ProviderIds,DateCreated"),
                ("SortBy", "DateCreated"),
                ("SortOrder", "Descending"),
                ("Limit", "96"),
            ]);
        let body = match json_body(source.media_request(request, secret)).await {
            Ok(body) => body,
            Err(error) if error == "auth" => return Err(error),
            Err(_) => continue,
        };
        let Some(items) = body["Items"].as_array() else {
            continue;
        };
        loaded = true;
        for entry in items.iter().take(96) {
            let kind = entry["Type"].as_str().unwrap_or_default();
            if matches!(kind, "Movie" | "Series" | "Video") {
                if let Some(mut title) = home_item(entry, kind) {
                    title.library.clone_from(&library);
                    titles.push(title);
                }
                continue;
            }
            if depth < 2
                && entry["IsFolder"] == true
                && let Some(id) = entry["Id"]
                    .as_str()
                    .and_then(|value| identifier(value).ok())
            {
                pending.push_back((id.to_owned(), depth + 1, library.clone()));
            }
        }
    }
    if !loaded && !seen.is_empty() {
        return Err("server".into());
    }
    Ok(titles)
}

/// 同一作品只用可信公开编号去重；续播保留来源、账号和具体集，不将整剧当作可播放影片。
fn home_item(item: &Value, section: &str) -> Option<super::HomeItem> {
    let kind = item["Type"].as_str()?;
    let resume = section == "Resume";
    if (resume && !matches!(kind, "Movie" | "Video" | "Episode")) || (!resume && kind != section) {
        return None;
    }
    let id = identifier(item["Id"].as_str()?).ok()?;
    let feature = Feature::from_item(item);
    let progress = feature.remote.as_ref().map_or(0, |remote| {
        if remote.finished || remote.duration <= 0.0 {
            return 0;
        }
        (100.0 * remote.position as f64 / remote.duration).clamp(0.0, 100.0) as i32
    });
    if resume
        && (item["UserData"]["Played"] == true
            || item["UserData"]["PlaybackPositionTicks"]
                .as_u64()
                .unwrap_or(0)
                == 0)
    {
        return None;
    }
    let work = feature
        .movie_ids
        .as_ref()
        .or(feature.show_ids.as_ref())
        .and_then(|ids| {
            ids.tmdb
                .map(|number| format!("{kind}:tmdb:{number}"))
                .or_else(|| {
                    ids.imdb
                        .as_ref()
                        .map(|number| format!("{kind}:imdb:{number}"))
                })
        });
    let title = required(&item["Name"]).ok()?;
    let name = match item["SeriesName"].as_str() {
        Some(show) if kind == "Episode" => format!("{show} · {title}"),
        _ => title.to_owned(),
    };
    let folder = kind == "Series";
    let prefix = if folder { "series" } else { "video" };
    let date = if resume {
        &item["UserData"]["LastPlayedDate"]
    } else {
        &item["DateCreated"]
    };
    Some(super::HomeItem {
        entry: Item {
            name,
            key: format!("{prefix}:{id}"),
            folder,
            detail: item_detail(item, kind),
            feature: Some(feature),
        }
        .into(),
        date: date.as_str().unwrap_or_default().to_owned(),
        work,
        library: String::new(),
        progress,
    })
}
