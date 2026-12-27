#[cfg(windows)]
mod support;

use std::{
    env,
    path::Path,
    time::{Duration, Instant},
};
use waveflow_core::{
    catalog::Catalog,
    player::{Control, Player},
    relay::Relay,
    sources::{Input, Kind, Source, Target, client},
};

/// 使用用户指定的兼容服务，仅浏览片库、读取原片并定位，不提交远程播放记录。
#[tokio::test(flavor = "multi_thread")]
#[ignore = "需要用户明确授权、现场输入密码以及可用的飞牛影视媒体库"]
async fn fn_media() {
    let endpoint = env::var("WAVEFLOW_FN_URL").expect("WAVEFLOW_FN_URL");
    let username = env::var("WAVEFLOW_FN_USER").expect("WAVEFLOW_FN_USER");
    let password = rpassword::prompt_password("WaveFlow password: ").unwrap();
    let (source, secret) = Source::connect(Input {
        endpoint,
        username,
        password,
        kind: Kind::Fn,
        name: "fixture".into(),
    })
    .await
    .unwrap();
    let temp = tempfile::tempdir().unwrap();
    let service = format!("waveflow-test-{}", std::process::id());
    let catalog = Catalog::open(temp.path().into(), service.clone()).unwrap();
    let id = source.id.clone();
    catalog.add(source, secret).unwrap();
    let reopened = Catalog::open(temp.path().into(), service).unwrap();
    let result = reopened.get(&id);
    reopened.remove(&id).unwrap();
    let (source, secret) = result.unwrap();
    let views = source.browse(&secret, "").await.unwrap();
    let items = source.browse(&secret, &views[0].key).await.unwrap();
    let show = items
        .iter()
        .find(|item| item.key.starts_with("series:"))
        .unwrap();
    let seasons = source.browse(&secret, &show.key).await.unwrap();
    let episodes = source.browse(&secret, &seasons[0].key).await.unwrap();
    assert!(!episodes[0].folder);
    let movie = items.iter().find(|item| !item.folder).unwrap();
    let feature = movie.feature.as_ref().unwrap();
    let poster = source
        .artwork(&secret, &movie.key, false, &feature.tags[0])
        .await;
    let backdrop = source
        .artwork(&secret, &movie.key, true, &feature.tags[1])
        .await;
    if feature.cover {
        assert!(poster.is_ok());
    }
    if feature.backdrop {
        assert!(backdrop.is_ok());
    }
    println!(
        "artwork cover={} backdrop={} overview={} poster_bytes={:?} backdrop_bytes={:?}",
        feature.cover,
        feature.backdrop,
        !feature.overview.is_empty(),
        poster.as_ref().map(Vec::len),
        backdrop.as_ref().map(Vec::len)
    );
    let Target::Network(request, subtitles, versions) =
        source.resolve(&secret, &movie.key, None).await.unwrap()
    else {
        panic!("No stream");
    };
    assert_eq!(versions.iter().filter(|version| version.active).count(), 1);
    println!(
        "external_subtitles={} versions={}",
        subtitles.len(),
        versions.len()
    );
    if let Some(first) = subtitles.first() {
        let file = source.materialize(&secret, first).await.unwrap();
        assert!(file.as_file().metadata().unwrap().len() > 0);
    }
    let relay = Relay::start(*request).await.unwrap();
    let response = client()
        .unwrap()
        .get(&relay.address)
        .header("Range", "bytes=0-1023")
        .send()
        .await
        .unwrap();
    assert_eq!(response.status(), 206);
    assert_eq!(response.bytes().await.unwrap().len(), 1024);
    let dll = Path::new(env!("CARGO_MANIFEST_DIR"))
        .join("../../.local/libmpv-2.dll")
        .canonicalize()
        .unwrap();
    #[cfg(windows)]
    let surface = env::var_os("WAVEFLOW_FN_GPU")
        .filter(|value| value == "1")
        .map(|_| support::Surface::new());
    #[cfg(windows)]
    let window = surface.as_ref().map(|handle| handle.0 as usize);
    #[cfg(not(windows))]
    let window = None;
    let mut player = Player::new(&dll, window).unwrap();
    player.control(Control::Mute(true)).unwrap();
    let start = Instant::now();
    let mut first_frame = None;
    player.open(&relay.address).unwrap();
    let mut positioned = false;
    for _ in 0..300 {
        for _ in 0..6 {
            #[cfg(windows)]
            if let Some(handle) = &surface {
                handle.pump();
            }
            tokio::time::sleep(Duration::from_millis(16)).await;
        }
        let state = player.snapshot();
        assert!(!state.failed);
        if !state.loaded || state.position < 0.3 {
            continue;
        }
        if !positioned {
            first_frame = Some(start.elapsed());
            assert!(state.duration > 65.0);
            player.control(Control::Seek(60.0)).unwrap();
            positioned = true;
            continue;
        }
        if state.position > 60.3 && state.width > 0 {
            assert!(state.muted);
            if window.is_some() {
                assert!(state.decoder.starts_with("d3d11va"));
                println!(
                    "decoder={} renderer={} dropped={} decoder_dropped={}",
                    state.decoder, state.renderer, state.dropped, state.decoder_dropped
                );
            }
            let ready = first_frame.unwrap();
            println!(
                "position_300ms_after_open_ms={} seek_to_60_3_ms={}",
                ready.as_millis(),
                start.elapsed().saturating_sub(ready).as_millis()
            );
            println!(
                "views={} items={} seasons={} episodes={} stream=206 video={}x{} codec={} tracks={} seek=ok",
                views.len(),
                items.len(),
                seasons.len(),
                episodes.len(),
                state.width,
                state.height,
                state.codec,
                state.tracks.len()
            );
            player.control(Control::Stop).unwrap();
            return;
        }
    }
    panic!("Timed out waiting for playback or seek");
}
