use crate::{
    Result,
    catalog::Catalog,
    library::{database, indexed_row},
    sources::Item,
};
use rusqlite::{Connection, OptionalExtension, params};
use serde::{Deserialize, Serialize};
use serde_json::value::RawValue;
use std::{
    borrow::Cow,
    collections::{HashMap, HashSet},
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
        let mut query = db.prepare_cached(
            "SELECT source,parent,item FROM discovered
             WHERE json_valid(item) AND json_extract(item,'$.feature.movieIds') IS NOT NULL AND
                (json_extract(item,'$.feature.movieIds.imdb') IN (SELECT value FROM json_each(?1)) OR
                 json_extract(item,'$.feature.movieIds.tmdb') IN (SELECT value FROM json_each(?2)))
             UNION ALL
             SELECT source,'',json_set(json_extract(metadata,'$.item'),'$.name',json_extract(metadata,'$.title'))
             FROM effective_videos WHERE title IS NULL AND json_valid(metadata)
                AND json_extract(metadata,'$.item.feature.movieIds') IS NOT NULL AND
                (json_extract(metadata,'$.item.feature.movieIds.imdb') IN (SELECT value FROM json_each(?1)) OR
                 json_extract(metadata,'$.item.feature.movieIds.tmdb') IN (SELECT value FROM json_each(?2)))",
        ).map_err(|_| "storage")?;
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
        if data.len() <= 8 * 1024 * 1024 {
            tx.execute("INSERT OR REPLACE INTO directory_snapshots (source,parent,items) VALUES (?1,?2,?3)",params![id,parent,data.as_bytes()]).map_err(|_|"storage")?;
            tx.execute("DELETE FROM directory_snapshots WHERE rowid IN (SELECT rowid FROM directory_snapshots WHERE source=?1 AND parent<>'' ORDER BY rowid DESC LIMIT -1 OFFSET 24)",[id]).map_err(|_|"storage")?;
        } else {
            tx.execute(
                "DELETE FROM directory_snapshots WHERE source=?1 AND parent=?2",
                params![id, parent],
            )
            .map_err(|_| "storage")?;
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
                let mut json = Cow::Borrowed(&data[range]);
                if item.feature.as_ref().is_some_and(|feature| {
                    !feature.overview.is_empty()
                        || !feature.credits.is_empty()
                        || feature.genres.len() > 12
                }) {
                    let mut compact = item.clone();
                    if let Some(feature) = compact.feature.as_mut() {
                        feature.overview.clear();
                        feature.remote = None;
                        feature.genres.truncate(12);
                    }
                    json = Cow::Owned(serde_json::to_string(&compact).map_err(|_| "storage")?);
                }
                insert
                    .execute(params![
                        id,
                        parent,
                        item.key,
                        item.name.to_lowercase(),
                        json
                    ])
                    .map_err(|_| "storage")?;
            }
        }
        tx.commit().map_err(|_| "storage".into())
    }

    /// 统一首页只返回电影和整剧代表项；季、单集和播放队列仍从原始来源读取。
    pub fn movie_library(&self) -> Result<Vec<LibraryHit>> {
        let mut data = Vec::new();
        self.write_movie_library(&mut data)?;
        serde_json::from_slice(&data).map_err(|_| "storage".into())
    }

    /// 将统一片库直接追加为 JSON 数组。SQLite 校验并编码已发现的条目，本机索引由 serde 编码。
    pub fn write_movie_library(&self, data: &mut Vec<u8>) -> Result<()> {
        let db = database(self.database_path())?;
        let mut discovered = db
            .prepare(
                "SELECT media,json_object('id',source,'parent',parent,'item',json(item),'series',NULL)
                 FROM discovered WHERE source=?1
                 AND parent NOT LIKE 'season:%' AND (json_extract(item,'$.folder')=0 OR media LIKE 'series:%')
                 AND json_extract(item,'$.key')=media ORDER BY rowid DESC",
            )
            .map_err(|_| "storage")?;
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
            while let Some(row) = rows.next().map_err(|_| "storage")? {
                if !seen.insert(row.get(0).map_err(|_| "storage")?) {
                    continue;
                }
                if data.len() > start {
                    data.push(b',');
                }
                let value = row.get_ref(1).map_err(|_| "storage")?;
                data.extend_from_slice(value.as_bytes().map_err(|_| "storage")?);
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
                "SELECT metadata,title,year FROM effective_videos WHERE source=?1 AND
             (instr(lower(coalesce(title,json_extract(metadata,'$.title'))),?2)>0 OR instr(lower(path),?2)>0)
             ORDER BY lower(coalesce(title,json_extract(metadata,'$.title')))=?2 DESC, path LIMIT 40",
            )
            .map_err(|_| "storage")?;
        let mut discovered = db
            .prepare(
                "SELECT parent,item FROM discovered WHERE source=?1 AND instr(name,?2)>0
             ORDER BY name=?2 DESC, name LIMIT 40",
            )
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
    use std::fs;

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
            "<movie><title>Harbour</title><tmdbid>325</tmdbid></movie>",
        )
        .unwrap();
        catalog.scan("disk").unwrap();
        for (source, name, tmdb) in [("nas", "港口", Some(325)), ("cloud", "Porto", None)] {
            let movie = Item {
                key: "video:film".into(),
                name: name.into(),
                detail: "2026".into(),
                folder: false,
                feature: Some(Feature {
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
