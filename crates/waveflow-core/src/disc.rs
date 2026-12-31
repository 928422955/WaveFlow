use crate::{Result, sources::Version};
use std::path::{Path, PathBuf};

/// 只接受五位十进制播放列表编号，不允许路径或额外选项。
fn number(value: &str) -> bool {
    value.len() == 5 && value.bytes().all(|digit| digit.is_ascii_digit())
}

/// 大小写不敏感地检查原盘的固定文件或目录名。
fn named(path: &Path, name: &str) -> bool {
    path.file_name()
        .is_some_and(|part| part.eq_ignore_ascii_case(name))
}

/// 从索引或播放列表定位原盘目录，不把散落的同名文件当成入口。
pub(crate) fn root(path: &Path) -> Option<&Path> {
    let parent = path.parent()?;
    let bdmv = if named(path, "index.bdmv") {
        parent
    } else {
        if !named(parent, "PLAYLIST")
            || !path.extension()?.eq_ignore_ascii_case("mpls")
            || !number(path.file_stem()?.to_str()?)
        {
            return None;
        }
        parent.parent()?
    };
    if !named(bdmv, "BDMV") {
        return None;
    }
    bdmv.parent()
}

/// 仅用于本机文件的候选判断，不扩大网络媒体白名单。
pub fn candidate(path: &Path) -> bool {
    path.extension()
        .is_some_and(|part| part.eq_ignore_ascii_case("iso"))
        || root(path).is_some()
}

/// 只折叠含索引和分片目录的标准原盘，保留普通 BDMV 文件夹中的散片。
pub(crate) fn index(bdmv: &Path) -> Option<PathBuf> {
    if !named(bdmv, "BDMV") {
        return None;
    }
    let file = bdmv.join("index.bdmv");
    if !file.symlink_metadata().ok()?.is_file()
        || !bdmv.join("STREAM").symlink_metadata().ok()?.is_dir()
        || !bdmv.join("PLAYLIST").symlink_metadata().ok()?.is_dir()
    {
        return None;
    }
    Some(file)
}

/// 拖入原盘根目录或 BDMV 时统一转成索引文件，其他目录不接管。
pub fn directory_entry(path: &Path) -> Option<PathBuf> {
    device(path).ok()?;
    if !path.is_dir() {
        return None;
    }
    let bdmv = if named(path, "BDMV") {
        path.to_path_buf()
    } else {
        path.join("BDMV")
    };
    index(&bdmv)
}

/// 从本机盘符生成内核设备名，拒绝 UNC、设备管道和相对路径。
fn device(path: &Path) -> Result<String> {
    if !path.is_absolute() {
        return Err("invalid".into());
    }
    let value = path.to_str().ok_or("invalid")?;
    #[cfg(windows)]
    let value = {
        let clean = value.strip_prefix(r"\\?\").unwrap_or(value);
        if !matches!(
            clean.as_bytes(),
            [b'A'..=b'Z' | b'a'..=b'z', b':', b'\\' | b'/', ..]
        ) || clean[2..].contains(':')
        {
            return Err("invalid".into());
        }
        clean
    };
    Ok(value.replace('\\', "/"))
}

/// 仅从已校验的本地文件构建蓝光地址；盘内目录链接不能将读取引向另一来源。
pub fn location(path: &Path, version: Option<&str>) -> Result<String> {
    device(path)?;
    if !candidate(path) || !path.symlink_metadata().is_ok_and(|meta| meta.is_file()) {
        return Err("invalid".into());
    }
    let canonical = path.canonicalize().map_err(|_| "missing")?;
    device(&canonical)?;
    let mut playlist = version
        .and_then(|id| id.strip_prefix("mpls:"))
        .filter(|id| number(id));
    let source = if let Some(folder) = root(&canonical) {
        let bdmv = folder.join("BDMV");
        if index(&bdmv).is_none() {
            return Err("invalid".into());
        }
        for item in walkdir::WalkDir::new(&bdmv).follow_links(false) {
            let item = item.map_err(|_| "invalid")?;
            if item.path_is_symlink() || item.file_type().is_symlink() {
                return Err("invalid".into());
            }
            #[cfg(windows)]
            {
                use std::os::windows::fs::MetadataExt;
                if item.metadata().map_err(|_| "invalid")?.file_attributes() & 0x400 != 0 {
                    return Err("invalid".into());
                }
            }
        }
        if playlist.is_none() && !named(&canonical, "index.bdmv") {
            playlist = canonical.file_stem().and_then(|part| part.to_str());
        }
        folder
    } else {
        if !canonical
            .extension()
            .is_some_and(|part| part.eq_ignore_ascii_case("iso"))
        {
            return Err("invalid".into());
        }
        canonical.as_path()
    };
    let title = playlist.map_or_else(|| "longest".to_owned(), |id| format!("mpls/{id}"));
    Ok(format!("bluray://{title}/{}", device(source)?))
}

/// 只解析内核返回的标准时长和 MPLS 尾缀，不把显示文字作为加载地址。
pub(crate) fn version(title: &str, active: bool) -> Option<Version> {
    let (prefix, id) = title.strip_suffix(".mpls)")?.rsplit_once(" (")?;
    let (_, time) = prefix.strip_suffix(')')?.rsplit_once('(')?;
    let duration = time.split('.').next()?;
    if !number(id)
        || duration.len() != 8
        || !duration
            .split(':')
            .all(|field| field.len() == 2 && field.bytes().all(|digit| digit.is_ascii_digit()))
    {
        return None;
    }
    Some(Version {
        id: format!("mpls:{id}"),
        title: format!("{duration} · {id}.mpls"),
        active,
        hls: None,
        session: None,
        info: None,
        size: None,
        width: None,
        height: None,
        bitrate: None,
        codec: None,
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    /// 错误编号不进入播放地址，网络媒体与散落的伪索引不扩大支持范围。
    #[test]
    fn disc_boundaries() {
        let dir = tempfile::tempdir().unwrap();
        let file = dir.path().join("本地 盘.ISO");
        std::fs::write(&file, []).unwrap();
        assert!(!crate::sources::media(&file));
        assert!(
            location(&file, Some("mpls:00007/../"))
                .unwrap()
                .starts_with("bluray://longest/")
        );
        assert!(!candidate(Path::new("index.bdmv")));
        assert!(!candidate(Path::new("Film/BDMV/PLAYLIST/7.mpls")));
        assert!(version("title: 1 (00:00:25.042) (0/007.mpls)", true).is_none());
        assert!(location(Path::new("bluray://longest/Film.iso"), None).is_err());
        #[cfg(windows)]
        assert!(device(Path::new(r"\\server\films\Disc.iso")).is_err());
    }
}
