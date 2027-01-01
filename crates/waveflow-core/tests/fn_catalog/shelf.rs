use super::*;

/// 只读核对允许的电影断点，不解析原片、不创建会话，不输出片名。
#[tokio::test]
#[ignore = "需要已保存的飞牛来源和排除名单"]
async fn read_shelf_progress() -> Result<()> {
    std::env::var("WAVEFLOW_FN_EXCLUDE").map_err(|_| "missingExclusions")?;
    let (source, secret, titles) = library().await?;
    let movie = titles
        .iter()
        .find(|item| {
            item.feature
                .as_ref()
                .and_then(|feature| feature.remote.as_ref())
                .is_some_and(|remote| !remote.finished && remote.position >= 5)
        })
        .ok_or("noAllowedResume")?;
    let listed = source.shelf_progress(&secret, &[]).await?;
    let known = source
        .shelf_progress(&secret, std::slice::from_ref(&movie.key))
        .await?;
    let (detail, _) = source.item_details(&secret, &movie.key).await?;
    let progress = known
        .iter()
        .find(|item| item.key == movie.key)
        .and_then(|item| item.feature.as_ref())
        .and_then(|feature| feature.remote.as_ref())
        .ok_or("missingProgress")?;
    println!(
        "listed={} timestamp={} version={} duration={}",
        listed.iter().any(|item| item.key == movie.key),
        progress.updated.is_some(),
        progress.version.is_some(),
        progress.duration > 0.0
    );
    if detail.remote.as_ref() != Some(progress) {
        return Err("detailMismatch".into());
    }
    Ok(())
}

/// 使用用户已有的飞牛来源，只读核验目录、断点和详情，不输出影片或凭据。
#[tokio::test]
#[ignore = "requires an existing Windows WaveFlow fnOS source"]
async fn read_library() -> Result<()> {
    let (source, secret, titles) = library().await?;
    let has_story = |item: &&Item| {
        item.feature
            .as_ref()
            .is_some_and(|feature| !feature.overview.is_empty())
    };
    let resumable = titles
        .iter()
        .filter(|item| {
            !item.folder
                && item
                    .feature
                    .as_ref()
                    .and_then(|feature| feature.remote.as_ref())
                    .is_some_and(|remote| {
                        !remote.finished
                            && remote.position >= 5
                            && (remote.position as f64) < remote.duration * 0.96
                    })
        })
        .collect::<Vec<_>>();
    let movie = resumable
        .first()
        .copied()
        .or_else(|| titles.iter().find(|item| !item.folder))
        .ok_or("missing")?;
    let (feature, versions) = source.item_details(&secret, &movie.key).await?;
    let Target::Network(_, _, playback) = source.resolve(&secret, &movie.key, None).await? else {
        return Err("stream".into());
    };
    println!(
        "play_session={} rated={} with_runtime={} with_year={} with_genre={} progress_timestamp={}",
        playback
            .iter()
            .any(|entry| entry.active && entry.session.is_some()),
        titles
            .iter()
            .filter(|item| item
                .feature
                .as_ref()
                .is_some_and(|data| data.rating.is_some()))
            .count(),
        titles
            .iter()
            .filter(|item| item
                .feature
                .as_ref()
                .is_some_and(|data| data.minutes.is_some()))
            .count(),
        titles
            .iter()
            .filter(|item| item.detail.parse::<u16>().is_ok())
            .count(),
        titles
            .iter()
            .filter(|item| item
                .feature
                .as_ref()
                .is_some_and(|data| !data.genres.is_empty()))
            .count(),
        feature
            .remote
            .as_ref()
            .is_some_and(|remote| remote.updated.is_some())
    );
    println!(
        "credits={} cast_images={}",
        feature.credits.len(),
        feature
            .credits
            .iter()
            .filter(|credit| credit.tag.is_some() && credit.id.is_some())
            .count()
    );
    let matched = feature.remote.as_ref().is_some_and(|remote| {
        versions
            .iter()
            .any(|version| Some(&version.id) == remote.version.as_ref())
    });
    let mut episodes = Vec::new();
    if let Some(show) = titles.iter().find(|item| item.key.starts_with("series:")) {
        let depth = source.series_depth(&secret, &show.key).await?;
        let seasons = source.browse(&secret, &show.key).await?;
        if let Some(season) = seasons.first() {
            episodes = source.browse(&secret, &season.key).await?;
        }
        let expected = if seasons.len() == 1 {
            episodes.len()
        } else {
            seasons.len()
        };
        assert_eq!(depth as usize, expected.min(3));
        println!("verified_stack_depth={depth}");
    }
    println!(
        "shows={} stacked={} episode_series={} episode_season={}",
        titles
            .iter()
            .filter(|item| item.key.starts_with("series:"))
            .count(),
        titles
            .iter()
            .filter(|item| item.key.starts_with("series:")
                && item
                    .feature
                    .as_ref()
                    .is_some_and(|data| data.parts.is_some()))
            .count(),
        episodes
            .iter()
            .filter(|item| item
                .feature
                .as_ref()
                .is_some_and(|data| data.series_name.is_some()))
            .count(),
        episodes
            .iter()
            .filter(|item| item
                .feature
                .as_ref()
                .is_some_and(|data| data.season_number.is_some()))
            .count()
    );
    println!(
        "items={} synopsis={} resumable={} detail={} matched={} episodes={} episode_synopsis={}",
        titles.len(),
        titles.iter().filter(has_story).count(),
        resumable.len(),
        !feature.overview.is_empty(),
        matched,
        episodes.len(),
        episodes.iter().filter(has_story).count()
    );
    Ok(())
}
