use super::{Desktop, Result};
use tauri::{
    Emitter, Manager, PhysicalPosition, State, WebviewUrl, WebviewWindow, WebviewWindowBuilder,
};
use windows_sys::Win32::{
    Foundation::{HWND, RECT},
    UI::WindowsAndMessaging::{
        GetClientRect, GetParent, HWND_BOTTOM, SW_HIDE, SWP_NOACTIVATE, SWP_SHOWWINDOW, SetParent,
        SetWindowPos, ShowWindow,
    },
};

/// 只记住仍能完整操作的屏内位置；拔掉副屏后按主窗口所在工作区重新放置。
fn inside(origin: (i32, i32), area: (u32, u32), point: (i32, i32), size: (u32, u32)) -> bool {
    let left = point.0 - origin.0;
    let top = point.1 - origin.1;
    left >= 0 && top >= 0 && left as u32 + size.0 <= area.0 && top as u32 + size.1 <= area.1
}

/// 首次打开时贴近工作区右下角，保留逻辑边距；离屏回归不在用户桌面显示。
fn place(main: &WebviewWindow, pip: &WebviewWindow, reuse: bool) -> tauri::Result<()> {
    if cfg!(debug_assertions) && std::env::var_os("WAVEFLOW_E2E").is_some() {
        return pip.set_position(PhysicalPosition::new(-16000, -16000));
    }
    let size = pip.outer_size()?;
    let point = pip.outer_position()?;
    if reuse
        && main.available_monitors()?.iter().any(|monitor| {
            let area = monitor.work_area();
            inside(
                area.position.into(),
                area.size.into(),
                point.into(),
                size.into(),
            )
        })
    {
        return Ok(());
    }
    if let Some(monitor) = main.current_monitor()?.or(main.primary_monitor()?) {
        let area = monitor.work_area();
        let margin = (20.0 * monitor.scale_factor()).round() as u32;
        pip.set_position(PhysicalPosition::new(
            area.position.x + area.size.width.saturating_sub(size.width + margin) as i32,
            area.position.y + area.size.height.saturating_sub(size.height + margin) as i32,
        ))?;
    }
    Ok(())
}

/// 小窗尺寸独立于主窗口布局，缩放时只更新已交接的原生画面。
pub(super) fn fit(surface: HWND, parent: HWND) -> bool {
    let mut bounds = RECT::default();
    unsafe {
        GetParent(surface) == parent
            && GetClientRect(parent, &mut bounds) != 0
            && SetWindowPos(
                surface,
                HWND_BOTTOM,
                0,
                0,
                bounds.right.max(1),
                bounds.bottom.max(1),
                SWP_NOACTIVATE | SWP_SHOWWINDOW,
            ) != 0
    }
}

/// 只移动现有视频子窗口，不重新打开媒体，也不把媒体地址交给控制窗口。
#[tauri::command]
pub(super) async fn picture_in_picture(
    window: WebviewWindow,
    state: State<'_, Desktop>,
    enabled: bool,
) -> Result<()> {
    if window.label() != "main" {
        return Err("invalid".into());
    }
    let existing = window.get_webview_window("pip");
    let reuse = existing.is_some();
    let pip = match existing {
        Some(pip) => pip,
        None if !enabled => return Ok(()),
        None => WebviewWindowBuilder::new(
            window.app_handle(),
            "pip",
            WebviewUrl::App("index.html?pip".into()),
        )
        .title("WaveFlow")
        .inner_size(480.0, 270.0)
        .min_inner_size(288.0, 162.0)
        .visible(false)
        .focused(false)
        .always_on_top(true)
        .skip_taskbar(true)
        .decorations(false)
        .transparent(true)
        .no_redirection_bitmap(true)
        .background_color(tauri::window::Color(0, 0, 0, 0))
        .build()
        .map_err(|_| "surface")?,
    };
    let main = window.hwnd().map_err(|_| "surface")?.0 as usize;
    let target = pip.hwnd().map_err(|_| "surface")?.0 as usize;
    if enabled {
        place(&window, &pip, reuse).map_err(|_| "surface")?;
    }
    let surface = state.surface;
    let (sender, receiver) = tokio::sync::oneshot::channel();
    window
        .run_on_main_thread(move || {
            let parent = if enabled { target } else { main } as HWND;
            let handle = surface as HWND;
            let result = (|| unsafe {
                let previous = GetParent(handle);
                if previous == parent {
                    return true;
                }
                if previous.is_null() || SetParent(handle, parent).is_null() {
                    return false;
                }
                if fit(handle, parent) && (!enabled || pip.show().is_ok()) {
                    return true;
                }
                SetParent(handle, previous);
                fit(handle, previous);
                false
            })();
            if result && !enabled {
                let _ = pip.hide();
            }
            let _ = sender.send(result);
        })
        .map_err(|_| "surface")?;
    if receiver.await.unwrap_or(false) {
        if let Ok(mut layout) = state.surface_layout.lock() {
            *layout = if enabled {
                None
            } else {
                Some(super::SurfaceMargins::default())
            };
        }
        return Ok(());
    }
    Err("surface".into())
}

/// 系统关闭小窗与点关闭按钮一致，由唯一的播放会话负责停止和保存进度。
pub(super) fn handle_event(window: &tauri::Window, event: &tauri::WindowEvent) {
    match event {
        tauri::WindowEvent::CloseRequested { api, .. } => {
            api.prevent_close();
            let _ = window.emit_to("main", "pip-command", "close");
        }
        tauri::WindowEvent::Resized(_) | tauri::WindowEvent::ScaleFactorChanged { .. } => {
            if let (Ok(parent), Some(state)) = (window.hwnd(), window.try_state::<Desktop>()) {
                fit(state.surface as HWND, parent.0);
            }
        }
        _ => {}
    }
}

/// 主页面重载时先收回原生子窗口，不能把下一次播放留在隐藏的小窗中。
pub(super) fn reset(webview: &tauri::Webview, state: &Desktop) {
    if let (Some(main), Some(pip)) = (
        webview.get_webview_window("main"),
        webview.get_webview_window("pip"),
    ) {
        if let Ok(parent) = main.hwnd() {
            unsafe {
                ShowWindow(state.surface as HWND, SW_HIDE);
                SetParent(state.surface as HWND, parent.0);
            }
            if let Ok(mut layout) = state.surface_layout.lock() {
                *layout = None;
            }
        }
        let _ = pip.hide();
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    /// 负坐标副屏与高 DPI 小窗按物理像素判断，不把已拔掉的屏幕当可见区域。
    #[test]
    fn monitor_placement() {
        let scaled = (720, 405);
        assert!(inside((-1920, 0), (1920, 1040), (-750, 600), scaled));
        assert!(!inside((0, 0), (1920, 1040), (-750, 600), scaled));
        assert!(!inside((0, 0), (1920, 1040), (1200, 636), scaled));
    }
}
