//! Engine helpers — `tunnel()` accessor plus the config strip + DNS
//! plumbing, adapted from meow-ios `engine::pinned_dns_block` /
//! `strip_listener_fields`. The strip enforces architecturally that:
//!
//!   * No loopback listener bind: `port`, `socks-port`, `mixed-port`,
//!     `tproxy-port`, and `listeners:` are stripped. tun2socks dispatches
//!     every TCP flow in-process via `meow_tunnel::tcp::handle_tcp`.
//!   * No SNI / ALPN sniffing: redundant once DNS is fake-IP, because
//!     `pre_handle_metadata` reverses the fake-IP back to the qname the
//!     resolver originally returned.
//!   * DNS stays in-process fake-IP: whatever the profile's `dns:` block
//!     says, the resolver runs in fake-IP mode (`28.0.0.0/8`) with no listen
//!     socket. The profile still picks the upstreams (`nameserver`,
//!     `fallback`, `nameserver-policy`, `fake-ip-filter`, …); a profile
//!     without them, or whose upstreams cannot be set up, runs on the
//!     built-in CN-side pool.
//!   * Connection notes on unless the profile says otherwise: the
//!     connection detail page reads each flow's notes (the DNS lookups a
//!     rule needed, the rule that matched, the dial) from
//!     `GET /connections/{id}`.

use anyhow::{Context, Result};
use meow_config::{load_config, Config};
use meow_tunnel::Tunnel;
use std::path::{Path, PathBuf};

/// Returns a clone of the running engine's `Tunnel` handle, or `None` if the
/// engine isn't running. Mirrors meow-ios `engine::tunnel()`.
pub fn tunnel() -> Option<Tunnel> {
    crate::ENGINE.lock().as_ref().map(|s| s.tunnel.clone())
}

/// Built-in upstreams, used when the profile names none. CN-side resolvers
/// over TCP (UDP/53 is filtered on some networks), as IP literals so nothing
/// needs bootstrapping. CN-side only because meow's `query_pool` races every
/// entry in parallel ("first response wins"), and mixing a global anycast
/// resolver into the same pool lets it win the race from outside CN —
/// returning the global / SG / HK PoP for split-horizon hosts like
/// xiaohongshu.com.
pub(crate) const BUILTIN_NAMESERVERS: &[&str] = &["tcp://119.29.29.29", "tcp://223.5.5.5"];

use std::borrow::Cow;
use std::net::{IpAddr, Ipv4Addr, Ipv6Addr};

/// Public Wi-Fi captive-portal or connectivity-check domain that must bypass
/// Fake-IP, resolve via the physical network's DHCP/system DNS (public
/// TCP/DoH upstreams are blocked before portal login completes), and connect
/// `DIRECT`.
#[derive(Debug, Clone, PartialEq, Eq)]
pub(crate) struct CaptivePortalDomain {
    pub(crate) domain: Cow<'static, str>,
    pub(crate) include_subdomains: bool,
}

/// Public Wi-Fi captive-portal IP or CIDR (e.g. WiFiDog / Ruijie virtual
/// gateway `1.2.3.4/32`) that must connect `DIRECT` directly without DNS
/// involvement.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub(crate) enum CaptivePortalIpCidr {
    V4(Ipv4Addr, u8),
    V6(Ipv6Addr, u8),
}

impl CaptivePortalIpCidr {
    pub(crate) const fn v4(octets: [u8; 4], prefix: u8) -> Self {
        let bits = u32::from_be_bytes(octets);
        let mask = if prefix == 0 {
            0
        } else {
            u32::MAX << (32 - prefix)
        };
        let [a, b, c, d] = (bits & mask).to_be_bytes();
        Self::V4(Ipv4Addr::new(a, b, c, d), prefix)
    }

    pub(crate) fn from_v4(ip: Ipv4Addr, prefix: u8) -> Option<Self> {
        if prefix == 0 || prefix > 32 {
            return None;
        }
        let mask = u32::MAX << (32 - prefix);
        let masked = Ipv4Addr::from(u32::from(ip) & mask);
        if masked.octets()[0] == 0
            || masked.is_loopback()
            || masked.is_multicast()
            || masked.is_broadcast()
        {
            return None;
        }
        Some(Self::V4(masked, prefix))
    }

    pub(crate) fn from_v6(ip: Ipv6Addr, prefix: u8) -> Option<Self> {
        if prefix == 0 || prefix > 128 {
            return None;
        }
        let mask = u128::MAX << (128 - prefix);
        let masked = Ipv6Addr::from(u128::from(ip) & mask);
        if masked.is_unspecified() || masked.is_loopback() || masked.is_multicast() {
            return None;
        }
        Some(Self::V6(masked, prefix))
    }

    pub(crate) fn parse_cidr(raw: &str, allow_v4: bool, allow_v6: bool) -> Option<Self> {
        let trimmed = raw.trim();
        let (addr_str, prefix_str) = match trimmed.split_once('/') {
            Some((addr, prefix)) => (addr.trim(), Some(prefix.trim())),
            None => (trimmed, None),
        };
        if allow_v4 && !addr_str.contains(':') {
            if let Ok(ip) = addr_str.parse::<Ipv4Addr>() {
                let prefix = match prefix_str {
                    Some(p) if !p.is_empty() && p.bytes().all(|b| b.is_ascii_digit()) => {
                        p.parse::<u8>().ok()?
                    }
                    Some(_) => return None,
                    None => 32,
                };
                return Self::from_v4(ip, prefix);
            }
        }
        if allow_v6 && addr_str.contains(':') && !addr_str.contains('.') {
            if let Ok(ip) = addr_str.parse::<Ipv6Addr>() {
                let prefix = match prefix_str {
                    Some(p) if !p.is_empty() && p.bytes().all(|b| b.is_ascii_digit()) => {
                        p.parse::<u8>().ok()?
                    }
                    Some(_) => return None,
                    None => 128,
                };
                return Self::from_v6(ip, prefix);
            }
        }
        None
    }

    #[cfg(test)]
    pub(crate) fn canonical(&self) -> String {
        match *self {
            Self::V4(ip, prefix) => format!("{ip}/{prefix}"),
            Self::V6(ip, prefix) => format!("{ip}/{prefix}"),
        }
    }

    pub(crate) fn direct_rule(&self) -> String {
        match *self {
            Self::V4(ip, prefix) => format!("IP-CIDR,{ip}/{prefix},DIRECT,no-resolve"),
            Self::V6(ip, prefix) => format!("IP-CIDR6,{ip}/{prefix},DIRECT,no-resolve"),
        }
    }

    pub(crate) fn contains(&self, ip: IpAddr) -> bool {
        match (*self, ip.to_canonical()) {
            (Self::V4(net, prefix), IpAddr::V4(addr)) => {
                let mask = u32::MAX << (32 - prefix);
                (u32::from(addr) & mask) == u32::from(net)
            }
            (Self::V6(net, prefix), IpAddr::V6(addr)) => {
                let mask = u128::MAX << (128 - prefix);
                (u128::from(addr) & mask) == u128::from(net)
            }
            _ => false,
        }
    }

    fn matches_rule(&self, raw: &str) -> bool {
        let mut parts = raw.split(',');
        let Some(kind) = parts.next().map(str::trim) else {
            return false;
        };
        let Some(payload) = parts.next().map(str::trim) else {
            return false;
        };
        match *self {
            Self::V4(_, _) if kind.eq_ignore_ascii_case("IP-CIDR") => {
                Self::parse_cidr(payload, true, false) == Some(*self)
            }
            Self::V6(_, _) if kind.eq_ignore_ascii_case("IP-CIDR6") => {
                Self::parse_cidr(payload, false, true) == Some(*self)
            }
            _ => false,
        }
    }
}

/// A parsed captive-portal bypass rule: either a domain (exact or suffix) or an
/// IP / CIDR gateway entry.
#[derive(Debug, Clone, PartialEq, Eq)]
pub(crate) enum CaptivePortalRule {
    Domain(CaptivePortalDomain),
    IpCidr(CaptivePortalIpCidr),
}

impl CaptivePortalRule {
    /// Parses a user-supplied captive-portal rule into a canonical entry.
    /// Accepts:
    /// - Exact host: `auth.wis.ruijie.com.cn` or `auth.wis.ruijie.com.cn:8080`
    /// - Suffix wildcard: `+.wiwide.com`, `*.wiwide.com`, `.wiwide.com`
    /// - IP / CIDR: `1.2.3.4`, `1.2.3.4:2060`, `1.2.3.4/32`, `10.10.0.0/16`,
    ///   `fd00::1`, `[fd00::1]:2060`, `fd00::/8`
    /// - Clash rule syntax: `DOMAIN,host[,DIRECT]`, `DOMAIN-SUFFIX,host[,DIRECT]`,
    ///   `IP-CIDR,cidr[,DIRECT[,no-resolve]]`, `IP-CIDR6,cidr[,DIRECT[,no-resolve]]`
    /// - HTTP(S) URL: `http://auth.wis.ruijie.com.cn/path`,
    ///   `http://1.2.3.4:2060/wifidog/auth?token=...`
    pub(crate) fn parse_rule(raw: &str) -> Option<Self> {
        let trimmed = raw.trim();
        if trimmed.is_empty() {
            return None;
        }
        if let Some((kind, rest)) = trimmed.split_once(',') {
            let kind = kind.trim();
            let payload = rest.split(',').next()?.trim();
            return if kind.eq_ignore_ascii_case("DOMAIN") {
                Some(Self::Domain(CaptivePortalDomain {
                    domain: Cow::Owned(normalize_domain_host(payload)?),
                    include_subdomains: false,
                }))
            } else if kind.eq_ignore_ascii_case("DOMAIN-SUFFIX") {
                Some(Self::Domain(CaptivePortalDomain {
                    domain: Cow::Owned(normalize_domain_host(payload)?),
                    include_subdomains: true,
                }))
            } else if kind.eq_ignore_ascii_case("IP-CIDR") {
                Some(Self::IpCidr(CaptivePortalIpCidr::parse_cidr(
                    payload, true, false,
                )?))
            } else if kind.eq_ignore_ascii_case("IP-CIDR6") {
                Some(Self::IpCidr(CaptivePortalIpCidr::parse_cidr(
                    payload, false, true,
                )?))
            } else {
                None
            };
        }

        if let Some(after_scheme) = strip_http_scheme(trimmed) {
            let authority = after_scheme
                .split(['/', '?', '#'])
                .next()
                .unwrap_or_default();
            let host_port = authority.rsplit('@').next().unwrap_or(authority);
            let host = strip_optional_port(host_port)?;
            return parse_host_or_ip(host);
        }

        if let Some(rest) = trimmed
            .strip_prefix("+.")
            .or_else(|| trimmed.strip_prefix("*."))
            .or_else(|| trimmed.strip_prefix('.'))
        {
            return Some(Self::Domain(CaptivePortalDomain {
                domain: Cow::Owned(normalize_domain_host(rest)?),
                include_subdomains: true,
            }));
        }

        if trimmed.contains('/') {
            return Some(Self::IpCidr(CaptivePortalIpCidr::parse_cidr(
                trimmed, true, true,
            )?));
        }

        let host = strip_optional_port(trimmed)?;
        parse_host_or_ip(host)
    }

    #[cfg(test)]
    pub(crate) fn canonical(&self) -> String {
        match self {
            Self::Domain(d) => d.dns_pattern(),
            Self::IpCidr(cidr) => cidr.canonical(),
        }
    }

    #[cfg(test)]
    pub(crate) fn direct_rule(&self) -> String {
        match self {
            Self::Domain(d) => d.direct_rule(),
            Self::IpCidr(cidr) => cidr.direct_rule(),
        }
    }
}

fn parse_host_or_ip(host: &str) -> Option<CaptivePortalRule> {
    if let Some(cidr) = CaptivePortalIpCidr::parse_cidr(host, true, true) {
        return Some(CaptivePortalRule::IpCidr(cidr));
    }
    let normalized = normalize_domain_host(host)?;
    Some(CaptivePortalRule::Domain(CaptivePortalDomain {
        domain: Cow::Owned(normalized),
        include_subdomains: false,
    }))
}

fn strip_optional_port(raw: &str) -> Option<&str> {
    if let Some(rest) = raw.strip_prefix('[') {
        let (host, after) = rest.split_once(']')?;
        if !host.contains(':') {
            return None;
        }
        if after.is_empty() {
            return Some(host);
        }
        let port = after.strip_prefix(':')?;
        validate_port(port)?;
        return Some(host);
    }
    // Single colon => host:port (bare IPv6 has >= 2 colons and no port).
    if let Some((host, port)) = raw.split_once(':') {
        if !port.contains(':') {
            validate_port(port)?;
            return Some(host);
        }
    }
    Some(raw)
}

fn validate_port(raw: &str) -> Option<u16> {
    if raw.is_empty() || !raw.bytes().all(|b| b.is_ascii_digit()) {
        return None;
    }
    raw.parse::<u16>().ok().filter(|&p| p > 0)
}

impl CaptivePortalDomain {
    const fn exact(domain: &'static str) -> Self {
        Self {
            domain: Cow::Borrowed(domain),
            include_subdomains: false,
        }
    }

    const fn suffix(domain: &'static str) -> Self {
        Self {
            domain: Cow::Borrowed(domain),
            include_subdomains: true,
        }
    }

    pub(crate) fn dns_pattern(&self) -> String {
        if self.include_subdomains {
            format!("+.{}", self.domain)
        } else {
            self.domain.to_string()
        }
    }

    pub(crate) fn direct_rule(&self) -> String {
        if self.include_subdomains {
            format!("DOMAIN-SUFFIX,{},DIRECT", self.domain)
        } else {
            format!("DOMAIN,{},DIRECT", self.domain)
        }
    }

    pub(crate) fn matches_host(&self, host: &str) -> bool {
        let host = host.trim_end_matches('.');
        let domain = self.domain.as_ref();
        if host.eq_ignore_ascii_case(domain) {
            return true;
        }
        if !self.include_subdomains {
            return false;
        }
        host.len() > domain.len()
            && host.as_bytes()[host.len() - domain.len() - 1] == b'.'
            && host[host.len() - domain.len()..].eq_ignore_ascii_case(domain)
    }

    fn matches_dns_key(&self, raw: &str) -> bool {
        let trimmed = raw.trim().trim_end_matches('.');
        let stripped = trimmed
            .strip_prefix("+.")
            .or_else(|| trimmed.strip_prefix("*."))
            .or_else(|| trimmed.strip_prefix('.'));
        let domain = self.domain.as_ref();
        if self.include_subdomains {
            stripped.unwrap_or(trimmed).eq_ignore_ascii_case(domain)
        } else {
            trimmed.eq_ignore_ascii_case(domain)
                || trimmed
                    .strip_prefix("+.")
                    .is_some_and(|rest| rest.eq_ignore_ascii_case(domain))
        }
    }

    fn matches_rule(&self, raw: &str) -> bool {
        let mut parts = raw.split(',');
        let Some(kind) = parts.next().map(str::trim) else {
            return false;
        };
        let Some(payload) = parts.next().map(|p| p.trim().trim_end_matches('.')) else {
            return false;
        };
        if !payload.eq_ignore_ascii_case(self.domain.as_ref()) {
            return false;
        }
        if self.include_subdomains {
            kind.eq_ignore_ascii_case("DOMAIN-SUFFIX")
        } else {
            kind.eq_ignore_ascii_case("DOMAIN") || kind.eq_ignore_ascii_case("DOMAIN-SUFFIX")
        }
    }
}

fn strip_http_scheme(raw: &str) -> Option<&str> {
    if raw.len() >= 7 && raw[..7].eq_ignore_ascii_case("http://") {
        Some(&raw[7..])
    } else if raw.len() >= 8 && raw[..8].eq_ignore_ascii_case("https://") {
        Some(&raw[8..])
    } else {
        None
    }
}

fn normalize_domain_host(raw: &str) -> Option<String> {
    let host = raw.trim().trim_end_matches('.');
    if host.is_empty() || host.len() > 253 || !host.contains('.') {
        return None;
    }
    if host.parse::<IpAddr>().is_ok() {
        return None;
    }
    let mut last_label = "";
    for label in host.split('.') {
        if label.is_empty() || label.len() > 63 {
            return None;
        }
        if label.starts_with('-') || label.ends_with('-') {
            return None;
        }
        if !label
            .bytes()
            .all(|b| b.is_ascii_alphanumeric() || b == b'-')
        {
            return None;
        }
        last_label = label;
    }
    if !last_label.bytes().any(|b| b.is_ascii_alphabetic()) {
        return None;
    }
    Some(host.to_ascii_lowercase())
}

/// Built-in public Wi-Fi captive-portal and China-reachable OEM connectivity
/// probe exemptions:
/// - Commercial Wi-Fi portals:
///   - `wiwide.com` / `wiwide.net`: WiWide (迈外迪), used by Starbucks China,
///     airports, malls, and chain venues (e.g. `wiportal.wiwide.com`).
///   - `auth.wis.ruijie.com.cn`: Ruijie WIS cloud Wi-Fi auth portal used by
///     hotels, campuses, and enterprises.
/// - OEM / OS captive-portal probes (reachable directly in China so pre-auth
///   HTTP 204 checks trigger the gateway's 302 portal redirect without
///   blocking on unreachable public DoH/TCP resolvers):
///   - vivo / iQOO (OriginOS / FuntouchOS): `wifi.vivo.com.cn`,
///     `wifi.vivo.com`, `connectivitycheck.vivo.com.cn`
///   - OPPO / OnePlus / Realme (ColorOS): `conn1.oppomobile.com`,
///     `conn2.oppomobile.com`, `conn1.coloros.com` .. `conn5.coloros.com`
///   - Xiaomi / HyperOS: `connect.rom.miui.com`
///   - Huawei / Honor: `connectivitycheck.platform.hicloud.com`,
///     `connectivitycheck.platform.hihonorcloud.com`
///   - Samsung China: `connectivity.samsung.com.cn`
///   - Apple: `captive.apple.com`
///
/// Google's `connectivitycheck.gstatic.com`, `clients3.google.com`,
/// `www.google.com`, and `www.gstatic.com` are deliberately excluded: forcing
/// them `DIRECT` would break Wi-Fi validation on Pixel/AOSP devices in China
/// or hijack static Google assets.
pub(crate) const CAPTIVE_PORTAL_DOMAINS: &[CaptivePortalDomain] = &[
    CaptivePortalDomain::suffix("wiwide.com"),
    CaptivePortalDomain::suffix("wiwide.net"),
    CaptivePortalDomain::exact("auth.wis.ruijie.com.cn"),
    CaptivePortalDomain::exact("wifi.vivo.com.cn"),
    CaptivePortalDomain::exact("wifi.vivo.com"),
    CaptivePortalDomain::exact("connectivitycheck.vivo.com.cn"),
    CaptivePortalDomain::exact("conn1.oppomobile.com"),
    CaptivePortalDomain::exact("conn2.oppomobile.com"),
    CaptivePortalDomain::exact("conn1.coloros.com"),
    CaptivePortalDomain::exact("conn2.coloros.com"),
    CaptivePortalDomain::exact("conn3.coloros.com"),
    CaptivePortalDomain::exact("conn4.coloros.com"),
    CaptivePortalDomain::exact("conn5.coloros.com"),
    CaptivePortalDomain::exact("connect.rom.miui.com"),
    CaptivePortalDomain::exact("connectivitycheck.platform.hicloud.com"),
    CaptivePortalDomain::exact("connectivitycheck.platform.hihonorcloud.com"),
    CaptivePortalDomain::exact("connectivity.samsung.com.cn"),
    CaptivePortalDomain::exact("captive.apple.com"),
];

/// Built-in virtual captive-portal gateway IPs that are public IP literals
/// intercepted locally by the Wi-Fi AP/AC (so they miss both domain rules and
/// RFC 1918 / GEOIP,CN rules):
/// - `1.2.3.4/32`: WiFiDog / Ruijie / commercial mall gateway callback address
///   (e.g. `http://1.2.3.4:2060/wifidog/auth?token=...`).
pub(crate) const CAPTIVE_PORTAL_IP_CIDRS: &[CaptivePortalIpCidr] =
    &[CaptivePortalIpCidr::v4([1, 2, 3, 4], 32)];

/// Effective captive-portal bypass configuration for an engine session:
/// on by default with [`CAPTIVE_PORTAL_DOMAINS`] and [`CAPTIVE_PORTAL_IP_CIDRS`],
/// optionally extended with user-configured custom domain or IP/CIDR rules.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct CaptivePortalPolicy {
    enabled: bool,
    domains: Vec<CaptivePortalDomain>,
    ip_cidrs: Vec<CaptivePortalIpCidr>,
}

impl Default for CaptivePortalPolicy {
    fn default() -> Self {
        Self::new(true, &[])
    }
}

impl CaptivePortalPolicy {
    pub fn new(enabled: bool, custom_rules: &[String]) -> Self {
        if !enabled {
            return Self::disabled();
        }
        let mut domains: Vec<CaptivePortalDomain> = CAPTIVE_PORTAL_DOMAINS.to_vec();
        let mut ip_cidrs: Vec<CaptivePortalIpCidr> = CAPTIVE_PORTAL_IP_CIDRS.to_vec();
        for raw in custom_rules {
            let Some(parsed) = CaptivePortalRule::parse_rule(raw) else {
                continue;
            };
            match parsed {
                CaptivePortalRule::Domain(entry) => {
                    let duplicate = domains.iter().any(|existing| {
                        existing.include_subdomains == entry.include_subdomains
                            && existing.domain.eq_ignore_ascii_case(entry.domain.as_ref())
                    });
                    if !duplicate {
                        domains.push(entry);
                    }
                }
                CaptivePortalRule::IpCidr(cidr) => {
                    if !ip_cidrs.contains(&cidr) {
                        ip_cidrs.push(cidr);
                    }
                }
            }
        }
        Self {
            enabled: true,
            domains,
            ip_cidrs,
        }
    }

    pub fn disabled() -> Self {
        Self {
            enabled: false,
            domains: Vec::new(),
            ip_cidrs: Vec::new(),
        }
    }

    pub fn is_enabled(&self) -> bool {
        self.enabled
    }

    pub(crate) fn domains(&self) -> &[CaptivePortalDomain] {
        &self.domains
    }

    pub(crate) fn ip_cidrs(&self) -> &[CaptivePortalIpCidr] {
        &self.ip_cidrs
    }

    pub(crate) fn matches_host(&self, host: &str) -> bool {
        self.enabled && self.domains.iter().any(|entry| entry.matches_host(host))
    }

    pub(crate) fn matches_ip(&self, ip: IpAddr) -> bool {
        self.enabled && self.ip_cidrs.iter().any(|cidr| cidr.contains(ip))
    }
}

/// Returns the active engine session's captive-portal policy, if any.
pub(crate) fn active_captive_portal() -> Option<std::sync::Arc<CaptivePortalPolicy>> {
    crate::CAPTIVE_PORTAL.read().clone()
}

/// Where the engine's DNS upstreams come from.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum DnsUpstreams {
    /// The profile's own `dns:` settings; the built-in pool fills in a
    /// missing `nameserver` / `default-nameserver`. Chosen by turning off
    /// Settings' "Built-in DNS" switch.
    Profile,
    /// The built-in pool only; the profile's `dns:` block is dropped. The
    /// default (Settings' "Built-in DNS" switch on): TCP-only, so a network
    /// that filters UDP/53 does not break it.
    Builtin,
}

/// The `dns:` block the engine runs with. `profile_dns` is the profile's
/// own block, if it has one.
///
/// The plumbing is fixed whoever picks the upstreams: the tun2socks UDP/53
/// intercept hands every in-TUN query straight to
/// `meow_dns::DnsServer::handle_query`, so this resolver — fake-IP mode on
/// the FFI's CIDR, no listen socket — is the single source of truth for
/// synthesis, reverse mapping, hosts and NXDOMAIN.
pub(crate) fn engine_dns_block(
    profile_dns: Option<serde_yaml::Value>,
    upstreams: DnsUpstreams,
    captive_portal: &CaptivePortalPolicy,
) -> serde_yaml::Mapping {
    let mut dns = match (upstreams, profile_dns) {
        (DnsUpstreams::Profile, Some(serde_yaml::Value::Mapping(dns))) => dns,
        _ => serde_yaml::Mapping::new(),
    };
    for (key, value) in [
        ("enable", serde_yaml::Value::from(true)),
        ("listen", "".into()),
        ("enhanced-mode", "fake-ip".into()),
        ("fake-ip-range", "28.0.0.0/8".into()),
    ] {
        dns.insert(key.into(), value);
    }
    let builtin =
        || serde_yaml::Value::Sequence(BUILTIN_NAMESERVERS.iter().map(|&ns| ns.into()).collect());
    // `default-nameserver` bootstraps hostname upstreams
    // (`tls://dns.alidns.com`). Without one, meow falls back to
    // /etc/resolv.conf, which Android does not have, and then to 1.1.1.1 /
    // 8.8.8.8 over UDP — unreliable from CN. The built-in pool is all IP
    // literals and never bootstraps; filling it in either way keeps a
    // profile without a `dns:` block identical under both `DnsUpstreams`.
    for key in ["nameserver", "default-nameserver"] {
        if !lists_anything(dns.get(key)) {
            dns.insert(key.into(), builtin());
        }
    }
    inject_captive_portal_dns(&mut dns, captive_portal);
    dns
}

/// Whether `dns.fake-ip-filter-mode` selects whitelist semantics (where adding
/// a domain to `fake-ip-filter` would force Fake-IP rather than bypass it).
fn is_fake_ip_whitelist(value: Option<&serde_yaml::Value>) -> bool {
    value
        .and_then(serde_yaml::Value::as_str)
        .is_some_and(|mode| {
            mode.eq_ignore_ascii_case("whitelist") || mode.eq_ignore_ascii_case("white-list")
        })
}

/// Ensures captive-portal domains bypass Fake-IP and resolve through Android's
/// physical-network `system` DNS ahead of any broad profile matcher
/// (`geosite:*` / `rule-set:*`), while preserving explicit user entries for the
/// same domain. No-op when `captive_portal` is disabled.
fn inject_captive_portal_dns(dns: &mut serde_yaml::Mapping, captive_portal: &CaptivePortalPolicy) {
    let domains = captive_portal.domains();
    if !captive_portal.is_enabled() || domains.is_empty() {
        return;
    }

    if !is_fake_ip_whitelist(dns.get("fake-ip-filter-mode")) {
        let key = serde_yaml::Value::String("fake-ip-filter".into());
        match dns.get_mut(&key) {
            None | Some(serde_yaml::Value::Null) => {
                let seq = domains
                    .iter()
                    .map(|entry| serde_yaml::Value::String(entry.dns_pattern()))
                    .collect();
                dns.insert(key, serde_yaml::Value::Sequence(seq));
            }
            Some(serde_yaml::Value::Sequence(seq)) => {
                for entry in domains {
                    let exists = seq
                        .iter()
                        .any(|v| v.as_str().is_some_and(|s| entry.matches_dns_key(s)));
                    if !exists {
                        seq.push(serde_yaml::Value::String(entry.dns_pattern()));
                    }
                }
            }
            Some(_) => {}
        }
    }

    let policy_key = serde_yaml::Value::String("nameserver-policy".into());
    match dns.get(&policy_key) {
        None | Some(serde_yaml::Value::Null) => {
            let mut map = serde_yaml::Mapping::new();
            for entry in domains {
                map.insert(
                    serde_yaml::Value::String(entry.dns_pattern()),
                    serde_yaml::Value::String("system".into()),
                );
            }
            dns.insert(policy_key, serde_yaml::Value::Mapping(map));
        }
        Some(serde_yaml::Value::Mapping(_)) => {
            if let Some(serde_yaml::Value::Mapping(existing)) = dns.remove(&policy_key) {
                let mut merged = serde_yaml::Mapping::new();
                for entry in domains {
                    let exists = existing
                        .keys()
                        .any(|k| k.as_str().is_some_and(|s| entry.matches_dns_key(s)));
                    if !exists {
                        merged.insert(
                            serde_yaml::Value::String(entry.dns_pattern()),
                            serde_yaml::Value::String("system".into()),
                        );
                    }
                }
                for (k, v) in existing {
                    merged.insert(k, v);
                }
                dns.insert(policy_key, serde_yaml::Value::Mapping(merged));
            }
        }
        Some(_) => {}
    }

    // When a profile configures `direct-nameserver` (which `DirectAdapter`
    // re-queries even after `fake-ip-filter` returned a real IP for TCP), let
    // it honor `nameserver-policy` unless the profile explicitly disabled it.
    let follow_key = serde_yaml::Value::String("direct-nameserver-follow-policy".into());
    if lists_anything(dns.get("direct-nameserver")) && !dns.contains_key(&follow_key) {
        dns.insert(follow_key, serde_yaml::Value::Bool(true));
    }
}

/// Prepends `DIRECT` rules for captive-portal domains and IP/CIDR gateways at
/// the top of `rules:` so broad `MATCH` / `RULE-SET` rules never send pre-auth
/// Wi-Fi portal traffic through a proxy. Skips any domain or CIDR the profile
/// already names.
fn prepend_captive_portal_rules(
    doc: &mut serde_yaml::Mapping,
    captive_portal: &CaptivePortalPolicy,
) {
    let domains = captive_portal.domains();
    let ip_cidrs = captive_portal.ip_cidrs();
    if !captive_portal.is_enabled() || (domains.is_empty() && ip_cidrs.is_empty()) {
        return;
    }
    let Some(serde_yaml::Value::Sequence(rules)) = doc.get_mut("rules") else {
        return;
    };
    let mut prefix = Vec::new();
    for entry in domains {
        let exists = rules
            .iter()
            .any(|v| v.as_str().is_some_and(|s| entry.matches_rule(s)));
        if !exists {
            prefix.push(serde_yaml::Value::String(entry.direct_rule()));
        }
    }
    for cidr in ip_cidrs {
        let exists = rules
            .iter()
            .any(|v| v.as_str().is_some_and(|s| cidr.matches_rule(s)));
        if !exists {
            prefix.push(serde_yaml::Value::String(cidr.direct_rule()));
        }
    }
    if !prefix.is_empty() {
        prefix.append(rules);
        *rules = prefix;
    }
}

/// Whether a nameserver-list key is set to something. A value that is not
/// a list is left for the config parser to reject.
fn lists_anything(value: Option<&serde_yaml::Value>) -> bool {
    match value {
        None | Some(serde_yaml::Value::Null) => false,
        Some(serde_yaml::Value::Sequence(list)) => !list.is_empty(),
        Some(_) => true,
    }
}

/// Strip the shorthand listener ports + explicit `listeners:` array +
/// `sniffer:` block from a raw config YAML, replace its `dns:` block with
/// [`engine_dns_block`], prepend captive-portal `DIRECT` rules (using the
/// default policy), default `connection-notes` to on, and write Settings' IPv6
/// switch into `ipv6:`. Operates on a generic `serde_yaml::Value` so
/// unmodelled top-level keys (`tun:`, `experimental:`, `profile:`, etc.)
/// round-trip unchanged.
#[cfg(test)]
pub fn strip_and_inject(yaml: &str, upstreams: DnsUpstreams, ipv6: bool) -> Result<String> {
    strip_and_inject_with_policy(yaml, upstreams, ipv6, &CaptivePortalPolicy::default())
}

/// [`strip_and_inject`] with an explicit [`CaptivePortalPolicy`].
pub fn strip_and_inject_with_policy(
    yaml: &str,
    upstreams: DnsUpstreams,
    ipv6: bool,
    captive_portal: &CaptivePortalPolicy,
) -> Result<String> {
    strip(yaml, upstreams, ipv6, captive_portal).map(|(stripped, _)| stripped)
}

/// [`strip_and_inject_with_policy`], also handing back the profile's own `dns:` block.
fn strip(
    yaml: &str,
    upstreams: DnsUpstreams,
    ipv6: bool,
    captive_portal: &CaptivePortalPolicy,
) -> Result<(String, Option<serde_yaml::Value>)> {
    let mut doc: serde_yaml::Value = serde_yaml::from_str(yaml).context("parsing config YAML")?;
    let mut profile_dns = None;
    if let serde_yaml::Value::Mapping(m) = &mut doc {
        profile_dns = m.remove("dns");
        for key in [
            "port",
            "socks-port",
            "mixed-port",
            "tproxy-port",
            "listeners",
            "sniffer",
            // The app pins the API server to 127.0.0.1:9090 via
            // nativeStartEngine, so the user's value is never used — and
            // mihomo-style shorthand like `external-controller: :9090`
            // fails meow-config's strict address parse since v0.20.
            // `secret:` stays: it is what an on-device dashboard
            // authenticates with (see `api_secret`).
            "external-controller",
            "external-controller-tls",
        ] {
            m.remove(serde_yaml::Value::String(key.to_string()));
        }
        m.insert(
            serde_yaml::Value::String("dns".into()),
            serde_yaml::Value::Mapping(engine_dns_block(
                profile_dns.clone(),
                upstreams,
                captive_portal,
            )),
        );
        prepend_captive_portal_rules(m, captive_portal);
        // In the YAML rather than only on the tunnel: the API's config
        // rebuilds re-read the flag from the raw config they apply.
        let notes = serde_yaml::Value::String("connection-notes".into());
        if !m.contains_key(&notes) {
            m.insert(notes, serde_yaml::Value::Bool(true));
        }
        // Settings' IPv6 switch, over the profile's. Off by default: a
        // subscription that sets `ipv6: true` must not put an IPv6 address
        // on the TUN. The engine's `ipv6` also drops AAAA answers; the TUN
        // address is what stops an app that brings its own IPv6 literal.
        m.insert(
            serde_yaml::Value::String("ipv6".into()),
            serde_yaml::Value::Bool(ipv6),
        );
    }
    let stripped = serde_yaml::to_string(&doc).context("serializing stripped config YAML")?;
    Ok((stripped, profile_dns))
}

/// The secret the API server runs with: the profile's `secret:` when it sets
/// one, so an on-device dashboard keeps the credential its user chose, else
/// `minted`, the random one `MeowInstance` generated for this start. Without
/// a secret any app on the device could read `/connections` and drive the
/// engine through 127.0.0.1.
pub fn api_secret(profile: Option<String>, minted: Option<String>) -> Option<String> {
    profile
        .filter(|s| !s.is_empty())
        .or(minted.filter(|s| !s.is_empty()))
}

/// Whether the VPN carries IPv6, from the loaded config's top-level `ipv6:`.
/// [`strip`] writes Settings' switch there before the load, and that switch
/// defaults to off, so this is the switch once a session has started. An
/// unset key still means on, as in mihomo, for a config that skipped the
/// strip. The engine's `ipv6` only filters AAAA answers: an app that brings
/// its own IPv6 address (HTTPDNS, a cached literal) would still reach DIRECT
/// over IPv6 through a TUN that routes `::/0`, which is why the VPN omits
/// that route when this is false.
pub fn tun_ipv6(raw_ipv6: Option<bool>) -> bool {
    raw_ipv6.unwrap_or(true)
}

/// The profile's `logbook.enable`, on unless it says otherwise — also when
/// the YAML does not parse, so the failed load is recorded.
pub fn logbook_enabled(yaml: &str) -> bool {
    #[derive(serde::Deserialize)]
    struct Profile {
        logbook: Option<meow_config::raw::RawLogbook>,
    }
    let logbook = serde_yaml::from_str::<Profile>(yaml)
        .ok()
        .and_then(|profile| profile.logbook);
    meow_config::raw::RawLogbook::enabled(logbook.as_ref())
}

/// The profile's `traffic-ledger:` — on, with hosts, unless it says
/// otherwise; also when the YAML does not parse.
pub fn traffic_ledger(yaml: &str) -> (bool, meow_common::traffic_ledger::Options) {
    #[derive(serde::Deserialize)]
    struct Profile {
        #[serde(rename = "traffic-ledger")]
        traffic_ledger: Option<meow_config::raw::RawTrafficLedger>,
    }
    let ledger = serde_yaml::from_str::<Profile>(yaml)
        .ok()
        .and_then(|profile| profile.traffic_ledger);
    (
        meow_config::raw::RawTrafficLedger::enabled(ledger.as_ref()),
        meow_config::raw::RawTrafficLedger::options(ledger.as_ref()),
    )
}

/// A loaded config, with what a live DNS switch (`live_dns`) rebuilds from.
#[derive(Debug)]
pub struct Loaded<T> {
    pub config: T,
    /// The profile's own `dns:` block, as it was before the strip.
    pub profile_dns: Option<serde_yaml::Value>,
    /// What the config runs on: `Builtin` also when the profile's own DNS
    /// failed to set up.
    pub upstreams: DnsUpstreams,
}

/// Strip `yaml` and hand it to `load`: first with the profile's DNS
/// upstreams, then — when that fails and the profile's `dns:` block made a
/// difference — with the built-in pool. Upstreams are set up while the
/// config loads, so a DoT hostname the bootstrap servers cannot resolve
/// would otherwise keep the engine from starting at all. When both loads
/// fail, the first error is returned: it is the one the profile caused.
pub async fn load_with_dns_fallback<T, F, Fut>(yaml: &str, ipv6: bool, load: F) -> Result<Loaded<T>>
where
    F: Fn(String) -> Fut,
    Fut: std::future::Future<Output = Result<T>>,
{
    load_with_dns_fallback_with_policy(yaml, ipv6, &CaptivePortalPolicy::default(), load).await
}

/// [`load_with_dns_fallback`] with an explicit [`CaptivePortalPolicy`].
pub async fn load_with_dns_fallback_with_policy<T, F, Fut>(
    yaml: &str,
    ipv6: bool,
    captive_portal: &CaptivePortalPolicy,
    load: F,
) -> Result<Loaded<T>>
where
    F: Fn(String) -> Fut,
    Fut: std::future::Future<Output = Result<T>>,
{
    let (profile, profile_dns) = strip(yaml, DnsUpstreams::Profile, ipv6, captive_portal)?;
    let builtin = strip_and_inject_with_policy(yaml, DnsUpstreams::Builtin, ipv6, captive_portal)?;
    let fallback = profile != builtin;
    let (config, upstreams) = match load(profile).await {
        Ok(config) => (config, DnsUpstreams::Profile),
        Err(e) if fallback => {
            tracing::warn!("config: the profile's DNS failed ({e:#}); using the built-in DNS");
            (load(builtin).await.map_err(|_| e)?, DnsUpstreams::Builtin)
        }
        Err(e) => return Err(e),
    };
    Ok(Loaded {
        config,
        profile_dns,
        upstreams,
    })
}

/// RAII handle that removes a file on drop. Used so the sibling
/// `config.yaml.android-stripped.yaml` we hand to `load_config` never
/// survives past the load call — including on `?` early-returns, panics,
/// and profile-swap failures.
struct TempFileGuard(PathBuf);

impl Drop for TempFileGuard {
    fn drop(&mut self) {
        let _ = std::fs::remove_file(&self.0);
    }
}

/// Read `config_path`, strip it for `upstreams` (with the profile's, see
/// [`load_with_dns_fallback`]), and hand a sibling
/// `config.yaml.android-stripped.yaml` to `load_config`. The sibling
/// placement is deliberate: `load_config` uses `path.parent()` as the
/// rule-/proxy-provider `cache_dir`, so colocating with the original keeps
/// rule-provider cache files in the home dir. Using `load_config_from_str`
/// would silently disable that caching.
pub async fn load_stripped_config(
    config_path: &str,
    upstreams: DnsUpstreams,
    ipv6: bool,
    captive_portal: &CaptivePortalPolicy,
) -> Result<Loaded<Config>> {
    let original = std::fs::read_to_string(config_path)
        .with_context(|| format!("reading config from {config_path}"))?;
    let stripped_path = sibling_stripped_path(config_path);
    // Boxed so the loader's large future lives on the heap: unoptimised
    // builds copy a future through the stack at every async layer above it,
    // and the engine starts on a Java thread with a 1 MB stack.
    let load = |stripped: String| {
        let stripped_path = stripped_path.clone();
        Box::pin(async move {
            std::fs::write(&stripped_path, stripped).with_context(|| {
                format!("writing stripped config to {}", stripped_path.display())
            })?;
            let _guard = TempFileGuard(stripped_path.clone());
            load_config(stripped_path.to_str().expect("utf-8 path")).await
        })
    };
    match upstreams {
        DnsUpstreams::Profile => {
            load_with_dns_fallback_with_policy(&original, ipv6, captive_portal, load).await
        }
        DnsUpstreams::Builtin => {
            let (stripped, profile_dns) = strip(&original, upstreams, ipv6, captive_portal)?;
            Ok(Loaded {
                config: load(stripped).await?,
                profile_dns,
                upstreams,
            })
        }
    }
}

/// Validate with the same provider directory used when the profile starts.
/// The config text stays in memory; do not overwrite the running profile.
pub async fn validate_config(original: &str, home: &Path) -> Result<Loaded<Config>> {
    load_with_dns_fallback(original, false, |stripped| {
        let home = home.to_path_buf();
        Box::pin(async move {
            let raw = meow_config::parse_raw_yaml(&stripped)?;
            meow_config::build_config(raw, Some(&home)).await
        })
    })
    .await
}

/// The file [`load_stripped_config`] hands to `load_config`. A rebuild
/// passes it on too: it picks the provider cache dir, and with it the
/// fake-IP store file.
pub fn sibling_stripped_path(config_path: &str) -> PathBuf {
    Path::new(config_path).with_extension("android-stripped.yaml")
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::sync::atomic::{AtomicUsize, Ordering};

    fn dns_of(stripped: &str) -> serde_yaml::Mapping {
        let doc: serde_yaml::Value = serde_yaml::from_str(stripped).unwrap();
        doc["dns"].as_mapping().cloned().expect("dns block")
    }

    fn list<S: AsRef<str>>(items: &[S]) -> serde_yaml::Value {
        serde_yaml::Value::Sequence(items.iter().map(|s| s.as_ref().into()).collect())
    }

    const PROFILE: &str = "\
mixed-port: 7890
external-controller: :9090
mode: rule
dns:
  enable: false
  listen: 0.0.0.0:53
  enhanced-mode: redir-host
  fake-ip-range: 198.18.0.1/16
  default-nameserver: [223.5.5.5]
  nameserver: [tls://dns.alidns.com]
  fallback: [tls://8.8.8.8]
  fake-ip-filter: ['*.local']
rules:
  - MATCH,DIRECT
";

    fn captive_portal_patterns() -> Vec<String> {
        CAPTIVE_PORTAL_DOMAINS
            .iter()
            .map(CaptivePortalDomain::dns_pattern)
            .collect()
    }

    fn captive_portal_rules() -> Vec<String> {
        CAPTIVE_PORTAL_DOMAINS
            .iter()
            .map(CaptivePortalDomain::direct_rule)
            .chain(
                CAPTIVE_PORTAL_IP_CIDRS
                    .iter()
                    .map(CaptivePortalIpCidr::direct_rule),
            )
            .collect()
    }

    #[test]
    fn profile_keeps_its_upstreams_on_pinned_plumbing() {
        let stripped = strip_and_inject(PROFILE, DnsUpstreams::Profile, false).unwrap();
        let dns = dns_of(&stripped);
        assert_eq!(dns["enable"], serde_yaml::Value::from(true));
        assert_eq!(dns["listen"], serde_yaml::Value::from(""));
        assert_eq!(dns["enhanced-mode"], serde_yaml::Value::from("fake-ip"));
        assert_eq!(dns["fake-ip-range"], serde_yaml::Value::from("28.0.0.0/8"));
        assert_eq!(dns["nameserver"], list(&["tls://dns.alidns.com"]));
        assert_eq!(dns["default-nameserver"], list(&["223.5.5.5"]));
        assert_eq!(dns["fallback"], list(&["tls://8.8.8.8"]));
        let mut expected_filter = vec!["*.local".to_string()];
        expected_filter.extend(captive_portal_patterns());
        assert_eq!(dns["fake-ip-filter"], list(&expected_filter));
        let policy = dns["nameserver-policy"]
            .as_mapping()
            .expect("nameserver-policy mapping");
        for pat in captive_portal_patterns() {
            assert_eq!(policy[pat.as_str()], serde_yaml::Value::from("system"));
        }

        let doc: serde_yaml::Value = serde_yaml::from_str(&stripped).unwrap();
        assert!(doc.get("mixed-port").is_none());
        assert!(doc.get("external-controller").is_none());
        assert_eq!(doc["mode"], serde_yaml::Value::from("rule"));
        let mut expected_rules = captive_portal_rules();
        expected_rules.push("MATCH,DIRECT".to_string());
        assert_eq!(doc["rules"], list(&expected_rules));
    }

    #[test]
    fn profile_without_upstreams_runs_on_the_builtin_pool() {
        for yaml in [
            "dns:\n  nameserver: []\n  fake-ip-filter: ['*.lan']\n",
            "dns:\n  nameserver:\n",
            "mode: rule\n",
            "dns: off\n",
        ] {
            let dns = dns_of(&strip_and_inject(yaml, DnsUpstreams::Profile, false).unwrap());
            assert_eq!(dns["nameserver"], list(BUILTIN_NAMESERVERS), "{yaml}");
            assert_eq!(
                dns["default-nameserver"],
                list(BUILTIN_NAMESERVERS),
                "{yaml}"
            );
            assert_eq!(
                dns["enhanced-mode"],
                serde_yaml::Value::from("fake-ip"),
                "{yaml}"
            );
        }
        let dns = dns_of(
            &strip_and_inject(
                "dns:\n  nameserver: []\n  fake-ip-filter: ['*.lan']\n",
                DnsUpstreams::Profile,
                false,
            )
            .unwrap(),
        );
        let mut expected_filter = vec!["*.lan".to_string()];
        expected_filter.extend(captive_portal_patterns());
        assert_eq!(dns["fake-ip-filter"], list(&expected_filter));
    }

    #[test]
    fn builtin_drops_the_profile_dns_block() {
        let dns = dns_of(&strip_and_inject(PROFILE, DnsUpstreams::Builtin, false).unwrap());
        let keys: Vec<_> = dns.keys().filter_map(serde_yaml::Value::as_str).collect();
        assert_eq!(
            keys,
            [
                "enable",
                "listen",
                "enhanced-mode",
                "fake-ip-range",
                "nameserver",
                "default-nameserver",
                "fake-ip-filter",
                "nameserver-policy",
            ]
        );
        assert_eq!(dns["nameserver"], list(BUILTIN_NAMESERVERS));
        assert_eq!(dns["default-nameserver"], list(BUILTIN_NAMESERVERS));
        assert_eq!(dns["fake-ip-filter"], list(&captive_portal_patterns()));
        let policy = dns["nameserver-policy"]
            .as_mapping()
            .expect("nameserver-policy mapping");
        for pat in captive_portal_patterns() {
            assert_eq!(policy[pat.as_str()], serde_yaml::Value::from("system"));
        }
    }

    #[test]
    fn connection_notes_default_on_but_the_profile_wins() {
        let notes = |yaml: &str, upstreams| {
            let doc: serde_yaml::Value =
                serde_yaml::from_str(&strip_and_inject(yaml, upstreams, false).unwrap()).unwrap();
            doc.get("connection-notes")
                .and_then(serde_yaml::Value::as_bool)
        };
        for upstreams in [DnsUpstreams::Profile, DnsUpstreams::Builtin] {
            assert_eq!(notes(PROFILE, upstreams), Some(true));
            assert_eq!(notes("connection-notes: false\n", upstreams), Some(false));
        }
    }

    #[test]
    fn the_profile_secret_survives_the_strip() {
        let doc: serde_yaml::Value = serde_yaml::from_str(
            &strip_and_inject(
                "secret: hunter2\nexternal-controller: :9090\n",
                DnsUpstreams::Profile,
                false,
            )
            .unwrap(),
        )
        .unwrap();
        assert_eq!(doc["secret"].as_str(), Some("hunter2"));
        assert!(doc.get("external-controller").is_none());
    }

    #[test]
    fn the_profile_secret_wins_else_the_minted_one() {
        let s = |v: &str| Some(v.to_string());
        assert_eq!(api_secret(s("mine"), s("minted")), s("mine"));
        assert_eq!(api_secret(None, s("minted")), s("minted"));
        assert_eq!(api_secret(s(""), s("minted")), s("minted"));
        assert_eq!(api_secret(None, s("")), None);
        assert_eq!(api_secret(None, None), None);
    }

    #[test]
    fn the_traffic_ledger_is_on_with_hosts_unless_the_profile_says_otherwise() {
        assert_eq!(
            traffic_ledger("rules: ['MATCH,DIRECT']\n"),
            (true, Default::default())
        );
        let (enable, options) = traffic_ledger("traffic-ledger:\n  hosts: false\n");
        assert!(enable && !options.hosts);
        assert!(!traffic_ledger("traffic-ledger: {enable: false}\n").0);
        assert!(traffic_ledger("proxies: [\n").0, "an unparsable profile");
    }

    #[test]
    fn the_logbook_is_on_unless_the_profile_turns_it_off() {
        assert!(logbook_enabled("rules: ['MATCH,DIRECT']\n"));
        assert!(logbook_enabled("logbook: {}\n"));
        assert!(logbook_enabled("logbook:\n  enable: true\n"));
        assert!(!logbook_enabled("mode: rule\nlogbook:\n  enable: false\n"));
        assert!(logbook_enabled("proxies: [\n"), "an unparsable profile");
    }

    #[tokio::test]
    async fn the_engine_records_notes_for_a_stripped_profile() {
        let stripped =
            strip_and_inject("rules: ['MATCH,DIRECT']\n", DnsUpstreams::Builtin, false).unwrap();
        let config = meow_config::load_config_from_str(&stripped).await.unwrap();
        assert!(config.general.connection_notes);
    }

    #[tokio::test]
    async fn the_settings_switch_overwrites_the_profile_ipv6() {
        for (profile, enabled, want) in [
            ("ipv6: true\n", false, false),
            ("ipv6: false\n", true, true),
            ("", false, false),
            ("ipv6: yes-please\n", true, true),
        ] {
            let yaml = format!("{profile}rules: ['MATCH,DIRECT']\n");
            let stripped = strip_and_inject(&yaml, DnsUpstreams::Builtin, enabled).unwrap();
            let config = meow_config::load_config_from_str(&stripped).await.unwrap();
            assert_eq!(
                tun_ipv6(config.raw.ipv6),
                want,
                "{profile:?} enabled={enabled}"
            );
        }
    }

    #[tokio::test]
    async fn a_profile_whose_dns_loads_runs_on_it() {
        let calls = AtomicUsize::new(0);
        let loaded = load_with_dns_fallback(PROFILE, false, |stripped| {
            calls.fetch_add(1, Ordering::SeqCst);
            async move { Ok(stripped) }
        })
        .await
        .unwrap();
        assert_eq!(
            dns_of(&loaded.config)["nameserver"],
            list(&["tls://dns.alidns.com"])
        );
        assert_eq!(loaded.upstreams, DnsUpstreams::Profile);
        assert_eq!(calls.load(Ordering::SeqCst), 1);
    }

    #[tokio::test]
    async fn profile_dns_that_cannot_be_set_up_falls_back_to_builtin() {
        let calls = AtomicUsize::new(0);
        let loaded = load_with_dns_fallback(PROFILE, false, |stripped| {
            calls.fetch_add(1, Ordering::SeqCst);
            async move {
                if stripped.contains("dns.alidns.com") {
                    anyhow::bail!("cannot resolve 'dns.alidns.com' via bootstrap nameserver");
                }
                Ok(stripped)
            }
        })
        .await
        .unwrap();
        let dns = dns_of(&loaded.config);
        assert_eq!(dns["nameserver"], list(BUILTIN_NAMESERVERS));
        // Profile's own `*.local` is dropped on fallback while built-in
        // captive-portal exemptions stay active.
        assert_eq!(dns["fake-ip-filter"], list(&captive_portal_patterns()));
        assert_eq!(loaded.upstreams, DnsUpstreams::Builtin);
        // Kept for a later switch back to it.
        let profile_dns = loaded.profile_dns.expect("the profile's dns block");
        assert_eq!(profile_dns["nameserver"], list(&["tls://dns.alidns.com"]));
        assert_eq!(calls.load(Ordering::SeqCst), 2);
    }

    #[tokio::test]
    async fn a_profile_that_fails_either_way_reports_its_own_error() {
        let calls = AtomicUsize::new(0);
        let loaded: Result<Loaded<()>> = load_with_dns_fallback(PROFILE, false, |s| {
            calls.fetch_add(1, Ordering::SeqCst);
            async move {
                if s.contains("dns.alidns.com") {
                    anyhow::bail!("profile error");
                }
                anyhow::bail!("builtin error")
            }
        })
        .await;
        assert_eq!(loaded.unwrap_err().to_string(), "profile error");
        assert_eq!(calls.load(Ordering::SeqCst), 2);
    }

    #[tokio::test]
    async fn a_profile_without_dns_loads_once() {
        let calls = AtomicUsize::new(0);
        let loaded: Result<Loaded<()>> =
            load_with_dns_fallback("rules: ['MATCH,DIRECT']\n", false, |_| {
                calls.fetch_add(1, Ordering::SeqCst);
                async { anyhow::bail!("bad proxies") }
            })
            .await;
        assert_eq!(loaded.unwrap_err().to_string(), "bad proxies");
        assert_eq!(calls.load(Ordering::SeqCst), 1);
    }

    #[test]
    fn captive_portal_domain_matching_handles_subdomains_and_exact_hosts() {
        let policy = CaptivePortalPolicy::default();
        for matched in [
            "wiwide.com",
            "wiwide.com.",
            "WIPORTAL.WIWIDE.COM",
            "a.b.wiwide.net",
            "wiwide.net",
            "auth.wis.ruijie.com.cn",
            "AUTH.WIS.RUIJIE.COM.CN.",
            "wifi.vivo.com.cn",
            "wifi.vivo.com",
            "connectivitycheck.vivo.com.cn",
            "conn1.oppomobile.com",
            "conn2.oppomobile.com",
            "conn1.coloros.com",
            "conn2.coloros.com",
            "conn3.coloros.com",
            "conn4.coloros.com",
            "conn5.coloros.com",
            "connect.rom.miui.com",
            "connectivitycheck.platform.hicloud.com",
            "connectivitycheck.platform.hihonorcloud.com",
            "connectivity.samsung.com.cn",
            "captive.apple.com",
        ] {
            assert!(policy.matches_host(matched), "should match {matched}");
        }
        for unmatched in [
            "evilwiwide.com",
            "wiwide.com.evil.test",
            "other.wis.ruijie.com.cn",
            "sub.auth.wis.ruijie.com.cn",
            "ruijie.com.cn",
            "sub.connect.rom.miui.com",
            "sub.wifi.vivo.com.cn",
            "sub.connectivitycheck.vivo.com.cn",
            "sub.conn1.coloros.com",
            "sub.captive.apple.com",
            "connectivitycheck.gstatic.com",
            "clients3.google.com",
            "www.google.com",
            "www.gstatic.com",
            "example.com",
        ] {
            assert!(
                !policy.matches_host(unmatched),
                "must not match {unmatched}"
            );
        }
    }

    #[test]
    fn captive_portal_parse_rule_supports_domains_ips_cidrs_urls_and_clash_rules() {
        assert_eq!(
            CaptivePortalRule::parse_rule("portal.hotel.cn").map(|r| r.canonical()),
            Some("portal.hotel.cn".to_string())
        );
        assert_eq!(
            CaptivePortalRule::parse_rule("portal.hotel.cn:8080").map(|r| r.canonical()),
            Some("portal.hotel.cn".to_string())
        );
        assert_eq!(
            CaptivePortalRule::parse_rule("+.hotel.cn").map(|r| r.canonical()),
            Some("+.hotel.cn".to_string())
        );
        assert_eq!(
            CaptivePortalRule::parse_rule("*.hotel.cn").map(|r| r.canonical()),
            Some("+.hotel.cn".to_string())
        );
        assert_eq!(
            CaptivePortalRule::parse_rule(".hotel.cn").map(|r| r.canonical()),
            Some("+.hotel.cn".to_string())
        );
        assert_eq!(
            CaptivePortalRule::parse_rule("http://Auth.Hotel.CN:8080/login?x=1")
                .map(|r| r.canonical()),
            Some("auth.hotel.cn".to_string())
        );
        assert_eq!(
            CaptivePortalRule::parse_rule("DOMAIN,Auth.Hotel.CN,DIRECT").map(|r| r.direct_rule()),
            Some("DOMAIN,auth.hotel.cn,DIRECT".to_string())
        );
        assert_eq!(
            CaptivePortalRule::parse_rule("DOMAIN-SUFFIX,Hotel.CN,DIRECT").map(|r| r.direct_rule()),
            Some("DOMAIN-SUFFIX,hotel.cn,DIRECT".to_string())
        );

        // IPv4 / IPv6 / CIDR / IP:port / HTTP(S) IP URL / IP-CIDR / IP-CIDR6
        assert_eq!(
            CaptivePortalRule::parse_rule("1.2.3.4").map(|r| r.canonical()),
            Some("1.2.3.4/32".to_string())
        );
        assert_eq!(
            CaptivePortalRule::parse_rule("1.2.3.4:2060").map(|r| r.canonical()),
            Some("1.2.3.4/32".to_string())
        );
        assert_eq!(
            CaptivePortalRule::parse_rule("http://1.2.3.4:2060/wifidog/auth?token=abc")
                .map(|r| r.canonical()),
            Some("1.2.3.4/32".to_string())
        );
        assert_eq!(
            CaptivePortalRule::parse_rule("10.10.5.6/16").map(|r| r.canonical()),
            Some("10.10.0.0/16".to_string())
        );
        assert_eq!(
            CaptivePortalRule::parse_rule("IP-CIDR,10.10.5.6/16,DIRECT,no-resolve")
                .map(|r| r.direct_rule()),
            Some("IP-CIDR,10.10.0.0/16,DIRECT,no-resolve".to_string())
        );
        assert_eq!(
            CaptivePortalRule::parse_rule("IP-CIDR,1.2.3.4,DIRECT").map(|r| r.canonical()),
            Some("1.2.3.4/32".to_string())
        );
        assert_eq!(
            CaptivePortalRule::parse_rule("FD00:0000:0000:0000::1").map(|r| r.canonical()),
            Some("fd00::1/128".to_string())
        );
        assert_eq!(
            CaptivePortalRule::parse_rule("[fd00::1]:2060").map(|r| r.canonical()),
            Some("fd00::1/128".to_string())
        );
        assert_eq!(
            CaptivePortalRule::parse_rule("http://[fd00::1]:2060/wifidog/auth")
                .map(|r| r.canonical()),
            Some("fd00::1/128".to_string())
        );
        assert_eq!(
            CaptivePortalRule::parse_rule("IP-CIDR6,fd00::1/64,DIRECT,no-resolve")
                .map(|r| r.direct_rule()),
            Some("IP-CIDR6,fd00::/64,DIRECT,no-resolve".to_string())
        );

        for invalid in [
            "",
            "   ",
            "localhost",
            "+.",
            "*.invalid_host.com",
            "-bad.example.com",
            "bad-.example.com",
            "DOMAIN-KEYWORD,portal,DIRECT",
            "0.0.0.0",
            "0.0.0.0/0",
            "0.1.2.3/32",
            "127.0.0.1",
            "127.1.2.3/24",
            "224.0.0.1",
            "255.255.255.255",
            "1.2.3.4/0",
            "1.2.3.4/33",
            "1.2.3.4/+32",
            "1.2.3.4:0",
            "1.2.3.4:abc",
            "999.1.1.1",
            "::/0",
            "::",
            "::1",
            "ff02::1",
            "::ffff:1.2.3.4",
            "fd00::1/129",
            "[1.2.3.4]:2060",
            "[example.com]:80",
            "IP-CIDR,fd00::/8,DIRECT",
            "IP-CIDR6,1.2.3.4/32,DIRECT",
            "DOMAIN,1.2.3.4,DIRECT",
            "DOMAIN-SUFFIX,1.2.3.4,DIRECT",
        ] {
            assert_eq!(
                CaptivePortalRule::parse_rule(invalid),
                None,
                "must reject {invalid:?}"
            );
        }
    }

    #[test]
    fn disabled_captive_portal_policy_injects_nothing() {
        let yaml = "\
dns:
  nameserver: [223.5.5.5]
  direct-nameserver: [223.5.5.5]
  fake-ip-filter: ['*.local']
rules:
  - MATCH,REJECT
";
        let stripped = strip_and_inject_with_policy(
            yaml,
            DnsUpstreams::Profile,
            false,
            &CaptivePortalPolicy::disabled(),
        )
        .unwrap();
        let dns = dns_of(&stripped);
        assert_eq!(dns["fake-ip-filter"], list(&["*.local"]));
        assert!(dns.get("nameserver-policy").is_none());
        assert!(dns.get("direct-nameserver-follow-policy").is_none());
        let doc: serde_yaml::Value = serde_yaml::from_str(&stripped).unwrap();
        assert_eq!(doc["rules"], list(&["MATCH,REJECT"]));
        assert!(!CaptivePortalPolicy::disabled().matches_host("wiportal.wiwide.com"));
        assert!(!CaptivePortalPolicy::disabled().matches_ip("1.2.3.4".parse().unwrap()));
    }

    #[test]
    fn captive_portal_dns_prepends_policy_respects_overrides_and_whitelist_mode() {
        let yaml = "\
dns:
  nameserver: [https://dns.alidns.com/dns-query]
  direct-nameserver: [223.5.5.5]
  fake-ip-filter-mode: whitelist
  fake-ip-filter: ['+.example.com']
  nameserver-policy:
    'geosite:cn': '223.5.5.5'
    '*.wiwide.com': '114.114.114.114'
rules:
  - DOMAIN-SUFFIX,wiwide.com,DIRECT
  - IP-CIDR,1.2.3.4/32,DIRECT,no-resolve
  - MATCH,REJECT
";
        let stripped = strip_and_inject(yaml, DnsUpstreams::Profile, false).unwrap();
        let dns = dns_of(&stripped);

        // Whitelist mode: never add captive portals to fake-ip-filter (that
        // would force Fake-IP onto them).
        assert_eq!(dns["fake-ip-filter"], list(&["+.example.com"]));

        // Policy keys not overridden by the user are prepended ahead of broad
        // matcher arms like `geosite:cn`, while the user's explicit
        // `*.wiwide.com` entry is preserved untouched. IP-CIDR entries are
        // never injected into DNS policy.
        let policy = dns["nameserver-policy"].as_mapping().unwrap();
        let keys: Vec<String> = policy
            .keys()
            .filter_map(serde_yaml::Value::as_str)
            .map(str::to_string)
            .collect();
        let mut expected_keys: Vec<String> = captive_portal_patterns()
            .into_iter()
            .filter(|p| p != "+.wiwide.com")
            .collect();
        expected_keys.push("geosite:cn".to_string());
        expected_keys.push("*.wiwide.com".to_string());
        assert_eq!(keys, expected_keys);
        for pat in captive_portal_patterns()
            .into_iter()
            .filter(|p| p != "+.wiwide.com")
        {
            assert_eq!(policy[pat.as_str()], serde_yaml::Value::from("system"));
        }
        assert_eq!(
            policy["*.wiwide.com"],
            serde_yaml::Value::from("114.114.114.114")
        );
        assert_eq!(
            dns["direct-nameserver-follow-policy"],
            serde_yaml::Value::Bool(true)
        );

        // Existing `DOMAIN-SUFFIX,wiwide.com,DIRECT` and
        // `IP-CIDR,1.2.3.4/32,DIRECT,no-resolve` are not duplicated.
        let doc: serde_yaml::Value = serde_yaml::from_str(&stripped).unwrap();
        let mut expected_rules: Vec<String> = captive_portal_rules()
            .into_iter()
            .filter(|r| {
                r != "DOMAIN-SUFFIX,wiwide.com,DIRECT"
                    && r != "IP-CIDR,1.2.3.4/32,DIRECT,no-resolve"
            })
            .collect();
        expected_rules.push("DOMAIN-SUFFIX,wiwide.com,DIRECT".to_string());
        expected_rules.push("IP-CIDR,1.2.3.4/32,DIRECT,no-resolve".to_string());
        expected_rules.push("MATCH,REJECT".to_string());
        assert_eq!(doc["rules"], list(&expected_rules));
    }

    #[test]
    fn explicit_direct_nameserver_follow_policy_false_is_preserved() {
        let yaml = "\
dns:
  nameserver: [223.5.5.5]
  direct-nameserver: [223.5.5.5]
  direct-nameserver-follow-policy: false
";
        let dns = dns_of(&strip_and_inject(yaml, DnsUpstreams::Profile, false).unwrap());
        assert_eq!(
            dns["direct-nameserver-follow-policy"],
            serde_yaml::Value::Bool(false)
        );
    }

    async fn mock_a_nameserver(ipv4: [u8; 4]) -> std::net::SocketAddr {
        let socket = tokio::net::UdpSocket::bind("127.0.0.1:0").await.unwrap();
        let addr = socket.local_addr().unwrap();
        tokio::spawn(async move {
            let mut buf = [0u8; 1500];
            while let Ok((n, peer)) = socket.recv_from(&mut buf).await {
                if n < 12 {
                    continue;
                }
                let mut pos = 12;
                while pos < n {
                    let len = usize::from(buf[pos]);
                    pos += 1;
                    if len == 0 {
                        break;
                    }
                    pos += len;
                }
                let end = pos + 4;
                if end > n {
                    continue;
                }
                let mut reply = buf[..end].to_vec();
                reply[2..4].copy_from_slice(&0x8180u16.to_be_bytes());
                reply[6..12].copy_from_slice(&[0, 1, 0, 0, 0, 0]);
                // Pointer to qname (0xc00c), TYPE A (1), CLASS IN (1), TTL 60, RDLEN 4
                reply.extend_from_slice(&[0xc0, 0x0c, 0, 1, 0, 1, 0, 0, 0, 60, 0, 4]);
                reply.extend_from_slice(&ipv4);
                let _ = socket.send_to(&reply, peer).await;
            }
        });
        addr
    }

    #[test]
    fn captive_portal_domains_resolve_via_system_dns_and_route_direct() {
        let _serial = crate::test_support::SERIAL.lock();
        struct ResetSystemDns;
        impl Drop for ResetSystemDns {
            fn drop(&mut self) {
                meow_dns::update_system_nameservers(None);
            }
        }
        let _reset = ResetSystemDns;

        crate::get_runtime().block_on(async {
            let portal_ip = [10, 66, 77, 88];
            let system_dns = mock_a_nameserver(portal_ip).await;
            meow_dns::update_system_nameservers(Some(vec![system_dns]));

            let custom = CaptivePortalPolicy::new(
                true,
                &[
                    "http://login.airport.cn/portal".to_string(),
                    "DOMAIN-SUFFIX,campus.edu.cn,DIRECT".to_string(),
                    "+.wiwide.com".to_string(), // duplicate of built-in, deduplicated
                    "http://1.2.3.4:2060/wifidog/auth".to_string(), // duplicate of built-in 1.2.3.4/32
                    "10.10.5.6/16".to_string(),
                    "IP-CIDR6,fd00::1/64,DIRECT".to_string(),
                ],
            );
            assert_eq!(custom.domains().len(), CAPTIVE_PORTAL_DOMAINS.len() + 2);
            assert_eq!(custom.ip_cidrs().len(), CAPTIVE_PORTAL_IP_CIDRS.len() + 2);

            let stripped = strip_and_inject_with_policy(
                "mode: rule\nrules:\n  - MATCH,REJECT\n",
                DnsUpstreams::Builtin,
                false,
                &custom,
            )
            .unwrap();
            let config = meow_config::load_config_from_str(&stripped).await.unwrap();
            let resolver = &config.dns.resolver;

            let test_hosts = [
                "wiportal.wiwide.com",
                "portal.wiwide.net",
                "auth.wis.ruijie.com.cn",
                "wifi.vivo.com.cn",
                "wifi.vivo.com",
                "connectivitycheck.vivo.com.cn",
                "conn1.oppomobile.com",
                "conn2.oppomobile.com",
                "conn1.coloros.com",
                "conn5.coloros.com",
                "connect.rom.miui.com",
                "connectivitycheck.platform.hicloud.com",
                "connectivitycheck.platform.hihonorcloud.com",
                "connectivity.samsung.com.cn",
                "captive.apple.com",
                "login.airport.cn",
                "auth.campus.edu.cn",
            ];

            for host in test_hosts {
                let ip = resolver
                    .lookup_ipv4(host)
                    .await
                    .unwrap_or_else(|| panic!("{host} should resolve via system DNS"));
                assert!(
                    !resolver.is_fake_ip(ip),
                    "{host} must bypass Fake-IP, got {ip}"
                );
                assert_eq!(ip, std::net::IpAddr::from(portal_ip));
                assert_eq!(resolver.reverse_lookup(ip).as_deref(), Some(host));
            }

            // Ordinary domains still receive Fake-IPs from 28.0.0.0/8.
            let fake = resolver.lookup_ipv4("ordinary.example").await.unwrap();
            assert!(resolver.is_fake_ip(fake));

            // Top-of-list rules route all captive-portal hosts and gateway IPs
            // to DIRECT ahead of MATCH,REJECT.
            let tunnel = Tunnel::new_with_slot(std::sync::Arc::clone(&config.dns.resolver_slot));
            tunnel.update_routing(
                config.proxies,
                config.rules,
                config.sub_rules,
                config.dialer_registry,
            );
            for host in test_hosts {
                let mut md = meow_common::Metadata {
                    host: host.into(),
                    dst_port: 80,
                    ..Default::default()
                };
                let target = tunnel
                    .inner()
                    .resolve_proxy_flow(&mut md)
                    .await
                    .expect("rule resolves");
                assert_eq!(target.adapter.name(), "DIRECT", "{host} must route DIRECT");
            }

            for (ip_str, port) in [
                ("1.2.3.4", 2060),
                ("10.10.99.42", 80),
                ("fd00::dead:beef", 8080),
            ] {
                let mut md = meow_common::Metadata {
                    dst_ip: Some(ip_str.parse().unwrap()),
                    dst_port: port,
                    ..Default::default()
                };
                let target = tunnel
                    .inner()
                    .resolve_proxy_flow(&mut md)
                    .await
                    .expect("ip rule resolves");
                assert_eq!(
                    target.adapter.name(),
                    "DIRECT",
                    "{ip_str}:{port} must route DIRECT"
                );
            }

            // Unlisted public IPs still fall through to MATCH,REJECT.
            let mut unlisted = meow_common::Metadata {
                dst_ip: Some("1.2.3.5".parse().unwrap()),
                dst_port: 2060,
                ..Default::default()
            };
            let target = tunnel
                .inner()
                .resolve_proxy_flow(&mut unlisted)
                .await
                .expect("fallback rule resolves");
            assert_eq!(target.adapter.name(), "REJECT");
        });
    }
}

#[cfg(test)]
mod import_tests {
    use super::*;

    #[tokio::test]
    async fn import_validation_uses_engine_home_for_relative_rule_providers() {
        let home = std::env::temp_dir().join(format!("meow-import-{}", std::process::id()));
        std::fs::create_dir_all(home.join("rules")).unwrap();
        struct Cleanup(PathBuf);
        impl Drop for Cleanup {
            fn drop(&mut self) {
                let _ = std::fs::remove_dir_all(&self.0);
            }
        }
        let _cleanup = Cleanup(home.clone());
        std::fs::write(
            home.join("rules/local.yaml"),
            "payload:\n  - DOMAIN,example.test\n",
        )
        .unwrap();
        std::fs::write(home.join("config.yaml"), "existing active profile").unwrap();
        let yaml = "dns:\n  nameserver: [rcode://refused]\nrule-providers:\n  local:\n    type: file\n    behavior: classical\n    path: ./rules/local.yaml\nrules: ['RULE-SET,local,DIRECT']\n";
        let loaded = validate_config(yaml, &home).await.unwrap();
        assert_eq!(loaded.config.rule_providers["local"].rule_count(), 1);
        let malformed = yaml.replace("RULE-SET,local,DIRECT", "RULE-SET,missing,DIRECT");
        assert!(validate_config(&malformed, &home).await.is_err());
        assert_eq!(
            std::fs::read_to_string(home.join("config.yaml")).unwrap(),
            "existing active profile"
        );
    }
}
