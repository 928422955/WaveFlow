use crate::{
    Result,
    catalog::Catalog,
    sources::{Kind, local_media},
};
use percent_encoding::percent_decode_str;
use rusqlite::params;
use std::{
    collections::{HashMap, HashSet, VecDeque},
    path::{Path, PathBuf},
    time::Duration,
};
use walkdir::WalkDir;

mod scan;
use scan::*;
pub use scan::{Indexed, Listing, read_art};
pub(crate) use scan::{LIBRARY_CLASS, database, indexed_row};

impl Catalog {
    /// 只保存系统选择器返回的文件，路径不随片库刷新而重写。
    pub fn set_custom_art(
        &self,
        id: &str,
        key: &str,
        wide: bool,
        path: Option<&Path>,
    ) -> Result<()> {
        let path = path
            .map(|file| {
                selected_picture(file)?;
                file.to_str().ok_or_else(|| "invalid".to_owned())
            })
            .transpose()?;
        let sources = self.entries.read().map_err(|_| "storage")?;
        if !sources.iter().any(|source| source.id == id) || key.is_empty() {
            return Err("missing".into());
        }
        let db = database(self.database_path())?;
        match path {
            Some(file) => db.execute(
                "INSERT OR REPLACE INTO custom_artwork (source,media,wide,path)
                 VALUES (?1,?2,?3,?4)",
                params![id, key, wide, file],
            ),
            None => db.execute(
                "DELETE FROM custom_artwork WHERE source=?1 AND media=?2 AND wide=?3",
                params![id, key, wide],
            ),
        }
        .map_err(|_| "storage")?;
        Ok(())
    }

    /// 启动只取作品键，不遍历文件系统，也不向视图层返回图片路径。
    pub fn custom_art_keys(&self) -> Result<Vec<(String, String, bool)>> {
        let db = database(self.database_path())?;
        let mut query = db
            .prepare("SELECT source,media,wide FROM custom_artwork")
            .map_err(|_| "storage")?;
        query
            .query_map([], |row| Ok((row.get(0)?, row.get(1)?, row.get(2)?)))
            .map_err(|_| "storage")?
            .collect::<rusqlite::Result<Vec<_>>>()
            .map_err(|_| "storage".into())
    }

    /// 仅读取曾为指定作品选择的图片；文件移动后由界面回退原图。
    pub fn custom_art(&self, id: &str, key: &str, wide: bool) -> Result<Vec<u8>> {
        let db = database(self.database_path())?;
        let path: String = db
            .query_row(
                "SELECT path FROM custom_artwork WHERE source=?1 AND media=?2 AND wide=?3",
                params![id, key, wide],
                |row| row.get(0),
            )
            .map_err(|_| "missing")?;
        selected_picture(Path::new(&path))
    }

    /// 只允许已索引的文件在应用内修改识别词；传空选项撤销修正，不改名或重写 NFO。
    pub fn correct_title(
        &self,
        id: &str,
        path: &str,
        title: Option<&str>,
        year: Option<u16>,
    ) -> Result<()> {
        let db = database(self.database_path())?;
        let Some(title) = title.map(str::trim) else {
            db.execute(
                "DELETE FROM corrections WHERE source=?1 AND path=?2",
                params![id, path],
            )
            .map_err(|_| "storage")?;
            return Ok(());
        };
        if title.is_empty()
            || title.len() > 360
            || title.chars().any(char::is_control)
            || year.is_some_and(|value| !(1800..=2199).contains(&value))
        {
            return Err("invalid".into());
        }
        let changed = db
            .execute(
                "INSERT OR REPLACE INTO corrections(source,path,title,year)
             SELECT source,path,?3,?4 FROM videos WHERE source=?1 AND path=?2",
                params![id, path, title, year],
            )
            .map_err(|_| "storage")?;
        if changed == 0 {
            return Err("missing".into());
        }
        Ok(())
    }

    /// 纯本地查询上次完整索引，不尝试连接离线共享。
    pub fn cached(&self, id: &str) -> Result<Vec<Indexed>> {
        let mut entries = self.raw_entries(id)?;
        crate::metadata::enrich(self, id, &mut entries)?;
        Ok(entries)
    }

    /// 保留磁盘识别的原始结果，在线刮削只作为独立的补充层。
    pub(crate) fn raw_entries(&self, id: &str) -> Result<Vec<Indexed>> {
        let connection = database(self.database_path())?;
        let mut statement = connection
            .prepare("SELECT metadata,title,year FROM effective_videos WHERE source=?1")
            .map_err(|_| "storage")?;
        let rows = statement
            .query_map([id], indexed_row)
            .map_err(|_| "storage")?;
        rows.collect::<rusqlite::Result<Vec<_>>>()
            .map_err(|_| "storage".into())
    }

    /// 删除指定媒体源的派生索引，不对来源目录执行写入。
    pub(crate) fn clear_index(&self, id: &str) -> Result<()> {
        let mut connection = database(self.database_path())?;
        let tx = connection.transaction().map_err(|_| "storage")?;
        for sql in [
            "DELETE FROM videos WHERE source=?1",
            "DELETE FROM opening_audio WHERE source=?1",
            "DELETE FROM matches WHERE source=?1",
            "DELETE FROM public_metadata WHERE source=?1",
            "DELETE FROM corrections WHERE source=?1",
            "DELETE FROM shelf WHERE source=?1",
            "DELETE FROM discovered WHERE source=?1",
            "DELETE FROM pick_details WHERE source=?1",
            "DELETE FROM directory_snapshots WHERE source=?1",
            "DELETE FROM directory_heads WHERE source=?1",
            "DELETE FROM directory_order WHERE source=?1",
            "DELETE FROM artwork_cache WHERE source=?1",
            "DELETE FROM custom_artwork WHERE source=?1",
        ] {
            tx.execute(sql, [id]).map_err(|_| "storage")?;
        }
        tx.commit().map_err(|_| "storage")?;
        Ok(())
    }

    /// 一次读取已有签名；远端遍历不在请求等待期间占用数据库连接。
    fn signatures(&self, id: &str) -> Result<HashMap<String, String>> {
        let db = database(self.database_path())?;
        let mut find = db
            .prepare("SELECT path,stamp FROM videos WHERE source=?1")
            .map_err(|_| "storage")?;
        find.query_map([id], |row| {
            Ok((row.get::<_, String>(0)?, row.get::<_, String>(1)?))
        })
        .map_err(|_| "storage")?
        .collect::<rusqlite::Result<HashMap<_, _>>>()
        .map_err(|_| "storage".into())
    }

    /// 经用户选择后才按层读取 WebDAV 目录，不请求影片本体或同目录的其他文档。
    pub async fn scan_dav(
        &self,
        id: &str,
        active: impl Fn() -> bool,
        progress: impl Fn(usize, usize) -> bool,
    ) -> Result<Listing> {
        const MAX_DIRS: usize = 1000;
        const MAX_VIDEOS: usize = 50000;
        const MAX_DEPTH: usize = 20;
        let (source, secret) = self.get(id)?;
        if source.kind != Kind::Dav {
            return Err("invalid".into());
        }
        let mut previous = self.signatures(id)?;
        let mut pending = VecDeque::from([(String::new(), 0usize)]);
        let mut visited = HashSet::new();
        let mut videos = HashSet::new();
        let mut changed = Vec::new();
        let mut skipped = 0;
        let mut completed = 0;
        while let Some((parent, depth)) = pending.pop_front() {
            if depth > 0 {
                tokio::time::sleep(Duration::from_millis(50)).await;
            }
            if !active() {
                return Err("cancelled".into());
            }
            let items = match source.browse(&secret, &parent).await {
                Ok(items) => items,
                Err(reason) if depth == 0 || reason == "auth" || reason == "network" => {
                    return Err(reason);
                }
                Err(_) => {
                    skipped += 1;
                    continue;
                }
            };
            if !active() {
                return Err("cancelled".into());
            }
            for item in items {
                if item.folder {
                    if depth >= MAX_DEPTH || visited.len() + 1 >= MAX_DIRS {
                        skipped += 1;
                        continue;
                    }
                    if visited.insert(item.key.clone()) {
                        pending.push_back((item.key, depth + 1));
                    }
                    continue;
                }
                if !videos.insert(item.key.clone()) {
                    continue;
                }
                if videos.len() > MAX_VIDEOS {
                    return Err("tooLarge".into());
                }
                if previous.remove(&item.key).as_deref() == Some("dav:2") {
                    continue;
                }
                let path = percent_decode_str(&item.key).decode_utf8_lossy();
                let mut entry = identify(Path::new(path.as_ref()), Path::new(""));
                entry.item.key.clone_from(&item.key);
                changed.push((
                    item.key,
                    "dav:2".into(),
                    serde_json::to_string(&entry).map_err(|_| "storage")?,
                ));
            }
            completed += 1;
            if !progress(completed, videos.len()) {
                return Err("cancelled".into());
            }
        }
        if !active() {
            return Err("cancelled".into());
        }
        self.finish_scan(id, changed, previous, skipped, active)
    }

    /// 只读遍历已添加的文件源；遇到不可访问的子目录时保留旧索引，避免误删。
    pub fn scan(&self, id: &str) -> Result<Listing> {
        self.scan_while(id, || true)
    }

    /// 本地和已挂载共享目录可在遍历、解析或提交前取消，不发布部分索引。
    pub fn scan_while(&self, id: &str, active: impl Fn() -> bool) -> Result<Listing> {
        if !active() {
            return Err("cancelled".into());
        }
        let (source, _secret) = self.get(id)?;
        if source.kind != Kind::Local {
            return Err("invalid".into());
        }
        #[cfg(windows)]
        source.ensure_share(&_secret)?;
        let root = Path::new(&source.endpoint)
            .canonicalize()
            .map_err(|_| "missing")?;
        let mut skipped = 0;
        let mut changed = Vec::new();
        let mut extras = HashMap::new();
        let mut art_folders = HashSet::new();
        let mut videos = Vec::new();
        let mut per_folder = HashMap::new();
        let mut walk = WalkDir::new(&root)
            .follow_links(false)
            .max_open(8)
            .into_iter();
        while let Some(entry) = walk.next() {
            if !active() {
                return Err("cancelled".into());
            }
            let Ok(entry) = entry else {
                skipped += 1;
                continue;
            };
            if entry.file_type().is_dir()
                && entry.depth() > 0
                && let Some(file) = crate::disc::index(entry.path())
            {
                walk.skip_current_dir();
                let folder = entry.path().parent().ok_or("invalid")?;
                *per_folder.entry(folder.to_path_buf()).or_insert(0usize) += 1;
                videos.push((file.clone(), signature(&file)));
                continue;
            }
            if !entry.file_type().is_file() {
                continue;
            }
            let path = entry.path();
            if crate::disc::root(path).is_some() {
                continue;
            }
            if local_media(path) {
                let Ok(meta) = entry.metadata() else {
                    skipped += 1;
                    continue;
                };
                *per_folder
                    .entry(path.parent().unwrap_or(&root).to_path_buf())
                    .or_insert(0usize) += 1;
                videos.push((entry.into_path(), stamp_for(&meta)));
                continue;
            }
            let ext = path
                .extension()
                .unwrap_or_default()
                .to_string_lossy()
                .to_ascii_lowercase();
            if matches!(ext.as_str(), "nfo" | "jpg" | "jpeg" | "png" | "webp") {
                if ext != "nfo" {
                    art_folders.insert(path.parent().unwrap_or(&root).to_path_buf());
                }
                extras.insert(path.to_string_lossy().to_lowercase(), entry.into_path());
            }
        }
        let mut previous = self.signatures(id)?;
        let mut shows = HashMap::new();
        for (path, signature_video) in videos {
            if !active() {
                return Err("cancelled".into());
            }
            let relative = path.strip_prefix(&root).map_err(|_| "invalid")?;
            let key = relative.to_string_lossy().into_owned();
            let disc_path = crate::disc::root(&path).map(|folder| {
                let mut title = folder.file_name().unwrap_or_default().to_owned();
                title.push(".bdmv");
                folder.join(title)
            });
            let path = disc_path.as_ref().unwrap_or(&path);
            let parent = path.parent().unwrap_or(&root);
            let single = per_folder.get(parent) == Some(&1);
            let lookup = |entry: PathBuf| extras.get(&entry.to_string_lossy().to_lowercase());
            let sidecar = lookup(path.with_extension("nfo")).or_else(|| {
                if single {
                    lookup(parent.join("movie.nfo"))
                } else {
                    None
                }
            });
            let art = if art_folders.contains(parent) {
                artwork_paths(path, single, &extras)
            } else {
                [None, None]
            };
            let show = lookup(parent.join("tvshow.nfo")).or_else(|| {
                let folder = parent.file_name()?.to_string_lossy();
                if parent == root || !(SEASON.is_match(&folder) || SPECIAL_FOLDER.is_match(&folder))
                {
                    return None;
                }
                lookup(parent.parent()?.join("tvshow.nfo"))
            });
            let mut stamp = format!(
                "3:{}:{}:{:?}",
                signature_video,
                sidecar.map_or(String::new(), |file| format!("nfo5:{}", signature(file))),
                art
            );
            if let Some(show) = show {
                let (signature, _) = shows.entry(show).or_insert_with(|| {
                    (
                        signature(show),
                        nfo(show).and_then(|info| provider_ids(&info)),
                    )
                });
                stamp.push_str(&format!(":show:{signature}"));
            }
            let old = previous.remove(&key);
            if old.as_deref() != Some(&stamp) {
                let mut record = identify(
                    path.strip_prefix(&root).map_err(|_| "invalid")?,
                    sidecar.map_or(Path::new(""), PathBuf::as_path),
                );
                if disc_path.is_some() {
                    record.item.key = key.clone();
                    record.item.name = parent
                        .file_name()
                        .unwrap_or_else(|| "Blu-ray".as_ref())
                        .to_string_lossy()
                        .into_owned();
                }
                if (record.season.is_some() || record.episode.is_some())
                    && let Some((_, Some(ids))) = show.and_then(|path| shows.get(path))
                {
                    record.item.feature.get_or_insert_default().show_ids = Some(ids.clone());
                }
                if art.iter().any(Option::is_some) {
                    let feature = record.item.feature.get_or_insert_default();
                    feature.cover = art[0].is_some();
                    feature.backdrop = art[1].is_some();
                    feature.tags = art.map(|entry| entry.unwrap_or_default());
                }
                changed.push((
                    key.clone(),
                    stamp,
                    serde_json::to_string(&record).map_err(|_| "storage")?,
                ));
            }
        }
        self.finish_scan(id, changed, previous, skipped, active)
    }

    /// 本地目录和 WebDAV 共用原子更新规则；只有完整扫描才能删除缺失的条目。
    fn finish_scan(
        &self,
        id: &str,
        changed: Vec<(String, String, String)>,
        previous: HashMap<String, String>,
        skipped: usize,
        active: impl Fn() -> bool,
    ) -> Result<Listing> {
        if !active() {
            return Err("cancelled".into());
        }
        let mut db = database(self.database_path())?;
        let entries = self.entries.read().map_err(|_| "storage")?;
        if !entries.iter().any(|source| source.id == id) {
            return Err("missing".into());
        }
        let tx = db.transaction().map_err(|_| "storage")?;
        {
            let mut insert = tx
                .prepare("INSERT OR REPLACE INTO videos VALUES (?1,?2,?3,?4)")
                .map_err(|_| "storage")?;
            for (key, stamp, record) in &changed {
                if !active() {
                    return Err("cancelled".into());
                }
                insert
                    .execute(params![id, key, stamp, record])
                    .map_err(|_| "storage")?;
            }
        }
        if skipped == 0 && !previous.is_empty() {
            let mut delete = tx
                .prepare("DELETE FROM videos WHERE source=?1 AND path=?2")
                .map_err(|_| "storage")?;
            for key in previous.keys() {
                if !active() {
                    return Err("cancelled".into());
                }
                delete.execute(params![id, key]).map_err(|_| "storage")?;
            }
            tx.execute("DELETE FROM corrections WHERE source=?1 AND path NOT IN (SELECT path FROM videos WHERE source=?1)",[id])
                .map_err(|_|"storage")?;
            tx.execute("DELETE FROM discovered WHERE source=?1 AND media NOT IN (SELECT path FROM videos WHERE source=?1)",[id]).map_err(|_|"storage")?;
            tx.execute("DELETE FROM opening_audio WHERE source=?1 AND path NOT IN (SELECT path FROM videos WHERE source=?1)",[id]).map_err(|_|"storage")?;
        }
        if !active() {
            return Err("cancelled".into());
        }
        tx.commit().map_err(|_| "storage")?;
        drop(entries);
        Ok(Listing {
            entries: self.cached(id)?,
            skipped,
            updated: changed.len(),
        })
    }
}

#[cfg(test)]
mod tests;
