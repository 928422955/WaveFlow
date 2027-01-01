use super::*;
use serde::Deserialize;

#[derive(Clone, Copy, PartialEq, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct Framing {
    zoom: f64,
    pan_x: f64,
    pan_y: f64,
    crop_x: u32,
    crop_y: u32,
    rotate: u16,
}

impl Default for Framing {
    fn default() -> Self {
        Self {
            zoom: 1.,
            pan_x: 0.,
            pan_y: 0.,
            crop_x: 0,
            crop_y: 0,
            rotate: 0,
        }
    }
}

impl Player {
    pub(super) fn frame_video(&mut self, frame: Framing) -> Result<()> {
        if !(1.0..=4.0).contains(&frame.zoom)
            || !matches!(frame.rotate, 0 | 90 | 180 | 270)
            || frame.crop_x > 25
            || frame.crop_y > 25
            || ![frame.pan_x, frame.pan_y]
                .iter()
                .all(|pan| (-0.5..=0.5).contains(pan))
        {
            return Err("invalid".into());
        }
        let previous = self.framing.unwrap_or_default();
        let mut changes = Vec::new();
        if previous.crop_x != frame.crop_x || previous.crop_y != frame.crop_y {
            let crop = if frame.crop_x == 0 && frame.crop_y == 0 {
                String::new()
            } else {
                let width = self
                    .read("video-params/w")
                    .parse::<u32>()
                    .map_err(|_| "playback")?;
                let height = self
                    .read("video-params/h")
                    .parse::<u32>()
                    .map_err(|_| "playback")?;
                let left = width * frame.crop_x / 200 * 2;
                let top = height * frame.crop_y / 200 * 2;
                format!("{}x{}+{left}+{top}", width - left * 2, height - top * 2)
            };
            changes.push(("video-crop", crop));
        }
        if frame.rotate != previous.rotate {
            changes.push(("video-rotate", frame.rotate.to_string()));
        }
        for (key, next, old) in [
            ("video-zoom", frame.zoom.log2(), previous.zoom.log2()),
            ("video-pan-x", frame.pan_x, previous.pan_x),
            ("video-pan-y", frame.pan_y, previous.pan_y),
        ] {
            if old != next {
                changes.push((key, next.to_string()));
            }
        }
        let mut applied: Vec<(&str, String)> = Vec::new();
        for (key, value) in changes {
            let old = self.read(key);
            if let Err(error) = self.write(self.api.set, key, &value) {
                for (property, original) in applied.into_iter().rev() {
                    let _ = self.write(self.api.set, property, &original);
                }
                return Err(error);
            }
            applied.push((key, old));
        }
        self.framing = (frame != Framing::default()).then_some(frame);
        Ok(())
    }
}
