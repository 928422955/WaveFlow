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

mod transfer;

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
    let root = if cfg!(debug_assertions) && std::env::var_os("WAVEFLOW_E2E").is_some() {
        std::env::temp_dir().join(format!("WaveFlow-test-{}", std::process::id()))
    } else {
        app.path().app_cache_dir().map_err(|_| {
            failure("cache", "path", None, 0, None);
            "storage"
        })?
    };
    let dir = root.join("updates");
    fs::create_dir_all(&dir).map_err(|error| storage("directory", error))?;
    Ok(dir)
}

/// 临时文件写完再替换，退出或断电留下的半包不能进入就绪状态。
fn publish(dir: &Path, name: &str, bytes: &[u8]) -> Result<()> {
    let mut file = NamedTempFile::new_in(dir).map_err(|error| storage("create", error))?;
    file.write_all(bytes)
        .map_err(|error| storage("write", error))?;
    file.persist(dir.join(name))
        .map_err(|error| storage("publish", error.error))?;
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

/// 内存里有待安装版本时仍要核对磁盘上的清单与文件，返回的内容必须再验签。
fn cached_package(dir: &Path, manifest: &serde_json::Value) -> Result<Vec<u8>> {
    let bytes = read(dir, MANIFEST, 256 * 1024)?;
    let stored: serde_json::Value = serde_json::from_slice(&bytes).map_err(|_| "storage")?;
    if &stored != manifest {
        return Err("storage".into());
    }
    read(dir, PACKAGE, MAX_SIZE)
}

/// 安装后、清单过期或签名失败时只清理更新专用缓存。
fn discard(dir: &Path) {
    for name in [MANIFEST, PACKAGE] {
        let _ = fs::remove_file(dir.join(name));
    }
}

/// 只记录固定阶段、分类和计数，绝不写入签名、跳转地址、响应正文和本机路径。
fn failure(
    stage: &'static str,
    reason: &'static str,
    status: Option<u16>,
    received: u64,
    total: Option<u64>,
) {
    log::warn!(target: "waveflow::updates", "update_failed stage={stage} reason={reason} http={} received={received} total={}", status.unwrap_or_default(), total.unwrap_or_default());
}

/// 文件系统错误只保留标准错误种类，不透传包含路径的系统消息。
fn storage(stage: &'static str, error: std::io::Error) -> String {
    log::warn!(target: "waveflow::updates", "update_failed stage={stage} io={:?}", error.kind());
    "storage".into()
}

/// 沿错误链区分代理、证书与连接中断，不记录底层异常文本。
fn network_reason(
    error: &(dyn std::error::Error + 'static),
    fallback: &'static str,
) -> &'static str {
    let mut cause = error.source();
    while let Some(inner) = cause {
        if let Some(io) = inner.downcast_ref::<std::io::Error>() {
            match io.kind() {
                std::io::ErrorKind::ConnectionReset => return "reset",
                std::io::ErrorKind::ConnectionAborted => return "aborted",
                std::io::ErrorKind::ConnectionRefused => return "refused",
                std::io::ErrorKind::UnexpectedEof => return "eof",
                std::io::ErrorKind::TimedOut => return "timeout",
                _ => {}
            }
        }
        let message = inner.to_string().to_ascii_lowercase();
        if message.contains("certificate") {
            return "certificate";
        }
        if message.contains("dns error") || message.contains("lookup address") {
            return "dns";
        }
        if message.contains("tunnel") || message.contains("proxy") {
            return "proxy";
        }
        if message.contains("tls") || message.contains("handshake") {
            return "tls";
        }
        cause = inner.source();
    }
    fallback
}

/// 插件会将非成功响应折叠成字符串；仅提取其固定前缀后的三位状态码。
fn category(error: &Error) -> (&'static str, Option<u16>) {
    match error {
        Error::Minisign(_)
        | Error::Base64(_)
        | Error::SignatureUtf8(_)
        | Error::SignedVersionMismatch { .. }
        | Error::MissingSignedVersion => ("signature", None),
        Error::Reqwest(error) => {
            let reason = match () {
                _ if error.is_timeout() => "timeout",
                _ if error.is_connect() => "connect",
                _ if error.is_redirect() => "redirect",
                _ if error.is_body() => "body",
                _ if error.is_decode() => "decode",
                _ if error.is_status() => "http",
                _ => "request",
            };
            (
                network_reason(error, reason),
                error.status().map(|status| status.as_u16()),
            )
        }
        Error::ReleaseNotFound => ("manifest", None),
        Error::TargetNotFound(_) | Error::TargetsNotFound(_) => ("platform", None),
        Error::Serialization(_) | Error::Semver(_) | Error::UrlParse(_) => ("format", None),
        Error::Io(_) => ("io", None),
        _ => ("updater", None),
    }
}

/// 手动与后台检查共用原生异常日志，避免界面再追加一条无原因的失败记录。
fn check_error(error: Error) -> String {
    let (reason, status) = category(&error);
    failure("check", reason, status, 0, None);
    "check".into()
}

/// 从本机恢复已经确认过的新版；离线也能安装，但仍须重新验证版本和签名。
#[tauri::command]
pub async fn restore_update(
    app: AppHandle,
    pending: State<'_, Pending>,
) -> Result<Option<Release>> {
    let mut guard = pending.0.lock().await;
    *guard = None;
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
    let builder = app.updater_builder().timeout(Duration::from_secs(25));
    let updater = builder.build().map_err(check_error)?;
    let checked = match updater.check().await {
        Err(error)
            if matches!(
                category(&error).0,
                "timeout"
                    | "connect"
                    | "dns"
                    | "proxy"
                    | "eof"
                    | "reset"
                    | "aborted"
                    | "refused"
                    | "body"
            ) =>
        {
            check_error(error);
            tokio::time::sleep(Duration::from_secs(1)).await;
            updater.check().await
        }
        result => result,
    };
    let Some(update) = checked.map_err(check_error)? else {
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
        let dir = directory(&app)?;
        if let Ok(bytes) = cached_package(&dir, &saved.raw_json)
            && update.verify(&bytes).is_ok()
        {
            return Ok(Some(summary(saved)));
        }
        failure("cache", "invalid", None, 0, None);
        *guard = None;
        discard(&dir);
    }
    let bytes = transfer::fetch(&update.download_url, |received, total| {
        let _ = progress.send((received, total, false));
    })
    .await?;
    let _ = progress.send((0, None, true));
    update.verify(&bytes).map_err(|error| {
        let (reason, status) = category(&error);
        failure("verify", reason, status, bytes.len() as u64, None);
        "signature"
    })?;
    let dir = directory(&app)?;
    let metadata = serde_json::to_vec(&update.raw_json).map_err(|_| {
        failure("cache", "manifest", None, 0, None);
        "check"
    })?;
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
        failure("install", "cache", None, 0, None);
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
        let (reason, status) = category(&error);
        failure("install", reason, status, bytes.len() as u64, None);
        if reason == "signature" {
            *guard = None;
            discard(&dir);
            return Err("signature".into());
        }
        return Err("install".into());
    }
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;

    /// 模拟写入中断、缓存损坏和手动清理，只触及隔离的临时目录。
    #[test]
    fn cached_pair_requires_matching_manifest_and_package() {
        let temp = tempfile::tempdir().unwrap();
        let dir = temp.path();
        let manifest = serde_json::json!({"version":"2.0.0"});
        let metadata = serde_json::to_vec(&manifest).unwrap();
        publish(dir, PACKAGE, b"fixture").unwrap();
        assert!(cached_package(dir, &manifest).is_err());
        publish(dir, MANIFEST, b"{").unwrap();
        assert!(cached_package(dir, &manifest).is_err());
        publish(dir, MANIFEST, &metadata).unwrap();
        assert_eq!(cached_package(dir, &manifest).unwrap(), b"fixture");
        assert!(cached_package(dir, &serde_json::json!({"version":"3.0.0"})).is_err());
        assert!(read(dir, PACKAGE, 6).is_err());
        publish(dir, PACKAGE, b"").unwrap();
        assert!(cached_package(dir, &manifest).is_err());
        fs::write(dir.join("unrelated"), b"keep").unwrap();
        discard(dir);
        assert!(!dir.join(PACKAGE).exists());
        assert!(!dir.join(MANIFEST).exists());
        assert!(dir.join("unrelated").exists());
    }
}
