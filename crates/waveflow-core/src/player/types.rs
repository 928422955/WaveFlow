use super::*;

use crate::Result;
use libloading::Library;
use serde::{Deserialize, Serialize};
use std::ffi::{CString, c_char, c_int};
use std::path::Path;
use std::time::{Duration, Instant};

#[repr(C)]
pub(super) struct Event {
    pub(super) id: c_int,
    pub(super) error: c_int,
    pub(super) userdata: u64,
    pub(super) data: Handle,
}

#[repr(C)]
pub(super) struct ClientMessage {
    pub(super) count: c_int,
    pub(super) args: *const *const c_char,
}

#[repr(C)]
pub(super) struct LogMessage {
    pub(super) prefix: *const c_char,
    pub(super) level: *const c_char,
    pub(super) text: *const c_char,
    pub(super) log_level: c_int,
}

pub(super) struct Api {
    pub(super) create: unsafe extern "C" fn() -> Handle,
    pub(super) initialize: unsafe extern "C" fn(Handle) -> c_int,
    pub(super) destroy: unsafe extern "C" fn(Handle),
    pub(super) request_log_messages: unsafe extern "C" fn(Handle, *const c_char) -> c_int,
    pub(super) option: Setter,
    pub(super) set: Setter,
    pub(super) get: Getter,
    pub(super) observe: unsafe extern "C" fn(Handle, u64, *const c_char, c_int) -> c_int,
    pub(super) free: unsafe extern "C" fn(Handle),
    pub(super) command: unsafe extern "C" fn(Handle, *const *const c_char) -> c_int,
    pub(super) event: unsafe extern "C" fn(Handle, f64) -> *const Event,
    pub(super) _library: Library,
}

impl Api {
    /// 只加载指定构建的绝对路径，确保函数指针不会比动态库活得更久。
    pub(super) fn load(path: &Path) -> Result<Self> {
        if !path.is_absolute() {
            return Err("engineMissing".into());
        }
        unsafe {
            let library = Library::new(path).map_err(|_| "engineMissing")?;
            macro_rules! symbol {
                ($name:literal) => {
                    *library
                        .get(concat!("mpv_", $name).as_bytes())
                        .map_err(|_| "engineAbi")?
                };
            }
            let version: unsafe extern "C" fn() -> std::ffi::c_ulong =
                symbol!("client_api_version");
            if version() >> 16 != 2 {
                return Err("engineAbi".into());
            }
            Ok(Self {
                create: symbol!("create"),
                initialize: symbol!("initialize"),
                destroy: symbol!("terminate_destroy"),
                request_log_messages: symbol!("request_log_messages"),
                option: symbol!("set_option_string"),
                set: symbol!("set_property_string"),
                get: symbol!("get_property_string"),
                observe: symbol!("observe_property"),
                free: symbol!("free"),
                command: symbol!("command"),
                event: symbol!("wait_event"),
                _library: library,
            })
        }
    }
}

#[derive(Serialize, Clone, Debug)]
pub struct Track {
    pub id: i32,
    #[serde(skip)]
    pub stream_index: Option<u32>,
    pub external: bool,
    pub calibrated: bool,
    pub kind: String,
    pub lang: String,
    pub title: String,
    pub selected: bool,
    pub forced: bool,
    pub codec: String,
    pub channels: Option<u32>,
}

#[derive(Serialize)]
pub struct Chapter {
    pub title: String,
    pub time: f64,
}

/// 开片各阶段只记录耗时，不记录路径、请求参数或片名。
#[derive(Default, Debug, Serialize, Clone)]
#[serde(rename_all = "camelCase")]
pub struct Startup {
    pub view_ms: u64,
    pub before_play_ms: u64,
    pub engine_reused: bool,
    pub session_wait_ms: u64,
    pub engine_ms: u64,
    pub dispatch_ms: u64,
    pub decoded_ms: Option<u64>,
    pub video_config_ms: Option<u64>,
    pub resolve_ms: u64,
    pub first_byte_ms: Option<u64>,
    pub loaded_ms: Option<u64>,
    pub frame_ms: Option<u64>,
    pub clock_ms: Option<u64>,
}

/// 只解析当前解码位置之后的压缩包，不把回退区也算作前向缓冲。
#[derive(Default, Deserialize)]
#[serde(rename_all = "kebab-case")]
pub struct CacheInfo {
    pub fw_bytes: Option<u64>,
    pub idle: Option<bool>,
    pub eof: Option<bool>,
}

#[derive(Serialize, Debug, Default)]
#[serde(rename_all = "camelCase")]
pub struct Signal {
    #[cfg(debug_assertions)]
    #[serde(skip_serializing_if = "Option::is_none")]
    pub(super) render: Option<measurement::RenderSample>,
    #[cfg(debug_assertions)]
    pub subtitle_style: [String; 4],
    pub buffer_bytes: Option<u64>,
    pub forward_bytes: Option<u64>,
    pub stalls: u32,
    pub recovery_seconds: u8,
    pub startup: Startup,
    pub container: String,
    pub file_size: Option<u64>,
    pub video_bitrate: Option<f64>,
    pub audio_bitrate: Option<f64>,
    pub audio_channels: String,
    pub audio_rate: Option<u32>,
    pub cache_end: Option<f64>,
    pub cache_seconds: Option<f64>,
    pub network: bool,
    pub transcoding: bool,
    pub fps: Option<f64>,
    pub estimated_fps: Option<f64>,
    pub display_hz: Option<f64>,
    pub target_transfer: String,
    pub dynamic_range: String,
    pub display_hdr: Option<bool>,
    pub decode_policy: String,
    pub upscaler: String,
    pub deband: bool,
    pub deinterlace: String,
    pub deinterlacing: bool,
    pub subtitle_peak: String,
    pub bitmap_peak: String,
    pub target_primaries: String,
    pub input_levels: String,
    pub output_levels: String,
    pub target_trc: String,
    pub brightness: i32,
    pub contrast: i32,
    pub saturation: i32,
    pub channel_mode: String,
    pub night_mode: bool,
    pub sound_profile: SoundProfile,
    pub aspect: Option<f64>,
    pub panscan: Option<f64>,
    pub pixel_format: String,
    pub primaries: String,
    pub transfer: String,
    pub sdr_shader: bool,
    pub sharpen: u8,
    pub shader_count: usize,
    pub shader_failed: bool,
    pub audio_output: String,
    pub output_format: String,
    pub speakers: String,
    pub sample_rate: Option<u32>,
    pub bytes_per_second: Option<u64>,
}

#[derive(Serialize, Debug, Default)]
#[serde(rename_all = "camelCase")]
pub struct Snapshot {
    #[serde(skip_serializing_if = "Option::is_none")]
    pub source_fps: Option<f64>,
    pub conserve: bool,
    pub frame_ready: bool,
    pub network: bool,
    pub stale_opening: bool,
    pub sync_failed: bool,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub signal: Option<Signal>,
    pub loaded: bool,
    pub failed: bool,
    pub paused: bool,
    pub buffering: bool,
    pub seeking: bool,
    pub ended: bool,
    pub position: f64,
    pub duration: f64,
    pub volume: f64,
    pub muted: bool,
    pub speed: f64,
    pub sub_delay: f64,
    pub audio_delay: f64,
    pub diagnostics: bool,
    pub sub_scale: f64,
    pub sub_position: f64,
    pub sub_inset: u32,
    pub sub_enabled: bool,
    pub secondary_subtitle: i32,
    pub audio_revision: u32,
    pub preview_reverted: bool,
    pub bitstream: bool,
    pub tracks: Vec<Track>,
    pub codec: String,
    pub decoder: String,
    pub renderer: String,
    pub width: u32,
    pub height: u32,
    pub source_rotation: u16,
    pub dropped: u64,
    pub decoder_dropped: u64,
    pub avsync: Option<f64>,
    pub cache: f64,
    pub subtitle_visible: bool,
    pub cursor: Option<(i32, i32)>,
    pub fullscreen_request: bool,
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
pub enum Aspect {
    Fit,
    Fill,
    Wide,
    Classic,
    Cinema,
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
pub enum SubtitlePreset {
    Standard,
    Warm,
    Serif,
    Contrast,
}

#[derive(Clone, Copy, Debug, Default, Deserialize, Serialize, PartialEq)]
#[serde(rename_all = "camelCase")]
pub enum SoundProfile {
    #[default]
    Original,
    Voice,
    Headphones,
    Bass,
    Level,
}

impl SoundProfile {
    /// 这两种处理随解码后的声道布局变化，其余预设可直接沿用。
    pub(super) fn layout_dependent(self) -> bool {
        matches!(self, Self::Voice | Self::Headphones)
    }

    /// 固定参数并预留增益空间，不接受任意滤镜表达式。
    pub(super) fn filter(self) -> Option<(&'static str, &'static str)> {
        match self {
            Self::Original => None,
            Self::Headphones => Some(("@waveflow-headphones", "aformat=channel_layouts=stereo")),
            Self::Voice => Some((
                "@waveflow-voice",
                "volume=-3dB,equalizer=f=2200:t=q:w=0.8:g=3",
            )),
            Self::Bass => Some(("@waveflow-bass", "volume=-3dB,bass=g=3:f=100")),
            Self::Level => Some(("@waveflow-level", "dynaudnorm=f=80:g=5:p=0.9:m=4")),
        }
    }

    /// 读取实际滤镜链，不依赖界面保存的偏好。
    pub(super) fn current(filters: &str) -> Self {
        for profile in [Self::Voice, Self::Headphones, Self::Bass, Self::Level] {
            if profile
                .filter()
                .is_some_and(|(name, _)| filters.contains(&format!("{name}:")))
            {
                return profile;
            }
        }
        Self::Original
    }
}

/// SDR 片源在 SDR 显示器上的传递曲线策略：自动对齐 sRGB，直通保持片源原值。
#[derive(Clone, Copy, Debug, Default, Deserialize, Serialize, PartialEq)]
#[serde(rename_all = "camelCase")]
pub enum SdrTransfer {
    #[default]
    Auto,
    Off,
}

#[derive(Deserialize)]
#[serde(tag = "type", content = "value", rename_all = "camelCase")]
pub enum Control {
    Pause(bool),
    LoopRange(Option<[f64; 2]>),
    FrameForward,
    FrameBack,
    Seek(f64),
    Volume(f64),
    Mute(bool),
    Speed(f64),
    Subtitle(i32),
    RemoveSubtitle(i32),
    SecondarySubtitle(i32),
    AudioDevice(String),
    Audio(i32),
    Delay(f64),
    AudioDelay(f64),
    AudioRoute(AudioRoute),
    Aspect(Aspect),
    Framing(super::framing::Framing),
    Sdr(bool),
    ToneMapping(String),
    SdrTransfer(SdrTransfer),
    Brightness(i32),
    Contrast(i32),
    Saturation(i32),
    PreviousSubtitle,
    NextSubtitle,
    Diagnostics { height: u32, rows: Vec<[String; 2]> },
    Scale(f64),
    SubPreset(SubtitlePreset),
    SubStyle(caption::Style),
    SubPosition(f64),
    SubInset(u32),
    SubEnabled(bool),
    Stop,
}

#[derive(Clone, Default)]
pub(super) struct MediaFacts {
    pub(super) width: u32,
    pub(super) height: u32,
    pub(super) source_rotation: u16,
    pub(super) codec: String,
    pub(super) decoder: String,
    pub(super) renderer: String,
}

impl MediaFacts {
    pub(super) fn read(player: &Player) -> Self {
        Self {
            width: player.read("width").parse().unwrap_or_default(),
            height: player.read("height").parse().unwrap_or_default(),
            source_rotation: player
                .read("video-dec-params/rotate")
                .parse()
                .unwrap_or_else(|_| {
                    let angle = player
                        .read("video-params/rotate")
                        .parse::<i32>()
                        .unwrap_or_default();
                    let manual = player
                        .read("video-rotate")
                        .parse::<i32>()
                        .unwrap_or_default();
                    (angle - manual).rem_euclid(360) as u16
                }),
            codec: player.read("video-format"),
            decoder: player.read("hwdec-current"),
            renderer: player.read("current-vo"),
        }
    }
}

pub(super) fn shader_directory(directory: &Path) -> Option<&str> {
    if !directory.is_absolute() {
        return None;
    }
    let path = directory.to_str()?;
    std::fs::create_dir_all(directory).ok()?;
    Some(path)
}

/// 写入 SDR 显示曲线着色器并返回路径；写入失败时返回空串，播放不附加曲线转换。
pub(super) fn prepare_display_shader() -> String {
    let directory = std::env::temp_dir();
    let target = directory.join("waveflow-display.glsl");
    let staged = directory.join(format!("waveflow-display-{}.glsl", std::process::id()));
    if std::fs::write(&staged, DISPLAY_SHADER).is_err() {
        return String::new();
    }
    if std::fs::rename(&staged, &target).is_err() {
        let _ = std::fs::remove_file(&staged);
        return String::new();
    }
    target.to_string_lossy().into_owned()
}

/// 将字符串转换为 C 参数，拒绝内嵌空字符而非截断路径。
pub(super) fn argument(value: &str) -> Result<CString> {
    CString::new(value).map_err(|_| "invalid".into())
}

/// 只向客户端返回业务错误码，不带出播放地址。
pub(super) fn checked(code: i32) -> Result<()> {
    if code < 0 {
        return Err("playback".into());
    }
    Ok(())
}

pub struct Preview {
    player: Player,
    directory: tempfile::TempDir,
}

impl Preview {
    /// 独立、静音的低分辨率解码器，仅从已授权的文件或本机播放中继读取画面。
    pub fn open(library: &Path, media: &str) -> Result<Self> {
        let player = Player::new(library, None)?;
        for (key, value) in [
            ("pause", "yes"),
            ("aid", "no"),
            ("sid", "no"),
            ("sub-auto", "no"),
            ("audio-file-auto", "no"),
            ("demuxer-readahead-secs", "0.1"),
            ("demuxer-max-bytes", "3MiB"),
            ("demuxer-max-back-bytes", "1MiB"),
            ("network-timeout", "4"),
            ("vd-lavc-threads", "2"),
            ("vf", "lavfi=[scale=256:-2]"),
            ("screenshot-format", "jpg"),
            ("screenshot-jpeg-quality", "75"),
        ] {
            player
                .write(player.api.set, key, value)
                .map_err(|_| format!("preview option: {key}"))?;
        }
        let directory = tempfile::tempdir().map_err(|_| "storage")?;
        player.load_video(media)?;
        let mut preview = Self { player, directory };
        preview.wait_frame()?;
        Ok(preview)
    }

    /// 等待本次定位后的播放重启事件，不读取上一帧或等待音频。
    fn wait_frame(&mut self) -> Result<()> {
        let deadline = Instant::now() + Duration::from_secs(5);
        while Instant::now() < deadline {
            let event = unsafe { &*(self.player.api.event)(self.player.handle as Handle, 0.05) };
            match event.id {
                21 => return Ok(()),
                7 => return Err("missing".into()),
                _ => {}
            }
        }
        Err("previewTimeout".into())
    }

    /// 从独立实例取出视频帧，临时文件读取后立即移除，不抓取桌面或主窗口。
    pub fn frame(&mut self, position: f64) -> Result<Vec<u8>> {
        if !position.is_finite() || position < 0.0 || position > 604800.0 {
            return Err("invalid".into());
        }
        self.player
            .run(&["seek", &position.to_string(), "absolute+exact"])?;
        self.wait_frame()?;
        self.capture()
    }

    pub fn start_clip(&mut self) -> Result<()> {
        let duration = self
            .player
            .read("duration")
            .parse::<f64>()
            .map_err(|_| "missing")?;
        if !duration.is_finite() || duration < 2. {
            return Err("missing".into());
        }
        self.player
            .run(&["seek", &(duration * 0.12).to_string(), "absolute+keyframes"])?;
        self.wait_frame()?;
        self.player.write(self.player.api.set, "pause", "no")
    }

    pub fn capture(&self) -> Result<Vec<u8>> {
        let path = self.directory.path().join("frame.jpg");
        self.player.run(&[
            "screenshot-to-file",
            path.to_str().ok_or("storage")?,
            "video",
        ])?;
        let data = std::fs::read(&path).map_err(|_| "storage")?;
        std::fs::remove_file(path).map_err(|_| "storage")?;
        if !data.starts_with(&[255, 216, 255]) || data.len() > 512 * 1024 {
            return Err("protocol".into());
        }
        Ok(data)
    }
}
