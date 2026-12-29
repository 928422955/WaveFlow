#![cfg(windows)]

use reqwest::{RequestBuilder, header};
use std::{env, path::PathBuf, process::Command};
use waveflow_core::{
    Result,
    catalog::Catalog,
    relay::Relay,
    sources::{Kind, Target, send},
};

const LIMIT: u64 = 2 * 1024 * 1024 * 1024;
/// 测试沙箱只允许两套约定的端口和模拟器名称，禁止把测试发往真机。
fn device_target() -> (&'static str, &'static str) {
    if env::var("WAVEFLOW_ANDROID_AVD").as_deref() == Ok("WaveFlow_Series_37") {
        ("emulator-5574", "WaveFlow_Series_37")
    } else {
        ("emulator-5572", "WaveFlow_API37")
    }
}

/// 只读取当前已授权的飞牛来源，多个来源时不替用户猜测要访问哪一个。
async fn sample() -> Result<(RequestBuilder, u64)> {
    let dir = PathBuf::from(env::var_os("APPDATA").ok_or("storage")?).join("dev.waveflow.desktop");
    let catalog = Catalog::open(dir, "WaveFlow".into())?;
    let entries = catalog.list()?;
    let mut sources = entries.iter().filter(|source| source.kind == Kind::Fn);
    let entry = sources.next().ok_or("missingSource")?;
    if sources.next().is_some() {
        return Err("multipleSources".into());
    }
    let (source, secret) = catalog.get(&entry.id)?;
    let views = source.browse(&secret, "").await?;
    let titles = source
        .browse(&secret, &views.first().ok_or("empty")?.key)
        .await?;
    let mut samples = Vec::new();
    for series in titles
        .iter()
        .filter(|item| item.key.starts_with("series:"))
        .take(4)
    {
        let seasons = source.browse(&secret, &series.key).await?;
        let Some(season) = seasons.first() else {
            continue;
        };
        let episodes = source.browse(&secret, &season.key).await?;
        samples.extend(episodes.into_iter().filter(|item| !item.folder).take(2));
    }
    samples.extend(titles.into_iter().filter(|item| !item.folder).take(4));
    let mut candidates = Vec::new();
    for item in samples {
        let (_, versions) = source.item_details(&secret, &item.key).await?;
        for version in versions {
            candidates.push((item.key.clone(), version));
        }
    }
    for (key, version) in candidates {
        let Target::Network(request, _, versions) =
            source.resolve(&secret, &key, Some(&version.id)).await?
        else {
            continue;
        };
        if !versions
            .iter()
            .any(|current| current.active && current.id == version.id)
        {
            continue;
        }
        let probe = request
            .try_clone()
            .ok_or("request")?
            .header(header::RANGE, "bytes=0-0");
        let response = send(probe).await?;
        let headers = response.headers();
        let size = match response.status().as_u16() {
            206 => headers
                .get(header::CONTENT_RANGE)
                .and_then(|value| value.to_str().ok())
                .and_then(|value| value.strip_prefix("bytes 0-0/"))
                .and_then(|value| value.parse::<u64>().ok()),
            _ => None,
        };
        let Some(bytes) = size else {
            continue;
        };
        let content = headers
            .get(header::CONTENT_TYPE)
            .and_then(|value| value.to_str().ok())
            .unwrap_or_default();
        let media =
            content.starts_with("video/") || content.starts_with("application/octet-stream");
        if media && (1..=LIMIT).contains(&bytes) {
            return Ok((*request, bytes));
        }
    }
    Err("noBoundedOriginal".into())
}

/// 只向固定模拟器发送指令；报告不得包含资源地址、请求头或片名。
fn device(arguments: &[&str]) -> Result<String> {
    let output = Command::new("adb")
        .args(["-s", device_target().0])
        .args(arguments)
        .output()
        .map_err(|_| "adb")?;
    if !output.status.success() {
        return Err("device".into());
    }
    Ok(String::from_utf8_lossy(&output.stdout).trim().to_string())
}

/// 手动授权后只转发一个原片，安卓端不需要接触桌面凭据，测试返回时关闭转发。
#[tokio::test(flavor = "multi_thread")]
#[ignore = "requires explicit consent and a configured Windows WaveFlow FN source"]
async fn android_original() -> Result<()> {
    if env::var("WAVEFLOW_ANDROID_LIVE").as_deref() != Ok("1") {
        return Err("liveTestDisabled".into());
    }
    let avd = device(&["emu", "avd", "name"])?;
    if avd.lines().next().map(str::trim) != Some(device_target().1)
        || device(&["shell", "getprop", "ro.kernel.qemu"])? != "1"
        || device(&["shell", "getprop", "ro.build.version.sdk"])? != "37"
    {
        return Err("wrongEmulator".into());
    }
    let (request, bytes) = sample().await?;
    let relay = Relay::start(request).await?;
    let resource = relay
        .address
        .strip_prefix("http://127.0.0.1:")
        .ok_or("relay")?;
    let report = device(&[
        "shell",
        "am",
        "instrument",
        "-w",
        "-e",
        "liveOriginal",
        resource,
        "-e",
        "size",
        &bytes.to_string(),
        "-e",
        "class",
        "dev.waveflow.android.LiveOriginalTest",
        "dev.waveflow.android.debug.test/androidx.test.runner.AndroidJUnitRunner",
    ])?;
    if !report.contains("OK (1 test)") || !report.contains("WAVEFLOW_OFFLINE_VERIFIED") {
        let location = report
            .lines()
            .find_map(|line| line.split_once("LiveOriginalTest.kt:"))
            .map(|(_, rest)| {
                rest.chars()
                    .take_while(char::is_ascii_digit)
                    .collect::<String>()
            })
            .unwrap_or_default();
        return Err(format!("liveOriginalFailed:{location}"));
    }
    println!("verified_bytes={bytes}");
    Ok(())
}
