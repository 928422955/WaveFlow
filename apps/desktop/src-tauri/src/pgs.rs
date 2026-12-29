use std::fs::File;
use std::io::{self, BufRead, BufReader, BufWriter, Read, Seek, SeekFrom, Write};
use std::path::{Path, PathBuf};
use tempfile::NamedTempFile;

const MAX_FILE: u64 = 128 << 20;
const MAX_FRAME: usize = 8 << 20;
const MAX_FRAMES: usize = 100_000;
const PRESENTATION: u8 = 0x16;
const END: u8 = 0x80;
const CUES: u32 = 0x1c53bb6b;

/// 写入有界 EBML 元素，统一使用四字节长度，方便回填索引位置。
fn element(id: u32, data: &[u8]) -> Vec<u8> {
    let mut bytes = Vec::with_capacity(data.len() + 8);
    bytes.extend_from_slice(&id.to_be_bytes()[id.leading_zeros() as usize / 8..]);
    bytes.extend_from_slice(&(0x10000000 | data.len() as u32).to_be_bytes());
    bytes.extend_from_slice(data);
    bytes
}

/// 只声明一条 PGS 字幕轨，保留原片时间轴，时间戳单位为毫秒。
fn metadata(index: u64) -> Vec<u8> {
    let seek = [
        element(0x53ab, &CUES.to_be_bytes()),
        element(0x53ac, &index.to_be_bytes()),
    ]
    .concat();
    let info = [
        element(0x2ad7b1, &1_000_000u32.to_be_bytes()),
        element(0x4d80, b"WaveFlow"),
        element(0x5741, b"WaveFlow"),
    ]
    .concat();
    let track = [
        element(0xd7, &[1]),
        element(0x73c5, &[1]),
        element(0x83, &[0x11]),
        element(0x86, b"S_HDMV/PGS"),
    ]
    .concat();
    [
        element(0x114d9b74, &element(0x4dbb, &seek)),
        element(0x1549a966, &info),
        element(0x1654ae6b, &element(0xae, &track)),
    ]
    .concat()
}

/// 将同一显示集的调色板、对象和清屏包合并；缺段或过大时回退原生加载。
fn frame(input: &mut impl Read) -> io::Result<(u32, Vec<u8>)> {
    let mut block = vec![0x81, 0, 0, 0x80];
    let mut time = None;
    loop {
        let mut header = [0; 13];
        input.read_exact(&mut header)?;
        let kind = header[10];
        let size = u16::from_be_bytes([header[11], header[12]]) as usize;
        if &header[..2] != b"PG" || block.len() + size + 3 > MAX_FRAME {
            return Err(io::ErrorKind::InvalidData.into());
        }
        match kind {
            PRESENTATION if time.is_none() && size >= 11 => {
                let pts = u32::from_be_bytes([header[2], header[3], header[4], header[5]]);
                time = Some(((u64::from(pts) + 45) / 90) as u32);
            }
            0x14 | 0x15 | 0x17 | END if time.is_some() => {}
            _ => return Err(io::ErrorKind::InvalidData.into()),
        }
        block.extend_from_slice(&header[10..]);
        let offset = block.len();
        block.resize(offset + size, 0);
        input.read_exact(&mut block[offset..])?;
        if kind == PRESENTATION && block[offset + 7] & 0xc0 == 0 {
            block[3] = 0;
        }
        if kind == END {
            return Ok((time.ok_or(io::ErrorKind::InvalidData)?, block));
        }
    }
}

/// 每个显示集单独封装，索引只指向可独立解码的起点，保留清屏及增量绘制顺序。
fn mux(mut input: impl BufRead, mut output: impl Write + Seek) -> io::Result<()> {
    let header = [
        element(0x4282, b"matroska"),
        element(0x4287, &[4]),
        element(0x4285, &[2]),
    ]
    .concat();
    output.write_all(&element(0x1a45dfa3, &header))?;
    output.write_all(&0x18538067u32.to_be_bytes())?;
    output.write_all(&[1, 255, 255, 255, 255, 255, 255, 255])?;
    let start = output.stream_position()?;
    let prefix = metadata(0);
    output.write_all(&prefix)?;
    let mut offset = prefix.len() as u64;
    let mut cues = Vec::new();
    let mut last = 0;
    let mut count = 0;
    while !input.fill_buf()?.is_empty() {
        let (time, block) = frame(&mut input)?;
        if count >= MAX_FRAMES || time < last {
            return Err(io::ErrorKind::InvalidData.into());
        }
        if block[3] != 0 {
            let location = [element(0xf7, &[1]), element(0xf1, &offset.to_be_bytes())].concat();
            let cue = [element(0xb3, &time.to_be_bytes()), element(0xb7, &location)].concat();
            cues.extend(element(0xbb, &cue));
        }
        let data = [element(0xe7, &time.to_be_bytes()), element(0xa3, &block)].concat();
        let cluster = element(0x1f43b675, &data);
        output.write_all(&cluster)?;
        offset += cluster.len() as u64;
        last = time;
        count += 1;
    }
    if cues.is_empty() {
        return Err(io::ErrorKind::InvalidData.into());
    }
    output.write_all(&element(CUES, &cues))?;
    output.seek(SeekFrom::Start(start))?;
    output.write_all(&metadata(offset))?;
    output.flush()
}

/// 语言后缀只接受两三位语言码及可选文字、地区，不把集号当作语言。
fn language_suffix(suffix: &str) -> bool {
    let mut parts = suffix.split(['-', '_']).peekable();
    let Some(language) = parts.next() else {
        return false;
    };
    if !(2..=3).contains(&language.len())
        || !language.bytes().all(|byte| byte.is_ascii_alphabetic())
    {
        return false;
    }
    parts.next_if(|part| part.len() == 4 && part.bytes().all(|byte| byte.is_ascii_alphabetic()));
    parts.next_if(|part| part.len() == 2 && part.bytes().all(|byte| byte.is_ascii_alphabetic()));
    parts.next().is_none()
}

/// 精确同名优先；限制目录遍历、候选数和总读取量，单条字幕损坏不影响其余轨道。
pub fn siblings(movie: &Path) -> Vec<(PathBuf, NamedTempFile)> {
    let exact = movie.with_extension("sup");
    let mut candidates = vec![exact.clone()];
    if let (Some(parent), Some(stem)) = (
        movie.parent(),
        movie.file_stem().and_then(|name| name.to_str()),
    ) && let Ok(entries) = parent.read_dir()
    {
        for entry in entries.take(4096).flatten() {
            let path = entry.path();
            if !path
                .extension()
                .is_some_and(|ext| ext.eq_ignore_ascii_case("sup"))
            {
                continue;
            }
            let Some(name) = path.file_stem().and_then(|name| name.to_str()) else {
                continue;
            };
            let Some((base, suffix)) = name.split_at_checked(stem.len()) else {
                continue;
            };
            if !(base == stem || cfg!(windows) && base.eq_ignore_ascii_case(stem)) {
                continue;
            }
            if suffix.is_empty() && !cfg!(windows) && path != exact
                || suffix.strip_prefix('.').is_some_and(language_suffix)
            {
                candidates.push(path);
            }
        }
    }
    candidates[1..].sort_unstable();
    let mut budget = MAX_FILE;
    candidates
        .into_iter()
        .filter_map(|path| {
            let metadata = path.symlink_metadata().ok()?;
            if !metadata.is_file() || metadata.len() > budget {
                return None;
            }
            budget -= metadata.len();
            let indexed = prepare(&path).ok()?;
            Some((path, indexed))
        })
        .take(8)
        .collect()
}

/// 索引本地 SUP，临时文件由当前播放会话持有。
pub fn prepare(path: &Path) -> io::Result<NamedTempFile> {
    let input = File::open(path)?;
    let metadata = input.metadata()?;
    let size = metadata.len();
    if !metadata.is_file() || size > MAX_FILE {
        return Err(io::ErrorKind::InvalidData.into());
    }
    let mut output = tempfile::Builder::new().suffix(".mks").tempfile()?;
    mux(
        BufReader::new(input.take(size)),
        BufWriter::new(output.as_file_mut()),
    )?;
    Ok(output)
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::io::Cursor;

    /// 只匹配完整文件名，损坏时保留原文件，索引随播放会话释放。
    #[test]
    fn sibling_index_lifetime() {
        let folder = tempfile::tempdir().unwrap();
        let movie = folder.path().join("file 01.mkv");
        let original = movie.with_extension("sup");
        let data = display_set(90_000, 0x80);
        std::fs::write(folder.path().join("file 010.sup"), &data).unwrap();
        assert!(siblings(&movie).is_empty());
        std::fs::write(&original, b"PG").unwrap();
        assert!(siblings(&movie).is_empty());
        std::fs::write(&original, &data).unwrap();
        let (file, indexed) = siblings(&movie).pop().unwrap();
        assert_eq!(file, original);
        let index_path = indexed.path().to_owned();
        assert!(index_path.is_file());
        drop(indexed);
        assert!(!index_path.exists());
        assert_eq!(std::fs::read(original).unwrap(), data);
    }

    /// 混合语言、坏轨、目录与同前缀的剧集不能串轨。
    #[test]
    fn language_sidecars() {
        let folder = tempfile::tempdir().unwrap();
        let movie = folder.path().join("剧.01.mkv");
        for suffix in [
            "zh",
            "en",
            "zh-Hans",
            "zh_Hant_TW",
            "E02",
            "02.zh",
            "extra",
            "en.1",
        ] {
            let path = folder.path().join(format!("剧.01.{suffix}.sup"));
            std::fs::write(path, display_set(90_000, 0x80)).unwrap();
        }
        std::fs::write(folder.path().join("剧.01.de.sup"), b"PG").unwrap();
        std::fs::create_dir(folder.path().join("剧.01.fr.sup")).unwrap();
        let tracks = siblings(&movie);
        assert_eq!(tracks.len(), 4);
        for suffix in ["zh", "en", "zh-Hans", "zh_Hant_TW"] {
            let path = folder.path().join(format!("剧.01.{suffix}.sup"));
            assert!(tracks.iter().any(|(original, _)| original == &path));
        }
    }

    /// 构造带独立起点或依赖上一帧的清屏显示集。
    fn display_set(pts: u32, state: u8) -> Vec<u8> {
        let mut data = b"PG".to_vec();
        data.extend_from_slice(&pts.to_be_bytes());
        data.extend_from_slice(&[0, 0, 0, 0, PRESENTATION, 0, 11]);
        data.extend_from_slice(&[5, 0, 2, 208, 32, 0, 0, state, 0, 0, 0]);
        data.extend_from_slice(b"PG\0\0\0\0\0\0\0\0\x80\0\0");
        data
    }

    /// 毫秒换算只看显示段的时间，不接受缺头、截断和没有结束段的输入。
    #[test]
    fn display_set_boundaries() {
        let mut data = display_set(90_000, 0x80);
        for end in 0..data.len() {
            assert!(frame(&mut &data[..end]).is_err());
        }
        let (time, block) = frame(&mut data.as_slice()).unwrap();
        assert_eq!(time, 1000);
        assert_eq!(block.len(), 21);
        assert!(mux(data.as_slice(), Cursor::new(Vec::new())).is_ok());
        data[0] = 0;
        assert!(frame(&mut data.as_slice()).is_err());
    }

    /// 只有独立显示集才能作为定位起点，时间倒退时不生成错误索引。
    #[test]
    fn seek_boundaries() {
        let dependent = display_set(90_045, 0);
        let (time, block) = frame(&mut dependent.as_slice()).unwrap();
        assert_eq!((time, block[3]), (1001, 0));
        assert!(mux(dependent.as_slice(), Cursor::new(Vec::new())).is_err());
        let mut timeline = display_set(90_000, 0x80);
        timeline.extend(dependent);
        assert!(mux(timeline.as_slice(), Cursor::new(Vec::new())).is_ok());
        timeline.extend(display_set(0, 0x80));
        assert!(mux(timeline.as_slice(), Cursor::new(Vec::new())).is_err());
    }
}
