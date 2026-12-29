use crate::{
    Result,
    sources::{Kind, Source, Target, choose_version, client, document, identifier, json_body},
};
use md5::{Digest, Md5};
use regex::Regex;
use reqwest::{RequestBuilder, Url};
use serde_json::{Value, json};
use std::{
    collections::{HashMap, HashSet, VecDeque},
    sync::{Arc, LazyLock},
    time::{SystemTime, UNIX_EPOCH},
};
use tokio::sync::{Mutex, OnceCell};
use tokio::task::JoinSet;
use uuid::Uuid;

const MAX_BOOTSTRAP_FILES: usize = 24;
const BOOTSTRAP_CONCURRENCY: usize = 6;

static SCRIPT_REFERENCE: LazyLock<Regex> = LazyLock::new(|| {
    Regex::new(r#"(?:src|href)=["']([^"']+\.js)["']|from["`]([^"`]+\.js)["`]"#)
        .expect("script reference")
});
static SIGNATURE_INPUT: LazyLock<Regex> = LazyLock::new(|| {
    Regex::new(r"\[`([^`]+)`,\w+,\w+,\w+,\w+,\w+]\.join\(`_`\)").expect("signature input")
});
static KEY_VARIABLE: LazyLock<Regex> =
    LazyLock::new(|| Regex::new(r"apiKey:\s*(\w+)").expect("key variable"));
static KEY_BYTES: LazyLock<Regex> =
    LazyLock::new(|| Regex::new(r"new Uint8Array\(\[([\d,\s]+)]\)").expect("key bytes"));
static KEY_MASK: LazyLock<Regex> =
    LazyLock::new(|| Regex::new(r"\[\w+]=\w+\[\w+]\^(\d+)").expect("key mask"));
static VERSION_VARIABLE: LazyLock<Regex> =
    LazyLock::new(|| Regex::new(r#"(\w+)=`X-Trim-Client-Version`"#).expect("version variable"));
static PROTOCOLS: LazyLock<Mutex<HashMap<String, Arc<OnceCell<Arc<Protocol>>>>>> =
    LazyLock::new(|| Mutex::new(HashMap::new()));

/// 网页脚本声明的签名应用名、密钥与前端版本，只保留在原生请求边界内。
struct Protocol {
    application: String,
    key: String,
    version: Option<String>,
}

/// 计算小写十六进制摘要，签名协议固定使用 UTF-8 输入和 MD5。
fn md5_hex(value: &[u8]) -> String {
    const HEX: &[u8; 16] = b"0123456789abcdef";
    let mut output = String::with_capacity(32);
    for byte in Md5::digest(value) {
        output.push(HEX[usize::from(byte >> 4)] as char);
        output.push(HEX[usize::from(byte & 0x0f)] as char);
    }
    output
}

/// 从公开网页脚本提取签名参数，密钥按脚本中的单字节掩码还原。
fn parse_protocol(source: &str) -> Result<Protocol> {
    let application = SIGNATURE_INPUT
        .captures(source)
        .and_then(|captures| captures.get(1))
        .map(|value| value.as_str().to_owned())
        .ok_or("qualityIncompatible")?;
    let variable = KEY_VARIABLE
        .captures(source)
        .and_then(|captures| captures.get(1))
        .map(|value| value.as_str())
        .ok_or("qualityIncompatible")?;
    let key_pattern = Regex::new(&format!(
        r#"{}=\(\(\)=>\{{(.{{1,600}}?)\}}\)\(\)"#,
        regex::escape(variable)
    ))
    .map_err(|_| "qualityIncompatible")?;
    let key_source = key_pattern
        .captures(source)
        .and_then(|captures| captures.get(1))
        .map(|value| value.as_str())
        .ok_or("qualityIncompatible")?;
    let numbers = KEY_BYTES
        .captures(key_source)
        .and_then(|captures| captures.get(1))
        .map(|value| value.as_str())
        .ok_or("qualityIncompatible")?;
    let mask = KEY_MASK
        .captures(key_source)
        .and_then(|captures| captures.get(1))
        .and_then(|value| value.as_str().parse::<u8>().ok())
        .ok_or("qualityIncompatible")?;
    let mut decoded = Vec::new();
    for value in numbers.split(',') {
        let number = value
            .trim()
            .parse::<u8>()
            .map_err(|_| "qualityIncompatible")?;
        decoded.push(number ^ mask);
    }
    let key = String::from_utf8(decoded).map_err(|_| "qualityIncompatible")?;
    let version = VERSION_VARIABLE
        .captures(source)
        .and_then(|captures| captures.get(1))
        .and_then(|variable| {
            let pattern = Regex::new(&format!(
                r#"\[{}\]:`([^`]+)`"#,
                regex::escape(variable.as_str())
            ))
            .ok()?;
            pattern
                .captures(source)
                .and_then(|captures| captures.get(1))
                .map(|value| value.as_str().to_owned())
        });
    Ok(Protocol {
        application,
        key,
        version,
    })
}

/// 匿名读取服务端公开网页脚本，发现当前版本的接口签名参数。
async fn bootstrap(source: &Source) -> Result<Protocol> {
    let root = Url::parse(&format!("{}/v/", source.endpoint.trim_end_matches('/')))
        .map_err(|_| "invalid")?;
    let origin = Url::parse(&source.endpoint).map_err(|_| "invalid")?;
    let http = client()?;
    let mut pending = VecDeque::from([root]);
    let mut visited = HashSet::new();
    let mut tasks = JoinSet::new();
    let mut fetched = false;
    let mut network_failure = false;
    loop {
        while tasks.len() < BOOTSTRAP_CONCURRENCY && visited.len() < MAX_BOOTSTRAP_FILES {
            let Some(url) = pending.pop_front() else {
                break;
            };
            if !visited.insert(url.clone()) {
                continue;
            }
            let http = http.clone();
            tasks.spawn(async move {
                let data = document(http.get(url.clone())).await?;
                Ok::<(Url, Vec<u8>), String>((url, data))
            });
        }
        let Some(joined) = tasks.join_next().await else {
            break;
        };
        let Ok(result) = joined else {
            continue;
        };
        let (url, data) = match result {
            Ok(pair) => pair,
            Err(error) => {
                if error == "network" {
                    network_failure = true;
                }
                continue;
            }
        };
        fetched = true;
        let content = String::from_utf8_lossy(&data);
        if content.contains("authx") && content.contains("nonce=") {
            if let Ok(protocol) = parse_protocol(&content) {
                return Ok(protocol);
            }
        }
        for captures in SCRIPT_REFERENCE.captures_iter(&content) {
            let Some(reference) = captures
                .get(1)
                .or_else(|| captures.get(2))
                .map(|value| value.as_str())
            else {
                continue;
            };
            let Ok(script) = url.join(reference) else {
                continue;
            };
            if script.origin() != origin.origin()
                || !script.username().is_empty()
                || script.password().is_some()
                || script.fragment().is_some()
                || !script.path().ends_with(".js")
            {
                continue;
            }
            pending.push_back(script);
        }
    }
    if !fetched && network_failure {
        return Err("network".into());
    }
    Err("qualityIncompatible".into())
}

/// 原生接口只允许同源 /v/api/v1/ 下的相对路径，拒绝跨源和目录逃逸。
fn api_url(source: &Source, path: &str) -> Result<Url> {
    let root = Url::parse(&format!("{}/v/", source.endpoint.trim_end_matches('/')))
        .map_err(|_| "invalid")?;
    let api = root.join("api/v1/").map_err(|_| "invalid")?;
    let relative = path
        .strip_prefix("/v/api/v1/")
        .or_else(|| path.strip_prefix("api/v1/"))
        .unwrap_or(path);
    if relative.is_empty()
        || relative.starts_with('/')
        || relative.contains("://")
        || relative.contains('#')
    {
        return Err("invalid".into());
    }
    let url = api.join(relative).map_err(|_| "invalid")?;
    if url.origin() != api.origin()
        || !url.path().starts_with(api.path())
        || !url.username().is_empty()
        || url.password().is_some()
        || url.fragment().is_some()
        || url.query().is_some()
    {
        return Err("invalid".into());
    }
    Ok(url)
}

/// 同一来源会话只匿名加载一次签名参数；重新登录后按新令牌重新获取。
async fn protocol(source: &Source, secret: &str) -> Result<Arc<Protocol>> {
    let key = format!("{}\n{}", source.endpoint, md5_hex(secret.as_bytes()));
    let cell = {
        let mut protocols = PROTOCOLS.lock().await;
        protocols
            .entry(key)
            .or_insert_with(|| Arc::new(OnceCell::new()))
            .clone()
    };
    let protocol = cell
        .get_or_try_init(|| async { bootstrap(source).await.map(Arc::new) })
        .await?;
    Ok(protocol.clone())
}

/// 按公开网页规则生成 authx，签名内容必须与实际发送的请求体原文一致。
fn authx(protocol: &Protocol, path: &str, content: &str, nonce: &str, timestamp: &str) -> String {
    let body = md5_hex(content.as_bytes());
    let input = format!(
        "{}_{}_{}_{}_{}_{}",
        protocol.application, path, nonce, timestamp, body, protocol.key
    );
    format!(
        "nonce={nonce}&timestamp={timestamp}&sign={}",
        md5_hex(input.as_bytes())
    )
}

/// 为原生请求生成带随机数和时间戳的签名，内容必须与实际发送的请求体一致。
fn signed_auth(protocol: &Protocol, path: &str, content: &str) -> Result<String> {
    let nonce = nonce();
    let timestamp = SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map_err(|_| "invalid")?
        .as_millis()
        .to_string();
    Ok(authx(protocol, path, content, &nonce, &timestamp))
}

/// 生成新的六位随机数，避免服务端因重放拒绝重复签名。
fn nonce() -> String {
    let bytes = Uuid::new_v4().into_bytes();
    let value = u32::from_be_bytes([bytes[0], bytes[1], bytes[2], bytes[3]]);
    (100_000 + value % 900_000).to_string()
}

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
    let url = api_url(source, path)?;
    let protocol = protocol(source, secret).await?;
    let content = serde_json::to_string(&body).map_err(|_| "protocol")?;
    let auth = signed_auth(&protocol, url.path(), &content)?;
    let mut request = client()?
        .post(url)
        .header("Authorization", secret)
        .header("X-Trim-Client", "web")
        .header("authx", auth)
        .header("Content-Type", "application/json; charset=utf-8")
        .body(content);
    if let Some(version) = &protocol.version {
        request = request.header("X-Trim-Client-Version", version);
    }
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

/// 读取飞牛原生只读 GET 接口，签名绑定空请求体并只返回 data。
#[allow(dead_code)]
pub(super) async fn native_get(source: &Source, secret: &str, path: &str) -> Result<Value> {
    if source.kind != Kind::Fn || secret.is_empty() {
        return Err("invalid".into());
    }
    let url = api_url(source, path)?;
    let protocol = protocol(source, secret).await?;
    let auth = signed_auth(&protocol, url.path(), "")?;
    let mut request = client()?
        .get(url)
        .header("Authorization", secret)
        .header("X-Trim-Client", "web")
        .header("authx", auth);
    if let Some(version) = &protocol.version {
        request = request.header("X-Trim-Client-Version", version);
    }
    match json_body(request).await {
        Err(error) if error == "auth" => Err("qualityAuthorization".into()),
        result => native_data(result?),
    }
}

/// 从原生条目详情读取字标路径，页面只接收不透明版本号而不接触服务器路径。
pub(crate) async fn native_logo_path(
    source: &Source,
    secret: &str,
    guid: &str,
) -> Result<Option<String>> {
    let guid = identifier(guid)?;
    let data = native_get(source, secret, &format!("item/{guid}")).await?;
    Ok(data["logos"]
        .as_str()
        .and_then(artwork_path)
        .map(str::to_owned))
}

/// 字标路径只允许同源安全相对路径，拒绝目录穿越、查询串和控制字符。
#[allow(dead_code)]
fn artwork_path(value: &str) -> Option<&str> {
    if value.len() < 2
        || value.len() > 512
        || !value.starts_with('/')
        || value.starts_with("//")
        || value.contains(['?', '#', '\\'])
        || value.chars().any(char::is_control)
    {
        return None;
    }
    let mut segments = 0;
    for segment in value.split('/').skip(1) {
        if segment.is_empty()
            || segment == "."
            || segment == ".."
            || !segment
                .bytes()
                .all(|byte| byte.is_ascii_alphanumeric() || matches!(byte, b'-' | b'_' | b'.'))
        {
            return None;
        }
        segments += 1;
    }
    (segments > 0).then_some(value)
}

/// 由字标路径生成不透明版本号，使客户端能失效旧图但不暴露服务器路径。
pub(crate) fn artwork_tag(path: &str) -> String {
    md5_hex(path.as_bytes()).chars().take(16).collect()
}

/// 只构造当前飞牛来源的同源字标缩略图请求，不把路径和会话交给界面。
pub(crate) fn native_image_request(
    source: &Source,
    secret: &str,
    path: &str,
) -> Result<RequestBuilder> {
    if source.kind != Kind::Fn || secret.is_empty() {
        return Err("invalid".into());
    }
    let path = artwork_path(path).ok_or("invalid")?;
    let mut url = api_url(source, &format!("sys/img{path}"))?;
    url.query_pairs_mut().append_pair("w", "960");
    Ok(client()?
        .get(url)
        .header("Authorization", secret)
        .header("X-Trim-Client", "web"))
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
    #[cfg(feature = "desktop")]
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
    #[cfg(feature = "desktop")]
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

    /// 网页脚本中的签名参数与掩码密钥完整还原，版本头缺失时不强求。
    #[test]
    fn parses_web_signature() {
        let fixture = r#"
            var demo=(()=>{let e=new Uint8Array([103,104,121,117,116,115,100,44,106,100,120]),t=new Uint8Array(11);for(let n=0;n<11;n++)t[n]=e[n]^1;return new TextDecoder(`utf-8`).decode(t)})();
            var versionHeader=`X-Trim-Client-Version`,headers={[versionHeader]:`42`};
            var sign=(r,s,c,o,t)=>{let l=[`fixture-app`,r,s,c,o,t].join(`_`);return `nonce=signature`;};
            client({apiKey:demo,header:`authx`});
        "#;
        let protocol = parse_protocol(fixture).unwrap();
        assert_eq!(protocol.application, "fixture-app");
        assert_eq!(protocol.key, "fixture-key");
        assert_eq!(protocol.version.as_deref(), Some("42"));
        let bare = fixture.replace(
            "var versionHeader=`X-Trim-Client-Version`,headers={[versionHeader]:`42`};",
            "",
        );
        assert_eq!(parse_protocol(&bare).unwrap().version, None);
        assert!(parse_protocol("client({apiKey:demo,header:`authx`});").is_err());
        assert!(parse_protocol("nothing").is_err());
    }

    /// 签名绑定路径、随机数、时间戳和请求体原文，换请求体即得到不同签名。
    #[test]
    fn signs_native_request() {
        let protocol = Protocol {
            application: "fixture-app".into(),
            key: "fixture-key".into(),
            version: None,
        };
        let body = r#"{"media_guid":"film"}"#;
        let auth = authx(
            &protocol,
            "/v/api/v1/stream",
            body,
            "123456",
            "1700000000000",
        );
        assert_eq!(
            auth,
            "nonce=123456&timestamp=1700000000000&sign=c13644994f0a3fd6399b022cfd5bcebd"
        );
        assert_ne!(
            auth,
            authx(
                &protocol,
                "/v/api/v1/stream",
                "{}",
                "123456",
                "1700000000000"
            )
        );
    }

    /// 只允许来源根路径下的原生接口，跨源、查询串和目录逃逸均在请求前拒绝。
    #[test]
    fn native_api_scope() {
        let source = Source {
            id: "source".into(),
            name: "Test".into(),
            kind: Kind::Fn,
            endpoint: "https://nas.invalid/media/".into(),
            account: "demo".into(),
            secured: true,
        };
        assert_eq!(
            api_url(&source, "stream").unwrap().as_str(),
            "https://nas.invalid/media/v/api/v1/stream"
        );
        assert_eq!(
            api_url(&source, "/v/api/v1/play/play").unwrap().as_str(),
            "https://nas.invalid/media/v/api/v1/play/play"
        );
        for path in [
            "../user/info",
            "//other.invalid/v/api/v1/stream",
            "stream?token=1",
            "",
        ] {
            assert!(api_url(&source, path).is_err());
        }
    }

    /// 原生字标只能落在当前来源的图片接口，非法路径和跨源地址都必须拒绝。
    #[test]
    fn native_artwork_request_stays_in_scope() {
        let source = Source {
            id: "source".into(),
            name: "Test".into(),
            kind: Kind::Fn,
            endpoint: "https://nas.invalid/media/".into(),
            account: "demo".into(),
            secured: true,
        };
        let request = native_image_request(&source, "fixture", "/ba/01/logo.webp")
            .unwrap()
            .build()
            .unwrap();
        assert_eq!(
            request.url().as_str(),
            "https://nas.invalid/media/v/api/v1/sys/img/ba/01/logo.webp?w=960"
        );
        assert_eq!(
            request.headers()["Authorization"].to_str().unwrap(),
            "fixture"
        );
        assert_eq!(request.headers()["X-Trim-Client"].to_str().unwrap(), "web");
        assert_eq!(artwork_tag("/ba/01/logo.webp").len(), 16);
        for path in [
            "",
            "/",
            "ba/01/logo.webp",
            "//other.invalid/logo.webp",
            "/../private/logo.webp",
            "/ba/../logo.webp",
            "/ba/logo.webp?token=1",
            "/ba/logo.webp#fragment",
            "/ba/logo\\path.webp",
            "/ba/logo%2fpath.webp",
        ] {
            assert!(native_image_request(&source, "fixture", path).is_err());
        }
    }
}
