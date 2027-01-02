use std::sync::{
    Arc,
    atomic::{AtomicBool, Ordering},
    mpsc as blocking,
};
use std::time::{Duration, Instant};
use tokio::sync::mpsc;
use waveflow_core::{
    catalog::Catalog,
    player::Snapshot,
    sources::{CheckIn, RemoteProgress, Source, Version},
};

enum Job {
    Send(String, CheckIn, Arc<AtomicBool>),
    Flush(blocking::Sender<()>),
}

pub struct Queue(mpsc::Sender<Job>);

#[derive(Debug)]
enum SyncFailure {
    MissingSession,
    ResumeUnavailable,
    SourceUnavailable,
    ReportFailed,
    CheckpointUnavailable,
    RemoteChanged,
    QueueUnavailable,
}

/// 只记录本次播放首次失效的固定原因，不写服务端响应和媒体标识。
fn fail_once(failed: &AtomicBool, reason: SyncFailure) {
    if !failed.swap(true, Ordering::Relaxed) {
        log::warn!("progress_sync {reason:?}");
    }
}

/// 暂停后比较同一版本的断点；设备主动回退、重看或完播同样视为新进度。
fn changed_elsewhere(
    before: &Option<RemoteProgress>,
    after: &Option<RemoteProgress>,
    event: &CheckIn,
) -> bool {
    let Some(current) = after else {
        return before.is_some();
    };
    if current
        .version
        .as_ref()
        .is_some_and(|version| version != &event.version)
    {
        return true;
    }
    if before.as_ref().is_some_and(|previous| {
        previous.version == current.version
            && previous.position == current.position
            && previous.finished == current.finished
    }) {
        return false;
    }
    current.finished || (current.position as f64 - event.position).abs() > 1.5
}

/// 检查写回冲突只占用上报队列；远端超时不拖住播放器和应用退出。
async fn checkpoint(
    source: &Source,
    secret: &str,
    event: &CheckIn,
) -> Result<Option<RemoteProgress>, ()> {
    let (feature, _) = tokio::time::timeout(
        Duration::from_millis(600),
        source.item_details(secret, &event.key),
    )
    .await
    .map_err(|_| ())?
    .map_err(|_| ())?;
    Ok(feature.remote)
}

impl Queue {
    /// 一个桌面一个有界队列，先结束旧会话再开始新会话；网络不占播放锁。
    pub fn new(catalog: Arc<Catalog>) -> Self {
        let (sender, mut receiver) = mpsc::channel(32);
        tauri::async_runtime::spawn(async move {
            let mut paused: Option<(Arc<AtomicBool>, Option<RemoteProgress>)> = None;
            while let Some(job) = receiver.recv().await {
                match job {
                    Job::Send(id, event, failed) => {
                        if failed.load(Ordering::Relaxed) {
                            continue;
                        }
                        let Ok((source, secret)) = catalog.get(&id) else {
                            fail_once(&failed, SyncFailure::SourceUnavailable);
                            continue;
                        };
                        if let Some((owner, before)) = paused.take()
                            && Arc::ptr_eq(&owner, &failed)
                        {
                            let Ok(after) = checkpoint(&source, &secret, &event).await else {
                                fail_once(&failed, SyncFailure::CheckpointUnavailable);
                                continue;
                            };
                            if changed_elsewhere(&before, &after, &event) {
                                fail_once(&failed, SyncFailure::RemoteChanged);
                                continue;
                            }
                        }
                        if failed.load(Ordering::Relaxed) {
                            continue;
                        }
                        let result = source.check_in(&secret, &event).await;
                        if result.is_err() {
                            fail_once(&failed, SyncFailure::ReportFailed);
                            continue;
                        }
                        if event.paused && event.event != "Stop" {
                            match checkpoint(&source, &secret, &event).await {
                                Ok(current) => paused = Some((failed, current)),
                                Err(()) => fail_once(&failed, SyncFailure::CheckpointUnavailable),
                            }
                        }
                    }
                    Job::Flush(done) => {
                        let _ = done.send(());
                    }
                }
            }
        });
        Self(sender)
    }

    /// 仅在应用退出时短暂等待，离线来源不得阻塞关窗。
    pub fn flush(&self) {
        let (sender, receiver) = blocking::channel();
        if self.0.try_send(Job::Flush(sender)).is_ok() {
            let _ = receiver.recv_timeout(Duration::from_millis(750));
        }
    }

    /// 服务端未提供播放会话时不伪造会话，保留本地断点。
    pub fn track(
        &self,
        owner: &str,
        key: &str,
        versions: &[Version],
        transcoding: bool,
    ) -> Option<Tracker> {
        let Some(Version {
            id,
            session: Some(session),
            ..
        }) = versions.iter().find(|entry| entry.active)
        else {
            if key.starts_with("video:") {
                log::warn!("progress_sync {:?}", SyncFailure::MissingSession);
            }
            return None;
        };
        Some(Tracker {
            queue: self.0.clone(),
            owner: owner.to_owned(),
            event: CheckIn {
                transcoding,
                key: key.to_owned(),
                version: id.clone(),
                session: session.clone(),
                position: 0.0,
                paused: false,
                event: "Start",
            },
            failed: Arc::default(),
            last: None,
        })
    }
}

pub struct Tracker {
    queue: mpsc::Sender<Job>,
    owner: String,
    event: CheckIn,
    failed: Arc<AtomicBool>,
    last: Option<Instant>,
}

#[derive(serde::Serialize)]
pub struct Clock {
    position: f64,
    duration: f64,
    ended: bool,
}

impl Clock {
    /// 只采信稳定时钟；断网导致的提前结束、失效预读和未完成的定位不能覆盖断点。
    pub fn sample(snap: &Snapshot) -> Option<Self> {
        if !snap.loaded
            || snap.failed
            || snap.seeking
            || snap.buffering
            || snap.stale_opening
            || !snap.position.is_finite()
            || !snap.duration.is_finite()
            || snap.duration <= 0.0
            || (snap.network && snap.ended && snap.position + 3.0 < snap.duration)
        {
            return None;
        }
        Some(Self {
            position: if snap.ended {
                snap.duration
            } else {
                snap.position.clamp(0.0, snap.duration)
            },
            duration: snap.duration,
            ended: snap.ended,
        })
    }
}

impl Tracker {
    /// 起播无法核对远端断点时禁止回写本机位置。
    pub fn block_resume(&self) {
        fail_once(&self.failed, SyncFailure::ResumeUnavailable);
    }

    /// 断网重开时丢弃排队中的事件，析构也不再补发停止事件。
    pub fn retire(mut self) {
        self.failed.store(true, Ordering::Relaxed);
        self.last = None;
    }

    /// 每次只入队一条不可变快照，失败后仅保留本机断点，不打断解码。
    fn submit(&mut self, event: &'static str) {
        if self.failed.load(Ordering::Relaxed) {
            return;
        }
        self.event.event = event;
        let job = Job::Send(self.owner.clone(), self.event.clone(), self.failed.clone());
        if self.queue.try_send(job).is_err() {
            fail_once(&self.failed, SyncFailure::QueueUnavailable);
            return;
        }
        self.last = Some(Instant::now());
    }

    /// 暂停首帧不算观看；用已确认的时钟上报定位、暂停和十秒心跳。
    pub fn observe(&mut self, snap: &mut Snapshot, seek: bool) {
        snap.sync_failed = self.failed.load(Ordering::Relaxed);
        let Some(clock) = Clock::sample(snap) else {
            return;
        };
        if self.last.is_none() && (snap.paused || snap.position <= 0.0 || snap.ended) {
            return;
        }
        let changed = self.event.paused != snap.paused;
        self.event.position = clock.position;
        self.event.paused = snap.paused;
        if snap.ended {
            self.stop();
            return;
        }
        let Some(last) = self.last else {
            self.submit("Start");
            return;
        };
        if changed {
            self.submit(if snap.paused { "Pause" } else { "Unpause" });
            return;
        }
        if seek || (!snap.paused && last.elapsed() >= Duration::from_secs(10)) {
            self.submit("TimeUpdate");
        }
    }

    /// 退出前采集最后一次稳定时钟；不为未开播的媒体或未完成的定位创建断点。
    pub fn finish(&mut self, snap: &Snapshot) {
        if self.last.is_none() {
            return;
        }
        if let Some(clock) = Clock::sample(snap) {
            self.event.position = clock.position;
            self.event.paused = snap.paused;
        }
        self.stop();
    }

    /// 退出和切片仅发送一次停止通知，不把片尾归零当作重播。
    fn stop(&mut self) {
        if self.last.is_some() {
            self.submit("Stop");
            self.last = None;
        }
    }
}

impl Drop for Tracker {
    /// 会话替换、停止或窗口销毁时收尾。
    fn drop(&mut self) {
        self.stop();
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::network_clock::NetworkClock;

    #[test]
    fn network_clock_excludes_old_position_from_heartbeat_and_stop() {
        let mut clock = NetworkClock::default();
        let (mut tracker, mut receiver) = tracking();
        let mut snap = Snapshot {
            network: true,
            loaded: true,
            position: 48.0,
            duration: 90.0,
            ..Default::default()
        };
        clock.observe(&mut snap, Instant::now());
        tracker.observe(&mut snap, false);
        snap.position = 16.0;
        clock.observe(&mut snap, Instant::now());
        tracker.observe(&mut snap, true);
        tracker.finish(&snap);
        for kind in ["Start", "Stop"] {
            let Job::Send(_, event, _) = receiver.try_recv().unwrap() else {
                panic!("expected report");
            };
            assert_eq!(event.event, kind);
            assert_eq!(event.position, 48.0);
        }
        assert!(receiver.try_recv().is_err());
    }

    /// 不连接任何服务器，只捕获队列中代表实际请求的事件。
    fn tracking() -> (Tracker, mpsc::Receiver<Job>) {
        let (queue, receiver) = mpsc::channel(8);
        let tracker = Tracker {
            queue,
            owner: "fixture".into(),
            event: CheckIn {
                transcoding: false,
                key: "video:film".into(),
                version: "original".into(),
                session: "test".into(),
                position: 0.0,
                paused: false,
                event: "Start",
            },
            failed: Arc::default(),
            last: None,
        };
        (tracker, receiver)
    }

    /// 本机落盘使用与停止事件相同的原生时钟，异常状态不能被解释为重新观看。
    #[test]
    fn local_clock() {
        let mut snap = Snapshot {
            loaded: true,
            position: 10.042,
            duration: 30.0,
            ..Default::default()
        };
        assert_eq!(Clock::sample(&snap).unwrap().position, 10.042);
        snap.seeking = true;
        assert!(Clock::sample(&snap).is_none());
        snap.seeking = false;
        snap.stale_opening = true;
        assert!(Clock::sample(&snap).is_none());
        snap.stale_opening = false;
        snap.network = true;
        snap.ended = true;
        assert!(Clock::sample(&snap).is_none());
        snap.position = 29.99;
        assert_eq!(Clock::sample(&snap).unwrap().position, 30.0);
    }

    /// 拖动后直接返回时记录最新确认时刻，不重复发送停止或把新片的首帧写回。
    #[test]
    fn final_clock() {
        for (seeking, expected) in [(false, 29.0), (true, 12.0)] {
            let (mut tracker, mut receiver) = tracking();
            let mut snap = Snapshot {
                loaded: true,
                duration: 90.0,
                position: 12.0,
                ..Default::default()
            };
            tracker.finish(&snap);
            assert!(receiver.try_recv().is_err());
            tracker.observe(&mut snap, false);
            snap.position = 29.0;
            snap.seeking = seeking;
            tracker.finish(&snap);
            drop(tracker);
            for (kind, position) in [("Start", 12.0), ("Stop", expected)] {
                let Job::Send(_, event, _) = receiver.try_recv().unwrap() else {
                    panic!("expected report");
                };
                assert_eq!(event.event, kind);
                assert_eq!(event.position, position);
                assert_eq!(event.version, "original");
            }
            assert!(receiver.try_recv().is_err());
        }
    }

    /// 同一会话上报失败后不补写心跳、定位或停止事件，防止覆盖另一设备的新断点。
    #[test]
    fn failed_session_stays_local() {
        let (mut tracker, mut receiver) = tracking();
        let mut snap = Snapshot {
            loaded: true,
            duration: 180.0,
            position: 75.0,
            ..Default::default()
        };
        tracker.observe(&mut snap, false);
        let Job::Send(_, _, failed) = receiver.try_recv().unwrap() else {
            panic!("expected initial report");
        };
        fail_once(&failed, SyncFailure::ReportFailed);
        snap.position = 30.0;
        tracker.observe(&mut snap, true);
        assert!(snap.sync_failed);
        tracker.finish(&snap);
        assert!(receiver.try_recv().is_err());
    }

    /// 断点读取失败时，即使收到重复时钟与停止事件也不允许发起远端会话。
    #[test]
    fn unavailable_resume_never_reports() {
        let (mut tracker, mut receiver) = tracking();
        tracker.block_resume();
        let mut snap = Snapshot {
            loaded: true,
            position: 8.0,
            duration: 90.0,
            ..Default::default()
        };
        tracker.observe(&mut snap, false);
        tracker.observe(&mut snap, true);
        tracker.finish(&snap);
        assert!(snap.sync_failed);
        assert!(Clock::sample(&snap).is_some());
        assert!(receiver.try_recv().is_err());
    }

    /// 后台队列关闭后不再启动上报计时。
    #[test]
    fn closed_queue_disables_reports() {
        let (mut tracker, receiver) = tracking();
        drop(receiver);
        tracker.submit("Start");
        assert!(tracker.failed.load(Ordering::Relaxed));
        assert!(tracker.last.is_none());
    }

    /// 重连的旧会话不得在重新读取服务器之前覆盖另一端的断点。
    #[test]
    fn retired_session_cancels_pending_events() {
        let (mut tracker, mut receiver) = tracking();
        tracker.submit("Start");
        tracker.retire();
        let Job::Send(_, _, failed) = receiver.try_recv().unwrap() else {
            panic!("expected start");
        };
        assert!(failed.load(Ordering::Relaxed));
        assert!(receiver.try_recv().is_err());
    }

    /// 另一端向前或向后定位均不可被旧暂停位置覆盖，时间戳独立变化不应误报。
    #[test]
    fn paused_conflict() {
        let (tracker, _) = tracking();
        let mut event = tracker.event.clone();
        event.position = 40.0;
        let before = RemoteProgress {
            position: 40,
            duration: 120.0,
            finished: false,
            updated: None,
            version: Some(event.version.clone()),
        };
        let mut after = before.clone();
        after.updated = Some("2026-12-28T02:00:00Z".into());
        assert!(!changed_elsewhere(
            &Some(before.clone()),
            &Some(after.clone()),
            &event
        ));
        for position in [8, 75] {
            after.position = position;
            assert!(changed_elsewhere(
                &Some(before.clone()),
                &Some(after.clone()),
                &event
            ));
        }
        event.position = 8.0;
        assert!(!changed_elsewhere(
            &Some(before.clone()),
            &Some(before),
            &event
        ));
    }

    /// 第一次暂停查询就已读到另一剪辑时，相同时间和位置也不属于本会话。
    #[test]
    fn pause_cannot_claim_another_cut() {
        let (tracker, _) = tracking();
        let mut event = tracker.event.clone();
        event.position = 20.0;
        for finished in [false, true] {
            let other = Some(RemoteProgress {
                position: 20,
                duration: 100.0,
                finished,
                updated: None,
                version: Some("other-cut".into()),
            });
            assert!(changed_elsewhere(&other, &other, &event));
            assert!(changed_elsewhere(&None, &other, &event));
        }
    }

    /// 远程文件异常截断时不把停止上报标记为完整播放。
    #[test]
    fn interrupted_network_clock() {
        let (mut tracker, mut receiver) = tracking();
        let mut snap = Snapshot {
            network: true,
            loaded: true,
            duration: 180.0,
            position: 42.0,
            ..Default::default()
        };
        tracker.observe(&mut snap, false);
        receiver.try_recv().unwrap();
        snap.ended = true;
        snap.position = 0.0;
        tracker.observe(&mut snap, false);
        tracker.finish(&snap);
        let Job::Send(_, event, _) = receiver.try_recv().unwrap() else {
            panic!("expected stop");
        };
        assert_eq!(event.position, 42.0);
        assert_eq!(event.event, "Stop");
    }
}
