#![cfg_attr(not(debug_assertions), windows_subsystem = "windows")]

#[cfg(all(test, windows))]
mod fn_progress_test;
mod preview;
mod progress;
mod transport;
mod updates;
use serde::Deserialize;
use std::collections::HashMap;
use std::sync::Arc;
use std::{
    path::{Path, PathBuf},
    sync::{
        Mutex,
        atomic::{AtomicU64, Ordering},
    },
};
use tauri::{Manager, State};
use waveflow_core::history::SavedTitle;
use waveflow_core::library::{Indexed, Listing, read_art};
use waveflow_core::subtitles::{
    Candidate, LocalSubtitle, PublicProvider, PublicSubtitle, RemoteSubtitle, SubtitleFile,
    search_folder, search_public,
};
use waveflow_core::{
    Result,
    catalog::Catalog,
    fn_quality::{self, Quality, Transcode},
    player::{Chapter, Control, Player, Snapshot},
    relay::Relay,
    search::Hit,
    segments::Segment,
    sources::{Feature, Input, Item, Kind, Sidecar, Source, Target, Version, media},
};
use windows_sys::Win32::{
    Foundation::HWND,
    Foundation::{POINT, RECT},
    UI::WindowsAndMessaging::{
        CWP_SKIPINVISIBLE, ChildWindowFromPointEx, GetClientRect, GetParent, GetTopWindow,
        IsWindowVisible,
    },
    UI::WindowsAndMessaging::{
        CreateWindowExW, HWND_BOTTOM, SW_HIDE, SWP_NOACTIVATE, SWP_SHOWWINDOW, SetWindowPos,
        ShowWindow, WS_CHILD, WS_CLIPCHILDREN,
    },
};

struct Desktop {
    reports: progress::Queue,
    startup: Mutex<Vec<String>>,
    catalog: Arc<Catalog>,
    directory_updates: Arc<tokio::sync::Mutex<()>>,
    surface: usize,
    generation: AtomicU64,
    scraping: AtomicU64,
    scanning: AtomicU64,
    session: Mutex<Session>,
}

#[derive(Default)]
struct PublicSearch {
    revision: u64,
    entries: Vec<PublicSubtitle>,
}

#[derive(Default)]
struct Session {
    transport: Option<transport::Transport>,
    tracker: Option<progress::Tracker>,
    player: Option<Player>,
    relay: Option<Relay>,
    transcode: Option<Transcode>,
    prepared_transcode: Option<Transcode>,
    owner: Option<String>,
    media_key: String,
    preview: preview::Reader,
    sidecars: Vec<Sidecar>,
    online: HashMap<PublicProvider, PublicSearch>,
    version: Option<String>,
    remote: Vec<RemoteSubtitle>,
    remote_revision: u64,
    files: HashMap<usize, (i32, tempfile::NamedTempFile)>,
    external: HashMap<PathBuf, i32>,
    subtitle_choice: u64,
}

#[derive(Deserialize)]
struct Bounds {
    left: i32,
    top: i32,
    width: i32,
    height: i32,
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
fn surface(state: State<Desktop>, bounds: Option<Bounds>) -> Result<()> {
    let handle = state.surface as HWND;
    unsafe {
        if let Some(rect) = bounds {
            if SetWindowPos(
                handle,
                HWND_BOTTOM,
                rect.left,
                rect.top,
                rect.width.max(1),
                rect.height.max(1),
                SWP_NOACTIVATE | SWP_SHOWWINDOW,
            ) == 0
            {
                return Err("surface".into());
            }
        } else {
            ShowWindow(handle, SW_HIDE);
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

/// 获取已保存来源，不提供凭据读取接口。
#[tauri::command]
fn sources(state: State<Desktop>) -> Result<Vec<Source>> {
    state.catalog.list()
}

/// 启动参数只取盘符绝对路径的视频；跳过网址、网络路径、选项和目录，不自动创建来源。
fn launch_files() -> Vec<String> {
    std::env::args_os().skip(1)
        .map(PathBuf::from)
        .filter(|path| path.is_absolute() && path.components().next().is_some_and(|part| {
            matches!(part, std::path::Component::Prefix(prefix) if matches!(prefix.kind(), std::path::Prefix::Disk(_)))
        }) && media(path) && path.is_file())
        .filter_map(|path|path.into_os_string().into_string().ok())
        .collect()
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
    state.catalog.clear_history()
}

/// 更新本机进度或收藏，不修改服务器观看状态。
#[tauri::command]
async fn save_title(state: State<'_, Desktop>, title: SavedTitle, remove: bool) -> Result<()> {
    state.catalog.save_title(title, remove)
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

/// 先确认根目录可访问，再持久化来源。
#[tauri::command]
async fn add_source(state: State<'_, Desktop>, input: Input) -> Result<Source> {
    let (source, secret) = Source::connect(input).await?;
    source.browse(&secret, "").await?;
    state.catalog.add(source, secret)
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
    if current {
        state.scanning.fetch_add(1, Ordering::SeqCst);
        state.scraping.fetch_add(1, Ordering::SeqCst);
    }
    if current || session.owner.as_deref() == Some(&id) {
        state.generation.fetch_add(1, Ordering::SeqCst);
    }
    if session.owner.as_deref() == Some(&id) {
        *session = Session::default();
    }
    state.catalog.remove(&id)
}

/// 每次浏览都以来源 ID 校验归属，不在不同服务器间共享令牌。
#[tauri::command]
async fn browse(state: State<'_, Desktop>, id: String, key: String) -> Result<Arc<Vec<Item>>> {
    state.scanning.fetch_add(1, Ordering::SeqCst);
    let (source, secret) = state.catalog.get(&id)?;
    let items = Arc::new(source.browse(&secret, &key).await?);
    let catalog = Arc::clone(&state.catalog);
    let update = state.directory_updates.clone().lock_owned().await;
    let directory = Arc::clone(&items);
    tauri::async_runtime::spawn_blocking(move || {
        let _ = catalog.remember_directory(&id, &key, &directory);
        drop(update);
    });
    Ok(items)
}

/// 在网络异常时单独读取最近一次成功的目录，绝不把离线记录当成实时进度。
#[tauri::command]
async fn directory_snapshot(
    state: State<'_, Desktop>,
    id: String,
    key: String,
) -> Result<Option<Vec<Item>>> {
    let catalog = Arc::clone(&state.catalog);
    let guard = state.directory_updates.clone().lock_owned().await;
    tauri::async_runtime::spawn_blocking(move || {
        let _guard = guard;
        catalog.directory_snapshot(&id, &key)
    })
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
) -> Result<(Feature, Vec<Version>)> {
    let (source, secret) = state.catalog.get(&id)?;
    source.item_details(&secret, &key).await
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

/// 搜索只运行在本机阻塞线程，不发送检索词到 NAS 或刮削服务。
#[tauri::command]
async fn search_titles(state: State<'_, Desktop>, term: String) -> Result<Vec<Hit>> {
    let catalog = Arc::clone(&state.catalog);
    let _ready = state.directory_updates.lock().await;
    tauri::async_runtime::spawn_blocking(move || catalog.search_titles(&term))
        .await
        .map_err(|_| "storage")?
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
    if matches!(source.kind, Kind::Local | Kind::Dav) && tag.starts_with("tmdb:") {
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
    let catalog = Arc::clone(&state.catalog);
    let bytes = tauri::async_runtime::spawn_blocking(move || {
        let _ = catalog.remember_artwork(&id, &key, wide, &tag, &bytes);
        bytes
    })
    .await
    .map_err(|_| "storage")?;
    Ok(tauri::ipc::Response::new(bytes))
}

/// 查询某个本地目录的授权状态；远端片库不重复刮削。
#[tauri::command]
async fn metadata_status(state: State<'_, Desktop>, id: String) -> Result<bool> {
    Ok(
        matches!(state.catalog.get(&id)?.0.kind, Kind::Local | Kind::Dav)
            && state.catalog.metadata_enabled(&id),
    )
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
async fn metadata_configure(state: State<'_, Desktop>, id: String, token: String) -> Result<()> {
    state.scraping.fetch_add(1, Ordering::SeqCst);
    if !matches!(state.catalog.get(&id)?.0.kind, Kind::Local | Kind::Dav) {
        return Err("invalid".into());
    }
    state.catalog.configure_metadata(&id, token.trim())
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

/// 索引读取只使用本地数据库，不因共享目录暂时离线而阻塞。
#[tauri::command]
async fn indexed(state: State<'_, Desktop>, id: String) -> Result<Vec<Indexed>> {
    let catalog = Arc::clone(&state.catalog);
    tauri::async_runtime::spawn_blocking(move || catalog.cached(&id))
        .await
        .map_err(|_| "storage")?
}

/// 用户暂停 WebDAV 扫描时不提交半成品，保留上次完整目录。
#[tauri::command]
fn scan_cancel(state: State<Desktop>) {
    state.scanning.fetch_add(1, Ordering::SeqCst);
}

/// 远端按目录读取并在播放或切源时取消。
#[tauri::command]
async fn scan_dav(
    state: State<'_, Desktop>,
    id: String,
    progress: tauri::ipc::Channel<(usize, usize)>,
) -> Result<Listing> {
    let revision = state.scanning.fetch_add(1, Ordering::SeqCst) + 1;
    state
        .catalog
        .scan_dav(
            &id,
            || state.scanning.load(Ordering::SeqCst) == revision,
            |folders, videos| progress.send((folders, videos)).is_ok(),
        )
        .await
}

/// 文件系统遍历使用单独阻塞线程，不阻塞界面。
#[tauri::command]
async fn scan(state: State<'_, Desktop>, id: String) -> Result<Listing> {
    state.scanning.fetch_add(1, Ordering::SeqCst);
    let catalog = Arc::clone(&state.catalog);
    tauri::async_runtime::spawn_blocking(move || catalog.scan(&id))
        .await
        .map_err(|_| "storage")?
}

/// 首次进入片库时在隐藏的子窗口预热渲染器，不读取媒体，也不改变当前播放代次。
#[tauri::command]
async fn prepare_player(state: State<'_, Desktop>) -> Result<()> {
    let mut session = state.session.lock().map_err(|_| "storage")?;
    if session.player.is_none() {
        session.player = Some(Player::new(&engine_path()?, Some(state.surface))?);
    }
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
    prepared_for: Option<u64>,
) -> Result<(u64, Vec<Version>, bool)> {
    state.scanning.fetch_add(1, Ordering::SeqCst);
    state.scraping.fetch_add(1, Ordering::SeqCst);
    let (current, transcode) = {
        let mut session = state.session.lock().map_err(|_| "storage")?;
        let prepared = if let Some(previous) = prepared_for {
            if previous != state.generation.load(Ordering::SeqCst)
                || session.owner != id
                || session.media_key != key
                || session.version != version
            {
                return Err("cancelled".into());
            }
            Some(session.prepared_transcode.take().ok_or("cancelled")?)
        } else {
            None
        };
        let current = state.generation.fetch_add(1, Ordering::SeqCst) + 1;
        session.stop()?;
        (current, prepared)
    };
    let target = match &id {
        Some(source_id) => {
            let (source, secret) = state.catalog.get(source_id)?;
            source.resolve(&secret, &key, version.as_deref()).await?
        }
        None => {
            let path = Path::new(&key);
            if !path.is_absolute() || !media(path) || !path.is_file() {
                return Err("missing".into());
            }
            Target::File(key.clone())
        }
    };
    let (path, relay, sidecars, versions) = match target {
        Target::File(path) => (path, None, Vec::new(), Vec::new()),
        Target::Network(request, sidecars, versions) => {
            if let Some(stream) = &transcode {
                (stream.address.clone(), None, sidecars, versions)
            } else {
                let relay = Relay::start(*request).await?;
                (relay.address.clone(), Some(relay), sidecars, versions)
            }
        }
    };
    let mut session = state.session.lock().map_err(|_| "storage")?;
    if state.generation.load(Ordering::SeqCst) != current {
        return Err("cancelled".into());
    }
    if session.player.is_none() {
        session.player = Some(Player::new(&engine_path()?, Some(state.surface))?);
    }
    session
        .player
        .as_mut()
        .ok_or("engineInit")?
        .open_with_pause(&path, hold.unwrap_or_default())?;
    session.relay = relay;
    let transcoding = transcode.is_some();
    session.transcode = transcode;
    if let Some(owner) = &id {
        session.tracker = state.reports.track(owner, &key, &versions, transcoding);
    }
    session.owner = id;
    session.version = versions
        .iter()
        .find(|entry| entry.active)
        .map(|entry| entry.id.clone());
    session.preview = preview::Reader::new(path);
    session.media_key = key;
    session.sidecars = sidecars;
    Ok((current, versions, transcoding))
}

/// 画质请求只使用当前会话的来源与媒体标识，不接受前端指定的地址。
fn quality_context(state: &Desktop, generation: u64) -> Result<(Source, String, String)> {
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
    Ok((source, secret, key))
}

/// 切档前先取得并校验清单；协商失败不停止原播放，也不结束进度会话。
#[tauri::command]
async fn prepare_quality(
    state: State<'_, Desktop>,
    generation: u64,
    quality: Quality,
) -> Result<()> {
    let (source, secret, key) = quality_context(&state, generation)?;
    let stream = fn_quality::start(&source, &secret, &key, &quality).await?;
    let mut session = state.session.lock().map_err(|_| "storage")?;
    if generation != state.generation.load(Ordering::SeqCst) {
        return Err("cancelled".into());
    }
    session.prepared_transcode = Some(stream);
    Ok(())
}

/// 只查询当前媒体的清晰度和目标码率，旧会话的结果不进入新面板。
#[tauri::command]
async fn quality_choices(state: State<'_, Desktop>, generation: u64) -> Result<Vec<Quality>> {
    let (source, secret, key) = quality_context(&state, generation)?;
    let choices = fn_quality::choices(&source, &secret, &key).await?;
    if generation != state.generation.load(Ordering::SeqCst) {
        return Err("cancelled".into());
    }
    Ok(choices)
}

/// 片段查询绑定当前播放会话；切片后拒绝返回旧时间轴。
#[tauri::command]
async fn media_segments(
    state: State<'_, Desktop>,
    generation: u64,
    community: bool,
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
    let segments = source.segments(&secret, &key, community).await?;
    if generation != state.generation.load(Ordering::SeqCst) {
        return Err("cancelled".into());
    }
    Ok(segments)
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
) -> Result<i32> {
    let (owner, sidecar, choice) = {
        let mut session = state.session.lock().map_err(|_| "storage")?;
        if generation != state.generation.load(Ordering::SeqCst)
            || (automatic && session.subtitle_choice > 0)
        {
            return Err("cancelled".into());
        }
        let sidecar = session.sidecars.get(index).ok_or("invalid")?.clone();
        session.subtitle_choice += 1;
        if let Some(&(track, _)) = session.files.get(&index) {
            session
                .player
                .as_mut()
                .ok_or("playback")?
                .control(Control::Subtitle(track))?;
            return Ok(track);
        }
        (
            session.owner.clone().ok_or("missing")?,
            sidecar,
            session.subtitle_choice,
        )
    };
    let (source, secret) = state.catalog.get(&owner)?;
    let file = source.materialize(&secret, &sidecar).await?;
    let mut session = state.session.lock().map_err(|_| "storage")?;
    if generation != state.generation.load(Ordering::SeqCst) || choice != session.subtitle_choice {
        return Err("cancelled".into());
    }
    let track = session.player.as_mut().ok_or("playback")?.attach_named(
        file.path().to_str().ok_or("storage")?,
        &sidecar.title,
        &sidecar.lang,
    )?;
    session.files.insert(index, (track, file));
    Ok(track)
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
            session.version.clone().ok_or("missing")?,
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
        session.subtitle_choice += 1;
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
) -> Result<(String, Vec<PublicSubtitle>)> {
    let revision = {
        let mut session = state.session.lock().map_err(|_| "storage")?;
        if generation != state.generation.load(Ordering::SeqCst) {
            return Err("cancelled".into());
        }
        let search = session.online.entry(provider).or_default();
        search.entries.clear();
        search.revision += 1;
        search.revision
    };
    let (title, entries) = search_public(provider, &query, episode).await?;
    let mut session = state.session.lock().map_err(|_| "storage")?;
    let search = session.online.get_mut(&provider).ok_or("cancelled")?;
    if generation != state.generation.load(Ordering::SeqCst) || search.revision != revision {
        return Err("cancelled".into());
    }
    search.entries.clone_from(&entries);
    Ok((title, entries))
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
) -> Result<u64> {
    let remote = provider.as_deref() == Some("remote");
    let public = match provider.as_deref() {
        Some("open") => Some(PublicProvider::Open),
        Some("xunlei") => Some(PublicProvider::Xunlei),
        Some("remote") | None => None,
        _ => return Err("invalid".into()),
    };
    let restore = cached_only == Some(true);
    let (choice, candidate, server) = {
        let mut session = state.session.lock().map_err(|_| "storage")?;
        if generation != state.generation.load(Ordering::SeqCst)
            || ((restore || automatic == Some(true)) && session.subtitle_choice > 0)
        {
            return Err("cancelled".into());
        }
        let candidate = if let Some(provider) = public
            && !restore
        {
            let search = session.online.get(&provider).ok_or("missing")?;
            Some(PublicSubtitle::download_candidates(
                &search.entries,
                id,
                &name,
            )?)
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
        session.subtitle_choice += 1;
        (session.subtitle_choice, candidate, server)
    };
    let mut applied_id = id;
    let file = match (server, candidate, public, restore) {
        (Some((owner, entry)), _, _, _) => state.catalog.download_remote(&owner, &entry).await?,
        (_, Some(entries), _, _) => {
            let (file, actual_id) = state.catalog.download_public(&entries).await?;
            applied_id = actual_id;
            file
        }
        (_, _, None, true) if remote => state.catalog.cached_remote(id, &name)?,
        (_, _, Some(provider), true) => state.catalog.cached_public(provider, id, &name)?,
        (_, _, None, true) => state.catalog.cached_assrt(id, index, &name)?,
        (_, _, None, false) => state.catalog.download_assrt(id, index, &name).await?,
        _ => return Err("invalid".into()),
    };
    let mut session = state.session.lock().map_err(|_| "storage")?;
    if generation != state.generation.load(Ordering::SeqCst) || session.subtitle_choice != choice {
        return Err("cancelled".into());
    }
    session.select_file(&file, &name)?;
    Ok(applied_id)
}

impl Session {
    /// 停止当前媒体并清空所有来源数据，只保留绑定同一原生窗口的空闲引擎。
    fn stop(&mut self) -> Result<()> {
        let mut previous = std::mem::take(self);
        let Some(mut player) = previous.player else {
            return Ok(());
        };
        if !previous.media_key.is_empty() {
            if let Some(tracker) = previous.tracker.as_mut() {
                tracker.finish(&player.snapshot());
            }
            player.control(Control::Stop)?;
        }
        self.player = Some(player);
        Ok(())
    }

    /// 同一会话反复选择本地或已缓存的字幕时只切换轨道，不重复挂载。
    fn select_file(&mut self, file: &Path, title: &str) -> Result<()> {
        let player = self.player.as_mut().ok_or("playback")?;
        if let Some(&track) = self.external.get(file) {
            return player.control(Control::Subtitle(track));
        }
        let track = player.attach_named(file.to_str().ok_or("invalid")?, title, "")?;
        self.external.insert(file.to_owned(), track);
        Ok(())
    }
}

/// 所有控制动作由 Rust 白名单校验，停止时清理流和媒体状态。
#[tauri::command]
async fn control(
    state: State<'_, Desktop>,
    action: Control,
    generation: Option<u64>,
) -> Result<()> {
    let mut session = state.session.lock().map_err(|_| "storage")?;
    if generation.is_some_and(|id| id != state.generation.load(Ordering::SeqCst)) {
        return Err("cancelled".into());
    }
    if matches!(action, Control::Stop) {
        state.generation.fetch_add(1, Ordering::SeqCst);
        return session.stop();
    }
    if matches!(action, Control::Subtitle(_)) {
        session.subtitle_choice += 1;
    }
    session.player.as_mut().ok_or("playback")?.control(action)
}

/// 仅从用户选取的本地字幕文件挂载轨道。
#[tauri::command]
async fn attach(state: State<'_, Desktop>, path: String, generation: Option<u64>) -> Result<()> {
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
    let mut session = state.session.lock().map_err(|_| "storage")?;
    if generation.is_some_and(|id| id != state.generation.load(Ordering::SeqCst)) {
        return Err("cancelled".into());
    }
    session.subtitle_choice += 1;
    let name = file
        .file_name()
        .and_then(|name| name.to_str())
        .ok_or("invalid")?;
    session.select_file(file, name)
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
    generation: u64,
) -> Result<(String, Vec<(String, String)>)> {
    let session = state.session.lock().map_err(|_| "storage")?;
    if state.generation.load(Ordering::SeqCst) != generation {
        return Err("cancelled".into());
    }
    Ok(session.player.as_ref().ok_or("playback")?.audio_devices())
}

/// 测试与 UI 共用相同状态，不为测试伪造解码数据。
#[tauri::command]
async fn snapshot(
    state: State<'_, Desktop>,
    details: Option<bool>,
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
        .map(|player| {
            let mut status = player.snapshot();
            if details == Some(true) && status.loaded {
                status.signal = Some(player.signal());
            }
            status
        })
        .unwrap_or_default();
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
    Ok(status)
}

/// 注册唯一桌面窗口与核心服务，测试模式仅在调试构建生效。
fn main() {
    tauri::Builder::default()
        .plugin(tauri_plugin_dialog::init())
        .plugin(tauri_plugin_updater::Builder::new().build())
        .manage(updates::Pending::default())
        .on_page_load(|webview, payload| {
            if matches!(payload.event(), tauri::webview::PageLoadEvent::Started)
                && let Some(state) = webview.try_state::<Desktop>()
            {
                state.scanning.fetch_add(1, Ordering::SeqCst);
                state.scraping.fetch_add(1, Ordering::SeqCst);
                state.generation.fetch_add(1, Ordering::SeqCst);
                unsafe { ShowWindow(state.surface as HWND, SW_HIDE) };
                if let Ok(mut session) = state.session.lock() {
                    let old = std::mem::take(&mut *session);
                    drop(session);
                    tauri::async_runtime::spawn_blocking(move || drop(old));
                }
            }
        })
        .on_window_event(|window, event| {
            if matches!(event, tauri::WindowEvent::CloseRequested { .. })
                && let Some(state) = window.try_state::<Desktop>()
            {
                state.generation.fetch_add(1, Ordering::SeqCst);
                if let Ok(mut session) = state.session.lock() {
                    let _ = session.stop();
                    *session = Session::default();
                }
                state.reports.flush();
                if cfg!(debug_assertions) && std::env::var_os("WAVEFLOW_E2E").is_some() {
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
            let mut service = "WaveFlow".to_owned();
            if cfg!(debug_assertions) && std::env::var_os("WAVEFLOW_E2E").is_some() {
                service = format!("WaveFlow-test-{}", std::process::id());
                dir = std::env::temp_dir().join(&service);
            }
            let catalog = Arc::new(Catalog::open(dir, service)?);
            app.manage(Desktop {
                startup: Mutex::new(launch_files()),
                reports: progress::Queue::new(Arc::clone(&catalog)),
                catalog,
                directory_updates: Arc::default(),
                surface,
                generation: AtomicU64::new(0),
                scraping: AtomicU64::new(0),
                scanning: AtomicU64::new(0),
                session: Mutex::new(Session::default()),
            });
            Ok(())
        })
        .invoke_handler(tauri::generate_handler![
            updates::check_update,
            updates::install_update,
            updates::restore_update,
            prepare_player,
            transport::system_media,
            startup_files,
            personal_shelf,
            clear_history,
            save_title,
            position,
            item_details,
            series_depth,
            saved_progress,
            metadata_status,
            correct_title,
            metadata_cancel,
            metadata_configure,
            metadata_refresh,
            source_subtitles,
            media_segments,
            source_subtitle_apply,
            artwork,
            indexed,
            scan,
            scan_cancel,
            scan_dav,
            local_subtitles,
            subtitle_available,
            public_subtitles,
            cancel_auto_subtitle,
            original_title,
            remote_subtitles,
            subtitle_configure,
            subtitle_search,
            subtitle_files,
            subtitle_apply,
            sources,
            add_source,
            reconnect,
            remove_source,
            browse,
            directory_snapshot,
            search_titles,
            play,
            quality_choices,
            prepare_quality,
            control,
            attach,
            preview::preview_frame,
            audio_devices,
            chapters,
            snapshot,
            surface,
            surface_visible
        ])
        .run(tauri::generate_context!())
        .expect("WaveFlow startup failed");
}
