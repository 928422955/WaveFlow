//! 直接编译共用来源协议，不把桌面播放器、密钥环和数据库链接进 Android。
#![allow(dead_code)]

include!("../../../../crates/waveflow-core/src/sources.rs");

/// 恢复前核对来源类型、地址、设备和账号，禁止用保存的会话连接其他服务器。
pub(super) fn validate_session(source: &Source, provider: &str, address: &str) -> Result<()> {
    let expected = match source.kind {
        Kind::Fn => "fn",
        Kind::Emby => "emby",
        Kind::Jellyfin => "jellyfin",
        _ => return Err("invalid".into()),
    };
    if provider != expected
        || !source.secured
        || source.endpoint != endpoint(address, true)?.as_str()
        || Uuid::parse_str(&source.id).is_err()
    {
        return Err("invalid".into());
    }
    identifier(&source.account)?;
    Ok(())
}

/// 只返回共享协议已解析的字幕地址，调用方仍需核对同源。
pub(super) fn subtitle_urls(track: &Sidecar) -> &[Url] {
    &track.urls
}

/// 用同一次元数据请求同时读取版本、进度和可选长度，不额外探测视频。
pub(super) fn originals(
    body: &Value,
) -> Result<(Option<RemoteProgress>, Vec<(Version, Option<i64>)>)> {
    let (_, versions) = choose_version(body, None)?;
    let items = body["MediaSources"].as_array().ok_or("protocol")?;
    let files = versions
        .into_iter()
        .map(|version| {
            let size = items
                .iter()
                .find(|item| item["Id"] == version.id)
                .and_then(|item| item["Size"].as_i64())
                .filter(|size| *size > 0);
            (version, size)
        })
        .collect();
    Ok((Feature::from_item(body).remote, files))
}
