use super::{Client, Feature, Match, Result, Value, fetch, normalize, public_client};
use serde_json::json;

const ART: &str = "https://lain.bgm.tv/pic/cover/l/";

/// 仅允许封面 CDN 的固定目录和文件名，不接受响应提供的任意下载地址。
fn image_key(value: &str) -> Option<&str> {
    let mut parts = value.split('/');
    for _ in 0..2 {
        let shard = parts.next()?;
        if shard.len() != 2 || !shard.bytes().all(|byte| byte.is_ascii_hexdigit()) {
            return None;
        }
    }
    let stem = parts.next()?.strip_suffix(".jpg")?;
    if parts.next().is_some()
        || stem.is_empty()
        || stem.len() > 96
        || !stem
            .bytes()
            .all(|byte| byte.is_ascii_alphanumeric() || byte == b'_')
    {
        return None;
    }
    Some(value)
}

/// 只用中日文标题、类型和已知年份唯一匹配，不把同名剧场版归到剧集。
fn pick(
    body: &Value,
    title: &str,
    year: Option<u16>,
    series: bool,
    language: &str,
) -> Option<Match> {
    let rows = body["data"].as_array()?;
    if body["total"]
        .as_u64()
        .is_some_and(|total| total > rows.len() as u64)
    {
        return None;
    }
    let target = normalize(title);
    if target.is_empty() {
        return None;
    }
    let mut matches = rows.iter().filter_map(|row| {
        if row["type"] != 2 || row["nsfw"] == true {
            return None;
        }
        let platform = row["platform"].as_str()?;
        let compatible = match platform {
            "剧场版" | "劇場版" | "Movie" => !series,
            "TV" | "WEB" | "OVA" | "Web" => series,
            _ => false,
        };
        let original = row["name"].as_str()?.trim();
        let chinese = row["name_cn"].as_str().unwrap_or_default().trim();
        let mut aliases = Vec::new();
        let other_names = row["infobox"]
            .as_array()
            .into_iter()
            .flatten()
            .filter(|field| field["key"] == "别名")
            .flat_map(|field| field["value"].as_array().into_iter().flatten())
            .filter_map(|entry| entry["v"].as_str());
        for value in [original, chinese].into_iter().chain(other_names).take(18) {
            let name = value.trim();
            if !name.is_empty() && name.len() <= 360 && !aliases.iter().any(|alias| alias == name) {
                aliases.push(name.to_owned());
            }
        }
        let released = row["date"]
            .as_str()
            .and_then(|date| date.get(..4)?.parse().ok());
        if !compatible
            || (!series && year.is_some() && released != year)
            || original.is_empty()
            || !aliases.iter().any(|alias| normalize(alias) == target)
        {
            return None;
        }
        let localized = if language.starts_with("zh") && !chinese.is_empty() {
            chinese
        } else {
            original
        };
        let cover = row["images"]["large"]
            .as_str()
            .and_then(|url| url.strip_prefix(ART))
            .and_then(image_key)
            .map(|key| format!("bgm:{key}"))
            .unwrap_or_default();
        aliases.retain(|alias| alias != localized);
        Some(Match {
            title: localized.to_owned(),
            aliases,
            year: released,
            feature: Feature {
                overview: row["summary"].as_str().unwrap_or_default().to_owned(),
                rating: row["rating"]["score"]
                    .as_f64()
                    .filter(|score| *score > 0.0 && *score <= 10.0),
                cover: !cover.is_empty(),
                tags: [cover, String::new()],
                ..Feature::default()
            },
        })
    });
    let first = matches.next()?;
    matches.next().is_none().then_some(first)
}

/// 查询公开动画条目，固定请求上限；服务异常不写入未命中缓存。
pub(super) async fn search(
    client: &Client,
    title: &str,
    year: Option<u16>,
    series: bool,
    language: &str,
    active: &impl Fn() -> bool,
) -> Result<Option<Match>> {
    let mut query = json!({"keyword":title,"filter":{"type":[2],"nsfw":false}});
    if !series && let Some(year) = year {
        query["filter"]["air_date"] = json!([format!(">={year}-01-01"), format!("<={year}-12-31")]);
    }
    let mut rows = Vec::new();
    for page in 0..5 {
        if page > 0 {
            tokio::time::sleep(std::time::Duration::from_millis(250)).await;
        }
        if !active() {
            return Err("cancelled".into());
        }
        let request = client
            .post("https://api.bgm.tv/v0/search/subjects")
            .query(&[("limit", 20), ("offset", page * 20)])
            .json(&query);
        let data = fetch(request, 2 * 1024 * 1024).await?;
        let mut body: Value = serde_json::from_slice(&data).map_err(|_| "protocol")?;
        let total = body["total"].as_u64().ok_or("protocol")?;
        if total > 100 {
            return Ok(None);
        }
        let batch = body["data"].as_array_mut().ok_or("protocol")?;
        rows.append(batch);
        if rows.len() as u64 >= total {
            return Ok(pick(&json!({"data":rows}), title, year, series, language));
        }
        if rows.len() != (page + 1) * 20 {
            return Err("protocol".into());
        }
    }
    Ok(None)
}

/// 只下载已验证的封面，回到旧缓存也必须重新检查文件键。
pub(super) async fn cover(tag: &str) -> Result<Vec<u8>> {
    let key = tag
        .strip_prefix("bgm:")
        .and_then(image_key)
        .ok_or("invalid")?;
    let data = fetch(public_client()?.get(format!("{ART}{key}")), 8 * 1024 * 1024).await?;
    crate::sources::checked_artwork(data)
}

#[cfg(test)]
mod tests {
    use super::*;

    /// 使用固定公开作品验证服务字段、图片格式和别名；不读取用户片库。
    #[tokio::test]
    #[ignore = "需要访问 Bangumi 公开 API 和封面 CDN"]
    async fn public_example() {
        let client = public_client().unwrap();
        let item = search(&client, "千与千寻", Some(2001), false, "zh-CN", &|| {
            true
        })
        .await
        .unwrap()
        .unwrap();
        assert!(item.aliases.iter().any(|name| name == "Spirited Away"));
        assert!(!cover(&item.feature.tags[0]).await.unwrap().is_empty());
    }

    /// 确认别名、电影年份、同名冲突及缓存中的非法封面都被正确处理。
    #[test]
    fn animation_matches() {
        let item = json!({"type":2,"name":"港の灯","name_cn":"港灯","platform":"TV","date":"2022-04-01",
            "infobox":[{"key":"别名","value":[{"v":"Harbour Lights"}]}],
            "images":{"large":"https://lain.bgm.tv/pic/cover/l/ab/12/1234_ABC.jpg"}});
        let movie = json!({"type":2,"name":"港の灯","name_cn":"港灯","platform":"剧场版","date":"2023-01-01"});
        let data = json!({"data":[item,movie]});
        let series = pick(&data, "港の灯", None, true, "zh-CN").unwrap();
        assert_eq!(series.title, "港灯");
        assert!(pick(&data, "Harbour Lights", None, true, "zh-CN").is_some());
        assert!(series.aliases.contains(&"Harbour Lights".to_owned()));
        assert_eq!(series.feature.tags[0], "bgm:ab/12/1234_ABC.jpg");
        assert!(pick(&data, "港灯", Some(2022), false, "zh-CN").is_none());
        assert!(pick(&data, "港灯", Some(2023), false, "zh-CN").is_some());
        assert!(pick(&json!({"data":[item,item]}), "港灯", None, true, "zh-CN").is_none());
        assert!(image_key("ab/12/../cover.jpg").is_none());
        assert!(image_key("ab/12/out.jpg?redirect").is_none());
    }
}
