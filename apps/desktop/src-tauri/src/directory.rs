use std::collections::HashMap;
use std::sync::{Arc, Mutex};
use tokio::sync::oneshot;
use waveflow_core::search::DirectoryPage;
use waveflow_core::{Result, sources::Item};

#[derive(serde::Serialize)]
#[serde(untagged)]
pub enum Snapshot {
    Items(Vec<Item>),
    Page(DirectoryPage),
}

#[derive(serde::Serialize)]
pub struct LivePage<'a> {
    #[serde(flatten)]
    pub page: DirectoryPage,
    pub progress: Vec<&'a Item>,
}

type Slot = Option<(String, String)>;

/// 只允许隔离回归跨进程复用本轮临时目录，普通调试仍按进程独立。
pub fn test_session() -> Option<String> {
    if !cfg!(debug_assertions) || std::env::var_os("WAVEFLOW_LOCAL_FIRST").is_none() {
        return None;
    }
    let temp = std::env::temp_dir();
    let name = temp.file_name()?.to_str()?;
    name.starts_with("desktop-session-")
        .then(|| format!("WaveFlow-test-{name}"))
}

#[derive(Default)]
pub struct Pending(Mutex<HashMap<Slot, (String, oneshot::Sender<()>)>>);

impl Pending {
    /// 每个目录独占一个槽，详情使用独立槽。替换发送端即终止旧的网络读取。
    pub async fn run<Output>(
        &self,
        slot: Slot,
        request: Option<String>,
        operation: impl Future<Output = Result<Output>>,
    ) -> Result<Output> {
        let Some(token) = request else {
            return operation.await;
        };
        let (sender, cancelled) = oneshot::channel();
        self.0
            .lock()
            .map_err(|_| "storage")?
            .insert(slot.clone(), (token.clone(), sender));
        let result = tokio::select! {
            biased;
            _ = cancelled => return Err("cancelled".into()),
            result = operation => result,
        };
        self.finish(slot, &token)?;
        result
    }

    /// 离开旧详情时不撤销已经接手的新请求。
    pub fn finish(&self, slot: Slot, token: &str) -> Result<()> {
        let mut active = self.0.lock().map_err(|_| "storage")?;
        if active
            .get(&slot)
            .is_none_or(|(current, _)| current != token)
        {
            return Err("cancelled".into());
        }
        active.remove(&slot);
        Ok(())
    }
}

/// 小目录直接编码；大目录按连续区间并行处理，最多占用四个阻塞工作线程。
pub async fn encode(items: Arc<Vec<Item>>) -> Result<String> {
    if items.len() < 4096 {
        return serde_json::to_string(&items).map_err(|_| "storage".into());
    }
    let workers = std::thread::available_parallelism()
        .map_or(1, usize::from)
        .min(4);
    let chunk = items.len().div_ceil(workers);
    let mut tasks = Vec::with_capacity(workers);
    for start in (0..items.len()).step_by(chunk) {
        let rows = Arc::clone(&items);
        tasks.push(tokio::task::spawn_blocking(move || {
            serde_json::to_string(&rows[start..(start + chunk).min(rows.len())])
        }));
    }
    let mut parts = Vec::with_capacity(workers);
    for task in tasks {
        let part = task.await.map_err(|_| "storage")?.map_err(|_| "storage")?;
        parts.push(part);
    }
    let mut output = String::with_capacity(parts.iter().map(String::len).sum());
    output.push('[');
    for (index, part) in parts.iter().enumerate() {
        if index > 0 {
            output.push(',');
        }
        output.push_str(&part[1..part.len() - 1]);
    }
    output.push(']');
    Ok(output)
}

#[cfg(test)]
mod tests {
    use super::*;
    use waveflow_core::sources::Feature;

    /// 边界、转义和非整除尾块都必须与原始 IPC 逐字节一致。
    #[tokio::test]
    async fn directory_response_keeps_order_and_metadata() {
        for count in [0, 1, 4095, 4096, 10001] {
            let items = Arc::new(
                (0..count)
                    .map(|index| Item {
                        key: format!("video:{index}"),
                        name: format!("第 {index} 部 \"片名\"\n🎬"),
                        folder: index % 3 == 0,
                        detail: String::new(),
                        feature: (index % 2 == 0).then(|| Feature {
                            tags: [format!("cover{index}"), String::new()],
                            rating: Some(8.7),
                            ..Default::default()
                        }),
                    })
                    .collect::<Vec<_>>(),
            );
            let expected = serde_json::to_string(&items).unwrap();
            assert_eq!(encode(items).await.unwrap(), expected);
        }
    }
}
