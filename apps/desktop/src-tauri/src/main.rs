#![cfg_attr(not(debug_assertions), windows_subsystem = "windows")]

mod artwork_cmds;
mod buffering;
mod desktop_shell;
#[cfg(test)]
mod desktop_shell_tests;
mod directory;
mod directory_cmds;
mod display;
#[cfg(all(test, windows))]
mod fn_progress_test;
mod lifecycle;
mod network_clock;
mod pgs;
mod picture_in_picture;
mod play_cmds;
mod poster;
mod preview;
mod progress;
mod session_cmds;
#[cfg(test)]
mod shader_tests;
mod shaders;
mod sources_cmds;
mod state;
mod subtitle_alignment;
mod subtitle_calibration;
mod subtitle_choice;
mod subtitle_cmds;
mod subtitle_search;
mod surface;
mod transport;
mod updates;

use lifecycle::local_logger;
use sources_cmds::{launch_files, season_batch};
#[cfg(debug_assertions)]
use state::IpcMetrics;
use state::{Bounds, Desktop, NextMedia, Session, SurfaceMargins};
use surface::{create_surface, engine_path, fit_main_surface};

use flexi_logger::{Cleanup, Criterion, ErrorChannel, FileSpec, Logger, LoggerHandle, Naming};
use serde::Deserialize;
use std::collections::{HashMap, HashSet};
use std::hash::{DefaultHasher, Hash, Hasher};
use std::io::{Read, Seek, SeekFrom};
use std::sync::Arc;
use std::time::{Duration, Instant};
use std::{
    path::{Path, PathBuf},
    sync::{
        Mutex,
        atomic::{AtomicU64, Ordering},
    },
};
use subtitle_search::PublicSearch;
use tauri::{Manager, State};
use tauri_plugin_dialog::DialogExt;
use tokio::sync::oneshot;
use waveflow_core::history::SavedTitle;
use waveflow_core::library::{Indexed, Listing, read_art};
use waveflow_core::subtitles::{
    Candidate, Cue, LocalSubtitle, PublicProvider, PublicSubtitle, RemoteSubtitle, SubtitleFile,
    search_folder, search_public, transcript,
};
use waveflow_core::{
    Result,
    catalog::Catalog,
    disc,
    fnos::playback::{self as fn_quality, Output, Quality, Transcode},
    player::{Chapter, Control, Player, Presentation, Snapshot, SnapshotReply, Startup},
    relay::{Opening, Relay},
    search::{DirectoryPage, DirectoryQuery, Hit},
    segments::Segment,
    sources::{Feature, Input, Item, Kind, Sidecar, Source, Target, Version, media},
};
use windows_sys::Win32::{
    Foundation::HWND,
    Foundation::{POINT, RECT},
    UI::WindowsAndMessaging::{
        CWP_SKIPINVISIBLE, ChildWindowFromPointEx, GetClientRect, GetParent, GetTopWindow,
        GetWindowRect, IsWindowVisible,
    },
    UI::WindowsAndMessaging::{
        CreateWindowExW, HWND_BOTTOM, SW_HIDE, SWP_NOACTIVATE, SWP_SHOWWINDOW, SetWindowPos,
        ShowWindow, WS_CHILD, WS_CLIPCHILDREN,
    },
};

/// 注册唯一桌面窗口与核心服务，测试模式仅在调试构建生效。
fn main() {
    let context = tauri::generate_context!();
    #[cfg(debug_assertions)]
    let (context, single_instance) = desktop_shell::test_context(context);
    #[cfg(not(debug_assertions))]
    let single_instance = true;
    let mut builder = tauri::Builder::default()
        .manage(desktop_shell::LaunchQueue(Mutex::new(launch_files())))
        .on_menu_event(desktop_shell::tray_action);
    if single_instance {
        builder = builder.plugin(tauri_plugin_single_instance::init(desktop_shell::forward));
    }
    builder
        .plugin(tauri_plugin_dialog::init())
        .plugin(tauri_plugin_updater::Builder::new().build())
        .manage(updates::Pending::default())
        .on_page_load(|webview, payload| {
            if webview.label() == "main"
                && matches!(payload.event(), tauri::webview::PageLoadEvent::Started)
                && let Some(state) = webview.try_state::<Desktop>()
            {
                state.surface_revision.fetch_add(1, Ordering::SeqCst);
                picture_in_picture::reset(webview, &state);
                display::clear(webview);
                state.cancel_shelf();
                state.advance_scan();
                state.scraping.fetch_add(1, Ordering::SeqCst);
                season_batch(state.clone(), None);
                state.generation.fetch_add(1, Ordering::SeqCst);
                if let Ok(mut layout) = state.surface_layout.lock() {
                    *layout = None;
                }
                unsafe { ShowWindow(state.surface as HWND, SW_HIDE) };
                if let Ok(mut session) = state.session.lock() {
                    let old = std::mem::take(&mut *session);
                    drop(session);
                    tauri::async_runtime::spawn_blocking(move || drop(old));
                }
                if webview
                    .state::<desktop_shell::LaunchQueue>()
                    .0
                    .lock()
                    .is_ok_and(|files| !files.is_empty())
                {
                    let handle = webview.app_handle().clone();
                    tauri::async_runtime::spawn(async move {
                        let _ = handle.state::<Desktop>().ensure_player(None).await;
                    });
                }
            }
        })
        .on_window_event(|window, event| {
            if window.label() == "pip" {
                picture_in_picture::handle_event(window, event);
                return;
            }
            if let Some(shell) = window.try_state::<desktop_shell::Shell>() {
                if matches!(
                    event,
                    tauri::WindowEvent::Moved(_) | tauri::WindowEvent::Resized(_)
                ) {
                    shell.sample(window);
                }
                if let tauri::WindowEvent::CloseRequested { api, .. } = event {
                    shell.sample(window);
                    shell.save();
                    if shell.hide(window) {
                        api.prevent_close();
                        return;
                    }
                }
            }
            if matches!(
                event,
                tauri::WindowEvent::Resized(_) | tauri::WindowEvent::ScaleFactorChanged { .. }
            ) && let Some(state) = window.try_state::<Desktop>()
            {
                fit_main_surface(window, &state);
            }
            if matches!(
                event,
                tauri::WindowEvent::Focused(false)
                    | tauri::WindowEvent::CloseRequested { .. }
                    | tauri::WindowEvent::Destroyed
            ) {
                display::clear(window);
            }
            if matches!(event, tauri::WindowEvent::Destroyed)
                && let Some(pip) = window.get_webview_window("pip")
            {
                let _ = pip.destroy();
            }
            if matches!(event, tauri::WindowEvent::CloseRequested { .. })
                && let Some(state) = window.try_state::<Desktop>()
            {
                state.surface_revision.fetch_add(1, Ordering::SeqCst);
                state.cancel_shelf();
                state.advance_scan();
                season_batch(state.clone(), None);
                state.generation.fetch_add(1, Ordering::SeqCst);
                if let Ok(mut session) = state.session.lock() {
                    let _ = session.stop();
                    *session = Session::default();
                }
                state.reports.flush();
                if cfg!(debug_assertions)
                    && std::env::var_os("WAVEFLOW_E2E").is_some()
                    && !(directory::test_session().is_some()
                        && std::env::temp_dir().join("keep-catalog").is_file())
                {
                    if let Ok(entries) = state.catalog.list() {
                        for entry in entries {
                            let _ = state.catalog.remove(&entry.id);
                        }
                    }
                    let _ = state.catalog.configure_assrt("");
                }
            }
        })
        .setup(|app| {
            let window = app
                .get_webview_window("main")
                .ok_or("main window missing")?;
            let surface = create_surface(window.hwnd()?.0)?;
            app.get_webview("main")
                .ok_or("main webview missing")?
                .set_background_color(Some(tauri::window::Color(0, 0, 0, 0)))?;
            let mut dir = app.path().app_data_dir()?;
            let mut cache = app.path().app_cache_dir().ok();
            let mut service = "WaveFlow".to_owned();
            if cfg!(debug_assertions) && std::env::var_os("WAVEFLOW_E2E").is_some() {
                service = directory::test_session()
                    .unwrap_or_else(|| format!("WaveFlow-test-{}", std::process::id()));
                dir = std::env::temp_dir().join(&service);
                cache = Some(
                    std::env::var_os("WAVEFLOW_TEST_CACHE")
                        .map(PathBuf::from)
                        .unwrap_or_else(|| dir.clone()),
                );
            }
            if let Some(logger) = local_logger(&dir) {
                app.manage(logger);
            }
            let shaders = Arc::new(Mutex::new(shaders::Library::open(dir.join("shaders"))));
            let shell = desktop_shell::Shell::new(dir.clone());
            let _ = shell.restore(&window);
            app.manage(shell);
            let timelines = subtitle_calibration::memory::Store::open(dir.join("timelines.json"));
            let catalog = Arc::new(Catalog::open(dir, service)?);
            app.manage(Desktop {
                timelines: Mutex::new(timelines),
                shaders,
                shader_cache: cache.map(|root| root.join("mpv-shaders")),
                engine_init: tokio::sync::Mutex::new(()),
                surface_revision: AtomicU64::new(0),
                cinema: Mutex::default(),
                reports: progress::Queue::new(Arc::clone(&catalog)),
                catalog,
                directory_updates: Arc::default(),
                directory_requests: directory::Pending::default(),
                shelf_query: Mutex::default(),
                season_batch: tokio::sync::watch::channel(0).0,
                season_requests: Mutex::default(),
                surface,
                generation: AtomicU64::new(0),
                alignment: tokio::sync::Mutex::new(()),
                scraping: AtomicU64::new(0),
                scanning: tokio::sync::watch::channel(0).0,
                openings: Arc::new(AtomicU64::new(0)),
                controls: tokio::sync::Mutex::new(()),
                session: Mutex::new(Session::default()),
                logos: Mutex::default(),
                surface_layout: Mutex::new(None),
                #[cfg(debug_assertions)]
                ipc: IpcMetrics::default(),
            });
            Ok(())
        })
        .invoke_handler(tauri::generate_handler![
            display::cinema,
            lifecycle::background_failure,
            desktop_shell::desktop_tray,
            desktop_shell::desktop_location,
            desktop_shell::desktop_defaults,
            updates::check_update,
            updates::install_update,
            updates::restore_update,
            play_cmds::prepare_player,
            transport::system_media,
            sources_cmds::startup_files,
            sources_cmds::disc_entry,
            sources_cmds::personal_shelf,
            sources_cmds::clear_history,
            sources_cmds::save_title,
            sources_cmds::save_favorites,
            sources_cmds::mark_watched,
            sources_cmds::discover_media_servers,
            sources_cmds::position,
            directory_cmds::item_details,
            directory_cmds::cancel_detail,
            directory_cmds::shelf_progress,
            sources_cmds::person_titles,
            sources_cmds::biography,
            sources_cmds::season_batch,
            directory_cmds::series_depth,
            directory_cmds::saved_progress,
            artwork_cmds::metadata_status,
            artwork_cmds::correct_title,
            artwork_cmds::metadata_cancel,
            artwork_cmds::metadata_configure,
            artwork_cmds::metadata_refresh,
            play_cmds::source_subtitles,
            play_cmds::media_segments,
            play_cmds::analyze_openings,
            play_cmds::source_subtitle_apply,
            artwork_cmds::artwork,
            artwork_cmds::title_logo,
            artwork_cmds::custom_art_keys,
            artwork_cmds::change_art,
            artwork_cmds::custom_art,
            artwork_cmds::indexed,
            artwork_cmds::cache_bytes,
            artwork_cmds::scan,
            artwork_cmds::scan_cancel,
            artwork_cmds::scan_dav,
            subtitle_cmds::local_subtitles,
            subtitle_cmds::subtitle_available,
            subtitle_cmds::public_subtitles,
            subtitle_search::checked_subtitles,
            subtitle_search::cancel_subtitle_search,
            subtitle_cmds::cancel_auto_subtitle,
            subtitle_cmds::original_title,
            subtitle_cmds::remote_subtitles,
            subtitle_cmds::subtitle_configure,
            subtitle_cmds::subtitle_search,
            subtitle_cmds::subtitle_files,
            subtitle_cmds::subtitle_apply,
            subtitle_cmds::subtitle_dialogue,
            subtitle_alignment::alignment_available,
            subtitle_alignment::subtitle_alignment,
            subtitle_calibration::subtitle_calibrate,
            subtitle_calibration::memory::subtitle_timeline,
            subtitle_calibration::memory::timeline_saved,
            subtitle_cmds::subtitle_preview,
            subtitle_cmds::subtitle_review_key,
            sources_cmds::sources,
            sources_cmds::add_source,
            sources_cmds::reconnect,
            sources_cmds::remove_source,
            directory_cmds::browse,
            directory_cmds::directory_snapshot,
            directory_cmds::browse_first,
            directory_cmds::inspect_season_folder,
            directory_cmds::directory_page,
            directory_cmds::search_titles,
            directory_cmds::library_picks,
            directory_cmds::movie_library,
            play_cmds::play,
            shaders::shader_library,
            shaders::live_picture,
            play_cmds::quality_choices,
            play_cmds::prepare_quality,
            play_cmds::prefetch_next,
            play_cmds::prime_next,
            session_cmds::retire_progress,
            session_cmds::capture_frame,
            session_cmds::control,
            session_cmds::attach,
            preview::preview_frame,
            poster::poster_clip,
            poster::stop_poster,
            session_cmds::audio_devices,
            session_cmds::audio_sidecar,
            session_cmds::chapters,
            session_cmds::disc_playlists,
            session_cmds::snapshot,
            surface::surface,
            picture_in_picture::picture_in_picture,
            surface::surface_visible,
            surface::surface_rect,
            state::ipc_metrics
        ])
        .build(context)
        .expect("WaveFlow startup failed")
        .run(|app, event| {
            if matches!(event, tauri::RunEvent::Exit) {
                if let Some(shell) = app.try_state::<desktop_shell::Shell>() {
                    shell.save();
                }
                if let Some(state) = app.try_state::<Desktop>() {
                    if let Ok(mut session) = state.session.try_lock() {
                        let _ = session.stop();
                    }
                    state.reports.flush();
                }
            }
        });
}
