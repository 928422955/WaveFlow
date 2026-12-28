use crate::{
    Result,
    sources::{Kind, Source, Target, client, document, identifier, json_body},
};
use serde_json::{Value, json};

/// 只核对兼容接口是否提供 HLS 转码地址，不启动转码或把地址传到页面。
pub async fn compatible_quality(source: &Source, secret: &str, key: &str) -> Result<bool> {
    if source.kind != Kind::Fn || secret.is_empty() {
        return Err("invalid".into());
    }
    let id = identifier(key.strip_prefix("video:").ok_or("invalid")?)?;
    let request = client()?
        .post(format!("{}Items/{id}/PlaybackInfo", source.endpoint))
        .query(&[("UserId", &source.account)])
        .json(&json!({
            "UserId": source.account, "EnableDirectPlay": false, "EnableDirectStream": false,
            "EnableTranscoding": true, "AutoOpenLiveStream": false, "MaxStreamingBitrate": 3000000,
            "DeviceProfile": {"Name":"WaveFlow","MaxStreamingBitrate":3000000,
                "TranscodingProfiles":[{"Type":"Video","Context":"Streaming","Protocol":"hls",
                    "Container":"ts","VideoCodec":"h264","AudioCodec":"aac"}]}
        }));
    let data = document(source.media_request(request, secret)).await?;
    if data.starts_with(b"<") {
        return Err("htmlInsteadOfPlaybackInfo".into());
    }
    let body: Value = serde_json::from_slice(&data).map_err(|_| "invalidPlaybackInfo")?;
    let sources = body["MediaSources"]
        .as_array()
        .ok_or("missingMediaSources")?;
    Ok(sources.iter().any(|entry| {
        entry["TranscodingUrl"]
            .as_str()
            .is_some_and(|url| !url.is_empty())
    }))
}

/// 独立检查兼容协议的主清单，仅请求当前版本的描述，不跟随子清单或拉取分片。
pub async fn compatible_manifest(source: &Source, secret: &str, key: &str) -> Result<()> {
    if source.kind != Kind::Fn || secret.is_empty() {
        return Err("invalid".into());
    }
    let id = identifier(key.strip_prefix("video:").ok_or("invalid")?)?;
    let Target::Network(_, _, versions) = source.resolve(secret, key, None).await? else {
        return Err("missing".into());
    };
    let active = versions
        .iter()
        .find(|entry| entry.active)
        .ok_or("missing")?;
    let request = client()?
        .get(format!("{}Videos/{id}/master.m3u8", source.endpoint))
        .query(&[
            ("MediaSourceId", active.id.as_str()),
            ("DeviceId", source.id.as_str()),
            (
                "PlaySessionId",
                active.session.as_deref().ok_or("missingSession")?,
            ),
            ("VideoCodec", "h264"),
            ("VideoBitrate", "1500000"),
            ("MaxHeight", "480"),
            ("AudioCodec", "aac"),
            ("AudioBitrate", "128000"),
            ("MaxAudioChannels", "2"),
        ]);
    let data = document(source.media_request(request, secret)).await?;
    let text = std::str::from_utf8(&data)
        .map_err(|_| "invalidManifest")?
        .trim_start();
    if text.starts_with('<') {
        return Err("htmlInsteadOfManifest".into());
    }
    if !text.starts_with("#EXTM3U")
        || !text
            .lines()
            .any(|line| line.starts_with("#EXT-X-STREAM-INF:"))
    {
        return Err("invalidManifest".into());
    }
    Ok(())
}

/// 复用当前来源的影视会话，只向已配置的服务发送应用自己的授权。
pub(super) async fn native(
    source: &Source,
    secret: &str,
    path: &str,
    body: Value,
) -> Result<Value> {
    if source.kind != Kind::Fn || secret.is_empty() {
        return Err("invalid".into());
    }
    let request = client()?
        .post(format!("{}v/api/v1/{path}", source.endpoint))
        .header("Authorization", secret)
        .json(&body);
    match json_body(request).await {
        Err(error) if error == "auth" => Err("qualityAuthorization".into()),
        result => native_data(result?),
    }
}

/// 画质列表可以是数组；业务拒绝和空结果必须分开，避免误报无转码能力。
pub(super) fn native_data(mut reply: Value) -> Result<Value> {
    if reply["code"] == 5000 && reply["msg"] == "invalid sign" {
        return Err("qualityAuthorization".into());
    }
    if reply["code"] != 0 {
        return Err("qualityUnavailable".into());
    }
    if !reply["data"].is_object() && !reply["data"].is_array() {
        return Err("protocol".into());
    }
    Ok(reply["data"].take())
}
