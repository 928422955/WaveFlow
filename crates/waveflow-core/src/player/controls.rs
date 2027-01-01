use super::*;

#[derive(Debug, PartialEq, Eq)]
pub(super) enum TrackWait {
    Ready,
    Wait(Duration),
}

/// 切轨后先等引擎进入重启，再给未发重启事件的实现留一次限时兜底。
pub(super) fn track_change_wait(elapsed: Duration, seeking: bool) -> TrackWait {
    if elapsed >= Duration::from_millis(180) || (elapsed >= Duration::from_millis(16) && !seeking) {
        TrackWait::Ready
    } else {
        TrackWait::Wait(Duration::from_millis(4))
    }
}

impl Player {
    /// 非阻塞收集事件并报告切轨定位还需等待多久；就绪或超时后清除等待。
    pub fn track_change_delay(&mut self) -> Option<Duration> {
        self.track_change?;
        self.drain();
        let start = self.track_change?;
        match track_change_wait(start.elapsed(), self.read("seeking") == "yes") {
            TrackWait::Ready => {
                self.track_change = None;
                None
            }
            TrackWait::Wait(delay) => Some(delay),
        }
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
                while let Some(delay) = self.track_change_delay() {
                    std::thread::sleep(delay);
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
                let value = value.clamp(-10.0, 10.0);
                set("audio-delay", &value.to_string())?;
                if !self.sidecars.set_delay(value) {
                    self.route.delay = value;
                }
                Ok(())
            }
            Control::AudioRoute(route) => self.change_output(route),
            Control::ToneMapping(value) => {
                if !matches!(value.as_str(), "auto" | "bt.2390" | "spline")
                    || self.profile == Some(output_profile::OutputProfile::Direct3d)
                    || (value == "spline" && self.read("current-vo") != "gpu-next")
                {
                    return Err("invalid".into());
                }
                set("tone-mapping", &value)
            }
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
            Control::Framing(value) => self.frame_video(value),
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
            Control::SubStyle(value) => self.custom_caption(value),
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
            Control::Audio(id) => self.select_audio(id),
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
                self.sidecars = Default::default();
                self.output_check = None;
                if self.handle != 0 && self.diagnostics {
                    self.control(Control::Diagnostics {
                        height: 0,
                        rows: Vec::new(),
                    })?;
                }
                if self.handle != 0 {
                    self.run(&["stop"])?;
                    self.reset_output()?;
                }
                self.failed = false;
                self.location = None;
                self.pending_restore = None;
                self.output_failure = false;
                self.loaded_at = None;
                self.video_config_at = None;
                self.media_facts = None;
                self.tracks = None;
                Ok(())
            }
        }
    }

    /// 消费已排队的启动、就绪和结束事件；结束原因 4 表示播放失败。
    pub(super) fn drain(&mut self) {
        self.drain_for(0.0);
    }

    /// 仅首个事件允许等待；切轨后收到重启完成事件即可定位，未发事件时由调用方限时兜底。
    pub(super) fn drain_for(&mut self, mut timeout: f64) {
        if self.handle == 0 {
            return;
        }
        loop {
            let event = unsafe { &*(self.api.event)(self.handle as Handle, timeout) };
            timeout = 0.0;
            match event.id {
                0 => break,
                2 if !self.recovering_output && !event.data.is_null() => {
                    let message = unsafe { &*event.data.cast::<LogMessage>() };
                    let text = |pointer: *const c_char| {
                        if pointer.is_null() {
                            String::new()
                        } else {
                            unsafe { CStr::from_ptr(pointer) }
                                .to_string_lossy()
                                .into_owned()
                        }
                    };
                    let prefix = text(message.prefix);
                    let raw_level = text(message.level);
                    let level =
                        if raw_level.is_empty() && message.log_level > 0 && message.log_level <= 20
                        {
                            "error".to_owned()
                        } else {
                            raw_level
                        };
                    let detail = text(message.text);
                    if self.shader_error(&prefix, &detail) {
                        continue;
                    }
                    if output_profile::is_output_failure(&prefix, &level, &detail) {
                        self.output_failure = true;
                    }
                }
                6 => {
                    self.restarted = false;
                    self.frame_seen = false;
                    self.loaded_at = None;
                    self.video_config_at = None;
                    self.media_facts = None;
                    self.failed = false;
                }
                7 => {
                    self.pending_restore = None;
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
                    if let Some(restore) = self.pending_restore.take() {
                        if !restore.aid.is_empty() && restore.aid != "auto" {
                            let _ = self.write(self.api.set, "aid", &restore.aid);
                        }
                        if !restore.sid.is_empty() && restore.sid != "auto" {
                            let _ = self.write(self.api.set, "sid", &restore.sid);
                        }
                        if !restore.secondary_sid.is_empty() && restore.secondary_sid != "no" {
                            let _ =
                                self.write(self.api.set, "secondary-sid", &restore.secondary_sid);
                        }
                        if let Some(position) = restore.position
                            && position.is_finite()
                        {
                            let _ = self.run(&[
                                "seek",
                                &position.max(0.0).to_string(),
                                "absolute+exact",
                            ]);
                            self.restarted = false;
                            self.frame_seen = false;
                        }
                        if restore.playing {
                            let _ = self.write(self.api.set, "pause", "no");
                        }
                        let tracks = self.tracks();
                        self.tracks = Some(tracks);
                    } else {
                        let tracks = self.tracks();
                        if let Some(id) = unlabelled_subtitle(&tracks) {
                            self.tracks = None;
                            self.track_change = Some(Instant::now());
                            let _ = self.write(self.api.set, "sid", &id.to_string());
                        } else {
                            self.tracks = Some(tracks);
                        }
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
                    self.recover_audio_devices();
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
    pub(super) fn sync_target(&mut self) {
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
    pub(super) fn shader_active(&self) -> bool {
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
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn seek_wait_budget_handles_initial_seeking_ready_and_timeout() {
        let delay = TrackWait::Wait(Duration::from_millis(4));
        assert_eq!(track_change_wait(Duration::from_millis(5), true), delay);
        assert_eq!(track_change_wait(Duration::from_millis(20), true), delay);
        assert_eq!(
            track_change_wait(Duration::from_millis(20), false),
            TrackWait::Ready
        );
        assert_eq!(
            track_change_wait(Duration::from_millis(16), false),
            TrackWait::Ready
        );
        assert_eq!(
            track_change_wait(Duration::from_millis(180), true),
            TrackWait::Ready
        );
    }
}
