use crate::*;

pub(crate) fn client_size(parent: HWND) -> Option<(i32, i32)> {
    let mut rect = RECT::default();
    (unsafe { GetClientRect(parent, &mut rect) } != 0).then_some((rect.right, rect.bottom))
}

pub(crate) fn place_surface(handle: HWND, bounds: &Bounds) -> bool {
    unsafe {
        SetWindowPos(
            handle,
            HWND_BOTTOM,
            bounds.left,
            bounds.top,
            bounds.width.max(1),
            bounds.height.max(1),
            SWP_NOACTIVATE | SWP_SHOWWINDOW,
        ) != 0
    }
}

/// 主窗口尺寸变化时直接按最近一次布局留白更新原生画面，不等 WebView 布局回调。
pub(crate) fn fit_main_surface(window: &tauri::Window, state: &Desktop) {
    let Ok(hwnd) = window.hwnd() else {
        return;
    };
    let parent = hwnd.0 as HWND;
    let handle = state.surface as HWND;
    let margins = state.surface_layout.lock().ok().and_then(|layout| *layout);
    let Some(margins) = margins else {
        return;
    };
    if unsafe { GetParent(handle) } != parent {
        return;
    }
    let Some(client) = client_size(parent) else {
        return;
    };
    place_surface(handle, &margins.fit(client));
}

/// 创建独立的子窗口承载原生视频，透明 WebView 在上方接收输入。
pub(crate) fn create_surface(parent: HWND) -> std::io::Result<usize> {
    let class: Vec<u16> = "STATIC\0".encode_utf16().collect();
    let surface = unsafe {
        CreateWindowExW(
            0,
            class.as_ptr(),
            std::ptr::null(),
            WS_CHILD | WS_CLIPCHILDREN,
            0,
            0,
            1,
            1,
            parent,
            std::ptr::null_mut(),
            std::ptr::null_mut(),
            std::ptr::null(),
        )
    };
    if surface.is_null() {
        return Err(std::io::Error::last_os_error());
    }
    Ok(surface as usize)
}

/// 播放器仅从开发目录或正式资源目录加载指定库。
pub(crate) fn engine_path() -> Result<PathBuf> {
    if cfg!(debug_assertions) {
        return Path::new(env!("CARGO_MANIFEST_DIR"))
            .join("../../../.local/libmpv-2.dll")
            .canonicalize()
            .map_err(|_| "engineMissing".into());
    }
    Ok(std::env::current_exe()
        .map_err(|_| "engineMissing")?
        .with_file_name("libmpv-2.dll"))
}

/// 从 CSS 布局同步设备像素矩形，离开播放页时隐藏原生层。
#[tauri::command]
pub(crate) fn surface(
    window: tauri::WebviewWindow,
    state: State<Desktop>,
    bounds: Option<Bounds>,
) -> Result<()> {
    #[cfg(debug_assertions)]
    let started = Instant::now();
    let result = surface_window(&window, &state, bounds);
    #[cfg(debug_assertions)]
    state.ipc.surface(started);
    result
}

pub(crate) fn surface_window(
    window: &tauri::WebviewWindow,
    state: &Desktop,
    bounds: Option<Bounds>,
) -> Result<()> {
    let handle = state.surface as HWND;
    let parent = window.hwnd().map_err(|_| "surface")?.0 as HWND;
    if window.label() != "main" || unsafe { GetParent(handle) } != parent {
        return Ok(());
    }
    match bounds {
        Some(rect) => {
            let Some(client) = client_size(parent) else {
                return Err("surface".into());
            };
            let margins = SurfaceMargins::from_bounds(&rect, client);
            if !place_surface(handle, &rect) {
                return Err("surface".into());
            }
            if let Ok(mut layout) = state.surface_layout.lock() {
                *layout = Some(margins);
            }
        }
        None => {
            if let Ok(mut layout) = state.surface_layout.lock() {
                *layout = None;
            }
            unsafe {
                display::clear(window);
                ShowWindow(handle, SW_HIDE);
            }
        }
    }
    Ok(())
}

/// 检查解码子窗口与透明交互层的可见性和相对层级，不读取屏幕内容。
#[tauri::command]
pub(crate) fn surface_visible(state: State<Desktop>) -> bool {
    let handle = state.surface as HWND;
    unsafe {
        let child = GetTopWindow(handle);
        let mut bounds = RECT::default();
        if child.is_null() || IsWindowVisible(child) == 0 || GetClientRect(handle, &mut bounds) == 0
        {
            return false;
        }
        let mut point = POINT {
            x: bounds.right / 2,
            y: bounds.bottom / 2,
        };
        let parent = GetParent(handle);
        windows_sys::Win32::Graphics::Gdi::MapWindowPoints(handle, parent, &mut point, 1);
        let overlay = ChildWindowFromPointEx(parent, point, CWP_SKIPINVISIBLE);
        bounds.right > 0
            && bounds.bottom > 0
            && !overlay.is_null()
            && overlay != parent
            && overlay != handle
            && IsWindowVisible(overlay) != 0
    }
}

/// 只读原生画面相对父窗口客户区的矩形，供离屏回归核对真实窗口尺寸。
#[tauri::command]
pub(crate) fn surface_rect(state: State<Desktop>) -> Option<[i32; 4]> {
    let handle = state.surface as HWND;
    let parent = unsafe { GetParent(handle) };
    if parent.is_null() {
        return None;
    }
    let mut rect = RECT::default();
    if unsafe { GetWindowRect(handle, &mut rect) } == 0 {
        return None;
    }
    let mut corners = [
        POINT {
            x: rect.left,
            y: rect.top,
        },
        POINT {
            x: rect.right,
            y: rect.bottom,
        },
    ];
    unsafe {
        windows_sys::Win32::Graphics::Gdi::MapWindowPoints(
            std::ptr::null_mut(),
            parent,
            corners.as_mut_ptr(),
            2,
        );
    }
    Some([
        corners[0].x,
        corners[0].y,
        corners[1].x - corners[0].x,
        corners[1].y - corners[0].y,
    ])
}
