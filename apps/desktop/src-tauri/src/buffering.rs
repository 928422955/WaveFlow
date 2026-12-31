use std::time::{Duration, Instant};
use waveflow_core::player::{Player, Snapshot, Startup};
use windows_sys::Win32::System::SystemInformation::{GlobalMemoryStatusEx, MEMORYSTATUSEX};

const MIB: u64 = 1024 * 1024;
const NORMAL_WAIT: u8 = 2;

/// 仅自动档按系统剩余物理内存限流，查询失败时保守使用原默认预算。
fn available_memory() -> u64 {
    let mut memory = MEMORYSTATUSEX {
        dwLength: std::mem::size_of::<MEMORYSTATUSEX>() as u32,
        ..Default::default()
    };
    if unsafe { GlobalMemoryStatusEx(&mut memory) } == 0 {
        return 768;
    }
    memory.ullAvailPhys / MIB
}

/// 自动档目标约 24 秒，弱网或流畅档约 36 秒；向上取整到离散档位，避免频繁修改内核参数。
fn capacity(mode: u16, bitrate: f64, speed: f64, weak: bool, free: u64) -> u16 {
    if matches!(mode, 32 | 96 | 256 | 512) {
        return mode;
    }
    let extended = mode == 1 || weak;
    let ceiling = if extended { 768 } else { 512 };
    let limit = (free / 8).clamp(64, ceiling);
    let target = if bitrate.is_finite() && bitrate > 0. {
        bitrate * speed.clamp(0.25, 4.) * if extended { 36. } else { 24. } / (8 * MIB) as f64
    } else {
        96.
    };
    let mut selected = 64;
    for size in [64, 96, 128, 192, 256, 384, 512, 768] {
        if size > limit {
            break;
        }
        selected = size;
        if size as f64 >= target {
            break;
        }
    }
    selected as u16
}

#[derive(Default)]
struct Pressure {
    stalls: u32,
    starving: bool,
    last: Option<Instant>,
    repeated: bool,
    previous: Option<f64>,
    conserve: bool,
}

/// 把用户暂停和跳转排除在断流统计之外，按实际可播放秒数保留余量。
impl Pressure {
    /// 一次持续停顿只记一次；两次相隔超过 30 秒就恢复普通策略。
    fn observe(&mut self, snap: &Snapshot, now: Instant) {
        if self
            .last
            .is_some_and(|last| now.duration_since(last) > Duration::from_secs(30))
            && !snap.buffering
        {
            self.last = None;
            self.repeated = false;
        }
        if !snap.loaded || snap.ended || snap.paused || snap.seeking || snap.position <= 0. {
            self.previous = None;
            self.conserve = false;
            self.starving = false;
            return;
        }
        if snap.buffering && !self.starving {
            self.repeated = self.last.is_some();
            self.last = Some(now);
            self.stalls += 1;
        }
        self.starving = snap.buffering;
        let reserve = snap.cache / snap.speed.max(0.25);
        let falling = self
            .previous
            .is_some_and(|previous| reserve < previous - 0.05);
        self.previous = Some(reserve);
        let tail = snap.duration > 0. && snap.position + snap.cache + 0.25 >= snap.duration;
        self.conserve = snap.buffering
            || (!tail && (reserve < 2. || (reserve < 5. && (falling || self.conserve))));
    }

    /// 首次补足两秒；短时间内多次停顿再提高恢复线，不累计到下一部影片。
    fn wait(&self) -> u8 {
        if self.repeated { 5 } else { NORMAL_WAIT }
    }
}

pub struct PlaybackBuffer {
    start: Instant,
    timing: Startup,
    pressure: Pressure,
    mode: u16,
    bitrate: f64,
    next_sample: Instant,
    current: (u16, u8),
    idle: bool,
    forward: Option<u64>,
}

impl PlaybackBuffer {
    /// 为每个播放代次重新建立预算；本地文件不继承上次网络配置。
    pub fn new(start: Instant, timing: Startup, mode: Option<u16>, rate: Option<u64>) -> Self {
        let bitrate = rate.unwrap_or_default() as f64;
        let current = mode.map_or((96, 1), |choice| {
            (
                capacity(choice, bitrate, 1., false, available_memory()),
                NORMAL_WAIT,
            )
        });
        Self {
            start,
            timing,
            pressure: Pressure::default(),
            mode: mode.unwrap_or_default(),
            bitrate,
            next_sample: start,
            current,
            idle: false,
            forward: None,
        }
    }

    pub fn dispatched(&mut self) {
        self.timing.dispatch_ms =
            self.timing.before_play_ms + self.start.elapsed().as_millis() as u64;
    }

    /// 加载前写入，避免复用实例时短暂沿用旧文件的大缓存。
    pub fn configure(&self, player: &Player) -> waveflow_core::Result<()> {
        player.buffer_limit(self.current.0, self.current.1)
    }

    /// 暂停或已缓存到文件末尾时，不将缓存空闲判作带宽不足。
    pub fn conserve(&self) -> bool {
        self.pressure.starving || self.pressure.conserve && !self.idle
    }

    /// 首帧代理须等待渲染层确认目标位置，并看到内核重启事件；不等于显示器扫描输出。
    pub fn observe(
        &mut self,
        player: &Player,
        snap: &mut Snapshot,
        target_ready: bool,
        first_byte: Option<u64>,
    ) {
        if !snap.loaded {
            return;
        }
        let now = Instant::now();
        let elapsed =
            self.timing.before_play_ms + now.duration_since(self.start).as_millis() as u64;
        let millis = |stamp: Instant| {
            self.timing.before_play_ms
                + stamp.saturating_duration_since(self.start).as_millis() as u64
        };
        self.timing.loaded_ms = player.loaded_at().map(millis);
        self.timing.video_config_ms = player.video_config_at().map(millis);
        self.timing.first_byte_ms = first_byte;
        if snap.frame_ready && !snap.seeking && snap.width > 0 && snap.height > 0 {
            self.timing.decoded_ms.get_or_insert(elapsed);
        }
        if target_ready
            && snap.frame_ready
            && !snap.seeking
            && snap.width > 0
            && snap.height > 0
            && self.timing.clock_ms.is_none()
        {
            self.timing.frame_ms.get_or_insert(elapsed);
            if !snap.paused && !snap.buffering && snap.position > 0. {
                self.timing.clock_ms.get_or_insert(elapsed);
            }
        }
        if snap.network {
            let prior_stalls = self.pressure.stalls;
            self.pressure.observe(snap, now);
            let wait = self.pressure.wait();
            if now >= self.next_sample
                || prior_stalls != self.pressure.stalls
                || self.current.1 != wait
            {
                self.next_sample = now + Duration::from_millis(750);
                let info = player.cache_info();
                self.forward = info.fw_bytes;
                self.idle = info.idle == Some(true) || info.eof == Some(true);
                if self.mode <= 1 {
                    let rate = player.input_bitrate(snap.duration);
                    if rate > 0. && rate.is_finite() {
                        self.bitrate = if self.bitrate > 0. {
                            self.bitrate * 0.8 + rate * 0.2
                        } else {
                            rate
                        };
                    }
                }
                let size = capacity(
                    self.mode,
                    self.bitrate,
                    snap.speed,
                    self.pressure.last.is_some(),
                    available_memory(),
                );
                if (size, wait) != self.current && player.buffer_limit(size, wait).is_ok() {
                    self.current = (size, wait);
                }
            }
            snap.conserve = self.conserve();
        }
        if let Some(signal) = snap.signal.as_mut() {
            signal.startup = self.timing.clone();
            signal.forward_bytes = self.forward;
            signal.stalls = self.pressure.stalls;
            signal.recovery_seconds = self.current.1;
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    /// 固定档位优先，自动档考虑播放速度、内存余量与弱网历史。
    #[test]
    fn memory_budget() {
        assert_eq!(capacity(0, 80e6, 1., false, 8192), 256);
        assert_eq!(capacity(0, 80e6, 2., false, 8192), 512);
        assert_eq!(capacity(0, 80e6, 1., true, 8192), 384);
        assert_eq!(capacity(1, 80e6, 1., false, 8192), 384);
        assert_eq!(capacity(0, 120e6, 1., false, 600), 64);
        assert_eq!(capacity(0, 10e6, 1., false, 4096), 64);
        assert_eq!(capacity(0, 0., 1., false, 4096), 96);
        assert_eq!(capacity(32, 150e6, 1., true, 8192), 32);
        assert_eq!(capacity(256, 5e6, 1., false, 8192), 256);
        assert_eq!(capacity(0, 150e6, 2., true, 8192), 768);
    }

    /// 按耗尽边沿计数；暂停、定位和片尾不算饥饿，稳定后恢复正常阈值。
    #[test]
    fn starvation_edges() {
        let start = Instant::now();
        let mut policy = Pressure::default();
        let mut snap = Snapshot {
            network: true,
            loaded: true,
            duration: 100.,
            position: 10.,
            cache: 6.,
            speed: 1.,
            ..Default::default()
        };
        policy.observe(&snap, start);
        snap.cache = 4.;
        policy.observe(&snap, start + Duration::from_secs(2));
        assert!(policy.conserve);
        snap.buffering = true;
        policy.observe(&snap, start + Duration::from_secs(5));
        policy.observe(&snap, start + Duration::from_secs(6));
        assert_eq!((policy.stalls, policy.wait()), (1, 2));
        snap.buffering = false;
        policy.observe(&snap, start + Duration::from_secs(7));
        snap.buffering = true;
        policy.observe(&snap, start + Duration::from_secs(11));
        assert_eq!((policy.stalls, policy.wait()), (2, 5));
        snap.buffering = false;
        snap.cache = 10.;
        policy.observe(&snap, start + Duration::from_secs(60));
        assert!(!policy.conserve);
        assert_eq!(policy.wait(), 2);
        snap.buffering = true;
        snap.seeking = true;
        policy.observe(&snap, start + Duration::from_secs(61));
        snap.seeking = false;
        snap.paused = true;
        policy.observe(&snap, start + Duration::from_secs(62));
        snap.paused = false;
        snap.position = 99.;
        snap.buffering = false;
        snap.cache = 0.9;
        policy.observe(&snap, start + Duration::from_secs(63));
        assert_eq!(policy.stalls, 2);
        assert!(!policy.conserve);
    }
}
