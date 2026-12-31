#![cfg_attr(not(debug_assertions), windows_subsystem = "windows")]

mod buffering;
mod directory;
mod display;
#[cfg(all(test, windows))]
mod fn_progress_test;
mod pgs;
mod picture_in_picture;
mod preview;
mod progress;
mod subtitle_calibration;
mod subtitle_choice;
mod subtitle_search;
mod transport;
mod updates;
use flexi_logger::{Cleanup, Criterion, ErrorChannel, FileSpec, Logger, LoggerHandle, Naming};
use serde::Deserialize;
use std::collections::{HashMap, HashSet};
use std::hash::{DefaultHasher, Hash, Hasher};
use std::io::{Read, Seek, SeekFrom};
use std::sync::Arc;
use std::time::{Duration, Instant};
use std::{
    path::{Path, PathBuf},
    sync::{
        Mutex,
        atomic::{AtomicU64, Ordering},
    },
};
use subtitle_search::PublicSearch;
use tauri::{Manager, State};
use tauri_plugin_dialog::DialogExt;
use tokio::sync::oneshot;
use waveflow_core::history::SavedTitle;
use waveflow_core::library::{Indexed, Listing, read_art};
use waveflow_core::subtitles::{
    Candidate, Cue, LocalSubtitle, PublicProvider, PublicSubtitle, RemoteSubtitle, SubtitleFile,
    search_folder, search_public, transcript,
};
use waveflow_core::{
    Result,
    catalog::Catalog,
    disc,
    fnos::playback::{self as fn_quality, Output, Quality, Transcode},
    player::{Chapter, Control, Player, Presentation, Snapshot, Startup},
    relay::{Opening, Relay},
    search::{DirectoryPage, DirectoryQuery, Hit},
    segments::Segment,
    sources::{Feature, Input, Item, Kind, Sidecar, Source, Target, Version, media},
};
use windows_sys::Win32::{
    Foundation::HWND,
    Foundation::{POINT, RECT},
    UI::WindowsAndMessaging::{
        CWP_SKIPINVISIBLE, ChildWindowFromPointEx, GetClientRect, GetParent, GetTopWindow,
        GetWindowRect, IsWindowVisible,
    },
    UI::WindowsAndMessaging::{
        CreateWindowExW, HWND_BOTTOM, SW_HIDE, SWP_NOACTIVATE, SWP_SHOWWINDOW, SetWindowPos,
        ShowWindow, WS_CHILD, WS_CLIPCHILDREN,
    },
};

struct Desktop {
    shader_cache: Option<PathBuf>,
    engine_init: tokio::sync::Mutex<()>,
    surface_revision: AtomicU64,
    cinema: Mutex<display::Cinema>,
    reports: progress::Queue,
    startup: Mutex<Vec<String>>,
    catalog: Arc<Catalog>,
    directory_updates: Arc<tokio::sync::Mutex<()>>,
    directory_requests: directory::Pending,
    shelf_query: Mutex<Option<oneshot::Sender<()>>>,
    season_batch: tokio::sync::watch::Sender<u64>,
    season_requests: Mutex<HashSet<(u64, String)>>,
    surface: usize,
    generation: AtomicU64,
    scraping: AtomicU64,
    openings: Arc<AtomicU64>,
    scanning: tokio::sync::watch::Sender<u64>,
    session: Mutex<Session>,
    logos: Mutex<HashMap<(String, String), Option<waveflow_core::sources::Logo>>>,
    surface_layout: Mutex<Option<SurfaceMargins>>,
    #[cfg(debug_assertions)]
    ipc: IpcMetrics,
}

#[cfg(debug_assertions)]
#[derive(Default)]
struct IpcMetrics {
    snapshot: AtomicU64,
    snapshot_ns: AtomicU64,
    surface: AtomicU64,
    surface_ns: AtomicU64,
}

#[cfg(debug_assertions)]
impl IpcMetrics {
    fn snapshot(&self, started: Instant) {
        self.snapshot.fetch_add(1, Ordering::Relaxed);
        self.snapshot_ns
            .fetch_add(started.elapsed().as_nanos() as u64, Ordering::Relaxed);
    }

    fn surface(&self, started: Instant) {
        self.surface.fetch_add(1, Ordering::Relaxed);
        self.surface_ns
            .fetch_add(started.elapsed().as_nanos() as u64, Ordering::Relaxed);
    }

    fn reset(&self) {
        for counter in [
            &self.snapshot,
            &self.snapshot_ns,
            &self.surface,
            &self.surface_ns,
        ] {
            counter.store(0, Ordering::Relaxed);
        }
    }
}

#[derive(Default, serde::Serialize)]
#[serde(rename_all = "camelCase")]
struct IpcCounters {
    snapshot: u64,
    snapshot_ns: u64,
    surface: u64,
    surface_ns: u64,
}

#[tauri::command]
fn ipc_metrics(state: State<Desktop>, reset: Option<bool>) -> IpcCounters {
    #[cfg(debug_assertions)]
    {
        let counters = IpcCounters {
            snapshot: state.ipc.snapshot.load(Ordering::Relaxed),
            snapshot_ns: state.ipc.snapshot_ns.load(Ordering::Relaxed),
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
    async fn ensure_player(&self, request: Option<u64>) -> Result<bool> {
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
    fn cancel_shelf(&self) {
        if let Ok(mut query) = self.shelf_query.lock() {
            query.take();
        }
    }

    /// 作废前次扫描，同时通知仍在等待 WebDAV 响应的任务退出。
    fn advance_scan(&self) -> u64 {
        let mut revision = 0;
        self.scanning.send_modify(|current| {
            *current += 1;
            revision = *current;
        });
        revision
    }
}

#[derive(Default)]
struct Session {
    buffer: Option<buffering::PlaybackBuffer>,
    next: Option<NextMedia>,
    transport: Option<transport::Transport>,
    tracker: Option<progress::Tracker>,
    player: Option<Player>,
    relay: Option<Relay>,
    transcode: Option<Transcode>,
    prepared_transcode: Option<(Transcode, Target)>,
    owner: Option<String>,
    media_key: String,
    local_file: Option<PathBuf>,
    preview: preview::Reader,
    sidecars: Vec<Sidecar>,
    online: HashMap<PublicProvider, PublicSearch>,
    version: Option<Version>,
    remote: Vec<RemoteSubtitle>,
    remote_revision: u64,
    files: HashMap<usize, (i32, tempfile::NamedTempFile)>,
    external: HashMap<PathBuf, i32>,
    calibrations: HashMap<i32, subtitle_calibration::Calibration>,
    pending_timelines: Vec<subtitle_calibration::Calibration>,
    bitmap_files: Vec<tempfile::NamedTempFile>,
    pending_bitmap: Vec<(PathBuf, tempfile::NamedTempFile)>,
    subtitle_choice: subtitle_choice::SubtitleChoice,
}

struct NextMedia {
    key: String,
    version: Option<String>,
    started: Instant,
    result: oneshot::Receiver<Target>,
    trigger: Option<oneshot::Sender<()>>,
    opening: oneshot::Receiver<Opening>,
}

#[derive(Debug, Deserialize, PartialEq, Eq)]
struct Bounds {
    left: i32,
    top: i32,
    width: i32,
    height: i32,
}

/// 记录原生画面相对主窗口客户区的留白，拖动窗口时无需等待渲染层重新测量。
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
struct SurfaceMargins {
    left: i32,
    top: i32,
    right: i32,
    bottom: i32,
}

impl SurfaceMargins {
    fn from_bounds(bounds: &Bounds, client: (i32, i32)) -> Self {
        Self {
            left: bounds.left,
            top: bounds.top,
            right: (client.0 - bounds.left - bounds.width).max(0),
            bottom: (client.1 - bounds.top - bounds.height).max(0),
        }
    }

    fn fit(&self, client: (i32, i32)) -> Bounds {
        Bounds {
            left: self.left,
            top: self.top,
            width: (client.0 - self.left - self.right).max(1),
            height: (client.1 - self.top - self.bottom).max(1),
        }
    }
}

fn client_size(parent: HWND) -> Option<(i32, i32)> {
    let mut rect = RECT::default();
    (unsafe { GetClientRect(parent, &mut rect) } != 0).then_some((rect.right, rect.bottom))
}

fn place_surface(handle: HWND, bounds: &Bounds) -> bool {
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
fn fit_main_surface(window: &tauri::Window, state: &Desktop) {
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
fn create_surface(parent: HWND) -> std::io::Result<usize> {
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
fn engine_path() -> Result<PathBuf> {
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
fn surface(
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

fn surface_window(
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
fn surface_visible(state: State<Desktop>) -> bool {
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
fn surface_rect(state: State<Desktop>) -> Option<[i32; 4]> {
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

/// 获取已保存来源，不提供凭据读取接口。
#[tauri::command]
fn sources(state: State<Desktop>) -> Result<Vec<Source>> {
    state.catalog.list()
}

/// 启动参数只取本地视频和蓝光入口，不自动创建来源。
fn launch_files() -> Vec<String> {
    std::env::args_os().skip(1)
        .map(PathBuf::from)
        .filter(|path| path.is_absolute() && path.components().next().is_some_and(|part| {
            matches!(part, std::path::Component::Prefix(prefix) if matches!(prefix.kind(), std::path::Prefix::Disk(_)))
        }) && (media(path) || disc::candidate(path)) && path.is_file())
        .filter_map(|path|path.into_os_string().into_string().ok())
        .collect()
}

/// 只处理本机单个拖入的原盘目录，不枚举用户的普通文件夹。
#[tauri::command]
async fn disc_entry(path: String) -> Option<String> {
    disc::directory_entry(Path::new(&path))?
        .into_os_string()
        .into_string()
        .ok()
}

/// 页面首次启动消费队列，刷新或热更新不会重复开片。
#[tauri::command]
fn startup_files(state: State<Desktop>) -> Result<Vec<String>> {
    let mut files = state.startup.lock().map_err(|_| "storage")?;
    Ok(std::mem::take(&mut *files))
}

/// 只读本机收藏与最近观看，不发起网络请求。
#[tauri::command]
async fn personal_shelf(state: State<'_, Desktop>) -> Result<Vec<SavedTitle>> {
    state.catalog.personal_shelf()
}

/// 清空本机片库观看记录，不影响收藏或远端历史。
#[tauri::command]
async fn clear_history(state: State<'_, Desktop>) -> Result<()> {
    state.cancel_shelf();
    state.catalog.clear_history()
}

/// 更新本机进度或收藏，不修改服务器观看状态。
#[tauri::command]
async fn save_title(state: State<'_, Desktop>, title: SavedTitle, remove: bool) -> Result<()> {
    state.catalog.save_title(title, remove)
}

/// 批量更新作品收藏，不改变任一文件的断点。
#[tauri::command]
async fn save_favorites(
    state: State<'_, Desktop>,
    titles: Vec<SavedTitle>,
    remove: bool,
) -> Result<()> {
    state.catalog.save_favorites(titles, remove)
}

/// 独立读取历史版本进度，避免进入目录就为每部影片读取存储。
#[tauri::command]
async fn position(
    state: State<'_, Desktop>,
    id: String,
    key: String,
    version: Option<String>,
) -> Result<Option<u32>> {
    state.catalog.position(&id, &key, version.as_deref())
}

#[derive(serde::Serialize)]
struct AddedSource {
    #[serde(flatten)]
    source: Source,
    #[serde(skip_serializing_if = "Option::is_none")]
    root: Option<Arc<Vec<Item>>>,
}

/// 持久化成功后交付已验证的媒体库入口，避免首次导航重复访问同一目录。
#[tauri::command]
async fn add_source(
    state: State<'_, Desktop>,
    input: Input,
    include_root: Option<bool>,
) -> Result<AddedSource> {
    let (source, secret) = Source::connect(input).await?;
    let root = match source.kind {
        Kind::Dlna => None,
        _ => {
            let entries = source.browse(&secret, "").await?;
            (include_root == Some(true) && source.kind.is_media_server()).then(|| Arc::new(entries))
        }
    };
    let source = state.catalog.add(source, secret)?;
    if let Some(items) = &root {
        state.advance_scan();
        cache_directory(&state, source.id.clone(), String::new(), items, None).await?;
    }
    Ok(AddedSource { source, root })
}

/// 续期时不接受前端提供的替代地址，保留设备标识和本地记录。
#[tauri::command]
async fn reconnect(
    state: State<'_, Desktop>,
    id: String,
    username: String,
    password: String,
) -> Result<()> {
    state.catalog.reconnect(&id, &username, &password).await
}

/// 仅移除当前来源时取消片库任务；旧客户端未传当前来源时沿用原取消行为。
#[tauri::command]
async fn remove_source(
    state: State<'_, Desktop>,
    id: String,
    active_id: Option<String>,
) -> Result<()> {
    let mut session = state.session.lock().map_err(|_| "storage")?;
    let current = active_id.as_ref().is_none_or(|active| active == &id);
    state.cancel_shelf();
    if current {
        state.advance_scan();
        state.scraping.fetch_add(1, Ordering::SeqCst);
    }
    if (current && session.media_key.is_empty()) || session.owner.as_deref() == Some(&id) {
        state.generation.fetch_add(1, Ordering::SeqCst);
    }
    if session.owner.as_deref() == Some(&id) {
        *session = Session::default();
    }
    state.catalog.remove(&id)
}

/// 人物作品按需读取，不触发文件扫描或覆盖真实目录快照。
#[tauri::command]
async fn person_titles(
    state: State<'_, Desktop>,
    id: String,
    person: String,
    director: bool,
) -> Result<Vec<Item>> {
    let (source, secret) = state.catalog.get(&id)?;
    source.person_titles(&secret, &person, director).await
}

/// 开始新一轮检查或取消指定批次，过期取消不能中断之后发起的检查。
#[tauri::command]
fn season_batch(state: State<'_, Desktop>, cancel: Option<u64>) -> u64 {
    let mut revision = 0;
    state.season_batch.send_if_modified(|current| {
        if cancel.is_some_and(|batch| batch != *current) {
            return false;
        }
        *current += 1;
        revision = *current;
        true
    });
    revision
}

/// 批量检查仅访问季目录；限制并发、拦截窗口重载时的重复请求并响应取消。
#[tauri::command]
async fn browse(
    state: State<'_, Desktop>,
    id: String,
    key: String,
    batch: Option<u64>,
    request: Option<String>,
) -> Result<tauri::ipc::Response> {
    browse_directory(state, id, key, batch, request, None).await
}

/// 只给未建库的前台目录开通预览通道，历史和后台调用维持原参数。
#[tauri::command]
async fn browse_first(
    state: State<'_, Desktop>,
    id: String,
    key: String,
    request: String,
    preview: tauri::ipc::Channel<Vec<Item>>,
) -> Result<tauri::ipc::Response> {
    browse_directory(state, id, key, None, Some(request), Some(preview)).await
}

/// 普通浏览和预览共享取消、分页与完整目录写入逻辑。
async fn browse_directory(
    state: State<'_, Desktop>,
    id: String,
    key: String,
    batch: Option<u64>,
    request: Option<String>,
    preview: Option<tauri::ipc::Channel<Vec<Item>>>,
) -> Result<tauri::ipc::Response> {
    let (source, secret) = state.catalog.get(&id)?;
    let windowed = request.is_some() && key.starts_with("folder:") && source.kind.is_media_server();
    let items = if let Some(batch) = batch {
        let mut check = state.season_batch.subscribe();
        if !source.kind.is_media_server() || !key.starts_with("season:") {
            return Err("invalid".into());
        }
        let request = (batch, key.clone());
        {
            let mut active = state.season_requests.lock().map_err(|_| "storage")?;
            if batch == 0 || *check.borrow() != batch {
                return Err("cancelled".into());
            }
            active.retain(|(revision, _)| *revision == batch);
            if active.len() >= 2 || !active.insert(request.clone()) {
                return Err("cancelled".into());
            }
        }
        let result = tokio::select! {
            biased;
            _ = check.changed() => Err("cancelled".into()),
            result = source.browse(&secret, &key) => result,
        };
        state
            .season_requests
            .lock()
            .map_err(|_| "storage")?
            .remove(&request);
        result?
    } else {
        state.advance_scan();
        state
            .directory_requests
            .run(Some((id.clone(), key.clone())), request, async {
                if windowed && let Some(channel) = preview {
                    return source
                        .preview_folder(&secret, &key, |entries| {
                            let _ = channel.send(entries.to_vec());
                        })
                        .await;
                }
                source.browse(&secret, &key).await
            })
            .await?
    };
    let items = Arc::new(items);
    if windowed {
        let encoded = if items.len() < 10_000 {
            Some(directory::encode(items.clone()).await?)
        } else {
            None
        };
        if encoded
            .as_ref()
            .is_none_or(|data| data.len() > 8 * 1024 * 1024)
        {
            let catalog = state.catalog.clone();
            let guard = state.directory_updates.clone().lock_owned().await;
            return tauri::async_runtime::spawn_blocking(move || {
                let _guard = guard;
                catalog.remember_directory(&id, &key, &items)?;
                let page = catalog.directory_page(&id, &key, &DirectoryQuery::default())?;
                let Some(page) = page else {
                    return encoded
                        .map(tauri::ipc::Response::new)
                        .ok_or_else(|| "storage".into());
                };
                let mut progress = items
                    .iter()
                    .filter_map(|item| {
                        let remote = item.feature.as_ref()?.remote.as_ref()?;
                        (remote.finished || remote.position >= 5)
                            .then_some((remote.updated.as_deref(), item))
                    })
                    .collect::<Vec<_>>();
                progress.sort_unstable_by(|left, right| right.0.cmp(&left.0));
                let progress = progress
                    .into_iter()
                    .take(200)
                    .map(|(_, item)| item)
                    .collect();
                let data = serde_json::to_string(&directory::LivePage { page, progress })
                    .map_err(|_| "storage")?;
                Ok(tauri::ipc::Response::new(data))
            })
            .await
            .map_err(|_| "storage")?;
        }
        cache_directory(&state, id, key, &items, batch).await?;
        return Ok(tauri::ipc::Response::new(encoded.ok_or("storage")?));
    }
    cache_directory(&state, id, key, &items, batch).await?;
    Ok(tauri::ipc::Response::new(directory::encode(items).await?))
}

/// 首次接入与日常刷新使用同一写入队列，离线快照读取仍等待已提交的写入。
async fn cache_directory(
    state: &Desktop,
    id: String,
    key: String,
    items: &Arc<Vec<Item>>,
    batch: Option<u64>,
) -> Result<()> {
    let catalog = Arc::clone(&state.catalog);
    let update = state.directory_updates.clone().lock_owned().await;
    if batch.is_some_and(|batch| *state.season_batch.borrow() != batch) {
        return Err("cancelled".into());
    }
    let directory = Arc::clone(items);
    tauri::async_runtime::spawn_blocking(move || {
        let _ = catalog.remember_directory(&id, &key, &directory);
        drop(update);
    });
    Ok(())
}

/// 在网络异常时单独读取最近一次成功的目录，绝不把离线记录当成实时进度。
#[tauri::command]
async fn directory_snapshot(
    state: State<'_, Desktop>,
    id: String,
    key: String,
) -> Result<Option<directory::Snapshot>> {
    let catalog = Arc::clone(&state.catalog);
    let guard = state.directory_updates.clone().lock_owned().await;
    tauri::async_runtime::spawn_blocking(move || {
        let _guard = guard;
        if let Some(items) = catalog.directory_snapshot(&id, &key)? {
            return Ok(Some(directory::Snapshot::Items(items)));
        }
        Ok(catalog
            .directory_page(&id, &key, &DirectoryQuery::default())?
            .map(directory::Snapshot::Page))
    })
    .await
    .map_err(|_| "storage")?
}

/// 只读已提交的目录版本，不等待后台网络和其他来源的索引写入。
#[tauri::command]
async fn directory_page(
    state: State<'_, Desktop>,
    id: String,
    key: String,
    query: DirectoryQuery,
) -> Result<Option<DirectoryPage>> {
    let catalog = state.catalog.clone();
    tauri::async_runtime::spawn_blocking(move || catalog.directory_page(&id, &key, &query))
        .await
        .map_err(|_| "storage")?
}

/// 限制可见海报的补充请求，不触发目录刷新、历史写入或自动刮削。
#[tauri::command]
async fn series_depth(state: State<'_, Desktop>, id: String, key: String) -> Result<u8> {
    static REQUESTS: tokio::sync::Semaphore = tokio::sync::Semaphore::const_new(2);
    let _permit = REQUESTS.acquire().await.map_err(|_| "cancelled")?;
    let (source, secret) = state.catalog.get(&id)?;
    source.series_depth(&secret, &key).await
}

/// 影片详情独立加载；远端暂时不可用不影响原片解析与本地断点。
#[tauri::command]
async fn item_details(
    state: State<'_, Desktop>,
    id: String,
    key: String,
    request: Option<String>,
) -> Result<(Feature, Vec<Version>)> {
    let (source, secret) = state.catalog.get(&id)?;
    state
        .directory_requests
        .run(None, request, source.item_details(&secret, &key))
        .await
}

/// 只释放当前详情页的读取任务，不影响其他来源的目录和进度读取。
#[tauri::command]
fn cancel_detail(state: State<'_, Desktop>, request: String) -> Result<()> {
    state.directory_requests.finish(None, &request)
}

/// 片库按来源拉取账户进度，不创建播放会话，也不改写本机断点。
#[tauri::command]
async fn shelf_progress(
    state: State<'_, Desktop>,
    id: String,
    keys: Vec<String>,
) -> Result<Vec<Item>> {
    let (signal, cancelled) = oneshot::channel();
    *state.shelf_query.lock().map_err(|_| "storage")? = Some(signal);
    let (source, secret) = state.catalog.get(&id)?;
    tokio::select! {
        biased;
        _ = cancelled => Err("cancelled".into()),
        result = source.shelf_progress(&secret, &keys) => result,
    }
}

/// 只读取指定来源和版本的本机断点及更新时间。
#[tauri::command]
async fn saved_progress(
    state: State<'_, Desktop>,
    id: String,
    key: String,
    version: Option<String>,
) -> Result<Option<SavedTitle>> {
    state.catalog.saved_progress(&id, &key, version.as_deref())
}

/// 阻塞线程生成 UTF-8 数组 [片库、等待毫秒、读取毫秒]，避免主线程再次序列化整座片库。
#[tauri::command]
async fn movie_library(
    state: State<'_, Desktop>,
    shared: Option<bool>,
) -> Result<tauri::ipc::Response> {
    let start = Instant::now();
    let catalog = Arc::clone(&state.catalog);
    let _ready = state.directory_updates.lock().await;
    let read = Instant::now();
    tauri::async_runtime::spawn_blocking(move || {
        let mut data = vec![b'['];
        if shared == Some(true) {
            catalog.write_shared_library(&mut data)?;
        } else {
            catalog.write_movie_library(&mut data)?;
        }
        let wait_ms = read.duration_since(start).as_millis();
        let index_ms = read.elapsed().as_millis();
        data.extend_from_slice(format!(",{wait_ms},{index_ms}]").as_bytes());
        Ok(tauri::ipc::Response::new(data))
    })
    .await
    .map_err(|_| "storage")?
}

/// 搜索只运行在本机阻塞线程，不发送检索词到 NAS 或刮削服务。
#[tauri::command]
async fn search_titles(state: State<'_, Desktop>, term: String) -> Result<Vec<Hit>> {
    let catalog = Arc::clone(&state.catalog);
    let _ready = state.directory_updates.lock().await;
    tauri::async_runtime::spawn_blocking(move || catalog.search_titles(&term))
        .await
        .map_err(|_| "storage")?
}

/// 只列出已经自选图片的作品，不暴露本机路径。
#[tauri::command]
async fn custom_art_keys(state: State<'_, Desktop>) -> Result<Vec<(String, String, bool)>> {
    let catalog = Arc::clone(&state.catalog);
    tauri::async_runtime::spawn_blocking(move || catalog.custom_art_keys())
        .await
        .map_err(|_| "storage")?
}

/// 生产环境只允许通过原生选择器指定图片，不接收前端传来的路径。
fn pick_picture(window: &tauri::WebviewWindow) -> Result<Option<PathBuf>> {
    #[cfg(debug_assertions)]
    if std::env::var_os("WAVEFLOW_E2E").is_some() {
        return Ok(std::env::var_os("WAVEFLOW_E2E_ARTWORK").map(PathBuf::from));
    }
    window
        .dialog()
        .file()
        .set_parent(window)
        .add_filter("JPEG / PNG / WebP", &["jpg", "jpeg", "png", "webp"])
        .blocking_pick_file()
        .map(|file| file.into_path().map_err(|_| "invalid".into()))
        .transpose()
}

/// 取消选择不影响旧图；撤销只移除引用。
#[tauri::command]
async fn change_art(
    window: tauri::WebviewWindow,
    state: State<'_, Desktop>,
    id: String,
    key: String,
    wide: bool,
    reset: bool,
) -> Result<bool> {
    let catalog = Arc::clone(&state.catalog);
    tauri::async_runtime::spawn_blocking(move || {
        let path = if reset {
            None
        } else {
            let Some(path) = pick_picture(&window)? else {
                return Ok(false);
            };
            Some(path)
        };
        catalog.set_custom_art(&id, &key, wide, path.as_deref())?;
        Ok(true)
    })
    .await
    .map_err(|_| "storage")?
}

/// 已绑定的作品直接从本机读图，不触发服务器登录或下载。
#[tauri::command]
async fn custom_art(
    state: State<'_, Desktop>,
    id: String,
    key: String,
    wide: bool,
) -> Result<tauri::ipc::Response> {
    let catalog = Arc::clone(&state.catalog);
    let bytes = tauri::async_runtime::spawn_blocking(move || catalog.custom_art(&id, &key, wide))
        .await
        .map_err(|_| "storage")??;
    Ok(tauri::ipc::Response::new(bytes))
}

/// 以二进制响应提供图片，避免编码为大型 JSON 或在 WebView 拼接令牌。
#[tauri::command]
async fn artwork(
    state: State<'_, Desktop>,
    id: String,
    key: String,
    wide: bool,
    tag: String,
    cached_only: Option<bool>,
) -> Result<tauri::ipc::Response> {
    let (source, secret) = state.catalog.get(&id)?;
    if matches!(source.kind, Kind::Local | Kind::Dav)
        && (tag.starts_with("tmdb:") || tag.starts_with("bgm:"))
    {
        return Ok(tauri::ipc::Response::new(
            state.catalog.metadata_image(&id, &tag, wide).await?,
        ));
    }
    if source.kind == Kind::Local {
        let bytes =
            tauri::async_runtime::spawn_blocking(move || read_art(&source.endpoint, &key, &tag))
                .await
                .map_err(|_| "storage")??;
        return Ok(tauri::ipc::Response::new(bytes));
    }
    let catalog = Arc::clone(&state.catalog);
    let lookup = (id.clone(), key.clone(), tag.clone());
    let cached = tauri::async_runtime::spawn_blocking(move || {
        catalog.cached_artwork(&lookup.0, &lookup.1, wide, &lookup.2)
    })
    .await;
    if let Ok(Ok(Some(bytes))) = cached {
        return Ok(tauri::ipc::Response::new(bytes));
    }
    if cached_only == Some(true) {
        return Err("missing".into());
    }
    let bytes = source.artwork(&secret, &key, wide, &tag).await?;
    static WRITES: tokio::sync::Semaphore = tokio::sync::Semaphore::const_new(8);
    if bytes.len() > waveflow_core::search::MAX_CACHED_ARTWORK_BYTES || tag.is_empty() {
        return Ok(tauri::ipc::Response::new(bytes));
    }
    let permit = WRITES.acquire().await.map_err(|_| "cancelled")?;
    let catalog = Arc::clone(&state.catalog);
    let image = bytes.clone();
    tauri::async_runtime::spawn_blocking(move || {
        let _ = catalog.remember_artwork(&id, &key, wide, &tag, &image);
        drop(permit);
    });
    Ok(tauri::ipc::Response::new(bytes))
}

/// 返回当前作品的艺术字标题，按字标版本缓存并复用最近一次成功结果。
#[tauri::command]
async fn title_logo(
    state: State<'_, Desktop>,
    id: String,
    key: String,
    cached_only: Option<bool>,
) -> Result<tauri::ipc::Response> {
    let cache = (id.clone(), key.clone());
    let catalog = Arc::clone(&state.catalog);
    let lookup = cache.clone();
    let saved =
        tauri::async_runtime::spawn_blocking(move || catalog.cached_logo(&lookup.0, &lookup.1))
            .await
            .map_err(|_| "storage")?
            .ok()
            .flatten();
    if cached_only == Some(true) {
        return match saved {
            Some(bytes) => Ok(tauri::ipc::Response::new(bytes)),
            None => Err("missing".into()),
        };
    }
    let (source, secret) = state.catalog.get(&id)?;
    if !source.kind.is_media_server() {
        return Err("missing".into());
    }
    let known = state
        .logos
        .lock()
        .map_err(|_| "storage")?
        .get(&cache)
        .cloned();
    let entry = match known {
        Some(entry) => entry,
        None => match source.logo_tag(&secret, &key).await {
            Ok(entry) => {
                if let Ok(mut logos) = state.logos.lock() {
                    logos.insert(cache.clone(), entry.clone());
                }
                entry
            }
            Err(error) => {
                return match saved {
                    Some(bytes) => Ok(tauri::ipc::Response::new(bytes)),
                    None => Err(error),
                };
            }
        },
    };
    let Some(logo) = entry else {
        return Err("missing".into());
    };
    let tag = format!("logo:{}", logo.tag);
    let cached = {
        let catalog = Arc::clone(&state.catalog);
        let lookup = (id.clone(), key.clone(), tag.clone());
        tauri::async_runtime::spawn_blocking(move || {
            catalog.cached_artwork(&lookup.0, &lookup.1, false, &lookup.2)
        })
        .await
    };
    if let Ok(Ok(Some(bytes))) = cached {
        return Ok(tauri::ipc::Response::new(bytes));
    }
    let bytes = source.logo(&secret, &key, &logo).await?;
    static LOGO_WRITES: tokio::sync::Semaphore = tokio::sync::Semaphore::const_new(4);
    if bytes.len() <= waveflow_core::search::MAX_CACHED_ARTWORK_BYTES {
        let permit = LOGO_WRITES.acquire().await.map_err(|_| "cancelled")?;
        let catalog = Arc::clone(&state.catalog);
        let image = bytes.clone();
        let store = (id.clone(), key.clone(), tag);
        tauri::async_runtime::spawn_blocking(move || {
            let _ = catalog.remember_artwork(&store.0, &store.1, false, &store.2, &image);
            drop(permit);
        });
    }
    Ok(tauri::ipc::Response::new(bytes))
}

/// 查询某个本地目录的授权状态；远端片库不重复刮削。
#[tauri::command]
async fn metadata_status(state: State<'_, Desktop>, id: String) -> Result<Option<&'static str>> {
    if !matches!(state.catalog.get(&id)?.0.kind, Kind::Local | Kind::Dav) {
        return Ok(None);
    }
    Ok(state.catalog.metadata_provider(&id))
}

/// 修改本机识别词时取消原刮削队列，新资料按修正后的片名匹配。
#[tauri::command]
async fn correct_title(
    state: State<'_, Desktop>,
    id: String,
    key: String,
    title: Option<String>,
    year: Option<u16>,
) -> Result<()> {
    state.scraping.fetch_add(1, Ordering::SeqCst);
    state
        .catalog
        .correct_title(&id, &key, title.as_deref(), year)
}

/// 授权限定到来源，空值撤销后续访问。
#[tauri::command]
async fn metadata_configure(
    state: State<'_, Desktop>,
    id: String,
    token: String,
    provider: Option<String>,
) -> Result<()> {
    state.scraping.fetch_add(1, Ordering::SeqCst);
    if !matches!(state.catalog.get(&id)?.0.kind, Kind::Local | Kind::Dav) {
        return Err("invalid".into());
    }
    match provider.as_deref() {
        Some("bangumi") if token.is_empty() => state.catalog.enable_bangumi(&id),
        Some("tmdb") | None => state.catalog.configure_metadata(&id, token.trim()),
        _ => Err("invalid".into()),
    }
}

/// 切换浏览上下文时中止刮削任务，已写入的缓存仍然有效。
#[tauri::command]
fn metadata_cancel(state: State<Desktop>) {
    state.scraping.fetch_add(1, Ordering::SeqCst);
}

/// 每次授权任务只读取一次片库，增量汇报计数，不向页面发送查询词。
#[tauri::command]
async fn metadata_refresh(
    state: State<'_, Desktop>,
    id: String,
    language: String,
    progress: tauri::ipc::Channel<(usize, usize, usize)>,
) -> Result<usize> {
    let revision = state.scraping.fetch_add(1, Ordering::SeqCst) + 1;
    state
        .catalog
        .scrape(
            &id,
            &language,
            || state.scraping.load(Ordering::SeqCst) == revision,
            |done, total, matched| progress.send((done, total, matched)).is_ok(),
        )
        .await
}

#[derive(Deserialize)]
#[serde(rename_all = "lowercase")]
enum CacheKind {
    Artwork,
    Subtitles,
}

/// 限定缓存类别，不接受前端路径；磁盘统计和清理都不占用界面线程。
#[tauri::command]
async fn cache_bytes(state: State<'_, Desktop>, kind: CacheKind, clear: bool) -> Result<u64> {
    let catalog = Arc::clone(&state.catalog);
    tauri::async_runtime::spawn_blocking(move || match kind {
        CacheKind::Artwork => catalog.artwork_cache_bytes(clear),
        CacheKind::Subtitles => catalog.subtitle_cache_bytes(clear),
    })
    .await
    .map_err(|_| "storage")?
}

/// 索引读取只使用本地数据库，不因共享目录暂时离线而阻塞。
#[tauri::command]
async fn indexed(state: State<'_, Desktop>, id: String) -> Result<Vec<Indexed>> {
    let catalog = Arc::clone(&state.catalog);
    tauri::async_runtime::spawn_blocking(move || catalog.cached(&id))
        .await
        .map_err(|_| "storage")?
}

/// 取消本地或 WebDAV 扫描，保留上次完整目录。
#[tauri::command]
fn scan_cancel(state: State<Desktop>) {
    state.advance_scan();
}

/// 远端按目录读取并在播放或切源时取消。
#[tauri::command]
async fn scan_dav(
    state: State<'_, Desktop>,
    id: String,
    progress: tauri::ipc::Channel<(usize, usize)>,
    silent: Option<bool>,
) -> Result<Listing> {
    let revision = state.advance_scan();
    let mut cancelled = state.scanning.subscribe();
    if *cancelled.borrow() != revision {
        return Err("cancelled".into());
    }
    tokio::select! {
        biased;
        _ = cancelled.changed() => Err("cancelled".into()),
        result = state.catalog.scan_dav(
            &id,
            || *state.scanning.borrow() == revision,
            |folders, videos| silent == Some(true) || progress.send((folders, videos)).is_ok(),
        ) => result,
    }
}

/// 文件系统遍历使用单独阻塞线程，不阻塞界面。
#[tauri::command]
async fn scan(state: State<'_, Desktop>, id: String) -> Result<Listing> {
    let revision = state.advance_scan();
    let scanning = state.scanning.subscribe();
    let catalog = Arc::clone(&state.catalog);
    tauri::async_runtime::spawn_blocking(move || {
        catalog.scan_while(&id, || *scanning.borrow() == revision)
    })
    .await
    .map_err(|_| "storage")?
}

/// 首次进入片库时在隐藏的子窗口预热渲染器，不读取媒体，也不改变当前播放代次。
#[tauri::command]
async fn prepare_player(state: State<'_, Desktop>) -> Result<()> {
    state.ensure_player(None).await.map(|_| ())
}

/// 仅在原生时钟确认本集结束后，允许当前连播队列发起一次有限预读。
#[tauri::command]
fn prime_next(state: State<'_, Desktop>, generation: u64, key: String) -> Result<()> {
    let mut session = state.session.lock().map_err(|_| "storage")?;
    if state.generation.load(Ordering::SeqCst) != generation
        || !session
            .player
            .as_mut()
            .is_some_and(|player| player.snapshot().ended)
    {
        return Err("cancelled".into());
    }
    let trigger = session
        .next
        .as_mut()
        .filter(|entry| entry.key == key && entry.started.elapsed() < Duration::from_secs(60))
        .and_then(|entry| entry.trigger.take())
        .ok_or("cancelled")?;
    trigger.send(()).map_err(|_| "cancelled".into())
}

/// 先交付播放信息，只有明确开启且进入连播倒计时才预读首段，不延迟手动切集。
#[tauri::command]
fn prefetch_next(
    state: State<'_, Desktop>,
    generation: u64,
    key: Option<String>,
    version: Option<String>,
    preload: Option<bool>,
) -> Result<()> {
    let (mut sender, result) = oneshot::channel();
    let (trigger, start) = oneshot::channel();
    let (mut deliver, opening) = oneshot::channel();
    let preload = preload.unwrap_or(false);
    let (owner, key) = {
        let mut session = state.session.lock().map_err(|_| "storage")?;
        if state.generation.load(Ordering::SeqCst) != generation {
            return Err("cancelled".into());
        }
        session.next = None;
        let Some(key) = key else {
            return Ok(());
        };
        if !key.starts_with("video:") || key == session.media_key {
            return Err("invalid".into());
        }
        let owner = session.owner.clone().ok_or("missing")?;
        session.next = Some(NextMedia {
            key: key.clone(),
            version: version.clone(),
            started: Instant::now(),
            result,
            trigger: preload.then_some(trigger),
            opening,
        });
        (owner, key)
    };
    let catalog = Arc::clone(&state.catalog);
    tauri::async_runtime::spawn(async move {
        let (source, secret) = catalog.get(&owner)?;
        if !matches!(source.kind, Kind::Fn | Kind::Emby | Kind::Jellyfin) {
            return Err("invalid".into());
        }
        let target = tokio::select! {
            biased;
            _ = sender.closed() => Err("cancelled".into()),
            _ = tokio::time::sleep(Duration::from_secs(4)) => Err("network".into()),
            target = source.resolve(&secret, &key, version.as_deref()) => target,
        }?;
        let request = match &target {
            Target::Network(request, _, _) if preload => request.try_clone(),
            _ => None,
        };
        sender.send(target).map_err(|_| "cancelled")?;
        if let Some(request) = request {
            tokio::select! {
                biased;
                _ = deliver.closed() => return Ok(()),
                _ = tokio::time::sleep(Duration::from_secs(60)) => return Ok(()),
                result = start => result.map_err(|_| "cancelled")?,
            }
            tokio::select! {
                biased;
                _ = deliver.closed() => return Ok(()),
                bytes = Opening::read(request) => {
                    if let Some(bytes) = bytes {
                        let _ = deliver.send(bytes);
                    }
                }
            }
        }
        Ok::<(), String>(())
    });
    Ok(())
}

/// 解析文件或受控的网络流，丢弃被之后的选片、停止操作取代的请求。
#[tauri::command]
async fn play(
    state: State<'_, Desktop>,
    id: Option<String>,
    key: String,
    version: Option<String>,
    hold: Option<bool>,
    prepared_for: Option<(u64, Quality)>,
    quality_from: Option<u64>,
    buffer_mib: Option<u16>,
    before_play_ms: Option<u64>,
    view_ms: Option<u64>,
    presentation: Option<Presentation>,
) -> Result<(u64, Vec<Version>, bool, bool)> {
    let started = Instant::now();
    state.cancel_shelf();
    state.advance_scan();
    state.scraping.fetch_add(1, Ordering::SeqCst);
    let waiting = Instant::now();
    let session_wait_ms;
    let (current, transcode, next, opening, timelines) = {
        let mut session = state.session.lock().map_err(|_| "storage")?;
        session_wait_ms = waiting.elapsed().as_millis() as u64;
        let switching = prepared_for
            .as_ref()
            .map(|(previous, _)| *previous)
            .or(quality_from);
        if let Some(previous) = switching {
            if previous != state.generation.load(Ordering::SeqCst)
                || session.owner != id
                || session.media_key != key
                || version.is_none()
                || session.version.as_ref().map(|entry| &entry.id) != version.as_ref()
            {
                return Err("cancelled".into());
            }
        }
        let prepared = if let Some((_, quality)) = prepared_for {
            if !session
                .prepared_transcode
                .as_ref()
                .is_some_and(|(stream, _)| stream.matches(&quality))
            {
                return Err("cancelled".into());
            }
            session.prepared_transcode.take()
        } else {
            None
        };
        state.openings.fetch_add(1, Ordering::SeqCst);
        let current = state.generation.fetch_add(1, Ordering::SeqCst) + 1;
        let next = session
            .next
            .take()
            .filter(|entry| {
                session.owner == id
                    && entry.key == key
                    && entry.version == version
                    && entry.started.elapsed() < Duration::from_secs(60)
            })
            .map(|mut entry| (entry.result.try_recv().ok(), entry.opening.try_recv().ok()))
            .unwrap_or_default();
        let timelines = if switching.is_some() {
            session.take_timelines()
        } else {
            Vec::new()
        };
        session.stop()?;
        match prepared {
            Some((stream, target)) => (current, Some(stream), Some(target), None, timelines),
            None => (current, None, next.0, next.1, timelines),
        }
    };
    let prefetched = next.is_some();
    let resolving = Instant::now();
    let target = match (&id, next) {
        (_, Some(target)) => target,
        (Some(source_id), None) => {
            let (source, secret) = state.catalog.get(source_id)?;
            source.resolve(&secret, &key, version.as_deref()).await?
        }
        (None, None) => {
            let path = Path::new(&key);
            if !path.is_absolute() || !(media(path) || disc::candidate(path)) {
                return Err("missing".into());
            }
            Target::File(key.clone())
        }
    };
    let resolve_ms = resolving.elapsed().as_millis() as u64;
    let (path, relay, sidecars, versions, pending_bitmap) = match target {
        Target::File(path) if disc::candidate(Path::new(&path)) => {
            let selected = version.clone();
            let location = tokio::task::spawn_blocking(move || {
                disc::location(Path::new(&path), selected.as_deref())
            })
            .await
            .map_err(|_| "playback")??;
            (location, None, Vec::new(), Vec::new(), Vec::new())
        }
        Target::File(path) => {
            let movie = PathBuf::from(&path);
            if !movie.is_file() {
                return Err("missing".into());
            }
            let pending = tokio::task::spawn_blocking(move || pgs::siblings(&movie))
                .await
                .unwrap_or_default();
            (path, None, Vec::new(), Vec::new(), pending)
        }
        Target::Network(request, sidecars, versions) => {
            if let Some(stream) = &transcode {
                (stream.address.clone(), None, sidecars, versions, Vec::new())
            } else {
                let relay = if prefetched {
                    Relay::with_opening(*request, opening).await?
                } else {
                    Relay::start(*request).await?
                };
                (
                    relay.address.clone(),
                    Some(relay),
                    sidecars,
                    versions,
                    Vec::new(),
                )
            }
        }
    };
    let engine_started = Instant::now();
    let engine_reused = state.ensure_player(Some(current)).await?;
    let engine_ms = engine_started.elapsed().as_millis() as u64;
    let mut session = state.session.lock().map_err(|_| "storage")?;
    if state.generation.load(Ordering::SeqCst) != current {
        return Err("cancelled".into());
    }
    let before_play_ms = before_play_ms.unwrap_or_default().min(60000);
    let timing = Startup {
        session_wait_ms,
        before_play_ms,
        view_ms: view_ms.unwrap_or_default().min(before_play_ms),
        resolve_ms,
        engine_reused,
        engine_ms,
        ..Default::default()
    };
    let player = session.player.as_mut().ok_or("engineInit")?;
    let network = relay.is_some() || transcode.is_some();
    let rate = versions
        .iter()
        .find(|entry| entry.active)
        .and_then(|entry| entry.bitrate)
        .filter(|_| transcode.is_none());
    let mut buffer = buffering::PlaybackBuffer::new(
        started,
        timing,
        network.then_some(buffer_mib.unwrap_or_default()),
        rate,
    );
    buffer.configure(player)?;
    player.configure_video(presentation.unwrap_or_default())?;
    player.open_with_pause(&path, hold.unwrap_or_default())?;
    buffer.dispatched();
    session.buffer = Some(buffer);
    session.pending_bitmap = pending_bitmap;
    session.relay = relay;
    let transcoding = transcode.is_some();
    session.transcode = transcode;
    if let Some(owner) = &id {
        session.tracker = state.reports.track(owner, &key, &versions, transcoding);
    }
    session.owner = id;
    let disc = path.starts_with("bluray://");
    session.local_file =
        (!network && !disc && !path.starts_with(r"\\")).then(|| PathBuf::from(&path));
    session.version = versions.iter().find(|entry| entry.active).cloned();
    if session.version.as_ref().map(|entry| &entry.id) == version.as_ref() {
        session.pending_timelines = timelines;
    }
    session.preview = preview::Reader::new(path);
    session.media_key = key;
    session.sidecars = sidecars;
    Ok((current, versions, transcoding, disc))
}

/// 画质请求只使用当前会话的来源与媒体标识，不接受前端指定的地址。
fn quality_context(state: &Desktop, generation: u64) -> Result<(Source, String, String, Version)> {
    let (owner, key, version) = {
        let session = state.session.lock().map_err(|_| "storage")?;
        if generation != state.generation.load(Ordering::SeqCst) {
            return Err("cancelled".into());
        }
        (
            session.owner.clone().ok_or("missing")?,
            session.media_key.clone(),
            session.version.clone().ok_or("missing")?,
        )
    };
    let (source, secret) = state.catalog.get(&owner)?;
    Ok((source, secret, key, version))
}

/// 切档前先取得并校验清单；协商失败不停止原播放，也不结束进度会话。
#[tauri::command]
async fn prepare_quality(
    state: State<'_, Desktop>,
    generation: u64,
    quality: Quality,
    stereo: bool,
    sdr: bool,
    automatic: Option<bool>,
) -> Result<()> {
    let (source, secret, key, version) = quality_context(&state, generation)?;
    if source.kind != Kind::Fn {
        return Err("invalid".into());
    }
    let target = source.resolve(&secret, &key, Some(&version.id)).await?;
    let Target::Network(_, _, versions) = &target else {
        return Err("missing".into());
    };
    let refreshed = versions
        .iter()
        .find(|entry| entry.active)
        .ok_or("missing")?;
    if refreshed.id != version.id {
        return Err("qualityIncompatible".into());
    }
    let (current, seconds, output) = {
        let mut session = state.session.lock().map_err(|_| "storage")?;
        if generation != state.generation.load(Ordering::SeqCst) {
            return Err("cancelled".into());
        }
        if automatic == Some(true) && !session.timelines_recoverable() {
            return Err("cancelled".into());
        }
        let player = session.player.as_mut().ok_or("playback")?;
        let snap = player.snapshot();
        if !snap.loaded || snap.failed || snap.seeking || !snap.position.is_finite() {
            return Err("playback".into());
        }
        let map_hdr = sdr && matches!(player.signal().transfer.as_str(), "pq" | "hlg");
        let output = Output::from_snapshot(&snap, stereo, map_hdr);
        (
            session.transcode.clone(),
            snap.position.max(0.0) as u64,
            output,
        )
    };
    let stream = fn_quality::prepare(
        &source,
        &secret,
        &key,
        fn_quality::Selection {
            previous: &version,
            refreshed,
            current: current.as_ref(),
            quality: &quality,
            seconds,
            output: &output,
        },
    )
    .await
    .inspect_err(|error| quality_warning("prepare", error))?;
    let mut session = state.session.lock().map_err(|_| "storage")?;
    if generation != state.generation.load(Ordering::SeqCst) {
        return Err("cancelled".into());
    }
    session.prepared_transcode = Some((stream, target));
    Ok(())
}

/// 只查询当前媒体的清晰度和目标码率，旧会话的结果不进入新面板。
#[tauri::command]
async fn quality_choices(state: State<'_, Desktop>, generation: u64) -> Result<Vec<Quality>> {
    let (source, secret, key, version) = quality_context(&state, generation)?;
    let choices = fn_quality::version_choices(&source, &secret, &key, &version)
        .await
        .inspect_err(|error| quality_warning("choices", error))?;
    if generation != state.generation.load(Ordering::SeqCst) {
        return Err("cancelled".into());
    }
    Ok(choices)
}

/// 画质失败只记录阶段和固定原因，不输出服务地址、影片信息或响应正文。
fn quality_warning(stage: &'static str, error: &str) {
    let reason = match error {
        "cancelled" => return,
        "qualityIncompatible" => "Incompatible",
        "qualityAuthorization" => "Denied",
        "qualityUnavailable" => "Unavailable",
        "qualityRejected" => "Rejected",
        "qualityRollback" => "Rollback",
        "network" => "Network",
        "track" => "Track",
        _ => "Protocol",
    };
    log::warn!(target: "waveflow::quality", "quality_failed {stage} {reason}");
}

/// 片段查询绑定当前播放会话；切片后拒绝返回旧时间轴。
#[tauri::command]
async fn media_segments(
    state: State<'_, Desktop>,
    generation: u64,
    community: bool,
    local: Option<bool>,
) -> Result<Vec<Segment>> {
    let (owner, key) = {
        let session = state.session.lock().map_err(|_| "storage")?;
        if generation != state.generation.load(Ordering::SeqCst) {
            return Err("cancelled".into());
        }
        (
            session.owner.clone().ok_or("missing")?,
            session.media_key.clone(),
        )
    };
    let (source, secret) = state.catalog.get(&owner)?;
    let segments = if local == Some(true) && source.kind == Kind::Local {
        let catalog = Arc::clone(&state.catalog);
        tauri::async_runtime::spawn_blocking(move || catalog.local_opening(&owner, &key))
            .await
            .map_err(|_| "storage")??
            .into_iter()
            .collect()
    } else {
        source.segments(&secret, &key, community).await?
    };
    if generation != state.generation.load(Ordering::SeqCst) {
        return Err("cancelled".into());
    }
    Ok(segments)
}

/// 仅在片库空闲时开始分析；传空来源只负责取消旧任务。
#[tauri::command]
async fn analyze_openings(state: State<'_, Desktop>, id: Option<String>) -> Result<()> {
    let serial = Arc::clone(&state.openings);
    let revision = serial.fetch_add(1, Ordering::SeqCst) + 1;
    let Some(id) = id else {
        return Ok(());
    };
    if !state
        .session
        .lock()
        .map_err(|_| "storage")?
        .media_key
        .is_empty()
    {
        return Ok(());
    }
    let catalog = Arc::clone(&state.catalog);
    tauri::async_runtime::spawn_blocking(move || {
        catalog.analyze_openings(&id, || serial.load(Ordering::SeqCst) == revision)
    })
    .await
    .map_err(|_| "storage")?
}

/// 读已有轨道清单，只有 WebDAV 才需在首帧后额外请求一次同目录文件。
#[tauri::command]
async fn source_subtitles(state: State<'_, Desktop>, generation: u64) -> Result<Vec<Sidecar>> {
    let (owner, key) = {
        let session = state.session.lock().map_err(|_| "storage")?;
        if generation != state.generation.load(Ordering::SeqCst) {
            return Err("cancelled".into());
        }
        let Some(owner) = session.owner.clone() else {
            return Ok(Vec::new());
        };
        if !session.sidecars.is_empty() {
            return Ok(session.sidecars.clone());
        }
        (owner, session.media_key.clone())
    };
    let (source, secret) = state.catalog.get(&owner)?;
    if source.kind != Kind::Dav {
        return Ok(Vec::new());
    }
    let sidecars = source.dav_subtitles(&secret, &key).await?;
    let mut session = state.session.lock().map_err(|_| "storage")?;
    if generation != state.generation.load(Ordering::SeqCst) {
        return Err("cancelled".into());
    }
    session.sidecars = sidecars.clone();
    Ok(sidecars)
}

/// 通过服务端清单索引选字幕，下载期间切片或用户改选轨道均取消旧请求。
#[tauri::command]
async fn source_subtitle_apply(
    state: State<'_, Desktop>,
    generation: u64,
    index: usize,
    automatic: bool,
    secondary: Option<bool>,
) -> Result<i32> {
    let secondary = secondary.unwrap_or_default();
    let (owner, sidecar, choice) = {
        let mut session = state.session.lock().map_err(|_| "storage")?;
        if generation != state.generation.load(Ordering::SeqCst) {
            return Err("cancelled".into());
        }
        let sidecar = session.sidecars.get(index).ok_or("invalid")?.clone();
        let choice = session.subtitle_choice.begin(automatic)?;
        if let Some(&(track, _)) = session.files.get(&index) {
            let action = if secondary {
                Control::SecondarySubtitle(track)
            } else {
                Control::Subtitle(track)
            };
            session.control_track(action)?;
            return Ok(track);
        }
        (session.owner.clone().ok_or("missing")?, sidecar, choice)
    };
    let (source, secret) = state.catalog.get(&owner)?;
    let file = source.materialize(&secret, &sidecar).await?;
    let mut session = state.session.lock().map_err(|_| "storage")?;
    if generation != state.generation.load(Ordering::SeqCst)
        || !session.subtitle_choice.current(choice)
    {
        return Err("cancelled".into());
    }
    let player = session.player.as_mut().ok_or("playback")?;
    let path = file.path().to_str().ok_or("storage")?;
    let track = if secondary {
        player.attach_secondary(path, &sidecar.title, &sidecar.lang)?
    } else {
        player.attach_named(path, &sidecar.title, &sidecar.lang)?
    };
    session.files.insert(index, (track, file));
    session.restore_timeline(track, &sidecar.title, &sidecar.lang, secondary);
    Ok(track)
}

/// 本地指纹仅用于复用该剪辑的个人字幕评价，远端按来源与版本隔离，不额外拉流。
fn review_key(path: Option<&Path>, fallback: u64) -> String {
    let sample = || -> Option<u64> {
        let path = path?;
        let mut file = std::fs::File::open(path).ok()?;
        let meta = file.metadata().ok()?;
        if !meta.is_file() || meta.len() < 131072 {
            return None;
        }
        let mut hash = DefaultHasher::new();
        meta.len().hash(&mut hash);
        let mut bytes = vec![0u8; 65536];
        for offset in [0, meta.len() / 2 - 32768, meta.len() - 65536] {
            file.seek(SeekFrom::Start(offset)).ok()?;
            file.read_exact(&mut bytes).ok()?;
            hash.write(&bytes);
        }
        Some(hash.finish())
    };
    match sample() {
        Some(value) => format!("file:{value:016x}"),
        None => format!("item:{fallback:016x}"),
    }
}

/// 同文件改名不丢评价，片长和文件大小相同而中段不同的剪辑不能互相影响。
#[test]
fn review_key_tracks_cuts() {
    let dir = tempfile::tempdir().unwrap();
    let first = dir.path().join("first.mkv");
    let renamed = dir.path().join("renamed.mkv");
    let mut bytes = vec![0u8; 400000];
    std::fs::write(&first, &bytes).unwrap();
    let original = review_key(Some(&first), 1);
    std::fs::rename(&first, &renamed).unwrap();
    assert_eq!(review_key(Some(&renamed), 2), original);
    bytes[200000] = 1;
    std::fs::write(&first, bytes).unwrap();
    assert_ne!(review_key(Some(&first), 1), original);
    assert_ne!(review_key(None, 1), review_key(None, 2));
}

/// 只读取已经打开的影片，前端不能传路径或获得采样内容。
#[tauri::command]
async fn subtitle_review_key(state: State<'_, Desktop>, generation: u64) -> Result<String> {
    let (path, fallback) = {
        let session = state.session.lock().map_err(|_| "storage")?;
        if generation != state.generation.load(Ordering::SeqCst) || session.media_key.is_empty() {
            return Err("cancelled".into());
        }
        let mut hash = DefaultHasher::new();
        session.owner.hash(&mut hash);
        session.media_key.hash(&mut hash);
        session
            .version
            .as_ref()
            .map(|item| &item.id)
            .hash(&mut hash);
        (session.local_file.clone(), hash.finish())
    };
    let key = tauri::async_runtime::spawn_blocking(move || review_key(path.as_deref(), fallback))
        .await
        .map_err(|_| "storage")?;
    if generation != state.generation.load(Ordering::SeqCst) {
        return Err("cancelled".into());
    }
    Ok(key)
}

/// 以当前会话绑定的影片与版本查询服务器，语言切换和换片均使延迟结果失效。
#[tauri::command]
async fn remote_subtitles(
    state: State<'_, Desktop>,
    generation: u64,
    language: String,
) -> Result<Vec<RemoteSubtitle>> {
    let (owner, key, version, revision) = {
        let mut session = state.session.lock().map_err(|_| "storage")?;
        if generation != state.generation.load(Ordering::SeqCst) {
            return Err("cancelled".into());
        }
        session.remote_revision += 1;
        session.remote.clear();
        (
            session.owner.clone().ok_or("missing")?,
            session.media_key.clone(),
            session.version.as_ref().ok_or("missing")?.id.clone(),
            session.remote_revision,
        )
    };
    let (source, secret) = state.catalog.get(&owner)?;
    let entries = source
        .remote_subtitles(&secret, &key, &version, &language)
        .await?;
    let mut session = state.session.lock().map_err(|_| "storage")?;
    if generation != state.generation.load(Ordering::SeqCst) || session.remote_revision != revision
    {
        return Err("cancelled".into());
    }
    session.remote.clone_from(&entries);
    Ok(entries)
}

/// 原名仅用于本机比较，不把影片详情、剧集标识或服务地址交给第三方。
#[tauri::command]
async fn original_title(state: State<'_, Desktop>, generation: u64) -> Result<String> {
    let (owner, key) = {
        let session = state.session.lock().map_err(|_| "storage")?;
        if generation != state.generation.load(Ordering::SeqCst) {
            return Err("cancelled".into());
        }
        (
            session.owner.clone().ok_or("missing")?,
            session.media_key.clone(),
        )
    };
    let (source, secret) = state.catalog.get(&owner)?;
    source.original_title(&secret, &key).await
}

/// 仅使后台匹配失效，不能覆盖已经挂载的手选字幕。
#[tauri::command]
fn cancel_auto_subtitle(state: State<'_, Desktop>, generation: u64) -> Result<()> {
    let mut session = state.session.lock().map_err(|_| "storage")?;
    if generation == state.generation.load(Ordering::SeqCst) {
        session.subtitle_choice.cancel_auto();
    }
    Ok(())
}

/// 公开字幕服务仅接收用户确认过的关键词，切片后丢弃旧候选。
#[tauri::command]
async fn public_subtitles(
    provider: PublicProvider,
    state: State<'_, Desktop>,
    generation: u64,
    query: String,
    episode: Option<(u16, u16)>,
    request: Option<String>,
) -> Result<(String, Vec<PublicSubtitle>, bool)> {
    let manual = provider == PublicProvider::Xunlei && request.is_some();
    let (revision, broken) = {
        let mut session = state.session.lock().map_err(|_| "storage")?;
        if generation != state.generation.load(Ordering::SeqCst) {
            return Err("cancelled".into());
        }
        let search = session.online.entry(provider).or_default();
        (search.begin(request), search.broken.clone())
    };
    let (title, mut entries) = tokio::time::timeout(
        Duration::from_secs(12),
        search_public(provider, &query, episode),
    )
    .await
    .map_err(|_| "network")??;
    entries.retain(|entry| !broken.contains(entry.content_key()));
    let waiting = if manual {
        state.catalog.inspection_batch(&entries)
    } else {
        Vec::new()
    };
    let mut session = state.session.lock().map_err(|_| "storage")?;
    let search = session.online.get_mut(&provider).ok_or("cancelled")?;
    if generation != state.generation.load(Ordering::SeqCst) || search.revision != revision {
        return Err("cancelled".into());
    }
    let (visible, pending) = search.publish(entries, waiting);
    Ok((title, visible, pending))
}

/// 仅返回服务配置状态，敏感值保存在系统凭据中。
#[tauri::command]
async fn subtitle_available(state: State<'_, Desktop>) -> Result<bool> {
    Ok(state.catalog.assrt_available())
}

/// 更新或移除当前账号的字幕服务密钥。
#[tauri::command]
async fn subtitle_configure(state: State<'_, Desktop>, token: String) -> Result<()> {
    state.catalog.configure_assrt(token.trim())
}

/// 在阻塞线程访问本地字幕库，绝不把目录或关键词转发给在线服务。
#[tauri::command]
async fn local_subtitles(
    directory: PathBuf,
    query: String,
    episode: Option<(u16, u16)>,
) -> Result<Vec<LocalSubtitle>> {
    tauri::async_runtime::spawn_blocking(move || search_folder(&directory, &query, episode))
        .await
        .map_err(|_| "storage")?
}

/// 查询字幕候选，不自动提交影片路径或服务器信息。
#[tauri::command]
async fn subtitle_search(state: State<'_, Desktop>, query: String) -> Result<Vec<Candidate>> {
    state.catalog.search_assrt(&query).await
}

/// 只将可用的文本字幕文件暴露给前端。
#[tauri::command]
async fn subtitle_files(state: State<'_, Desktop>, id: u64) -> Result<Vec<SubtitleFile>> {
    state.catalog.assrt_files(id).await
}

/// 预览和实际加载共用同一份候选校验和缓存，预览不参与选轨竞争。
async fn subtitle_file(
    state: &Desktop,
    id: u64,
    index: usize,
    name: &str,
    generation: u64,
    restore: bool,
    automatic: Option<bool>,
    provider: Option<String>,
    request: Option<&str>,
) -> Result<(u64, PathBuf, Option<u64>)> {
    let remote = provider.as_deref() == Some("remote");
    let public = match provider.as_deref() {
        Some("open") => Some(PublicProvider::Open),
        Some("xunlei") => Some(PublicProvider::Xunlei),
        Some("remote") | None => None,
        _ => return Err("invalid".into()),
    };
    let (choice, candidate, server) = {
        let mut session = state.session.lock().map_err(|_| "storage")?;
        if generation != state.generation.load(Ordering::SeqCst) {
            return Err("cancelled".into());
        }
        let candidate = if let Some(provider) = public
            && !restore
        {
            let search = session.online.get(&provider).ok_or("missing")?;
            if provider == PublicProvider::Xunlei && !search.matches(request) {
                return Err("cancelled".into());
            }
            Some((
                provider,
                search.revision,
                PublicSubtitle::download_candidates(&search.entries, id, name)?,
            ))
        } else {
            None
        };
        let server = if remote && !restore {
            let hit = session
                .remote
                .iter()
                .find(|item| item.id == id && item.name == name)
                .ok_or("missing")?;
            Some((session.owner.clone().ok_or("missing")?, hit.clone()))
        } else {
            None
        };
        let choice = automatic
            .map(|auto| session.subtitle_choice.begin(restore || auto))
            .transpose()?;
        (choice, candidate, server)
    };
    let mut applied_id = id;
    let file = match (server, candidate, public, restore) {
        (Some((owner, entry)), _, _, _) => state.catalog.download_remote(&owner, &entry).await?,
        (_, Some((provider, revision, entries)), _, _) => {
            let mut broken = HashSet::new();
            let result = state.catalog.download_public(&entries, &mut broken).await;
            if provider == PublicProvider::Xunlei {
                let mut session = state.session.lock().map_err(|_| "storage")?;
                let search = session.online.get_mut(&provider).ok_or("cancelled")?;
                if generation != state.generation.load(Ordering::SeqCst)
                    || search.revision != revision
                {
                    return Err("cancelled".into());
                }
                search.reject(broken);
            }
            let (file, actual_id) = result?;
            applied_id = actual_id;
            file
        }
        (_, _, None, true) if remote => state.catalog.cached_remote(id, name)?,
        (_, _, Some(provider), true) => state.catalog.cached_public(provider, id, name)?,
        (_, _, None, true) => state.catalog.cached_assrt(id, index, name)?,
        (_, _, None, false) => state.catalog.download_assrt(id, index, name).await?,
        _ => return Err("invalid".into()),
    };
    Ok((applied_id, file, choice))
}

/// 解析操作不占用会话锁，返回前丢弃上一集的结果。
async fn read_dialogue(
    state: &Desktop,
    generation: u64,
    file: PathBuf,
    language: String,
) -> Result<Vec<Cue>> {
    let result = tauri::async_runtime::spawn_blocking(move || transcript(&file, &language))
        .await
        .map_err(|_| "storage")?;
    if generation != state.generation.load(Ordering::SeqCst) {
        return Err("cancelled".into());
    }
    result
}

/// 只允许按当前会话的轨道编号读取已挂载的文本字幕。
#[tauri::command]
async fn subtitle_dialogue(
    state: State<'_, Desktop>,
    generation: u64,
    track: i32,
    language: String,
) -> Result<Vec<Cue>> {
    let file = {
        let session = state.session.lock().map_err(|_| "storage")?;
        if generation != state.generation.load(Ordering::SeqCst) {
            return Err("cancelled".into());
        }
        session.dialogue_path(track)?
    };
    read_dialogue(&state, generation, file, language).await
}

/// 仅在用户明确选择预览时下载候选，不挂载、不改变当前选轨或偏好。
#[tauri::command]
async fn subtitle_preview(
    state: State<'_, Desktop>,
    generation: u64,
    id: u64,
    index: usize,
    name: String,
    provider: Option<String>,
    language: String,
    request: Option<String>,
) -> Result<(u64, Vec<Cue>)> {
    let (actual, file, _) = subtitle_file(
        &state,
        id,
        index,
        &name,
        generation,
        false,
        None,
        provider,
        request.as_deref(),
    )
    .await?;
    Ok((
        actual,
        read_dialogue(&state, generation, file, language).await?,
    ))
}

/// 下载期间发生切片则只保留缓存，绝不将旧字幕挂到新影片。
#[tauri::command]
async fn subtitle_apply(
    state: State<'_, Desktop>,
    id: u64,
    index: usize,
    name: String,
    generation: u64,
    cached_only: Option<bool>,
    automatic: Option<bool>,
    provider: Option<String>,
    request: Option<String>,
) -> Result<(u64, i32)> {
    let (applied_id, file, choice) = subtitle_file(
        &state,
        id,
        index,
        &name,
        generation,
        cached_only == Some(true),
        Some(automatic.unwrap_or_default()),
        provider,
        request.as_deref(),
    )
    .await?;
    let mut session = state.session.lock().map_err(|_| "storage")?;
    if generation != state.generation.load(Ordering::SeqCst)
        || !session.subtitle_choice.current(choice.ok_or("cancelled")?)
        || request.as_deref().is_some_and(|request| {
            !session
                .online
                .get(&PublicProvider::Xunlei)
                .is_some_and(|search| search.matches(Some(request)))
        })
    {
        return Err("cancelled".into());
    }
    let track = session.select_file(&file, &name)?;
    Ok((applied_id, track))
}

impl Session {
    /// 停止前只采样一次，同时提供给本机和服务器，不等待下一轮界面轮询。
    fn stop(&mut self) -> Result<Option<progress::Clock>> {
        let previous = std::mem::take(self);
        let Some(mut player) = previous.player else {
            return Ok(None);
        };
        let mut clock = None;
        if !previous.media_key.is_empty() {
            let mut status = player.snapshot();
            status.network = previous.relay.is_some() || previous.transcode.is_some();
            status.stale_opening = previous.relay.as_ref().is_some_and(Relay::stale_opening);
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
    fn select_file(&mut self, file: &Path, title: &str) -> Result<i32> {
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

/// 图片目录和唯一文件名由原生端决定，不允许页面传入写入路径；失败清理空文件。
#[tauri::command]
async fn capture_frame(
    app: tauri::AppHandle,
    state: State<'_, Desktop>,
    generation: u64,
) -> Result<()> {
    let folder = if cfg!(debug_assertions) && std::env::var_os("WAVEFLOW_E2E").is_some() {
        std::env::temp_dir().join(format!("WaveFlow-test-{}", std::process::id()))
    } else {
        app.path().picture_dir().map_err(|_| "storage")?
    }
    .join("WaveFlow");
    std::fs::create_dir_all(&folder).map_err(|_| "storage")?;
    let stamp = std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map_err(|_| "storage")?
        .as_millis();
    let path = tempfile::Builder::new()
        .prefix(&format!("WaveFlow-{stamp}-"))
        .suffix(".jpg")
        .tempfile_in(folder)
        .map_err(|_| "storage")?
        .into_temp_path();
    {
        let session = state.session.lock().map_err(|_| "storage")?;
        if generation != state.generation.load(Ordering::SeqCst) {
            return Err("cancelled".into());
        }
        session
            .player
            .as_ref()
            .ok_or("playback")?
            .export_frame(&path)?;
    }
    if std::fs::metadata(&path).map_err(|_| "storage")?.len() == 0 {
        return Err("storage".into());
    }
    path.keep().map_err(|_| "storage")?;
    Ok(())
}

/// 起播无法核对断点或断流重开时，撤销旧会话；正常重开不记异常。
#[tauri::command]
fn retire_progress(
    state: State<'_, Desktop>,
    generation: u64,
    resume_unavailable: Option<bool>,
) -> Result<()> {
    let mut session = state.session.lock().map_err(|_| "storage")?;
    if generation != state.generation.load(Ordering::SeqCst) {
        return Err("cancelled".into());
    }
    if let Some(tracker) = session.tracker.take() {
        if resume_unavailable == Some(true) {
            tracker.block_resume();
        }
        tracker.retire();
    }
    Ok(())
}

/// 所有控制动作由 Rust 白名单校验，停止时清理流和媒体状态。
#[tauri::command]
async fn control(
    state: State<'_, Desktop>,
    action: Control,
    generation: Option<u64>,
    restore: Option<bool>,
) -> Result<Option<progress::Clock>> {
    let mut session = state.session.lock().map_err(|_| "storage")?;
    if generation.is_some_and(|id| id != state.generation.load(Ordering::SeqCst)) {
        return Err("cancelled".into());
    }
    if matches!(action, Control::Stop) {
        state.generation.fetch_add(1, Ordering::SeqCst);
        return session.stop();
    }
    if let Control::RemoveSubtitle(track) = action {
        if generation.is_none() {
            return Err("invalid".into());
        }
        session.control_track(action)?;
        session.subtitle_choice.begin(false)?;
        session.external.retain(|_, id| *id != track);
        session.files.retain(|_, (id, _)| *id != track);
        return Ok(None);
    }
    if matches!(action, Control::Subtitle(_)) {
        session.subtitle_choice.begin(restore == Some(true))?;
    }
    if matches!(action, Control::SecondarySubtitle(_)) {
        session.subtitle_choice.cancel_pending();
    }
    session.control_track(action)?;
    Ok(None)
}

/// 仅从用户选取的本地字幕文件挂载轨道。
#[tauri::command]
async fn attach(
    state: State<'_, Desktop>,
    path: String,
    generation: Option<u64>,
    restore: Option<bool>,
) -> Result<i32> {
    let file = Path::new(&path);
    let ext = file
        .extension()
        .and_then(|value| value.to_str())
        .unwrap_or_default()
        .to_lowercase();
    if !file.is_absolute()
        || !file.is_file()
        || !matches!(ext.as_str(), "srt" | "ass" | "ssa" | "vtt" | "sup" | "idx")
    {
        return Err("invalid".into());
    }
    let name = file
        .file_name()
        .and_then(|name| name.to_str())
        .ok_or("invalid")?;
    let (revision, choice) = {
        let mut session = state.session.lock().map_err(|_| "storage")?;
        let revision = state.generation.load(Ordering::SeqCst);
        if generation.is_some_and(|id| id != revision) {
            return Err("cancelled".into());
        }
        let choice = session.subtitle_choice.begin(restore == Some(true))?;
        if ext != "sup" || session.external.contains_key(file) {
            return session.select_file(file, name);
        }
        (revision, choice)
    };
    let original = file.to_owned();
    let prepared = tokio::task::spawn_blocking(move || pgs::prepare(&original))
        .await
        .map_err(|_| "storage")?;
    let mut session = state.session.lock().map_err(|_| "storage")?;
    if revision != state.generation.load(Ordering::SeqCst)
        || !session.subtitle_choice.current(choice)
    {
        return Err("cancelled".into());
    }
    let Ok(indexed) = prepared else {
        return session.select_file(file, name);
    };
    let Ok(track) = session.select_file(indexed.path(), name) else {
        return session.select_file(file, name);
    };
    session.external.insert(file.to_owned(), track);
    session.bitmap_files.push(indexed);
    Ok(track)
}

/// 只在本地原盘就绪时取一次内核目录，不参与远程版本或清晰度协商。
#[tauri::command]
async fn disc_playlists(state: State<'_, Desktop>, generation: u64) -> Result<Vec<Version>> {
    let session = state.session.lock().map_err(|_| "storage")?;
    if generation != state.generation.load(Ordering::SeqCst) {
        return Err("cancelled".into());
    }
    Ok(session.player.as_ref().ok_or("playback")?.disc_playlists())
}

/// 章节仅在当前代次准备好后读取，不缓存上一部影片的目录。
#[tauri::command]
async fn chapters(state: State<'_, Desktop>, generation: u64) -> Result<Vec<Chapter>> {
    let session = state.session.lock().map_err(|_| "storage")?;
    if generation != state.generation.load(Ordering::SeqCst) {
        return Err("cancelled".into());
    }
    Ok(session.player.as_ref().ok_or("playback")?.chapters())
}

/// 返回当前引擎可用的音频输出端点，切片后不能从旧菜单修改新实例。
#[tauri::command]
async fn audio_devices(
    state: State<'_, Desktop>,
    generation: Option<u64>,
) -> Result<(String, Vec<(String, String)>)> {
    let session = state.session.lock().map_err(|_| "storage")?;
    if generation.is_some_and(|id| state.generation.load(Ordering::SeqCst) != id) {
        return Err("cancelled".into());
    }
    Ok(session.player.as_ref().ok_or("playback")?.audio_devices())
}

/// 测试与 UI 共用相同状态，不为测试伪造解码数据。
#[tauri::command]
async fn snapshot(
    state: State<'_, Desktop>,
    opening: Option<bool>,
    target_ready: Option<u64>,
    details: Option<bool>,
    display_info: Option<bool>,
    sync_generation: Option<u64>,
    seeked: Option<bool>,
) -> Result<Snapshot> {
    #[cfg(debug_assertions)]
    let started = Instant::now();
    let result = snapshot_state(
        &state,
        opening,
        target_ready,
        details,
        display_info,
        sync_generation,
        seeked,
    );
    #[cfg(debug_assertions)]
    state.ipc.snapshot(started);
    result
}

fn snapshot_state(
    state: &Desktop,
    opening: Option<bool>,
    target_ready: Option<u64>,
    details: Option<bool>,
    display_info: Option<bool>,
    sync_generation: Option<u64>,
    seeked: Option<bool>,
) -> Result<Snapshot> {
    let mut session = state.session.lock().map_err(|_| "storage")?;
    if session.media_key.is_empty() {
        return Ok(Snapshot::default());
    }
    let mut status = session
        .player
        .as_mut()
        .map(Player::snapshot)
        .unwrap_or_default();
    if status.loaded && !session.pending_bitmap.is_empty() {
        for (original, indexed) in std::mem::take(&mut session.pending_bitmap) {
            let player = session.player.as_mut().ok_or("playback")?;
            if let Ok(id) = player.index_sidecar(&original, indexed.path()) {
                session.external.insert(original, id);
                session.bitmap_files.push(indexed);
            }
        }
        status = session.player.as_mut().ok_or("playback")?.snapshot();
    }
    session.project_subtitles(&mut status);
    if details == Some(true) && status.loaded {
        status.signal = session.player.as_ref().map(Player::signal);
    }
    if opening == Some(true) && status.loaded && status.signal.is_none() {
        status.source_fps = session.player.as_ref().and_then(Player::source_fps);
    }
    status.network = session.relay.is_some() || session.transcode.is_some();
    let ready = target_ready == Some(state.generation.load(Ordering::SeqCst));
    let Session {
        buffer,
        player,
        relay,
        ..
    } = &mut *session;
    if let (Some(buffer), Some(player)) = (buffer, player) {
        buffer.observe(
            player,
            &mut status,
            ready,
            relay.as_ref().and_then(Relay::first_byte_ms),
        );
    }
    if session
        .transcode
        .as_ref()
        .is_some_and(|stream| stream.exceeds_profile(&status))
    {
        status.failed = true;
        return Ok(status);
    }
    if session.relay.as_ref().is_some_and(Relay::stale_opening) {
        status.stale_opening = true;
        return Ok(status);
    }
    if let Some(signal) = status.signal.as_mut() {
        signal.transcoding = session.transcode.is_some();
        signal.network |= session.relay.is_some() || signal.transcoding;
    }
    if sync_generation == Some(state.generation.load(Ordering::SeqCst)) {
        if let Some(tracker) = session.tracker.as_mut() {
            tracker.observe(&mut status, seeked.unwrap_or(false));
        } else {
            status.sync_failed = true;
        }
    }
    drop(session);
    if display_info == Some(true)
        && let Some(signal) = &mut status.signal
    {
        signal.display_hdr = display::color(state.surface);
    }
    Ok(status)
}

#[derive(Debug, Deserialize)]
#[serde(rename_all = "camelCase")]
enum BackgroundTask {
    Metadata,
    Scan,
    Subtitles,
}

/// 前端仅上报失败任务类型，禁止用户路径、片名和服务器响应进入日志。
#[tauri::command]
fn background_failure(reason: BackgroundTask) {
    log::warn!(target: "waveflow::background", "background_failed {reason:?}");
}

/// 仅记录指定模块异常，限制本机日志容量；日志目录不可用时仍正常启动。
fn local_logger(dir: &Path) -> Option<LoggerHandle> {
    let file = FileSpec::default()
        .directory(dir.join("logs"))
        .basename("waveflow");
    let filter = "off,waveflow::progress=warn,waveflow::background=warn,waveflow::quality=warn,waveflow::updates=warn";
    Logger::try_with_str(filter)
        .ok()?
        .log_to_file(file)
        .append()
        .rotate(
            Criterion::Size(512 * 1024),
            Naming::Numbers,
            Cleanup::KeepLogFiles(2),
        )
        .format(|writer, now, record| {
            write!(
                writer,
                "{} {} {}",
                now.format("%Y-%m-%d %H:%M:%S"),
                record.level(),
                record.args()
            )
        })
        .error_channel(ErrorChannel::DevNull)
        .start()
        .ok()
}

/// 注册唯一桌面窗口与核心服务，测试模式仅在调试构建生效。
fn main() {
    tauri::Builder::default()
        .plugin(tauri_plugin_dialog::init())
        .plugin(tauri_plugin_updater::Builder::new().build())
        .manage(updates::Pending::default())
        .on_page_load(|webview, payload| {
            if webview.label() == "main"
                && matches!(payload.event(), tauri::webview::PageLoadEvent::Started)
                && let Some(state) = webview.try_state::<Desktop>()
            {
                state.surface_revision.fetch_add(1, Ordering::SeqCst);
                picture_in_picture::reset(webview, &state);
                display::clear(webview);
                state.cancel_shelf();
                state.advance_scan();
                state.scraping.fetch_add(1, Ordering::SeqCst);
                season_batch(state.clone(), None);
                state.generation.fetch_add(1, Ordering::SeqCst);
                if let Ok(mut layout) = state.surface_layout.lock() {
                    *layout = None;
                }
                unsafe { ShowWindow(state.surface as HWND, SW_HIDE) };
                if let Ok(mut session) = state.session.lock() {
                    let old = std::mem::take(&mut *session);
                    drop(session);
                    tauri::async_runtime::spawn_blocking(move || drop(old));
                }
                if state.startup.lock().is_ok_and(|files| !files.is_empty()) {
                    let handle = webview.app_handle().clone();
                    tauri::async_runtime::spawn(async move {
                        let _ = handle.state::<Desktop>().ensure_player(None).await;
                    });
                }
            }
        })
        .on_window_event(|window, event| {
            if window.label() == "pip" {
                picture_in_picture::handle_event(window, event);
                return;
            }
            if matches!(
                event,
                tauri::WindowEvent::Resized(_) | tauri::WindowEvent::ScaleFactorChanged { .. }
            ) && let Some(state) = window.try_state::<Desktop>()
            {
                fit_main_surface(window, &state);
            }
            if matches!(
                event,
                tauri::WindowEvent::Focused(false)
                    | tauri::WindowEvent::CloseRequested { .. }
                    | tauri::WindowEvent::Destroyed
            ) {
                display::clear(window);
            }
            if matches!(event, tauri::WindowEvent::Destroyed)
                && let Some(pip) = window.get_webview_window("pip")
            {
                let _ = pip.destroy();
            }
            if matches!(event, tauri::WindowEvent::CloseRequested { .. })
                && let Some(state) = window.try_state::<Desktop>()
            {
                state.surface_revision.fetch_add(1, Ordering::SeqCst);
                state.cancel_shelf();
                state.advance_scan();
                season_batch(state.clone(), None);
                state.generation.fetch_add(1, Ordering::SeqCst);
                if let Ok(mut session) = state.session.lock() {
                    let _ = session.stop();
                    *session = Session::default();
                }
                state.reports.flush();
                if cfg!(debug_assertions)
                    && std::env::var_os("WAVEFLOW_E2E").is_some()
                    && !(directory::test_session().is_some()
                        && std::env::temp_dir().join("keep-catalog").is_file())
                {
                    if let Ok(entries) = state.catalog.list() {
                        for entry in entries {
                            let _ = state.catalog.remove(&entry.id);
                        }
                    }
                    let _ = state.catalog.configure_assrt("");
                }
            }
        })
        .setup(|app| {
            let window = app
                .get_webview_window("main")
                .ok_or("main window missing")?;
            let surface = create_surface(window.hwnd()?.0)?;
            app.get_webview("main")
                .ok_or("main webview missing")?
                .set_background_color(Some(tauri::window::Color(0, 0, 0, 0)))?;
            let mut dir = app.path().app_data_dir()?;
            let mut cache = app.path().app_cache_dir().ok();
            let mut service = "WaveFlow".to_owned();
            if cfg!(debug_assertions) && std::env::var_os("WAVEFLOW_E2E").is_some() {
                service = directory::test_session()
                    .unwrap_or_else(|| format!("WaveFlow-test-{}", std::process::id()));
                dir = std::env::temp_dir().join(&service);
                cache = Some(
                    std::env::var_os("WAVEFLOW_TEST_CACHE")
                        .map(PathBuf::from)
                        .unwrap_or_else(|| dir.clone()),
                );
            }
            if let Some(logger) = local_logger(&dir) {
                app.manage(logger);
            }
            let catalog = Arc::new(Catalog::open(dir, service)?);
            app.manage(Desktop {
                shader_cache: cache.map(|root| root.join("mpv-shaders")),
                engine_init: tokio::sync::Mutex::new(()),
                surface_revision: AtomicU64::new(0),
                cinema: Mutex::default(),
                startup: Mutex::new(launch_files()),
                reports: progress::Queue::new(Arc::clone(&catalog)),
                catalog,
                directory_updates: Arc::default(),
                directory_requests: directory::Pending::default(),
                shelf_query: Mutex::default(),
                season_batch: tokio::sync::watch::channel(0).0,
                season_requests: Mutex::default(),
                surface,
                generation: AtomicU64::new(0),
                scraping: AtomicU64::new(0),
                scanning: tokio::sync::watch::channel(0).0,
                openings: Arc::new(AtomicU64::new(0)),
                session: Mutex::new(Session::default()),
                logos: Mutex::default(),
                surface_layout: Mutex::new(None),
                #[cfg(debug_assertions)]
                ipc: IpcMetrics::default(),
            });
            Ok(())
        })
        .invoke_handler(tauri::generate_handler![
            display::cinema,
            background_failure,
            updates::check_update,
            updates::install_update,
            updates::restore_update,
            prepare_player,
            transport::system_media,
            startup_files,
            disc_entry,
            personal_shelf,
            clear_history,
            save_title,
            save_favorites,
            position,
            item_details,
            cancel_detail,
            shelf_progress,
            person_titles,
            season_batch,
            series_depth,
            saved_progress,
            metadata_status,
            correct_title,
            metadata_cancel,
            metadata_configure,
            metadata_refresh,
            source_subtitles,
            media_segments,
            analyze_openings,
            source_subtitle_apply,
            artwork,
            title_logo,
            custom_art_keys,
            change_art,
            custom_art,
            indexed,
            cache_bytes,
            scan,
            scan_cancel,
            scan_dav,
            local_subtitles,
            subtitle_available,
            public_subtitles,
            subtitle_search::checked_subtitles,
            subtitle_search::cancel_subtitle_search,
            cancel_auto_subtitle,
            original_title,
            remote_subtitles,
            subtitle_configure,
            subtitle_search,
            subtitle_files,
            subtitle_apply,
            subtitle_dialogue,
            subtitle_calibration::subtitle_calibrate,
            subtitle_preview,
            subtitle_review_key,
            sources,
            add_source,
            reconnect,
            remove_source,
            browse,
            directory_snapshot,
            browse_first,
            directory_page,
            search_titles,
            movie_library,
            play,
            quality_choices,
            prepare_quality,
            prefetch_next,
            prime_next,
            retire_progress,
            capture_frame,
            control,
            attach,
            preview::preview_frame,
            audio_devices,
            chapters,
            disc_playlists,
            snapshot,
            surface,
            picture_in_picture::picture_in_picture,
            surface_visible,
            surface_rect,
            ipc_metrics
        ])
        .run(tauri::generate_context!())
        .expect("WaveFlow startup failed");
}

#[cfg(test)]
mod tests {
    use super::{Bounds, SurfaceMargins};

    fn bounds(left: i32, top: i32, width: i32, height: i32) -> Bounds {
        Bounds {
            left,
            top,
            width,
            height,
        }
    }

    #[test]
    fn surface_margins_follow_client_resize() {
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
    fn surface_margins_preserve_offset_and_clamp_tiny_client() {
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
    fn surface_margins_clamp_bounds_outside_client() {
        let oversized = bounds(0, 0, 1200, 800);
        let margins = SurfaceMargins::from_bounds(&oversized, (1000, 600));
        assert_eq!(margins.right, 0);
        assert_eq!(margins.bottom, 0);
        assert_eq!(margins.fit((1280, 720)), bounds(0, 0, 1280, 720));
    }
}
