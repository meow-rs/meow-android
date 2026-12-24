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
    dns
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
/// [`engine_dns_block`], default `connection-notes` to on, and write
/// Settings' IPv6 switch into `ipv6:`. Operates on a generic
/// `serde_yaml::Value` so unmodelled top-level keys (`tun:`,
/// `experimental:`, `profile:`, etc.) round-trip unchanged.
pub fn strip_and_inject(yaml: &str, upstreams: DnsUpstreams, ipv6: bool) -> Result<String> {
    strip(yaml, upstreams, ipv6).map(|(stripped, _)| stripped)
}

/// [`strip_and_inject`], also handing back the profile's own `dns:` block.
fn strip(
    yaml: &str,
    upstreams: DnsUpstreams,
    ipv6: bool,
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
            serde_yaml::Value::Mapping(engine_dns_block(profile_dns.clone(), upstreams)),
        );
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
    let (profile, profile_dns) = strip(yaml, DnsUpstreams::Profile, ipv6)?;
    let builtin = strip_and_inject(yaml, DnsUpstreams::Builtin, ipv6)?;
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
        DnsUpstreams::Profile => load_with_dns_fallback(&original, ipv6, load).await,
        DnsUpstreams::Builtin => {
            let (stripped, profile_dns) = strip(&original, upstreams, ipv6)?;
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

    fn list(items: &[&str]) -> serde_yaml::Value {
        serde_yaml::Value::Sequence(items.iter().map(|&s| s.into()).collect())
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
        assert_eq!(dns["fake-ip-filter"], list(&["*.local"]));

        let doc: serde_yaml::Value = serde_yaml::from_str(&stripped).unwrap();
        assert!(doc.get("mixed-port").is_none());
        assert!(doc.get("external-controller").is_none());
        assert_eq!(doc["mode"], serde_yaml::Value::from("rule"));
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
        assert_eq!(dns["fake-ip-filter"], list(&["*.lan"]));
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
                "default-nameserver"
            ]
        );
        assert_eq!(dns["nameserver"], list(BUILTIN_NAMESERVERS));
        assert_eq!(dns["default-nameserver"], list(BUILTIN_NAMESERVERS));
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
        assert!(dns.get("fake-ip-filter").is_none());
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
