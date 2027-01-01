use super::*;
use std::io::Write;
use tempfile::NamedTempFile;

#[derive(Default)]
pub(super) struct Chain {
    pub(super) strength: u8,
    pub(super) files: Vec<PathBuf>,
    pub(super) applied: String,
    pub(super) failed: bool,
    rejected: bool,
    previous: Option<(u8, Vec<PathBuf>)>,
    reverted: bool,
    sharp: Option<NamedTempFile>,
}

fn unsharp() -> std::io::Result<NamedTempFile> {
    let mut file = tempfile::Builder::new().suffix(".glsl").tempfile()?;
    let program = r#"//!PARAM waveflow_detail
//!TYPE DYNAMIC float
//!MINIMUM 0.0
//!MAXIMUM 1.0
0.0

//!HOOK MAIN
//!BIND HOOKED
//!DESC WaveFlow detail
vec4 hook() {
    vec4 center = HOOKED_tex(HOOKED_pos);
    vec2 stepX = vec2(HOOKED_pt.x,0.0);
    vec2 stepY = vec2(0.0,HOOKED_pt.y);
    vec3 blur = 0.25 * (HOOKED_tex(HOOKED_pos-stepX).rgb + HOOKED_tex(HOOKED_pos+stepX).rgb
        + HOOKED_tex(HOOKED_pos-stepY).rgb + HOOKED_tex(HOOKED_pos+stepY).rgb);
    return vec4(center.rgb + (center.rgb-blur)*waveflow_detail,center.a);
}
"#;
    file.write_all(program.as_bytes())?;
    file.flush()?;
    Ok(file)
}

impl Player {
    pub fn shader_failed(&self) -> bool {
        self.shaders.failed
    }

    pub fn custom_shaders_rejected(&self) -> bool {
        self.shaders.rejected
    }

    pub fn configure_shaders(&mut self, strength: u8, files: Vec<PathBuf>) {
        self.drain();
        self.replace_shaders(strength, files, false, None);
    }

    pub fn preview_reverted(&self) -> bool {
        self.shaders.reverted
    }

    pub fn live_shaders(&self) -> (u8, &[PathBuf]) {
        (self.shaders.strength, &self.shaders.files)
    }

    pub fn preview_shaders(&mut self, strength: u8, files: Vec<PathBuf>) -> Result<()> {
        self.drain();
        if self.loaded_at.is_none()
            || self.profile == Some(output_profile::OutputProfile::Direct3d)
            || strength > 100
        {
            return Err("playback".into());
        }
        let previous = if files == self.shaders.files
            && !files.is_empty()
            && self
                .shaders
                .previous
                .as_ref()
                .is_some_and(|(_, prior)| prior != &files)
        {
            self.shaders.previous.take()
        } else {
            Some((self.shaders.strength, self.shaders.files.clone()))
        };
        self.replace_shaders(strength, files, self.curve_applied, previous);
        if self.shaders.failed || self.shaders.reverted {
            return Err("playback".into());
        }
        Ok(())
    }

    fn replace_shaders(
        &mut self,
        strength: u8,
        files: Vec<PathBuf>,
        curve: bool,
        previous: Option<(u8, Vec<PathBuf>)>,
    ) {
        let mut next = Chain {
            strength: strength.min(100),
            files,
            previous,
            ..Default::default()
        };
        if self.profile == Some(output_profile::OutputProfile::Direct3d) {
            next.failed = next.strength > 0 || !next.files.is_empty();
            next.strength = 0;
            next.files.clear();
        }
        if next.strength > 0
            && !matches!(
                self.profile,
                Some(
                    output_profile::OutputProfile::GpuD3d11
                        | output_profile::OutputProfile::GpuOpenGl
                )
            )
        {
            next.sharp = self.shaders.sharp.take().or_else(|| unsharp().ok());
            if next.sharp.is_none() {
                next.failed = true;
                next.strength = 0;
            }
        }
        next.applied = std::mem::take(&mut self.shaders.applied);
        if next.sharp.is_some()
            && (next.strength != self.shaders.strength || self.shaders.strength == 0)
        {
            let result = self.write(
                self.api.set,
                "glsl-shader-opts",
                &format!("waveflow_detail={:.2}", next.strength as f32 / 100.),
            );
            if result.is_err() {
                next.failed = true;
                next.sharp = None;
                next.strength = 0;
            }
        }
        self.shaders = next;
        if self.shaders.failed && self.shaders.previous.is_some() {
            self.reject_custom_chain(curve);
            return;
        }
        self.apply_shaders(curve);
    }

    pub(super) fn apply_shaders(&mut self, curve: bool) {
        let native = matches!(
            self.profile,
            Some(
                output_profile::OutputProfile::GpuD3d11 | output_profile::OutputProfile::GpuOpenGl
            )
        );
        let enabled = curve && self.profile != Some(output_profile::OutputProfile::Direct3d);
        let mut files = self
            .shaders
            .files
            .iter()
            .map(|path| path.as_path())
            .collect::<Vec<_>>();
        if !native && let Some(sharp) = &self.shaders.sharp {
            files.push(sharp.path());
        }
        if enabled {
            files.push(Path::new(&self.display_shader));
        }
        let paths = files
            .iter()
            .filter_map(|path| path.to_str())
            .collect::<Vec<_>>();
        let invalid = paths.len() != files.len() || paths.iter().any(|path| path.contains(';'));
        let joined = paths.join(";");
        if native
            && self
                .write(
                    self.api.set,
                    "sharpen",
                    &(self.shaders.strength as f32 / 100.).to_string(),
                )
                .is_err()
        {
            if self.shaders.previous.is_some() {
                self.reject_custom_chain(curve);
                return;
            }
            self.shaders.failed = true;
        }
        if joined == self.shaders.applied && !invalid {
            self.curve_applied = enabled;
            return;
        }
        if !invalid && self.write(self.api.set, "glsl-shaders", &joined).is_ok() {
            self.shaders.applied = joined;
            self.curve_applied = enabled;
        } else if self.shaders.previous.is_some() || !self.shaders.files.is_empty() {
            self.reject_custom_chain(enabled);
        } else {
            self.shaders = Chain {
                failed: true,
                rejected: self.shaders.rejected,
                ..Default::default()
            };
            self.curve_applied = false;
            let _ = self.write(self.api.set, "glsl-shaders", "");
        }
    }

    fn reject_custom_chain(&mut self, curve: bool) {
        if let Some((strength, files)) = self.shaders.previous.take() {
            self.replace_shaders(strength, files, curve, None);
            self.shaders.reverted = true;
            return;
        }
        self.shaders.files.clear();
        self.shaders.failed = true;
        self.shaders.rejected = true;
        self.apply_shaders(curve);
    }

    pub(super) fn shader_error(&mut self, prefix: &str, message: &str) -> bool {
        if !prefix.starts_with("vo") {
            return false;
        }
        let text = message.to_ascii_lowercase();
        if !["shader", "glsl", "spir-v", "hook", "compil", "syntax error"]
            .iter()
            .any(|pattern| text.contains(pattern))
        {
            return false;
        }
        if self.shaders.reverted {
            return true;
        }
        if self.shaders.previous.is_some() || !self.shaders.files.is_empty() {
            self.reject_custom_chain(self.curve_applied);
            return true;
        }
        self.shaders.failed
    }
}
