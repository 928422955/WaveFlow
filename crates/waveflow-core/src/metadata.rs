use crate::{
    Result,
    catalog::Catalog,
    library::{Indexed, database},
    sources::{Feature, Kind, MovieIds},
};
use reqwest::{Client, redirect::Policy};
use rusqlite::params;
use serde::{Deserialize, Serialize};
use serde_json::Value;
use std::{
    collections::{HashMap, HashSet},
    time::Duration,
};

mod bangumi;

#[derive(Serialize, Deserialize, Debug, Clone)]
pub struct Match {
    pub title: String,
    #[serde(default)]
    pub aliases: Vec<String>,
    pub year: Option<u16>,
    pub feature: Feature,
}

#[derive(Serialize, Deserialize)]
struct Record {
    result: Option<Match>,
    language: String,
    checked: u64,
}

/// 将一部剧的不同季归到一次搜索，电影则同时按年份匹配。
fn identity(entry: &Indexed) -> String {
    let series = entry.season.is_some() || entry.episode.is_some();
    let year = if series {
        0
    } else {
        entry.year.unwrap_or_default()
    };
    format!("{series}:{year}:{}", entry.title.to_lowercase())
}

/// 单次扫描去重和过滤缓存，只保留发起查询必需的字段。
fn pending(
    entries: Vec<Indexed>,
    records: HashMap<String, Record>,
    language: &str,
    now: u64,
) -> Vec<(String, String, Option<u16>, bool)> {
    let mut seen = HashSet::new();
    let mut work = Vec::new();
    for item in entries {
        if item.title.trim().is_empty()
            || item.title.contains(['\\', '/', '?'])
            || item.title.len() > 360
        {
            continue;
        }
        let key = identity(&item);
        if !seen.insert(key.clone()) {
            continue;
        }
        if let Some(record) = records.get(&key) {
            let ttl = if record.result.is_some() {
                30 * 86400
            } else {
                86400
            };
            if record.language == language && now.saturating_sub(record.checked) < ttl {
                continue;
            }
        }
        let series = item.season.is_some() || item.episode.is_some();
        work.push((key, item.title, item.year, series));
    }
    work
}

/// 比较片名时忽略大小写和分隔符，不依赖站点返回的候选排序。
fn normalize(title: &str) -> String {
    title
        .chars()
        .filter(|character| character.is_alphanumeric())
        .flat_map(char::to_lowercase)
        .collect()
}

/// 只接收图片服务的单层 jpg/png 文件键，拒绝 URL、路径跳转和查询参数。
fn image_name(value: &str) -> Option<&str> {
    let name = value.strip_prefix('/')?;
    let (stem, ext) = name.rsplit_once('.')?;
    if stem.is_empty()
        || !stem
            .bytes()
            .all(|byte| byte.is_ascii_alphanumeric() || matches!(byte, b'-' | b'_'))
        || !matches!(ext, "jpg" | "png")
    {
        return None;
    }
    Some(name)
}

/// 仅自动采用唯一且片名、发行年份一致的候选，重名和多页歧义不强行匹配。
fn pick(body: &Value, title: &str, year: Option<u16>, series: bool) -> Option<Match> {
    if body["total_pages"].as_u64().unwrap_or(1) > 1 {
        return None;
    }
    let target = normalize(title);
    if target.is_empty() {
        return None;
    }
    let mut candidates = body["results"].as_array()?.iter().filter_map(|entry| {
        let (name, original, date) = if series {
            ("name", "original_name", "first_air_date")
        } else {
            ("title", "original_title", "release_date")
        };
        let localized = entry[name].as_str()?;
        let same = normalize(localized) == target
            || normalize(entry[original].as_str().unwrap_or_default()) == target;
        let release = entry[date]
            .as_str()
            .and_then(|value| value.get(..4))
            .and_then(|part| part.parse::<u16>().ok());
        if !same || localized.trim().is_empty() || (!series && year.is_some() && year != release) {
            return None;
        }
        let tags = ["poster_path", "backdrop_path"].map(|field| {
            entry[field]
                .as_str()
                .and_then(image_name)
                .map(|name| format!("tmdb:{name}"))
                .unwrap_or_default()
        });
        Some(Match {
            title: localized.to_owned(),
            aliases: entry[original]
                .as_str()
                .filter(|name| *name != localized)
                .map(str::to_owned)
                .into_iter()
                .collect(),
            year: release,
            feature: Feature {
                show_ids: entry["id"]
                    .as_u64()
                    .filter(|_| series)
                    .and_then(|id| MovieIds::parse([("tmdb", id.to_string())])),
                movie_ids: entry["id"]
                    .as_u64()
                    .filter(|_| !series)
                    .and_then(|id| MovieIds::parse([("tmdb", id.to_string())])),
                overview: entry["overview"].as_str().unwrap_or_default().to_owned(),
                rating: entry["vote_average"]
                    .as_f64()
                    .filter(|rating| *rating > 0.0),
                cover: !tags[0].is_empty(),
                backdrop: !tags[1].is_empty(),
                tags,
                ..Feature::default()
            },
        })
    });
    let first = candidates.next()?;
    if candidates.next().is_some() {
        return None;
    }
    Some(first)
}

/// 保留 NFO、真实的本地封面和原始文件键，只填补缺失信息。
fn merge(entry: &mut Indexed, matched: &Match) {
    if !entry.corrected && entry.item.feature.is_none() {
        entry.title = matched.title.clone();
    }
    if entry.season.is_none() && entry.episode.is_none() && entry.year.is_none() {
        entry.year = matched.year;
        entry.item.detail = matched
            .year
            .map(|value| value.to_string())
            .unwrap_or_default();
    }
    let feature = entry.item.feature.get_or_insert_default();
    if feature.show_ids.is_none() && (entry.season.is_some() || entry.episode.is_some()) {
        feature.show_ids.clone_from(&matched.feature.show_ids);
    }
    if feature.movie_ids.is_none() && entry.season.is_none() && entry.episode.is_none() {
        feature.movie_ids.clone_from(&matched.feature.movie_ids);
    }
    if feature.overview.is_empty() {
        feature.overview.clone_from(&matched.feature.overview);
    }
    feature.rating = feature.rating.or(matched.feature.rating);
    if !feature.cover && matched.feature.cover {
        feature.tags[0].clone_from(&matched.feature.tags[0]);
        feature.cover = true;
    }
    if !feature.backdrop && matched.feature.backdrop {
        feature.tags[1].clone_from(&matched.feature.tags[1]);
        feature.backdrop = true;
    }
}

/// 按来源读取缓存，损坏的一条结果不影响其他影片和离线索引。
fn records(catalog: &Catalog, id: &str) -> Result<HashMap<String, Record>> {
    let db = database(catalog.database_path())?;
    let mut query = db
        .prepare("SELECT identity,data FROM matches WHERE source=?1")
        .map_err(|_| "storage")?;
    let rows = query
        .query_map([id], |row| {
            Ok((row.get::<_, String>(0)?, row.get::<_, String>(1)?))
        })
        .map_err(|_| "storage")?;
    let mut cache = HashMap::new();
    for row in rows {
        let (key, data) = row.map_err(|_| "storage")?;
        if let Ok(record) = serde_json::from_str(&data) {
            cache.insert(key, record);
        }
    }
    Ok(cache)
}

/// 在索引查询时合并已缓存结果，不在此处发起网络操作。
pub(crate) fn enrich(catalog: &Catalog, id: &str, entries: &mut [Indexed]) -> Result<()> {
    let cache = records(catalog, id)?;
    if !cache.is_empty() {
        for entry in entries {
            if let Some(matched) = cache
                .get(&identity(entry))
                .and_then(|record| record.result.as_ref())
            {
                merge(entry, matched);
            }
        }
    }
    Ok(())
}

/// 公网接口和 NAS 客户端分离，授权不会转发到图片服务器。
fn public_client() -> Result<Client> {
    Client::builder()
        .user_agent(concat!(
            "928422955/WaveFlow/",
            env!("CARGO_PKG_VERSION"),
            " (Windows) (https://github.com/928422955/WaveFlow)"
        ))
        .redirect(Policy::none())
        .timeout(Duration::from_secs(8))
        .build()
        .map_err(|_| "network".into())
}

/// 请求体设上限以保护索引任务，超时、限流与凭据失效分别反馈。
async fn fetch(request: reqwest::RequestBuilder, limit: usize) -> Result<Vec<u8>> {
    let mut response = request.send().await.map_err(|_| "network")?;
    match response.status().as_u16() {
        200 => {}
        401 | 403 => return Err("credentials".into()),
        429 => return Err("quota".into()),
        _ => return Err("server".into()),
    }
    let mut data = Vec::new();
    while let Some(chunk) = response.chunk().await.map_err(|_| "network")? {
        if data.len() + chunk.len() > limit {
            return Err("tooLarge".into());
        }
        data.extend_from_slice(&chunk);
    }
    Ok(data)
}

impl Catalog {
    /// 公开刮削源按片库授权，不借用 TMDB 凭据，禁用后不再请求图片。
    pub fn enable_bangumi(&self, id: &str) -> Result<()> {
        let entries = self.entries.read().map_err(|_| "storage")?;
        if !entries
            .iter()
            .any(|source| source.id == id && matches!(source.kind, Kind::Local | Kind::Dav))
            || self.metadata_provider(id).is_some()
        {
            return Err("invalid".into());
        }
        database(self.database_path())?
            .execute("INSERT INTO public_metadata VALUES (?1,'bangumi')", [id])
            .map_err(|_| "storage")?;
        Ok(())
    }

    /// 每个文件源单独启用联网；关闭时删除令牌，留存已识别的离线资料。
    pub fn configure_metadata(&self, id: &str, token: &str) -> Result<()> {
        let entry = self.credential(&format!("metadata-{id}"))?;
        if token.is_empty() {
            database(self.database_path())?
                .execute("DELETE FROM public_metadata WHERE source=?1", [id])
                .map_err(|_| "storage")?;
            return match entry.delete_credential() {
                Ok(()) | Err(keyring::Error::NoEntry) => Ok(()),
                Err(_) => Err("credentials".into()),
            };
        }
        if self.metadata_provider(id) == Some("bangumi")
            || token.len() < 16
            || token.len() > 2048
            || token.bytes().any(|byte| !byte.is_ascii_graphic())
        {
            return Err("invalid".into());
        }
        entry.set_password(token).map_err(|_| "credentials".into())
    }

    /// 查询授权状态，不把密钥返回给 WebView。
    pub fn metadata_provider(&self, id: &str) -> Option<&'static str> {
        let db = database(self.database_path()).ok()?;
        let public: bool = db.query_row(
            "SELECT EXISTS(SELECT 1 FROM public_metadata WHERE source=?1 AND provider='bangumi')",
            [id],
            |row| row.get(0),
        ).ok()?;
        if public {
            return Some("bangumi");
        }
        self.credential(&format!("metadata-{id}"))
            .is_ok_and(|entry| entry.get_password().is_ok())
            .then_some("tmdb")
    }

    /// 一次建立待处理队列；每次请求和写入前校验代次，切换来源或播放时中断。
    pub async fn scrape(
        &self,
        id: &str,
        language: &str,
        active: impl Fn() -> bool,
        progress: impl Fn(usize, usize, usize) -> bool,
    ) -> Result<usize> {
        if !matches!(self.get(id)?.0.kind, Kind::Local | Kind::Dav)
            || !matches!(language, "zh-CN" | "zh-TW" | "en-US")
        {
            return Err("invalid".into());
        }
        let provider = self.metadata_provider(id).ok_or("credentials")?;
        let token = match provider {
            "tmdb" => Some(
                self.credential(&format!("metadata-{id}"))?
                    .get_password()
                    .map_err(|_| "credentials")?,
            ),
            "bangumi" => None,
            _ => return Err("invalid".into()),
        };
        let client = public_client()?;
        let now = std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .unwrap_or_default()
            .as_secs();
        let cache_key = match provider {
            "tmdb" => language.to_owned(),
            _ => format!("{provider}:{language}"),
        };
        let work = pending(self.raw_entries(id)?, records(self, id)?, &cache_key, now);
        let total = work.len();
        let mut matched = 0;
        for (index, (key, title, year, series)) in work.into_iter().enumerate() {
            if !active() {
                return Err("cancelled".into());
            }
            let result = if let Some(token) = token.as_ref() {
                let kind = if series { "tv" } else { "movie" };
                let mut request = client
                    .get(format!("https://api.themoviedb.org/3/search/{kind}"))
                    .bearer_auth(token)
                    .query(&[
                        ("query", title.as_str()),
                        ("language", language),
                        ("include_adult", "false"),
                    ]);
                if !series && let Some(year) = year {
                    request = request.query(&[("primary_release_year", year)]);
                }
                let response = fetch(request, 2 * 1024 * 1024).await?;
                let data: Value = serde_json::from_slice(&response).map_err(|_| "protocol")?;
                if !data["results"].is_array() {
                    return Err("protocol".into());
                }
                pick(&data, &title, year, series)
            } else {
                bangumi::search(&client, &title, year, series, language, &active).await?
            };
            matched += usize::from(result.is_some());
            let record = Record {
                result,
                language: cache_key.clone(),
                checked: now,
            };
            let serialized = serde_json::to_string(&record).map_err(|_| "storage")?;
            {
                let entries = self.entries.read().map_err(|_| "storage")?;
                if !active() || !entries.iter().any(|source| source.id == id) {
                    return Err("cancelled".into());
                }
                database(self.database_path())?
                    .execute(
                        "INSERT OR REPLACE INTO matches VALUES (?1,?2,?3)",
                        params![id, key, serialized],
                    )
                    .map_err(|_| "storage")?;
            }
            if !progress(index + 1, total, matched) {
                return Err("cancelled".into());
            }
            if index + 1 < total {
                tokio::time::sleep(Duration::from_millis(250)).await;
            }
        }
        Ok(matched)
    }

    /// 公网图片只接收已知的文件键和两种缩放规格，不转发任何媒体源凭据。
    pub async fn metadata_image(&self, id: &str, tag: &str, wide: bool) -> Result<Vec<u8>> {
        let provider = self.metadata_provider(id).ok_or("cancelled")?;
        if provider == "bangumi" {
            return bangumi::cover(tag).await;
        }
        if provider != "tmdb" {
            return Err("cancelled".into());
        }
        let key = tag.strip_prefix("tmdb:").ok_or("invalid")?;
        let path = format!("/{key}");
        let name = image_name(&path).ok_or("invalid")?;
        let size = if wide { "w1280" } else { "w500" };
        let data = fetch(
            public_client()?.get(format!("https://image.tmdb.org/t/p/{size}/{name}")),
            8 * 1024 * 1024,
        )
        .await?;
        crate::sources::checked_artwork(data)
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::sources::Source;
    use serde_json::json;

    /// 动画授权仅对当前文件源生效，撤销后离线数据保留，移除来源清理授权。
    #[test]
    fn scoped_animation_consent() {
        let home = tempfile::tempdir().unwrap();
        let catalog = Catalog::open(
            home.path().into(),
            format!("waveflow-test-{}", uuid::Uuid::new_v4()),
        )
        .unwrap();
        for id in ["animation", "film"] {
            catalog
                .add(
                    Source {
                        id: id.into(),
                        name: id.into(),
                        kind: Kind::Local,
                        endpoint: home.path().to_string_lossy().into_owned(),
                        account: String::new(),
                        secured: false,
                    },
                    String::new(),
                )
                .unwrap();
        }
        catalog.enable_bangumi("animation").unwrap();
        assert_eq!(catalog.metadata_provider("animation"), Some("bangumi"));
        assert_eq!(catalog.metadata_provider("film"), None);
        assert!(catalog.enable_bangumi("missing").is_err());
        assert!(
            catalog
                .configure_metadata("animation", "test-credential-placeholder")
                .is_err()
        );
        let db = database(catalog.database_path()).unwrap();
        db.execute("INSERT INTO matches VALUES ('animation','show','{}')", [])
            .unwrap();
        catalog.configure_metadata("animation", "").unwrap();
        assert_eq!(catalog.metadata_provider("animation"), None);
        assert_eq!(
            db.query_row("SELECT count(*) FROM matches", [], |row| row
                .get::<_, i32>(0))
                .unwrap(),
            1
        );
        catalog.enable_bangumi("animation").unwrap();
        catalog.remove("animation").unwrap();
        assert_eq!(catalog.metadata_provider("animation"), None);
        assert_eq!(
            db.query_row("SELECT count(*) FROM matches", [], |row| row
                .get::<_, i32>(0))
                .unwrap(),
            0
        );
    }

    /// 只在同名候选由年份唯一消歧后自动选取，原文名也能匹配。
    #[test]
    fn ambiguous_movies() {
        let body = json!({"results":[
            {"title":"潮线","original_title":"Tide Line","release_date":"2021-01-01","poster_path":"/one.jpg"},
            {"id":193,"title":"潮线","original_title":"Tide Line","release_date":"2025-01-01","poster_path":"/two.jpg"}
        ]});
        assert!(pick(&body, "潮线", None, false).is_none());
        let result = pick(&body, "Tide.Line", Some(2025), false).unwrap();
        assert_eq!(result.title, "潮线");
        assert_eq!(result.feature.tags[0], "tmdb:two.jpg");
        assert_eq!(result.feature.movie_ids.unwrap().tmdb, Some(193));
        assert!(image_name("/../secret.jpg").is_none());
    }

    /// 同剧不同季共享单条记录，不覆盖本地 NFO 和海报。
    #[test]
    fn seasons_and_local_priority() {
        let mut first = Indexed {
            corrected: false,
            title: "Tide".into(),
            season: Some(1),
            episode: Some(1),
            year: None,
            item: crate::sources::Item {
                name: "episode".into(),
                key: "a.mkv".into(),
                folder: false,
                detail: "S01E01".into(),
                feature: Some(Feature {
                    cover: true,
                    overview: "local".into(),
                    ..Feature::default()
                }),
            },
        };
        let body = json!({"results":[{"id":42,"name":"潮线","original_name":"Tide","first_air_date":"2024-01-01","overview":"online","poster_path":"/two.jpg","backdrop_path":"/wide.jpg"}]});
        let result = pick(&body, "Tide", None, true).unwrap();
        let mut third = first.clone();
        third.season = Some(3);
        assert_eq!(identity(&first), identity(&third));
        assert_eq!(
            pending(
                vec![first.clone(), third.clone()],
                HashMap::new(),
                "en-US",
                90000
            )
            .len(),
            1
        );
        let cached = || {
            HashMap::from([(
                identity(&first),
                Record {
                    result: None,
                    language: "en-US".into(),
                    checked: 90000,
                },
            )])
        };
        assert!(pending(vec![third.clone()], cached(), "en-US", 90001).is_empty());
        assert_eq!(
            pending(vec![third.clone()], cached(), "zh-TW", 90001).len(),
            1
        );
        assert_eq!(pending(vec![third], cached(), "en-US", 176401).len(), 1);
        merge(&mut first, &result);
        let feature = first.item.feature.unwrap();
        assert_eq!(feature.show_ids.unwrap().tmdb, Some(42));
        assert!(feature.movie_ids.is_none());
        assert_eq!(feature.overview, "local");
        assert_eq!(feature.tags[0], "");
        assert_eq!(feature.tags[1], "tmdb:wide.jpg");
    }
}
