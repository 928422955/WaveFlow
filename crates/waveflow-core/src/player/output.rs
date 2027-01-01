use super::{Player, SoundProfile};
use crate::Result;
use serde::Deserialize;
use std::time::{Duration, Instant};

#[derive(Clone, Copy, Debug, Default, PartialEq, Deserialize)]
#[serde(rename_all = "camelCase")]
pub enum OutputMode {
    #[default]
    Shared,
    Exclusive,
    Bitstream,
}

#[derive(Clone, Copy, Debug, Default, PartialEq, Deserialize)]
pub enum Channels {
    #[default]
    #[serde(rename = "auto")]
    Auto,
    #[serde(rename = "stereo")]
    Stereo,
    #[serde(rename = "5.1")]
    Surround,
    #[serde(rename = "7.1")]
    Wide,
}

#[derive(Clone, Debug, Default, Deserialize, PartialEq)]
pub struct AudioRoute {
    pub(super) device: String,
    pub(super) mode: OutputMode,
    pub(super) channels: Channels,
    pub(super) profile: SoundProfile,
    pub(super) night: bool,
    pub(super) delay: f64,
    #[serde(default)]
    pub(super) eq: [i8; 10],
    #[serde(default, rename = "replayGain")]
    pub(super) replay_gain: bool,
}

impl AudioRoute {
    fn processing(&self) -> bool {
        self.eq != [0; 10]
            || self.replay_gain
            || self.night
            || self.profile != SoundProfile::Original
    }

    /// 仅允许用户明确选择的 WASAPI 端点透传，处理音量或音效时退回 PCM。
    fn bitstream(&self, speed: f64, muted: bool) -> &'static str {
        if self.device.starts_with("wasapi/")
            && self.mode == OutputMode::Bitstream
            && self.channels == Channels::Auto
            && !self.processing()
            && speed == 1.0
            && !muted
        {
            return "ac3,eac3,dts-hd,truehd";
        }
        ""
    }
}

#[derive(Debug, PartialEq)]
pub(super) enum AudioDeviceAction {
    Keep,
    FallbackAuto,
    Restore(AudioRoute),
}

/// 端点列表变化时只做一次有限决策：掉线退到系统默认，恢复后回到首选设备。
pub(super) fn audio_device_action(
    preferred: &Option<AudioRoute>,
    current: &AudioRoute,
    available: &[(String, String)],
) -> AudioDeviceAction {
    let exists = |device: &str| available.iter().any(|(name, _)| name == device);
    if current.device != "auto" {
        return if exists(&current.device) {
            AudioDeviceAction::Keep
        } else {
            AudioDeviceAction::FallbackAuto
        };
    }
    if let Some(preferred) = preferred
        .as_ref()
        .filter(|route| route.device != "auto" && exists(&route.device))
    {
        AudioDeviceAction::Restore(preferred.clone())
    } else {
        AudioDeviceAction::Keep
    }
}

fn fallback_route(route: &AudioRoute) -> AudioRoute {
    AudioRoute {
        device: "auto".into(),
        mode: OutputMode::Shared,
        channels: Channels::Auto,
        ..route.clone()
    }
}

fn record_preference(preferred: &mut Option<AudioRoute>, route: AudioRoute) {
    *preferred = (route.device != "auto").then_some(route);
}

/// 输出已建立就结束探测；暂停、定位和缓冲时不把时钟停顿当作设备失败。
fn needs_shared(elapsed: Duration, playing: bool, driver: &str, format: &str) -> bool {
    playing
        && elapsed >= Duration::from_secs(2)
        && (driver.is_empty() || driver == "null" || format.is_empty())
}

/// 下混时保证中置权重高于前置，按声道名称处理侧环绕和后环绕；未知布局保持原有均衡器。
fn voice_filter(layout: &str, stereo: bool) -> &'static str {
    match (layout, stereo) {
        ("5.1", true) => "pan=stereo|FL=0.35*FL+0.45*FC+0.17*BL|FR=0.35*FR+0.45*FC+0.17*BR",
        ("5.1(side)", true) => "pan=stereo|FL=0.35*FL+0.45*FC+0.17*SL|FR=0.35*FR+0.45*FC+0.17*SR",
        ("7.1", true) => {
            "pan=stereo|FL=0.32*FL+0.42*FC+0.12*SL+0.12*BL|FR=0.32*FR+0.42*FC+0.12*SR+0.12*BR"
        }
        ("stereo", _) => {
            "dialoguenhance=enhance=1.5,pan=stereo|FL=0.78*FL+0.28*FC|FR=0.78*FR+0.28*FC,alimiter=limit=0.96:level=0:latency=1"
        }
        _ => "volume=-3dB,equalizer=f=2200:t=q:w=0.8:g=3",
    }
}

/// 将多声道折叠到双耳，远耳信号低通并延迟半毫秒；不依赖外部脉冲响应。
fn headphone_filter(layout: &str) -> &'static str {
    macro_rules! binaural {
        ($mix:literal) => {
            concat!($mix, ",asplit=2[near][other];[other]pan=stereo|FL=FR|FR=FL,lowpass=f=1800:p=1,adelay=0.5:all=1[far];[near][far]amix=inputs=2:duration=first:weights='0.8 0.2':normalize=0")
        };
    }
    match layout {
        "5.1" => binaural!(
            "adelay=0|0|0|0|2|2,pan=stereo|FL=0.39*FL+0.27*FC+0.24*BL+0.05*LFE|FR=0.39*FR+0.27*FC+0.24*BR+0.05*LFE"
        ),
        "5.1(side)" => binaural!(
            "adelay=0|0|0|0|1|1,pan=stereo|FL=0.39*FL+0.27*FC+0.24*SL+0.05*LFE|FR=0.39*FR+0.27*FC+0.24*SR+0.05*LFE"
        ),
        "7.1" => binaural!(
            "adelay=0|0|0|0|2|2|1|1,pan=stereo|FL=0.34*FL+0.24*FC+0.15*SL+0.15*BL+0.05*LFE|FR=0.34*FR+0.24*FC+0.15*SR+0.15*BR+0.05*LFE"
        ),
        _ => binaural!("aformat=channel_layouts=stereo"),
    }
}

impl Player {
    /// 根据实际声道布局同步人声或耳机处理，不在快照轮询中重建滤镜。
    pub(super) fn refresh_mix(&mut self) -> Result<()> {
        let profile = self.route.profile;
        if !profile.layout_dependent() {
            return self.apply_effects(profile, "");
        }
        let stereo = self.route.channels == Channels::Stereo
            || (self.route.channels == Channels::Auto
                && self.read("audio-out-params/channels") == "stereo");
        let layout = self.read("audio-params/channels");
        let graph = if profile == SoundProfile::Headphones {
            headphone_filter(&layout)
        } else {
            voice_filter(&layout, stereo)
        };
        self.apply_effects(profile, graph)
    }

    /// 检查端点并整组更新偏好；失败时恢复旧端点配置。
    pub(super) fn change_output(&mut self, route: AudioRoute) -> Result<()> {
        if route.device != "auto"
            && !self
                .audio_devices()
                .1
                .iter()
                .any(|entry| entry.0 == route.device)
        {
            return Err("invalid".into());
        }
        let old = self.route.clone();
        let mut failure = None;
        let applied = match self.apply_route(route.clone()) {
            Ok(()) => Some(route),
            Err(error) => {
                failure = Some(error);
                if route.mode != OutputMode::Shared {
                    let shared = AudioRoute {
                        mode: OutputMode::Shared,
                        ..route
                    };
                    self.apply_route(shared.clone()).ok().map(|_| shared)
                } else {
                    None
                }
            }
        };
        if let Some(actual) = applied {
            record_preference(&mut self.preferred_route, actual);
            return Ok(());
        }
        let _ = self.apply_route(old);
        Err(failure.unwrap_or_else(|| "playback".into()))
    }

    /// 切换设备前先停止透传，不把上一个功放的码流交给新设备。
    pub(super) fn apply_route(&mut self, route: AudioRoute) -> Result<()> {
        if route.eq.iter().any(|gain| !(-12..=12).contains(gain)) {
            return Err("invalid".into());
        }
        let speed = self.read("speed").parse().unwrap_or(1.0);
        let muted = self.read("mute") == "yes" || self.read("volume").parse::<f64>() == Ok(0.0);
        let stream = route.bitstream(speed, muted);
        let exclusive = route.device.starts_with("wasapi/")
            && !route.processing()
            && (route.mode == OutputMode::Exclusive || !stream.is_empty());
        let selected = self.read("aid").parse::<i32>().ok();
        if self.route.device != route.device || stream.is_empty() {
            self.pcm()?;
        }
        if self.route.device != route.device && self.read("audio-exclusive") == "yes" {
            self.write(self.api.set, "audio-exclusive", "no")?;
        }
        let output = if route.profile == SoundProfile::Headphones {
            Channels::Stereo
        } else {
            route.channels
        };
        let layout = match output {
            Channels::Auto => "auto-safe",
            Channels::Stereo => "stereo",
            Channels::Surround => "5.1",
            Channels::Wide => "7.1",
        };
        for (key, value) in [
            ("audio-device", route.device.as_str()),
            ("audio-channels", layout),
            ("audio-exclusive", if exclusive { "yes" } else { "no" }),
        ] {
            if self.read(key) != value {
                self.write(self.api.set, key, value)?;
            }
        }
        self.write(
            self.api.set,
            "audio-delay",
            &self
                .sidecars
                .delay(route.delay)
                .clamp(-10.0, 10.0)
                .to_string(),
        )?;
        self.route = route;
        self.refresh_mix()?;
        if !stream.is_empty() && self.read("audio-spdif") != stream {
            self.write(self.api.set, "audio-spdif", stream)?;
        }
        self.output_check = (exclusive
            || matches!(self.route.channels, Channels::Surround | Channels::Wide))
        .then(|| (Instant::now(), selected));
        Ok(())
    }

    /// 读取当前端点列表，按掉线/恢复状态机最多执行一次切换。
    pub(super) fn recover_audio_devices(&mut self) -> bool {
        let (_, available) = self.audio_devices();
        self.recover_audio_with(&available)
    }

    fn recover_audio_with(&mut self, available: &[(String, String)]) -> bool {
        let action = audio_device_action(&self.preferred_route, &self.route, available);
        let changed = match action {
            AudioDeviceAction::Keep => return false,
            AudioDeviceAction::FallbackAuto => {
                self.apply_route(fallback_route(&self.route)).is_ok()
            }
            AudioDeviceAction::Restore(route) => {
                if self.apply_route(route).is_ok() {
                    true
                } else {
                    self.apply_route(fallback_route(&self.route)).is_ok()
                }
            }
        };
        if changed {
            self.audio_revision = self.audio_revision.wrapping_add(1);
        }
        changed
    }

    /// 独占协商失败只回退一次；留在同一端点，不把功放声音切到电脑扬声器。
    pub(super) fn check_output(&mut self) {
        let Some((started, selected)) = self.output_check else {
            return;
        };
        if self.loaded_at.is_none() || started.elapsed() < Duration::from_secs(2) {
            return;
        }
        let playing = !["pause", "paused-for-cache", "seeking"]
            .iter()
            .any(|key| self.read(key) == "yes");
        if !playing {
            self.output_check = Some((Instant::now(), selected));
            return;
        }
        self.output_check = None;
        let (_, available) = self.audio_devices();
        if self.recover_audio_with(&available) {
            return;
        }
        if needs_shared(
            started.elapsed(),
            playing,
            &self.read("current-ao"),
            &self.read("audio-out-params/format"),
        ) {
            let mut shared = self.route.clone();
            shared.mode = OutputMode::Shared;
            shared.channels = Channels::Auto;
            if self.apply_route(shared).is_ok()
                && let Some(id) = selected
                && self.read("aid") == "no"
            {
                let _ = self.write(self.api.set, "aid", &id.to_string());
            }
        }
    }

    /// 恢复软件混音，不改动用户之前的音量或静音值。
    pub(super) fn pcm(&self) -> Result<()> {
        if !self.read("audio-spdif").is_empty() {
            self.write(self.api.set, "audio-spdif", "")?;
            self.write(self.api.set, "audio-exclusive", "no")?;
        }
        Ok(())
    }

    /// 音量键代表用户要回到本机混音，后续解除静音不应意外重新启用透传。
    pub(super) fn local_volume(&mut self) -> Result<()> {
        self.pcm()?;
        if self.route.mode == OutputMode::Bitstream {
            self.route.mode = OutputMode::Shared;
            self.output_check = None;
            if let Some(preferred) = self
                .preferred_route
                .as_mut()
                .filter(|route| route.device == self.route.device)
            {
                preferred.mode = OutputMode::Shared;
            }
        }
        Ok(())
    }

    /// 仅在明确启用透传时恢复码流；音量键切至 PCM 后保持本次选择，避免突然放大。
    pub(super) fn resume_bitstream(&mut self) -> Result<()> {
        if self.route.mode == OutputMode::Bitstream && self.read("audio-spdif").is_empty() {
            let route = self.route.clone();
            if self.apply_route(route).is_err() {
                self.pcm()?;
            }
        }
        Ok(())
    }

    /// 复用引擎之前撤下旧布局的滤镜，避免新音轨按上一部电影的声道解析。
    pub(super) fn reset_output(&mut self) -> Result<()> {
        if self.route.device.is_empty() {
            self.route.device = "auto".into();
            return Ok(());
        }
        self.apply_route(AudioRoute {
            device: "auto".into(),
            ..Default::default()
        })
    }
}
#[cfg(test)]
mod tests {
    use super::*;
    use std::process::Command;

    /// 用单侧脉冲检查近耳先到、远耳衰减，避免反相或左右交换。
    #[test]
    #[ignore = "需要本机 FFmpeg 的 lavfi 滤镜"]
    fn headphone_impulses() {
        for (layout, count, left, right) in [
            ("stereo", 2, 0, 1),
            ("5.1", 6, 4, 5),
            ("5.1(side)", 6, 4, 5),
            ("7.1", 8, 6, 7),
            ("7.1", 8, 4, 5),
        ] {
            for (index, ear) in [(left, 0), (right, 1)] {
                let mut channels = vec!["0"; count];
                channels[index] = "not(n)";
                let signal = format!("aevalsrc={}:s=48000:d=0.1:c={layout}", channels.join("|"));
                let result = Command::new("ffmpeg")
                    .args([
                        "-v",
                        "error",
                        "-f",
                        "lavfi",
                        "-i",
                        &signal,
                        "-af",
                        headphone_filter(layout),
                        "-f",
                        "f32le",
                        "-",
                    ])
                    .output()
                    .unwrap();
                assert!(
                    result.status.success(),
                    "{}",
                    String::from_utf8_lossy(&result.stderr)
                );
                let mut peaks = [(0usize, 0f32); 2];
                for (offset, bytes) in result.stdout.chunks_exact(4).enumerate() {
                    let value = f32::from_le_bytes(bytes.try_into().unwrap()).abs();
                    if value > peaks[offset % 2].1 {
                        peaks[offset % 2] = (offset / 2, value);
                    }
                }
                let near = peaks[ear];
                let far = peaks[1 - ear];
                assert!(
                    near.1 > far.1 && far.1 > 0.0 && near.0 < far.0 && far.0 < 240,
                    "{layout}: {peaks:?}"
                );
            }
        }
    }

    /// 逐声道送入恒定信号，验证最终左右声道相对强度及峰值。
    fn measure(layout: &str, samples: &str) -> (f32, f32) {
        let signal = format!("aevalsrc={samples}:s=48000:d=0.1:c={layout}");
        let result = Command::new("ffmpeg")
            .args([
                "-v",
                "error",
                "-f",
                "lavfi",
                "-i",
                &signal,
                "-af",
                voice_filter(layout, true),
                "-f",
                "f32le",
                "-",
            ])
            .output()
            .unwrap();
        assert!(
            result.status.success(),
            "{}",
            String::from_utf8_lossy(&result.stderr)
        );
        assert_eq!(result.stdout.len(), 4800 * 8);
        let sample = &result.stdout[16000..16008];
        (
            f32::from_le_bytes(sample[0..4].try_into().unwrap()),
            f32::from_le_bytes(sample[4..8].try_into().unwrap()),
        )
    }

    /// 校验中置增益、左右声道映射及同相满幅的峰值。
    #[test]
    #[ignore = "需要本机 FFmpeg 的 pan 滤镜"]
    fn center_survives_downmix_and_peaks_are_bounded() {
        for layout in ["5.1", "5.1(side)", "7.1"] {
            let tail = if layout == "7.1" { "|0|0" } else { "" };
            let front = measure(layout, &format!("1|0|0|0|0|0{tail}"));
            let center = measure(layout, &format!("0|0|1|0|0|0{tail}"));
            let rear = measure(layout, &format!("0|0|0|0|0|1{tail}"));
            assert!(center.0 > front.0 && center.0 == center.1);
            assert!(front.0 > rear.1 && rear.1 > 0.0 && rear.0 == 0.0 && front.1 == 0.0);
            let peak = measure(
                layout,
                if layout == "7.1" {
                    "1|1|1|1|1|1|1|1"
                } else {
                    "1|1|1|1|1|1"
                },
            );
            assert!(peak.0 <= 1.0 && peak.1 <= 1.0);
        }
    }

    /// 设备预热或暂停时，不因尚无输出而误判协商失败。
    #[test]
    fn output_probe_never_reacts_to_paused_or_healthy_playback() {
        let elapsed = Duration::from_secs(3);
        assert!(needs_shared(elapsed, true, "null", "float"));
        assert!(needs_shared(elapsed, true, "", ""));
        assert!(!needs_shared(elapsed, false, "", ""));
        assert!(!needs_shared(elapsed, true, "wasapi", "spdif-ac3"));
        assert!(!needs_shared(Duration::from_millis(200), true, "", ""));
    }

    /// 共享设备、静音、倍速与压缩器都不能触发源码透传。
    #[test]
    fn bitstream_only_for_explicit_clean_output() {
        let mut output = AudioRoute {
            device: "wasapi/receiver".into(),
            mode: OutputMode::Bitstream,
            ..Default::default()
        };
        assert_eq!(output.bitstream(1.0, false), "ac3,eac3,dts-hd,truehd");
        assert_eq!(output.bitstream(1.25, false), "");
        assert_eq!(output.bitstream(1.0, true), "");
        output.night = true;
        assert_eq!(output.bitstream(1.0, false), "");
        output.night = false;
        output.device = "auto".into();
        assert_eq!(output.bitstream(1.0, false), "");
    }

    fn devices(names: &[&str]) -> Vec<(String, String)> {
        names
            .iter()
            .map(|name| ((*name).to_owned(), (*name).to_owned()))
            .collect()
    }

    fn route(device: &str) -> AudioRoute {
        AudioRoute {
            device: device.into(),
            ..Default::default()
        }
    }

    #[test]
    fn device_loss_falls_back_and_replug_restores_preference() {
        let preferred = Some(route("wasapi/a"));
        let active = route("wasapi/a");
        assert_eq!(
            audio_device_action(&preferred, &active, &devices(&["wasapi/b"])),
            AudioDeviceAction::FallbackAuto
        );
        let original = AudioRoute {
            device: "wasapi/a".into(),
            mode: OutputMode::Bitstream,
            channels: Channels::Wide,
            profile: SoundProfile::Voice,
            night: true,
            delay: 0.2,
            ..Default::default()
        };
        let fallback = fallback_route(&original);
        assert_eq!(fallback.device, "auto");
        assert_eq!(fallback.mode, OutputMode::Shared);
        assert_eq!(fallback.channels, Channels::Auto);
        assert_eq!(fallback.profile, SoundProfile::Voice);
        assert!(fallback.night);
        assert_eq!(fallback.delay, 0.2);
        assert_eq!(
            audio_device_action(
                &preferred,
                &route("auto"),
                &devices(&["wasapi/a", "wasapi/b"])
            ),
            AudioDeviceAction::Restore(route("wasapi/a"))
        );
    }

    #[test]
    fn missing_preferred_device_never_loops() {
        let preferred = Some(route("wasapi/a"));
        let active = route("auto");
        let available = devices(&["wasapi/b"]);
        assert_eq!(
            audio_device_action(&preferred, &active, &available),
            AudioDeviceAction::Keep
        );
    }

    #[test]
    fn manual_output_changes_replace_or_clear_preference() {
        let mut preferred = Some(route("wasapi/a"));
        record_preference(&mut preferred, route("wasapi/b"));
        assert_eq!(preferred, Some(route("wasapi/b")));
        record_preference(&mut preferred, route("auto"));
        assert_eq!(preferred, None);
    }
}
