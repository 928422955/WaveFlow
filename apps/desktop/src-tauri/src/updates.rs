use crate::Desktop;
use serde::Serialize;
use std::{
    fs,
    io::Write,
    path::{Path, PathBuf},
    time::Duration,
};
use tauri::{AppHandle, Manager, State};
use tauri_plugin_updater::{Error, Update, UpdaterExt};
use tempfile::NamedTempFile;
use tokio::sync::Mutex;
use waveflow_core::Result;

const PACKAGE: &str = "pending.bin";
const MANIFEST: &str = "pending.json";
const MAX_SIZE: u64 = 256 * 1024 * 1024;

#[derive(Default)]
pub struct Pending(Mutex<Option<Update>>);

#[derive(Serialize)]
pub struct Release {
    version: String,
    notes: String,
}

/// 只向界面提供纯文本版本摘要，不暴露下载地址、签名或本机路径。
fn summary(update: &Update) -> Release {
    Release {
        version: update.version.clone(),
        notes: update
            .body
            .as_deref()
            .unwrap_or_default()
            .chars()
            .take(4000)
            .collect(),
    }
}

/// 更新文件只放入该安装标识的缓存，不与媒体源或登录信息共用目录。
fn directory(app: &AppHandle) -> Result<PathBuf> {
    let dir = app
        .path()
        .app_cache_dir()
        .map_err(|_| "storage")?
        .join("updates");
    fs::create_dir_all(&dir).map_err(|_| "storage")?;
    Ok(dir)
}

/// 临时文件写完再替换，退出或断电留下的半包不能进入就绪状态。
fn publish(dir: &Path, name: &str, bytes: &[u8]) -> Result<()> {
    let mut file = NamedTempFile::new_in(dir).map_err(|_| "storage")?;
    file.write_all(bytes).map_err(|_| "storage")?;
    file.persist(dir.join(name)).map_err(|_| "storage")?;
    Ok(())
}

/// 恢复和安装均限制大小，拒绝链接和空文件。
fn read(dir: &Path, name: &str, limit: u64) -> Result<Vec<u8>> {
    let path = dir.join(name);
    let meta = path.symlink_metadata().map_err(|_| "storage")?;
    if !meta.is_file() || meta.len() == 0 || meta.len() > limit {
        return Err("storage".into());
    }
    fs::read(path).map_err(|_| "storage".into())
}

/// 安装后、清单过期或签名失败时只清理更新专用缓存。
fn discard(dir: &Path) {
    for name in [MANIFEST, PACKAGE] {
        let _ = fs::remove_file(dir.join(name));
    }
}

/// 将校验失败与传输失败分开，界面不展示来自公网的错误正文。
fn download_error(error: Error) -> String {
    match error {
        Error::Minisign(_)
        | Error::Base64(_)
        | Error::SignatureUtf8(_)
        | Error::SignedVersionMismatch { .. }
        | Error::MissingSignedVersion => "signature",
        _ => "download",
    }
    .into()
}

/// 从本机恢复已经确认过的新版；离线也能安装，但仍须重新验证版本和签名。
#[tauri::command]
pub async fn restore_update(
    app: AppHandle,
    pending: State<'_, Pending>,
) -> Result<Option<Release>> {
    let mut guard = pending.0.lock().await;
    if let Some(update) = guard.as_ref() {
        return Ok(Some(summary(update)));
    }
    let dir = directory(&app)?;
    let update = read(&dir, MANIFEST, 256 * 1024)
        .ok()
        .and_then(|bytes| serde_json::from_slice(&bytes).ok())
        .and_then(|data| app.updater().ok()?.restore_update(data).ok().flatten());
    if let Some(update) = update
        && let Ok(bytes) = read(&dir, PACKAGE, MAX_SIZE)
        && update.verify(&bytes).is_ok()
    {
        let result = summary(&update);
        *guard = Some(update);
        return Ok(Some(result));
    }
    discard(&dir);
    Ok(None)
}

/// 只使用编译时配置的更新源；手动和定时检查共享同一次下载。
#[tauri::command]
pub async fn check_update(
    app: AppHandle,
    pending: State<'_, Pending>,
    progress: tauri::ipc::Channel<(u64, Option<u64>, bool)>,
) -> Result<Option<Release>> {
    let mut guard = pending.0.try_lock().map_err(|_| "busy")?;
    let updater = app
        .updater_builder()
        .timeout(Duration::from_secs(25))
        .build()
        .map_err(|_| "check")?;
    let Some(mut update) = updater.check().await.map_err(|_| "check")? else {
        if guard.is_some() {
            discard(&directory(&app)?);
            *guard = None;
        }
        return Ok(None);
    };
    if let Some(saved) = guard.as_ref()
        && saved.signature == update.signature
        && saved.version == update.version
    {
        return Ok(Some(summary(saved)));
    }
    update.timeout = Some(Duration::from_secs(600));
    let mut received = 0;
    let mut last_sent = None;
    let bytes = update
        .download(
            |chunk, total| {
                received += chunk as u64;
                let now = std::time::Instant::now();
                if last_sent
                    .is_none_or(|last| now.duration_since(last) >= Duration::from_millis(200))
                {
                    let _ = progress.send((received, total, false));
                    last_sent = Some(now);
                }
            },
            || {
                let _ = progress.send((0, None, true));
            },
        )
        .await
        .map_err(download_error)?;
    if bytes.is_empty() || bytes.len() as u64 > MAX_SIZE {
        return Err("download".into());
    }
    let dir = directory(&app)?;
    let metadata = serde_json::to_vec(&update.raw_json).map_err(|_| "check")?;
    publish(&dir, PACKAGE, &bytes)?;
    *guard = None;
    publish(&dir, MANIFEST, &metadata)?;
    let result = summary(&update);
    *guard = Some(update);
    Ok(Some(result))
}

/// 仅在用户点击且未播放时安装；Windows 安装器负责退出和重启，不重复启动进程。
#[tauri::command]
pub async fn install_update(
    app: AppHandle,
    state: State<'_, Desktop>,
    pending: State<'_, Pending>,
    version: String,
) -> Result<()> {
    let mut guard = pending.0.try_lock().map_err(|_| "busy")?;
    let update = guard
        .as_ref()
        .filter(|update| update.version == version)
        .ok_or("missing")?;
    let dir = directory(&app)?;
    let bytes = read(&dir, PACKAGE, MAX_SIZE);
    let Ok(bytes) = bytes else {
        *guard = None;
        discard(&dir);
        return Err("storage".into());
    };
    let mut session = state.session.lock().map_err(|_| "busy")?;
    if !session.media_key.is_empty() {
        return Err("busy".into());
    }
    session.player = None;
    state.reports.flush();
    if let Err(error) = update.install(&bytes) {
        if download_error(error) == "signature" {
            *guard = None;
            discard(&dir);
            return Err("signature".into());
        }
        return Err("install".into());
    }
    Ok(())
}
