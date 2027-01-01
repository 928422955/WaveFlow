use crate::*;

#[derive(Debug, Deserialize)]
#[serde(rename_all = "camelCase")]
pub(crate) enum BackgroundTask {
    Metadata,
    Scan,
    Subtitles,
}

/// 前端仅上报失败任务类型，禁止用户路径、片名和服务器响应进入日志。
#[tauri::command]
pub(crate) fn background_failure(reason: BackgroundTask) {
    log::warn!(target: "waveflow::background", "background_failed {reason:?}");
}

/// 仅记录指定模块异常，限制本机日志容量；日志目录不可用时仍正常启动。
pub(crate) fn local_logger(dir: &Path) -> Option<LoggerHandle> {
    let file = FileSpec::default()
        .directory(dir.join("logs"))
        .basename("waveflow");
    let filter = "off,waveflow::progress=warn,waveflow::background=warn,waveflow::quality=warn,waveflow::updates=warn";
    Logger::try_with_str(filter)
        .ok()?
        .log_to_file(file)
        .append()
        .rotate(
            Criterion::Size(512 * 1024),
            Naming::Numbers,
            Cleanup::KeepLogFiles(2),
        )
        .format(|writer, now, record| {
            write!(
                writer,
                "{} {} {}",
                now.format("%Y-%m-%d %H:%M:%S"),
                record.level(),
                record.args()
            )
        })
        .error_channel(ErrorChannel::DevNull)
        .start()
        .ok()
}
