use crate::{Desktop, engine_path};
use std::sync::{
    atomic::Ordering,
    mpsc::{self, SyncSender, TrySendError},
};
use std::time::Duration;
use tauri::State;
use tokio::sync::oneshot;
use waveflow_core::{Result, player::Preview};

type Request = (f64, oneshot::Sender<Result<Vec<u8>>>);

#[derive(Default)]
pub struct Reader {
    path: String,
    sender: Option<SyncSender<Request>>,
}

impl Reader {
    /// 原片地址只从原生播放会话继承，前端不能提供其他文件或 URL。
    pub fn new(path: String) -> Self {
        Self { path, sender: None }
    }

    /// 首次悬停才创建预览实例；队列上限一帧，停止悬停后后台释放解码器。
    fn request(&mut self, mut request: Request) -> Result<()> {
        if self.path.is_empty() {
            return Err("missing".into());
        }
        if let Some(sender) = &self.sender {
            match sender.try_send(request) {
                Ok(()) => return Ok(()),
                Err(TrySendError::Full(_)) => return Err("cancelled".into()),
                Err(TrySendError::Disconnected(returned)) => request = returned,
            }
        }
        let (sender, receiver) = mpsc::sync_channel::<Request>(1);
        sender.try_send(request).map_err(|_| "cancelled")?;
        let path = self.path.clone();
        tauri::async_runtime::spawn_blocking(move || {
            let mut reader = engine_path().and_then(|library| Preview::open(&library, &path));
            while let Ok((position, reply)) = receiver.recv_timeout(Duration::from_secs(12)) {
                if reply.is_closed() {
                    continue;
                }
                let frame = match &mut reader {
                    Ok(preview) => preview.frame(position),
                    Err(_) => Err("playback".into()),
                };
                let failed = frame.is_err();
                let _ = reply.send(frame);
                if failed {
                    break;
                }
            }
        });
        self.sender = Some(sender);
        Ok(())
    }
}

/// 不在播放器锁内等待预览解码，定位或切片时不能阻塞主视频。
#[tauri::command]
pub async fn preview_frame(
    state: State<'_, Desktop>,
    generation: u64,
    position: f64,
) -> Result<tauri::ipc::Response> {
    let (reply, response) = oneshot::channel();
    {
        let mut session = state.session.lock().map_err(|_| "storage")?;
        if generation != state.generation.load(Ordering::SeqCst) {
            return Err("cancelled".into());
        }
        if session
            .buffer
            .as_ref()
            .is_some_and(|buffer| buffer.conserve())
        {
            return Err("deferred".into());
        }
        session.preview.request((position, reply))?;
    }
    let bytes = response.await.map_err(|_| "cancelled")??;
    if generation != state.generation.load(Ordering::SeqCst) {
        return Err("cancelled".into());
    }
    Ok(tauri::ipc::Response::new(bytes))
}
