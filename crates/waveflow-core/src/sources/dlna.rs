use super::{
    Feature, Item, Result, Sidecar, Source, Target, checked_artwork, client, document, endpoint,
    media, subtitle_format,
};
use quick_xml::{de::from_reader, escape::escape};
use reqwest::Url;
use serde::Deserialize;
use std::{
    collections::{HashMap, HashSet, VecDeque},
    hash::{DefaultHasher, Hash, Hasher},
    path::Path,
    sync::{LazyLock, Mutex},
};

const SERVICE: &str = "urn:schemas-upnp-org:service:ContentDirectory:";
const PAGE: usize = 200;
const MAX_ENTRIES: usize = 50_000;
const MAX_DIRECTORY_BYTES: usize = 64 * 1024 * 1024;
static COVERS: LazyLock<Mutex<VecDeque<DirectoryArt>>> = LazyLock::new(Mutex::default);

struct DirectoryArt {
    owner: String,
    parent: String,
    links: HashMap<String, Url>,
}

impl DirectoryArt {
    /// 只保留最近目录首屏附近的地址；分页完整后再替换，不能清空其他来源的缓存。
    fn publish(self) -> Result<()> {
        let mut covers = COVERS.lock().map_err(|_| "storage")?;
        covers.retain(|entry| entry.owner != self.owner || entry.parent != self.parent);
        if !self.links.is_empty() {
            covers.push_front(self);
            covers.truncate(8);
        }
        Ok(())
    }
}

#[derive(Deserialize)]
struct Description {
    #[serde(rename = "URLBase")]
    base: Option<String>,
    device: Device,
}

#[derive(Deserialize)]
struct Device {
    #[serde(rename = "friendlyName", default)]
    name: String,
    #[serde(rename = "serviceList")]
    services: Services,
}

#[derive(Deserialize)]
struct Services {
    #[serde(rename = "service")]
    entries: Vec<Service>,
}

#[derive(Deserialize)]
struct Service {
    #[serde(rename = "serviceType")]
    kind: String,
    #[serde(rename = "controlURL")]
    control: String,
}

#[derive(Deserialize)]
struct Envelope {
    #[serde(rename = "Body")]
    body: Body,
}

#[derive(Deserialize)]
struct Body {
    #[serde(rename = "BrowseResponse")]
    browse: Page,
}

#[derive(Deserialize)]
#[serde(rename_all = "PascalCase")]
struct Page {
    result: String,
    number_returned: usize,
    total_matches: usize,
    #[serde(rename = "UpdateID")]
    update: Option<u32>,
}

#[derive(Deserialize)]
struct Directory {
    #[serde(rename = "$value", default)]
    records: Vec<Record>,
}

#[derive(Deserialize)]
#[serde(rename_all = "lowercase")]
enum Record {
    Container(Object),
    Item(Object),
}

#[derive(Deserialize)]
struct Object {
    #[serde(rename = "@id")]
    id: String,
    #[serde(rename = "$value", default)]
    properties: Vec<Property>,
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
enum Property {
    Title(String),
    Class(String),
    Date(String),
    Genre(String),
    Description(String),
    LongDescription(String),
    #[serde(rename = "albumArtURI")]
    Cover(String),
    Res(Resource),
    #[serde(other)]
    Other,
}

#[derive(Deserialize)]
struct Resource {
    #[serde(rename = "@protocolInfo", default)]
    protocol: String,
    #[serde(rename = "@duration")]
    duration: Option<String>,
    #[serde(rename = "$text", default)]
    address: String,
}

struct Server {
    name: String,
    base: Url,
    control: Url,
    service: String,
}

struct Entry {
    item: Item,
    video: Option<Url>,
    cover: Option<Url>,
    subtitles: Vec<Sidecar>,
}

/// 只允许用户指定的设备提供资源，忽略跨主机、跨端口、带账号或片段的地址。
fn resource(base: &Url, address: &str) -> Option<Url> {
    let raw = address.trim();
    if raw.is_empty() || raw.len() > 8192 || raw.chars().any(char::is_control) {
        return None;
    }
    let url = base.join(raw).ok()?;
    (url.scheme() == base.scheme()
        && url.origin() == base.origin()
        && url.username().is_empty()
        && url.password().is_none()
        && url.fragment().is_none())
    .then_some(url)
}

/// 按设备声明选择内容目录服务，SOAP 动作和资源地址均以描述文档为边界。
fn describe(address: Url, bytes: &[u8]) -> Result<Server> {
    let root: Description = from_reader(bytes).map_err(|_| "protocol")?;
    let base = match root.base.filter(|value| !value.trim().is_empty()) {
        Some(raw) => resource(&address, &raw).ok_or("protocol")?,
        None => address,
    };
    for service in root.device.services.entries {
        if !matches!(
            service.kind.strip_prefix(SERVICE),
            Some("1" | "2" | "3" | "4")
        ) {
            continue;
        }
        let control = resource(&base, &service.control).ok_or("protocol")?;
        let name = root
            .device
            .name
            .split_whitespace()
            .collect::<Vec<_>>()
            .join(" ");
        let name = name
            .chars()
            .filter(|ch| !ch.is_control())
            .take(80)
            .collect();
        return Ok(Server {
            base,
            control,
            service: service.kind,
            name,
        });
    }
    Err("protocol".into())
}

#[cfg(feature = "desktop")]
pub(super) fn description_name(address: Url, bytes: &[u8]) -> Result<String> {
    Ok(describe(address, bytes)?.name)
}

/// 对象编号是来源内的稳定主键，不持久化临时媒体链接。
fn valid_id(id: &str) -> bool {
    !id.is_empty() && id.len() <= 1024 && !id.contains("://") && !id.chars().any(char::is_control)
}

/// 解析 UPnP 时长，拒绝非法、负数或溢出的时分秒。
fn minutes(raw: &str) -> Option<u64> {
    let mut parts = raw.split(':');
    let hours = parts.next()?.parse::<u64>().ok()?;
    let mins = parts.next()?.parse::<u64>().ok()?;
    let seconds = parts.next()?.parse::<f64>().ok()?;
    if hours > 999 || mins >= 60 || !(0.0..60.0).contains(&seconds) || parts.next().is_some() {
        return None;
    }
    Some((hours * 60 + mins + u64::from(seconds >= 30.0)).max(1))
}

/// 静态标签只用于校验封面缓存；实际地址保留在原生端。
fn cover_tag(url: &Url) -> String {
    let mut hash = DefaultHasher::new();
    url.as_str().hash(&mut hash);
    format!("dlna:{:016x}", hash.finish())
}

/// 同一对象优先使用原文件，剔除音频、图片和不支持的传输类型。
fn entry(base: &Url, record: Record) -> Option<Entry> {
    let (object, folder) = match record {
        Record::Container(object) => (object, true),
        Record::Item(object) => (object, false),
    };
    if !valid_id(&object.id) {
        return None;
    }
    let mut name = String::new();
    let mut detail = String::new();
    let mut info = Feature::default();
    let mut video = None;
    let mut original = false;
    let mut cover = None;
    let mut subtitles = Vec::new();
    for property in object.properties {
        match property {
            Property::Title(title) => name = title.trim().to_owned(),
            Property::Class(kind)
                if kind.starts_with("object.item.audioItem")
                    || kind.starts_with("object.item.imageItem") =>
            {
                return None;
            }
            Property::Date(date) => {
                if let Some(year) = date
                    .get(..4)
                    .filter(|text| text.bytes().all(|byte| byte.is_ascii_digit()))
                {
                    detail = year.to_owned();
                    info.premiered = Some(date);
                }
            }
            Property::Description(text) if info.overview.is_empty() => info.overview = text,
            Property::LongDescription(text) if !text.is_empty() => info.overview = text,
            Property::Genre(genre) if !genre.is_empty() && info.genres.len() < 8 => {
                info.genres.push(genre)
            }
            Property::Cover(raw) if cover.is_none() => cover = resource(base, &raw),
            Property::Res(res) if !folder => {
                let Some(url) = resource(base, &res.address) else {
                    continue;
                };
                let protocol = res.protocol.to_ascii_lowercase();
                let fields: Vec<_> = protocol.splitn(4, ':').collect();
                if fields.len() != 4 || fields[0] != "http-get" {
                    continue;
                }
                let mime = fields[2].split(';').next().unwrap_or_default();
                let path = Path::new(url.path());
                let format = match mime {
                    "application/x-subrip" | "text/srt" | "text/x-srt" => Some("srt"),
                    "text/vtt" => Some("vtt"),
                    "text/plain" | "application/octet-stream" => path
                        .extension()
                        .and_then(|part| part.to_str())
                        .and_then(subtitle_format),
                    _ => None,
                };
                if let Some(format) = format {
                    if subtitles.len() < 32 {
                        subtitles.push(Sidecar {
                            title: format!(
                                "{} {}",
                                format.to_ascii_uppercase(),
                                subtitles.len() + 1
                            ),
                            lang: String::new(),
                            forced: false,
                            format: format.into(),
                            urls: vec![url],
                        });
                    }
                    continue;
                }
                if !mime.starts_with("video/")
                    && !(matches!(mime, "application/octet-stream" | "*") && media(path))
                {
                    continue;
                }
                let direct = !fields[3].contains("dlna.org_ci=1");
                if video.is_none() || direct && !original {
                    original = direct;
                    video = Some(url);
                    info.minutes = res.duration.as_deref().and_then(minutes);
                }
            }
            _ => {}
        }
    }
    if name.is_empty() || !folder && video.is_none() {
        return None;
    }
    if let Some(url) = &cover {
        info.cover = true;
        info.tags[0] = cover_tag(url);
    }
    let item = Item {
        key: format!("dlna:{}", object.id),
        name,
        folder,
        detail,
        feature: (!folder || info.cover || !info.overview.is_empty()).then_some(info),
    };
    Some(Entry {
        item,
        video,
        cover,
        subtitles,
    })
}

/// 将 SOAP 中转义的 DIDL 单独解码，计数必须包含被客户端过滤的非视频资源。
fn parse_page(bytes: &[u8]) -> Result<(Page, Vec<Record>)> {
    let response: Envelope = from_reader(bytes).map_err(|_| "protocol")?;
    let page = response.body.browse;
    let records = if page.result.trim().is_empty() {
        Vec::new()
    } else {
        let directory: Directory =
            from_reader(page.result.trim().as_bytes()).map_err(|_| "protocol")?;
        directory.records
    };
    if page.number_returned != records.len() {
        return Err("protocol".into());
    }
    Ok((page, records))
}

impl Server {
    /// 按当前设备描述获取控制地址，不猜测厂商路径，也不扫描本地网络。
    async fn open(source: &Source) -> Result<Self> {
        let address = endpoint(&source.endpoint, false)?;
        let bytes = document(client()?.get(address.clone())).await?;
        describe(address, &bytes)
    }

    /// 编号以 XML 文本传递，不能拼接 SOAP 参数。
    async fn page(
        &self,
        id: &str,
        metadata: bool,
        offset: usize,
        count: usize,
    ) -> Result<(Page, Vec<Record>)> {
        if !valid_id(id) {
            return Err("invalid".into());
        }
        let flag = if metadata {
            "BrowseMetadata"
        } else {
            "BrowseDirectChildren"
        };
        let service = &self.service;
        let object = escape(id);
        let body = format!(
            r#"<?xml version="1.0" encoding="utf-8"?>
<s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/" s:encodingStyle="http://schemas.xmlsoap.org/soap/encoding/">
<s:Body><u:Browse xmlns:u="{service}"><ObjectID>{object}</ObjectID><BrowseFlag>{flag}</BrowseFlag>
<Filter>*</Filter><StartingIndex>{offset}</StartingIndex><RequestedCount>{count}</RequestedCount>
<SortCriteria/></u:Browse></s:Body></s:Envelope>"#
        );
        let request = client()?
            .post(self.control.clone())
            .header("Content-Type", "text/xml; charset=\"utf-8\"")
            .header("SOAPAction", format!("\"{service}#Browse\""))
            .body(body);
        parse_page(&document(request).await?)
    }

    /// 重新获取当前对象的可读地址，拒绝返回其他对象或多条记录的响应。
    async fn metadata(source: &Source, key: &str) -> Result<Entry> {
        let id = key.strip_prefix("dlna:").ok_or("invalid")?;
        let server = Self::open(source).await?;
        let (_, mut records) = server.page(id, true, 0, 1).await?;
        if records.len() != 1 {
            return Err("missing".into());
        }
        let result = entry(&server.base, records.remove(0)).ok_or("missing")?;
        if result.item.key != key {
            return Err("protocol".into());
        }
        Ok(result)
    }
}

/// 添加时只探测根目录的第一项，不为验证地址额外读取整个目录。
pub(super) async fn validate(source: &mut Source) -> Result<()> {
    let server = Server::open(source).await?;
    let (page, _) = server.page("0", false, 0, 1).await?;
    if page.total_matches > MAX_ENTRIES || page.number_returned > MAX_ENTRIES {
        return Err("tooLarge".into());
    }
    if page.number_returned == 0 && page.total_matches != 0 {
        return Err("protocol".into());
    }
    if source.name.is_empty() {
        source.name = if server.name.is_empty() {
            server.base.host_str().unwrap_or("DLNA").to_owned()
        } else {
            server.name
        };
    }
    Ok(())
}

/// 按实际返回数翻页；目录在加载时变化、页码不前进或达到上限时不写入残缺快照。
pub(super) async fn browse(source: &Source, key: &str) -> Result<Vec<Item>> {
    let id = if key.is_empty() {
        "0"
    } else {
        key.strip_prefix("dlna:").ok_or("invalid")?
    };
    let server = Server::open(source).await?;
    let mut offset = 0;
    let mut seen = HashSet::new();
    let mut revision = None;
    let mut bytes = 0;
    let mut art = DirectoryArt {
        owner: source.id.clone(),
        parent: key.to_owned(),
        links: HashMap::new(),
    };
    let mut items = Vec::new();
    for _ in 0..512 {
        let (page, records) = server.page(id, false, offset, PAGE).await?;
        let current = (page.update, page.total_matches);
        if revision.is_some_and(|previous| previous != current) {
            return Err("protocol".into());
        }
        revision = Some(current);
        bytes += page.result.len();
        if bytes > MAX_DIRECTORY_BYTES
            || page.total_matches > MAX_ENTRIES
            || offset + records.len() > MAX_ENTRIES
        {
            return Err("tooLarge".into());
        }
        if records.is_empty() && page.total_matches > offset
            || page.total_matches != 0 && offset + records.len() > page.total_matches
        {
            return Err("protocol".into());
        }
        offset += records.len();
        for record in records {
            let object = match &record {
                Record::Container(object) | Record::Item(object) => object,
            };
            if !seen.insert(object.id.clone()) {
                return Err("protocol".into());
            }
            let Some(result) = entry(&server.base, record) else {
                continue;
            };
            if let Some(url) = result.cover
                && art.links.len() < 512
            {
                art.links.insert(result.item.key.clone(), url);
            }
            items.push(result.item);
        }
        if page.number_returned == 0 || page.total_matches != 0 && offset >= page.total_matches {
            art.publish()?;
            return Ok(items);
        }
    }
    Err("tooLarge".into())
}

/// 播放只使用服务端当前声明的同源 HTTP 资源，Range 定位交给既有回环代理。
pub(super) async fn resolve(source: &Source, key: &str) -> Result<Target> {
    let result = Server::metadata(source, key).await?;
    let url = result.video.ok_or("invalid")?;
    Ok(Target::Network(
        Box::new(client()?.get(url)),
        result.subtitles,
        Vec::new(),
    ))
}

/// 目录已提供封面时不再逐张查询对象；重启后由元数据恢复，前端不能指定下载地址。
pub(crate) async fn artwork_url(source: &Source, key: &str, tag: &str) -> Result<Url> {
    let cached = COVERS
        .lock()
        .map_err(|_| "storage")?
        .iter()
        .filter(|directory| directory.owner == source.id)
        .filter_map(|directory| directory.links.get(key))
        .find(|url| cover_tag(url) == tag)
        .cloned();
    let url = match cached {
        Some(url) => url,
        None => Server::metadata(source, key)
            .await?
            .cover
            .ok_or("missing")?,
    };
    if cover_tag(&url) != tag || endpoint(&source.endpoint, false)?.origin() != url.origin() {
        return Err("missing".into());
    }
    Ok(url)
}

/// 桌面端直接取图；移动端只取地址并交给按网络绑定的传输层。
pub(super) async fn artwork(source: &Source, key: &str, tag: &str) -> Result<Vec<u8>> {
    let url = artwork_url(source, key, tag).await?;
    checked_artwork(document(client()?.get(url)).await?)
}

/// 移除来源时回收原生端保留的图片地址。
pub(crate) fn forget(id: &str) {
    if let Ok(mut covers) = COVERS.lock() {
        covers.retain(|directory| directory.owner != id);
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    /// 设备描述和资源链接只能落在用户选择的同一服务器。
    #[test]
    fn device_scope() {
        let address = Url::parse("http://library:8200/device/root.xml").unwrap();
        let xml=br#"<root xmlns="urn:schemas-upnp-org:device-1-0"><URLBase>http://library:8200/media/</URLBase><device>
            <serviceList><service><serviceType>urn:schemas-upnp-org:service:ConnectionManager:1</serviceType><controlURL>/unused</controlURL></service>
            <service><serviceType>urn:schemas-upnp-org:service:ContentDirectory:2</serviceType><controlURL>browse</controlURL></service></serviceList>
            </device></root>"#;
        let server = describe(address, xml).unwrap();
        assert_eq!(server.control.as_str(), "http://library:8200/media/browse");
        for raw in [
            "//outside/other",
            "https://library:8200/",
            "http://library:8201/",
            "file:///movie.mkv",
            "http://user@library:8200/",
            "",
        ] {
            assert!(resource(&server.base, raw).is_none());
        }
        assert!(describe(server.base, b"<root><device/></root>").is_err());
    }

    /// 区分音频、目录和影片，原档优先，查询参数不会进入前端和目录快照。
    #[test]
    fn directory_metadata() {
        let base = Url::parse("http://library:8200/").unwrap();
        let records = r#"<DIDL-Lite xmlns:dc="dc" xmlns:upnp="upnp">
            <container id="folder"><dc:title>Movies</dc:title></container>
            <item id="audio"><dc:title>Album</dc:title><upnp:class>object.item.audioItem</upnp:class><res protocolInfo="http-get:*:audio/aac:*">/track</res></item>
            <item id="film&amp;2"><dc:title>Wind &amp; Sea</dc:title><upnp:class>object.item.videoItem.movie</upnp:class>
            <dc:creator>Studio</dc:creator><upnp:genre>Drama</upnp:genre><dc:date>2022-05-06</dc:date><upnp:genre>Film</upnp:genre>
            <res protocolInfo="http-get:*:video/mp4:DLNA.ORG_CI=1">/compressed</res>
            <res protocolInfo="http-get:*:video/mp4:*" duration="01:03:45.5">/original?temporary=1&amp;clip=2</res>
            <res protocolInfo="http-get:*:text/vtt:*">/en.vtt</res>
            <upnp:albumArtURI>http://other:8200/cover</upnp:albumArtURI></item></DIDL-Lite>"#;
        let envelope = format!(
            r#"<s:Envelope xmlns:s="soap"><s:Body><u:BrowseResponse xmlns:u="upnp">
            <Result>{}</Result><NumberReturned>3</NumberReturned><TotalMatches>3</TotalMatches><UpdateID>9</UpdateID>
            </u:BrowseResponse></s:Body></s:Envelope>"#,
            escape(records)
        );
        let (_, rows) = parse_page(envelope.as_bytes()).unwrap();
        let entries = rows
            .into_iter()
            .filter_map(|record| entry(&base, record))
            .collect::<Vec<_>>();
        assert_eq!(entries.len(), 2);
        assert!(entries[0].item.folder);
        let movie = &entries[1];
        assert_eq!(movie.item.key, "dlna:film&2");
        assert_eq!(movie.item.name, "Wind & Sea");
        let info = movie.item.feature.as_ref().unwrap();
        assert_eq!(info.genres, ["Drama", "Film"]);
        assert_eq!(info.minutes, Some(64));
        assert_eq!(movie.video.as_ref().unwrap().path(), "/original");
        assert_eq!(movie.subtitles.len(), 1);
        assert!(!info.cover);
        assert!(
            !serde_json::to_string(&movie.item)
                .unwrap()
                .contains("temporary")
        );
        assert!(
            parse_page(
                envelope
                    .replace("3</NumberReturned>", "1</NumberReturned>")
                    .as_bytes()
            )
            .is_err()
        );
    }
}
