use std::{collections::HashSet, path::PathBuf};
#[cfg(windows)]
use std::{
    env,
    path::Path,
    time::{Duration, Instant},
};
#[cfg(windows)]
use waveflow_core::{
    fn_quality::{Output, Quality, Selection},
    player::{Control, Player, Snapshot},
    relay::Relay,
};
#[cfg(windows)]
#[path = "../support/mod.rs"]
mod support;
use waveflow_core::{
    Result,
    catalog::Catalog,
    sources::{Item, Kind, Source, Target},
};

mod quality;
mod shelf;
mod stream;
mod transcode;
mod version;

/// 通过已有来源打开片库，不发起新登录或更改配置。
async fn library() -> Result<(Source, String, Vec<Item>)> {
    let dir =
        PathBuf::from(std::env::var_os("APPDATA").ok_or("storage")?).join("dev.waveflow.desktop");
    let catalog = Catalog::open(dir, "WaveFlow".into())?;
    let entry = catalog
        .list()?
        .into_iter()
        .find(|entry| entry.kind == Kind::Fn)
        .ok_or("missing")?;
    let (source, secret) = catalog.get(&entry.id)?;
    let root = source.browse(&secret, "").await?;
    let folder = root.first().ok_or("missing")?;
    let mut titles = source.browse(&secret, &folder.key).await?;
    if let Ok(excluded) = std::env::var("WAVEFLOW_FN_EXCLUDE") {
        titles.retain(|item| allowed_movie(item, &excluded));
    }
    Ok((source, secret, titles))
}

/// 限定实测范围时只选可辨认的独立电影，排除剧集、未知标题和指定别名。
fn allowed_movie(item: &Item, excluded: &str) -> bool {
    let name = item.name.trim().to_lowercase();
    !name.is_empty()
        && !item.folder
        && item.key.starts_with("video:")
        && item
            .feature
            .as_ref()
            .is_some_and(|feature| feature.series_name.is_none() && feature.season_number.is_none())
        && excluded
            .split('|')
            .all(|alias| !name.contains(&alias.trim().to_lowercase()))
}
