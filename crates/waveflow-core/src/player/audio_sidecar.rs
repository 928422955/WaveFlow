use super::*;
use std::collections::BTreeMap;

#[derive(Default)]
pub(super) struct AudioFiles {
    files: BTreeMap<i32, (PathBuf, f64)>,
    original: Option<i32>,
    selected: Option<i32>,
}

impl AudioFiles {
    pub(super) fn delay(&self, default: f64) -> f64 {
        self.selected
            .and_then(|id| self.files.get(&id))
            .map_or(default, |entry| entry.1)
    }

    pub(super) fn set_delay(&mut self, value: f64) -> bool {
        if let Some((_, delay)) = self.selected.and_then(|id| self.files.get_mut(&id)) {
            *delay = value;
            return true;
        }
        false
    }
}

impl Player {
    pub fn attach_audio(&mut self, path: &Path) -> Result<i32> {
        self.mount_audio(path, true, 0.)
    }

    pub fn mount_audio(&mut self, path: &Path, select: bool, delay: f64) -> Result<i32> {
        if !(-10.0..=10.0).contains(&delay) {
            return Err("invalid".into());
        }
        let extension = path
            .extension()
            .and_then(|part| part.to_str())
            .unwrap_or_default()
            .to_ascii_lowercase();
        if self.loaded_at.is_none()
            || !crate::local_audio::local(path)
            || !matches!(extension.as_str(), "aac" | "m4a" | "ac3" | "dts" | "flac")
            || !path.is_file()
        {
            return Err("invalid".into());
        }
        if let Some((&id, _)) = self
            .sidecars
            .files
            .iter()
            .find(|(_, entry)| entry.0 == path)
        {
            if select {
                self.control(Control::Audio(id))?;
            }
            return Ok(id);
        }
        if self.sidecars.files.len() >= 8 {
            return Err("invalid".into());
        }
        let before = self.tracks();
        let name = path
            .file_name()
            .and_then(|part| part.to_str())
            .ok_or("invalid")?;
        let lang = match name.to_ascii_lowercase().rsplit('.').nth(1) {
            Some("zh" | "zho" | "chi" | "chs" | "cht" | "国语") => "zh",
            Some("en" | "eng") => "en",
            Some("ja" | "jpn") => "ja",
            Some("ko" | "kor") => "ko",
            _ => "",
        };
        let path_text = path.to_str().ok_or("invalid")?;
        self.run(&["audio-add", path_text, "auto", name, lang])?;
        self.tracks = None;
        let ids = self
            .tracks()
            .into_iter()
            .filter(|track| {
                track.kind == "audio"
                    && track.external
                    && !before
                        .iter()
                        .any(|known| known.kind == "audio" && known.id == track.id)
            })
            .map(|track| track.id)
            .collect::<Vec<_>>();
        if ids.len() != 1 {
            for id in ids {
                let _ = self.run(&["audio-remove", &id.to_string()]);
            }
            return Err("invalid".into());
        }
        let id = ids[0];
        if self.sidecars.selected.is_none() {
            self.sidecars.original = before
                .iter()
                .find(|track| track.kind == "audio" && track.selected)
                .map(|track| track.id);
        }
        self.sidecars.files.insert(id, (path.to_owned(), delay));
        if select && let Err(error) = self.control(Control::Audio(id)) {
            let _ = self.remove_audio(id);
            return Err(error);
        }
        Ok(id)
    }

    pub fn remove_audio(&mut self, id: i32) -> Result<()> {
        if !self.sidecars.files.contains_key(&id) {
            return Err("invalid".into());
        }
        if self.sidecars.selected == Some(id) {
            let fallback = self.sidecars.original.or_else(|| {
                self.tracks()
                    .into_iter()
                    .find(|track| track.kind == "audio" && !track.external)
                    .map(|track| track.id)
            });
            if let Some(original) = fallback {
                self.control(Control::Audio(original))?;
            } else {
                self.write(self.api.set, "aid", "no")?;
                self.sidecars.selected = None;
            }
        }
        self.run(&["audio-remove", &id.to_string()])?;
        self.sidecars.files.remove(&id);
        self.tracks = None;
        Ok(())
    }

    pub(super) fn select_audio(&mut self, id: i32) -> Result<()> {
        let old = self.read("aid");
        let external = self.sidecars.files.get(&id);
        if let Some((path, _)) = external
            && !path.is_file()
        {
            return Err("invalid".into());
        }
        let next = external.map(|_| id);
        if old == id.to_string() && self.sidecars.selected == next {
            return Ok(());
        }
        if self.route.profile.layout_dependent() {
            self.apply_effects(SoundProfile::Original, "")?;
        }
        let apply = || -> Result<()> {
            self.write(self.api.set, "aid", &id.to_string())?;
            let delay = self
                .sidecars
                .files
                .get(&id)
                .map_or(self.route.delay, |entry| entry.1);
            self.write(self.api.set, "audio-delay", &delay.to_string())
        };
        if let Err(error) = apply() {
            let _ = self.write(self.api.set, "aid", &old);
            let _ = self.refresh_mix();
            return Err(error);
        }
        if next.is_none() {
            self.sidecars.original = Some(id);
        }
        self.sidecars.selected = next;
        Ok(())
    }
}
