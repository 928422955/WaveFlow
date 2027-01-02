use crate::*;

pub(crate) struct Desktop {
    pub(crate) timelines: Mutex<subtitle_calibration::memory::Store>,
    pub(crate) shaders: Arc<Mutex<shaders::Library>>,
    pub(crate) shader_cache: Option<PathBuf>,
    pub(crate) engine_init: tokio::sync::Mutex<()>,
    pub(crate) surface_revision: AtomicU64,
    pub(crate) cinema: Mutex<display::Cinema>,
    pub(crate) reports: progress::Queue,
    pub(crate) catalog: Arc<Catalog>,
    pub(crate) directory_updates: Arc<tokio::sync::Mutex<()>>,
    pub(crate) directory_requests: directory::Pending,
    pub(crate) shelf_query: Mutex<Option<oneshot::Sender<()>>>,
    pub(crate) season_batch: tokio::sync::watch::Sender<u64>,
    pub(crate) season_requests: Mutex<HashSet<(u64, String)>>,
    pub(crate) surface: usize,
    pub(crate) generation: AtomicU64,
    pub(crate) alignment: tokio::sync::Mutex<()>,
    pub(crate) scraping: AtomicU64,
    pub(crate) openings: Arc<AtomicU64>,
    pub(crate) scanning: tokio::sync::watch::Sender<u64>,
    pub(crate) controls: tokio::sync::Mutex<()>,
    pub(crate) session: Mutex<Session>,
    pub(crate) logos: Mutex<HashMap<(String, String), Option<waveflow_core::sources::Logo>>>,
    pub(crate) surface_layout: Mutex<Option<SurfaceMargins>>,
    #[cfg(debug_assertions)]
    pub(crate) ipc: IpcMetrics,
}

#[cfg(debug_assertions)]
#[derive(Default)]
pub(crate) struct IpcMetrics {
    pub(crate) snapshot: AtomicU64,
    pub(crate) snapshot_ns: AtomicU64,
    pub(crate) snapshot_lock_ns: AtomicU64,
    pub(crate) control: AtomicU64,
    pub(crate) control_lock_ns: AtomicU64,
    pub(crate) surface: AtomicU64,
    pub(crate) surface_ns: AtomicU64,
}

#[cfg(debug_assertions)]
impl IpcMetrics {
    pub(crate) fn snapshot(&self, started: Instant, lock_wait: Duration) {
        self.snapshot.fetch_add(1, Ordering::Relaxed);
        self.snapshot_ns
            .fetch_add(started.elapsed().as_nanos() as u64, Ordering::Relaxed);
        self.snapshot_lock_ns
            .fetch_add(lock_wait.as_nanos() as u64, Ordering::Relaxed);
    }

    pub(crate) fn control(&self, wait: Duration) {
        self.control.fetch_add(1, Ordering::Relaxed);
        self.control_lock_ns
            .fetch_add(wait.as_nanos() as u64, Ordering::Relaxed);
    }

    pub(crate) fn surface(&self, started: Instant) {
        self.surface.fetch_add(1, Ordering::Relaxed);
        self.surface_ns
            .fetch_add(started.elapsed().as_nanos() as u64, Ordering::Relaxed);
    }

    pub(crate) fn reset(&self) {
        for counter in [
            &self.snapshot,
            &self.snapshot_ns,
            &self.snapshot_lock_ns,
            &self.control,
            &self.control_lock_ns,
            &self.surface,
            &self.surface_ns,
        ] {
            counter.store(0, Ordering::Relaxed);
        }
    }
}

#[derive(Default, serde::Serialize)]
#[serde(rename_all = "camelCase")]
pub(crate) struct IpcCounters {
    pub(crate) snapshot: u64,
    pub(crate) snapshot_ns: u64,
    pub(crate) snapshot_lock_ns: u64,
    pub(crate) control: u64,
    pub(crate) control_lock_ns: u64,
    pub(crate) surface: u64,
    pub(crate) surface_ns: u64,
}

#[tauri::command]
pub(crate) fn ipc_metrics(state: State<Desktop>, reset: Option<bool>) -> IpcCounters {
    #[cfg(debug_assertions)]
    {
        let counters = IpcCounters {
            snapshot: state.ipc.snapshot.load(Ordering::Relaxed),
            snapshot_ns: state.ipc.snapshot_ns.load(Ordering::Relaxed),
            snapshot_lock_ns: state.ipc.snapshot_lock_ns.load(Ordering::Relaxed),
            control: state.ipc.control.load(Ordering::Relaxed),
            control_lock_ns: state.ipc.control_lock_ns.load(Ordering::Relaxed),
            surface: state.ipc.surface.load(Ordering::Relaxed),
            surface_ns: state.ipc.surface_ns.load(Ordering::Relaxed),
        };
        if reset == Some(true) {
            state.ipc.reset();
        }
        counters
    }
    #[cfg(not(debug_assertions))]
    {
        let _ = (state, reset);
        IpcCounters::default()
    }
}

impl Desktop {
    pub(crate) async fn ensure_player(&self, request: Option<u64>) -> Result<bool> {
        let revision = self.surface_revision.load(Ordering::SeqCst);
        let valid = || {
            self.surface_revision.load(Ordering::SeqCst) == revision
                && request.is_none_or(|id| self.generation.load(Ordering::SeqCst) == id)
        };
        let _init = self.engine_init.lock().await;
        if !valid() {
            return Err("cancelled".into());
        }
        if self.session.lock().map_err(|_| "storage")?.player.is_some() {
            return Ok(true);
        }
        let surface = self.surface;
        let cache = self.shader_cache.clone();
        let player = tokio::task::spawn_blocking(move || {
            Player::with_shader_cache(&engine_path()?, Some(surface), cache.as_deref())
        })
        .await
        .map_err(|_| "engineInit")??;
        let mut session = self.session.lock().map_err(|_| "storage")?;
        if !valid() {
            return Err("cancelled".into());
        }
        session.player = Some(player);
        Ok(false)
    }

    /// 释放当前批次的发送端，让正在等待的进度读取立即退出。
    pub(crate) fn cancel_shelf(&self) {
        if let Ok(mut query) = self.shelf_query.lock() {
            query.take();
        }
    }

    /// 作废前次扫描，同时通知仍在等待 WebDAV 响应的任务退出。
    pub(crate) fn advance_scan(&self) -> u64 {
        let mut revision = 0;
        self.scanning.send_modify(|current| {
            *current += 1;
            revision = *current;
        });
        revision
    }
}

#[derive(Default)]
pub(crate) struct Session {
    pub(crate) active_shaders: Vec<PathBuf>,
    pub(crate) buffer: Option<buffering::PlaybackBuffer>,
    pub(crate) next: Option<NextMedia>,
    pub(crate) transport: Option<transport::Transport>,
    pub(crate) tracker: Option<progress::Tracker>,
    pub(crate) player: Option<Player>,
    pub(crate) relay: Option<Relay>,
    pub(crate) transcode: Option<Transcode>,
    pub(crate) prepared_transcode: Option<(Transcode, Target)>,
    pub(crate) owner: Option<String>,
    pub(crate) media_key: String,
    pub(crate) local_file: Option<PathBuf>,
    pub(crate) preview: preview::Reader,
    pub(crate) sidecars: Vec<Sidecar>,
    pub(crate) online: HashMap<PublicProvider, PublicSearch>,
    pub(crate) version: Option<Version>,
    pub(crate) remote: Vec<RemoteSubtitle>,
    pub(crate) remote_revision: u64,
    pub(crate) files: HashMap<usize, (i32, tempfile::NamedTempFile)>,
    pub(crate) external: HashMap<PathBuf, i32>,
    pub(crate) calibrations: HashMap<i32, subtitle_calibration::Calibration>,
    pub(crate) pending_timelines: Vec<subtitle_calibration::Calibration>,
    pub(crate) bitmap_files: Vec<tempfile::NamedTempFile>,
    pub(crate) pending_bitmap: Vec<(PathBuf, tempfile::NamedTempFile)>,
    pub(crate) subtitle_choice: subtitle_choice::SubtitleChoice,
    pub(crate) snapshots: waveflow_core::player::SnapshotCache,
    pub(crate) network_clock: network_clock::NetworkClock,
}

pub(crate) struct NextMedia {
    pub(crate) key: String,
    pub(crate) version: Option<String>,
    pub(crate) started: Instant,
    pub(crate) result: oneshot::Receiver<Target>,
    pub(crate) trigger: Option<oneshot::Sender<()>>,
    pub(crate) opening: oneshot::Receiver<Opening>,
}

#[derive(Debug, Deserialize, PartialEq, Eq)]
pub(crate) struct Bounds {
    pub(crate) left: i32,
    pub(crate) top: i32,
    pub(crate) width: i32,
    pub(crate) height: i32,
}

/// 记录原生画面相对主窗口客户区的留白，拖动窗口时无需等待渲染层重新测量。
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
pub(crate) struct SurfaceMargins {
    pub(crate) left: i32,
    pub(crate) top: i32,
    pub(crate) right: i32,
    pub(crate) bottom: i32,
}

impl SurfaceMargins {
    pub(crate) fn from_bounds(bounds: &Bounds, client: (i32, i32)) -> Self {
        Self {
            left: bounds.left,
            top: bounds.top,
            right: (client.0 - bounds.left - bounds.width).max(0),
            bottom: (client.1 - bounds.top - bounds.height).max(0),
        }
    }

    pub(crate) fn fit(&self, client: (i32, i32)) -> Bounds {
        Bounds {
            left: self.left,
            top: self.top,
            width: (client.0 - self.left - self.right).max(1),
            height: (client.1 - self.top - self.bottom).max(1),
        }
    }
}

impl Session {
    /// 停止前只采样一次，同时提供给本机和服务器，不等待下一轮界面轮询。
    pub(crate) fn stop(&mut self) -> Result<Option<progress::Clock>> {
        let mut previous = std::mem::take(self);
        let Some(mut player) = previous.player else {
            return Ok(None);
        };
        let mut clock = None;
        if !previous.media_key.is_empty() {
            let mut status = player.snapshot();
            status.network = previous.relay.is_some() || previous.transcode.is_some();
            status.stale_opening = previous.relay.as_ref().is_some_and(Relay::stale_opening);
            previous.network_clock.observe(&mut status, Instant::now());
            clock = progress::Clock::sample(&status);
            if let Some(mut tracker) = previous.tracker {
                if status.stale_opening {
                    tracker.retire();
                } else {
                    tracker.finish(&status);
                }
            }
            player.control(Control::Stop)?;
        }
        self.player = Some(player);
        Ok(clock)
    }

    /// 同一会话反复选择本地或已缓存的字幕时只切换轨道，不重复挂载。
    pub(crate) fn select_file(&mut self, file: &Path, title: &str) -> Result<i32> {
        if let Some(&track) = self.external.get(file) {
            self.control_track(Control::Subtitle(track))?;
            return Ok(track);
        }
        let player = self.player.as_mut().ok_or("playback")?;
        let track = player.attach_named(file.to_str().ok_or("invalid")?, title, "")?;
        self.external.insert(file.to_owned(), track);
        self.restore_timeline(track, title, "", false);
        Ok(track)
    }
}

#[cfg(test)]
mod tests {
    use super::{Bounds, SurfaceMargins};

    pub(crate) fn bounds(left: i32, top: i32, width: i32, height: i32) -> Bounds {
        Bounds {
            left,
            top,
            width,
            height,
        }
    }

    #[test]
    pub(crate) fn surface_margins_follow_client_resize() {
        let stage = bounds(0, 0, 1180, 640);
        let margins = SurfaceMargins::from_bounds(&stage, (1180, 760));
        assert_eq!(
            margins,
            SurfaceMargins {
                left: 0,
                top: 0,
                right: 0,
                bottom: 120,
            }
        );
        assert_eq!(margins.fit((1000, 760)), bounds(0, 0, 1000, 640));
        assert_eq!(margins.fit((1180, 580)), bounds(0, 0, 1180, 460));
    }

    #[test]
    pub(crate) fn surface_margins_preserve_offset_and_clamp_tiny_client() {
        let inset = bounds(10, 8, 900, 500);
        let margins = SurfaceMargins::from_bounds(&inset, (1000, 600));
        assert_eq!(
            margins,
            SurfaceMargins {
                left: 10,
                top: 8,
                right: 90,
                bottom: 92,
            }
        );
        assert_eq!(margins.fit((1100, 650)), bounds(10, 8, 1000, 550));
        assert_eq!(margins.fit((0, 0)), bounds(10, 8, 1, 1));
    }

    #[test]
    pub(crate) fn surface_margins_clamp_bounds_outside_client() {
        let oversized = bounds(0, 0, 1200, 800);
        let margins = SurfaceMargins::from_bounds(&oversized, (1000, 600));
        assert_eq!(margins.right, 0);
        assert_eq!(margins.bottom, 0);
        assert_eq!(margins.fit((1280, 720)), bounds(0, 0, 1280, 720));
    }
}
