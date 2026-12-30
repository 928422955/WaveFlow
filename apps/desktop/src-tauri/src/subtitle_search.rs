use super::{Desktop, PublicProvider, PublicSubtitle, Result, Session, State};
use reqwest::Url;
use std::{collections::HashSet, sync::atomic::Ordering};
use tokio::sync::oneshot;
use waveflow_core::subtitles::inspect_subtitles;

#[derive(Default)]
pub(super) struct PublicSearch {
    pub revision: u64,
    pub entries: Vec<PublicSubtitle>,
    pub broken: HashSet<Url>,
    request: Option<String>,
    waiting: Vec<PublicSubtitle>,
    cancel: Option<oneshot::Sender<()>>,
    version: u64,
}

impl PublicSearch {
    /// 新搜索只清空候选和检查任务，确定损坏的完整地址保留到播放会话结束。
    pub fn begin(&mut self, request: Option<String>) -> u64 {
        self.cancel = None;
        self.entries.clear();
        self.waiting.clear();
        self.request = request;
        self.revision += 1;
        self.version = 0;
        self.revision
    }

    /// 自动匹配不携带面板标识，不能借用另一轮手动搜索的结果。
    pub fn matches(&self, request: Option<&str>) -> bool {
        self.request.as_deref() == request
    }

    /// 待检项仅在列表暂缓，完整候选仍可参与用户主动触发的同版本回退。
    pub fn publish(
        &mut self,
        entries: Vec<PublicSubtitle>,
        waiting: Vec<PublicSubtitle>,
    ) -> (Vec<PublicSubtitle>, bool) {
        self.entries = entries;
        self.waiting = waiting;
        (self.visible(), !self.waiting.is_empty())
    }

    /// 按完整地址排除单份文件，不使用文件名或截断的缓存编号。
    pub fn reject(&mut self, broken: HashSet<Url>) {
        if broken.is_empty() {
            return;
        }
        self.broken.extend(broken);
        self.entries
            .retain(|entry| !self.broken.contains(entry.content_key()));
        self.version += 1;
    }

    /// 快照只取当前可见的原始候选，由渲染层统一做跨来源聚合。
    fn visible(&self) -> Vec<PublicSubtitle> {
        self.entries
            .iter()
            .filter(|entry| {
                !self
                    .waiting
                    .iter()
                    .any(|pending| pending.content_key() == entry.content_key())
            })
            .cloned()
            .collect()
    }
}

/// 只有同一集、同一轮手动搜索能读取或更新迅雷列表。
fn current<'a>(
    session: &'a mut Session,
    state: &Desktop,
    generation: u64,
    request: &str,
) -> Result<&'a mut PublicSearch> {
    if generation != state.generation.load(Ordering::SeqCst) {
        return Err("cancelled".into());
    }
    session
        .online
        .get_mut(&PublicProvider::Xunlei)
        .filter(|search| search.matches(Some(request)))
        .ok_or_else(|| "cancelled".into())
}

/// 改词或退出时释放在途请求，迟到的关闭事件不影响下一次搜索。
#[tauri::command]
pub(super) fn cancel_subtitle_search(
    state: State<'_, Desktop>,
    generation: u64,
    request: String,
) -> Result<()> {
    let mut session = state.session.lock().map_err(|_| "storage")?;
    if let Ok(search) = current(&mut session, &state, generation, &request) {
        search.begin(None);
    }
    Ok(())
}

/// 首批返回后才发起一次有界预检；预览和应用后只读快照，不重复联网。
#[tauri::command]
pub(super) async fn checked_subtitles(
    state: State<'_, Desktop>,
    generation: u64,
    request: String,
    inspect: bool,
) -> Result<(u64, Vec<PublicSubtitle>)> {
    let (revision, waiting, cancelled) = {
        let mut session = state.session.lock().map_err(|_| "storage")?;
        let search = current(&mut session, &state, generation, &request)?;
        if !inspect || search.waiting.is_empty() {
            return Ok((search.version, search.visible()));
        }
        if search.cancel.is_some() {
            return Err("cancelled".into());
        }
        let (sender, receiver) = oneshot::channel();
        search.cancel = Some(sender);
        (search.revision, search.waiting.clone(), receiver)
    };
    let broken = tokio::select! {
        biased;
        _ = cancelled => return Err("cancelled".into()),
        broken = inspect_subtitles(&state.catalog,&waiting) => broken,
    };
    let mut session = state.session.lock().map_err(|_| "storage")?;
    let search = current(&mut session, &state, generation, &request)?;
    if search.revision != revision {
        return Err("cancelled".into());
    }
    search.cancel = None;
    search.waiting.clear();
    search.version += 1;
    search.reject(broken);
    Ok((search.version, search.visible()))
}

#[cfg(test)]
mod tests {
    use super::*;

    /// 同集重搜保留完整身份，已取消的面板不能更新新结果；换集重新开始。
    #[test]
    fn search_lifetime() {
        let mut search = PublicSearch::default();
        let first = search.begin(Some("first".into()));
        let (sender, mut receiver) = oneshot::channel();
        search.cancel = Some(sender);
        let bad = Url::parse("http://127.0.0.1/1234567890ABC001.ass").unwrap();
        let good = Url::parse("http://127.0.0.1/1234567890ABC002.ass").unwrap();
        search.reject(HashSet::from([bad.clone()]));
        assert_ne!(first, search.begin(Some("second".into())));
        assert!(matches!(
            receiver.try_recv(),
            Err(oneshot::error::TryRecvError::Closed)
        ));
        assert!(!search.matches(Some("first")));
        assert!(!search.matches(None));
        assert!(search.broken.contains(&bad));
        assert!(!search.broken.contains(&good));
        assert!(PublicSearch::default().broken.is_empty());
    }
}
