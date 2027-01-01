use super::*;

pub(super) fn write_handle(handle: Handle, setter: Setter, key: &str, value: &str) -> Result<()> {
    let key = argument(key)?;
    let value = argument(value)?;
    checked(unsafe { setter(handle, key.as_ptr(), value.as_ptr()) })
}

pub(super) fn read_handle(api: &Api, handle: Handle, key: &str) -> String {
    let Ok(key) = argument(key) else {
        return String::new();
    };
    unsafe {
        let data = (api.get)(handle, key.as_ptr());
        if data.is_null() {
            return String::new();
        }
        let value = CStr::from_ptr(data).to_string_lossy().into_owned();
        (api.free)(data.cast());
        value
    }
}

pub(super) fn run_handle(api: &Api, handle: Handle, args: &[&str]) -> Result<()> {
    let args = args
        .iter()
        .map(|value| argument(value))
        .collect::<Result<Vec<_>>>()?;
    let mut pointers = args.iter().map(|value| value.as_ptr()).collect::<Vec<_>>();
    pointers.push(ptr::null());
    checked(unsafe { (api.command)(handle, pointers.as_ptr()) })
}

fn configure_handle(
    api: &Api,
    handle: Handle,
    window: Option<usize>,
    cache: Option<&Path>,
    profile: Option<output_profile::OutputProfile>,
) -> Result<()> {
    checked(unsafe { (api.request_log_messages)(handle, c"error".as_ptr()) })?;
    for (key, value) in [
        ("config", "no"),
        ("terminal", "no"),
        ("load-scripts", "no"),
        ("ytdl", "no"),
        ("osc", "no"),
        ("input-default-bindings", "no"),
        ("input-vo-keyboard", "no"),
        ("input-cursor", "yes"),
        ("volume-max", "100"),
        ("keep-open", "yes"),
        ("idle", "yes"),
        ("sub-auto", "fuzzy"),
        ("slang", "zh-Hans,zh,chi,zho,eng"),
        ("video-sync", "audio"),
        ("hr-seek-demuxer-offset", "0.15"),
        ("demuxer-mkv-subtitle-preroll-secs", "5"),
        ("demuxer-mkv-subtitle-preroll", "yes"),
        ("network-timeout", "12"),
        ("demuxer-readahead-secs", "10"),
        ("demuxer-max-bytes", "96MiB"),
        ("volume", "65"),
        ("access-references", "no"),
    ] {
        write_handle(handle, api.option, key, value)?;
    }
    if let Some(hwnd) = window {
        let profile = profile.ok_or("engineInit")?;
        write_handle(handle, api.option, "force-window", "immediate")?;
        for (key, value) in profile.required() {
            write_handle(handle, api.option, key, value)?;
        }
        for (key, value) in profile.optional() {
            let _ = write_handle(handle, api.option, key, value);
        }
        if profile.supports_shader_cache()
            && let Some(directory) = cache.and_then(shader_directory)
        {
            let _ = write_handle(handle, api.option, "gpu-shader-cache-dir", directory);
        }
        write_handle(handle, api.option, "hwdec", "auto-safe")?;
        write_handle(handle, api.option, "hwdec-software-fallback", "3")?;
        write_handle(handle, api.option, "wid", &hwnd.to_string())?;
    } else {
        write_handle(handle, api.option, "vo", "null")?;
        write_handle(handle, api.option, "ao", "null")?;
    }
    checked(unsafe { (api.initialize)(handle) })?;
    checked(unsafe { (api.observe)(handle, 1, c"track-list".as_ptr(), 0) })?;
    if window.is_some() {
        for key in [
            c"video-target-params/gamma",
            c"video-target-params/primaries",
            c"video-params/gamma",
            c"video-params/primaries",
        ] {
            checked(unsafe { (api.observe)(handle, 3, key.as_ptr(), 1) })?;
        }
        checked(unsafe { (api.observe)(handle, 2, c"audio-device-list".as_ptr(), 0) })?;
        run_handle(
            api,
            handle,
            &[
                "define-section",
                "waveflow",
                "MBTN_LEFT_DBL script-message wf-fullscreen\nWHEEL_UP add volume 5\nWHEEL_DOWN add volume -5",
                "force",
            ],
        )?;
        run_handle(api, handle, &["enable-section", "waveflow"])?;
    }
    Ok(())
}

pub(super) fn create_handle(
    api: &Api,
    window: Option<usize>,
    cache: Option<&Path>,
    profile: Option<output_profile::OutputProfile>,
) -> Result<usize> {
    let handle = unsafe { (api.create)() } as usize;
    if handle == 0 {
        return Err("engineInit".into());
    }
    match configure_handle(api, handle as Handle, window, cache, profile) {
        Ok(()) => Ok(handle),
        Err(error) => {
            unsafe { (api.destroy)(handle as Handle) };
            Err(error)
        }
    }
}
