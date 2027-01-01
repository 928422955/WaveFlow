use super::Result;

/// 有窗口播放时按顺序尝试的输出组合，最后一项保持兼容但放弃 GPU 渲染。
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub(super) enum OutputProfile {
    GpuNextD3d11,
    GpuD3d11,
    GpuOpenGl,
    Direct3d,
}

impl OutputProfile {
    pub(super) const LADDER: [Self; 4] = [
        Self::GpuNextD3d11,
        Self::GpuD3d11,
        Self::GpuOpenGl,
        Self::Direct3d,
    ];

    /// 输出驱动本身不可省略的参数。
    pub(super) fn required(self) -> &'static [(&'static str, &'static str)] {
        match self {
            Self::GpuNextD3d11 => &[
                ("vo", "gpu-next"),
                ("gpu-api", "d3d11"),
                ("gpu-context", "d3d11"),
            ],
            Self::GpuD3d11 => &[
                ("vo", "gpu"),
                ("gpu-api", "d3d11"),
                ("gpu-context", "d3d11"),
            ],
            Self::GpuOpenGl => &[("vo", "gpu"), ("gpu-api", "opengl"), ("gpu-context", "win")],
            Self::Direct3d => &[("vo", "direct3d")],
        }
    }

    /// 高端输出才需要的参数；兼容输出不支持时忽略，不阻断降级。
    pub(super) fn optional(self) -> &'static [(&'static str, &'static str)] {
        match self {
            Self::GpuNextD3d11 | Self::GpuD3d11 => &[
                ("d3d11-sync-interval", "0"),
                ("target-colorspace-hint", "auto"),
                ("target-contrast", "inf"),
                ("gamut-mapping-mode", "clip"),
            ],
            Self::GpuOpenGl => &[
                ("target-colorspace-hint", "auto"),
                ("target-contrast", "inf"),
                ("gamut-mapping-mode", "clip"),
            ],
            Self::Direct3d => &[],
        }
    }

    pub(super) fn supports_shader_cache(self) -> bool {
        !matches!(self, Self::Direct3d)
    }

    pub(super) fn following(self) -> impl Iterator<Item = Self> {
        let start = Self::LADDER
            .iter()
            .position(|profile| *profile == self)
            .map_or(Self::LADDER.len(), |index| index + 1);
        Self::LADDER.into_iter().skip(start)
    }
}

/// 顺序尝试输出组合，每项最多一次，成功即停，失败不回到已尝试项。
pub(super) fn run_ladder<T>(
    profiles: impl IntoIterator<Item = OutputProfile>,
    mut attempt: impl FnMut(OutputProfile) -> Result<T>,
) -> Result<(OutputProfile, T)> {
    let mut last = None;
    for profile in profiles {
        match attempt(profile) {
            Ok(value) => return Ok((profile, value)),
            Err(error) => last = Some(error),
        }
    }
    Err(last.unwrap_or_else(|| "engineInit".into()))
}

/// 只把明确的渲染输出初始化或设备失效错误当作 GPU 回退信号。
pub(super) fn is_output_failure(prefix: &str, level: &str, text: &str) -> bool {
    let level = level.to_ascii_lowercase();
    if !matches!(level.as_str(), "error" | "fatal") {
        return false;
    }
    let module = prefix.to_ascii_lowercase();
    let output_module = module
        .split(['/', ':', ' ', '.'])
        .filter(|part| !part.is_empty())
        .any(|part| {
            matches!(
                part,
                "vo" | "video"
                    | "gpu"
                    | "gpu-next"
                    | "d3d"
                    | "d3d11"
                    | "direct3d"
                    | "opengl"
                    | "vulkan"
                    | "dxgi"
                    | "swapchain"
                    | "render"
                    | "renderer"
            ) || part.starts_with("gpu-")
                || part.starts_with("d3d")
        });
    if !output_module {
        return false;
    }
    let text = text.to_ascii_lowercase();
    [
        "failed to initialize",
        "could not initialize",
        "initialization failed",
        "failed to create",
        "could not create",
        "unable to create",
        "cannot create",
        "failed to open",
        "could not open",
        "cannot open",
        "device lost",
        "device removed",
        "dxgi_error",
        "swapchain",
        "swap chain",
        "context creation",
        "renderer creation",
        "video output failed",
        "failed to set vo",
    ]
    .iter()
    .any(|pattern| text.contains(pattern))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn ladder_falls_back_in_order_and_stops_on_first_success() {
        let mut attempted = Vec::new();
        let (chosen, handle) = run_ladder(OutputProfile::LADDER, |profile| {
            attempted.push(profile);
            if profile == OutputProfile::GpuOpenGl {
                Ok(42)
            } else {
                Err("failed".into())
            }
        })
        .unwrap();
        assert_eq!(chosen, OutputProfile::GpuOpenGl);
        assert_eq!(handle, 42);
        assert_eq!(
            attempted,
            [
                OutputProfile::GpuNextD3d11,
                OutputProfile::GpuD3d11,
                OutputProfile::GpuOpenGl,
            ]
        );
    }

    #[test]
    fn exhausted_ladder_attempts_each_profile_once() {
        let mut count = 0;
        let error = run_ladder(OutputProfile::LADDER, |_| {
            count += 1;
            Err::<(), String>("failed".into())
        })
        .unwrap_err();
        assert_eq!(error, "failed");
        assert_eq!(count, OutputProfile::LADDER.len());
        assert_eq!(
            OutputProfile::GpuNextD3d11.following().collect::<Vec<_>>(),
            vec![
                OutputProfile::GpuD3d11,
                OutputProfile::GpuOpenGl,
                OutputProfile::Direct3d,
            ]
        );
        assert_eq!(OutputProfile::Direct3d.following().count(), 0);
    }

    #[test]
    fn only_output_initialization_failures_trigger_recovery() {
        for (prefix, level, text) in [
            (
                "vo/gpu/d3d11",
                "error",
                "Failed to create swap chain: DXGI_ERROR_DEVICE_REMOVED",
            ),
            ("vo/gpu-next", "fatal", "Could not initialize GPU context"),
            ("d3d11", "error", "Device lost while presenting"),
        ] {
            assert!(is_output_failure(prefix, level, text));
        }
        for (prefix, level, text) in [
            ("vd/ffmpeg", "error", "Failed to create decoder"),
            ("stream", "error", "Failed to open input stream"),
            ("vo/gpu", "warn", "Failed to create swap chain"),
            ("vo", "error", "Failed to recognize file format"),
        ] {
            assert!(!is_output_failure(prefix, level, text));
        }
    }
}
