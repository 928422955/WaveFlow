use crate::{
    Result,
    catalog::Catalog,
    library::{LIBRARY_CLASS, database, indexed_row},
    sources::Item,
};
use rusqlite::{Connection, OptionalExtension, params};
use serde::{Deserialize, Serialize};
use serde_json::value::RawValue;
#[cfg(windows)]
mod collation;
mod pages;
pub use pages::{DirectoryPage, DirectoryQuery};
use std::{
    borrow::Cow,
    collections::{HashMap, HashSet},
    ops::Range,
    sync::LazyLock,
};

#[derive(Deserialize, Serialize)]
pub struct Hit<Media = Item> {
    id: String,
    parent: String,
    item: Media,
    series: Option<String>,
}

/// 需要逐项读取结果的调用方保留条目的原始 JSON。
pub type LibraryHit = Hit<Box<RawValue>>;

pub const MAX_CACHED_ARTWORK_BYTES: usize = 2 * 1024 * 1024;

/// 搜索索引同时保留原名，展示仍使用来源的主标题。
fn search_names(item: &Item) -> String {
    let mut names = item.name.to_lowercase();
    if let Some(feature) = &item.feature {
        for alias in &feature.aliases {
            names.push('\n');
            names.push_str(&alias.to_lowercase());
        }
    }
    names
}

/// 保留倒序读取和原始元数据，来源和目录在输出时按连续区间编码一次。
static MOVIE_ROWS: LazyLock<String> = LazyLock::new(|| {
    format!(
        r#"SELECT media,parent,item
           FROM discovered WHERE source=?1 AND {LIBRARY_CLASS}=1 ORDER BY rowid DESC"#
    )
});

const MOVIE_ALIASES: &str =
    "SELECT source,parent,item FROM discovered WHERE rowid IN (
        SELECT rowid FROM discovered
        WHERE json_valid(item) AND json_extract(item,'$.feature.movieIds') IS NOT NULL
          AND json_extract(item,'$.feature.movieIds.imdb') IN (SELECT value FROM json_each(?1))
        UNION ALL
        SELECT rowid FROM discovered
        WHERE json_valid(item) AND json_extract(item,'$.feature.movieIds') IS NOT NULL
          AND json_extract(item,'$.feature.movieIds.tmdb') IN (SELECT value FROM json_each(?2))
     )
     UNION ALL
     SELECT videos.source,'',json_set(json_extract(metadata,'$.item'),'$.name',json_extract(metadata,'$.title'))
     FROM videos LEFT JOIN corrections USING(source,path)
     WHERE corrections.title IS NULL AND videos.rowid IN (
        SELECT rowid FROM videos
        WHERE json_valid(metadata) AND json_extract(metadata,'$.item.feature.movieIds') IS NOT NULL
          AND json_extract(metadata,'$.item.feature.movieIds.imdb') IN (SELECT value FROM json_each(?1))
        UNION ALL
        SELECT rowid FROM videos
        WHERE json_valid(metadata) AND json_extract(metadata,'$.item.feature.movieIds') IS NOT NULL
          AND json_extract(metadata,'$.item.feature.movieIds.tmdb') IN (SELECT value FROM json_each(?2))
     )";

/// 在已索引的电影中补充其他语言的片名；只跟随一次双编号关联，限制每个来源的总结果。
fn movie_aliases(
    db: &Connection,
    hits: &mut Vec<Hit>,
    seen: &mut HashMap<String, HashSet<String>>,
) -> Result<()> {
    let mut imdb_map = HashMap::new();
    let mut tmdb_map = HashMap::new();
    let mut checked_imdb = HashSet::new();
    let mut checked_tmdb = HashSet::new();
    let mut offset = 0;
    for _ in 0..2 {
        let mut imdb = HashSet::new();
        let mut tmdb = HashSet::new();
        for hit in &hits[offset..] {
            let Some(ids) = hit
                .item
                .feature
                .as_ref()
                .and_then(|info| info.movie_ids.as_ref())
            else {
                continue;
            };
            if let Some(value) = &ids.imdb
                && checked_imdb.insert(value.clone())
            {
                imdb.insert(value.clone());
            }
            if let Some(value) = ids.tmdb
                && checked_tmdb.insert(value)
            {
                tmdb.insert(value);
            }
            if let (Some(key), Some(number)) = (&ids.imdb, ids.tmdb) {
                imdb_map.insert(key.clone(), number);
                tmdb_map.insert(number, key.clone());
            }
        }
        if imdb.is_empty() && tmdb.is_empty() {
            break;
        }
        offset = hits.len();
        let mut query = db.prepare_cached(MOVIE_ALIASES).map_err(|_| "storage")?;
        let mut rows = query
            .query(params![
                serde_json::to_string(&imdb).map_err(|_| "storage")?,
                serde_json::to_string(&tmdb).map_err(|_| "storage")?
            ])
            .map_err(|_| "storage")?;
        while let Some(row) = rows.next().map_err(|_| "storage")? {
            let id: String = row.get(0).map_err(|_| "storage")?;
            let Some(files) = seen.get_mut(&id) else {
                continue;
            };
            if files.len() >= 40 {
                continue;
            }
            let data: String = row.get(2).map_err(|_| "storage")?;
            let item: Item = serde_json::from_str(&data).map_err(|_| "storage")?;
            let Some(ids) = item
                .feature
                .as_ref()
                .and_then(|info| info.movie_ids.as_ref())
            else {
                continue;
            };
            if let (Some(key), Some(number)) = (&ids.imdb, ids.tmdb)
                && (imdb_map.get(key).is_some_and(|prior| *prior != number)
                    || tmdb_map.get(&number).is_some_and(|prior| prior != key))
            {
                continue;
            }
            if files.insert(item.key.clone()) {
                hits.push(Hit {
                    id,
                    parent: row.get(1).map_err(|_| "storage")?,
                    item,
                    series: None,
                });
            }
        }
    }
    Ok(())
}

/// 比较和写入使用相同的精简条目，单独更新简介或服务器进度不必重建检索索引。
fn indexed_item<'a>(item: &Item, snapshot: &'a str) -> Result<Cow<'a, str>> {
    if !item.feature.as_ref().is_some_and(|feature| {
        !feature.overview.is_empty() || !feature.credits.is_empty() || feature.genres.len() > 12
    }) {
        return Ok(Cow::Borrowed(snapshot));
    }
    let mut compact = item.clone();
    if let Some(feature) = compact.feature.as_mut() {
        feature.overview.clear();
        feature.remote = None;
        feature.genres.truncate(12);
    }
    serde_json::to_string(&compact)
        .map(Cow::Owned)
        .map_err(|_| "storage".into())
}

/// 仅复用本来源最后连续写入的整批记录。其他目录后来写入过时，仍须恢复当前目录的优先级。
fn same_directory(
    db: &Connection,
    id: &str,
    parent: &str,
    rows: &[(&Item, Range<usize>)],
    data: &str,
) -> Result<bool> {
    let (count, first, last): (usize, i64, i64) = db
        .query_row(
            "SELECT count(*),coalesce(min(rowid),0),coalesce(max(rowid),0)
             FROM discovered WHERE source=?1 AND parent=?2",
            params![id, parent],
            |row| Ok((row.get(0)?, row.get(1)?, row.get(2)?)),
        )
        .map_err(|_| "storage")?;
    if count == 0 {
        return Ok(rows.is_empty());
    }
    if count != rows.len() || last.checked_sub(first) != Some(count as i64 - 1) {
        return Ok(false);
    }
    let newer: bool = db
        .query_row(
            "SELECT EXISTS(SELECT 1 FROM discovered WHERE source=?1 AND rowid>?2)",
            params![id, last],
            |row| row.get(0),
        )
        .map_err(|_| "storage")?;
    if newer {
        return Ok(false);
    }
    let mut query = db
        .prepare(
            "SELECT media,name,item FROM discovered WHERE rowid BETWEEN ?1 AND ?2 ORDER BY rowid",
        )
        .map_err(|_| "storage")?;
    let mut stored = query.query([first, last]).map_err(|_| "storage")?;
    for (item, range) in rows {
        let Some(row) = stored.next().map_err(|_| "storage")? else {
            return Ok(false);
        };
        let text = |column: usize| row.get_ref(column).ok()?.as_str().ok();
        if text(0) != Some(&item.key)
            || text(1) != Some(&search_names(item))
            || text(2) != Some(indexed_item(item, &data[range.clone()])?.as_ref())
        {
            return Ok(false);
        }
    }
    Ok(true)
}

impl Catalog {
    /// 仅读取封面和背景图的有效载荷；清除后空页由 SQLite 复用，不影响索引和自选图片。
    pub fn artwork_cache_bytes(&self, clear: bool) -> Result<u64> {
        let db = database(self.database_path())?;
        if clear {
            db.execute("DELETE FROM artwork_cache", [])
                .map_err(|_| "storage")?;
        }
        db.query_row(
            "SELECT COALESCE(SUM(length(image)),0) FROM artwork_cache",
            [],
            |row| row.get(0),
        )
        .map_err(|_| "storage".into())
    }

    /// 只复用同来源、同影片和同版本的封面，剧照与竖版海报分别缓存。
    pub fn cached_artwork(
        &self,
        id: &str,
        key: &str,
        wide: bool,
        tag: &str,
    ) -> Result<Option<Vec<u8>>> {
        let db = database(self.database_path())?;
        let image:Option<Vec<u8>>=db.query_row(
            "SELECT image FROM artwork_cache WHERE source=?1 AND media=?2 AND wide=?3 AND tag=?4",
            params![id,key,wide,tag],|row|row.get(0)
        ).optional().map_err(|_|"storage")?;
        image.map(crate::sources::checked_artwork).transpose()
    }

    /// 取最近一次成功缓存的艺术字标题，供离线或查询失败时继续显示。
    pub fn cached_logo(&self, id: &str, key: &str) -> Result<Option<Vec<u8>>> {
        let db = database(self.database_path())?;
        let image: Option<Vec<u8>> = db
            .query_row(
                "SELECT image FROM artwork_cache WHERE source=?1 AND media=?2 AND wide=0 AND tag LIKE 'logo:%' ORDER BY rowid DESC LIMIT 1",
                params![id, key],
                |row| row.get(0),
            )
            .optional()
            .map_err(|_| "storage")?;
        image.map(crate::sources::checked_artwork).transpose()
    }

    /// 只缓存已校验的图片；限制单图两兆和全库九十六兆，淘汰最早写入的条目。
    pub fn remember_artwork(
        &self,
        id: &str,
        key: &str,
        wide: bool,
        tag: &str,
        image: &[u8],
    ) -> Result<()> {
        if image.len() > MAX_CACHED_ARTWORK_BYTES || tag.is_empty() {
            return Ok(());
        }
        let mut db = database(self.database_path())?;
        let entries = self.entries.read().map_err(|_| "storage")?;
        if !entries
            .iter()
            .any(|entry| entry.id == id && entry.kind.is_media_server())
        {
            return Err("missing".into());
        }
        let tx = db.transaction().map_err(|_| "storage")?;
        tx.execute("INSERT OR REPLACE INTO artwork_cache (source,media,wide,tag,image) VALUES (?1,?2,?3,?4,?5)",
            params![id,key,wide,tag,image]).map_err(|_|"storage")?;
        tx.execute("DELETE FROM artwork_cache WHERE rowid IN (
            SELECT rowid FROM (SELECT rowid,SUM(length(image)) OVER (ORDER BY rowid DESC) AS bytes FROM artwork_cache)
            WHERE bytes>?1)",[96*1024*1024]).map_err(|_|"storage")?;
        tx.commit().map_err(|_| "storage".into())
    }

    /// 离线目录按来源和父级精确读取；已删除的来源不能凭旧标识重新取回内容。
    pub fn directory_snapshot(&self, id: &str, parent: &str) -> Result<Option<Vec<Item>>> {
        let db = database(self.database_path())?;
        let entries = self.entries.read().map_err(|_| "storage")?;
        if !entries.iter().any(|entry| entry.id == id) {
            return Err("missing".into());
        }
        let bytes: Option<Vec<u8>> = db
            .query_row(
                "SELECT items FROM directory_snapshots WHERE source=?1 AND parent=?2",
                params![id, parent],
                |row| row.get(0),
            )
            .optional()
            .map_err(|_| "storage")?;
        bytes
            .map(|data| serde_json::from_slice(&data).map_err(|_| "storage".into()))
            .transpose()
    }

    /// 仅缓存当前层；索引优先复用快照中的 JSON 字节区间，只有字段不同时才单独编码。
    pub fn remember_directory(&self, id: &str, parent: &str, items: &[Item]) -> Result<()> {
        let mut db = database(self.database_path())?;
        let entries = self.entries.read().map_err(|_| "storage")?;
        if !entries.iter().any(|source| source.id == id) {
            return Err("missing".into());
        }
        let mut data = String::from("[");
        let mut rows = Vec::with_capacity(items.len());
        for item in items {
            if data.len() > 1 {
                data.push(',');
            }
            let mut snapshot = Cow::Borrowed(item);
            if item
                .feature
                .as_ref()
                .is_some_and(|feature| feature.remote.is_some() || !feature.credits.is_empty())
                && let Some(feature) = snapshot.to_mut().feature.as_mut()
            {
                feature.remote = None;
                feature.credits.clear();
            }
            let start = data.len();
            data.push_str(&serde_json::to_string(&snapshot).map_err(|_| "storage")?);
            if !item.folder || item.key.starts_with("series:") {
                rows.push((item, start..data.len()));
            }
        }
        data.push(']');
        let tx = db.transaction().map_err(|_| "storage")?;
        let paged = parent.starts_with("folder:")
            && (items.len() >= 10_000 || data.len() > 8 * 1024 * 1024);
        pages::update(&tx, id, parent, items, paged.then_some(&data))?;
        if !paged && data.len() <= 8 * 1024 * 1024 {
            tx.execute("INSERT OR REPLACE INTO directory_snapshots (source,parent,items) VALUES (?1,?2,?3)",params![id,parent,data.as_bytes()]).map_err(|_|"storage")?;
            tx.execute("DELETE FROM directory_snapshots WHERE rowid IN (SELECT rowid FROM directory_snapshots WHERE source=?1 AND parent<>'' ORDER BY rowid DESC LIMIT -1 OFFSET 24)",[id]).map_err(|_|"storage")?;
        } else {
            tx.execute(
                "DELETE FROM directory_snapshots WHERE source=?1 AND parent=?2",
                params![id, parent],
            )
            .map_err(|_| "storage")?;
        }
        if same_directory(&tx, id, parent, &rows, &data)? {
            return tx.commit().map_err(|_| "storage".into());
        }
        tx.execute(
            "DELETE FROM discovered WHERE source=?1 AND parent=?2",
            params![id, parent],
        )
        .map_err(|_| "storage")?;
        {
            let mut insert = tx
                .prepare("INSERT OR REPLACE INTO discovered VALUES (?1,?2,?3,?4,?5)")
                .map_err(|_| "storage")?;
            for (item, range) in rows {
                let json = indexed_item(item, &data[range])?;
                insert
                    .execute(params![id, parent, item.key, search_names(item), json])
                    .map_err(|_| "storage")?;
            }
        }
        tx.commit().map_err(|_| "storage".into())
    }

    /// 统一首页只返回电影和整剧代表项；季、单集和播放队列仍从原始来源读取。
    pub fn movie_library(&self) -> Result<Vec<LibraryHit>> {
        let mut data = Vec::new();
        self.write_movie_library(&mut data)?;
        let rows: Vec<&RawValue> = serde_json::from_slice(&data).map_err(|_| "storage")?;
        let mut hits = Vec::new();
        for row in rows {
            if row.get().starts_with('[') {
                let (id, parent, items): (String, String, Vec<Box<RawValue>>) =
                    serde_json::from_str(row.get()).map_err(|_| "storage")?;
                hits.extend(items.into_iter().map(|item| Hit {
                    id: id.clone(),
                    parent: parent.clone(),
                    item,
                    series: None,
                }));
                continue;
            }
            hits.push(serde_json::from_str(row.get()).map_err(|_| "storage")?);
        }
        Ok(hits)
    }

    /// 本机索引保留整剧分组信息，远端条目用 [来源, 目录, 条目数组]，不按目录重排。
    pub fn write_movie_library(&self, data: &mut Vec<u8>) -> Result<()> {
        self.write_rows(data, false)
    }

    /// 数字只引用本次响应中先前写入的完整远端条目，不跨请求持有目录或缓存。
    pub fn write_shared_library(&self, data: &mut Vec<u8>) -> Result<()> {
        self.write_rows(data, true)
    }

    /// 复用已编码的字节范围核对所有字段，不用片名、编号或哈希代替相等判断。
    fn write_rows(&self, data: &mut Vec<u8>, shared: bool) -> Result<()> {
        let mut dictionary = HashMap::<String, (usize, Range<usize>)>::new();
        let mut ordinal = 0;
        let db = database(self.database_path())?;
        let mut discovered = db.prepare(&MOVIE_ROWS).map_err(|_| "storage")?;
        data.push(b'[');
        let start = data.len();
        for source in self.list()? {
            let id = source.id;
            let mut seen = HashSet::new();
            if !source.kind.is_media_server() {
                let mut shows = HashSet::new();
                for mut entry in self.cached(&id)? {
                    seen.insert(entry.item.key.clone());
                    let series = entry.episode.is_some() || entry.season.is_some();
                    if series && !shows.insert(entry.title.to_lowercase()) {
                        continue;
                    }
                    entry.item.name = entry.title;
                    let hit = Hit {
                        id: id.clone(),
                        parent: String::new(),
                        series: series.then(|| entry.item.name.clone()),
                        item: entry.item,
                    };
                    if data.len() > start {
                        data.push(b',');
                    }
                    serde_json::to_writer(&mut *data, &hit).map_err(|_| "storage")?;
                }
            }
            let mut rows = discovered.query([&id]).map_err(|_| "storage")?;
            let mut current_parent: Option<String> = None;
            while let Some(row) = rows.next().map_err(|_| "storage")? {
                if !seen.insert(row.get(0).map_err(|_| "storage")?) {
                    continue;
                }
                let parent = row
                    .get_ref(1)
                    .map_err(|_| "storage")?
                    .as_str()
                    .map_err(|_| "storage")?;
                if current_parent.as_deref() == Some(parent) {
                    data.push(b',');
                } else {
                    if current_parent.is_some() {
                        data.extend_from_slice(b"]]");
                    }
                    if data.len() > start {
                        data.push(b',');
                    }
                    data.push(b'[');
                    serde_json::to_writer(&mut *data, &id).map_err(|_| "storage")?;
                    data.push(b',');
                    serde_json::to_writer(&mut *data, parent).map_err(|_| "storage")?;
                    data.extend_from_slice(b",[");
                    current_parent = Some(parent.to_owned());
                }
                let value = row
                    .get_ref(2)
                    .map_err(|_| "storage")?
                    .as_bytes()
                    .map_err(|_| "storage")?;
                if shared {
                    let key = row
                        .get_ref(0)
                        .map_err(|_| "storage")?
                        .as_str()
                        .map_err(|_| "storage")?;
                    if let Some((index, range)) = dictionary.get(key)
                        && &data[range.clone()] == value
                    {
                        serde_json::to_writer(&mut *data, index).map_err(|_| "storage")?;
                        continue;
                    }
                    dictionary.insert(
                        key.to_owned(),
                        (ordinal, data.len()..data.len() + value.len()),
                    );
                    ordinal += 1;
                }
                data.extend_from_slice(value);
            }
            if current_parent.is_some() {
                data.extend_from_slice(b"]]");
            }
        }
        data.push(b']');
        Ok(())
    }

    /// 仅查本机数据库；每个来源最多返回四十条，避免一个大库挤掉其他来源。
    pub fn search_titles(&self, term: &str) -> Result<Vec<Hit>> {
        let query = term.trim().to_lowercase();
        if query.is_empty() || query.len() > 512 {
            return Ok(Vec::new());
        }
        let db = database(self.database_path())?;
        let mut indexed = db
            .prepare(
                "WITH names AS MATERIALIZED (
                    SELECT identity FROM matches WHERE source=?1 AND json_valid(data) AND
                     (instr(lower(json_extract(data,'$.result.title')),?2)>0 OR
                      EXISTS(SELECT 1 FROM json_each(data,'$.result.aliases') WHERE instr(lower(value),?2)>0))
                 )
             SELECT metadata,title,year FROM effective_videos WHERE source=?1 AND
             (instr(lower(coalesce(title,json_extract(metadata,'$.title'))),?2)>0 OR instr(lower(path),?2)>0
              OR (title IS NULL AND EXISTS(
                SELECT 1 FROM json_each(metadata,'$.item.feature.aliases') WHERE instr(lower(value),?2)>0))
              OR (EXISTS(SELECT 1 FROM names) AND
                (CASE WHEN json_extract(metadata,'$.season') IS NOT NULL OR json_extract(metadata,'$.episode') IS NOT NULL
                 THEN 'true:0:' ELSE 'false:' || coalesce(CASE WHEN title IS NULL THEN json_extract(metadata,'$.year') ELSE year END,0) || ':' END)
                 || lower(coalesce(title,json_extract(metadata,'$.title'))) IN (SELECT identity FROM names)))
             ORDER BY lower(coalesce(title,json_extract(metadata,'$.title')))=?2 DESC, path LIMIT 40",
            )
            .map_err(|_| "storage")?;
        let mut discovered = db
            .prepare(&format!(
                "SELECT parent,item FROM discovered WHERE source=?1 AND {LIBRARY_CLASS}>=0
                 AND instr(name,?2)>0 ORDER BY name=?2 DESC, name, rowid LIMIT 40"
            ))
            .map_err(|_| "storage")?;
        let mut hits = Vec::new();
        let mut files = HashMap::new();
        for source in self.list()? {
            let id = source.id;
            let mut seen = HashSet::new();
            let rows = indexed
                .query_map(params![id, query], indexed_row)
                .map_err(|_| "storage")?;
            let mut local = Vec::new();
            for row in rows {
                local.push(row.map_err(|_| "storage")?);
            }
            if !local.is_empty() {
                crate::metadata::enrich(self, &id, &mut local)?;
            }
            for mut entry in local {
                seen.insert(entry.item.key.clone());
                let series = entry.episode.map(|_| entry.title.clone());
                if series.is_none() {
                    entry.item.name = entry.title;
                }
                hits.push(Hit {
                    id: id.clone(),
                    parent: String::new(),
                    item: entry.item,
                    series,
                });
            }
            let rows = discovered
                .query_map(params![id, query], |row| {
                    Ok((row.get::<_, String>(0)?, row.get::<_, String>(1)?))
                })
                .map_err(|_| "storage")?;
            for row in rows {
                if seen.len() >= 40 {
                    break;
                }
                let (parent, data) = row.map_err(|_| "storage")?;
                let item: Item = serde_json::from_str(&data).map_err(|_| "storage")?;
                if seen.insert(item.key.clone()) {
                    hits.push(Hit {
                        id: id.clone(),
                        parent,
                        item,
                        series: None,
                    });
                }
            }
            files.insert(id, seen);
        }
        movie_aliases(&db, &mut hits, &mut files)?;
        Ok(hits)
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::sources::{Credit, Feature, Kind, MovieIds, RemoteProgress, Source};
    use rusqlite::StatementStatus;
    use std::fs;
    use std::time::Instant;

    /// 相同文件键只有元数据完全一致时才复用，来源和父目录始终独立。
    #[test]
    fn shared_library_rows() {
        let home = tempfile::tempdir().unwrap();
        let catalog = Catalog::open(home.path().into(), "test".into()).unwrap();
        for id in ["one", "two", "three"] {
            catalog
                .add(
                    Source {
                        id: id.into(),
                        name: id.into(),
                        kind: Kind::Emby,
                        endpoint: String::new(),
                        account: String::new(),
                        secured: false,
                    },
                    String::new(),
                )
                .unwrap();
            let mut item = Item {
                key: "video:one".into(),
                name: "海港".into(),
                folder: false,
                detail: "2026".into(),
                feature: Some(Feature::default()),
            };
            if id == "three" {
                item.feature.as_mut().unwrap().aliases.push("Port".into());
            }
            catalog
                .remember_directory(id, &format!("folder:{id}"), &[item])
                .unwrap();
        }
        let mut raw = Vec::new();
        let mut compact = Vec::new();
        catalog.write_movie_library(&mut raw).unwrap();
        catalog.write_shared_library(&mut compact).unwrap();
        let rows: serde_json::Value = serde_json::from_slice(&compact).unwrap();
        assert!(compact.len() < raw.len());
        assert_eq!(rows[1][1], "folder:two");
        assert_eq!(rows[1][2][0], 0);
        assert_eq!(rows[2][2][0]["feature"]["aliases"][0], "Port");
        assert_eq!(catalog.movie_library().unwrap().len(), 3);
    }

    /// 同片跨目录只保留最新有效行；顺序扫描不应再为整批元数据临时排序。
    #[test]
    fn movie_rows_follow_source_order() {
        let home = tempfile::tempdir().unwrap();
        let catalog = Catalog::open(home.path().into(), "test".into()).unwrap();
        catalog
            .add(
                Source {
                    id: "library".into(),
                    name: "Library".into(),
                    kind: Kind::Emby,
                    endpoint: String::new(),
                    account: String::new(),
                    secured: false,
                },
                String::new(),
            )
            .unwrap();
        let db = database(catalog.database_path()).unwrap();
        for (parent, media, title) in [
            ("folder:old", "video:1", "Old"),
            ("folder:new", "video:2", "Other"),
            ("folder:new", "video:1", "New"),
            ("season:s:1", "video:1", "Episode"),
            ("folder:bad", "video:3", "Mismatch"),
            ("folder:\"海\\港\n", "series:1", "Show"),
        ] {
            let item = serde_json::json!({
                "key": if title == "Mismatch" { "video:4" } else { media },
                "folder": media.starts_with("series:"),
                "name": title,
                "detail": ""
            });
            db.execute(
                "INSERT INTO discovered VALUES ('library',?1,?2,?3,?4)",
                params![parent, media, title.to_lowercase(), item.to_string()],
            )
            .unwrap();
        }
        db.execute(
            "INSERT INTO discovered VALUES ('library','folder:bad','video:5','show','{')",
            [],
        )
        .unwrap();
        let hits = catalog.movie_library().unwrap();
        assert_eq!(hits[0].parent, "folder:\"海\\港\n");
        assert_eq!(catalog.search_titles("show").unwrap().len(), 1);
        assert_eq!(catalog.search_titles("episode").unwrap().len(), 1);
        let names: Vec<_> = hits
            .iter()
            .map(|hit| serde_json::to_value(hit).unwrap()["item"]["name"].clone())
            .collect();
        assert_eq!(names, ["Show", "New", "Other"]);
        let mut rows = db.prepare(&MOVIE_ROWS).unwrap();
        let keys = rows
            .query_map(["library"], |row| row.get::<_, String>(0))
            .unwrap()
            .collect::<rusqlite::Result<Vec<_>>>()
            .unwrap();
        assert_eq!(keys, ["series:1", "video:1", "video:2", "video:1"]);
        assert_eq!(rows.get_status(StatementStatus::Sort), 0);
        db.execute("UPDATE discovered SET item='{}' WHERE media='series:1'", [])
            .unwrap();
        assert_eq!(catalog.movie_library().unwrap().len(), 2);
    }

    /// 已有缓存首次建分类索引时不要求重新扫描，坏行不影响其余条目或旧版元数据。
    #[test]
    fn existing_library_is_indexed_without_rescanning() {
        let home = tempfile::tempdir().unwrap();
        let path = home.path().join("library.db");
        let legacy = Connection::open(&path).unwrap();
        legacy
            .execute_batch(
                "CREATE TABLE discovered (
                    source TEXT NOT NULL, parent TEXT NOT NULL, media TEXT NOT NULL,
                    name TEXT NOT NULL, item TEXT NOT NULL, PRIMARY KEY (source,parent,media)
                );",
            )
            .unwrap();
        let id = "库\"一";
        let item = serde_json::json!({
            "key": "video:1", "folder": false, "name": "港口", "detail": "2025",
            "extra": { "aliases": ["Harbour", "港口"] }
        });
        legacy
            .execute(
                "INSERT INTO discovered VALUES (?1,'','video:1','港口',?2),
                 (?1,'','video:2','损坏','{')",
                params![id, item.to_string()],
            )
            .unwrap();
        drop(legacy);
        for _ in 0..2 {
            let db = database(path.clone()).unwrap();
            let mut query = db.prepare(&MOVIE_ROWS).unwrap();
            let hits = query
                .query_map([id], |row| row.get::<_, String>(2))
                .unwrap()
                .collect::<rusqlite::Result<Vec<_>>>()
                .unwrap();
            assert_eq!(hits.len(), 1);
            let hit: serde_json::Value = serde_json::from_str(&hits[0]).unwrap();
            assert_eq!(hit, item);
        }
    }

    /// 重复刷新不重写相同索引，另一个目录刷新过同一影片后仍按最新目录展示。
    #[test]
    fn unchanged_directory_retains_rows_and_latest_parent() {
        let home = tempfile::tempdir().unwrap();
        let catalog = Catalog::open(home.path().into(), "test".into()).unwrap();
        catalog
            .add(
                Source {
                    id: "nas".into(),
                    name: "Library".into(),
                    kind: Kind::Emby,
                    endpoint: String::new(),
                    account: String::new(),
                    secured: false,
                },
                String::new(),
            )
            .unwrap();
        let db = database(catalog.database_path()).unwrap();
        db.execute_batch(
            "CREATE TABLE rewrites(media TEXT);
             CREATE TRIGGER count_rewrites AFTER INSERT ON discovered
             BEGIN INSERT INTO rewrites VALUES (new.media); END;",
        )
        .unwrap();
        let mut items = vec![Item {
            key: "video:first".into(),
            name: "港口".into(),
            folder: false,
            detail: "2026".into(),
            feature: Some(Feature::default()),
        }];
        catalog.remember_directory("nas", "a", &items).unwrap();
        items[0].feature.as_mut().unwrap().overview = "新简介".into();
        catalog.remember_directory("nas", "a", &items).unwrap();
        let count: usize = db
            .query_row("SELECT count(*) FROM rewrites", [], |row| row.get(0))
            .unwrap();
        assert_eq!(count, 1);
        let saved = catalog.directory_snapshot("nas", "a").unwrap().unwrap();
        assert_eq!(saved, items);
        catalog.remember_directory("nas", "b", &items).unwrap();
        assert_eq!(catalog.movie_library().unwrap()[0].parent, "b");
        catalog.remember_directory("nas", "a", &items).unwrap();
        assert_eq!(catalog.movie_library().unwrap()[0].parent, "a");
        items[0].name = "更新片名".into();
        catalog.remember_directory("nas", "a", &items).unwrap();
        assert_eq!(catalog.search_titles("更新片名").unwrap().len(), 1);
        let mut second = items[0].clone();
        second.key = "video:second".into();
        items.push(second);
        catalog.remember_directory("nas", "a", &items).unwrap();
        items.reverse();
        catalog.remember_directory("nas", "a", &items).unwrap();
        let reordered = catalog.movie_library().unwrap();
        assert_eq!(reordered.len(), 2);
        assert_eq!(
            serde_json::to_value(&reordered[0]).unwrap()["item"]["key"],
            "video:first"
        );
        catalog.remember_directory("nas", "a", &[]).unwrap();
        assert_eq!(catalog.movie_library().unwrap()[0].parent, "b");
    }

    /// 在独立的四源临时库里测完整目录替换和旧库首次建索引，不包含网络或界面耗时。
    #[test]
    #[ignore = "本地四万条目录写入和升级基准"]
    fn benchmark_library_refresh() {
        let home = tempfile::tempdir().unwrap();
        let catalog = Catalog::open(home.path().into(), "test".into()).unwrap();
        let ids = ["one", "two", "three", "four"];
        let mut items = (1..=10_000)
            .map(|number| Item {
                key: format!("video:{number}"),
                name: format!("电影 {number}"),
                folder: false,
                detail: "2025".into(),
                feature: Some(Feature {
                    movie_ids: Some(MovieIds {
                        imdb: None,
                        tmdb: Some(number),
                    }),
                    ..Feature::default()
                }),
            })
            .collect::<Vec<_>>();
        for id in ids {
            catalog
                .add(
                    Source {
                        id: id.into(),
                        name: id.into(),
                        kind: Kind::Emby,
                        endpoint: String::new(),
                        account: String::new(),
                        secured: false,
                    },
                    String::new(),
                )
                .unwrap();
            catalog.remember_directory(id, "", &items).unwrap();
        }
        for round in 1..=3 {
            let db = database(catalog.database_path()).unwrap();
            db.execute_batch("DROP INDEX discovered_kind").unwrap();
            drop(db);
            let start = Instant::now();
            let upgraded = database(catalog.database_path()).unwrap();
            let upgrade = start.elapsed().as_millis();
            drop(upgraded);
            let start = Instant::now();
            let reopened = database(catalog.database_path()).unwrap();
            let reopen = start.elapsed().as_micros();
            drop(reopened);
            items[0].name = format!("更新 {round}");
            let mut writes = Vec::new();
            for id in ids {
                items[1].name = if id == "one" { "海港" } else { "Harbour" }.into();
                let start = Instant::now();
                catalog.remember_directory(id, "", &items).unwrap();
                writes.push(start.elapsed().as_millis());
            }
            assert_eq!(catalog.search_titles(&items[0].name).unwrap().len(), 4);
            assert_eq!(catalog.movie_library().unwrap().len(), 40_000);
            let mut repeated = Vec::new();
            for id in ids {
                items[1].name = if id == "one" { "海港" } else { "Harbour" }.into();
                let start = Instant::now();
                catalog.remember_directory(id, "", &items).unwrap();
                repeated.push(start.elapsed().as_millis());
            }
            println!(
                "upgrade_ms={upgrade} reopen_us={reopen} writes_ms={writes:?} repeat_ms={repeated:?}"
            );
        }
        for (term, expected) in [("电影", 160), ("9999", 4), ("海港", 4), ("无结果", 0)] {
            let mut samples = Vec::new();
            for round in 0..21 {
                let start = Instant::now();
                let hits = catalog.search_titles(term).unwrap();
                let elapsed = start.elapsed().as_micros();
                assert_eq!(hits.len(), expected);
                for id in ids {
                    assert_eq!(hits.iter().filter(|hit| hit.id == id).count(), expected / 4);
                }
                if round > 0 {
                    samples.push(elapsed);
                }
            }
            samples.sort_unstable();
            println!("term={term} p50_us={} p95_us={}", samples[9], samples[18]);
        }
    }

    /// 编号补查只回表读取命中项，两个编号指向同一行时也只返回一次。
    #[test]
    fn alias_lookup_uses_movie_ids() {
        let home = tempfile::tempdir().unwrap();
        let db = database(home.path().join("library.db")).unwrap();
        for number in 1..=40 {
            let item = serde_json::json!({
                "feature": {"movieIds": {"imdb": format!("tt{number}"), "tmdb": number}}
            });
            db.execute(
                "INSERT INTO discovered VALUES ('online','',?1,'',?2)",
                params![number, item.to_string()],
            )
            .unwrap();
            let metadata = serde_json::json!({"item": item, "title": "Film"});
            db.execute(
                "INSERT INTO videos VALUES ('disk',?1,'',?2)",
                params![number, metadata.to_string()],
            )
            .unwrap();
        }
        let mut query = db.prepare(MOVIE_ALIASES).unwrap();
        let hits = query
            .query_map([r#"["tt12"]"#, "[12]"], |row| row.get::<_, String>(0))
            .unwrap()
            .collect::<rusqlite::Result<Vec<_>>>()
            .unwrap();
        assert_eq!(hits, ["online", "disk"]);
        assert_eq!(query.get_status(StatementStatus::FullscanStep), 0);
    }

    /// 独立清除两类缓存，不进入子目录，不动未识别文件。
    #[test]
    fn cache_categories_are_isolated() {
        let home = tempfile::tempdir().unwrap();
        let catalog = Catalog::open(home.path().into(), "test".into()).unwrap();
        let dir = catalog.subtitle_dir();
        assert_eq!(catalog.subtitle_cache_bytes(false).unwrap(), 0);
        fs::create_dir_all(dir.join("nested")).unwrap();
        for file in [
            "12-2.srt",
            "xunlei-42.ass",
            "open-2.srt",
            "remote-9.vtt",
            "nested/remote-9.srt",
            "user.srt",
            "open-42.zip",
            "remote-manual.srt",
        ] {
            fs::write(dir.join(file), b"test").unwrap();
        }
        let db = database(catalog.database_path()).unwrap();
        db.execute("INSERT INTO artwork_cache(source,media,wide,tag,image) VALUES ('a','film',0,'tag',x'010203')", []).unwrap();
        assert_eq!(catalog.subtitle_cache_bytes(false).unwrap(), 16);
        assert_eq!(catalog.artwork_cache_bytes(false).unwrap(), 3);
        assert_eq!(catalog.artwork_cache_bytes(true).unwrap(), 0);
        assert_eq!(catalog.artwork_cache_bytes(false).unwrap(), 0);
        assert_eq!(catalog.subtitle_cache_bytes(false).unwrap(), 16);
        assert_eq!(catalog.subtitle_cache_bytes(true).unwrap(), 0);
        assert_eq!(catalog.subtitle_cache_bytes(false).unwrap(), 0);
        for file in [
            "nested/remote-9.srt",
            "user.srt",
            "open-42.zip",
            "remote-manual.srt",
        ] {
            assert_eq!(fs::read(dir.join(file)).unwrap(), b"test");
        }
    }

    /// 两个不同编号通过服务器的双编号关联；纠错、撤销和移除只影响对应来源。
    #[test]
    fn local_movie_aliases() {
        let home = tempfile::tempdir().unwrap();
        let files = tempfile::tempdir().unwrap();
        let catalog = Catalog::open(home.path().into(), "test".into()).unwrap();
        for (id, kind) in [
            ("disk", Kind::Local),
            ("nas", Kind::Fn),
            ("cloud", Kind::Emby),
        ] {
            catalog
                .add(
                    Source {
                        id: id.into(),
                        name: id.into(),
                        kind,
                        endpoint: files.path().to_string_lossy().into_owned(),
                        account: String::new(),
                        secured: false,
                    },
                    String::new(),
                )
                .unwrap();
        }
        fs::write(files.path().join("copy.mkv"), []).unwrap();
        fs::write(
            files.path().join("copy.nfo"),
            "<movie><title>Harbour</title><originaltitle>海港</originaltitle><tmdbid>325</tmdbid></movie>",
        )
        .unwrap();
        catalog.scan("disk").unwrap();
        assert_eq!(catalog.search_titles("海港").unwrap().len(), 1);
        database(catalog.database_path())
            .unwrap()
            .execute(
                "INSERT INTO matches VALUES ('disk','false:0:harbour',?1)",
                [serde_json::json!({"result":{"title":"波止場","aliases":["Le Port"],"year":null,
                    "feature":Feature::default()},"language":"bangumi:zh-CN","checked":5}).to_string()],
            )
            .unwrap();
        assert_eq!(catalog.search_titles("波止場").unwrap().len(), 1);
        assert_eq!(catalog.search_titles("le port").unwrap().len(), 1);
        for (source, name, tmdb) in [("nas", "港口", Some(325)), ("cloud", "Porto", None)] {
            let movie = Item {
                key: "video:film".into(),
                name: name.into(),
                detail: "2026".into(),
                folder: false,
                feature: Some(Feature {
                    aliases: vec!["Hafen".into()],
                    movie_ids: Some(MovieIds {
                        imdb: Some("tt1234567".into()),
                        tmdb,
                    }),
                    ..Feature::default()
                }),
            };
            catalog
                .remember_directory(source, "folder:all", &[movie])
                .unwrap();
        }
        let library = catalog.movie_library().unwrap();
        assert_eq!(library.len(), 3);
        let cards = serde_json::to_value(library).unwrap();
        assert_eq!(cards[0]["item"]["name"], "Harbour");
        assert_eq!(cards[1]["item"]["feature"]["movieIds"]["tmdb"], 325);
        assert_eq!(catalog.search_titles("hafen").unwrap().len(), 3);
        for term in ["Harbour", "港口", "Porto"] {
            let matches = catalog.search_titles(term).unwrap();
            assert_eq!(matches.len(), 3);
            assert_eq!(matches[0].item.name, term);
        }
        catalog
            .correct_title("disk", "copy.mkv", Some("Other"), Some(2025))
            .unwrap();
        assert_eq!(catalog.search_titles("港口").unwrap().len(), 2);
        assert_eq!(catalog.search_titles("Other").unwrap().len(), 1);
        assert!(catalog.search_titles("波止場").unwrap().is_empty());
        assert!(catalog.search_titles("海港").unwrap().is_empty());
        catalog
            .correct_title("disk", "copy.mkv", None, None)
            .unwrap();
        assert_eq!(catalog.search_titles("港口").unwrap().len(), 3);
        catalog.remove("nas").unwrap();
        assert_eq!(catalog.movie_library().unwrap().len(), 2);
        assert_eq!(catalog.search_titles("Porto").unwrap().len(), 1);
        assert_eq!(catalog.search_titles("Harbour").unwrap().len(), 1);
        assert!(files.path().join("copy.mkv").is_file());
    }

    /// 同一目录混合精简和完整条目，快照与索引各自过滤字段，中文和转义字符不影响分界。
    #[test]
    fn directory_snapshot_fields() {
        let temp = tempfile::tempdir().unwrap();
        let catalog = Catalog::open(temp.path().into(), "test".into()).unwrap();
        catalog
            .add(
                Source {
                    id: "nas".into(),
                    name: "server".into(),
                    kind: Kind::Fn,
                    endpoint: String::new(),
                    account: String::new(),
                    secured: false,
                },
                String::new(),
            )
            .unwrap();
        let summary = Item {
            key: "video:first".into(),
            name: "海港 \"春\"".into(),
            folder: false,
            detail: String::new(),
            feature: Some(Feature {
                remote: Some(RemoteProgress {
                    position: 22,
                    duration: 45.0,
                    finished: false,
                    updated: None,
                    version: None,
                }),
                ..Feature::default()
            }),
        };
        let mut full = summary.clone();
        full.key = "video:second".into();
        full.name = "潮汐".into();
        let feature = full.feature.as_mut().unwrap();
        feature.overview = "详情".into();
        feature.genres = vec!["剧情".into(); 13];
        feature.credits.push(Credit {
            name: "演员".into(),
            role: String::new(),
            director: false,
            id: None,
            tag: None,
        });
        catalog
            .remember_directory("nas", "", &[summary, full])
            .unwrap();
        let snapshot = catalog.directory_snapshot("nas", "").unwrap().unwrap();
        assert_eq!(snapshot.len(), 2);
        for item in &snapshot {
            let feature = item.feature.as_ref().unwrap();
            assert!(feature.remote.is_none() && feature.credits.is_empty());
        }
        let detail = snapshot[1].feature.as_ref().unwrap();
        assert_eq!(detail.overview, "详情");
        assert_eq!(detail.genres.len(), 13);
        assert_eq!(catalog.search_titles("海港").unwrap()[0].item, snapshot[0]);
        let hits = catalog.search_titles("潮汐").unwrap();
        let compact = hits[0].item.feature.as_ref().unwrap();
        assert!(compact.remote.is_none() && compact.overview.is_empty());
        assert_eq!(compact.credits.len(), 1);
        assert_eq!(compact.genres.len(), 12);
    }

    /// 同名来源各自返回结果，刷新空目录和移除来源都不能留下旧条目。
    #[test]
    fn offline_directories() {
        let temp = tempfile::tempdir().unwrap();
        let catalog = Catalog::open(temp.path().into(), "test".into()).unwrap();
        let item = Item {
            key: "video:42".into(),
            name: "Tide 100%".into(),
            folder: false,
            detail: "".into(),
            feature: None,
        };
        for id in ["a", "b"] {
            catalog
                .add(
                    Source {
                        id: id.into(),
                        name: "server".into(),
                        kind: Kind::Fn,
                        endpoint: String::new(),
                        account: String::new(),
                        secured: false,
                    },
                    String::new(),
                )
                .unwrap();
            catalog
                .remember_directory(id, "folder:one", std::slice::from_ref(&item))
                .unwrap();
        }
        let mut films = Vec::new();
        for index in 0..60 {
            let mut film = item.clone();
            film.key = format!("video:{index}");
            film.name = format!("海风 \"{index}\" · 第一行\n第二行 🐚");
            films.push(film);
        }
        catalog
            .remember_directory("a", "folder:all", &films)
            .unwrap();
        catalog
            .remember_directory(
                "a",
                "season:1",
                &[Item {
                    key: "video:episode".into(),
                    ..item.clone()
                }],
            )
            .unwrap();
        let hits = catalog.movie_library().unwrap();
        assert_eq!(hits.len(), 61);
        let newest = hits
            .iter()
            .find(|hit| hit.id == "a" && hit.parent == "folder:all")
            .unwrap();
        let decoded = serde_json::from_str::<Item>(newest.item.get()).unwrap();
        assert_eq!(decoded, films[59]);
        catalog.remember_directory("a", "folder:all", &[]).unwrap();
        catalog.remember_directory("a", "season:1", &[]).unwrap();
        let image = [255, 216, 255, 0];
        catalog
            .remember_artwork("b", "42", false, "v1", &image)
            .unwrap();
        assert_eq!(
            catalog.cached_artwork("b", "42", false, "v1").unwrap(),
            Some(image.to_vec())
        );
        assert_eq!(catalog.cached_artwork("b", "42", true, "v1").unwrap(), None);
        assert_eq!(
            catalog.cached_artwork("b", "42", false, "v2").unwrap(),
            None
        );
        assert_eq!(
            catalog.cached_artwork("a", "42", false, "v1").unwrap(),
            None
        );
        assert_eq!(
            catalog.directory_snapshot("a", "folder:one").unwrap(),
            Some(vec![item.clone()])
        );
        assert!(
            catalog
                .directory_snapshot("a", "folder:two")
                .unwrap()
                .is_none()
        );
        assert_eq!(catalog.search_titles(" TIDE ").unwrap().len(), 2);
        assert!(catalog.search_titles("_").unwrap().is_empty());
        catalog.remember_directory("a", "folder:one", &[]).unwrap();
        assert_eq!(catalog.search_titles("100%").unwrap()[0].id, "b");
        assert_eq!(
            catalog.directory_snapshot("a", "folder:one").unwrap(),
            Some(Vec::new())
        );
        catalog.remove("b").unwrap();
        assert!(
            catalog
                .cached_artwork("b", "42", false, "v1")
                .unwrap()
                .is_none()
        );
        assert!(catalog.directory_snapshot("b", "folder:one").is_err());
        assert!(catalog.search_titles("Tide").unwrap().is_empty());
        assert!(
            catalog
                .remember_directory("b", "folder:one", &[item])
                .is_err()
        );
    }
}
