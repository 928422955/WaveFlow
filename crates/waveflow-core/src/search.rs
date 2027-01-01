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
mod picks;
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
mod tests;
