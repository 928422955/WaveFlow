use crate::*;
use serde::Serialize;
use std::fs;

const LIMIT: usize = 16;

#[tauri::command]
pub(crate) async fn live_picture(
    state: State<'_, Desktop>,
    generation: u64,
    sharpen: Option<u8>,
    ids: Option<Vec<String>>,
) -> Result<(u8, Vec<String>)> {
    let _serial = state.controls.lock().await;
    let files = if let Some(ids) = ids {
        let library = state.shaders.lock().map_err(|_| "storage")?;
        let paths = library
            .entries
            .iter()
            .filter(|entry| ids.contains(&entry.id))
            .map(|entry| library.path(entry))
            .collect::<Vec<_>>();
        if paths.len() != ids.len() || paths.iter().any(|path| !path.is_file()) {
            return Err("invalid".into());
        }
        Some(paths)
    } else {
        None
    };
    let mut session = state.session.lock().map_err(|_| "storage")?;
    if state.generation.load(Ordering::SeqCst) != generation {
        return Err("cancelled".into());
    }
    let player = session.player.as_mut().ok_or("playback")?;
    if let Some(paths) = files {
        player.preview_shaders(sharpen.ok_or("invalid")?, paths)?;
    }
    let (strength, paths) = player.live_shaders();
    Ok((
        strength,
        paths
            .iter()
            .filter_map(|path| path.file_stem()?.to_str().map(str::to_owned))
            .collect(),
    ))
}

#[derive(Clone, Serialize, Deserialize)]
pub(crate) struct Entry {
    pub name: String,
    enabled: bool,
    id: String,
}

pub(crate) struct Library {
    root: PathBuf,
    entries: Vec<Entry>,
}

fn read_shader(path: &Path) -> Result<String> {
    let kind = path
        .extension()
        .and_then(|ext| ext.to_str())
        .unwrap_or_default()
        .to_ascii_lowercase();
    if !matches!(kind.as_str(), "glsl" | "hook") || path.is_symlink() || !path.is_file() {
        return Err("invalid".into());
    }
    let mut text = String::new();
    fs::File::open(path)
        .map_err(|_| "storage")?
        .take(1048577)
        .read_to_string(&mut text)
        .map_err(|_| "invalid")?;
    if text.len() > 1048576
        || text.contains('\0')
        || !text.lines().any(|line| line.starts_with("//!HOOK "))
        || text.contains("#include")
    {
        return Err("invalid".into());
    }
    Ok(text)
}

impl Library {
    pub(crate) fn open(root: PathBuf) -> Self {
        let entries = fs::read(root.join("index.json"))
            .ok()
            .and_then(|data| serde_json::from_slice::<Vec<Entry>>(&data).ok())
            .unwrap_or_default();
        let mut seen = HashSet::new();
        let entries = entries
            .into_iter()
            .filter(|entry| {
                entry.id.len() == 16
                    && entry.id.bytes().all(|byte| byte.is_ascii_hexdigit())
                    && seen.insert(entry.id.clone())
                    && read_shader(&root.join(format!("{}.glsl", entry.id))).is_ok()
            })
            .take(LIMIT)
            .collect();
        Self { root, entries }
    }

    pub(crate) fn list(&self) -> Vec<Entry> {
        self.entries.clone()
    }

    fn path(&self, entry: &Entry) -> PathBuf {
        self.root.join(format!("{}.glsl", entry.id))
    }

    pub(crate) fn active(&self) -> Vec<PathBuf> {
        self.entries
            .iter()
            .filter(|entry| entry.enabled)
            .map(|entry| self.path(entry))
            .collect()
    }

    fn save(&mut self, entries: Vec<Entry>) -> Result<()> {
        let mut file = tempfile::NamedTempFile::new_in(&self.root).map_err(|_| "storage")?;
        serde_json::to_writer(&mut file, &entries).map_err(|_| "storage")?;
        file.persist(self.root.join("index.json"))
            .map_err(|_| "storage")?;
        self.entries = entries;
        Ok(())
    }

    pub(crate) fn disable(&mut self, files: &[PathBuf]) {
        let mut entries = self.list();
        let mut changed = false;
        for entry in &mut entries {
            if entry.enabled && files.contains(&self.path(entry)) {
                entry.enabled = false;
                changed = true;
            }
        }
        if changed {
            let _ = self.save(entries);
        }
    }

    pub(crate) fn import(&mut self, path: &Path) -> Result<()> {
        let mut paths = if path.is_dir() {
            fs::read_dir(path)
                .map_err(|_| "storage")?
                .take(256)
                .flatten()
                .map(|file| file.path())
                .collect::<Vec<_>>()
        } else {
            vec![path.to_owned()]
        };
        paths.sort();
        fs::create_dir_all(&self.root).map_err(|_| "storage")?;
        let mut entries = self.list();
        let mut valid = false;
        for path in paths {
            let Ok(source) = read_shader(&path) else {
                continue;
            };
            let mut hash = DefaultHasher::new();
            source.hash(&mut hash);
            let id = format!("{:016x}", hash.finish());
            if entries.iter().any(|entry| entry.id == id) {
                valid = true;
                continue;
            }
            if entries.len() >= LIMIT {
                break;
            }
            let name = path
                .file_name()
                .ok_or("invalid")?
                .to_string_lossy()
                .to_string();
            let entry = Entry {
                name,
                enabled: true,
                id,
            };
            let mut file = tempfile::NamedTempFile::new_in(&self.root).map_err(|_| "storage")?;
            std::io::Write::write_all(&mut file, source.as_bytes()).map_err(|_| "storage")?;
            file.persist(self.path(&entry)).map_err(|_| "storage")?;
            entries.push(entry);
            valid = true;
        }
        if !valid {
            return Err("invalid".into());
        }
        self.save(entries)
    }

    pub(crate) fn edit(&mut self, index: usize, action: &str) -> Result<()> {
        let mut entries = self.list();
        let count = entries.len();
        let entry = entries.get_mut(index).ok_or("invalid")?;
        match action {
            "toggle" => entry.enabled = !entry.enabled,
            "up" if index > 0 => entries.swap(index, index - 1),
            "down" if index + 1 < count => entries.swap(index, index + 1),
            "remove" => {
                let path = self.path(entry);
                entries.remove(index);
                self.save(entries)?;
                let _ = fs::remove_file(path);
                return Ok(());
            }
            _ => return Err("invalid".into()),
        }
        self.save(entries)
    }
}

#[tauri::command]
pub(crate) async fn shader_library(
    window: tauri::WebviewWindow,
    state: State<'_, Desktop>,
    action: String,
    id: Option<String>,
) -> Result<Vec<Entry>> {
    let picked = if matches!(action.as_str(), "file" | "folder") {
        let dialog = window.dialog().file().set_parent(&window);
        let picked = if action == "folder" {
            dialog.blocking_pick_folder()
        } else {
            dialog
                .add_filter("GLSL", &["glsl", "hook"])
                .blocking_pick_file()
        };
        picked
            .map(|file| file.into_path().map_err(|_| "invalid"))
            .transpose()?
    } else {
        None
    };
    let mut library = state.shaders.lock().map_err(|_| "storage")?;
    if let Some(path) = picked {
        library.import(&path)?;
    } else if !matches!(action.as_str(), "list" | "file" | "folder") {
        let index = library
            .entries
            .iter()
            .position(|entry| Some(&entry.id) == id.as_ref())
            .ok_or("invalid")?;
        library.edit(index, &action)?;
    }
    Ok(library.list())
}
