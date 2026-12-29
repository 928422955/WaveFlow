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

/// 只读取受支持的媒体条目；返回实际偏移，避免服务器缩小分页长度时漏片。
fn catalog_rows(body: &Value, start: i32) -> Result<super::CatalogPage> {
    let rows = body["Items"].as_array().ok_or("protocol")?;
    let mut items = Vec::new();
    let mut folders = Vec::new();
    for row in rows {
        let kind = row["Type"].as_str().unwrap_or_default();
        if matches!(kind, "Movie" | "Series" | "Video") {
            if let Some(title) = home_item(row, kind) {
                items.push(title);
            }
            continue;
        }
        if row["IsFolder"] == true
            && let Some(id) = row["Id"].as_str().and_then(|raw| identifier(raw).ok())
        {
            folders.push(id.to_string());
        }
    }
    let count = i32::try_from(rows.len()).map_err(|_| "tooLarge")?;
    let end = start.checked_add(count).ok_or("tooLarge")?;
    let more = body["TotalRecordCount"]
        .as_i64()
        .map_or(count >= 150, |total| i64::from(end) < total);
    if more && count == 0 {
        return Err("protocol".into());
    }
    Ok(super::CatalogPage {
        items,
        folders,
        next: more.then_some(end),
    })
}

/// 飞牛按父目录遍历，其他媒体服务器从用户可见根目录递归读取，不向服务器发送搜索词。
pub(super) async fn catalog_page(
    source: &Source,
    secret: &str,
    parent: &str,
    start: i32,
) -> Result<super::CatalogPage> {
    if !source.kind.is_media_server() || start < 0 {
        return Err("invalid".into());
    }
    let user = identifier(&source.account)?;
    let route = if source.kind == Kind::Jellyfin {
        format!("Items?UserId={user}")
    } else {
        format!("Users/{user}/Items")
    };
    let mut request = client()?.get(format!("{}{route}", source.endpoint))
        .timeout(Duration::from_secs(12))
        .query(&[("StartIndex", start), ("Limit", 150)])
        .query(&[("Fields", "OriginalTitle,People,Genres,UserData,ProviderIds,DateCreated,CollectionName,Overview"),
                 ("EnableUserData","true"),("SortBy","SortName"),("SortOrder","Ascending")]);
    if parent.is_empty() {
        request = request.query(&[
            ("Recursive", "true"),
            ("IncludeItemTypes", "Movie,Series,Video"),
        ]);
    } else {
        request = request.query(&[("ParentId", identifier(parent)?)]);
    }
    catalog_rows(
        &json_body(source.media_request(request, secret)).await?,
        start,
    )
}

/// 预告片仅从同一账号的本地预告接口取得标识，播放时仍经原片授权。
pub(super) async fn trailers(
    source: &Source,
    secret: &str,
    id: &str,
) -> Result<Vec<super::LibraryEntry>> {
    if !source.kind.is_media_server() {
        return Err("invalid".into());
    }
    let url = format!("{}Items/{}/LocalTrailers", source.endpoint, identifier(id)?);
    let request = client()?
        .get(url)
        .query(&[("UserId", identifier(&source.account)?)]);
    let body = json_body(source.media_request(request, secret)).await?;
    Ok(body
        .as_array()
        .into_iter()
        .flatten()
        .filter(|item| item["Type"] == "Trailer")
        .filter_map(|item| home_item(item, "Trailer").map(|title| title.entry))
        .take(8)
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
        people: cast(item).into_iter().map(|person| person.name).collect(),
        collection: feature.film_set.clone(),
        original_title: item["OriginalTitle"]
            .as_str()
            .unwrap_or_default()
            .chars()
            .take(200)
            .collect(),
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

/// 只解析可展示的剧集与演职员字段，人物图片沿用同一账号的图片请求。
pub(super) fn series_details(body: &Value, key: String) -> Result<super::SeriesDetails> {
    let entry = Item {
        key,
        name: required(&body["Name"])?.to_owned(),
        detail: item_detail(body, "Series"),
        folder: true,
        feature: Some(Feature::from_item(body)),
    }
    .into();
    Ok(super::SeriesDetails {
        entry,
        people: cast(body),
    })
}

/// 海报、演职员和原片参数只返回展示字段，不将服务器路径或令牌交给页面。
pub(super) fn movie_details(
    body: &Value,
    key: String,
    versions: Vec<super::Original>,
) -> super::MovieDetails {
    let entry = required(&body["Name"]).ok().map(|name| {
        Item {
            key,
            name: name.to_owned(),
            detail: item_detail(body, body["Type"].as_str().unwrap_or("Movie")),
            folder: false,
            feature: Some(Feature::from_item(body)),
        }
        .into()
    });
    let media = body["MediaSources"]
        .as_array()
        .into_iter()
        .flatten()
        .zip(episode_media(body))
        .filter_map(|(file, info)| {
            let id = identifier(file["Id"].as_str()?).ok()?;
            Some((id.to_owned(), info))
        })
        .collect();
    super::MovieDetails {
        has_trailer: body["LocalTrailerCount"].as_u64().unwrap_or(0) > 0,
        entry,
        people: cast(body),
        logo: body["ImageTags"]["Logo"]
            .as_str()
            .and_then(|tag| identifier(tag).ok())
            .map(str::to_owned),
        classification: body["OfficialRating"]
            .as_str()
            .unwrap_or_default()
            .chars()
            .take(20)
            .collect(),
        countries: body["ProductionLocations"]
            .as_array()
            .into_iter()
            .flatten()
            .filter_map(Value::as_str)
            .take(2)
            .map(|country| country.chars().take(40).collect())
            .collect(),
        versions,
        media,
    }
}

/// 片名字标只允许访问当前媒体服务器的标准图片路径。
pub(super) fn movie_logo(
    source: &Source,
    secret: &str,
    id: &str,
    tag: &str,
) -> Result<RequestBuilder> {
    if !source.kind.is_media_server() {
        return Err("invalid".into());
    }
    let id = identifier(id)?;
    let request = client()?
        .get(format!("{}Items/{id}/Images/Logo", source.endpoint))
        .query(&[("tag", identifier(tag)?), ("maxWidth", "960")]);
    Ok(source.media_request(request, secret))
}

/// 只接受有姓名的演员和导演，头像缺失保留人物文字。
fn cast(body: &Value) -> Vec<super::SeriesCast> {
    body["People"]
        .as_array()
        .into_iter()
        .flatten()
        .filter_map(|person| {
            let director = match person["Type"].as_str()? {
                "Director" => true,
                "Actor" => false,
                _ => return None,
            };
            let optional_id = |field: &str| {
                person[field]
                    .as_str()
                    .and_then(|value| identifier(value).ok())
                    .map(str::to_owned)
            };
            Some(super::SeriesCast {
                name: required(&person["Name"]).ok()?.chars().take(100).collect(),
                role: person["Role"]
                    .as_str()
                    .unwrap_or_default()
                    .chars()
                    .take(100)
                    .collect(),
                director,
                id: optional_id("Id"),
                tag: optional_id("PrimaryImageTag"),
            })
        })
        .take(60)
        .collect()
}

/// 同一版本内分别整理音轨和字幕，缺少轨道描述时仅显示已有编码与语言。
pub(super) fn episode_media(body: &Value) -> Vec<super::EpisodeMedia> {
    let label = |value: &Value| {
        value
            .as_str()
            .unwrap_or_default()
            .trim()
            .chars()
            .take(120)
            .collect::<String>()
    };
    body["MediaSources"]
        .as_array()
        .into_iter()
        .flatten()
        .take(20)
        .map(|source| {
            let mut result = super::EpisodeMedia {
                title: label(&source["Name"]),
                format: label(&source["Container"]).to_uppercase(),
                video: String::new(),
                bytes: source["Size"].as_i64().filter(|size| *size > 0),
                audio: Vec::new(),
                subtitles: Vec::new(),
            };
            for stream in source["MediaStreams"]
                .as_array()
                .into_iter()
                .flatten()
                .take(100)
            {
                let codec = label(&stream["Codec"]).to_uppercase();
                let mut name = label(&stream["DisplayTitle"]);
                if name.is_empty() {
                    name = [label(&stream["Language"]), codec.clone()]
                        .into_iter()
                        .filter(|part| !part.is_empty())
                        .collect::<Vec<_>>()
                        .join(" · ");
                }
                match stream["Type"].as_str() {
                    Some("Video") if result.video.is_empty() => {
                        result.video = match (stream["Width"].as_u64(), stream["Height"].as_u64()) {
                            (Some(width), Some(height)) => format!("{width} × {height} {codec}"),
                            _ => codec,
                        };
                        let range = label(&stream["VideoRangeType"]);
                        let range = if range.is_empty() {
                            label(&stream["VideoRange"])
                        } else {
                            range
                        };
                        if !range.is_empty() {
                            result.video.push_str(&format!(" · {range}"));
                        }
                    }
                    Some("Audio") if !name.is_empty() => {
                        if let Some(channels) =
                            stream["Channels"].as_u64().filter(|channels| *channels > 0)
                        {
                            name.push_str(&format!(" · {channels}ch"));
                        }
                        result.audio.push(name);
                    }
                    Some("Subtitle") if !name.is_empty() => result.subtitles.push(name),
                    _ => {}
                }
            }
            result
        })
        .collect()
}

#[cfg(test)]
mod catalog_tests {
    use super::*;

    /// 分页使用原始条数推进，不能因为过滤目录或附加内容而重复同一页。
    #[test]
    fn page_offsets_and_credits() {
        let body = serde_json::json!({"TotalRecordCount":11,"Items":[
            {"Type":"Folder","Id":"root","IsFolder":true},
            {"Type":"Movie","Id":"movie","Name":"Film","OriginalTitle":"Original","People":[{"Type":"Actor","Name":"Actor"}]},
            {"Type":"Audio","Id":"song"}
        ]});
        let page = catalog_rows(&body, 6).unwrap();
        assert_eq!(page.next, Some(9));
        assert_eq!(page.folders, ["root"]);
        assert_eq!(page.items[0].original_title, "Original");
        assert_eq!(page.items[0].people, ["Actor"]);
        assert!(catalog_rows(&body, 8).unwrap().next.is_none());
        assert!(catalog_rows(&body, i32::MAX).is_err());
    }
}
