use crate::{Result, sources::Source};
use std::{fs, path::PathBuf, sync::RwLock};
use tempfile::NamedTempFile;

pub struct Catalog {
    file: PathBuf,
    service: String,
    pub(crate) entries: RwLock<Vec<Source>>,
}

impl Catalog {
    /// 分开日常与自动化的来源清单，原子落盘失败时保留旧版本。
    pub fn open(dir: PathBuf, service: String) -> Result<Self> {
        fs::create_dir_all(&dir).map_err(|_| "storage")?;
        let file = dir.join("sources.json");
        let entries = match fs::read(&file) {
            Ok(data) => serde_json::from_slice(&data).map_err(|_| "storage")?,
            Err(error) if error.kind() == std::io::ErrorKind::NotFound => vec![],
            Err(_) => return Err("storage".into()),
        };
        Ok(Self {
            file,
            service,
            entries: RwLock::new(entries),
        })
    }

    /// 配置只存来源和非敏感元数据，按同目录临时文件替换。
    fn save(&self, entries: &[Source]) -> Result<()> {
        let mut temp =
            NamedTempFile::new_in(self.file.parent().ok_or("storage")?).map_err(|_| "storage")?;
        serde_json::to_writer_pretty(&mut temp, entries).map_err(|_| "storage")?;
        temp.persist(&self.file).map_err(|_| "storage")?;
        Ok(())
    }

    /// 每个来源独立使用 Windows 凭据条目，重名也不互相覆盖。
    pub(crate) fn credential(&self, id: &str) -> Result<keyring::Entry> {
        keyring::Entry::new(&self.service, id).map_err(|_| "credentials".into())
    }

    /// 返回当前用户的字幕缓存路径，测试配置使用单独目录。
    pub(crate) fn subtitle_dir(&self) -> PathBuf {
        self.file.with_file_name("subtitles")
    }

    /// 将索引与来源清单放在同一配置域，避免测试影响日常片库。
    pub(crate) fn database_path(&self) -> PathBuf {
        self.file.with_file_name("library.sqlite")
    }

    /// 为加载和浏览提供快照，文件及网络操作不持有列表锁。
    pub fn list(&self) -> Result<Vec<Source>> {
        Ok(self.entries.read().map_err(|_| "storage")?.clone())
    }

    /// 只有实际请求资源时才取出对应来源的凭据。
    pub fn get(&self, id: &str) -> Result<(Source, String)> {
        let source = self
            .entries
            .read()
            .map_err(|_| "storage")?
            .iter()
            .find(|source| source.id == id)
            .cloned()
            .ok_or("missing")?;
        let secret = match source.secured {
            true => self
                .credential(id)?
                .get_password()
                .map_err(|_| "credentials")?,
            false => String::new(),
        };
        Ok((source, secret))
    }

    /// 先写凭据再提交配置，配置写入失败时清理本次新增的凭据。
    pub fn add(&self, source: Source, secret: String) -> Result<Source> {
        let mut entries = self.entries.write().map_err(|_| "storage")?;
        if source.secured {
            self.credential(&source.id)?
                .set_password(&secret)
                .map_err(|_| "credentials")?;
        }
        entries.push(source.clone());
        if let Err(error) = self.save(&entries) {
            entries.pop();
            if source.secured {
                let _ = self.credential(&source.id)?.delete_credential();
            }
            return Err(error);
        }
        Ok(source)
    }

    /// 仅允许原账号更新飞牛授权；验证失败或来源已删除时不改写凭据和进度。
    pub async fn reconnect(&self, id: &str, username: &str, password: &str) -> Result<()> {
        let source = self
            .list()?
            .into_iter()
            .find(|source| source.id == id)
            .ok_or("missing")?;
        let (account, secret) = source.sign_in(username, password).await?;
        if account != source.account {
            return Err("differentAccount".into());
        }
        source.browse(&secret, "").await?;
        let entries = self.entries.read().map_err(|_| "storage")?;
        if !entries.iter().any(|entry| {
            entry.id == id && entry.account == account && entry.endpoint == source.endpoint
        }) {
            return Err("missing".into());
        }
        self.credential(id)?
            .set_password(&secret)
            .map_err(|_| "credentials".into())
    }

    /// 移除配置及凭据，不触碰本地或远端的影视文件。
    pub fn remove(&self, id: &str) -> Result<()> {
        let mut entries = self.entries.write().map_err(|_| "storage")?;
        let source = entries
            .iter()
            .find(|entry| entry.id == id)
            .ok_or("missing")?;
        if matches!(
            source.kind,
            crate::sources::Kind::Local | crate::sources::Kind::Dav
        ) {
            self.configure_metadata(id, "")?;
        }
        self.clear_index(id)?;
        if source.kind == crate::sources::Kind::Dlna {
            crate::sources::dlna::forget(id);
        }
        if source.secured {
            match self.credential(id)?.delete_credential() {
                Ok(()) | Err(keyring::Error::NoEntry) => {}
                Err(_) => return Err("credentials".into()),
            }
        }
        let kept: Vec<_> = entries
            .iter()
            .filter(|entry| entry.id != id)
            .cloned()
            .collect();
        self.save(&kept)?;
        *entries = kept;
        Ok(())
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::sources::Kind;

    /// 验证同名目录重启后独立存在，移除其一不影响另一个。
    #[test]
    fn independent_sources() {
        let dir = tempfile::tempdir().unwrap();
        let store = Catalog::open(dir.path().into(), "test".into()).unwrap();
        for id in ["one", "two"] {
            store
                .add(
                    Source {
                        id: id.into(),
                        name: "NAS".into(),
                        kind: Kind::Local,
                        endpoint: "root".into(),
                        account: String::new(),
                        secured: false,
                    },
                    String::new(),
                )
                .unwrap();
        }
        let reopened = Catalog::open(dir.path().into(), "test".into()).unwrap();
        assert_eq!(reopened.list().unwrap().len(), 2);
        reopened.remove("one").unwrap();
        assert!(reopened.get("one").is_err());
        assert_eq!(reopened.get("two").unwrap().0.name, "NAS");
    }
}
