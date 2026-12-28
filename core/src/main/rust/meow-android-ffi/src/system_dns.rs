//! Physical-network DNS servers reported by Android's `ConnectivityManager`
//! (`LinkProperties.dnsServers`), bridged into `meow_dns::update_system_nameservers`.
//!
//! Android has no `/etc/resolv.conf`, so `system` / `dhcp://system` DNS
//! upstreams — used both by user profiles and by meow-android's built-in
//! captive-portal exemptions — fail closed until the host pushes the current
//! non-VPN network's DNS servers here.

use jni::objects::{JClass, JObjectArray, JString};
use jni::JNIEnv;
use parking_lot::Mutex;
use std::net::{IpAddr, Ipv4Addr, Ipv6Addr, SocketAddr};

/// The VPN's own TUN DNS router addresses (`VpnService.kt`): never accept them
/// as physical system DNS servers, or `system` queries would loop back into
/// tun2socks.
const TUN_ROUTER_V4: IpAddr = IpAddr::V4(Ipv4Addr::new(172, 19, 0, 2));
const TUN_ROUTER_V6: IpAddr = IpAddr::V6(Ipv6Addr::new(0xfdfe, 0xdcba, 0x9876, 0, 0, 0, 0, 2));

static LAST_SERVERS: Mutex<Option<Vec<SocketAddr>>> = Mutex::new(None);

/// Updates `meow-dns`'s `system` nameserver list from Android's active
/// physical network. Returns `true` when the normalized list changed.
#[no_mangle]
pub extern "system" fn Java_io_github_madeye_meow_core_MeowCore_nativeSetSystemDns(
    mut env: JNIEnv,
    _class: JClass,
    servers: JObjectArray,
) {
    let raw = read_string_array(&mut env, &servers);
    update(&raw);
}

pub(crate) fn read_string_array(env: &mut JNIEnv, array: &JObjectArray) -> Vec<String> {
    let Ok(len) = env.get_array_length(array) else {
        return Vec::new();
    };
    let mut out = Vec::with_capacity(len.max(0) as usize);
    for idx in 0..len {
        let Ok(elem) = env.get_object_array_element(array, idx) else {
            continue;
        };
        if elem.is_null() {
            continue;
        }
        let jstr = JString::from(elem);
        let value: Option<String> = env.get_string(&jstr).ok().map(Into::into);
        if let Some(value) = value {
            out.push(value);
        }
    }
    out
}

/// Parses, filters, deduplicates, and installs physical-network DNS servers.
/// Always passes `Some(addrs)` (even when empty) so Android never falls back
/// to scanning a non-existent `/etc/resolv.conf`.
pub(crate) fn update(raw_servers: &[String]) -> bool {
    let parsed = parse_servers(raw_servers);
    let (changed, had_previous) = {
        let mut last = LAST_SERVERS.lock();
        if last.as_deref() == Some(parsed.as_slice()) {
            return false;
        }
        let had_previous = last.is_some();
        *last = Some(parsed.clone());
        (true, had_previous)
    };
    if !changed {
        return false;
    }

    tracing::debug!(servers = ?parsed, "system_dns: updated physical-network DNS servers");
    meow_dns::update_system_nameservers(Some(parsed));

    // When the underlying network's DNS changes while the engine is running
    // (e.g. moving from 5G or another Wi-Fi into a Starbucks/hotel captive
    // portal), drop cached forward answers so captive-portal and split-horizon
    // hosts re-resolve against the new gateway immediately. Fake-IP pool
    // assignments are untouched.
    if had_previous {
        clear_running_resolver_cache();
    }
    true
}

fn clear_running_resolver_cache() {
    if let Some(resolver) = crate::DNS_RESOLVER.read().as_ref() {
        resolver.clear_cache();
    }
    if let Some(tunnel) = crate::engine::tunnel() {
        tunnel.resolver().clear_cache();
    }
}

pub(crate) fn parse_servers(raw_servers: &[String]) -> Vec<SocketAddr> {
    let mut out = Vec::new();
    for raw in raw_servers {
        let token = raw.trim();
        if token.is_empty() {
            continue;
        }
        let Some(addr) = meow_dns::parse_system_nameserver_token(token) else {
            continue;
        };
        if !is_usable_system_dns(addr.ip()) {
            continue;
        }
        if !out.contains(&addr) {
            out.push(addr);
        }
    }
    out
}

fn is_usable_system_dns(ip: IpAddr) -> bool {
    let canonical = ip.to_canonical();
    if canonical.is_loopback() || canonical.is_unspecified() || canonical.is_multicast() {
        return false;
    }
    canonical != TUN_ROUTER_V4 && canonical != TUN_ROUTER_V6
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::test_support::SERIAL;

    struct ResetGuard;

    impl Drop for ResetGuard {
        fn drop(&mut self) {
            *LAST_SERVERS.lock() = None;
            meow_dns::update_system_nameservers(None);
        }
    }

    #[test]
    fn parse_servers_filters_loopback_unspecified_multicast_tun_and_duplicates() {
        let raw: Vec<String> = [
            " 192.168.1.1 ",
            "127.0.0.1",
            "::1",
            "0.0.0.0",
            "::",
            "224.0.0.251",
            "172.19.0.2",
            "fdfe:dcba:9876::2",
            "::ffff:172.19.0.2",
            "not-an-ip",
            "",
            "192.168.1.1",
            "10.0.0.1",
            "2001:4860:4860::8888",
        ]
        .into_iter()
        .map(String::from)
        .collect();

        assert_eq!(
            parse_servers(&raw),
            vec![
                "192.168.1.1:53".parse().unwrap(),
                "10.0.0.1:53".parse().unwrap(),
                "[2001:4860:4860::8888]:53".parse().unwrap(),
            ]
        );
    }

    #[test]
    fn update_deduplicates_identical_lists_and_detects_changes() {
        let _serial = SERIAL.lock();
        let _reset = ResetGuard;
        *LAST_SERVERS.lock() = None;

        let first = vec!["192.168.1.1".to_string()];
        assert!(update(&first), "initial push installs the list");
        assert!(!update(&first), "identical repeat is a no-op");

        let second = vec!["10.10.0.1".to_string()];
        assert!(update(&second), "changing servers reports change");
        assert!(update(&[]), "clearing servers reports change");
        assert!(!update(&[]), "repeat clear is a no-op");
    }
}
