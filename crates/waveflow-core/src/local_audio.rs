#[cfg(windows)]
use std::os::windows::process::CommandExt;
#[cfg(windows)]
use std::path::{Component, Prefix};
use std::{
    env,
    io::Read,
    path::{Path, PathBuf},
    process::{Command, Stdio},
    thread,
    time::{Duration, Instant},
};

pub(crate) const RATE: usize = 4000;

#[test]
#[cfg(windows)]
fn disk_paths_include_canonicalized_filenames_but_never_unc() {
    for path in [r"D:\movies\one.mp4", r"\\?\D:\movies\one.mp4"] {
        assert!(local(Path::new(path)));
    }
    for path in [
        r"\\server\movies\one.mp4",
        r"\\?\UNC\server\movies\one.mp4",
        r"\\.\pipe\media",
        r"D:relative.mkv",
        "https://example.invalid/video",
    ] {
        assert!(!local(Path::new(path)));
    }
}

pub fn local(path: &Path) -> bool {
    #[cfg(windows)]
    {
        path.is_absolute()
            && matches!(path.components().next(),Some(Component::Prefix(prefix))
            if matches!(prefix.kind(),Prefix::Disk(_)|Prefix::VerbatimDisk(_)))
    }
    #[cfg(not(windows))]
    {
        path.is_absolute()
    }
}

/// 只从绝对 PATH 目录定位可选解码器，不在影片目录查找可执行文件。
pub(crate) fn decoder() -> Option<PathBuf> {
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

pub(crate) fn decode(
    binary: &Path,
    path: &Path,
    stream: Option<u32>,
    from: usize,
    seconds: usize,
    active: &impl Fn() -> bool,
) -> Option<Vec<i16>> {
    extract(binary, path, stream, from, seconds, active, false)
}

pub(crate) fn extract(
    binary: &Path,
    path: &Path,
    stream: Option<u32>,
    from: usize,
    seconds: usize,
    active: &impl Fn() -> bool,
    relay: bool,
) -> Option<Vec<i16>> {
    let mapping = stream.map_or_else(|| "0:a:0".to_owned(), |index| format!("0:{index}"));
    let mut command = Command::new(binary);
    #[cfg(windows)]
    command.creation_flags(0x08000000);
    if stream.is_some() {
        command.args(["-ss", &from.to_string()]);
    }
    if relay {
        command
            .env_remove("http_proxy")
            .env_remove("HTTP_PROXY")
            .env("no_proxy", "127.0.0.1")
            .args(["-rw_timeout", "4000000"]);
    }
    let mut child = command
        .args([
            "-v",
            "error",
            "-nostdin",
            "-threads",
            "1",
            "-protocol_whitelist",
            if relay { "http,tcp" } else { "file" },
            "-format_whitelist",
            "matroska,webm,mov,mp4,m4a,3gp,3g2,mj2,avi,mpegts,mpeg",
            "-i",
        ])
        .arg(path)
        .args([
            "-map",
            &mapping,
            "-t",
            &seconds.to_string(),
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
            .take((seconds * RATE * 2 + 1) as u64)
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
    if !success || bytes.len() > seconds * RATE * 2 {
        return None;
    }
    let samples = bytes
        .chunks_exact(2)
        .map(|pair| i16::from_le_bytes([pair[0], pair[1]]))
        .collect::<Vec<_>>();
    Some(samples)
}
