use crate::{Desktop, Kind, Manager, Result, engine_path};
use std::{
    path::Path,
    sync::{Mutex, atomic::Ordering},
    time::Duration,
};
use tauri::ipc::{Channel, Response};
use tokio::sync::Semaphore;
use waveflow_core::{
    is_local_disk_path,
    player::Preview,
    relay::Relay,
    sources::{Target, media},
};

static CURRENT: Mutex<Option<String>> = Mutex::new(None);
static DECODER: Semaphore = Semaphore::const_new(1);

#[tauri::command]
pub(crate) fn stop_poster(ticket: String) {
    if let Ok(mut active) = CURRENT.lock()
        && active.as_ref() == Some(&ticket)
    {
        *active = None;
    }
}

#[tauri::command]
pub(crate) async fn poster_clip(
    app: tauri::AppHandle,
    id: String,
    key: String,
    ticket: String,
    frames: Channel<Response>,
    network: Option<bool>,
) -> Result<()> {
    let state = app.state::<Desktop>();
    let (source, secret) = state.catalog.get(&id)?;
    let eligible = match source.kind {
        Kind::Local => media(Path::new(&key)) && is_local_disk_path(Path::new(&source.endpoint)),
        Kind::Dav => network == Some(true) && media(Path::new(&key)),
        _ => network == Some(true) && source.kind.is_media_server() && key.starts_with("video:"),
    };
    if !eligible
        || !state
            .session
            .lock()
            .map_err(|_| "storage")?
            .media_key
            .is_empty()
    {
        return Err("invalid".into());
    }
    let generation = state.generation.load(Ordering::SeqCst);
    *CURRENT.lock().map_err(|_| "storage")? = Some(ticket.clone());
    let cancelled = async {
        loop {
            if state.generation.load(Ordering::SeqCst) != generation
                || !CURRENT
                    .lock()
                    .is_ok_and(|value| value.as_ref() == Some(&ticket))
            {
                break;
            }
            tokio::time::sleep(Duration::from_millis(80)).await;
        }
    };
    let run = async {
        let permit = DECODER.acquire().await.map_err(|_| "cancelled")?;
        let (file, relay) = match source.resolve(&secret, &key, None).await? {
            Target::File(path) if is_local_disk_path(Path::new(&path)) => (Some(path), None),
            Target::Network(request, ..) if network == Some(true) => {
                (None, Some(Relay::start(*request).await?))
            }
            _ => return Err("invalid".into()),
        };
        let lease = relay.as_ref().and_then(Relay::preview_stream);
        let path = file
            .or_else(|| lease.as_ref()?.path().to_str().map(str::to_owned))
            .ok_or("cancelled")?;
        let owner = app.clone();
        let ticket = ticket.clone();
        tauri::async_runtime::spawn_blocking(move || {
            let _permit = permit;
            let state = owner.state::<Desktop>();
            let current = || {
                state.generation.load(Ordering::SeqCst) == generation
                    && CURRENT
                        .lock()
                        .is_ok_and(|value| value.as_ref() == Some(&ticket))
            };
            if !current() {
                return Err("cancelled".into());
            }
            let mut reader = Preview::open(&engine_path()?, &path)?;
            if !current() {
                return Err("cancelled".into());
            }
            reader.start_clip()?;
            for _ in 0..50 {
                if !current() {
                    break;
                }
                let bytes = reader.capture()?;
                if !current() || frames.send(Response::new(bytes)).is_err() {
                    break;
                }
                std::thread::sleep(Duration::from_millis(95));
            }
            Ok(())
        })
        .await
        .map_err(|_| "storage")?
    };
    let outcome = tokio::select! {
        _=cancelled=>Err("cancelled".into()),
        result=tokio::time::timeout(Duration::from_secs(10),run)=>result.unwrap_or_else(|_|Err("cancelled".into())),
    };
    stop_poster(ticket);
    outcome
}
