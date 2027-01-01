use super::sources::{self, Kind, Source, Version};
use super::{Caption, MediaError};
use url::Url;

/// 指定文件版本必须仍存在且确实被选中，不能接受在线播放的首版本回退。
pub(super) fn ensure_version(versions: &[Version], requested: &str) -> Result<(), MediaError> {
    if requested.is_empty()
        || !versions
            .iter()
            .any(|item| item.active && item.id == requested)
    {
        return Err(MediaError::Missing);
    }
    Ok(())
}

/// 授权头只能发往原服务的协议、主机、端口及根目录。
pub(super) fn check_destination(endpoint: &str, target: &Url) -> Result<(), MediaError> {
    let base = Url::parse(endpoint).map_err(|_| MediaError::Invalid)?;
    if base.origin() != target.origin()
        || !target.username().is_empty()
        || target.password().is_some()
        || !base.path().ends_with('/')
        || !target.path().starts_with(base.path())
    {
        return Err(MediaError::Invalid);
    }
    Ok(())
}

/// DLNA 资源由设备描述给出同源链接，可位于任意路径，但仍禁止跨主机、端口或携带账号。
fn check_dlna_destination(endpoint: &str, target: &Url) -> Result<(), MediaError> {
    let base = Url::parse(endpoint).map_err(|_| MediaError::Invalid)?;
    if base.origin() != target.origin()
        || !target.username().is_empty()
        || target.password().is_some()
        || target.fragment().is_some()
    {
        return Err(MediaError::Invalid);
    }
    Ok(())
}

/// 按来源协议选择授权边界：HTTP 只允许原地址，DLNA 允许同源资源，其余沿用服务根目录。
pub(super) fn check_source_destination(source: &Source, target: &Url) -> Result<(), MediaError> {
    if source.kind == Kind::Http {
        if target.as_str() != source.endpoint {
            return Err(MediaError::Invalid);
        }
        return Ok(());
    }
    if source.kind == Kind::Dlna {
        return check_dlna_destination(&source.endpoint, target);
    }
    check_destination(&source.endpoint, target)
}

/// 字幕候选地址与播放入口使用相同的来源边界。
pub(super) fn caption_requests(
    source: &Source,
    sidecars: Vec<sources::Sidecar>,
) -> Result<Vec<Caption>, MediaError> {
    let mut captions = Vec::new();
    for sidecar in sidecars {
        let mut candidates = Vec::new();
        for url in sources::subtitle_urls(&sidecar) {
            check_source_destination(source, url)?;
            candidates.push(url.to_string());
        }
        captions.push(Caption {
            title: sidecar.title,
            language: sidecar.lang,
            candidates,
        });
    }
    Ok(captions)
}
