use super::{
    Desktop, NamedTempFile, Ordering, PathBuf, Result, Session, Shift, State, retime, transcript,
};
use crate::subtitle_cmds::review_key;
use std::fs;
use std::hash::{DefaultHasher, Hash, Hasher};

#[cfg(test)]
mod tests;

type Rows = Vec<(String, Vec<Shift>)>;

pub(crate) struct Store {
    path: PathBuf,
    rows: Rows,
}

impl Store {
    pub(crate) fn open(path: PathBuf) -> Self {
        let rows = fs::metadata(&path)
            .ok()
            .filter(|meta| meta.len() <= 2 * 1024 * 1024)
            .and_then(|_| fs::read(&path).ok())
            .and_then(|data| serde_json::from_slice::<Rows>(&data).ok())
            .filter(|rows| rows.len() <= 256)
            .unwrap_or_default();
        Self { path, rows }
    }

    fn get(&self, key: &str) -> Option<Vec<Shift>> {
        self.rows
            .iter()
            .find(|row| row.0 == key)
            .map(|row| row.1.clone())
    }

    pub(super) fn update(&mut self, key: &str, steps: &[Shift]) -> Result<()> {
        let mut rows = self.rows.clone();
        rows.retain(|row| row.0 != key);
        if !steps.is_empty() {
            if rows.len() == 256 {
                rows.remove(0);
            }
            rows.push((key.to_owned(), steps.to_vec()));
        }
        let mut temp =
            NamedTempFile::new_in(self.path.parent().ok_or("storage")?).map_err(|_| "storage")?;
        serde_json::to_writer(&mut temp, &rows).map_err(|_| "storage")?;
        temp.persist(&self.path).map_err(|_| "storage")?;
        self.rows = rows;
        Ok(())
    }
}

struct Input {
    scope: u64,
    local: Option<PathBuf>,
    subtitle: PathBuf,
}

impl Input {
    fn new(session: &Session, subtitle: PathBuf) -> Option<Self> {
        let version = session
            .version
            .as_ref()
            .map(|entry| (&entry.id, entry.size));
        if session.media_key.is_empty()
            || (session.local_file.is_none()
                && (session.owner.as_deref().is_none_or(str::is_empty)
                    || version.is_none_or(|(id, _)| id.is_empty() || id == "file")))
        {
            return None;
        }
        let mut scope = DefaultHasher::new();
        (&session.owner, &session.media_key, version).hash(&mut scope);
        Some(Self {
            scope: scope.finish(),
            local: session.local_file.clone(),
            subtitle,
        })
    }

    fn key(&self) -> Option<String> {
        let mut digest = DefaultHasher::new();
        self.scope.hash(&mut digest);
        if let Some(path) = self.local.as_deref() {
            let sample = review_key(Some(path), 0);
            if !sample.starts_with("file:") {
                return None;
            }
            sample.hash(&mut digest);
            path.metadata().ok()?.modified().ok()?.hash(&mut digest);
        }
        let size = self.subtitle.metadata().ok()?.len();
        if !(1..=4 * 1024 * 1024).contains(&size) {
            return None;
        }
        fs::read(&self.subtitle).ok()?.hash(&mut digest);
        Some(format!("{:016x}", digest.finish()))
    }
}

#[tauri::command]
pub(crate) fn timeline_saved(
    state: State<'_, Desktop>,
    generation: u64,
    track: i32,
) -> Result<bool> {
    let session = state.session.lock().map_err(|_| "storage")?;
    if generation != state.generation.load(Ordering::SeqCst) {
        return Err("cancelled".into());
    }
    let Some(current) = session.calibrations.get(&track) else {
        return Ok(false);
    };
    let store = state.timelines.lock().map_err(|_| "storage")?;
    Ok(current
        .saved_key
        .as_deref()
        .and_then(|key| store.get(key))
        .as_ref()
        == Some(&current.steps))
}

#[tauri::command]
pub(crate) async fn subtitle_timeline(
    state: State<'_, Desktop>,
    generation: u64,
    track: i32,
    language: String,
    save: bool,
) -> Result<bool> {
    if !save
        && state
            .timelines
            .lock()
            .map_err(|_| "storage")?
            .rows
            .is_empty()
    {
        return Ok(false);
    }
    let (input, choice) = {
        let session = state.session.lock().map_err(|_| "storage")?;
        if generation != state.generation.load(Ordering::SeqCst)
            || session.calibrations.contains_key(&track) != save
            || (!save && session.calibrations.len() + session.pending_timelines.len() >= 8)
        {
            return Err("cancelled".into());
        }
        let input = Input::new(&session, session.original_subtitle(track)?).ok_or("missing")?;
        (input, session.subtitle_choice.revision())
    };
    let (input, key) = tauri::async_runtime::spawn_blocking(move || {
        let key = input.key();
        (input, key)
    })
    .await
    .map_err(|_| "storage")?;
    let key = key.ok_or("missing")?;
    let restored = if save {
        None
    } else {
        let steps = state.timelines.lock().map_err(|_| "storage")?.get(&key);
        let Some(steps) = steps else {
            return Ok(false);
        };
        let source = input.subtitle.clone();
        Some(
            tauri::async_runtime::spawn_blocking(move || {
                let file = retime(&source, &language, &steps)?;
                transcript(file.path(), &language)?;
                Ok::<_, String>((file, steps))
            })
            .await
            .map_err(|_| "storage")??,
        )
    };
    let mut session = state.session.lock().map_err(|_| "storage")?;
    if generation != state.generation.load(Ordering::SeqCst)
        || !session.subtitle_choice.current(choice)
        || session.original_subtitle(track)? != input.subtitle
    {
        return Err("cancelled".into());
    }
    if let Some((file, steps)) = restored {
        if session.calibrations.contains_key(&track) {
            return Ok(false);
        }
        session.install_timeline(track, steps, Some(file))?;
    } else {
        let current = session.calibrations.get(&track).ok_or("cancelled")?;
        if current.original.is_none() || current.original != session.subtitle_identity(track) {
            return Err("missing".into());
        }
        state
            .timelines
            .lock()
            .map_err(|_| "storage")?
            .update(&key, &current.steps)?;
    }
    session
        .calibrations
        .get_mut(&track)
        .ok_or("cancelled")?
        .saved_key = Some(key);
    Ok(true)
}
