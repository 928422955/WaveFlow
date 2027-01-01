use crate::directory_cmds::cache_directory;
use crate::*;

#[tauri::command]
pub(crate) async fn discover_media_servers() -> Result<Vec<(String, String)>> {
    waveflow_core::sources::discovery::media_servers().await
}

#[tauri::command]
pub(crate) async fn biography(
    state: State<'_, Desktop>,
    id: String,
    person: String,
) -> Result<serde_json::Value> {
    let (source, secret) = state.catalog.get(&id)?;
    source.biography(&secret, &person).await
}

#[tauri::command]
pub(crate) async fn mark_watched(state: State<'_, Desktop>, titles: Vec<SavedTitle>) -> Result<()> {
    state.catalog.mark_watched(titles)
}

/// 获取已保存来源，不提供凭据读取接口。
#[tauri::command]
pub(crate) fn sources(state: State<Desktop>) -> Result<Vec<Source>> {
    state.catalog.list()
}

/// 启动参数只取本地视频和蓝光入口，不自动创建来源。
pub(crate) fn launch_files() -> Vec<String> {
    let cwd = std::env::current_dir().unwrap_or_default();
    desktop_shell::launch_media(std::env::args_os().skip(1).map(|arg| cwd.join(arg)))
}

/// 只处理本机单个拖入的原盘目录，不枚举用户的普通文件夹。
#[tauri::command]
pub(crate) async fn disc_entry(path: String) -> Option<String> {
    disc::directory_entry(Path::new(&path))?
        .into_os_string()
        .into_string()
        .ok()
}

/// 页面首次启动消费队列，刷新或热更新不会重复开片。
#[tauri::command]
pub(crate) fn startup_files(state: State<desktop_shell::LaunchQueue>) -> Result<Vec<String>> {
    let mut files = state.0.lock().map_err(|_| "storage")?;
    Ok(std::mem::take(&mut *files))
}

/// 只读本机收藏与最近观看，不发起网络请求。
#[tauri::command]
pub(crate) async fn personal_shelf(state: State<'_, Desktop>) -> Result<Vec<SavedTitle>> {
    state.catalog.personal_shelf()
}

/// 清空本机片库观看记录，不影响收藏或远端历史。
#[tauri::command]
pub(crate) async fn clear_history(state: State<'_, Desktop>) -> Result<()> {
    state.cancel_shelf();
    state.catalog.clear_history()
}

/// 更新本机进度或收藏，不修改服务器观看状态。
#[tauri::command]
pub(crate) async fn save_title(
    state: State<'_, Desktop>,
    title: SavedTitle,
    remove: bool,
) -> Result<()> {
    state.catalog.save_title(title, remove)
}

/// 批量更新作品收藏，不改变任一文件的断点。
#[tauri::command]
pub(crate) async fn save_favorites(
    state: State<'_, Desktop>,
    titles: Vec<SavedTitle>,
    remove: bool,
) -> Result<()> {
    state.catalog.save_favorites(titles, remove)
}

/// 独立读取历史版本进度，避免进入目录就为每部影片读取存储。
#[tauri::command]
pub(crate) async fn position(
    state: State<'_, Desktop>,
    id: String,
    key: String,
    version: Option<String>,
) -> Result<Option<u32>> {
    state.catalog.position(&id, &key, version.as_deref())
}

#[derive(serde::Serialize)]
pub(crate) struct AddedSource {
    #[serde(flatten)]
    source: Source,
    #[serde(skip_serializing_if = "Option::is_none")]
    root: Option<Arc<Vec<Item>>>,
}

/// 持久化成功后交付已验证的媒体库入口，避免首次导航重复访问同一目录。
#[tauri::command]
pub(crate) async fn add_source(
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
pub(crate) async fn reconnect(
    state: State<'_, Desktop>,
    id: String,
    username: String,
    password: String,
) -> Result<()> {
    state.catalog.reconnect(&id, &username, &password).await
}

/// 仅移除当前来源时取消片库任务；旧客户端未传当前来源时沿用原取消行为。
#[tauri::command]
pub(crate) async fn remove_source(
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
pub(crate) async fn person_titles(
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
pub(crate) fn season_batch(state: State<'_, Desktop>, cancel: Option<u64>) -> u64 {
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
