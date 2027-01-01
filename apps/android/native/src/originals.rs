use super::sources::{self, RemoteProgress};
use super::{LocalWatch, MediaError, Original, PlaybackChapter};

/// 只解析服务端给出的有效章节时间，不从简介或总时长猜片头。
pub(super) fn playback_chapters(body: &serde_json::Value) -> Vec<PlaybackChapter> {
    body["Chapters"]
        .as_array()
        .into_iter()
        .flatten()
        .take(256)
        .filter_map(|chapter| {
            let ticks = chapter["StartPositionTicks"].as_u64()?;
            let second = i32::try_from(ticks / 10_000_000).ok()?;
            let title = chapter["MarkerType"]
                .as_str()
                .filter(|kind| {
                    matches!(
                        *kind,
                        "IntroStart" | "IntroEnd" | "CreditsStart" | "CreditsEnd"
                    )
                })
                .or_else(|| chapter["Name"].as_str())
                .unwrap_or_default()
                .chars()
                .take(96)
                .collect();
            Some(PlaybackChapter { second, title })
        })
        .collect()
}

/// 版本与续播位置统一由同一份原片响应推导，不能跨版本套用进度。
pub(super) fn original_versions(body: &serde_json::Value) -> Result<Vec<Original>, MediaError> {
    let (progress, versions) = sources::originals(body)?;
    let chapters = playback_chapters(body);
    Ok(versions
        .into_iter()
        .map(|(entry, bytes)| {
            let remote = progress.as_ref();
            let baseline = remote.and_then(|value| snapshot(value, &entry.id));
            let resume_at = remote
                .filter(|value| baseline.is_some() && !value.finished)
                .and_then(|value| i32::try_from(value.position).ok())
                .unwrap_or_default();
            Original {
                id: entry.id,
                title: entry.title,
                baseline,
                resume_at,
                bytes,
                chapters: chapters.clone(),
            }
        })
        .collect())
}

/// 未知时长、版本不明或时间越界的记录不能作为离线写回基线。
pub(super) fn snapshot(remote: &RemoteProgress, version: &str) -> Option<String> {
    if remote.version.as_deref() != Some(version)
        || !remote.duration.is_finite()
        || remote.duration <= 0.0
        || remote.position as f64 > remote.duration + 1.0
    {
        return None;
    }
    Some(format!(
        "{}:{}:{}:{}:{}",
        version,
        remote.position,
        remote.duration,
        remote.finished,
        remote.updated.as_deref().unwrap_or_default()
    ))
}

/// 远端已变更时即使本机秒数更大也不覆盖；重看和主动回退允许小于基线。
pub(super) fn can_upload(local: &LocalWatch, remote: &RemoteProgress) -> bool {
    local.duration > 0
        && local.position > 0
        && local.position <= local.duration
        && local.finished == (local.position == local.duration)
        && (remote.duration - f64::from(local.duration)).abs() <= 2.0
        && snapshot(remote, &local.version).as_deref() == Some(local.baseline.as_str())
}

/// 服务端已经持有本机目标进度时只确认，不重复发送播放事件。
pub(super) fn acknowledged(local: &LocalWatch, remote: &RemoteProgress) -> Option<String> {
    if remote.finished != local.finished
        || (!local.finished && remote.position != u64::try_from(local.position).ok()?)
        || (remote.duration - f64::from(local.duration)).abs() > 2.0
    {
        return None;
    }
    snapshot(remote, &local.version)
}
