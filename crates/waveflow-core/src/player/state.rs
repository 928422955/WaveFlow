use super::*;

impl Player {
    /// 读取当前轨道的稳定 ID，不把列表下标当作音轨或字幕编号。
    pub(super) fn tracks(&self) -> Vec<Track> {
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
            sharpen: self.shaders.strength,
            shader_count: self.shaders.files.len(),
            shader_failed: self.shaders.failed,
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

    pub fn dialogue_clock(&self, track: i32) -> Option<(u32, f64, f64, f64)> {
        self.loaded_at?;
        if self.failed
            || ["paused-for-cache", "seeking", "eof-reached"]
                .iter()
                .any(|key| self.read(key) == "yes")
        {
            return None;
        }
        let number = |key| {
            self.read(key)
                .parse::<f64>()
                .ok()
                .filter(|value| value.is_finite())
        };
        if number("avsync")?.abs() > 0.1 || number("time-pos")? < 0. {
            return None;
        }
        let tracks = self.tracks();
        if !tracks.iter().any(|entry| {
            entry.kind == "sub" && entry.id == track && entry.selected && entry.external
        }) {
            return None;
        }
        let stream = tracks
            .iter()
            .find(|entry| entry.kind == "audio" && entry.selected && !entry.external)?
            .stream_index?;
        Some((
            stream,
            number("duration")?,
            number("audio-delay")?,
            number("sub-delay")?,
        ))
    }

    pub fn sampling_position(&self) -> Option<u64> {
        if self.read("pause") != "yes"
            || self.read("seeking") == "yes"
            || self.read("paused-for-cache") == "yes"
        {
            return None;
        }
        let position = self.read("time-pos").parse::<f64>().ok()?;
        let cached = self.read("demuxer-cache-duration").parse::<f64>().ok()?;
        if !cached.is_finite() || cached < 8. || !position.is_finite() {
            return None;
        }
        Some((position * 1000.).round() as u64)
    }

    pub fn video_config_at(&self) -> Option<Instant> {
        self.video_config_at
    }

    /// 提供受限的播放及诊断快照；不回传媒体路径、请求头或字幕文本。
    pub fn snapshot(&mut self) -> Snapshot {
        self.drain();
        if self.output_failure {
            self.recover_output();
        }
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
            preview_reverted: self.preview_reverted(),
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
            source_rotation: self
                .media_facts
                .as_ref()
                .map_or(0, |facts| facts.source_rotation),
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
