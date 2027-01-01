use super::*;

/// 所有实机播放与画质检查都要求排除名单，并额外排除指定剧目和非电影条目。
pub(super) async fn playback_samples() -> Result<(Source, String, Vec<Item>)> {
    std::env::var("WAVEFLOW_FN_EXCLUDE").map_err(|_| "missingExclusions")?;
    let (source, secret, mut titles) = library().await?;
    let mut seen = HashSet::new();
    titles
        .retain(|item| allowed_movie(item, "暗黑|闇黑|黑暗|dark") && seen.insert(item.key.clone()));
    if titles.is_empty() {
        return Err("missing".into());
    }
    Ok((source, secret, titles))
}

/// 真实来源必须返回至少一个可用档位；不启动转码、不上报进度、不输出媒体信息。
#[tokio::test]
#[ignore = "需要已授权的飞牛来源和可转码影片"]
async fn read_quality() -> Result<()> {
    let (source, secret, titles) = playback_samples().await?;
    let movie = &titles[0];
    let choices = waveflow_core::fn_quality::choices(&source, &secret, &movie.key).await?;
    if choices.is_empty() {
        return Err("noQualityProfiles".into());
    }
    Ok(())
}

/// 单独检查正常播放的 GET 响应；未返回地址时不能判定转码可用。
#[tokio::test]
#[ignore = "需要已授权的飞牛来源及限定的电影范围"]
async fn direct_offer() -> Result<()> {
    let (source, secret, titles) = playback_samples().await?;
    let movie = &titles[0];
    let offer = waveflow_core::fnos::direct_offer(&source, &secret, &movie.key).await?;
    println!("{offer:?}");
    if !offer.has_transcoding_url {
        return Err("noTranscodingUrlInGet".into());
    }
    Ok(())
}

/// 抽查最多五部不同电影的默认版本，只统计播放描述，不拉流或上报进度。
#[tokio::test]
#[ignore = "需要授权只读飞牛来源并指定排除名单"]
async fn sample_playback_offers() -> Result<()> {
    let (source, secret, titles) = playback_samples().await?;
    let samples = titles.len().min(5);
    let mut declared = 0;
    let mut supported = 0;
    let mut urls = 0;
    let mut hls = 0;
    for movie in &titles[..samples] {
        let offer = waveflow_core::fnos::direct_offer(&source, &secret, &movie.key).await?;
        declared += usize::from(offer.supports_transcoding.is_some());
        supported += usize::from(offer.supports_transcoding == Some(true));
        urls += usize::from(offer.has_transcoding_url);
        hls += usize::from(offer.declares_hls);
    }
    println!("samples={samples} declared={declared} supported={supported} urls={urls} hls={hls}");
    if urls == 0 {
        return Err("noTranscodingUrlInSample".into());
    }
    Ok(())
}

/// 使用影视来源的兼容播放协商接口，只统计转码能力，不取流、不写回、不输出地址。
#[tokio::test]
#[ignore = "需要已授权的飞牛来源"]
async fn compatible_quality() -> Result<()> {
    let (source, secret, titles) = playback_samples().await?;
    let movie = &titles[0];
    let offered = waveflow_core::fnos::compatible_quality(&source, &secret, &movie.key).await?;
    println!("transcode_url={offered}");
    Ok(())
}

/// 只核对兼容主清单格式，不请求子清单或写入播放进度。
#[tokio::test]
#[ignore = "需要已授权的飞牛来源及限定的电影范围"]
async fn compatible_manifest() -> Result<()> {
    let (source, secret, titles) = playback_samples().await?;
    let movie = &titles[0];
    waveflow_core::fnos::compatible_manifest(&source, &secret, &movie.key).await
}
