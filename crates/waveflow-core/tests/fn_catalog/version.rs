use super::*;

/// 重新解析并选中当前版本，避免把其他剪辑的档位算进切换。
#[cfg(windows)]
pub(super) async fn active_version(
    source: &Source,
    secret: &str,
    key: &str,
    preferred: &str,
) -> Result<waveflow_core::sources::Version> {
    let Target::Network(_, _, versions) = source.resolve(secret, key, Some(preferred)).await?
    else {
        return Err("stream".into());
    };
    versions
        .into_iter()
        .find(|entry| entry.active)
        .ok_or_else(|| "missing".into())
}
