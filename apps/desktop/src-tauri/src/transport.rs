use crate::Desktop;
use std::sync::atomic::Ordering;
use tauri::{State, WebviewWindow, ipc::Channel};
use waveflow_core::Result;
use windows::{
    Foundation::TypedEventHandler,
    Media::{
        MediaPlaybackStatus, MediaPlaybackType, SystemMediaTransportControls as Controls,
        SystemMediaTransportControlsButton as Button,
        SystemMediaTransportControlsButtonPressedEventArgs as ButtonArgs,
    },
    Win32::System::WinRT::ISystemMediaTransportControlsInterop,
    core::{HSTRING, Result as NativeResult, factory},
};

pub struct Transport {
    controls: Controls,
    token: i64,
}

impl Transport {
    /// 系统媒体面板仅绑定应用主窗口；不注册全局快捷键，也不向系统提供网络地址。
    fn attach(
        window: &WebviewWindow,
        title: &str,
        events: Channel<&'static str>,
    ) -> NativeResult<Self> {
        let factory = factory::<Controls, ISystemMediaTransportControlsInterop>()?;
        let controls: Controls = unsafe {
            factory.GetForWindow(
                window
                    .hwnd()
                    .map_err(|_| windows::core::Error::from_thread())?,
            )?
        };
        let handler = TypedEventHandler::<Controls, ButtonArgs>::new(move |_, event| {
            let action = match event.ok()?.Button()? {
                Button::Play => "play",
                Button::Pause => "pause",
                Button::Next => "next",
                Button::Previous => "previous",
                Button::Stop => "stop",
                _ => return Ok(()),
            };
            let _ = events.send(action);
            Ok(())
        });
        let token = controls.ButtonPressed(&handler)?;
        let session = Self { controls, token };
        let display = session.controls.DisplayUpdater()?;
        display.SetType(MediaPlaybackType::Video)?;
        let name = title.rsplit(['/', '\\']).next().unwrap_or("WaveFlow");
        display.VideoProperties()?.SetTitle(&HSTRING::from(name))?;
        display.Update()?;
        session.controls.SetIsPlayEnabled(true)?;
        session.controls.SetIsPauseEnabled(true)?;
        session.controls.SetIsStopEnabled(true)?;
        session.controls.SetIsEnabled(true)?;
        Ok(session)
    }

    /// 只在状态或队列边界变化时同步，避免每帧调用 WinRT。
    fn update(&self, paused: bool, previous: bool, next: bool) -> NativeResult<()> {
        self.controls.SetIsPreviousEnabled(previous)?;
        self.controls.SetIsNextEnabled(next)?;
        self.controls.SetPlaybackStatus(if paused {
            MediaPlaybackStatus::Paused
        } else {
            MediaPlaybackStatus::Playing
        })
    }
}

impl Drop for Transport {
    /// 切片和退出时解绑媒体键，不让空片库继续占用系统播放焦点。
    fn drop(&mut self) {
        let _ = self.controls.RemoveButtonPressed(self.token);
        let _ = self
            .controls
            .SetPlaybackStatus(MediaPlaybackStatus::Stopped);
        let _ = self.controls.SetIsEnabled(false);
        if let Ok(display) = self.controls.DisplayUpdater() {
            let _ = display.ClearAll();
            let _ = display.Update();
        }
    }
}

/// 缺少系统媒体服务时保留原生播放和应用内快捷键。
#[tauri::command]
pub fn system_media(
    state: State<'_, Desktop>,
    window: WebviewWindow,
    generation: u64,
    title: String,
    paused: bool,
    previous: bool,
    next: bool,
    events: Channel<&'static str>,
) -> Result<()> {
    let mut session = state.session.lock().map_err(|_| "storage")?;
    if state.generation.load(Ordering::SeqCst) != generation || session.media_key.is_empty() {
        return Err("cancelled".into());
    }
    if session.transport.is_none() {
        session.transport =
            Some(Transport::attach(&window, &title, events).map_err(|_| "unsupported")?);
    }
    session
        .transport
        .as_ref()
        .ok_or("unsupported")?
        .update(paused, previous, next)
        .map_err(|_| "unsupported".into())
}
