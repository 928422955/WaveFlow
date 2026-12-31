use super::Player;
use crate::Result;
use serde::Deserialize;

#[derive(Default, Deserialize)]
#[serde(default, rename_all = "camelCase")]
pub struct Presentation {
    decoder: Decoder,
    soft_subtitles: bool,
    hq_upscale: bool,
    reduce_banding: bool,
    disable_deinterlace: bool,
}

#[derive(Default, Deserialize)]
#[serde(rename_all = "camelCase")]
enum Decoder {
    #[default]
    Auto,
    Compatible,
    Software,
}

/// 仅对已确认的 SDR 输入和显示目标转换一次，等待首帧元数据到齐。
pub(super) fn needs_curve(source: &str, gamut: &str, target: &str, display: &str) -> bool {
    matches!(source, "bt.1886" | "gamma2.2" | "bt.709")
        && gamut == "bt.709"
        && matches!(target, "srgb" | "bt.1886" | "gamma2.2" | "bt.709")
        && display == "bt.709"
}

/// 片源标签与输出分开；不从 P8 猜兼容层，也不从 P7 猜 FEL。
pub(super) fn dynamic_range(
    gamma: &str,
    matrix: &str,
    profile: Option<u8>,
    dynamic: bool,
    mastering: bool,
) -> String {
    if let Some(value) = profile.filter(|value| *value > 0) {
        return format!("Dolby Vision P{value}");
    }
    match (matrix, gamma) {
        ("dolbyvision", _) => "Dolby Vision",
        (_, "hlg") => "HLG",
        (_, "pq") if dynamic => "HDR10+",
        (_, "pq") if mastering => "HDR10",
        (_, "pq") => "HDR PQ",
        _ => "",
    }
    .into()
}

impl Player {
    /// 加载前设置解码策略，让 mpv 原地回退，不重开媒体或重置选轨。
    pub fn configure_video(&self, options: Presentation) -> Result<()> {
        let decoder = match options.decoder {
            Decoder::Auto => "auto-safe",
            Decoder::Compatible => "auto-copy",
            Decoder::Software => "no",
        };
        let (text, image) = if options.soft_subtitles {
            ("140", "140")
        } else {
            ("auto", "1000")
        };
        for (key, value) in [
            ("hwdec", decoder),
            (
                "deinterlace",
                if options.disable_deinterlace {
                    "no"
                } else {
                    "auto"
                },
            ),
            (
                "scale",
                if options.hq_upscale {
                    "ewa_lanczossharp"
                } else {
                    "lanczos"
                },
            ),
            ("deband", if options.reduce_banding { "yes" } else { "no" }),
            (
                "deband-threshold",
                if options.reduce_banding { "32" } else { "48" },
            ),
            (
                "deband-grain",
                if options.reduce_banding { "8" } else { "32" },
            ),
            ("sub-hdr-peak", text),
            ("image-subs-hdr-peak", image),
        ] {
            if self.read(key) != value {
                self.write(self.api.set, key, value)?;
            }
        }
        Ok(())
    }

    /// 仅在视频参数变化时重算，避免重复设置着色器引起渲染器反复重建。
    pub(super) fn refresh_curve(&mut self) {
        let enabled = self.shader_active();
        if self.curve_applied == enabled {
            return;
        }
        let path = if enabled {
            self.display_shader.as_str()
        } else {
            ""
        };
        if self.write(self.api.set, "glsl-shaders", path).is_ok() {
            self.curve_applied = enabled;
        }
    }
}
#[cfg(test)]
mod tests {
    use super::*;

    /// 空目标、HDR 以及已经按 sRGB 编码的输入不能套用 SDR 曲线。
    #[test]
    fn only_known_sdr_needs_display_transfer() {
        assert!(needs_curve("bt.1886", "bt.709", "srgb", "bt.709"));
        for (gamma, primaries) in [
            ("", ""),
            ("pq", "bt.2020"),
            ("hlg", "bt.2020"),
            ("srgb", "bt.709"),
            ("gamma2.2", "bt.2020"),
        ] {
            assert!(!needs_curve(gamma, primaries, "srgb", "bt.709"));
        }
        assert!(!needs_curve("gamma2.2", "bt.709", "pq", "bt.2020"));
        assert!(!needs_curve("gamma2.2", "bt.709", "", ""));
    }

    /// 优先使用轨道配置；仅有 PQ 不能推断 HDR10 或杜比视界。
    #[test]
    fn hdr_labels_require_evidence() {
        assert_eq!(
            dynamic_range("pq", "", Some(5), false, false),
            "Dolby Vision P5"
        );
        assert_eq!(
            dynamic_range("pq", "dolbyvision", Some(7), true, true),
            "Dolby Vision P7"
        );
        assert_eq!(
            dynamic_range("pq", "", Some(8), false, true),
            "Dolby Vision P8"
        );
        assert_eq!(dynamic_range("pq", "", None, true, true), "HDR10+");
        assert_eq!(dynamic_range("pq", "", None, false, false), "HDR PQ");
        assert_eq!(dynamic_range("hlg", "", None, false, false), "HLG");
        assert_eq!(dynamic_range("", "", None, false, false), "");
    }
}
