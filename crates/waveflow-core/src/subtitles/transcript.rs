use super::{MAX_BYTES, Result, cue_time, extension, subtitle_utf8};
use regex::Regex;
use serde::Serialize;
use std::{fs::File, io::Read, path::Path, sync::LazyLock};

#[derive(Debug, Serialize)]
pub struct Cue {
    pub(super) start: f64,
    pub(super) end: f64,
    pub(super) text: String,
}

/// 按毫秒解析时间轴；不把样式、矢量绘图和无效时间段显示为台词。
fn dialogue(start: &str, end: &str, content: &str) -> Option<Cue> {
    static STYLES: LazyLock<Regex> = LazyLock::new(|| Regex::new(r"\{\\[^}]*\}|<[^>]*>").unwrap());
    static DRAWING: LazyLock<Regex> = LazyLock::new(|| Regex::new(r"\\p[1-9]").unwrap());
    let start = cue_time(start)?;
    let end = cue_time(end)?;
    if end <= start || DRAWING.is_match(content) {
        return None;
    }
    let plain = STYLES
        .replace_all(content, "")
        .replace("\\N", " ")
        .replace("\\n", " ")
        .replace("\\h", " ");
    let text = plain.split_whitespace().collect::<Vec<_>>().join(" ");
    if text.is_empty() {
        return None;
    }
    Some(Cue {
        start: start as f64 / 1000.0,
        end: end as f64 / 1000.0,
        text: text.chars().take(360).collect(),
    })
}

/// 支持标准 ASS/SSA 事件以及 SRT/WebVTT 多行对白，排序后便于按播放位置检索。
fn parse(text: &str, script: bool) -> Result<Vec<Cue>> {
    let mut lines = text.trim_start_matches('\u{feff}').lines();
    let mut cues = Vec::new();
    while let Some(line) = lines.next() {
        let cue = if script {
            let Some(event) = line.trim_start().strip_prefix("Dialogue:") else {
                continue;
            };
            let fields: Vec<_> = event.splitn(10, ',').collect();
            if fields.len() != 10 {
                continue;
            }
            dialogue(fields[1], fields[2], fields[9])
        } else {
            let Some((start, rest)) = line.split_once("-->") else {
                continue;
            };
            let Some(end) = rest.split_whitespace().next() else {
                continue;
            };
            let mut content = String::new();
            for part in lines.by_ref() {
                if part.trim().is_empty() {
                    break;
                }
                if content.len() < 4096 {
                    content.push(' ');
                    content.extend(part.chars().take(1024));
                }
            }
            dialogue(start, end, &content)
        };
        if let Some(cue) = cue {
            if cues.len() == 20_000 {
                return Err("tooLarge".into());
            }
            cues.push(cue);
        }
    }
    if cues.is_empty() {
        return Err("protocol".into());
    }
    cues.sort_by(|left, right| left.start.total_cmp(&right.start));
    Ok(cues)
}

/// 预览和校准共用文本格式、编码判定与读取上限。
pub(super) fn read_text(path: &Path, language: &str) -> Result<(String, String)> {
    let suffix = extension(path.to_str().ok_or("invalid")?).ok_or("invalid")?;
    let file = File::open(path).map_err(|_| "storage")?;
    let metadata = file.metadata().map_err(|_| "storage")?;
    if !metadata.is_file() || metadata.len() > MAX_BYTES as u64 {
        return Err("tooLarge".into());
    }
    let mut data = Vec::new();
    file.take(MAX_BYTES as u64 + 1)
        .read_to_end(&mut data)
        .map_err(|_| "storage")?;
    if data.len() > MAX_BYTES {
        return Err("tooLarge".into());
    }
    let utf8 = subtitle_utf8(data, language)?;
    Ok((String::from_utf8(utf8).map_err(|_| "protocol")?, suffix))
}

/// 只读取当前会话确定的文本字幕；即使读取时文件增长也限制大小。
pub fn transcript(path: &Path, language: &str) -> Result<Vec<Cue>> {
    let (text, suffix) = read_text(path, language)?;
    parse(&text, matches!(suffix.as_str(), "ass" | "ssa"))
}

#[cfg(test)]
mod tests {
    use super::*;

    /// 兼容有定位属性的 WebVTT、逆序 SRT 和带注释与绘图的 ASS。
    #[test]
    fn transcript_formats() {
        let cues = parse("WEBVTT\n\n00:02.500 --> 00:05.000 align:left\n<i>Later</i>\n\n1\r\n00:00:00,300 --> 00:00:01,800\r\n海风\r\nEarly\r\n",false).unwrap();
        assert_eq!(cues.len(), 2);
        assert_eq!(
            (cues[0].start, cues[0].end, cues[0].text.as_str()),
            (0.3, 1.8, "海风 Early")
        );
        assert_eq!(cues[1].text, "Later");
        let ass=parse("Dialogue: 0,0:00:08.00,0:00:09.50,,,,,,,{\\i1}one,two\\N海风\nDialogue: 1,0:00:08.00,0:00:09.50,,,,,,,{\\p1}m 0 0",true).unwrap();
        assert_eq!(ass.len(), 1);
        assert_eq!(ass[0].text, "one,two 海风");
        assert!(parse("00:02.000 --> 00:01.000\nText", false).is_err());
    }
}
