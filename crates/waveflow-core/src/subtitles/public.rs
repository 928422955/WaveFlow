use super::*;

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
    pub(super) language: String,
    pub(super) release: String,
    #[serde(rename = "durationMs", skip_serializing_if = "Option::is_none")]
    pub(super) duration_ms: Option<u64>,
    #[serde(skip)]
    pub(super) url: Url,
    #[serde(skip)]
    pub(super) provider: PublicProvider,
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
pub(super) fn open_candidate(entry: &Value) -> Option<PublicSubtitle> {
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
pub(super) fn public_term(query: &str) -> Result<&str> {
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
pub(super) fn xunlei_candidate(
    entry: &Value,
    episode: Option<(u16, u16)>,
) -> Option<PublicSubtitle> {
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
    if entry["url"].as_str()? != expected || !entry["ext"].as_str()?.eq_ignore_ascii_case(&suffix) {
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
pub(super) fn fixture_port() -> Option<u16> {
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
pub(super) fn valid_imdb(value: &str) -> bool {
    (9..=12).contains(&value.len())
        && value
            .strip_prefix("tt")
            .is_some_and(|digits| digits.bytes().all(|digit| digit.is_ascii_digit()))
}
