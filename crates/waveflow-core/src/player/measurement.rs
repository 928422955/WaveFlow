use super::Player;
use serde::{Deserialize, Serialize};

#[derive(Clone, Copy, Debug, Default, Serialize)]
#[serde(rename_all = "camelCase")]
pub(super) struct Initialization {
    pub library_ms: u128,
    pub initialize_ms: u128,
    pub init_ms: u128,
}

#[derive(Debug, Serialize)]
#[serde(rename_all = "camelCase")]
pub(super) struct RenderSample {
    #[serde(flatten)]
    initialization: Initialization,
    width: Option<i64>,
    height: Option<i64>,
    shader_cache: String,
    fresh_pass_us: Option<u64>,
}

#[derive(Deserialize)]
struct Passes {
    fresh: Vec<Pass>,
}

#[derive(Deserialize)]
struct Pass {
    avg: u64,
}

fn fresh_pass_us(raw: &str) -> Option<u64> {
    let passes: Passes = serde_json::from_str(raw).ok()?;
    let total = passes
        .fresh
        .iter()
        .try_fold(0_u64, |sum, pass| sum.checked_add(pass.avg))?;
    (total > 0).then_some(total / 1000)
}

impl Player {
    pub(super) fn render_sample(&self) -> RenderSample {
        let dimension = |name| self.read(name).parse::<i64>().ok();
        let area = |size, start, end| Some(dimension(size)? - dimension(start)? - dimension(end)?);
        RenderSample {
            initialization: self.initialization,
            width: area("osd-width", "osd-dimensions/ml", "osd-dimensions/mr"),
            height: area("osd-height", "osd-dimensions/mt", "osd-dimensions/mb"),
            shader_cache: self.read("gpu-shader-cache"),
            fresh_pass_us: fresh_pass_us(&self.read("vo-passes")),
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn fresh_frames_only_and_no_fictitious_timings() {
        assert_eq!(
            fresh_pass_us(r#"{"fresh":[{"avg":12000},{"avg":1500}],"redraw":[{"avg":100000}]}"#),
            Some(13)
        );
        for missing in ["", "{}", r#"{"fresh":[]}"#, r#"{"fresh":[{"avg":0}]}"#] {
            assert_eq!(fresh_pass_us(missing), None);
        }
    }
}
