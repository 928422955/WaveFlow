use super::{client, dlna::description_name, endpoint};
use crate::Result;
use futures_util::{StreamExt, stream};
use reqwest::Url;
use std::{
    collections::BTreeSet,
    net::{Ipv4Addr, SocketAddr},
    time::Duration,
};
use tokio::{
    net::UdpSocket,
    time::{Instant, timeout, timeout_at},
};

const TARGET: &str = "urn:schemas-upnp-org:device:MediaServer:1";

fn location(packet: &[u8], peer: SocketAddr) -> Option<Url> {
    let mut lines = std::str::from_utf8(packet).ok()?.lines();
    if lines
        .next()?
        .split_ascii_whitespace()
        .take(2)
        .ne(["HTTP/1.1", "200"])
    {
        return None;
    }
    let mut media = false;
    let mut url = None;
    for line in lines.take_while(|line| !line.is_empty()) {
        let (key, value) = line.split_once(':')?;
        if key.eq_ignore_ascii_case("ST") {
            media = value.trim().eq_ignore_ascii_case(TARGET);
        } else if key.eq_ignore_ascii_case("LOCATION") {
            url = Some(endpoint(value, false).ok()?);
        }
    }
    let url = url?;
    let host = url.host_str()?.parse::<Ipv4Addr>().ok()?;
    (media
        && peer.ip() == host
        && (host.is_private() || host.is_link_local() || host.is_loopback()))
    .then_some(url)
}

async fn describe(address: Url) -> Option<(String, String)> {
    let mut response = client()
        .ok()?
        .get(address.clone())
        .timeout(Duration::from_secs(2))
        .send()
        .await
        .ok()?
        .error_for_status()
        .ok()?;
    let mut body = Vec::new();
    while let Some(bytes) = response.chunk().await.ok()? {
        if body.len() + bytes.len() > 256 * 1024 {
            return None;
        }
        body.extend_from_slice(&bytes);
    }
    let name = description_name(address.clone(), &body).ok()?;
    Some((
        if name.is_empty() {
            address.host_str()?.to_owned()
        } else {
            name
        },
        address.into(),
    ))
}

async fn find(socket: UdpSocket, target: &str, wait: Duration) -> Result<Vec<(String, String)>> {
    let request = format!(
        "M-SEARCH * HTTP/1.1\r\nHOST: {target}\r\nMAN: \"ssdp:discover\"\r\nMX: 1\r\nST: {TARGET}\r\n\r\n"
    );
    socket
        .send_to(request.as_bytes(), target)
        .await
        .map_err(|_| "network")?;
    let deadline = Instant::now() + wait;
    let mut results = BTreeSet::new();
    let mut packet = [0u8; 4096];
    for _ in 0..96 {
        let Ok(Ok((size, peer))) = timeout_at(deadline, socket.recv_from(&mut packet)).await else {
            break;
        };
        if let Some(address) = location(&packet[..size], peer) {
            results.insert(address);
        }
        if results.len() >= 12 {
            break;
        }
    }
    let mut pending = stream::iter(results).map(describe).buffer_unordered(4);
    let mut devices = Vec::new();
    let _ = timeout(Duration::from_secs(3), async {
        while let Some(candidate) = pending.next().await {
            if let Some(server) = candidate {
                devices.push(server);
            }
        }
    })
    .await;
    devices.sort();
    Ok(devices)
}

pub async fn media_servers() -> Result<Vec<(String, String)>> {
    let socket = UdpSocket::bind("0.0.0.0:0").await.map_err(|_| "network")?;
    socket.set_multicast_ttl_v4(1).map_err(|_| "network")?;
    find(socket, "239.255.255.250:1900", Duration::from_millis(1650)).await
}

#[cfg(test)]
mod tests {
    use super::*;
    use axum::{Router, routing::get};

    #[tokio::test]
    async fn accepts_only_unique_matching_media_servers() {
        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let location_url = format!("http://{}/root.xml", listener.local_addr().unwrap());
        let router=Router::new().route("/root.xml",get(||async{"<root><device><friendlyName>Fixture</friendlyName><serviceList><service><serviceType>urn:schemas-upnp-org:service:ContentDirectory:1</serviceType><controlURL>/control</controlURL></service></serviceList></device></root>"}));
        let service = tokio::spawn(async move { axum::serve(listener, router).await.unwrap() });
        let peer = UdpSocket::bind("127.0.0.1:0").await.unwrap();
        let target = peer.local_addr().unwrap().to_string();
        let response =
            format!("HTTP/1.1 200 OK\r\nST: {TARGET}\r\nlocation: {location_url}\r\n\r\n");
        assert!(location(response.as_bytes(), "127.0.0.2:1900".parse().unwrap()).is_none());
        let reply = tokio::spawn(async move {
            let mut data = [0; 512];
            let (_, sender) = peer.recv_from(&mut data).await.unwrap();
            for _ in 0..2 {
                peer.send_to(response.as_bytes(), sender).await.unwrap();
            }
        });
        let result = find(
            UdpSocket::bind("127.0.0.1:0").await.unwrap(),
            &target,
            Duration::from_millis(250),
        )
        .await
        .unwrap();
        assert_eq!(result, vec![("Fixture".into(), location_url)]);
        reply.await.unwrap();
        service.abort();
    }
}
