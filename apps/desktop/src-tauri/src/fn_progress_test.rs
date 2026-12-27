use crate::{engine_path, progress::Queue};
use std::{env, path::PathBuf, sync::Arc, time::Duration};
use tokio::time::sleep;
use waveflow_core::{
    Result,
    catalog::Catalog,
    player::{Control, Player, Snapshot},
    relay::Relay,
    sources::{CheckIn, Item, Kind, RemoteProgress, Source, Target},
};

struct Episode {
    catalog: Arc<Catalog>,
    source: Source,
    season: String,
    key: String,
}

/// 明确指定剧名和季集，任何歧义都禁止选择默认条目。
fn unique(mut matches: impl Iterator<Item = Item>, reason: &str) -> Result<Item> {
    let item = matches.next().ok_or(reason)?;
    if matches.next().is_some() {
        return Err("ambiguous".into());
    }
    Ok(item)
}

impl Episode {
    /// 仅用应用已有来源，要求一个飞牛账号且剧名与季集序号完全匹配。
    async fn locate() -> Result<Self> {
        let name = env::var("WAVEFLOW_FN_SERIES").map_err(|_| "series")?;
        let number = |key| {
            env::var(key)
                .ok()
                .and_then(|value| value.parse::<u16>().ok())
                .ok_or("number")
        };
        let season_tag = format!("#{:02}", number("WAVEFLOW_FN_SEASON")?);
        let episode_tag = format!("#{:02}", number("WAVEFLOW_FN_EPISODE")?);
        let dir =
            PathBuf::from(env::var_os("APPDATA").ok_or("storage")?).join("dev.waveflow.desktop");
        let catalog = Arc::new(Catalog::open(dir, "WaveFlow".into())?);
        let mut servers = catalog
            .list()?
            .into_iter()
            .filter(|entry| entry.kind == Kind::Fn);
        let source = servers.next().ok_or("missing")?;
        if servers.next().is_some() || name.trim().is_empty() {
            return Err("ambiguous".into());
        }
        let (_, secret) = catalog.get(&source.id)?;
        let mut matches = Vec::new();
        for library in source.browse(&secret, "").await? {
            if !library.key.starts_with("folder:") {
                continue;
            }
            let items = source.browse(&secret, &library.key).await?;
            matches.extend(
                items.into_iter().filter(|item| {
                    item.key.starts_with("series:") && item.name.trim() == name.trim()
                }),
            );
        }
        let series = unique(matches.into_iter(), "series-not-found")?;
        let seasons = source.browse(&secret, &series.key).await?;
        let season = unique(
            seasons
                .into_iter()
                .filter(|item| item.key.starts_with("season:") && item.detail == season_tag),
            "season-not-found",
        )?;
        let episodes = source.browse(&secret, &season.key).await?;
        let episode = unique(
            episodes
                .into_iter()
                .filter(|item| item.key.starts_with("video:") && item.detail == episode_tag),
            "episode-not-found",
        )?;
        Ok(Self {
            catalog,
            source,
            season: season.key,
            key: episode.key,
        })
    }

    /// 仅查询指定单集的明细；多版本不能确认归属时停止。
    async fn read(&self) -> Result<RemoteProgress> {
        let (source, secret) = self.catalog.get(&self.source.id)?;
        let (feature, versions) = source.item_details(&secret, &self.key).await?;
        let remote = feature.remote.ok_or("no-progress")?;
        if versions.len() != 1 || remote.version.as_deref() != Some(&versions[0].id) {
            return Err("uncertain-version".into());
        }
        Ok(remote)
    }

    /// 从单季目录独立读取，避免把详情缓存或本机断点当作服务器进度。
    async fn list_progress(&self) -> Result<RemoteProgress> {
        let (source, secret) = self.catalog.get(&self.source.id)?;
        source
            .browse(&secret, &self.season)
            .await?
            .into_iter()
            .find(|item| item.key == self.key)
            .and_then(|item| item.feature?.remote)
            .ok_or_else(|| "no-directory-progress".into())
    }
}

/// 只读预检，核对单集在目录和详情的进度是否一致，不打印定位标识。
#[test]
#[ignore = "需要显式指定已授权的剧名与季集"]
fn inspect_episode() -> Result<()> {
    tauri::async_runtime::block_on(async {
        let episode = Episode::locate().await?;
        let before = episode.read().await?;
        let listed = episode.list_progress().await?;
        let (_, secret) = episode.catalog.get(&episode.source.id)?;
        let Target::Network(_, _, versions) = episode
            .source
            .resolve(&secret, &episode.key, before.version.as_deref())
            .await?
        else {
            return Err("no-stream".into());
        };
        println!(
            "duration={:.1} position={} finished={} listed={} same_version={} session={}",
            before.duration,
            before.position,
            before.finished,
            listed.position,
            before.version == listed.version,
            versions
                .iter()
                .any(|entry| entry.active && entry.session.is_some())
        );
        Ok(())
    })
}

/// 轮询解码器而非模拟进度，定位完成并选中稳定帧后才返回。
async fn clock(player: &mut Player, position: f64) -> Result<Snapshot> {
    for _ in 0..250 {
        sleep(Duration::from_millis(40)).await;
        let snap = player.snapshot();
        if snap.failed {
            return Err("playback".into());
        }
        if snap.loaded && !snap.buffering && !snap.seeking && (snap.position - position).abs() < 0.6
        {
            return Ok(snap);
        }
    }
    Err("clock-timeout".into())
}

impl Episode {
    /// 用桌面正式队列发送开播和定位，停止前以播放器确认过的时钟为准。
    async fn play_to(&self, version: &str, seconds: f64) -> Result<()> {
        let (_, secret) = self.catalog.get(&self.source.id)?;
        let Target::Network(request, _, versions) = self
            .source
            .resolve(&secret, &self.key, Some(version))
            .await?
        else {
            return Err("no-stream".into());
        };
        if !versions
            .iter()
            .any(|item| item.active && item.id == version)
        {
            return Err("version-changed".into());
        }
        let relay = Relay::start(*request).await?;
        let mut player = Player::new(&engine_path()?, None)?;
        player.control(Control::Mute(true))?;
        player.open_with_pause(&relay.address, true)?;
        clock(&mut player, 0.0).await?;
        player.control(Control::Pause(false))?;
        sleep(Duration::from_millis(350)).await;
        let mut first = clock(&mut player, 0.35).await?;
        if first.paused || first.position <= 0.0 {
            return Err("no-playback".into());
        }
        let queue = Queue::new(self.catalog.clone());
        let mut tracker = queue
            .track(&self.source.id, &self.key, &versions, false)
            .ok_or("session")?;
        tracker.observe(&mut first, false);
        player.control(Control::Seek(seconds))?;
        let mut current = clock(&mut player, seconds).await?;
        tracker.observe(&mut current, true);
        player.control(Control::Pause(true))?;
        let mut paused = clock(&mut player, seconds).await?;
        tracker.observe(&mut paused, false);
        tracker.finish(&paused);
        queue.flush();
        player.control(Control::Stop)
    }

    /// 另一播放会话从服务器重新取得版本，不借用第一会话的标识或本机记录。
    async fn set_position(&self, version: &str, seconds: f64) -> Result<()> {
        let (source, secret) = self.catalog.get(&self.source.id)?;
        let Target::Network(_, _, versions) =
            source.resolve(&secret, &self.key, Some(version)).await?
        else {
            return Err("no-stream".into());
        };
        let active = versions
            .into_iter()
            .find(|item| item.active && item.id == version)
            .ok_or("version-changed")?;
        let mut event = CheckIn {
            transcoding: false,
            key: self.key.clone(),
            version: active.id,
            session: active.session.ok_or("session")?,
            position: seconds,
            paused: false,
            event: "Start",
        };
        source.check_in(&secret, &event).await?;
        event.event = "TimeUpdate";
        let progress = source.check_in(&secret, &event).await;
        event.event = "Stop";
        source.check_in(&secret, &event).await?;
        progress
    }

    /// 目录和详情必须报告同一版本、断点和未完播状态；请求成功不代表落盘成功。
    async fn verify(&self, version: &str, seconds: u64) -> Result<()> {
        for _ in 0..8 {
            sleep(Duration::from_millis(400)).await;
            let detail = self.read().await?;
            let list = self.list_progress().await?;
            if [&detail, &list].iter().all(|record| {
                record.version.as_deref() == Some(version)
                    && !record.finished
                    && record.position.abs_diff(seconds) <= u64::from(seconds != 0)
            }) {
                println!(
                    "expected={seconds} detail={} list={} finished=false",
                    detail.position, list.position
                );
                return Ok(());
            }
        }
        Err("readback".into())
    }
}

/// 仅限明确授权、无原断点的测试集；读写失败后仍检查并恢复，遇到他端改动则不覆盖。
#[test]
#[ignore = "写入真实飞牛进度，需要独立授权和指定测试集"]
fn episode_roundtrip() -> Result<()> {
    if env::var("WAVEFLOW_FN_PROGRESS_WRITE").as_deref() != Ok("yes") {
        return Err("read-only".into());
    }
    tauri::async_runtime::block_on(async {
        let episode = Episode::locate().await?;
        let before = episode.read().await?;
        let version = before.version.as_deref().ok_or("version")?;
        if before.finished || before.position != 0 || before.duration < 600.0 {
            return Err("not-an-empty-test-episode".into());
        }
        episode.verify(version, 0).await?;
        let result = async {
            episode.play_to(version, 183.0).await?;
            episode.verify(version, 183).await?;
            episode.set_position(version, 97.0).await?;
            episode.verify(version, 97).await
        }
        .await;
        let current = episode.read().await?;
        println!(
            "before_restore={} finished={}",
            current.position, current.finished
        );
        if current.finished
            || current.version != before.version
            || ![0, 97, 183]
                .iter()
                .any(|value| current.position.abs_diff(*value) <= 1)
        {
            return Err("concurrent-change".into());
        }
        if current.position != 0 {
            episode.set_position(version, 0.0).await?;
        }
        episode.verify(version, 0).await?;
        result
    })
}
