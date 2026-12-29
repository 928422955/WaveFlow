use crate::{
    Result,
    sources::{Kind, Source, Target, choose_version, client, document, identifier, json_body},
};
use serde_json::{Value, json};

/// 仅保留默认播放版本的能力声明，地址、令牌和影片信息不离开协议层。
#[derive(Debug, PartialEq)]
pub struct PlaybackOffer {
    pub supports_transcoding: Option<bool>,
    pub has_transcoding_url: bool,
    pub declares_hls: bool,
}

/// 未声明转码能力与显式禁用分开处理，不把另一剪辑的转码地址算在当前文件上。
fn playback_offer(body: &Value) -> Result<PlaybackOffer> {
    let (selected, _) = choose_version(body, None)?;
    Ok(PlaybackOffer {
        supports_transcoding: selected["SupportsTranscoding"].as_bool(),
        has_transcoding_url: selected["TranscodingUrl"]
            .as_str()
            .is_some_and(|value| !value.trim().is_empty()),
        declares_hls: selected["TranscodingSubProtocol"]
            .as_str()
            .is_some_and(|value| value.eq_ignore_ascii_case("hls")),
    })
}

/// 沿用原画播放的 GET 请求检查兼容接口，不协商新任务，也不跟随返回地址。
pub async fn direct_offer(source: &Source, secret: &str, key: &str) -> Result<PlaybackOffer> {
    if source.kind != Kind::Fn || secret.is_empty() {
        return Err("invalid".into());
    }
    let id = key.strip_prefix("video:").ok_or("invalid")?;
    playback_offer(&source.playback_info(secret, id).await?)
}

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

/// 接口不兼容与账号权限分开报告，两者都不重试或改走其他入口。
pub(super) fn native_data(mut reply: Value) -> Result<Value> {
    if reply["code"] == 5000 && reply["msg"] == "invalid sign" {
        return Err("qualityIncompatible".into());
    }
    if reply["code"] != 0 {
        return Err("qualityUnavailable".into());
    }
    if !reply["data"].is_object() && !reply["data"].is_array() {
        return Err("protocol".into());
    }
    Ok(reply["data"].take())
}

#[cfg(test)]
mod tests {
    use super::*;

    /// 多版本默认选片与实际播放一致，能力字段缺失不能推断为不支持。
    #[test]
    fn direct_offer_uses_selected_file() {
        let mut info = json!({"MediaSources":[
            {"Id":"original","TranscodingUrl":" "},
            {"Id":"other","SupportsTranscoding":true,"TranscodingUrl":"/other.m3u8"}
        ]});
        let first = playback_offer(&info).unwrap();
        assert_eq!(first.supports_transcoding, None);
        assert!(!first.has_transcoding_url);
        info["MediaSources"][0]["SupportsTranscoding"] = json!(false);
        assert_eq!(
            playback_offer(&info).unwrap().supports_transcoding,
            Some(false)
        );
        assert!(playback_offer(&json!({"MediaSources":[]})).is_err());
    }

    /// 能力、协议和地址是独立证据，结果中不保留服务端返回的链接。
    #[test]
    fn direct_offer_separates_hls_from_url() {
        let info = json!({"MediaSources":[{"Id":"original","SupportsTranscoding":true,
            "TranscodingSubProtocol":"HLS","TranscodingUrl":"/movie.m3u8?test=hidden"}]});
        let offer = playback_offer(&info).unwrap();
        assert_eq!(offer.supports_transcoding, Some(true));
        assert!(offer.declares_hls && offer.has_transcoding_url);
        assert!(!format!("{offer:?}").contains("hidden"));
        let (_, versions) = choose_version(&info, None).unwrap();
        assert!(versions[0].hls.is_some());
        assert!(!format!("{versions:?}").contains("hidden"));
        assert!(!serde_json::to_string(&versions).unwrap().contains("hidden"));
    }

    /// 不能把禁用转码的版本、其他协议或单独的能力声明当成可用清单。
    #[test]
    fn explicit_hls_offer_only() {
        let info = json!({"MediaSources":[
            {"Id":"one","SupportsTranscoding":false,"TranscodingUrl":"/blocked.m3u8"},
            {"Id":"two","TranscodingSubProtocol":"dash","TranscodingUrl":"/video.m3u8"},
            {"Id":"three","SupportsTranscoding":true},
            {"Id":"four","TranscodingUrl":"/video.m3u8?quality=auto"}
        ]});
        let (_, versions) = choose_version(&info, Some("four")).unwrap();
        assert!(versions[..3].iter().all(|version| version.hls.is_none()));
        assert!(versions[3].active && versions[3].hls.is_some());
    }
}
