use super::{MAX_BYTES, Result, cue_time, transcript::read_text};
use serde::{Deserialize, Serialize};
use std::{io::Write, path::Path};
use tempfile::NamedTempFile;

#[derive(Clone, Copy, Debug, Deserialize, Serialize, PartialEq)]
pub struct Anchor {
    start: f64,
    offset: f64,
}

#[derive(Clone, Copy, Debug, Deserialize, Serialize, PartialEq)]
pub struct Shift {
    first: Anchor,
    second: Option<Anchor>,
}

impl Anchor {
    /// 锚点以字幕秒数为基准，播放器整体延迟由调用方扣除。
    fn valid(self) -> bool {
        (0.0..3_600_000_000.0).contains(&self.start) && self.offset.abs() <= 60.0
    }
}

impl Shift {
    /// 两点过近或倍率超出常见帧率差异时拒绝应用，避免误点破坏整片时序。
    fn rate(self) -> Result<f64> {
        if !self.first.valid() {
            return Err("invalid".into());
        }
        let Some(second) = self.second else {
            return Ok(1.0);
        };
        let span = second.start - self.first.start;
        let rate = 1.0 + (second.offset - self.first.offset) / span;
        if !second.valid() || span < 5.0 || !(0.9..=1.1).contains(&rate) {
            return Err("invalid".into());
        }
        Ok(rate)
    }
}

/// 按原格式精度写回时码，保留 ASS 百分秒及 WebVTT 小数点。
fn timestamp(millis: i64, suffix: &str) -> String {
    let hours = millis / 3_600_000;
    let minutes = millis / 60_000 % 60;
    let seconds = millis / 1000 % 60;
    let fraction = millis % 1000;
    match suffix {
        "ass" | "ssa" => format!("{hours}:{minutes:02}:{seconds:02}.{:02}", fraction / 10),
        "srt" => format!("{hours:02}:{minutes:02}:{seconds:02},{fraction:03}"),
        _ => format!("{hours:02}:{minutes:02}:{seconds:02}.{fraction:03}"),
    }
}

/// 只替换事件的起止时间，不动对白、定位参数、样式和绘图命令。
fn interval(line: &str, script: bool) -> Option<(&str, &str)> {
    if script {
        let mut fields = line.trim_start().strip_prefix("Dialogue:")?.splitn(4, ',');
        fields.next()?;
        return Some((fields.next()?.trim(), fields.next()?.trim()));
    }
    let (start, rest) = line.split_once("-->")?;
    Some((start.trim(), rest.split_whitespace().next()?))
}

/// 按操作顺序从原始时码重算，分段只移动起点在锚点之后的完整事件。
fn rewrite(text: &str, suffix: &str, steps: &[Shift]) -> Result<String> {
    if steps.is_empty() || steps.len() > 16 {
        return Err("invalid".into());
    }
    let script = matches!(suffix, "ass" | "ssa");
    let tick = if script { 10 } else { 1 };
    let mut edits = Vec::new();
    for step in steps {
        edits.push((step, step.rate()?));
    }
    let mut output = String::with_capacity(text.len());
    let mut starts = Vec::new();
    for line in text.split_inclusive('\n') {
        let Some((left, right)) = interval(line.trim_start_matches('\u{feff}'), script) else {
            output.push_str(line);
            continue;
        };
        let (Some(original), Some(until)) = (cue_time(left), cue_time(right)) else {
            output.push_str(line);
            continue;
        };
        if starts.len() >= 20_000 || until <= original {
            return Err("invalid".into());
        }
        let mut start = original as i64;
        let mut end = until as i64;
        for &(step, rate) in &edits {
            let pivot = (step.first.start * 1000.0).round();
            if step.second.is_none() && (start as f64) < pivot {
                continue;
            }
            let shift = |time: i64| {
                let value = (time as f64 - pivot) * rate + pivot + step.first.offset * 1000.0;
                (value / tick as f64).round() as i64 * tick
            };
            start = shift(start).max(0);
            end = shift(end).max(start + tick);
        }
        starts.push((original, start));
        let (before, rest) = line.split_once(left).ok_or("invalid")?;
        let (middle, after) = rest.split_once(right).ok_or("invalid")?;
        output.push_str(before);
        output.push_str(&timestamp(start, suffix));
        output.push_str(middle);
        output.push_str(&timestamp(end, suffix));
        output.push_str(after);
    }
    starts.sort_unstable();
    if starts.is_empty() || starts.windows(2).any(|pair| pair[0].1 > pair[1].1) {
        return Err("invalid".into());
    }
    if output.len() > MAX_BYTES {
        return Err("tooLarge".into());
    }
    Ok(output)
}

/// 临时文件由播放会话持有，退出或撤销时自动释放，永不覆盖字幕来源。
pub fn retime(path: &Path, language: &str, steps: &[Shift]) -> Result<NamedTempFile> {
    let (text, suffix) = read_text(path, language)?;
    let output = rewrite(&text, &suffix, steps)?;
    let mut file = tempfile::Builder::new()
        .suffix(&format!(".{suffix}"))
        .tempfile()
        .map_err(|_| "storage")?;
    file.write_all(output.as_bytes()).map_err(|_| "storage")?;
    Ok(file)
}

#[cfg(test)]
mod tests {
    use super::*;

    /// 两点校准同时缩放对白时长，并可在新时间轴上继续修正剪辑断点。
    #[test]
    fn drift_and_cut() {
        let drift = Shift {
            first: Anchor {
                start: 10.0,
                offset: 0.5,
            },
            second: Some(Anchor {
                start: 110.0,
                offset: 4.5,
            }),
        };
        let cut = Shift {
            first: Anchor {
                start: 114.5,
                offset: -2.0,
            },
            second: None,
        };
        let text = "WEBVTT\n\n00:10.000 --> 00:15.000 align:left\n<i>First</i>\n\n01:50.000 --> 01:55.000\nLast\n";
        let result = rewrite(text, "vtt", &[drift, cut]).unwrap();
        assert!(result.contains("00:00:10.500 --> 00:00:15.700 align:left\n<i>First</i>"));
        assert!(result.contains("00:01:52.500 --> 00:01:57.700"));
        assert!(
            rewrite(text, "vtt", &[drift])
                .unwrap()
                .contains("00:01:54.500")
        );
    }

    /// 逆序存储的 ASS 事件按时间判断分段，特效字段及换行不变。
    #[test]
    fn effects_and_boundaries() {
        let cut = Shift {
            first: Anchor {
                start: 12.0,
                offset: -0.25,
            },
            second: None,
        };
        let script = "[Events]\r\nDialogue: 0,0:00:12.00,0:00:13.50,Style,,,,,,{\\i1}a,b\r\nDialogue: 0,0:00:11.00,0:00:12.30,,,,,,,before\r\n";
        let result = rewrite(script, "ass", &[cut]).unwrap();
        assert!(result.contains("0:00:11.75,0:00:13.25,Style,,,,,,{\\i1}a,b\r\n"));
        assert!(result.contains("0:00:11.00,0:00:12.30"));
        let reverse = Shift {
            first: Anchor {
                offset: -2.0,
                ..cut.first
            },
            ..cut
        };
        assert!(rewrite(script, "ass", &[reverse]).is_err());
        let close = Shift {
            second: Some(cut.first),
            ..cut
        };
        assert!(rewrite(script, "ass", &[close]).is_err());
        let excessive = Shift {
            second: Some(Anchor {
                start: 22.0,
                offset: 8.0,
            }),
            ..cut
        };
        assert!(rewrite(script, "ass", &[excessive]).is_err());
        assert!(rewrite(script, "ass", &[cut; 17]).is_err());
    }
}
