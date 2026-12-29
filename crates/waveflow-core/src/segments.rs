use crate::{
    Result,
    sources::{Kind, Source, client, identifier, json_body},
};
use serde::Serialize;
use serde_json::Value;

mod fingerprint;

#[derive(Debug, Serialize, PartialEq)]
pub struct Segment {
    kind: &'static str,
    start: f64,
    end: f64,
    community: bool,
}

/// 只接纳边界完整的剧情片段，缺失片尾结束时间不能擅自跳到文件末尾。
fn interval(kind: &'static str, start: f64, end: f64, community: bool) -> Option<Segment> {
    if start < 0.0 || end - start < 1.0 || end > 86_400.0 || !end.is_finite() || !start.is_finite()
    {
        return None;
    }
    Some(Segment {
        kind,
        start,
        end,
        community,
    })
}

/// Jellyfin 的片段来自服务端插件，时间单位为一千万分之一秒。
fn server_segments(body: &Value) -> Vec<Segment> {
    body["Items"]
        .as_array()
        .into_iter()
        .flatten()
        .filter_map(|entry| {
            let kind = match entry["Type"].as_str()? {
                "Intro" => "intro",
                "Recap" => "recap",
                "Outro" => "outro",
                _ => return None,
            };
            interval(
                kind,
                entry["StartTicks"].as_u64()? as f64 / 1e7,
                entry["EndTicks"].as_u64()? as f64 / 1e7,
                false,
            )
        })
        .take(64)
        .collect()
}

/// 兼容服务可能把片段标记放在章节数组，不按普通章节名称做模糊猜测。
fn chapter_segments(body: &Value) -> Vec<Segment> {
    let mut start = None;
    let mut segments = Vec::new();
    for chapter in body["Chapters"].as_array().into_iter().flatten() {
        let Some(time) = chapter["StartPositionTicks"].as_u64() else {
            continue;
        };
        let seconds = time as f64 / 1e7;
        match chapter["MarkerType"].as_str() {
            Some("IntroStart") => start = Some(seconds),
            Some("IntroEnd") => {
                if let Some(segment) = start
                    .take()
                    .and_then(|begin| interval("intro", begin, seconds, false))
                {
                    segments.push(segment);
                }
            }
            _ => {}
        }
    }
    segments
}

/// 只允许结构化 IMDb 标识，拒绝标题、路径、私有编号和任意查询参数。
fn imdb_id(body: &Value) -> Option<&str> {
    let ids = &body["ProviderIds"];
    let id = ids["Imdb"].as_str().or(ids["IMDb"].as_str())?;
    let digits = id.strip_prefix("tt")?;
    ((7..=8).contains(&digits.len()) && digits.bytes().all(|byte| byte.is_ascii_digit()))
        .then_some(id)
}

/// 对照请求核验电影或剧集身份，并保护彩蛋所在时间点。
fn community_segments(body: &Value, id: &str, episode: Option<(u64, u64)>) -> Vec<Segment> {
    if body["imdb_id"] != id || body["is_movie"] != episode.is_none() {
        return vec![];
    }
    if let Some((season, number)) = episode
        && (body["season"] != season || body["episode"] != number)
    {
        return vec![];
    }
    ["intro", "recap", "outro"]
        .into_iter()
        .filter_map(|kind| {
            let entry = &body[kind];
            if body[format!("no_{kind}")] == true || entry["confidence"].as_f64()? < 0.5 {
                return None;
            }
            let start = entry["start_ms"].as_u64()?;
            let mut end = entry["end_ms"].as_u64()?;
            if kind == "outro"
                && let Some(credits) = body["post_credits"]["start_ms"].as_u64()
            {
                end = end.min(credits);
            }
            interval(kind, start as f64 / 1000.0, end as f64 / 1000.0, true)
        })
        .collect()
}

impl Source {
    /// 使用剧级 IMDb ID 查询 IntroDB；缺少剧级关联时禁止拿单集 ID 代替。
    async fn introdb(&self, secret: &str, item: &Value) -> Result<Vec<Segment>> {
        let mut request = client()?.get("https://api.introdb.app/segments");
        let series;
        let (identity, episode) = match item["Type"].as_str() {
            Some("Movie") => {
                request = request.query(&[("is_movie", "true")]);
                (item, None)
            }
            Some("Episode") => {
                let number = item["IndexNumber"]
                    .as_u64()
                    .filter(|value| *value > 0)
                    .ok_or("missing")?;
                let season = item["ParentIndexNumber"]
                    .as_u64()
                    .filter(|value| *value > 0)
                    .ok_or("missing")?;
                let id = item["SeriesId"].as_str().ok_or("missing")?;
                series = self.media_metadata(secret, id).await?;
                if series["Id"] != id || series["Type"] != "Series" {
                    return Err("protocol".into());
                }
                request = request.query(&[("season", season), ("episode", number)]);
                (&series, Some((season, number)))
            }
            _ => return Ok(Vec::new()),
        };
        let id = imdb_id(identity).ok_or("missing")?;
        let result = json_body(request.query(&[("imdb_id", id)])).await?;
        Ok(community_segments(&result, id, episode))
    }

    /// 优先返回原片服务器标记；无标记且明确允许联网时才向社区查询。
    pub async fn segments(&self, secret: &str, key: &str, community: bool) -> Result<Vec<Segment>> {
        if !self.kind.is_media_server() {
            return Ok(Vec::new());
        }
        let id = identifier(key.strip_prefix("video:").ok_or("invalid")?)?;
        if self.kind == Kind::Jellyfin {
            let request = client()?.get(format!("{}MediaSegments/{id}", self.endpoint));
            if let Ok(body) = json_body(self.media_request(request, secret)).await {
                let segments = server_segments(&body);
                if !segments.is_empty() {
                    return Ok(segments);
                }
            }
            if !community {
                return Ok(Vec::new());
            }
        }
        let item = self.media_metadata(secret, id).await?;
        if item["Id"] != id {
            return Err("protocol".into());
        }
        let segments = chapter_segments(&item);
        if !community || !segments.is_empty() {
            return Ok(segments);
        }
        self.introdb(secret, &item).await
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;

    /// 社区片段需身份一致，且跳过片尾不得越过彩蛋。
    #[test]
    fn verify_episode_and_credits() {
        let data = json!({"imdb_id":"tt1234567","is_movie":false,"season":2,"episode":5,"intro":{"start_ms":10,"end_ms":20,"confidence":1},"outro":{"start_ms":60000,"end_ms":90000,"confidence":1},"post_credits":{"start_ms":78500}});
        assert!(community_segments(&data, "tt1234567", Some((1, 5))).is_empty());
        assert!(community_segments(&data, "tt1234567", None).is_empty());
        assert_eq!(
            community_segments(&data, "tt1234567", Some((2, 5))),
            vec![interval("outro", 60.0, 78.5, true).unwrap()]
        );
        assert!(imdb_id(&json!({"ProviderIds":{"Imdb":"tt1234567&name=file"}})).is_none());
    }

    /// 无效、逆序与未知片段不能产生跳过按钮。
    #[test]
    fn server_boundaries() {
        let data = json!({"Items":[{"Type":"Recap","StartTicks":0,"EndTicks":45000000},{"Type":"Intro","StartTicks":50000,"EndTicks":0},{"Type":"Commercial","StartTicks":0,"EndTicks":50000000}]});
        assert_eq!(
            server_segments(&data),
            vec![interval("recap", 0.0, 4.5, false).unwrap()]
        );
        let chapters = json!({"Chapters":[{"MarkerType":"IntroStart","StartPositionTicks":0},{"MarkerType":"IntroEnd","StartPositionTicks":150000000}]});
        assert_eq!(
            chapter_segments(&chapters),
            vec![interval("intro", 0.0, 15.0, false).unwrap()]
        );
    }
}
