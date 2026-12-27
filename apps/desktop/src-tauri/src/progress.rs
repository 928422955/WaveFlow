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
    sources::{CheckIn, Version},
};

enum Job {
    Send(String, CheckIn, Arc<AtomicBool>),
    Flush(blocking::Sender<()>),
}

pub struct Queue(mpsc::Sender<Job>);

impl Queue {
    /// 一个桌面一个有界队列，先结束旧会话再开始新会话；网络不占播放锁。
    pub fn new(catalog: Arc<Catalog>) -> Self {
        let (sender, mut receiver) = mpsc::channel(32);
        tauri::async_runtime::spawn(async move {
            while let Some(job) = receiver.recv().await {
                match job {
                    Job::Send(id, event, failed) => {
                        let Ok((source, secret)) = catalog.get(&id) else {
                            failed.store(true, Ordering::Relaxed);
                            continue;
                        };
                        let result = source.check_in(&secret, &event).await;
                        failed.store(result.is_err(), Ordering::Relaxed);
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
        let version = versions.iter().find(|entry| entry.active)?;
        Some(Tracker {
            queue: self.0.clone(),
            owner: owner.to_owned(),
            event: CheckIn {
                transcoding,
                key: key.to_owned(),
                version: version.id.clone(),
                session: version.session.clone()?,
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

impl Tracker {
    /// 每次只入队一条不可变快照，失败只提示用户，不打断解码。
    fn submit(&mut self, event: &'static str) {
        self.event.event = event;
        let job = Job::Send(self.owner.clone(), self.event.clone(), self.failed.clone());
        if self.queue.try_send(job).is_err() {
            self.failed.store(true, Ordering::Relaxed);
            return;
        }
        self.last = Some(Instant::now());
    }

    /// 暂停首帧不算观看；用已确认的时钟上报定位、暂停和十秒心跳。
    pub fn observe(&mut self, snap: &mut Snapshot, seek: bool) {
        snap.sync_failed = self.failed.load(Ordering::Relaxed);
        if !snap.loaded || snap.seeking || snap.failed || snap.buffering || snap.duration <= 0.0 {
            return;
        }
        if self.last.is_none() && (snap.paused || snap.position <= 0.0 || snap.ended) {
            return;
        }
        let changed = self.event.paused != snap.paused;
        self.event.position = if snap.ended {
            snap.duration
        } else {
            snap.position.clamp(0.0, snap.duration)
        };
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
        if snap.loaded && !snap.failed && !snap.seeking && !snap.buffering && snap.duration > 0.0 {
            self.event.position = if snap.ended {
                snap.duration
            } else {
                snap.position.clamp(0.0, snap.duration)
            };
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
}
