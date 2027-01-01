use crate::*;
use serde::Serialize;
use std::fs;
use std::path::{Component, Prefix};
use std::sync::atomic::AtomicBool;
use tauri::{
    AppHandle, Emitter, PhysicalPosition, PhysicalSize, Window,
    menu::{Menu, MenuItem},
    tray::{MouseButton, MouseButtonState, TrayIconBuilder, TrayIconEvent},
};
use windows_sys::Win32::UI::Shell::{ASSOCSTR_PROGID, AssocQueryStringW};

#[derive(Deserialize, Serialize)]
pub(crate) struct Placement {
    pub monitor: String,
    pub x: f64,
    pub y: f64,
    pub width: f64,
    pub height: f64,
    pub maximized: bool,
}

#[derive(Clone, Copy)]
pub(crate) struct WorkArea {
    pub left: i32,
    pub top: i32,
    pub width: u32,
    pub height: u32,
    pub scale: f64,
}

pub(crate) fn fit(saved: &Placement, area: WorkArea) -> (i32, i32, u32, u32) {
    let width = ((saved.width * area.scale).round() as u32)
        .max((860. * area.scale) as u32)
        .min(area.width);
    let height = ((saved.height * area.scale).round() as u32)
        .max((580. * area.scale) as u32)
        .min(area.height);
    let left = area.left.saturating_add(
        ((saved.x * area.scale).round() as i32).clamp(0, area.width.saturating_sub(width) as i32),
    );
    let top = area.top.saturating_add(
        ((saved.y * area.scale).round() as i32).clamp(0, area.height.saturating_sub(height) as i32),
    );
    (left, top, width, height)
}

pub(crate) fn launch_media(paths: impl IntoIterator<Item = PathBuf>) -> Vec<String> {
    let mut seen = HashSet::new();
    paths
        .into_iter()
        .take(128)
        .filter(|path| {
            let Some(Component::Prefix(prefix)) = path.components().next() else {
                return false;
            };
            path.is_absolute() && matches!(prefix.kind(), Prefix::Disk(_) | Prefix::VerbatimDisk(_))
        })
        .filter_map(|path| {
            if path.is_file() && (media(&path) || disc::candidate(&path)) {
                path.into_os_string().into_string().ok()
            } else {
                disc::directory_entry(&path)?
                    .into_os_string()
                    .into_string()
                    .ok()
            }
        })
        .filter(|path| seen.insert(PathBuf::from(path.to_lowercase())))
        .collect()
}

pub(crate) struct Shell {
    pub root: PathBuf,
    window: Mutex<Option<Placement>>,
    tray: AtomicBool,
    quitting: AtomicBool,
}

fn isolated() -> bool {
    cfg!(debug_assertions) && std::env::var_os("WAVEFLOW_E2E").is_some()
}

#[cfg(debug_assertions)]
pub(crate) fn test_context(
    mut context: tauri::Context<tauri::Wry>,
) -> (tauri::Context<tauri::Wry>, bool) {
    if !isolated() {
        return (context, true);
    }
    let instance = std::env::var("WAVEFLOW_TEST_INSTANCE")
        .ok()
        .and_then(|id| id.parse::<u32>().ok());
    if let Some(id) = instance {
        context.config_mut().identifier = format!("dev.waveflow.instance-test.{id}");
    }
    (context, instance.is_some())
}

pub(crate) fn reveal(app: &AppHandle) {
    if !isolated()
        && let Some(window) = app.get_webview_window("main")
    {
        let _ = window.show();
        let _ = window.unminimize();
        let _ = window.set_focus();
    }
}

pub(crate) struct LaunchQueue(pub Mutex<Vec<String>>);

pub(crate) fn forward(app: &AppHandle, args: Vec<String>, cwd: String) {
    if let Some(state) = app.try_state::<LaunchQueue>() {
        let paths = launch_media(
            args.into_iter()
                .skip(1)
                .map(|arg| Path::new(&cwd).join(arg)),
        );
        if !paths.is_empty()
            && let Ok(mut queued) = state.0.lock()
        {
            for path in paths {
                if queued.len() < 128
                    && !queued.iter().any(|entry| entry.eq_ignore_ascii_case(&path))
                {
                    queued.push(path);
                }
            }
            drop(queued);
            let _ = app.emit_to("main", "desktop-open", ());
        }
    }
    reveal(app);
}

pub(crate) fn hide_on_close(enabled: bool, quitting: bool, available: bool) -> bool {
    enabled && !quitting && available
}

impl Shell {
    pub(crate) fn new(root: PathBuf) -> Self {
        let window = fs::read(root.join("window.json"))
            .ok()
            .and_then(|bytes| serde_json::from_slice(&bytes).ok());
        Self {
            root,
            window: Mutex::new(window),
            tray: AtomicBool::new(false),
            quitting: AtomicBool::new(false),
        }
    }

    pub(crate) fn restore(&self, window: &tauri::WebviewWindow) -> tauri::Result<()> {
        if isolated() {
            return Ok(());
        }
        let Ok(saved) = self.window.lock() else {
            return Ok(());
        };
        let Some(saved) = saved.as_ref() else {
            return Ok(());
        };
        let monitors = window.available_monitors()?;
        let monitor = monitors
            .iter()
            .find(|monitor| monitor.name().is_some_and(|name| name == &saved.monitor))
            .cloned()
            .or(window.primary_monitor()?);
        if let Some(monitor) = monitor {
            let rect = monitor.work_area();
            let (left, top, width, height) = fit(
                saved,
                WorkArea {
                    left: rect.position.x,
                    top: rect.position.y,
                    width: rect.size.width,
                    height: rect.size.height,
                    scale: monitor.scale_factor(),
                },
            );
            window.set_size(PhysicalSize::new(width, height))?;
            window.set_position(PhysicalPosition::new(left, top))?;
        }
        if saved.maximized {
            window.maximize()?;
        }
        Ok(())
    }

    pub(crate) fn sample(&self, window: &Window) {
        let Ok(mut saved) = self.window.lock() else {
            return;
        };
        if isolated()
            || window.is_fullscreen().unwrap_or(true)
            || window.is_minimized().unwrap_or(true)
        {
            return;
        }
        let maximized = window.is_maximized().unwrap_or(false);
        if maximized && let Some(saved) = saved.as_mut() {
            saved.maximized = true;
            return;
        }
        if let (Ok(Some(monitor)), Ok(position), Ok(size)) = (
            window.current_monitor(),
            window.outer_position(),
            window.inner_size(),
        ) {
            let rect = monitor.work_area();
            let scale = monitor.scale_factor();
            *saved = Some(Placement {
                monitor: monitor.name().cloned().unwrap_or_default(),
                x: (position.x - rect.position.x) as f64 / scale,
                y: (position.y - rect.position.y) as f64 / scale,
                width: size.width as f64 / scale,
                height: size.height as f64 / scale,
                maximized,
            });
        }
    }

    pub(crate) fn save(&self) {
        if isolated() {
            return;
        }
        if let Ok(saved) = self.window.lock()
            && let Some(saved) = saved.as_ref()
            && let Ok(mut file) = tempfile::NamedTempFile::new_in(&self.root)
            && serde_json::to_writer(&mut file, saved).is_ok()
        {
            let _ = file.persist(self.root.join("window.json"));
        }
    }

    pub(crate) fn hide(&self, window: &Window) -> bool {
        let tray = window.app_handle().tray_by_id("waveflow-tray").is_some();
        hide_on_close(
            self.tray.load(Ordering::Relaxed),
            self.quitting.load(Ordering::Relaxed),
            tray,
        ) && window.hide().is_ok()
    }
}

#[tauri::command]
pub(crate) fn desktop_tray(
    app: AppHandle,
    shell: State<'_, Shell>,
    enabled: bool,
    labels: [String; 3],
) -> Result<()> {
    if isolated() {
        return Ok(());
    }
    if let Some(icon) = app.remove_tray_by_id("waveflow-tray") {
        let _ = icon.set_visible(false);
    }
    shell.tray.store(false, Ordering::Relaxed);
    if !enabled {
        return Ok(());
    }
    let [show, toggle, exit] = labels;
    let build = || -> tauri::Result<()> {
        let show = MenuItem::with_id(&app, "show", show, true, None::<&str>)?;
        let toggle = MenuItem::with_id(&app, "toggle", toggle, true, None::<&str>)?;
        let exit = MenuItem::with_id(&app, "exit", exit, true, None::<&str>)?;
        let icon = app
            .default_window_icon()
            .cloned()
            .ok_or(tauri::Error::AssetNotFound("icon".into()))?;
        TrayIconBuilder::with_id("waveflow-tray")
            .icon(icon)
            .tooltip("WaveFlow")
            .menu(&Menu::with_items(&app, &[&show, &toggle, &exit])?)
            .show_menu_on_left_click(false)
            .on_tray_icon_event(|icon, event| {
                if matches!(
                    event,
                    TrayIconEvent::Click {
                        button: MouseButton::Left,
                        button_state: MouseButtonState::Up,
                        ..
                    }
                ) {
                    reveal(icon.app_handle());
                }
            })
            .build(&app)?;
        Ok(())
    };
    build().map_err(|_| "storage")?;
    shell.tray.store(true, Ordering::Relaxed);
    Ok(())
}

pub(crate) fn tray_action(app: &AppHandle, event: tauri::menu::MenuEvent) {
    match event.id().as_ref() {
        "show" => reveal(app),
        "toggle" => {
            let _ = app.emit_to("main", "desktop-toggle", ());
        }
        "exit" => {
            if let Some(window) = app.get_webview_window("main") {
                let shell = app.state::<Shell>();
                shell.quitting.store(true, Ordering::Relaxed);
                if window.close().is_err() {
                    shell.quitting.store(false, Ordering::Relaxed);
                    reveal(app);
                }
            }
        }
        _ => {}
    }
}

pub(crate) const EXTENSIONS: [&str; 16] = [
    "mkv", "mp4", "m4v", "mov", "avi", "webm", "ts", "m2ts", "mts", "mpg", "mpeg", "flv", "wmv",
    "iso", "bdmv", "mpls",
];

#[tauri::command]
pub(crate) async fn desktop_defaults() -> (usize, usize) {
    let count = EXTENSIONS
        .iter()
        .filter(|extension| {
            let query: Vec<_> = format!(".{extension}\0").encode_utf16().collect();
            let mut output = [0u16; 512];
            let mut length = output.len() as u32;
            let result = unsafe {
                AssocQueryStringW(
                    0,
                    ASSOCSTR_PROGID,
                    query.as_ptr(),
                    std::ptr::null(),
                    output.as_mut_ptr(),
                    &mut length,
                )
            };
            result == 0
                && length > 0
                && length as usize <= output.len()
                && String::from_utf16_lossy(&output[..length as usize - 1])
                    .eq_ignore_ascii_case("WaveFlow.Video")
        })
        .count();
    (count, EXTENSIONS.len())
}

#[tauri::command]
pub(crate) fn desktop_location(shell: State<'_, Shell>, target: String) -> Result<()> {
    let root = match target.as_str() {
        "config" => shell.root.clone(),
        "logs" => shell.root.join("logs"),
        "defaults" => {
            return std::process::Command::new("explorer.exe")
                .arg("ms-settings:defaultapps")
                .spawn()
                .map(|_| ())
                .map_err(|_| "storage".into());
        }
        _ => return Err("invalid".into()),
    };
    fs::create_dir_all(&root).map_err(|_| "storage")?;
    std::process::Command::new("explorer.exe")
        .arg(root)
        .spawn()
        .map(|_| ())
        .map_err(|_| "storage".into())
}
