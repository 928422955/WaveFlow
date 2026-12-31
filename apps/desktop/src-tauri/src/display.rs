use super::Desktop;
use std::mem::size_of_val;
use std::ptr::{null, null_mut};
use tauri::{Manager, State, WebviewWindow};
use windows::Win32::Graphics::Dxgi::{
    Common::{DXGI_COLOR_SPACE_RGB_FULL_G22_NONE_P709, DXGI_COLOR_SPACE_RGB_FULL_G2084_NONE_P2020},
    CreateDXGIFactory1, IDXGIFactory1, IDXGIOutput6,
};
use windows::core::Interface;
use windows_sys::Win32::{
    Devices::Display::*,
    Foundation::{HWND, RECT},
    Graphics::Gdi::{
        EnumDisplayMonitors, GetMonitorInfoW, HDC, HMONITOR, MONITOR_DEFAULTTONULL, MONITORINFOEXW,
        MonitorFromWindow,
    },
    System::SystemServices::SS_BLACKRECT,
    UI::WindowsAndMessaging::{
        CreateWindowExW, DestroyWindow, GetForegroundWindow, GetParent, LWA_ALPHA,
        SW_SHOWNOACTIVATE, SetLayeredWindowAttributes, ShowWindow, WS_EX_LAYERED, WS_EX_NOACTIVATE,
        WS_EX_TOOLWINDOW, WS_EX_TOPMOST, WS_EX_TRANSPARENT, WS_POPUP,
    },
};

type Rate = (u32, u32);
type Device = [u16; 32];

/// 只处理已知片速，优先使用平滑且不过高的整数倍刷新率。
fn candidates(fps: f64) -> Vec<Rate> {
    let Some((num, den)) = [(24000, 1001), (24, 1), (25, 1), (30000, 1001), (30, 1)]
        .into_iter()
        .find(|&(num, den)| (fps - num as f64 / den as f64).abs() < 0.003)
    else {
        return Vec::new();
    };
    [2, 1, 3, 4, 5, 6]
        .into_iter()
        .map(|multiple| (multiple * num, den))
        .collect()
}

/// 当前刷新率已匹配时不做任何模式变更。
fn matches_rate((num, den): Rate, fps: f64) -> bool {
    let ratio = num as f64 / den as f64 / fps;
    ratio >= 0.9998 && (ratio - ratio.round()).abs() < 0.0002 * ratio
}

#[derive(Clone, Copy)]
struct Mode {
    target: (i32, u32, u32),
    size: (u32, u32),
    rate: Rate,
}

impl Mode {
    /// 仅恢复同一物理输出、分辨率和本次实际设置的刷新率。
    fn owns(self, other: Self) -> bool {
        self.target == other.target
            && self.size == other.size
            && self.rate.1 != 0
            && other.rate.1 != 0
            && self.rate.0 as u64 * other.rate.1 as u64 == other.rate.0 as u64 * self.rate.1 as u64
    }
}

struct Topology {
    paths: Vec<DISPLAYCONFIG_PATH_INFO>,
    modes: Vec<DISPLAYCONFIG_MODE_INFO>,
    index: usize,
    current: Mode,
}

impl Topology {
    /// 按主窗口所在屏查找活动显示路径，镜像屏或热插拔期间不做变更。
    fn read(device: Device) -> Option<Self> {
        let (mut count, mut length) = (0, 0);
        unsafe {
            if GetDisplayConfigBufferSizes(QDC_ONLY_ACTIVE_PATHS, &mut count, &mut length) != 0 {
                return None;
            }
            let mut paths = vec![DISPLAYCONFIG_PATH_INFO::default(); count as usize];
            let mut modes = vec![DISPLAYCONFIG_MODE_INFO::default(); length as usize];
            if QueryDisplayConfig(
                QDC_ONLY_ACTIVE_PATHS,
                &mut count,
                paths.as_mut_ptr(),
                &mut length,
                modes.as_mut_ptr(),
                null_mut(),
            ) != 0
            {
                return None;
            }
            paths.truncate(count as usize);
            modes.truncate(length as usize);
            let mut found = None;
            for (index, path) in paths.iter().enumerate() {
                let source = path.sourceInfo;
                let mut name = DISPLAYCONFIG_SOURCE_DEVICE_NAME::default();
                name.header = DISPLAYCONFIG_DEVICE_INFO_HEADER {
                    r#type: DISPLAYCONFIG_DEVICE_INFO_GET_SOURCE_NAME,
                    size: size_of_val(&name) as u32,
                    adapterId: source.adapterId,
                    id: source.id,
                };
                if DisplayConfigGetDeviceInfo(&mut name.header) != 0 {
                    return None;
                }
                if name.viewGdiDeviceName == device && found.replace(index).is_some() {
                    return None;
                }
            }
            let index = found?;
            let target = paths[index].targetInfo;
            let source = modes.get(paths[index].sourceInfo.Anonymous.modeInfoIdx as usize)?;
            if target.targetAvailable == 0
                || target.scanLineOrdering != DISPLAYCONFIG_SCANLINE_ORDERING_PROGRESSIVE
                || source.infoType != DISPLAYCONFIG_MODE_INFO_TYPE_SOURCE
                || target.refreshRate.Denominator == 0
                || target.refreshRate.Numerator == 0
            {
                return None;
            }
            let size = source.Anonymous.sourceMode;
            let current = Mode {
                target: (
                    target.adapterId.HighPart,
                    target.adapterId.LowPart,
                    target.id,
                ),
                size: (size.width, size.height),
                rate: (target.refreshRate.Numerator, target.refreshRate.Denominator),
            };
            Some(Self {
                paths,
                modes,
                index,
                current,
            })
        }
    }

    /// 保留所有源模式与其余屏幕，只请求当前屏的精确频率。系统验证失败时不应用，不写入注册表。
    fn switch(&mut self, rate: Rate) -> bool {
        let target = &mut self.paths[self.index].targetInfo;
        target.Anonymous.modeInfoIdx = u32::MAX;
        target.refreshRate = DISPLAYCONFIG_RATIONAL {
            Numerator: rate.0,
            Denominator: rate.1,
        };
        for flag in [SDC_VALIDATE, SDC_APPLY] {
            let code = unsafe {
                SetDisplayConfig(
                    self.paths.len() as u32,
                    self.paths.as_ptr(),
                    self.modes.len() as u32,
                    self.modes.as_ptr(),
                    SDC_USE_SUPPLIED_DISPLAY_CONFIG | flag,
                )
            };
            if code != 0 {
                return false;
            }
        }
        true
    }
}

#[derive(Default)]
pub(super) struct Cinema {
    saved: Option<(Device, Mode, Mode)>,
    shades: Vec<usize>,
    last: Option<(Device, bool, u32)>,
}

impl Cinema {
    /// 失焦或离开全屏时移除遮罩；用户手动改过的模式不再接管。
    pub(super) fn clear(&mut self) {
        self.last = None;
        for window in self.shades.drain(..) {
            unsafe { DestroyWindow(window as HWND) };
        }
        if let Some((device, original, applied)) = self.saved.take()
            && let Some(mut screen) = Topology::read(device)
            && applied.owns(screen.current)
            && !screen.switch(original.rate)
        {
            log::warn!("display refresh restoration failed");
        }
    }

    /// 相同帧率的连续剧保持同一个临时模式，跳过当前已匹配或不支持的屏幕。
    fn update(&mut self, owner: HWND, display: HMONITOR, device: Device, dim: bool, fps: f64) {
        let key = (device, dim, (fps * 1000.0).round() as u32);
        if self.last == Some(key) {
            return;
        }
        self.clear();
        self.last = Some(key);
        if fps > 0.0
            && let Some(mut screen) = Topology::read(device)
            && !matches_rate(screen.current.rate, fps)
        {
            for rate in candidates(fps) {
                if screen.switch(rate) {
                    let requested = Mode {
                        rate,
                        ..screen.current
                    };
                    let applied = Topology::read(device)
                        .map(|config| config.current)
                        .filter(|actual| {
                            actual.target == requested.target
                                && actual.size == requested.size
                                && matches_rate(actual.rate, fps)
                        })
                        .unwrap_or(requested);
                    self.saved = Some((device, screen.current, applied));
                    break;
                }
            }
        }
        if dim && unsafe { GetForegroundWindow() } == owner {
            let mut others = Vec::<RECT>::new();
            let current = unsafe { MonitorFromWindow(owner, MONITOR_DEFAULTTONULL) };
            if current.is_null() || current != display {
                return;
            }
            unsafe {
                EnumDisplayMonitors(
                    null_mut(),
                    null(),
                    Some(collect),
                    (&mut others as *mut Vec<RECT>) as isize,
                )
            };
            for rect in others {
                if unsafe {
                    windows_sys::Win32::Graphics::Gdi::MonitorFromRect(&rect, MONITOR_DEFAULTTONULL)
                } == display
                {
                    continue;
                }
                if let Some(handle) = shade(owner, rect) {
                    self.shades.push(handle);
                }
            }
        }
    }
}

/// 仅记录物理边界，不在枚举回调中创建窗口。
unsafe extern "system" fn collect(_: HMONITOR, _: HDC, rect: *mut RECT, data: isize) -> i32 {
    unsafe { (*(data as *mut Vec<RECT>)).push(*rect) };
    1
}

/// 使用无激活、鼠标穿透的原生黑色窗口，不改显示器亮度或系统色彩配置。
fn shade(owner: HWND, rect: RECT) -> Option<usize> {
    unsafe {
        let handle = CreateWindowExW(
            WS_EX_NOACTIVATE | WS_EX_TOOLWINDOW | WS_EX_TOPMOST | WS_EX_TRANSPARENT | WS_EX_LAYERED,
            windows_sys::w!("STATIC"),
            null(),
            WS_POPUP | SS_BLACKRECT,
            rect.left,
            rect.top,
            rect.right - rect.left,
            rect.bottom - rect.top,
            owner,
            null_mut(),
            null_mut(),
            null(),
        );
        if handle.is_null() {
            return None;
        }
        if SetLayeredWindowAttributes(handle, 0, 225, LWA_ALPHA) == 0 {
            DestroyWindow(handle);
            return None;
        }
        ShowWindow(handle, SW_SHOWNOACTIVATE);
        Some(handle as usize)
    }
}

/// 只允许当前全屏主窗口请求观影模式；离屏回归不创建遮罩或改变显示配置。
#[tauri::command]
pub(super) fn cinema(window: WebviewWindow, state: State<Desktop>, dim: bool, fps: f64) {
    if window.label() != "main" || std::env::var_os("WAVEFLOW_E2E").is_some() {
        return;
    }
    let Ok(owner) = window.hwnd() else { return };
    let active = (dim || !candidates(fps).is_empty())
        && window.is_fullscreen().unwrap_or(false)
        && unsafe {
            GetForegroundWindow() == owner.0 && GetParent(state.surface as HWND) == owner.0
        };
    let Ok(mut cinema) = state.cinema.try_lock() else {
        return;
    };
    let screen = unsafe { MonitorFromWindow(owner.0, MONITOR_DEFAULTTONULL) };
    let mut info = MONITORINFOEXW::default();
    info.monitorInfo.cbSize = size_of_val(&info) as u32;
    if !active || screen.is_null() || unsafe { GetMonitorInfoW(screen, &mut info.monitorInfo) } == 0
    {
        cinema.clear();
        return;
    }
    cinema.update(owner.0, screen, info.szDevice, dim, fps);
}

/// 只读取视频所在输出的当前 DXGI 色彩空间，找不到或未知时不推断 HDR。
pub(super) fn color(surface: usize) -> Option<bool> {
    unsafe {
        let monitor = MonitorFromWindow(surface as HWND, MONITOR_DEFAULTTONULL);
        if monitor.is_null() {
            return None;
        }
        let factory: IDXGIFactory1 = CreateDXGIFactory1().ok()?;
        for index in 0..16 {
            let Ok(adapter) = factory.EnumAdapters1(index) else {
                break;
            };
            for port in 0..32 {
                let Ok(output) = adapter.EnumOutputs(port) else {
                    break;
                };
                let Ok(output) = output.cast::<IDXGIOutput6>() else {
                    continue;
                };
                let Ok(desc) = output.GetDesc1() else {
                    continue;
                };
                if desc.Monitor.0 == monitor {
                    return match desc.ColorSpace {
                        DXGI_COLOR_SPACE_RGB_FULL_G2084_NONE_P2020 => Some(true),
                        DXGI_COLOR_SPACE_RGB_FULL_G22_NONE_P709 => Some(false),
                        _ => None,
                    };
                }
            }
        }
        None
    }
}

/// 窗口失焦、退出及网页重载时均由原生端负责清理。
pub(super) fn clear(manager: &impl Manager<tauri::Wry>) {
    if let Some(state) = manager.try_state::<Desktop>()
        && let Ok(mut cinema) = state.cinema.try_lock()
    {
        cinema.clear();
    }
}
#[cfg(test)]
mod tests {
    use super::*;

    /// 验证分数帧率不会误选相邻的整数刷新率。
    #[test]
    fn exact_cadence_keeps_fractional_rates_separate() {
        let film = candidates(23.976);
        assert!(film.contains(&(120000, 1001)));
        assert!(!film.contains(&(120, 1)));
        assert!(candidates(24.0).contains(&(120, 1)));
        assert!(candidates(25.0).contains(&(50, 1)));
        assert!(candidates(29.97).contains(&(60000, 1001)));
        assert!(candidates(30.0).contains(&(60, 1)));
        assert!(candidates(23.5).is_empty());
        assert!(candidates(f64::NAN).is_empty());
        assert!(matches_rate((144, 1), 24.0));
        assert!(!matches_rate((60, 1), 23.976));
        assert!(!matches_rate((60, 1), 24.0));
        assert!(!matches_rate((0, 0), 24.0));
    }

    /// 设备、分辨率或刷新率已改变时必须放弃还原。
    #[test]
    fn restoration_respects_user_changes_and_replaced_displays() {
        let original = Mode {
            target: (0, 1, 2),
            size: (1920, 1080),
            rate: (60, 1),
        };
        let applied = Mode {
            rate: (120000, 1001),
            ..original
        };
        assert!(applied.owns(Mode {
            rate: (240000, 2002),
            ..applied
        }));
        assert!(!applied.owns(original));
        assert!(!applied.owns(Mode {
            target: (0, 1, 3),
            ..applied
        }));
        assert!(!applied.owns(Mode {
            size: (1280, 720),
            ..applied
        }));
        assert!(!applied.owns(Mode {
            rate: (120, 1),
            ..applied
        }));
    }
}
