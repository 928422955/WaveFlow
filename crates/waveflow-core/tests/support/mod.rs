use std::ptr::{null, null_mut};
use windows_sys::Win32::{
    Foundation::HWND,
    UI::WindowsAndMessaging::{
        CreateWindowExW, DestroyWindow, DispatchMessageW, MSG, PM_REMOVE, PeekMessageW,
        TranslateMessage, WS_POPUP,
    },
};

pub struct Surface(pub HWND);

impl Surface {
    /// 使用独立的隐藏窗口承载 GPU 输出，不争夺键盘焦点或占用 WebView 调试端口。
    pub fn new() -> Self {
        let handle = unsafe {
            CreateWindowExW(
                0,
                [83u16, 84, 65, 84, 73, 67, 0].as_ptr(),
                null(),
                WS_POPUP,
                0,
                0,
                1280,
                720,
                null_mut(),
                null_mut(),
                null_mut(),
                null(),
            )
        };
        assert!(!handle.is_null(), "surface unavailable");
        Self(handle)
    }

    /// 在窗口所属线程处理待派发消息。
    pub fn pump(&self) {
        let mut message = MSG::default();
        unsafe {
            while PeekMessageW(&mut message, null_mut(), 0, 0, PM_REMOVE) != 0 {
                TranslateMessage(&message);
                DispatchMessageW(&message);
            }
        }
    }
}

impl Drop for Surface {
    /// 等播放器销毁后再释放父窗口。
    fn drop(&mut self) {
        unsafe {
            DestroyWindow(self.0);
        }
    }
}
