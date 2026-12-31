#[cfg(debug_assertions)]
mod measurement;
mod output;
pub use output::AudioRoute;
mod presentation;
pub use presentation::Presentation;

use crate::Result;
use libloading::Library;
use serde::{Deserialize, Serialize};
use std::ffi::{CStr, CString, c_char, c_int, c_void};
use std::path::Path;
use std::ptr;
use std::time::{Duration, Instant};

const NIGHT_FILTER: &str =
    "acompressor=threshold=0.1:ratio=5:attack=4:release=300:link=maximum:detection=peak";

/// mpv 对 SDR 传递曲线不做转换，按 sRGB 桌面显示时需要把片源 gamma 转回 sRGB。
const DISPLAY_SHADER: &str = r#"//!HOOK MAIN
//!BIND HOOKED
//!DESC WaveFlow SDR display transfer

vec3 waveflow_srgb(vec3 value) {
    vec3 high = 1.055 * pow(value, vec3(1.0 / 2.4)) - 0.055;
    return mix(value * 12.92, high, step(vec3(0.0031308), value));
}

vec4 hook() {
    vec4 color = HOOKED_tex(HOOKED_pos);
    color.rgb = waveflow_srgb(pow(clamp(color.rgb, 0.0, 1.0), vec3(2.2)));
    return color;
}
"#;

type Handle = *mut c_void;
type Setter = unsafe extern "C" fn(Handle, *const c_char, *const c_char) -> c_int;
type Getter = unsafe extern "C" fn(Handle, *const c_char) -> *mut c_char;

#[repr(C)]
struct Event {
    id: c_int,
    error: c_int,
    userdata: u64,
    data: Handle,
}

#[repr(C)]
struct ClientMessage {
    count: c_int,
    args: *const *const c_char,
}

struct Api {
    create: unsafe extern "C" fn() -> Handle,
    initialize: unsafe extern "C" fn(Handle) -> c_int,
    destroy: unsafe extern "C" fn(Handle),
    option: Setter,
    set: Setter,
    get: Getter,
    observe: unsafe extern "C" fn(Handle, u64, *const c_char, c_int) -> c_int,
    free: unsafe extern "C" fn(Handle),
    command: unsafe extern "C" fn(Handle, *const *const c_char) -> c_int,
    event: unsafe extern "C" fn(Handle, f64) -> *const Event,
    _library: Library,
}

impl Api {
    /// 只加载指定构建的绝对路径，确保函数指针不会比动态库活得更久。
    fn load(path: &Path) -> Result<Self> {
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
    render: Option<measurement::RenderSample>,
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
    pub bitstream: bool,
    pub tracks: Vec<Track>,
    pub codec: String,
    pub decoder: String,
    pub renderer: String,
    pub width: u32,
    pub height: u32,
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

const SUBTITLE_PROPERTIES: [&str; 4] = ["sub-color", "sub-outline-size", "sub-font", "sub-bold"];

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
    fn layout_dependent(self) -> bool {
        matches!(self, Self::Voice | Self::Headphones)
    }

    /// 固定参数并预留增益空间，不接受任意滤镜表达式。
    fn filter(self) -> Option<(&'static str, &'static str)> {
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
    fn current(filters: &str) -> Self {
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
    Sdr(bool),
    SdrTransfer(SdrTransfer),
    Brightness(i32),
    Contrast(i32),
    Saturation(i32),
    PreviousSubtitle,
    NextSubtitle,
    Diagnostics { height: u32, rows: Vec<[String; 2]> },
    Scale(f64),
    SubPreset(SubtitlePreset),
    SubPosition(f64),
    SubInset(u32),
    SubEnabled(bool),
    Stop,
}

#[derive(Clone, Default)]
struct MediaFacts {
    width: u32,
    height: u32,
    codec: String,
    decoder: String,
    renderer: String,
}

impl MediaFacts {
    fn read(player: &Player) -> Self {
        Self {
            width: player.read("width").parse().unwrap_or_default(),
            height: player.read("height").parse().unwrap_or_default(),
            codec: player.read("video-format"),
            decoder: player.read("hwdec-current"),
            renderer: player.read("current-vo"),
        }
    }
}

pub struct Player {
    #[cfg(debug_assertions)]
    initialization: measurement::Initialization,
    restarted: bool,
    frame_seen: bool,
    subtitle_defaults: Option<[String; 4]>,
    diagnostics: bool,
    tracks: Option<Vec<Track>>,
    media_facts: Option<MediaFacts>,
    track_change: Option<Instant>,
    audio_revision: u32,
    route: AudioRoute,
    output_check: Option<(Instant, Option<i32>)>,
    mix_graph: &'static str,
    fullscreen_request: bool,
    api: Api,
    handle: usize,
    loaded_at: Option<Instant>,
    video_config_at: Option<Instant>,
    failed: bool,
    map_sdr: bool,
    sdr_transfer: SdrTransfer,
    display_shader: String,
    curve_applied: bool,
}

fn shader_directory(directory: &Path) -> Option<&str> {
    if !directory.is_absolute() {
        return None;
    }
    let path = directory.to_str()?;
    std::fs::create_dir_all(directory).ok()?;
    Some(path)
}

/// 写入 SDR 显示曲线着色器并返回路径；写入失败时返回空串，播放不附加曲线转换。
fn prepare_display_shader() -> String {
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
fn argument(value: &str) -> Result<CString> {
    CString::new(value).map_err(|_| "invalid".into())
}

/// 只向客户端返回业务错误码，不带出播放地址。
fn checked(code: i32) -> Result<()> {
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

impl Player {
    /// 初始化单个原生窗口的播放实例；空窗口仅供无头集成测试。
    pub fn new(path: &Path, window: Option<usize>) -> Result<Self> {
        Self::with_shader_cache(path, window, None)
    }

    pub fn with_shader_cache(
        path: &Path,
        window: Option<usize>,
        cache: Option<&Path>,
    ) -> Result<Self> {
        #[cfg(debug_assertions)]
        let started = Instant::now();
        let api = Api::load(path)?;
        #[cfg(debug_assertions)]
        let library_ms = started.elapsed().as_millis();
        let handle = unsafe { (api.create)() } as usize;
        if handle == 0 {
            return Err("engineInit".into());
        }
        let mut player = Self {
            #[cfg(debug_assertions)]
            initialization: measurement::Initialization::default(),
            restarted: false,
            frame_seen: false,
            subtitle_defaults: None,
            diagnostics: false,
            tracks: None,
            media_facts: None,
            track_change: None,
            audio_revision: 0,
            route: AudioRoute::default(),
            output_check: None,
            mix_graph: "",
            fullscreen_request: false,
            api,
            handle,
            loaded_at: None,
            video_config_at: None,
            failed: false,
            map_sdr: false,
            sdr_transfer: SdrTransfer::Auto,
            curve_applied: false,
            display_shader: String::new(),
        };
        for (key, value) in [
            ("config", "no"),
            ("terminal", "no"),
            ("load-scripts", "no"),
            ("ytdl", "no"),
            ("osc", "no"),
            ("input-default-bindings", "no"),
            ("input-vo-keyboard", "no"),
            ("input-cursor", "yes"),
            ("volume-max", "100"),
            ("keep-open", "yes"),
            ("idle", "yes"),
            ("sub-auto", "fuzzy"),
            ("slang", "zh-Hans,zh,chi,zho,eng"),
            ("video-sync", "audio"),
            ("hr-seek-demuxer-offset", "0.15"),
            ("demuxer-mkv-subtitle-preroll", "yes"),
            ("demuxer-mkv-subtitle-preroll-secs", "5"),
            ("network-timeout", "12"),
            ("demuxer-readahead-secs", "10"),
            ("demuxer-max-bytes", "96MiB"),
            ("volume", "65"),
            ("access-references", "no"),
        ] {
            player.write(player.api.option, key, value)?;
        }
        if let Some(hwnd) = window {
            for (key, value) in [
                ("vo", "gpu-next"),
                ("force-window", "immediate"),
                ("target-colorspace-hint", "auto"),
                ("target-contrast", "inf"),
                ("gamut-mapping-mode", "clip"),
                ("gpu-api", "d3d11"),
                ("gpu-context", "d3d11"),
                ("d3d11-sync-interval", "0"),
                ("hwdec", "auto-safe"),
                ("hwdec-software-fallback", "3"),
            ] {
                player.write(player.api.option, key, value)?;
            }
            if let Some(directory) = cache.and_then(shader_directory) {
                let _ = player.write(player.api.option, "gpu-shader-cache-dir", directory);
            }
            player.write(player.api.option, "wid", &hwnd.to_string())?;
            player.display_shader = prepare_display_shader();
        } else {
            player.write(player.api.option, "vo", "null")?;
            player.write(player.api.option, "ao", "null")?;
        }
        #[cfg(debug_assertions)]
        let initializing = Instant::now();
        checked(unsafe { (player.api.initialize)(player.handle as Handle) })?;
        #[cfg(debug_assertions)]
        let initialize_ms = initializing.elapsed().as_millis();
        checked(unsafe {
            (player.api.observe)(player.handle as Handle, 1, c"track-list".as_ptr(), 0)
        })?;
        if window.is_some() {
            for key in [
                c"video-target-params/gamma",
                c"video-target-params/primaries",
                c"video-params/gamma",
                c"video-params/primaries",
            ] {
                checked(unsafe {
                    (player.api.observe)(player.handle as Handle, 3, key.as_ptr(), 1)
                })?;
            }
            checked(unsafe {
                (player.api.observe)(player.handle as Handle, 2, c"audio-device-list".as_ptr(), 0)
            })?;
            player.run(&["define-section","waveflow",
                "MBTN_LEFT_DBL script-message wf-fullscreen\nWHEEL_UP add volume 5\nWHEEL_DOWN add volume -5","force"])?;
            player.run(&["enable-section", "waveflow"])?;
        }
        #[cfg(debug_assertions)]
        {
            player.initialization = measurement::Initialization {
                library_ms,
                initialize_ms,
                init_ms: started.elapsed().as_millis(),
            };
        }
        Ok(player)
    }

    /// 写入启动选项或可变属性，保持参数直到原生调用返回。
    fn write(&self, setter: Setter, key: &str, value: &str) -> Result<()> {
        let key = argument(key)?;
        let value = argument(value)?;
        checked(unsafe { setter(self.handle as Handle, key.as_ptr(), value.as_ptr()) })
    }

    /// 拷贝属性后立即释放 mpv 分配的字符串，不可用属性按空值处理。
    fn read(&self, key: &str) -> String {
        let Ok(key) = argument(key) else {
            return String::new();
        };
        unsafe {
            let data = (self.api.get)(self.handle as Handle, key.as_ptr());
            if data.is_null() {
                return String::new();
            }
            let value = CStr::from_ptr(data).to_string_lossy().into_owned();
            (self.api.free)(data.cast());
            value
        }
    }

    /// 使用参数数组而非命令字符串，文件名中的空格和特殊字符不参与解析。
    fn run(&self, args: &[&str]) -> Result<()> {
        let args = args
            .iter()
            .map(|value| argument(value))
            .collect::<Result<Vec<_>>>()?;
        let mut pointers = args.iter().map(|value| value.as_ptr()).collect::<Vec<_>>();
        pointers.push(ptr::null());
        checked(unsafe { (self.api.command)(self.handle as Handle, pointers.as_ptr()) })
    }

    /// 仅调整压缩包预算与耗尽后的恢复时间，不设置首播或定位的等待门槛。
    pub fn buffer_limit(&self, mib: u16, wait: u8) -> Result<()> {
        if !(32..=768).contains(&mib) || !(1..=8).contains(&wait) {
            return Err("invalid".into());
        }
        self.write(self.api.set, "demuxer-max-bytes", &format!("{mib}MiB"))?;
        self.write(self.api.set, "cache-pause-wait", &wait.to_string())
    }

    /// 播放重启也可能由纯音频触发，首画面还需确认当前解码帧存在。
    fn video_frame_ready(&mut self) -> bool {
        if self.loaded_at.is_none() || !self.restarted {
            return false;
        }
        if !self.frame_seen {
            self.frame_seen = self.read("video-frame-info").starts_with('{');
            if self.frame_seen {
                self.media_facts = None;
            }
        }
        self.frame_seen
    }

    /// 新旧内核没有对应字段时保持未知，不用缓存上限推断实际占用。
    pub fn cache_info(&self) -> CacheInfo {
        serde_json::from_str(&self.read("demuxer-cache-state")).unwrap_or_default()
    }

    /// 优先使用完整文件的平均码率，无法获知大小时回退到音视频包速率。
    pub fn input_bitrate(&self, duration: f64) -> f64 {
        if duration > 0.
            && let Ok(size) = self.read("file-size").parse::<u64>()
            && size > 0
        {
            return size as f64 * 8. / duration;
        }
        ["video-bitrate", "audio-bitrate"]
            .iter()
            .filter_map(|key| self.read(key).parse::<f64>().ok())
            .sum()
    }

    /// 清理旧事件后替换媒体，加载完成以引擎事件为准。
    pub fn open(&mut self, location: &str) -> Result<()> {
        self.open_with_pause(location, false)
    }

    /// 在提交加载命令前设置暂停，避免续播确认、静音和音量恢复前抢先输出声音。
    pub fn open_with_pause(&mut self, location: &str, paused: bool) -> Result<()> {
        self.drain();
        self.tracks = None;
        self.media_facts = None;
        self.track_change = None;
        self.fullscreen_request = false;
        self.control(Control::Pause(paused))?;
        self.control(Control::Aspect(Aspect::Fit))?;
        self.control(Control::LoopRange(None))?;
        self.reset_output()?;
        self.control(Control::AudioDelay(0.0))?;
        self.write(self.api.set, "sub-margin-y-offset", "0")?;
        self.write(self.api.set, "sub-delay", "0")?;
        self.write(self.api.set, "sub-visibility", "yes")?;
        self.write(self.api.set, "aid", "auto")?;
        self.write(self.api.set, "secondary-sid", "no")?;
        self.write(self.api.set, "secondary-sub-visibility", "yes")?;
        self.write(self.api.set, "sid", "auto")?;
        self.load_video(location)?;
        self.restarted = false;
        self.frame_seen = false;
        self.loaded_at = None;
        self.video_config_at = None;
        self.failed = false;
        Ok(())
    }

    /// 只对应用重建的回环点播清单开放分片读取，选项限定本次加载。
    fn load_video(&self, location: &str) -> Result<()> {
        if crate::fn_quality::is_local_playlist(location) {
            return self.run(&[
                "loadfile",
                location,
                "replace",
                "-1",
                "access-references=yes,demuxer=lavf",
            ]);
        }
        self.run(&["loadfile", location, "replace"])
    }

    /// 导出当前解码帧，不包含字幕、诊断文字或播放器界面。
    pub fn export_frame(&self, target: &Path) -> Result<()> {
        if self.loaded_at.is_none() || self.failed {
            return Err("playback".into());
        }
        self.run(&[
            "screenshot-to-file",
            target.to_str().ok_or("storage")?,
            "video",
        ])
    }

    /// 加载原始来源的外挂字幕，用可读名称代替临时路径。
    pub fn attach_named(&mut self, file: &str, title: &str, lang: &str) -> Result<i32> {
        self.run(&["sub-add", file, "select", title, lang])?;
        self.control(Control::SubEnabled(true))?;
        self.tracks = None;
        self.read("sid").parse().map_err(|_| "playback".into())
    }

    /// 添加外挂轨但不抢占当前选轨，用真实轨道 ID 识别新挂载的字幕。
    fn add_unselected(&mut self, file: &str, title: &str, lang: &str) -> Result<i32> {
        let existing = self.tracks();
        self.run(&["sub-add", file, "auto", title, lang])?;
        self.tracks = None;
        let track = self
            .tracks()
            .into_iter()
            .find(|entry| {
                entry.kind == "sub"
                    && entry.external
                    && !existing
                        .iter()
                        .any(|old| old.kind == "sub" && old.id == entry.id)
            })
            .ok_or("playback")?;
        Ok(track.id)
    }

    /// 不切换主字幕，只将新挂载的外部轨道设为副字幕。
    pub fn attach_secondary(&mut self, file: &str, title: &str, lang: &str) -> Result<i32> {
        let id = self.add_unselected(file, title, lang)?;
        if let Err(error) = self.control(Control::SecondarySubtitle(id)) {
            let _ = self.run(&["sub-remove", &id.to_string()]);
            return Err(error);
        }
        Ok(id)
    }

    /// 仅替换内核已自动发现的同名外挂，先挂新轨再移除原轨，失败时保留原选择。
    pub fn index_sidecar(&mut self, original: &Path, indexed: &Path) -> Result<i32> {
        let normalize = |path: &str| -> String {
            let trimmed = path.trim_end_matches(['\r', '\n']);
            let stripped = if cfg!(windows) {
                trimmed.strip_prefix(r"\\?\").unwrap_or(trimmed)
            } else {
                trimmed
            };
            if cfg!(windows) {
                stripped.to_lowercase()
            } else {
                stripped.to_string()
            }
        };
        let original_key = normalize(original.to_str().ok_or("invalid")?);
        let count = self
            .read("track-list/count")
            .parse::<usize>()
            .unwrap_or(0)
            .min(256);
        let (old_id, language) = (0..count)
            .find_map(|index| {
                let field = |name: &str| self.read(&format!("track-list/{index}/{name}"));
                if field("type") != "sub" || field("external") != "yes" {
                    return None;
                }
                let path = field("external-filename");
                if normalize(&path) != original_key {
                    return None;
                }
                Some((field("id").parse::<i32>().ok()?, field("lang")))
            })
            .ok_or("missing")?;
        let title = original
            .file_name()
            .and_then(|name| name.to_str())
            .ok_or("invalid")?;
        let selected = self.read("sid") == old_id.to_string();
        let id = self.add_unselected(indexed.to_str().ok_or("invalid")?, title, &language)?;
        let replace = || -> Result<()> {
            if selected {
                self.write(self.api.set, "sid", &id.to_string())?;
            }
            self.run(&["sub-remove", &old_id.to_string()])
        };
        if let Err(error) = replace() {
            if selected {
                let _ = self.write(self.api.set, "sid", &old_id.to_string());
            }
            let _ = self.run(&["sub-remove", &id.to_string()]);
            self.tracks = None;
            return Err(error);
        }
        self.tracks = None;
        if selected {
            self.track_change = Some(Instant::now());
        }
        Ok(id)
    }

    /// 只替换播放器管理的音效，失败时恢复原预设并保留其他滤镜。
    fn sound_profile(&self, profile: SoundProfile, mix: &str) -> Result<()> {
        let previous = SoundProfile::current(&self.read("af"));
        if previous == profile && !profile.layout_dependent() {
            return Ok(());
        }
        if let Some((label, _)) = previous.filter() {
            self.run(&["af", "remove", label])?;
        }
        let next = profile.filter().map(|(label, filter)| {
            (
                label,
                if profile.layout_dependent() {
                    mix
                } else {
                    filter
                },
            )
        });
        if let Some((label, graph)) = next
            && let Err(error) = self.run(&["af", "add", &format!("{label}:lavfi=[{graph}]")])
        {
            if let Some((old, filter)) = previous.filter() {
                let filter = if previous.layout_dependent() && !self.mix_graph.is_empty() {
                    self.mix_graph
                } else {
                    filter
                };
                self.run(&["af", "add", &format!("{old}:lavfi=[{filter}]")])?;
            }
            return Err(error);
        }
        Ok(())
    }

    /// 仅操作本机夜间压缩器，不覆盖其他滤镜，不接受界面传入滤镜表达式。
    fn night_mode(&self, enabled: bool) -> Result<()> {
        if self.read("af").contains("@waveflow-night:") == enabled {
            return Ok(());
        }
        if !enabled {
            return self.run(&["af", "remove", "@waveflow-night"]);
        }
        let graph = format!("@waveflow-night:lavfi=[{NIGHT_FILTER}]");
        self.run(&["af", "add", &graph])
    }

    /// 以本机初始样式为基准，切换失败还原之前的属性；不强制覆盖 ASS 排版。
    fn subtitle_preset(&mut self, preset: SubtitlePreset) -> Result<()> {
        let current = SUBTITLE_PROPERTIES.map(|key| self.read(key));
        if current.iter().any(String::is_empty) {
            return Err("playback".into());
        }
        let mut values = self
            .subtitle_defaults
            .get_or_insert_with(|| current.clone())
            .clone();
        match preset {
            SubtitlePreset::Standard => {}
            SubtitlePreset::Warm => values[0] = "#FFE2A6".into(),
            SubtitlePreset::Serif => values[2] = "serif".into(),
            SubtitlePreset::Contrast => {
                values[1] = "3".into();
                values[3] = "yes".into();
            }
        }
        for (index, key) in SUBTITLE_PROPERTIES.iter().enumerate() {
            if current[index] == values[index] {
                continue;
            }
            if let Err(error) = self.write(self.api.set, key, &values[index]) {
                for (previous, value) in SUBTITLE_PROPERTIES[..index].iter().zip(&current) {
                    let _ = self.write(self.api.set, previous, value);
                }
                return Err(error);
            }
        }
        Ok(())
    }

    /// 只接受白名单动作，数值限制在交互允许范围内。
    pub fn control(&mut self, action: Control) -> Result<()> {
        if matches!(
            action,
            Control::Audio(_)
                | Control::Subtitle(_)
                | Control::SecondarySubtitle(_)
                | Control::RemoveSubtitle(_)
        ) {
            self.drain();
            self.track_change = Some(Instant::now());
            self.tracks = None;
        }
        if matches!(action, Control::Volume(_)) {
            self.local_volume()?;
        }
        if matches!(action, Control::Mute(true) | Control::AudioDevice(_))
            || matches!(action, Control::Speed(speed) if speed != 1.0)
        {
            self.pcm()?;
        }
        let set = |key: &str, value: &str| self.write(self.api.set, key, value);
        match action {
            Control::Pause(value) => set("pause", if value { "yes" } else { "no" }),
            Control::LoopRange(range) => {
                if let Some([start, end]) = range
                    && (!start.is_finite() || !end.is_finite() || start < 0.0 || end <= start)
                {
                    return Err("playback".into());
                }
                set("ab-loop-b", "no")?;
                set("ab-loop-a", "no")?;
                if let Some([start, end]) = range {
                    set("ab-loop-a", &start.to_string())?;
                    if let Err(error) = set("ab-loop-b", &end.to_string()) {
                        let _ = set("ab-loop-a", "no");
                        return Err(error);
                    }
                }
                Ok(())
            }
            Control::FrameForward => self.run(&["frame-step"]),
            Control::FrameBack => self.run(&["frame-back-step"]),
            Control::Seek(value) => {
                while let Some(start) = self.track_change {
                    if start.elapsed() >= Duration::from_millis(180)
                        || (start.elapsed() >= Duration::from_millis(16)
                            && self.read("seeking") != "yes")
                    {
                        self.track_change = None;
                        break;
                    }
                    self.drain_for(0.004);
                }
                self.drain();
                self.run(&["seek", &value.max(0.0).to_string(), "absolute+exact"])?;
                self.restarted = false;
                self.frame_seen = false;
                Ok(())
            }
            Control::Volume(value) => set("volume", &value.clamp(0.0, 100.0).to_string()),
            Control::Mute(value) => {
                set("mute", if value { "yes" } else { "no" })?;
                if !value {
                    self.resume_bitstream()?;
                }
                Ok(())
            }
            Control::Speed(value) => {
                set("speed", &value.clamp(0.25, 4.0).to_string())?;
                if value == 1.0 {
                    self.resume_bitstream()?;
                }
                Ok(())
            }
            Control::AudioDelay(value) => {
                set("audio-delay", &value.clamp(-10.0, 10.0).to_string())?;
                self.route.delay = value;
                Ok(())
            }
            Control::AudioRoute(route) => self.change_output(route),
            Control::Sdr(enabled) => {
                self.map_sdr = enabled;
                self.sync_target();
                Ok(())
            }
            Control::SdrTransfer(transfer) => {
                self.sdr_transfer = transfer;
                self.sync_target();
                Ok(())
            }
            Control::Brightness(value) => set("brightness", &value.clamp(-100, 100).to_string()),
            Control::Contrast(value) => set("contrast", &value.clamp(-100, 100).to_string()),
            Control::Saturation(value) => set("saturation", &value.clamp(-100, 100).to_string()),
            Control::Aspect(mode) => {
                let ratio = match mode {
                    Aspect::Wide => "16:9",
                    Aspect::Classic => "4:3",
                    Aspect::Cinema => "2.39",
                    Aspect::Fit | Aspect::Fill => "no",
                };
                set("video-aspect-override", ratio)?;
                set(
                    "panscan",
                    if matches!(mode, Aspect::Fill) {
                        "1"
                    } else {
                        "0"
                    },
                )
            }
            Control::PreviousSubtitle => self.run(&["sub-seek", "-1"]),
            Control::NextSubtitle => self.run(&["sub-seek", "1"]),
            Control::Diagnostics { height, rows } => {
                if rows.is_empty() {
                    self.run(&["osd-overlay", "1", "none", ""])?;
                } else {
                    let required = 112 + rows.len().min(24) as u32 * 20;
                    self.run(&[
                        "osd-overlay",
                        "1",
                        "ass-events",
                        &diagnostic_osd(&rows),
                        "0",
                        &height.clamp(required.max(360), 8192).to_string(),
                    ])?;
                }
                self.diagnostics = !rows.is_empty();
                Ok(())
            }
            Control::Delay(value) => set("sub-delay", &value.clamp(-60.0, 60.0).to_string()),
            Control::Scale(value) => set("sub-scale", &value.clamp(0.5, 2.5).to_string()),
            Control::SubPreset(value) => self.subtitle_preset(value),
            Control::SubPosition(value) => set("sub-pos", &value.clamp(0.0, 100.0).to_string()),
            Control::SubInset(value) => set("sub-margin-y-offset", &value.min(320).to_string()),
            Control::SubEnabled(enabled) => {
                let value = if enabled { "yes" } else { "no" };
                set("secondary-sub-visibility", value)?;
                set("sub-visibility", value)
            }
            Control::RemoveSubtitle(id) => {
                if id <= 0
                    || !self
                        .tracks()
                        .iter()
                        .any(|track| track.kind == "sub" && track.external && track.id == id)
                {
                    return Err("invalid".into());
                }
                self.run(&["sub-remove", &id.to_string()])
            }
            Control::SecondarySubtitle(0) => set("secondary-sid", "no"),
            Control::SecondarySubtitle(id) => {
                let primary = self.read("sid").parse::<i32>().map_err(|_| "invalid")?;
                if primary == id
                    || !self
                        .tracks()
                        .iter()
                        .any(|entry| entry.kind == "sub" && entry.id == id)
                {
                    return Err("invalid".into());
                }
                set("secondary-sid", &id.to_string())?;
                set("secondary-sub-visibility", "yes")
            }
            Control::AudioDevice(device) => {
                if device != "auto"
                    && !self
                        .audio_devices()
                        .1
                        .iter()
                        .any(|(name, _)| name == &device)
                {
                    return Err("invalid".into());
                }
                set("audio-device", &device)
            }
            Control::Audio(id) => {
                if self.read("aid") == id.to_string() {
                    return Ok(());
                }
                if self.route.profile.layout_dependent() {
                    self.sound_profile(SoundProfile::Original, "")?;
                    self.mix_graph = "";
                }
                let result = self.write(self.api.set, "aid", &id.to_string());
                if result.is_err() {
                    let _ = self.refresh_mix();
                }
                result
            }
            Control::Subtitle(0) => {
                set("secondary-sid", "no")?;
                set("sid", "no")
            }
            Control::Subtitle(id) => {
                if self.read("secondary-sid") == id.to_string() {
                    set("secondary-sid", "no")?;
                }
                set("sid", &id.to_string())?;
                set("secondary-sub-visibility", "yes")?;
                set("sub-visibility", "yes")
            }
            Control::Stop => {
                self.output_check = None;
                if self.diagnostics {
                    self.control(Control::Diagnostics {
                        height: 0,
                        rows: Vec::new(),
                    })?;
                }
                self.run(&["stop"])?;
                self.failed = false;
                self.loaded_at = None;
                self.video_config_at = None;
                self.media_facts = None;
                Ok(())
            }
        }
    }

    /// 消费已排队的启动、就绪和结束事件；结束原因 4 表示播放失败。
    fn drain(&mut self) {
        self.drain_for(0.0);
    }

    /// 仅首个事件允许等待；切轨后收到重启完成事件即可定位，未发事件时由调用方限时兜底。
    fn drain_for(&mut self, mut timeout: f64) {
        loop {
            let event = unsafe { &*(self.api.event)(self.handle as Handle, timeout) };
            timeout = 0.0;
            match event.id {
                0 => break,
                6 => {
                    self.restarted = false;
                    self.frame_seen = false;
                    self.loaded_at = None;
                    self.video_config_at = None;
                    self.media_facts = None;
                    self.failed = false;
                }
                7 => {
                    self.loaded_at = None;
                    self.video_config_at = None;
                    self.media_facts = None;
                    self.failed =
                        !event.data.is_null() && unsafe { *event.data.cast::<c_int>() } == 4;
                }
                8 => {
                    self.loaded_at = Some(Instant::now());
                    self.media_facts = None;
                    self.failed = false;
                    self.sync_target();
                    let tracks = self.tracks();
                    if let Some(id) = unlabelled_subtitle(&tracks) {
                        self.tracks = None;
                        self.track_change = Some(Instant::now());
                        let _ = self.write(self.api.set, "sid", &id.to_string());
                    } else {
                        self.tracks = Some(tracks);
                    }
                }
                17 if self.loaded_at.is_some() => {
                    self.media_facts = None;
                    self.video_config_at.get_or_insert_with(Instant::now);
                    self.refresh_curve();
                }
                22 if self.loaded_at.is_some() && event.userdata == 3 => self.refresh_curve(),
                18 if self.loaded_at.is_some() => {
                    let _ = self.refresh_mix();
                }
                21 => {
                    self.track_change = None;
                    self.restarted = self.loaded_at.is_some();
                    self.media_facts = None;
                }
                22 if event.userdata == 1 => self.tracks = None,
                22 if event.userdata == 2 => {
                    self.audio_revision = self.audio_revision.wrapping_add(1);
                }
                16 if !event.data.is_null() => {
                    let message = unsafe { &*event.data.cast::<ClientMessage>() };
                    if message.count == 1
                        && unsafe { CStr::from_ptr(*message.args) } == c"wf-fullscreen"
                    {
                        self.fullscreen_request = true;
                    }
                }
                _ => {}
            }
        }
    }

    /// 按片源和渲染目标同步显示管线：SDR 用着色器补上 sRGB 传递曲线，HDR 交给自动映射。
    fn sync_target(&mut self) {
        if self.map_sdr {
            let _ = self.write(self.api.set, "target-prim", "bt.709");
            let _ = self.write(self.api.set, "target-trc", "srgb");
        } else {
            let _ = self.write(self.api.set, "target-prim", "auto");
            let _ = self.write(self.api.set, "target-trc", "auto");
        }
        self.refresh_curve();
    }

    /// 仅在自动策略、SDR 片源和 SDR 目标同时成立时启用显示曲线着色器。
    fn shader_active(&self) -> bool {
        if !matches!(self.sdr_transfer, SdrTransfer::Auto) || self.display_shader.is_empty() {
            return false;
        }
        presentation::needs_curve(
            &self.read("video-params/gamma"),
            &self.read("video-params/primaries"),
            &self.read("video-target-params/gamma"),
            &self.read("video-target-params/primaries"),
        )
    }

    /// 读取当前轨道的稳定 ID，不把列表下标当作音轨或字幕编号。
    fn tracks(&self) -> Vec<Track> {
        let count = self
            .read("track-list/count")
            .parse::<usize>()
            .unwrap_or(0)
            .min(256);
        let mut tracks = Vec::new();
        for index in 0..count {
            let field = |name: &str| self.read(&format!("track-list/{index}/{name}"));
            let kind = field("type");
            if kind == "audio" || kind == "sub" {
                tracks.push(Track {
                    id: field("id").parse().unwrap_or_default(),
                    stream_index: field("ff-index").parse().ok(),
                    external: field("external") == "yes",
                    calibrated: false,
                    kind,
                    lang: field("lang"),
                    title: field("title"),
                    selected: field("selected") == "yes" && field("main-selection") != "1",
                    forced: field("forced") == "yes",
                    codec: field("codec"),
                    channels: field("demux-channel-count").parse().ok(),
                });
            }
        }
        tracks
    }

    /// 只在设备变更或展开音频页时按需枚举，不把设备列表塞进每轮快照。
    pub fn audio_devices(&self) -> (String, Vec<(String, String)>) {
        let count = self
            .read("audio-device-list/count")
            .parse::<usize>()
            .unwrap_or_default()
            .min(128);
        let entries = (0..count)
            .filter_map(|index| {
                let name = self.read(&format!("audio-device-list/{index}/name"));
                if name.is_empty() || name == "auto" {
                    return None;
                }
                let label = self.read(&format!("audio-device-list/{index}/description"));
                Some((name, label))
            })
            .collect();
        (self.read("audio-device"), entries)
    }

    /// 仅在本地原盘加载完成时读取一次播放列表，编号取自实际轨道而非文件顺序。
    pub fn disc_playlists(&self) -> Vec<crate::sources::Version> {
        if self.loaded_at.is_none() || !self.read("path").starts_with("bluray://") {
            return Vec::new();
        }
        let current = self.read("current-edition");
        let count = self
            .read("edition-list/count")
            .parse::<usize>()
            .unwrap_or_default()
            .min(4096);
        let entries: Vec<_> = (0..count)
            .filter_map(|index| {
                let prefix = format!("edition-list/{index}");
                let active = self.read(&format!("{prefix}/id")) == current;
                crate::disc::version(&self.read(&format!("{prefix}/title")), active)
            })
            .collect();
        if !entries.iter().any(|entry| entry.active) {
            return Vec::new();
        }
        entries
    }

    /// 只在媒体加载后按需读取章节，跳过无效时间，不向轮询快照重复附加列表。
    pub fn chapters(&self) -> Vec<Chapter> {
        if self.loaded_at.is_none() {
            return Vec::new();
        }
        let count = self
            .read("chapter-list/count")
            .parse::<usize>()
            .unwrap_or_default()
            .min(4096);
        let mut chapters = Vec::new();
        for index in 0..count {
            let field = format!("chapter-list/{index}");
            let Ok(time) = self.read(&format!("{field}/time")).parse::<f64>() else {
                continue;
            };
            if time.is_finite() && time >= 0.0 {
                chapters.push(Chapter {
                    time,
                    title: self.read(&format!("{field}/title")),
                });
            }
        }
        chapters.sort_by(|left, right| left.time.total_cmp(&right.time));
        chapters
    }

    pub fn source_fps(&self) -> Option<f64> {
        self.read("container-fps")
            .parse::<f64>()
            .ok()
            .filter(|fps| fps.is_finite() && *fps > 0.)
    }

    /// 只在诊断面板打开时采集输入信号和真实音频输出，不把色彩标记当作显示器能力。
    pub fn signal(&self) -> Signal {
        let hardware = self.read("video-params/hw-pixelformat");
        let filters = self.read("af");
        let number = |key| {
            self.read(key)
                .parse::<f64>()
                .ok()
                .filter(|value| value.is_finite())
        };
        Signal {
            #[cfg(debug_assertions)]
            render: std::env::var_os("WAVEFLOW_BUFFER_TEST")
                .is_some()
                .then(|| self.render_sample()),
            #[cfg(debug_assertions)]
            subtitle_style: SUBTITLE_PROPERTIES.map(|key| self.read(key)),
            buffer_bytes: self.read("demuxer-max-bytes").parse().ok(),
            forward_bytes: None,
            stalls: 0,
            recovery_seconds: 1,
            startup: Startup::default(),
            container: self.read("file-format"),
            file_size: self.read("file-size").parse().ok(),
            video_bitrate: number("video-bitrate"),
            audio_bitrate: number("audio-bitrate"),
            audio_channels: self.read("audio-params/channels"),
            audio_rate: self.read("audio-params/samplerate").parse().ok(),
            cache_end: number("demuxer-cache-time"),
            cache_seconds: number("demuxer-cache-duration"),
            network: self.read("demuxer-via-network") == "yes",
            transcoding: false,
            fps: self.source_fps(),
            estimated_fps: number("estimated-vf-fps").filter(|fps| *fps > 0.0),
            display_hz: number("display-fps").filter(|hz| *hz > 0.0),
            target_transfer: self.read("video-target-params/gamma"),
            display_hdr: None,
            target_primaries: self.read("video-target-params/primaries"),
            input_levels: self.read("video-params/colorlevels"),
            output_levels: self.read("video-target-params/colorlevels"),
            target_trc: self.read("target-trc"),
            brightness: number("brightness").unwrap_or_default() as i32,
            contrast: number("contrast").unwrap_or_default() as i32,
            saturation: number("saturation").unwrap_or_default() as i32,
            channel_mode: self.read("audio-channels"),
            night_mode: filters.contains("@waveflow-night:"),
            sound_profile: SoundProfile::current(&filters),
            aspect: number("video-params/aspect"),
            panscan: number("panscan"),
            pixel_format: if hardware.is_empty() {
                self.read("video-params/pixelformat")
            } else {
                hardware
            },
            primaries: self.read("video-params/primaries"),
            transfer: self.read("video-params/gamma"),
            dynamic_range: presentation::dynamic_range(
                &self.read("video-params/gamma"),
                &self.read("video-params/colormatrix"),
                self.read("current-tracks/video/dolby-vision-profile")
                    .parse()
                    .ok(),
                number("video-params/scene-avg").is_some(),
                number("video-params/max-luma").is_some_and(|peak| peak > 0.0),
            ),
            decode_policy: self.read("hwdec"),
            upscaler: self.read("scale"),
            deband: self.read("deband") == "yes",
            deinterlace: self.read("deinterlace"),
            deinterlacing: self.read("deinterlace-active") == "yes",
            subtitle_peak: self.read("sub-hdr-peak"),
            bitmap_peak: self.read("image-subs-hdr-peak"),
            sdr_shader: self.curve_applied,
            audio_output: self.read("current-ao"),
            output_format: self.read("audio-out-params/format"),
            speakers: self.read("audio-out-params/channels"),
            sample_rate: self.read("audio-out-params/samplerate").parse().ok(),
            bytes_per_second: self.read("cache-speed").parse().ok(),
        }
    }

    pub fn loaded_at(&self) -> Option<Instant> {
        self.loaded_at
    }

    pub fn video_config_at(&self) -> Option<Instant> {
        self.video_config_at
    }

    /// 提供受限的播放及诊断快照；不回传媒体路径、请求头或字幕文本。
    pub fn snapshot(&mut self) -> Snapshot {
        self.drain();
        if self.loaded_at.is_none() {
            return Snapshot {
                failed: self.failed,
                audio_revision: self.audio_revision,
                fullscreen_request: std::mem::take(&mut self.fullscreen_request),
                ..Default::default()
            };
        }
        self.check_output();
        let frame_ready = self.video_frame_ready();
        if self.tracks.is_none() {
            self.tracks = Some(self.tracks());
        }
        if self.media_facts.is_none() {
            let facts = MediaFacts::read(self);
            self.media_facts = Some(facts);
        }
        let (width, height, codec, decoder, renderer) = match &self.media_facts {
            Some(facts) => (
                facts.width,
                facts.height,
                facts.codec.clone(),
                facts.decoder.clone(),
                facts.renderer.clone(),
            ),
            None => Default::default(),
        };
        let flag = |key| self.read(key) == "yes";
        let number = |key| {
            self.read(key)
                .parse::<f64>()
                .ok()
                .filter(|value| value.is_finite())
        };
        let sub_enabled = flag("sub-visibility");
        Snapshot {
            conserve: false,
            source_fps: None,
            frame_ready,
            network: false,
            audio_revision: self.audio_revision,
            bitstream: self.read("audio-out-params/format").starts_with("spdif-"),
            stale_opening: false,
            sync_failed: false,
            signal: None,
            loaded: true,
            failed: self.failed,
            paused: flag("pause"),
            buffering: flag("paused-for-cache"),
            seeking: flag("seeking"),
            ended: flag("eof-reached"),
            position: number("time-pos").unwrap_or_default(),
            duration: number("duration").unwrap_or_default(),
            volume: number("volume").unwrap_or_default(),
            muted: flag("mute"),
            speed: number("speed").unwrap_or(1.0),
            diagnostics: self.diagnostics,
            audio_delay: number("audio-delay").unwrap_or_default(),
            sub_delay: number("sub-delay").unwrap_or_default(),
            sub_scale: number("sub-scale").unwrap_or(1.0),
            sub_position: number("sub-pos").unwrap_or(100.0),
            sub_inset: number("sub-margin-y-offset").unwrap_or_default() as u32,
            sub_enabled,
            secondary_subtitle: self.read("secondary-sid").parse().unwrap_or_default(),
            tracks: self.tracks.clone().unwrap_or_default(),
            codec,
            decoder,
            renderer,
            width,
            height,
            dropped: number("frame-drop-count").unwrap_or_default() as u64,
            decoder_dropped: number("decoder-frame-drop-count").unwrap_or_default() as u64,
            avsync: number("avsync"),
            cache: number("demuxer-cache-duration").unwrap_or_default(),
            subtitle_visible: sub_enabled && number("sub-start").is_some(),
            cursor: flag("mouse-pos/hover").then(|| {
                (
                    number("mouse-pos/x").unwrap_or_default() as i32,
                    number("mouse-pos/y").unwrap_or_default() as i32,
                )
            }),
            fullscreen_request: std::mem::take(&mut self.fullscreen_request),
        }
    }
}

/// 限制诊断文本长度并去掉 ASS 控制字符，所有定位与绘制指令仅由内核生成。
fn plain_osd(text: &str) -> String {
    text.chars()
        .filter(|ch| !ch.is_control() && !matches!(ch, '{' | '}' | '\\'))
        .take(52)
        .collect()
}

/// 在原生画面上绘制紧凑信息卡，分区标题用暖色，短窗口内收紧行距。
fn diagnostic_osd(rows: &[[String; 2]]) -> String {
    let rows = &rows[..rows.len().min(24)];
    let bottom = 22 + rows.len() * 20;
    let edge = bottom - 12;
    let mut events = vec![format!(
        r"{{\an7\pos(16,60)\bord0\shad0\1c&H161311&\1a&H35&\p1}}m 12 0 l 390 0 b 398 0 402 4 402 12 l 402 {edge} b 402 {bottom} 398 {bottom} 390 {bottom} l 12 {bottom} b 4 {bottom} 0 {bottom} 0 {edge} l 0 12 b 0 4 4 0 12 0"
    )];
    for (index, [label, value]) in rows.iter().enumerate() {
        let top = 72 + index * 20;
        let left = if label.is_empty() { 32 } else { 142 };
        let color = if value.is_empty() { "85BCFF" } else { "C2BBB6" };
        for (offset, tint, text) in [(32, color, label), (left, "FFFFFF", value)] {
            if text.is_empty() {
                continue;
            }
            events.push(format!(
                r"{{\an7\pos({offset},{top})\fnSegoe UI\fs16\bord0\shad0\1c&H{tint}&\q2\clip(26,60,408,600)}}{}",
                plain_osd(text)
            ));
        }
    }
    events.join("\n")
}

/// 仅对唯一、无语言与标题的普通字幕补选，不改动已有默认轨道或强制字幕。
fn unlabelled_subtitle(tracks: &[Track]) -> Option<i32> {
    let mut subs = tracks.iter().filter(|track| track.kind == "sub");
    let only = subs.next()?;
    (subs.next().is_none()
        && !only.selected
        && !only.forced
        && matches!(only.lang.as_str(), "" | "und")
        && only.title.is_empty())
    .then_some(only.id)
}

impl Drop for Player {
    /// 先销毁播放上下文，再由 Rust 卸载动态库。
    fn drop(&mut self) {
        unsafe { (self.api.destroy)(self.handle as Handle) }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::process::Command;

    #[test]
    fn shader_cache_reuses_only_valid_directories() {
        let temp = tempfile::tempdir().unwrap();
        let directory = temp.path().join("着色器 缓存");
        assert_eq!(shader_directory(Path::new("relative")), None);
        assert_eq!(shader_directory(&directory), directory.to_str());
        let file = directory.join("sample");
        std::fs::write(&file, b"existing").unwrap();
        assert_eq!(shader_directory(&directory), directory.to_str());
        assert_eq!(shader_directory(&file), None);
        assert_eq!(shader_directory(&file.join("nested")), None);
        assert_eq!(std::fs::read(&file).unwrap(), b"existing");
    }

    /// 测量稳定区间的峰值，不经扬声器输出，也不将合成测试信号落盘。
    fn filtered_peak(amplitude: f32) -> f32 {
        let signal = format!("aevalsrc={amplitude}*sin(2*PI*1000*t):s=48000:d=1");
        let output = Command::new("ffmpeg")
            .args(["-v", "error", "-f", "lavfi", "-i", &signal])
            .args(["-af", NIGHT_FILTER, "-f", "f32le", "-"])
            .output()
            .unwrap();
        assert!(output.status.success());
        assert_eq!(output.stdout.len(), 48000 * 4);
        output.stdout[24000 * 4..]
            .chunks_exact(4)
            .map(|bytes| f32::from_le_bytes(bytes.try_into().unwrap()).abs())
            .fold(0.0, f32::max)
    }

    /// 夜间模式保留低电平信号，衰减高电平信号，不能以整体降低音量代替。
    #[test]
    #[ignore = "需要本机 FFmpeg 的 acompressor 滤镜"]
    fn night_mode_dynamics() {
        let quiet = filtered_peak(0.02);
        let loud = filtered_peak(0.8);
        assert!((quiet - 0.02).abs() < 0.001, "quiet={quiet}");
        assert!((0.1..0.24).contains(&loud), "loud={loud}");
    }

    /// 轨道元数据不能改变原生浮层的排版或注入 ASS 事件。
    #[test]
    fn diagnostics_strip_ass_tags() {
        let data = diagnostic_osd(&[["帧率".into(), "24 fps\n{\\pos(1,2)}".into()]]);
        assert_eq!(data.lines().count(), 3);
        assert_eq!(data.matches(r"\p1").count(), 1);
        assert!(data.contains("24 fps"));
        assert!(!data.contains(r"\pos(1,2)"));
    }

    /// 只有一条无标签的普通字幕可以兜底选中，不能越过强制、显式语言和已选轨。
    #[test]
    fn subtitle_fallback_is_narrow() {
        let mut track = Track {
            id: 7,
            stream_index: None,
            external: false,
            calibrated: false,
            kind: "sub".into(),
            lang: "und".into(),
            title: String::new(),
            selected: false,
            forced: false,
            codec: "subrip".into(),
            channels: None,
        };
        assert_eq!(unlabelled_subtitle(std::slice::from_ref(&track)), Some(7));
        assert_eq!(unlabelled_subtitle(&[track.clone(), track.clone()]), None);
        track.forced = true;
        assert_eq!(unlabelled_subtitle(std::slice::from_ref(&track)), None);
        track.forced = false;
        track.lang = "eng".into();
        assert_eq!(unlabelled_subtitle(std::slice::from_ref(&track)), None);
        track.lang.clear();
        track.selected = true;
        assert_eq!(unlabelled_subtitle(&[track]), None);
    }
}
