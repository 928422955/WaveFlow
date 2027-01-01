mod audio_sidecar;
mod caption;
#[cfg(test)]
mod caption_tests;
mod effects;
#[cfg(test)]
mod effects_tests;
mod framing;
#[cfg(debug_assertions)]
mod measurement;
mod output;
#[cfg(all(test, windows))]
mod render_tests;
mod shaders;
pub use output::AudioRoute;
mod output_profile;
mod presentation;
pub use presentation::Presentation;
mod snapshot;
pub use snapshot::{SnapshotCache, SnapshotReply};
mod init;
use init::{create_handle, read_handle, run_handle, write_handle};
mod types;
use types::*;
pub use types::{
    Aspect, CacheInfo, Chapter, Control, Preview, SdrTransfer, Signal, Snapshot, SoundProfile,
    Startup, SubtitlePreset, Track,
};
mod controls;
mod state;

use crate::Result;
use std::ffi::{CStr, c_char, c_int, c_void};
use std::path::{Path, PathBuf};
use std::ptr;
use std::time::{Duration, Instant};

type Handle = *mut c_void;
type Setter = unsafe extern "C" fn(Handle, *const c_char, *const c_char) -> c_int;
type Getter = unsafe extern "C" fn(Handle, *const c_char) -> *mut c_char;

const SUBTITLE_PROPERTIES: [&str; 4] = ["sub-color", "sub-outline-size", "sub-font", "sub-bold"];

const NIGHT_FILTER: &str =
    "acompressor=threshold=0.1:ratio=5:attack=4:release=300:link=maximum:detection=peak";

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

const RESTORE_PROPERTIES: [&str; 23] = [
    "volume",
    "mute",
    "speed",
    "audio-delay",
    "sub-delay",
    "sub-scale",
    "sub-pos",
    "sub-margin-y-offset",
    "sub-visibility",
    "secondary-sub-visibility",
    "video-aspect-override",
    "panscan",
    "brightness",
    "contrast",
    "saturation",
    "hwdec",
    "deinterlace",
    "scale",
    "deband",
    "deband-threshold",
    "deband-grain",
    "sub-hdr-peak",
    "image-subs-hdr-peak",
];

struct PendingRestore {
    aid: String,
    sid: String,
    secondary_sid: String,
    position: Option<f64>,
    playing: bool,
}

struct RestoreState {
    route: AudioRoute,
    properties: Vec<(&'static str, String)>,
    pending: PendingRestore,
}

pub struct Player {
    #[cfg(debug_assertions)]
    initialization: measurement::Initialization,
    restarted: bool,
    frame_seen: bool,
    subtitle_defaults: Option<[String; caption::KEYS.len()]>,
    diagnostics: bool,
    tracks: Option<Vec<Track>>,
    media_facts: Option<MediaFacts>,
    track_change: Option<Instant>,
    audio_revision: u32,
    route: AudioRoute,
    preferred_route: Option<AudioRoute>,
    sidecars: audio_sidecar::AudioFiles,
    framing: Option<framing::Framing>,
    output_check: Option<(Instant, Option<i32>)>,
    mix_graph: String,
    fullscreen_request: bool,
    api: Api,
    handle: usize,
    location: Option<String>,
    window: Option<usize>,
    shader_cache: Option<PathBuf>,
    profile: Option<output_profile::OutputProfile>,
    output_failure: bool,
    recovering_output: bool,
    pending_restore: Option<PendingRestore>,
    loaded_at: Option<Instant>,
    video_config_at: Option<Instant>,
    failed: bool,
    map_sdr: bool,
    sdr_transfer: SdrTransfer,
    display_shader: String,
    shaders: shaders::Chain,
    curve_applied: bool,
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
        #[cfg(debug_assertions)]
        let initializing = Instant::now();
        let (handle, profile) = if window.is_some() {
            let (profile, handle) =
                output_profile::run_ladder(output_profile::OutputProfile::LADDER, |profile| {
                    create_handle(&api, window, cache, Some(profile))
                })
                .map_err(|_| "engineInit")?;
            (handle, Some(profile))
        } else {
            (create_handle(&api, window, cache, None)?, None)
        };
        #[cfg(debug_assertions)]
        let initialize_ms = initializing.elapsed().as_millis();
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
            preferred_route: None,
            sidecars: Default::default(),
            framing: None,
            output_check: None,
            mix_graph: String::new(),
            fullscreen_request: false,
            api,
            handle,
            location: None,
            window,
            shader_cache: cache.map(Path::to_path_buf),
            profile,
            output_failure: false,
            recovering_output: false,
            pending_restore: None,
            loaded_at: None,
            video_config_at: None,
            failed: false,
            map_sdr: false,
            sdr_transfer: SdrTransfer::Auto,
            curve_applied: false,
            display_shader: String::new(),
            shaders: shaders::Chain::default(),
        };
        if window.is_some() {
            player.display_shader = prepare_display_shader();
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
        if self.handle == 0 {
            return Err("playback".into());
        }
        write_handle(self.handle as Handle, setter, key, value)
    }

    /// 拷贝属性后立即释放 mpv 分配的字符串，不可用属性按空值处理。
    fn read(&self, key: &str) -> String {
        if self.handle == 0 {
            return String::new();
        }
        read_handle(&self.api, self.handle as Handle, key)
    }

    /// 使用参数数组而非命令字符串，文件名中的空格和特殊字符不参与解析。
    fn run(&self, args: &[&str]) -> Result<()> {
        if self.handle == 0 {
            return Err("playback".into());
        }
        run_handle(&self.api, self.handle as Handle, args)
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
        self.sidecars = Default::default();
        self.tracks = None;
        self.media_facts = None;
        self.track_change = None;
        self.fullscreen_request = false;
        self.output_failure = false;
        self.pending_restore = None;
        self.location = Some(location.to_owned());
        self.control(Control::Pause(paused))?;
        self.control(Control::Aspect(Aspect::Fit))?;
        if self.read("tone-mapping") != "auto" {
            let _ = self.write(self.api.set, "tone-mapping", "auto");
        }
        if self.framing.is_some() {
            self.frame_video(framing::Framing::default())?;
        }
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

    /// 以本机初始样式为基准，切换失败还原之前的属性；不强制覆盖 ASS 排版。
    fn subtitle_preset(&mut self, preset: SubtitlePreset) -> Result<()> {
        let current = caption::KEYS.map(|key| self.read(key));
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
        self.write_caption(current, values)
    }

    /// 输出重建前只采集可安全恢复的用户状态，不复制路径到日志或界面。
    fn capture_restore(&self) -> RestoreState {
        let position = self
            .loaded_at
            .and_then(|_| self.read("time-pos").parse::<f64>().ok())
            .filter(|value| value.is_finite())
            .map(|value| value.max(0.0));
        let pending = PendingRestore {
            aid: self.read("aid"),
            sid: self.read("sid"),
            secondary_sid: self.read("secondary-sid"),
            position,
            playing: self.read("pause") != "yes",
        };
        let properties = RESTORE_PROPERTIES
            .iter()
            .chain(caption::KEYS.iter())
            .map(|key| (*key, self.read(key)))
            .collect();
        RestoreState {
            route: self.route.clone(),
            properties,
            pending,
        }
    }

    /// 渲染输出失效时依次尝试余下组合；每项只尝试一次，耗尽后停止重试。
    fn recover_output(&mut self) {
        if !self.output_failure || self.recovering_output {
            return;
        }
        self.output_failure = false;
        let Some(current) = self.profile else {
            return;
        };
        let Some(location) = self.location.clone() else {
            return;
        };
        self.recovering_output = true;
        let restore = self.capture_restore();
        let mut profiles = current.following().peekable();
        if profiles.peek().is_none() {
            self.failed = true;
            self.recovering_output = false;
            return;
        }
        let old = self.handle as Handle;
        self.handle = 0;
        unsafe { (self.api.destroy)(old) };
        let mut chosen = None;
        for profile in profiles {
            match create_handle(
                &self.api,
                self.window,
                self.shader_cache.as_deref(),
                Some(profile),
            ) {
                Ok(handle) => {
                    chosen = Some((profile, handle));
                    break;
                }
                Err(_) => {}
            }
        }
        let Some((profile, handle)) = chosen else {
            self.failed = true;
            self.recovering_output = false;
            return;
        };
        self.handle = handle;
        self.profile = Some(profile);
        self.tracks = None;
        self.media_facts = None;
        self.track_change = None;
        self.loaded_at = None;
        self.video_config_at = None;
        self.output_check = None;
        self.curve_applied = false;
        self.restarted = false;
        self.frame_seen = false;
        self.failed = false;
        self.diagnostics = false;
        self.fullscreen_request = false;
        self.mix_graph.clear();
        self.audio_revision = self.audio_revision.wrapping_add(1);
        self.display_shader = prepare_display_shader();
        self.shaders.applied.clear();
        self.apply_shaders(false);
        if self.open_with_pause(&location, true).is_err() {
            self.failed = true;
            self.recovering_output = false;
            return;
        }
        if self.apply_route(restore.route.clone()).is_err() {
            let fallback = AudioRoute {
                device: "auto".into(),
                ..Default::default()
            };
            let _ = self.apply_route(fallback);
        }
        for (key, value) in restore.properties {
            if value.is_empty() {
                continue;
            }
            let _ = self.write(self.api.set, key, &value);
        }
        self.pending_restore = Some(restore.pending);
        self.recovering_output = false;
        self.drain();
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
        if self.handle != 0 {
            unsafe { (self.api.destroy)(self.handle as Handle) }
        }
    }
}

#[cfg(test)]
mod tests;
