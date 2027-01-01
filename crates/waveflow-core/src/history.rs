use crate::{Result, catalog::Catalog, library::database};
use rusqlite::{OptionalExtension, params};
use serde::{Deserialize, Serialize};
use std::time::{SystemTime, UNIX_EPOCH};

#[derive(Clone, Serialize, Deserialize, Debug)]
#[serde(rename_all = "camelCase")]
pub struct SavedTitle {
    pub id: String,
    pub key: String,
    pub name: String,
    pub season: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub series_name: Option<String>,
    pub season_number: Option<u32>,
    pub episode: Option<u32>,
    pub art_key: Option<String>,
    pub tags: Option<[String; 2]>,
    pub version: Option<String>,
    pub position: u32,
    pub duration: f64,
    pub pinned: bool,
    #[serde(default)]
    pub finished: bool,
    #[serde(default)]
    pub updated_at: u64,
}

impl Catalog {
    /// 收藏以作品为单位，进度以原片版本为单位；来源删除和迟到写入互斥。
    pub fn save_title(&self, title: SavedTitle, remove: bool) -> Result<()> {
        let connection = database(self.database_path())?;
        let entries = self.entries.read().map_err(|_| "storage")?;
        if !entries.iter().any(|source| source.id == title.id) {
            return Err("missing".into());
        }
        if !title.pinned && !remove && title.finished && title.duration <= 0.0 {
            return Err("invalid".into());
        }
        Self::write_title(&connection, title, remove)
    }

    pub fn mark_watched(&self, titles: Vec<SavedTitle>) -> Result<()> {
        let mut connection = database(self.database_path())?;
        let entries = self.entries.read().map_err(|_| "storage")?;
        let tx = connection.transaction().map_err(|_| "storage")?;
        for mut title in titles {
            if title.pinned
                || !title.finished
                || !entries.iter().any(|source| source.id == title.id)
            {
                return Err("invalid".into());
            }
            let duration:Option<f64>=tx.query_row("SELECT json_extract(title,'$.duration') FROM shelf WHERE source=?1 AND media=?2 AND version=?3 AND pinned=0",params![title.id,title.key,title.version.as_deref().unwrap_or_default()],|row|row.get(0)).optional().map_err(|_|"storage")?;
            if let Some(known) = duration.filter(|value| *value > 0.) {
                title.duration = known;
            }
            Self::write_title(&tx, title, false)?;
        }
        tx.commit().map_err(|_| "storage".into())
    }

    /// 同一作品的所有文件在一次事务中收藏或取消；任何来源失效时整批回滚。
    pub fn save_favorites(&self, titles: Vec<SavedTitle>, remove: bool) -> Result<()> {
        let mut connection = database(self.database_path())?;
        let entries = self.entries.read().map_err(|_| "storage")?;
        let tx = connection.transaction().map_err(|_| "storage")?;
        for title in titles {
            if !title.pinned || !entries.iter().any(|source| source.id == title.id) {
                return Err("invalid".into());
            }
            Self::write_title(&tx, title, remove)?;
        }
        tx.commit().map_err(|_| "storage".into())
    }

    /// 统一校验收藏和断点数据；由调用方在持有来源读锁时写入。
    fn write_title(
        connection: &rusqlite::Connection,
        mut title: SavedTitle,
        remove: bool,
    ) -> Result<()> {
        if title.id.is_empty()
            || title.key.is_empty()
            || title.name.is_empty()
            || !title.duration.is_finite()
            || title.duration < 0.0
            || (!title.pinned
                && !title.finished
                && !remove
                && (title.position < 5 || f64::from(title.position) >= title.duration * 0.96))
        {
            return Err("invalid".into());
        }
        if title.pinned {
            title.finished = false;
            title.version = None;
            title.duration = 0.0;
        }
        if title.pinned || title.finished {
            title.position = 0;
        }
        title.updated_at = SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .unwrap_or_default()
            .as_secs();
        let data = serde_json::to_string(&title).map_err(|_| "storage")?;
        if data.len() > 32768 {
            return Err("tooLarge".into());
        }
        let version = title.version.as_deref().unwrap_or_default();
        if remove {
            connection
                .execute(
                    "DELETE FROM shelf WHERE source=?1 AND media=?2 AND version=?3 AND pinned=?4",
                    params![title.id, title.key, version, title.pinned],
                )
                .map_err(|_| "storage")?;
            return Ok(());
        }
        connection
            .execute(
                "INSERT OR REPLACE INTO shelf(source,media,version,pinned,position,title)
             VALUES (?1,?2,?3,?4,?5,?6)",
                params![
                    title.id,
                    title.key,
                    version,
                    title.pinned,
                    title.position,
                    data
                ],
            )
            .map_err(|_| "storage")?;
        Ok(())
    }

    /// 已看完和续播独立取最近一百条，避免片尾记录挤掉尚未看完的作品。
    pub fn personal_shelf(&self) -> Result<Vec<SavedTitle>> {
        let connection = database(self.database_path())?;
        let mut query = connection
            .prepare("SELECT title FROM shelf WHERE pinned=?1 AND (position=0)=?2 ORDER BY seq DESC LIMIT ?3")
            .map_err(|_| "storage")?;
        let mut result = Vec::new();
        for (pinned, zero, limit) in [(false, false, 100), (false, true, 100), (true, true, -1)] {
            let rows = query
                .query_map(params![pinned, zero, limit], |row| row.get::<_, String>(0))
                .map_err(|_| "storage")?;
            for row in rows {
                result.push(
                    serde_json::from_str(&row.map_err(|_| "storage")?).map_err(|_| "storage")?,
                );
            }
        }
        Ok(result)
    }

    /// 清除已添加来源的本机观看历史，保留收藏、媒体索引和服务器状态。
    pub fn clear_history(&self) -> Result<()> {
        database(self.database_path())?
            .execute("DELETE FROM shelf WHERE pinned=0", [])
            .map_err(|_| "storage")?;
        Ok(())
    }

    /// 同步时读取完播标记和修改时间，避免旧远端断点复活完播记录。
    pub fn saved_progress(
        &self,
        id: &str,
        key: &str,
        version: Option<&str>,
    ) -> Result<Option<SavedTitle>> {
        let data: Option<String> = database(self.database_path())?
            .query_row(
                "SELECT title FROM shelf WHERE source=?1 AND media=?2 AND version=?3 AND pinned=0",
                params![id, key, version.unwrap_or_default()],
                |row| row.get(0),
            )
            .optional()
            .map_err(|_| "storage")?;
        data.map(|text| serde_json::from_str(&text).map_err(|_| "storage".into()))
            .transpose()
    }

    /// 读取单个原片的断点，已看完时从头播放。
    pub fn position(&self, id: &str, key: &str, version: Option<&str>) -> Result<Option<u32>> {
        database(self.database_path())?.query_row(
            "SELECT position FROM shelf WHERE source=?1 AND media=?2 AND version=?3 AND pinned=0 AND position>0",
            params![id,key,version.unwrap_or_default()], |row| row.get(0),
        ).optional().map_err(|_| "storage".into())
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::sources::{Kind, Source};

    /// 版本和同名来源分开，移除后阻止过期写入复活；收藏不随片尾清除。
    #[test]
    fn versions_and_removal() {
        let dir = tempfile::tempdir().unwrap();
        let open = || Catalog::open(dir.path().into(), "isolated".into()).unwrap();
        let store = open();
        for id in ["one", "two"] {
            store
                .add(
                    Source {
                        id: id.into(),
                        name: "NAS".into(),
                        kind: Kind::Fn,
                        endpoint: String::new(),
                        account: String::new(),
                        secured: false,
                    },
                    String::new(),
                )
                .unwrap();
        }
        let mut item = SavedTitle {
            id: "one".into(),
            key: "video".into(),
            name: "Movie".into(),
            season: None,
            series_name: None,
            season_number: None,
            episode: None,
            art_key: None,
            tags: None,
            version: None,
            position: 12,
            duration: 100.0,
            pinned: false,
            finished: false,
            updated_at: 0,
        };
        store.save_title(item.clone(), false).unwrap();
        item.version = Some("B".into());
        item.position = 30;
        store.save_title(item.clone(), false).unwrap();
        assert_eq!(open().position("one", "video", None).unwrap(), Some(12));
        assert_eq!(store.position("one", "video", Some("B")).unwrap(), Some(30));
        item.pinned = true;
        store.save_title(item.clone(), false).unwrap();
        item.pinned = false;
        store.save_title(item.clone(), true).unwrap();
        assert_eq!(store.personal_shelf().unwrap().len(), 2);
        item.finished = true;
        store.save_title(item.clone(), false).unwrap();
        let shelf = open().personal_shelf().unwrap();
        assert_eq!(shelf.len(), 3);
        assert!(shelf[1].finished && shelf[1].updated_at > 0);
        assert_eq!(store.position("one", "video", Some("B")).unwrap(), None);
        assert_eq!(store.position("one", "video", None).unwrap(), Some(12));
        item.finished = false;
        store.save_title(item.clone(), false).unwrap();
        assert!(
            !store
                .personal_shelf()
                .unwrap()
                .iter()
                .any(|entry| entry.finished)
        );
        store.clear_history().unwrap();
        let retained = open().personal_shelf().unwrap();
        assert_eq!(retained.len(), 1);
        assert!(retained[0].pinned);
        item.id = "two".into();
        store.save_title(item.clone(), false).unwrap();
        let mut other = item.clone();
        other.pinned = true;
        assert!(
            store
                .save_favorites(vec![other.clone(), item.clone()], false)
                .is_err()
        );
        assert_eq!(open().personal_shelf().unwrap().len(), 2);
        let copies = vec![retained[0].clone(), other];
        store.save_favorites(copies.clone(), false).unwrap();
        assert_eq!(open().personal_shelf().unwrap().len(), 3);
        store.save_favorites(copies.clone(), true).unwrap();
        assert_eq!(store.position("two", "video", Some("B")).unwrap(), Some(30));
        assert_eq!(open().personal_shelf().unwrap().len(), 1);
        store.save_favorites(copies, false).unwrap();
        let mut complete = item.clone();
        complete.finished = true;
        complete.duration = 0.;
        let invalid = SavedTitle {
            id: "removed".into(),
            ..complete.clone()
        };
        assert!(store.mark_watched(vec![complete.clone(), invalid]).is_err());
        assert_eq!(store.position("two", "video", Some("B")).unwrap(), Some(30));
        store
            .mark_watched(vec![
                complete.clone(),
                SavedTitle {
                    key: "unknown".into(),
                    ..complete
                },
            ])
            .unwrap();
        let watched = store
            .saved_progress("two", "video", Some("B"))
            .unwrap()
            .unwrap();
        assert!(watched.finished);
        assert_eq!(watched.duration, 100.);
        assert_eq!(
            store
                .saved_progress("two", "unknown", Some("B"))
                .unwrap()
                .unwrap()
                .duration,
            0.
        );
        store.remove("two").unwrap();
        assert_eq!(open().personal_shelf().unwrap()[0].id, "one");
        assert!(store.save_title(item, false).is_err());
        store.remove("one").unwrap();
        assert!(store.personal_shelf().unwrap().is_empty());
    }
}
