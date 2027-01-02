use super::{Catalog, Item, Result, database};
use rusqlite::{Connection, OptionalExtension, params};
use serde::{Deserialize, Serialize};
use std::hash::{DefaultHasher, Hash, Hasher};

#[derive(Default, Deserialize)]
#[serde(default)]
pub struct DirectoryQuery {
    pub offset: usize,
    pub anchor: Option<String>,
    pub section: String,
    pub sort: String,
    pub term: String,
    pub exclude: Vec<String>,
}

#[derive(Serialize)]
pub struct DirectoryPage {
    pub revision: String,
    pub total: usize,
    pub offset: usize,
    pub entries: Vec<Item>,
}

/// 数字按有效位数和数值比较，避免 Film 10 排在 Film 2 前面。
fn natural_title(title: &str) -> String {
    let mut key = String::with_capacity(title.len());
    let mut rest = title;
    while let Some(start) = rest.find(|ch: char| ch.is_ascii_digit()) {
        key.push_str(&rest[..start]);
        let digits = &rest[start..];
        let end = digits
            .find(|ch: char| !ch.is_ascii_digit())
            .unwrap_or(digits.len());
        let value = digits[..end].trim_start_matches('0');
        key.push_str(&format!("0{:08}{value}", value.len()));
        rest = &digits[end..];
    }
    key.push_str(rest);
    key
}

/// 整批只能使用一套规则，避免系统排序不可用时混用两类不可比较的键。
fn title_keys<'a>(names: impl Iterator<Item = &'a str> + Clone) -> Vec<Vec<u8>> {
    #[cfg(windows)]
    if let Some(keys) = super::collation::chinese_keys(names.clone()) {
        return keys;
    }
    names
        .map(|name| natural_title(&name.to_lowercase()).into_bytes())
        .collect()
}

/// 和目录索引同事务发布；普通条目复用 discovered，只另存简介和未参与搜索的文件夹。
pub(super) fn update(
    db: &Connection,
    id: &str,
    parent: &str,
    items: &[Item],
    snapshot: Option<&str>,
) -> Result<()> {
    let previous: Option<String> = db
        .query_row(
            "SELECT revision FROM directory_heads WHERE source=?1 AND parent=?2",
            params![id, parent],
            |row| row.get(0),
        )
        .optional()
        .map_err(|_| "storage")?;
    let revision = snapshot.map(|data| {
        let mut hasher = DefaultHasher::new();
        "zh-CN-numeric-1".hash(&mut hasher);
        data.hash(&mut hasher);
        format!("{:016x}", hasher.finish())
    });
    if revision == previous {
        return Ok(());
    }
    db.execute(
        "DELETE FROM directory_order WHERE source=?1 AND parent=?2",
        params![id, parent],
    )
    .map_err(|_| "storage")?;
    let Some(revision) = revision else {
        db.execute(
            "DELETE FROM directory_heads WHERE source=?1 AND parent=?2",
            params![id, parent],
        )
        .map_err(|_| "storage")?;
        return Ok(());
    };
    db.execute(
        "INSERT OR REPLACE INTO directory_heads VALUES (?1,?2,?3,?4)",
        params![id, parent, revision, items.len()],
    )
    .map_err(|_| "storage")?;
    let keys = title_keys(items.iter().map(|item| item.name.as_str()));
    let mut order = items
        .iter()
        .zip(keys)
        .map(|(item, key)| {
            let title = item.name.to_lowercase();
            ((!item.folder, key), title, item)
        })
        .collect::<Vec<_>>();
    order.sort_by(|left, right| left.0.cmp(&right.0));
    let mut insert = db
        .prepare("INSERT INTO directory_order VALUES (?1,?2,?3,?4,?5,?6,?7,?8)")
        .map_err(|_| "storage")?;
    for (ordinal, (_, title, item)) in order.into_iter().enumerate() {
        let feature = item.feature.as_ref();
        let folder;
        let extra = if item.folder && !item.key.starts_with("series:") {
            let mut copy = item.clone();
            if let Some(feature) = copy.feature.as_mut() {
                feature.remote = None;
                feature.credits.clear();
            }
            folder = serde_json::to_string(&copy).map_err(|_| "storage")?;
            &folder
        } else {
            feature.map_or("", |data| data.overview.as_str())
        };
        insert
            .execute(params![
                id,
                parent,
                ordinal,
                item.key,
                title,
                item.detail.parse::<i32>().unwrap_or_default(),
                feature.and_then(|data| data.rating).unwrap_or_default(),
                extra
            ])
            .map_err(|_| "storage")?;
    }
    Ok(())
}

impl Catalog {
    /// 仅在本地索引中按可见窗口回取条目。总数、排序和内容来自同一次只读事务。
    pub fn directory_page(
        &self,
        id: &str,
        parent: &str,
        query: &DirectoryQuery,
    ) -> Result<Option<DirectoryPage>> {
        if query.offset > 110_000 || query.exclude.len() > 10_000 {
            return Err("invalid".into());
        }
        let mut db = database(self.database_path())?;
        let sources = self.entries.read().map_err(|_| "storage")?;
        if !sources.iter().any(|entry| entry.id == id) {
            return Err("missing".into());
        }
        let tx = db.transaction().map_err(|_| "storage")?;
        let head = tx
            .query_row(
                "SELECT revision,total FROM directory_heads WHERE source=?1 AND parent=?2",
                params![id, parent],
                |row| Ok((row.get::<_, String>(0)?, row.get::<_, usize>(1)?)),
            )
            .optional()
            .map_err(|_| "storage")?;
        let Some((revision, count)) = head else {
            return Ok(None);
        };
        let mut filter = String::from("o.source=?1 AND o.parent=?2");
        let mut values = vec![id.to_string(), parent.to_string()];
        if !query.term.trim().is_empty() {
            filter.push_str(" AND instr(o.title,?)>0");
            values.push(query.term.trim().to_lowercase());
        }
        let mut join = "";
        match query.section.as_str() {
            "movies" | "videos" => filter.push_str(" AND o.media LIKE 'video:%'"),
            "shows" => filter.push_str(" AND o.media LIKE 'series:%'"),
            "collections" => filter.push_str(" AND o.media NOT LIKE 'video:%'"),
            "topRated" => filter.push_str(" AND o.media LIKE 'video:%' AND o.rating>0"),
            "folders" => filter.push_str(" AND o.media LIKE 'folder:%'"),
            "catalog" | "unwatched" => {
                filter.push_str(" AND (o.media LIKE 'video:%' OR o.media LIKE 'series:%')");
                if query.section == "unwatched" && !query.exclude.is_empty() {
                    filter.push_str(" AND o.media NOT IN (SELECT value FROM json_each(?))");
                    values.push(serde_json::to_string(&query.exclude).map_err(|_| "invalid")?);
                }
            }
            section
                if section.starts_with("genre:")
                    || section.starts_with("filmSet:")
                    || section == "genres"
                    || section == "filmSets" =>
            {
                join = " JOIN discovered f ON f.source=o.source AND f.parent=o.parent AND f.media=o.media";
                match section {
                    "genres"=>{
                        join=" JOIN discovered f ON f.source=o.source AND f.parent=o.parent AND f.media=o.media JOIN json_each(f.item,'$.feature.genres') g";
                        filter.push_str(" AND (o.media LIKE 'video:%' OR o.media LIKE 'series:%')");
                        filter.push_str(" AND trim(g.value)<>''");
                    }
                    "filmSets"=>filter.push_str(" AND o.media LIKE 'video:%' AND trim(json_extract(f.item,'$.feature.filmSet'))<>''"),
                    _=>{
                        if section.starts_with("genre:") {
                            filter.push_str(" AND (o.media LIKE 'video:%' OR o.media LIKE 'series:%')");
                            filter.push_str(" AND EXISTS (SELECT 1 FROM json_each(f.item,'$.feature.genres') WHERE value=?)");
                        } else {
                            filter.push_str(" AND trim(json_extract(f.item,'$.feature.filmSet'))=?");
                        }
                        values.push(section.split_once(':').ok_or("invalid")?.1.to_owned());
                    }
                }
            }
            _ => {}
        }
        let order = match (query.section.as_str(), query.sort.as_str()) {
            ("topRated", _) | (_, "rating") => "o.rating DESC,o.ordinal",
            (_, "year") => "o.year DESC,o.ordinal",
            _ => "o.ordinal",
        };
        let base = format!("FROM directory_order o{join} WHERE {filter}");
        let grouped = match query.section.as_str() {
            "genres" => Some(("backdrop", "g.value", "")),
            "filmSets" => Some((
                "cover",
                "trim(json_extract(f.item,'$.feature.filmSet'))",
                "HAVING count(*)>=2",
            )),
            _ => None,
        };
        let (window, ordering, total) = if let Some((art, group, having)) = grouped {
            let groups = format!(
                "SELECT coalesce(min(o.ordinal) FILTER (WHERE json_extract(f.item,'$.feature.{art}')),min(o.ordinal)) AS ordinal,count(*) AS parts {base} GROUP BY {group} {having}"
            );
            let total = tx
                .query_row(
                    &format!("SELECT count(*) FROM ({groups})"),
                    rusqlite::params_from_iter(&values),
                    |row| row.get(0),
                )
                .map_err(|_| "storage")?;
            (format!("{groups} ORDER BY ordinal"), "o.ordinal", total)
        } else {
            let total = if filter == "o.source=?1 AND o.parent=?2" {
                count
            } else {
                tx.query_row(
                    &format!("SELECT count(*) {base}"),
                    rusqlite::params_from_iter(&values),
                    |row| row.get(0),
                )
                .map_err(|_| "storage")?
            };
            (
                format!("SELECT o.ordinal,NULL AS parts {base} ORDER BY {order}"),
                order,
                total,
            )
        };
        if let Some(key) = &query.anchor {
            let sql = match grouped {
                None if filter == "o.source=?1 AND o.parent=?2" && order == "o.ordinal" => {
                    format!("SELECT o.ordinal {base} AND o.media=?")
                }
                None => format!(
                    "WITH ordered AS (SELECT o.media,row_number() OVER (ORDER BY {order})-1 AS position {base})
                     SELECT position FROM ordered WHERE media=?"
                ),
                Some(_) => format!(
                    "WITH ordered AS (SELECT o.media,row_number() OVER (ORDER BY {ordering})-1 AS position
                     FROM ({window}) w JOIN directory_order o ON o.source=?1 AND o.parent=?2 AND o.ordinal=w.ordinal)
                     SELECT position FROM ordered WHERE media=?"
                ),
            };
            values.push(key.clone());
            let offset = tx
                .query_row(&sql, rusqlite::params_from_iter(&values), |row| row.get(0))
                .optional()
                .map_err(|_| "storage")?
                .unwrap_or(total);
            return Ok(Some(DirectoryPage {
                revision,
                total,
                offset,
                entries: Vec::new(),
            }));
        }
        let sql=format!("WITH window AS MATERIALIZED ({window} LIMIT 128 OFFSET {})
            SELECT d.item,o.extra,w.parts FROM window w JOIN directory_order o ON o.source=?1 AND o.parent=?2 AND o.ordinal=w.ordinal
            LEFT JOIN discovered d ON d.source=o.source AND d.parent=o.parent AND d.media=o.media ORDER BY {ordering}",query.offset);
        let mut stmt = tx.prepare(&sql).map_err(|_| "storage")?;
        let mut rows = stmt
            .query(rusqlite::params_from_iter(&values))
            .map_err(|_| "storage")?;
        let mut entries = Vec::new();
        while let Some(row) = rows.next().map_err(|_| "storage")? {
            let compact: Option<String> = row.get(0).map_err(|_| "storage")?;
            let extra: String = row.get(1).map_err(|_| "storage")?;
            let item = match compact {
                Some(json) => {
                    let mut item: Item = serde_json::from_str(&json).map_err(|_| "storage")?;
                    if let Some(feature) = item.feature.as_mut() {
                        feature.overview = extra;
                        if query.section == "filmSets" {
                            feature.parts = row.get(2).map_err(|_| "storage")?;
                        }
                    }
                    item
                }
                None => serde_json::from_str(&extra).map_err(|_| "storage")?,
            };
            entries.push(item);
        }
        Ok(Some(DirectoryPage {
            revision,
            total,
            offset: query.offset,
            entries,
        }))
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::sources::{Feature, Kind, Source};

    /// 与普通目录使用同一份拼音、数字和大小写等价样本。
    #[cfg(windows)]
    #[test]
    fn chinese_page_order() {
        let names = [
            "电影 10",
            "中国",
            "Film 10",
            "重庆",
            "长夜",
            "阿飞",
            "电影 2",
            "北方",
            "film 2",
            "春天",
            "Film 2",
            "1",
        ];
        let mut order = title_keys(names.into_iter())
            .into_iter()
            .zip(names)
            .collect::<Vec<_>>();
        order.sort_by(|left, right| left.0.cmp(&right.0));
        assert_eq!(
            order.into_iter().map(|(_, name)| name).collect::<Vec<_>>(),
            [
                "1",
                "阿飞",
                "北方",
                "重庆",
                "春天",
                "电影 2",
                "电影 10",
                "长夜",
                "中国",
                "film 2",
                "Film 2",
                "Film 10"
            ]
        );
    }

    /// 一万条、十万条和小于一万条但超出快照上限的目录均按页读取，不能损失尾页和原始简介。
    #[test]
    fn large_directory_pages() {
        let temp = tempfile::tempdir().unwrap();
        let catalog = Catalog::open(temp.path().into(), "test".into()).unwrap();
        catalog
            .add(
                Source {
                    id: "home".into(),
                    name: "home".into(),
                    kind: Kind::Fn,
                    endpoint: String::new(),
                    account: "local".into(),
                    secured: false,
                },
                String::new(),
            )
            .unwrap();
        let query = DirectoryQuery::default();
        let rows: Vec<_> = (0..10000)
            .map(|index| Item {
                key: match index {
                    0 => "folder:unmatched".into(),
                    1 => "series:show".into(),
                    _ => format!("video:{index}"),
                },
                name: format!("Film {index}"),
                folder: index < 2,
                detail: String::new(),
                feature: None,
            })
            .collect();
        catalog
            .remember_directory("home", "folder:mixed", &rows)
            .unwrap();
        for (section, total) in [("unwatched", 9999), ("catalog", 9999), ("folders", 1)] {
            let result = catalog
                .directory_page(
                    "home",
                    "folder:mixed",
                    &DirectoryQuery {
                        section: section.into(),
                        ..Default::default()
                    },
                )
                .unwrap()
                .unwrap();
            assert_eq!(result.total, total);
            assert!(result.entries[0].folder);
            assert_eq!(
                result.entries[0].key.starts_with("folder:"),
                section == "folders"
            );
        }
        for (total, size) in [(10000, 0), (100000, 0), (900, 10000)] {
            let entries = (0..total)
                .rev()
                .map(|index| Item {
                    key: format!("video:{index}"),
                    name: format!("Film {index}"),
                    folder: false,
                    detail: (2000 + index % 25).to_string(),
                    feature: Some(Feature {
                        overview: "x".repeat(size),
                        rating: Some((index % 10) as f64),
                        film_set: (index >= total - 3).then(|| "Late".to_string()),
                        genres: vec![if index == total - 1 {
                            "Rare".into()
                        } else {
                            "Drama".into()
                        }],
                        ..Default::default()
                    }),
                })
                .collect::<Vec<_>>();
            catalog
                .remember_directory("home", "folder:one", &entries)
                .unwrap();
            let first = catalog
                .directory_page("home", "folder:one", &query)
                .unwrap()
                .unwrap();
            assert_eq!(first.total, total);
            assert!(first.entries.len() <= 128);
            assert_eq!(first.entries[0].name, "Film 0");
            assert_eq!(first.entries[10].name, "Film 10");
            assert_eq!(
                first.entries[0].feature.as_ref().unwrap().overview.len(),
                size
            );
            let tail = catalog
                .directory_page(
                    "home",
                    "folder:one",
                    &DirectoryQuery {
                        offset: total - 14,
                        ..Default::default()
                    },
                )
                .unwrap()
                .unwrap();
            assert_eq!(tail.entries.len(), 14);
            assert_eq!(
                tail.entries.last().unwrap().name,
                format!("Film {}", total - 1)
            );
            let ranked = catalog
                .directory_page(
                    "home",
                    "folder:one",
                    &DirectoryQuery {
                        sort: "rating".into(),
                        term: "film 1".into(),
                        ..Default::default()
                    },
                )
                .unwrap()
                .unwrap();
            assert_eq!(ranked.entries[0].name, "Film 19");
            let located = catalog
                .directory_page(
                    "home",
                    "folder:one",
                    &DirectoryQuery {
                        anchor: Some(ranked.entries[12].key.clone()),
                        sort: "rating".into(),
                        term: "film 1".into(),
                        ..Default::default()
                    },
                )
                .unwrap()
                .unwrap();
            assert_eq!(located.offset, 12);
            assert!(located.entries.is_empty());
            let removed = catalog
                .directory_page(
                    "home",
                    "folder:one",
                    &DirectoryQuery {
                        anchor: Some("video:33".into()),
                        section: "unwatched".into(),
                        exclude: vec!["video:33".into()],
                        ..Default::default()
                    },
                )
                .unwrap()
                .unwrap();
            assert_eq!(removed.offset, total - 1);
            let sets = catalog
                .directory_page(
                    "home",
                    "folder:one",
                    &DirectoryQuery {
                        section: "filmSets".into(),
                        ..Default::default()
                    },
                )
                .unwrap()
                .unwrap();
            assert_eq!(sets.total, 1);
            assert_eq!(sets.entries[0].feature.as_ref().unwrap().parts, Some(3));
            let genres = catalog
                .directory_page(
                    "home",
                    "folder:one",
                    &DirectoryQuery {
                        section: "genres".into(),
                        ..Default::default()
                    },
                )
                .unwrap()
                .unwrap();
            assert_eq!(genres.total, 2);
            assert!(
                genres
                    .entries
                    .iter()
                    .any(|entry| entry.name == format!("Film {}", total - 1))
            );
            let full_bytes = serde_json::to_vec(&entries).unwrap().len();
            let first_bytes = serde_json::to_vec(&first).unwrap().len();
            assert!(first_bytes < full_bytes);
            assert!(
                catalog
                    .directory_snapshot("home", "folder:one")
                    .unwrap()
                    .is_none()
            );
            println!(
                "total={total} first_rows={} full_bytes={full_bytes} first_bytes={first_bytes}",
                first.entries.len()
            );
        }
        catalog
            .remember_directory("home", "folder:one", &[])
            .unwrap();
        assert!(
            catalog
                .directory_page("home", "folder:one", &query)
                .unwrap()
                .is_none()
        );
        catalog.remove("home").unwrap();
        assert!(
            catalog
                .directory_page("home", "folder:one", &query)
                .is_err()
        );
    }
}
