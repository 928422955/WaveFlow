use crate::{Desktop, Manager, Ordering, PathBuf, Result, State, transcript};
use waveflow_core::{is_local_disk_path, relay::Sample, subtitles::alignment};

#[derive(PartialEq)]
enum Media {
    File(PathBuf),
    Stream(Sample, u64),
}

#[derive(PartialEq)]
struct Input {
    video: Media,
    subtitle: PathBuf,
    stream: u32,
    duration: f64,
    audio_delay: f64,
    sub_delay: f64,
}

fn context(state: &Desktop, generation: u64, track: i32) -> Option<Input> {
    let session = state.session.lock().ok()?;
    if state.generation.load(Ordering::SeqCst) != generation
        || session.calibrations.contains_key(&track)
    {
        return None;
    }
    let player = session.player.as_ref()?;
    let video = match &session.local_file {
        Some(path) if is_local_disk_path(path) => Media::File(path.clone()),
        None if !session.buffer.as_ref()?.conserve() => Media::Stream(
            session.relay.as_ref()?.sample(),
            player.sampling_position()?,
        ),
        _ => return None,
    };
    let subtitle = session.dialogue_path(track).ok()?;
    if !is_local_disk_path(&subtitle) {
        return None;
    }
    let (stream, duration, audio_delay, sub_delay) =
        session.player.as_ref()?.dialogue_clock(track)?;
    Some(Input {
        video,
        subtitle,
        stream,
        duration,
        audio_delay,
        sub_delay,
    })
}

#[tauri::command]
pub(crate) async fn alignment_available(
    state: State<'_, Desktop>,
    generation: u64,
    track: i32,
) -> Result<bool> {
    if context(&state, generation, track).is_none() {
        return Ok(false);
    }
    tauri::async_runtime::spawn_blocking(alignment::available)
        .await
        .map_err(|_| "storage".into())
}

#[tauri::command]
pub(crate) async fn subtitle_alignment(
    app: tauri::AppHandle,
    state: State<'_, Desktop>,
    generation: u64,
    track: i32,
    language: String,
) -> Result<Option<f64>> {
    let _job = state.alignment.try_lock().map_err(|_| "cancelled")?;
    let input = context(&state, generation, track).ok_or("cancelled")?;
    tauri::async_runtime::spawn_blocking(move || {
        let state = app.state::<Desktop>();
        let cues = transcript(&input.subtitle, &language)?;
        let current = || state.generation.load(Ordering::SeqCst) == generation;
        let offset = match &input.video {
            Media::File(path) => {
                alignment::suggest(path, input.stream, &cues, input.duration, current)
            }
            Media::Stream(sample, position) => {
                alignment::suggest_network(sample, input.stream, &cues, input.duration, || {
                    current()
                        && state.session.lock().ok().is_some_and(|session| {
                            session
                                .buffer
                                .as_ref()
                                .is_some_and(|buffer| !buffer.conserve())
                                && session
                                    .player
                                    .as_ref()
                                    .and_then(|player| player.sampling_position())
                                    == Some(*position)
                        })
                })
            }
        };
        if context(&state, generation, track).as_ref() != Some(&input) {
            return Err("cancelled".into());
        }
        Ok(offset.map(|value| ((value + input.audio_delay) * 10.).round() / 10.))
    })
    .await
    .map_err(|_| "storage")?
}
