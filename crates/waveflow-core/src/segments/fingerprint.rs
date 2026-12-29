use super::{Segment, interval};
use crate::{
    Result,
    catalog::Catalog,
    library::{database, indexed_row},
    sources::{Kind, local_path, media},
};
use rusqlite::params;
#[cfg(windows)]
use std::os::windows::process::CommandExt;
use std::{
    collections::{HashMap, HashSet},
    env,
    io::Read,
    path::{Path, PathBuf},
    process::{Command, Stdio},
    thread,
    time::{Duration, Instant},
};

const RATE: usize = 4000;
const TICKS: usize = 10;
const SECONDS: usize = 240;
const MIN_MATCH: usize = 18 * TICKS;

/// 每百毫秒记录四个频段的相对能量变化；静音不参与匹配，不保存原始声音。
fn signature(samples: &[i16]) -> Vec<u8> {
    let mut previous = [0.0_f64; 4];
    let mut result = Vec::new();
    for frame in samples.chunks_exact(RATE / TICKS) {
        let mut bands = [0.0_f64; 4];
        for pair in frame.chunks_exact(4) {
            let first = pair[0] as f64;
            let second = pair[1] as f64;
            let third = pair[2] as f64;
            let fourth = pair[3] as f64;
            let values = [
                first + second + third + fourth,
                first + second - third - fourth,
                first - second - third + fourth,
                first - second + third - fourth,
            ];
            for (band, value) in bands.iter_mut().zip(values) {
                *band += value * value;
            }
        }
        let mut bits = 0u8;
        for (index, energy) in bands.iter().enumerate() {
            if *energy > previous[index] * 1.15 {
                bits |= 1 << (index * 2);
            }
            if *energy * 1.15 < previous[index] {
                bits |= 2 << (index * 2);
            }
        }
        result.push(if bands.iter().sum::<f64>() > 4_000_000.0 {
            bits
        } else {
            0
        });
        previous = bands;
    }
    result
}

/// 对齐不同长度的前情，要求连续、变化充分且高度一致，排除重复静音和整集副本。
fn common(left: &[u8], right: &[u8]) -> Option<(usize, usize)> {
    let mut best = None;
    let mut longest = MIN_MATCH - 1;
    let limit = 90 * TICKS;
    for shift in 0..=2 * limit {
        let offset = shift.saturating_sub(limit);
        let other = limit.saturating_sub(shift);
        let length = left
            .len()
            .saturating_sub(offset)
            .min(right.len().saturating_sub(other));
        if length <= longest {
            continue;
        }
        let mut start = 0;
        let mut hits = 0;
        let mut gap = 0;
        for index in 0..length {
            let key = left[offset + index];
            if key != 0 && key == right[other + index] {
                hits += 1;
                gap = 0;
            } else {
                gap += 1;
                if gap > 4 {
                    start = index + 1;
                    hits = 0;
                }
                continue;
            }
            let span = index + 1 - start;
            if span > longest && hits * 10 >= span * 8 {
                longest = span;
                best = Some((offset + start, offset + index + 1));
            }
        }
    }
    let (start, end) = best?;
    if longest > 150 * TICKS
        || end >= left.len()
        || left[start..end]
            .iter()
            .copied()
            .collect::<HashSet<_>>()
            .len()
            < 14
    {
        return None;
    }
    Some((start, end))
}

/// 只从绝对 PATH 目录定位可选解码器，不在影片目录查找可执行文件。
fn decoder() -> Option<PathBuf> {
    let filename = if cfg!(windows) {
        "ffmpeg.exe"
    } else {
        "ffmpeg"
    };
    env::split_paths(&env::var_os("PATH")?)
        .filter(|dir| dir.is_absolute())
        .map(|dir| dir.join(filename))
        .find(|file| file.is_file())
}

/// 单线程读取本地容器的首条音轨，禁止网络和播放列表；切源、开始播放或超时立即终止。
fn extract(binary: &Path, path: &Path, active: &impl Fn() -> bool) -> Option<Vec<u8>> {
    let mut command = Command::new(binary);
    #[cfg(windows)]
    command.creation_flags(0x08000000);
    let mut child = command
        .args([
            "-v",
            "error",
            "-nostdin",
            "-threads",
            "1",
            "-protocol_whitelist",
            "file",
            "-format_whitelist",
            "matroska,webm,mov,mp4,m4a,3gp,3g2,mj2,avi,mpegts,mpeg",
            "-i",
        ])
        .arg(path)
        .args([
            "-map",
            "0:a:0",
            "-t",
            &SECONDS.to_string(),
            "-ac",
            "1",
            "-ar",
            &RATE.to_string(),
            "-f",
            "s16le",
            "pipe:1",
        ])
        .stdin(Stdio::null())
        .stdout(Stdio::piped())
        .stderr(Stdio::null())
        .spawn()
        .ok()?;
    let output = child.stdout.take()?;
    let reader = thread::spawn(move || {
        let mut bytes = Vec::new();
        output
            .take((SECONDS * RATE * 2 + 1) as u64)
            .read_to_end(&mut bytes)
            .ok()?;
        Some(bytes)
    });
    let started = Instant::now();
    let success = loop {
        if !active() || started.elapsed() > Duration::from_secs(20) {
            break false;
        }
        match child.try_wait() {
            Ok(Some(status)) => break status.success(),
            Ok(None) => thread::sleep(Duration::from_millis(60)),
            Err(_) => break false,
        }
    };
    if !success {
        let _ = child.kill();
        let _ = child.wait();
    }
    let bytes = reader.join().ok()??;
    if !success || bytes.len() > SECONDS * RATE * 2 {
        return None;
    }
    let samples = bytes
        .chunks_exact(2)
        .map(|pair| i16::from_le_bytes([pair[0], pair[1]]))
        .collect::<Vec<_>>();
    Some(signature(&samples))
}

impl Catalog {
    /// 空闲时仅分析有三集以上的本地剧集；按扫描签名增量保存，旧任务不能写回新文件。
    pub fn analyze_openings(&self, id: &str, active: impl Fn() -> bool) -> Result<()> {
        let source = self.get(id)?.0;
        if source.kind != Kind::Local
            || source.endpoint.starts_with(r"\\")
            || source.endpoint.starts_with("//")
        {
            return Ok(());
        }
        let Some(binary) = decoder() else {
            return Ok(());
        };
        let db = database(self.database_path())?;
        let mut seasons = HashMap::new();
        let mut pending = Vec::new();
        {
            let mut query=db.prepare("SELECT metadata,title,year,videos.path,videos.stamp,opening_audio.stamp
                FROM videos LEFT JOIN corrections USING(source,path) LEFT JOIN opening_audio USING(source,path)
                WHERE videos.source=?1 AND json_extract(metadata,'$.episode') IS NOT NULL").map_err(|_|"storage")?;
            let mut rows = query.query([id]).map_err(|_| "storage")?;
            while let Some(row) = rows.next().map_err(|_| "storage")? {
                if !active() {
                    return Ok(());
                }
                let entry = indexed_row(row).map_err(|_| "storage")?;
                let path: String = row.get(3).map_err(|_| "storage")?;
                if !media(Path::new(&path)) || entry.title.trim().is_empty() {
                    continue;
                }
                let group = (entry.title, entry.season);
                seasons
                    .entry(group.clone())
                    .or_insert_with(HashSet::new)
                    .insert(entry.episode);
                let stamp: String = row.get(4).map_err(|_| "storage")?;
                if row
                    .get::<_, Option<String>>(5)
                    .map_err(|_| "storage")?
                    .as_ref()
                    != Some(&stamp)
                {
                    pending.push((group, path, stamp));
                }
            }
        }
        for (group, path, stamp) in pending {
            if !active() {
                break;
            }
            if seasons[&group].len() < 3 {
                continue;
            }
            let Ok(file) = local_path(&source.endpoint, &path) else {
                continue;
            };
            let Some(signature) = extract(&binary, &file, &active) else {
                continue;
            };
            if active() {
                db.execute(
                    "INSERT OR REPLACE INTO opening_audio SELECT source,path,stamp,?4 FROM videos
                    WHERE source=?1 AND path=?2 AND stamp=?3",
                    params![id, path, stamp, signature],
                )
                .map_err(|_| "storage")?;
            }
        }
        Ok(())
    }

    /// 仅采用同来源、同剧、同季且另外两集都能确认的重合片段。
    pub fn local_opening(&self, id: &str, path: &str) -> Result<Option<Segment>> {
        let db = database(self.database_path())?;
        let mut query=db.prepare("WITH episodes AS (
            SELECT source,path,coalesce(title,json_extract(metadata,'$.title')) AS show_name,
            json_extract(metadata,'$.season') AS season,json_extract(metadata,'$.episode') AS episode,signature
            FROM effective_videos JOIN videos USING(source,path,metadata) JOIN opening_audio USING(source,path,stamp)
            WHERE source=?1 AND length(signature)<=2400)
            SELECT current.signature,other.episode,other.signature FROM episodes current JOIN episodes other
            ON current.show_name=other.show_name AND current.season IS other.season AND current.episode<>other.episode
            WHERE current.path=?2 ORDER BY abs(current.episode-other.episode) LIMIT 6").map_err(|_|"storage")?;
        let mut rows = query.query(params![id, path]).map_err(|_| "storage")?;
        let mut matches = Vec::new();
        while let Some(row) = rows.next().map_err(|_| "storage")? {
            let episode: u16 = row.get(1).map_err(|_| "storage")?;
            let first: Vec<u8> = row.get(0).map_err(|_| "storage")?;
            let second: Vec<u8> = row.get(2).map_err(|_| "storage")?;
            let Some((start, end)) = common(&first, &second) else {
                continue;
            };
            for &(number, begin, finish) in &matches {
                if number != episode
                    && start.abs_diff(begin) <= TICKS
                    && end.abs_diff(finish) <= TICKS
                {
                    return Ok(interval(
                        "intro",
                        start.max(begin) as f64 / TICKS as f64,
                        end.min(finish) as f64 / TICKS as f64,
                        false,
                    ));
                }
            }
            matches.push((episode, start, end));
        }
        Ok(None)
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::sources::Source;

    /// 静音、固定提示声和整集相同的副本都不生成片头。
    #[test]
    fn ignore_constant_frames() {
        for value in [0, 17, 255] {
            assert_eq!(common(&[value; 450], &[value; 450]), None);
        }
    }

    /// 用不同前情长度、相同短段噪声与静音尾部验证本地容器解码、缓存和分季隔离。
    #[test]
    #[ignore = "需要本机 FFmpeg"]
    fn opening_fixture() {
        let home = tempfile::tempdir().unwrap();
        let files = tempfile::tempdir().unwrap();
        let catalog = Catalog::open(home.path().into(), "opening-fixture".into()).unwrap();
        catalog
            .add(
                Source {
                    id: "fixture".into(),
                    kind: Kind::Local,
                    name: "Fixture".into(),
                    endpoint: files.path().to_string_lossy().into_owned(),
                    account: String::new(),
                    secured: false,
                },
                String::new(),
            )
            .unwrap();
        for episode in 1..=3 {
            let input = format!(
                "anoisesrc=seed=50:d=24:r=4000,volume='0.4+0.25*sin(23*t)':eval=frame,adelay={episode}000,apad=pad_dur=40"
            );
            let status = Command::new(decoder().unwrap())
                .args(["-v", "error", "-f", "lavfi", "-i", &input, "-c:a", "flac"])
                .arg(files.path().join(format!("Harbour.S01E0{episode}.mkv")))
                .status()
                .unwrap();
            assert!(status.success());
        }
        catalog.scan("fixture").unwrap();
        catalog.analyze_openings("fixture", || true).unwrap();
        let segment = catalog
            .local_opening("fixture", "Harbour.S01E02.mkv")
            .unwrap()
            .unwrap();
        assert!((segment.start - 2.0).abs() < 0.5 && (segment.end - 26.0).abs() < 0.5);
        std::fs::remove_file(files.path().join("Harbour.S01E03.mkv")).unwrap();
        catalog.scan("fixture").unwrap();
        assert!(
            catalog
                .local_opening("fixture", "Harbour.S01E02.mkv")
                .unwrap()
                .is_none()
        );
    }
}
