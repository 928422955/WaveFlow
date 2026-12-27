use crate::{
    Result,
    catalog::Catalog,
    library::{database, indexed_row},
    sources::Item,
};
use rusqlite::{OptionalExtension, params};
use serde::Serialize;
use std::collections::HashSet;

#[derive(Serialize)]
pub struct Hit {
    id: String,
    parent: String,
    item: Item,
    series: Option<String>,
}

impl Catalog {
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
        if image.len() > 2 * 1024 * 1024 || tag.is_empty() {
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

    /// 只缓存浏览成功的这一层，失败的目录保留上次内容，绝不递归访问服务器。
    pub fn remember_directory(&self, id: &str, parent: &str, items: &[Item]) -> Result<()> {
        let mut db = database(self.database_path())?;
        let entries = self.entries.read().map_err(|_| "storage")?;
        if !entries.iter().any(|source| source.id == id) {
            return Err("missing".into());
        }
        let snapshot = items
            .iter()
            .map(|item| {
                let mut copy = item.clone();
                if let Some(feature) = copy.feature.as_mut() {
                    feature.remote = None;
                    feature.credits.clear();
                }
                copy
            })
            .collect::<Vec<_>>();
        let data = serde_json::to_vec(&snapshot).map_err(|_| "storage")?;
        let tx = db.transaction().map_err(|_| "storage")?;
        if data.len() <= 8 * 1024 * 1024 {
            tx.execute("INSERT OR REPLACE INTO directory_snapshots (source,parent,items) VALUES (?1,?2,?3)",params![id,parent,data]).map_err(|_|"storage")?;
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
            for item in items {
                if item.folder && !item.key.starts_with("series:") {
                    continue;
                }
                let mut compact = item.clone();
                if let Some(feature) = compact.feature.as_mut() {
                    feature.overview.clear();
                    feature.remote = None;
                    feature.genres.clear();
                }
                let json = serde_json::to_string(&compact).map_err(|_| "storage")?;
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
        }
        Ok(hits)
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::sources::{Kind, Source};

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
