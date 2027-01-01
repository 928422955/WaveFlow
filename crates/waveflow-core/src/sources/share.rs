use super::Source;
use crate::Result;
use windows_sys::Win32::NetworkManagement::WNet::{
    CONNECT_TEMPORARY, NETRESOURCEW, RESOURCETYPE_DISK, WNetAddConnection2W,
};

pub(super) fn root(path: &str) -> Result<String> {
    let mut parts = path.strip_prefix(r"\\").ok_or("invalid")?.split('\\');
    let host = parts.next().ok_or("invalid")?;
    let share = parts.next().ok_or("invalid")?;
    if !host
        .chars()
        .all(|ch| ch.is_alphanumeric() || matches!(ch, '.' | '-' | '_'))
        || [host, share].into_iter().chain(parts).any(|part| {
            part.trim().is_empty()
                || part.ends_with(['.', ' '])
                || part.contains(['/', ':', '?', '*', '"', '<', '>', '|'])
                || part.chars().any(char::is_control)
        })
    {
        return Err("invalid".into());
    }
    Ok(format!(r"\\{host}\{share}"))
}

fn wide(text: &str) -> Vec<u16> {
    text.encode_utf16().chain([0]).collect()
}

impl Source {
    pub(crate) fn ensure_share(&self, secret: &str) -> Result<()> {
        if !self.secured {
            return Ok(());
        }
        if secret.is_empty()
            || self.account.is_empty()
            || self.account.contains('\0')
            || secret.contains('\0')
        {
            return Err("credentials".into());
        }
        let mut path = wide(&root(&self.endpoint)?);
        let resource = NETRESOURCEW {
            dwType: RESOURCETYPE_DISK,
            lpRemoteName: path.as_mut_ptr(),
            ..Default::default()
        };
        let mut password = wide(secret);
        let user = wide(&self.account);
        let code = unsafe {
            WNetAddConnection2W(
                &resource,
                password.as_ptr(),
                user.as_ptr(),
                CONNECT_TEMPORARY,
            )
        };
        password.fill(0);
        match code {
            0 => Ok(()),
            1219 => Err("shareConflict".into()),
            5 | 86 | 1326 => Err("credentials".into()),
            _ => Err("network".into()),
        }
    }
    pub(super) async fn connect_share(&self, secret: &str) -> Result<()> {
        if !self.secured {
            return Ok(());
        }
        let source = self.clone();
        let password = secret.to_owned();
        tokio::task::spawn_blocking(move || source.ensure_share(&password))
            .await
            .map_err(|_| "storage")?
    }
}

#[test]
fn accepts_only_named_windows_shares() {
    assert_eq!(
        root(r"\\nas\Home Movies\Drama").unwrap(),
        r"\\nas\Home Movies"
    );
    for path in [
        r"\\nas",
        r"C:\Movies",
        r"\\?\UNC\test",
        r"\\.\pipe",
        r"\\nas\share\..",
        r"\\nas\share\file:stream",
        r"\\nas@443\Home",
    ] {
        assert!(root(path).is_err());
    }
}
