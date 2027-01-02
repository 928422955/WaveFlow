use super::{Control, Desktop, Result, Session, Snapshot};
use serde::Deserialize;
use std::{
    hash::{DefaultHasher, Hash, Hasher},
    path::{Path, PathBuf},
    sync::atomic::Ordering,
    time::SystemTime,
};
use tauri::State;
use tempfile::NamedTempFile;
use waveflow_core::subtitles::{Shift, retime, transcript};

pub(crate) mod memory;

pub(super) struct Calibration {
    active: i32,
    file: NamedTempFile,
    steps: Vec<Shift>,
    original: Option<Identity>,
    saved_key: Option<String>,
}

#[derive(PartialEq, Eq)]
enum Identity {
    File(PathBuf, u64, SystemTime),
    Sidecar(Vec<String>, u64),
}

/// 本地及缓存字幕需同时匹配完整路径、长度和修改时间；不可读时不沿用旧时间轴。
fn file_identity(path: &Path) -> Option<Identity> {
    let metadata = path.metadata().ok()?;
    Some(Identity::File(
        path.to_owned(),
        metadata.len(),
        metadata.modified().ok()?,
    ))
}

/// 服务端字幕每次下载的临时路径不同，只认同一资源及相同正文。
fn sidecar_identity(sidecar: &super::Sidecar, path: &Path) -> Option<Identity> {
    let urls: Vec<_> = sidecar
        .candidates()
        .iter()
        .map(ToString::to_string)
        .collect();
    if urls.is_empty() {
        return None;
    }
    let mut digest = DefaultHasher::new();
    std::fs::read(path).ok()?.hash(&mut digest);
    Some(Identity::Sidecar(urls, digest.finish()))
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
pub(super) enum Edit {
    Apply(Shift),
    Undo,
    Reset,
}

impl Session {
    /// 仅在同一剪辑切档时转交临时文件；旧内核的轨号不能复用。
    pub(super) fn take_timelines(&mut self) -> Vec<Calibration> {
        let mut pending = std::mem::take(&mut self.pending_timelines);
        pending.extend(self.calibrations.drain().map(|(_, current)| current));
        pending.retain(|entry| entry.original.is_some());
        pending
    }

    /// 原轨已按正常流程重新选中；副本挂载失败时仍保留可用原轨。
    pub(super) fn restore_timeline(
        &mut self,
        track: i32,
        title: &str,
        lang: &str,
        secondary: bool,
    ) {
        if self.pending_timelines.is_empty() {
            return;
        }
        let Some(identity) = self.subtitle_identity(track) else {
            return;
        };
        let Some(index) = self
            .pending_timelines
            .iter()
            .position(|entry| entry.original.as_ref() == Some(&identity))
        else {
            return;
        };
        let mut current = self.pending_timelines.swap_remove(index);
        let (Some(player), Some(path)) = (self.player.as_mut(), current.file.path().to_str())
        else {
            return;
        };
        let attached = if secondary {
            player.attach_secondary(path, title, lang)
        } else {
            player.attach_named(path, title, lang)
        };
        if let Ok(active) = attached {
            current.active = active;
            self.calibrations.insert(track, current);
        }
    }

    /// 按会话中的来源映射识别原始字幕，不通过片名、语言或展示标题猜测。
    fn subtitle_identity(&self, track: i32) -> Option<Identity> {
        if let Some((index, (_, file))) = self.files.iter().find(|(_, (id, _))| *id == track) {
            return sidecar_identity(self.sidecars.get(*index)?, file.path());
        }
        file_identity(&self.original_subtitle(track).ok()?)
    }

    /// 仅从当前会话查找原始文件；重算不使用已舍入的临时副本。
    fn original_subtitle(&self, track: i32) -> Result<PathBuf> {
        self.external
            .iter()
            .find(|(_, id)| **id == track)
            .map(|(path, _)| path.clone())
            .or_else(|| {
                self.files
                    .values()
                    .find(|(id, _)| *id == track)
                    .map(|(_, file)| file.path().to_owned())
            })
            .ok_or_else(|| "missing".into())
    }

    /// 对白跳转和高亮始终使用实际播放的时间轴。
    pub(super) fn dialogue_path(&self, track: i32) -> Result<PathBuf> {
        if let Some(current) = self.calibrations.get(&track) {
            return Ok(current.file.path().to_owned());
        }
        self.original_subtitle(track)
    }

    /// 原始轨号是界面与偏好的唯一标识，副本不作为第二条字幕出现在选单中。
    pub(super) fn project_subtitles(&self, status: &mut Snapshot) {
        for (&original, current) in &self.calibrations {
            let mut selected = false;
            status.tracks.retain(|entry| {
                if entry.kind == "sub" && entry.id == current.active {
                    selected = entry.selected;
                    return false;
                }
                true
            });
            if let Some(track) = status
                .tracks
                .iter_mut()
                .find(|entry| entry.kind == "sub" && entry.id == original)
            {
                track.calibrated = true;
                track.selected = selected;
            }
            if status.secondary_subtitle == current.active {
                status.secondary_subtitle = original;
            }
        }
    }

    /// 主副轨都映射到对应副本；卸载时一起释放原轨和临时文件。
    pub(super) fn control_track(&mut self, action: Control) -> Result<()> {
        let player = self.player.as_mut().ok_or("playback")?;
        let actual = |id| {
            self.calibrations
                .get(&id)
                .map_or(id, |current| current.active)
        };
        match action {
            Control::Subtitle(id) => player.control(Control::Subtitle(actual(id))),
            Control::SecondarySubtitle(id) => {
                player.control(Control::SecondarySubtitle(actual(id)))
            }
            Control::RemoveSubtitle(id) => {
                if let Some(current) = self.calibrations.get(&id) {
                    player.control(Control::RemoveSubtitle(current.active))?;
                    self.calibrations.remove(&id);
                }
                player.control(Control::RemoveSubtitle(id))
            }
            _ => player.control(action),
        }
    }

    /// 挂载成功再移除旧副本，保留可见性、第二字幕和原始轨道。
    fn install_timeline(
        &mut self,
        track: i32,
        steps: Vec<Shift>,
        file: Option<NamedTempFile>,
    ) -> Result<()> {
        let mut status = self.player.as_mut().ok_or("playback")?.snapshot();
        self.project_subtitles(&mut status);
        let primary = status
            .tracks
            .iter()
            .find(|entry| {
                entry.kind == "sub" && entry.external && entry.id == track && entry.selected
            })
            .ok_or("cancelled")?;
        let original = self.subtitle_identity(track);
        let player = self.player.as_mut().ok_or("playback")?;
        let next = if let Some(file) = file {
            let active = player.attach_named(
                file.path().to_str().ok_or("storage")?,
                &primary.title,
                &primary.lang,
            )?;
            Some(Calibration {
                active,
                file,
                steps,
                original,
                saved_key: self
                    .calibrations
                    .get(&track)
                    .and_then(|item| item.saved_key.clone()),
            })
        } else {
            player.control(Control::Subtitle(track))?;
            None
        };
        if let Some(previous) = self.calibrations.get(&track) {
            if let Err(error) = player.control(Control::RemoveSubtitle(previous.active)) {
                let _ = player.control(Control::Subtitle(previous.active));
                if let Some(current) = next {
                    let _ = player.control(Control::RemoveSubtitle(current.active));
                }
                return Err(error);
            }
            self.calibrations.remove(&track);
        }
        if let Some(current) = next {
            self.calibrations.insert(track, current);
        }
        if !status.sub_enabled {
            player.control(Control::SubEnabled(false))?;
        }
        Ok(())
    }
}

/// 后台重算并验证字幕；切片、切轨或后来的请求都能作废未完成的操作。
#[tauri::command]
pub(super) async fn subtitle_calibrate(
    state: State<'_, Desktop>,
    generation: u64,
    track: i32,
    language: String,
    edit: Edit,
) -> Result<bool> {
    let (source, steps, choice) = {
        let mut session = state.session.lock().map_err(|_| "storage")?;
        if generation != state.generation.load(Ordering::SeqCst) {
            return Err("cancelled".into());
        }
        let source = session.original_subtitle(track)?;
        let mut steps = session
            .calibrations
            .get(&track)
            .map(|current| current.steps.clone())
            .unwrap_or_default();
        match edit {
            Edit::Apply(step) => {
                if steps.is_empty()
                    && session.calibrations.len() + session.pending_timelines.len() >= 8
                {
                    return Err("tooLarge".into());
                }
                steps.push(step);
            }
            Edit::Undo => {
                steps.pop().ok_or("invalid")?;
            }
            Edit::Reset => steps.clear(),
        }
        let choice = session.subtitle_choice.begin(false)?;
        if steps.is_empty() {
            let saved = session
                .calibrations
                .get(&track)
                .and_then(|item| item.saved_key.clone());
            session.install_timeline(track, steps, None)?;
            if let Some(key) = saved {
                state
                    .timelines
                    .lock()
                    .map_err(|_| "storage")?
                    .update(&key, &[])?;
            }
            return Ok(false);
        }
        (source, steps, choice)
    };
    let (file, steps) = tauri::async_runtime::spawn_blocking(move || {
        let file = retime(&source, &language, &steps)?;
        transcript(file.path(), &language)?;
        Ok::<_, String>((file, steps))
    })
    .await
    .map_err(|_| "storage")??;
    let mut session = state.session.lock().map_err(|_| "storage")?;
    if generation != state.generation.load(Ordering::SeqCst)
        || !session.subtitle_choice.current(choice)
    {
        return Err("cancelled".into());
    }
    session.install_timeline(track, steps, Some(file))?;
    Ok(true)
}

#[cfg(test)]
mod tests {
    use super::*;

    /// 即使复用了同一个数字轨号，字幕替换和停止播放后也不能恢复旧校准。
    #[test]
    fn changed_file_and_stopped_session_are_isolated() {
        let source = NamedTempFile::new().unwrap();
        let mut session = Session::default();
        session.external.insert(source.path().to_owned(), 3);
        let copy = NamedTempFile::new().unwrap();
        let path = copy.path().to_owned();
        session.calibrations.insert(
            3,
            Calibration {
                active: 4,
                file: copy,
                steps: Vec::new(),
                original: file_identity(source.path()),
                saved_key: None,
            },
        );
        assert!(session.calibrations[&3].original == session.subtitle_identity(3));
        std::fs::write(source.path(), b"replacement").unwrap();
        assert!(session.calibrations[&3].original != session.subtitle_identity(3));
        session.pending_timelines = session.take_timelines();
        assert_eq!(session.pending_timelines.len(), 1);
        session.restore_timeline(3, "same.srt", "", false);
        assert_eq!(session.pending_timelines.len(), 1);
        session.stop().unwrap();
        assert!(!path.exists());
        assert!(session.pending_timelines.is_empty());
    }
}
