//! Rust half of the meow-android native stack — JNI surface for the Kotlin
//! VPN service.
//!
//! Embeds the meow-rs proxy engine (pinned to a release tag) and the
//! tun2socks layer in one cdylib. Outbound socket protection is wired
//! through upstream's `meow_common::SocketProtector` hook — see
//! `protect.rs` — so no proxy-side patches are needed. Every netstack TCP flow is dispatched
//! in-process via `meow_tunnel::tcp::handle_tcp` — no SOCKS5 loopback
//! hop. DNS is delegated to meow's resolver, pinned to fake-IP mode
//! (28.0.0.0/8) by `engine::strip_and_inject` but on the profile's own
//! upstreams (the built-in CN-side pool when it names none, or when Settings'
//! "Built-in DNS" switch is on; `live_dns` applies a flip without a restart);
//! the tun2socks UDP/53 intercept hands every in-TUN DNS datagram straight to
//! `meow_dns::DnsServer::handle_query`.

mod diagnostics;
mod engine;
mod ip_info;
mod live_dns;
mod logbook;
mod logging;
mod outbound;
mod owner;
mod probe;
mod protect;
mod system_dns;
#[cfg(test)]
mod test_support;
mod traffic;
mod tun2socks;

use dashmap::DashMap;
use jni::objects::{JClass, JObject, JObjectArray, JString};
use jni::sys::{jboolean, jint, jlong, jstring, JNI_FALSE, JNI_TRUE};
use jni::JNIEnv;
use meow_api::log_stream::{LogBroadcastLayer, LogMessage};
use meow_api::ApiServer;
use meow_common::TunnelMode;
use meow_config::proxy_provider::ProxyProvider;
use meow_tunnel::Tunnel;
use parking_lot::{Mutex, RwLock};
use std::sync::{Arc, Once, OnceLock};
use tokio::sync::broadcast;
use tracing_subscriber::filter::LevelFilter;
use tracing_subscriber::prelude::*;

// ---------------------------------------------------------------------------
// Global allocator
//
// mimalloc instead of the platform malloc (scudo on Android API 30+).
// Empirically returns freed pages to the OS more aggressively under the
// allocation patterns meow + tun2socks generate (many short-lived
// per-flow allocations + the geoip mmdb scan), keeping VPN-service RSS
// closer to working set.
// ---------------------------------------------------------------------------

#[global_allocator]
static GLOBAL: mimalloc::MiMalloc = mimalloc::MiMalloc;

// ---------------------------------------------------------------------------
// Global state
// ---------------------------------------------------------------------------

static RUNTIME: OnceLock<tokio::runtime::Runtime> = OnceLock::new();

pub(crate) fn get_runtime() -> &'static tokio::runtime::Runtime {
    RUNTIME.get_or_init(|| {
        // Worker count left at the tokio default (one per CPU). Blocking
        // pool capped at 2 so background work (file I/O, redb writes, geoip
        // mmdb scans) can't explode RSS via tokio's default 512-thread cap.
        // Per-thread stack is 4 MB (virtual, demand-paged, so untouched pages
        // cost zero RSS): capping it at 512 KB previously overflowed on the
        // latency-probe call chain, and unoptimised debug builds of
        // `meow_config`'s DNS policy builder (`build_nameserver_policy` ->
        // `build_policy_resolvers`) overflowed Android's 1 MB Java threads.
        tokio::runtime::Builder::new_multi_thread()
            .thread_stack_size(4 * 1024 * 1024)
            .max_blocking_threads(2)
            .enable_all()
            .build()
            .expect("Failed to create tokio runtime")
    })
}

/// Runs `fut` on a Tokio worker thread instead of the calling thread, blocking
/// until it completes.
///
/// Android's Java / Kotlin coroutine (`Dispatchers.Default`, `Dispatchers.IO`)
/// and Binder threads have a 1 MB stack, which unoptimised debug builds of
/// `meow_config` futures can overflow when polled directly via `block_on`.
/// Spawning onto the runtime keeps the calling thread's stack frame to a
/// single `JoinHandle` poll while giving the future a 4 MB worker stack.
pub(crate) fn block_on_worker<F, T>(fut: F) -> T
where
    F: std::future::Future<Output = T> + Send + 'static,
    T: Send + 'static,
{
    let rt = get_runtime();
    let handle = rt.spawn(fut);
    match rt.block_on(handle) {
        Ok(value) => value,
        Err(err) if err.is_panic() => std::panic::resume_unwind(err.into_panic()),
        Err(err) => panic!("worker task cancelled: {err}"),
    }
}

pub(crate) struct EngineState {
    pub(crate) tunnel: Tunnel,
    /// The API server's secret (see `engine::api_secret`); empty for none.
    api_secret: String,
    /// Whether the VPN routes IPv6 into the TUN (see `engine::tun_ipv6`).
    tun_ipv6: bool,
    /// What Settings' "Built-in DNS" switch rebuilds the resolver from.
    pub(crate) live_dns: Arc<live_dns::LiveDns>,
    /// The API's providers: a network switch resets the sessions of their
    /// proxies too, as no group may reach them (`outbound`).
    pub(crate) proxy_providers: Arc<DashMap<String, Arc<ProxyProvider>>>,
    _handles: Vec<tokio::task::JoinHandle<()>>,
}

pub(crate) static ENGINE: Mutex<Option<EngineState>> = Mutex::new(None);
pub(crate) static HOME_DIR: Mutex<Option<String>> = Mutex::new(None);
// Overwritten on every engine start (and cleared on stop) so tun2socks' DNS
// intercept always queries the current session's resolver, not the first one.
pub(crate) static DNS_RESOLVER: RwLock<Option<Arc<meow_dns::Resolver>>> = RwLock::new(None);
pub(crate) static CAPTIVE_PORTAL: RwLock<Option<Arc<engine::CaptivePortalPolicy>>> =
    RwLock::new(None);

// ---------------------------------------------------------------------------
// Thread-local error message
// ---------------------------------------------------------------------------

thread_local! {
    static LAST_ERROR: std::cell::RefCell<String> = const { std::cell::RefCell::new(String::new()) };
}

fn set_error(msg: String) {
    LAST_ERROR.with(|e| *e.borrow_mut() = msg);
}

fn get_error() -> String {
    LAST_ERROR.with(|e| e.borrow().clone())
}

// ---------------------------------------------------------------------------
// Minimal config
// ---------------------------------------------------------------------------

const MINIMAL_CONFIG: &str = "\
mode: rule\n\
log-level: info\n\
allow-lan: false\n\
proxies: []\n\
proxy-groups: []\n\
rules:\n\
  - MATCH,DIRECT\n\
";

// ---------------------------------------------------------------------------
// Process-wide tracing subscriber + log broadcast channel
//
// Mirrors meow-ios `engine::log_broadcast_tx` / `install_tracing_subscriber`.
// `set_global_default` can only be installed once per process; subsequent
// engine restarts reuse the same broadcast::Sender that was registered the
// first time.
// ---------------------------------------------------------------------------

fn log_broadcast_tx() -> &'static broadcast::Sender<LogMessage> {
    static TX: OnceLock<broadcast::Sender<LogMessage>> = OnceLock::new();
    TX.get_or_init(|| {
        let (tx, _rx) = broadcast::channel(128);
        tx
    })
}

fn install_tracing_subscriber() {
    static INIT: Once = Once::new();
    INIT.call_once(|| {
        let log_layer = LogBroadcastLayer {
            tx: log_broadcast_tx().clone(),
        }
        .with_filter(LevelFilter::INFO);
        let _ = tracing_subscriber::registry().with(log_layer).try_init();
    });
    spawn_log_buffer_drainer();
}

// ---------------------------------------------------------------------------
// In-memory log ring buffer for the Kotlin `getLogs` MethodChannel poll
//
// The logs screen polls every couple of seconds and appends whatever it gets,
// so reads have drain semantics: a background task accumulates formatted lines
// from the same broadcast channel the API `/logs` endpoint uses, and
// `nativeGetLogs` returns + clears the pending lines. The buffer is capped so
// it stays bounded while the screen is closed (oldest lines dropped first).
// ---------------------------------------------------------------------------

const LOG_BUFFER_CAP: usize = 2000;

fn log_buffer() -> &'static Mutex<std::collections::VecDeque<String>> {
    static BUF: OnceLock<Mutex<std::collections::VecDeque<String>>> = OnceLock::new();
    BUF.get_or_init(|| Mutex::new(std::collections::VecDeque::new()))
}

fn spawn_log_buffer_drainer() {
    static SPAWNED: Once = Once::new();
    SPAWNED.call_once(|| {
        let mut rx = log_broadcast_tx().subscribe();
        get_runtime().spawn(async move {
            loop {
                match rx.recv().await {
                    Ok(msg) => {
                        let line = format!("{} {}", msg.level.as_str().to_uppercase(), msg.payload);
                        let mut buf = log_buffer().lock();
                        buf.push_back(line);
                        while buf.len() > LOG_BUFFER_CAP {
                            buf.pop_front();
                        }
                    }
                    // Reader fell behind the 128-slot channel; skip the gap.
                    Err(broadcast::error::RecvError::Lagged(_)) => continue,
                    Err(broadcast::error::RecvError::Closed) => break,
                }
            }
        });
    });
}

fn drain_log_buffer() -> Vec<String> {
    log_buffer().lock().drain(..).collect()
}

// ---------------------------------------------------------------------------
// Engine lifecycle
// ---------------------------------------------------------------------------

#[cfg(test)]
fn start_engine(
    external_controller: Option<String>,
    secret: Option<String>,
    mode: Option<TunnelMode>,
    dns: engine::DnsUpstreams,
    ipv6: bool,
) -> i32 {
    start_engine_with_captive_portal(
        external_controller,
        secret,
        mode,
        dns,
        ipv6,
        engine::CaptivePortalPolicy::default(),
    )
}

fn start_engine_with_captive_portal(
    external_controller: Option<String>,
    secret: Option<String>,
    mode: Option<TunnelMode>,
    dns: engine::DnsUpstreams,
    ipv6: bool,
    captive_portal: engine::CaptivePortalPolicy,
) -> i32 {
    logging::bridge_log("start_engine: acquiring ENGINE lock");
    let mut engine = ENGINE.lock();
    if engine.is_some() {
        set_error("proxy is already running".to_string());
        return -1;
    }

    match block_on_worker(start_engine_async(
        external_controller,
        secret,
        mode,
        dns,
        ipv6,
        Arc::new(captive_portal),
    )) {
        Ok(state) => {
            logging::bridge_log("start_engine: engine started successfully");
            *engine = Some(state);
            0
        }
        Err(e) => {
            logging::bridge_log(&format!("start_engine: ERROR: {}", e));
            meow_common::logbook::engine_stopped(meow_common::logbook::Stop::Failed(&format!(
                "{e:#}"
            )));
            set_error(format!("start proxy: {}", e));
            -1
        }
    }
}

async fn start_engine_async(
    external_controller: Option<String>,
    secret: Option<String>,
    mode: Option<TunnelMode>,
    dns: engine::DnsUpstreams,
    ipv6: bool,
    captive_portal: Arc<engine::CaptivePortalPolicy>,
) -> Result<EngineState, anyhow::Error> {
    install_tracing_subscriber();

    // Resolve config path + set XDG_CONFIG_HOME (meow-config looks for
    // $XDG_CONFIG_HOME/meow/Country.mmdb). Our dir is .../no_backup/meow,
    // so XDG_CONFIG_HOME is the parent.
    let config_path = if let Some(dir) = HOME_DIR.lock().as_ref() {
        if let Some(parent) = std::path::Path::new(dir).parent() {
            std::env::set_var("XDG_CONFIG_HOME", parent);
            logging::bridge_log(&format!(
                "start_engine_async: set XDG_CONFIG_HOME={}",
                parent.display()
            ));
        }
        Some(format!("{}/config.yaml", dir))
    } else {
        None
    };

    // Geodata DBs are bundled in the APK and seeded into the engine home
    // dir by MeowInstance.copyGeoxAssets() before nativeStartEngine
    // fires. The on-disk files at `$XDG_CONFIG_HOME/meow/Country.mmdb` and
    // `…/GeoLite2-ASN.mmdb` are guaranteed to exist by the time we reach
    // load_config, so no pre-VPN network fetch is needed here. See
    // `core/build.gradle.kts` (downloadGeoxAssets) for the bundling path.

    // Load via engine::load_stripped_config: strips listener/sniffer blocks
    // and pins the profile's DNS to in-process fake-IP, on the upstreams
    // `dns` picks. Falls back to the minimal config (also passed through
    // strip_and_inject) when no home dir is set or the file is unreadable.
    let (loaded, loaded_from) = match config_path.as_deref() {
        Some(path) if std::path::Path::new(path).exists() => {
            logging::bridge_log(&format!(
                "start_engine_async: loading config from {path}, DNS upstreams: {dns:?}, ipv6={ipv6}, captive_portal={}",
                captive_portal.is_enabled()
            ));
            // The logbook opens under the engine home (`XDG_CONFIG_HOME`,
            // set above) before the load, so the load's own events — a
            // provider that fails to fetch — are recorded.
            let profile = std::fs::read_to_string(path).unwrap_or_default();
            meow_common::logbook::apply(engine::logbook_enabled(&profile));
            let (ledger, ledger_options) = engine::traffic_ledger(&profile);
            meow_common::traffic_ledger::apply(ledger, ledger_options);
            let stripped_path = engine::sibling_stripped_path(path);
            (
                engine::load_stripped_config(path, dns, ipv6, &captive_portal).await?,
                stripped_path.to_str().map(str::to_string),
            )
        }
        _ => {
            logging::bridge_log("start_engine_async: using minimal config");
            meow_common::logbook::apply(true);
            meow_common::traffic_ledger::apply(true, Default::default());
            let stripped = engine::strip_and_inject_with_policy(
                MINIMAL_CONFIG,
                engine::DnsUpstreams::Builtin,
                ipv6,
                &captive_portal,
            )?;
            let loaded = engine::Loaded {
                config: meow_config::load_config_from_str(&stripped).await?,
                profile_dns: None,
                upstreams: engine::DnsUpstreams::Builtin,
            };
            (loaded, None)
        }
    };
    // What the logbook's start entry names.
    let config_source = match (&loaded_from, config_path) {
        (Some(_), Some(path)) => path,
        _ => "built-in config".to_owned(),
    };
    let engine::Loaded {
        mut config,
        profile_dns,
        upstreams,
    } = loaded;
    logging::bridge_log(&format!(
        "start_engine_async: config loaded, proxies={}, rules={}",
        config.proxies.len(),
        config.rules.len()
    ));

    if let Some(addr) = external_controller {
        config.api.external_controller = addr.parse().ok();
    }
    config.api.secret = engine::api_secret(config.api.secret.take(), secret);
    let api_secret = config.api.secret.clone().unwrap_or_default();
    let tun_ipv6 = engine::tun_ipv6(config.raw.ipv6);
    // The app's route-mode picker outlives a session, so its pick replaces
    // the profile's `mode:`. `raw` is what `GET /configs` echoes back.
    if let Some(mode) = mode {
        logging::bridge_log(&format!("start_engine_async: route mode override {mode}"));
        config.general.mode = mode;
        config.raw.mode = Some(mode.to_string());
    }

    // Claim persistent fake-IP paths for this live generation (candidate builds
    // stay unclaimed until install/publish).
    config.dns.resolver.activate_fake_ip_persistence();
    meow_proxy::health::set_unified_delay(config.raw.unified_delay.unwrap_or(false));
    meow_common::set_global_ua(meow_config::validate_global_ua(
        config.raw.global_ua.as_deref(),
    )?);
    meow_common::dial::set_tcp_concurrent(meow_config::effective_tcp_concurrent(
        config.raw.tcp_concurrent,
    ));
    meow_common::set_outbound_tcp_keepalive(meow_config::resolve_outbound_tcp_keepalive(
        &config.raw,
    )?);

    // Install the global host-resolver hook so `meow_common::connect_tcp_host`
    // (used by every proxy adapter that dials by hostname — Trojan, VLESS,
    // SS, SOCKS5, HTTP, …) routes the lookup through meow-rs's own
    // `Resolver` instead of libc's `getaddrinfo`. Critical on Android: the
    // VPN's DNS server is `172.19.0.2` (our TUN), so `getaddrinfo` would
    // loop the query back through the engine's fake-IP pool and the
    // protected outbound socket would then try to dial a non-routable
    // `28.0.0.0/8` address. `proxy_resolver` is the config's
    // `proxy-server-nameserver` pool, used for proxy-server hostnames when set.
    // Unconditional, as meow-app does on the VPN platforms.
    meow_common::set_host_resolver(Arc::new(
        meow_dns::ResolverHostHook::new_with_proxy_resolver(
            Arc::clone(&config.dns.resolver),
            config.dns.proxy_resolver.clone(),
        ),
    ));

    *DNS_RESOLVER.write() = Some(config.dns.resolver.clone());
    *CAPTIVE_PORTAL.write() = Some(Arc::clone(&captive_portal));

    // Same startup order as meow-app's `run`: share the config's resolver
    // slot, install the provider dialer registry before the first
    // `update_routing` (provider nodes resolve `dialer-proxy` against it),
    // then publish the routing table in one step.
    let raw_config = Arc::new(RwLock::new(config.raw.clone()));
    let tunnel = Tunnel::new_with_policy(
        Arc::clone(&config.dns.resolver_slot),
        config.direct_policy.clone(),
    );
    tunnel.set_selection_backing(Arc::clone(&config.selection));
    tunnel.set_tailscale_registry(Arc::clone(meow_common::global_tailscale_registry()));
    tunnel.set_dialer_registry(config.provider_dialer_registry.clone());
    tunnel.set_dns_outbound_cell(Arc::clone(&config.provider_dns_cell));
    tunnel.set_mode(config.general.mode);
    tunnel.set_connection_notes(config.general.connection_notes);
    // The profile's `tcp-idle-timeout` (off unless set): ends relays silent
    // in both directions, which TUN netstack flows need since keepalive
    // never reaches them.
    tunnel.set_tcp_idle_timeout(config.general.tcp_idle_timeout);
    tunnel.set_process_lookup_mode(config.general.find_process_mode);
    tunnel.update_routing(
        config.proxies,
        config.rules,
        config.sub_rules,
        config.dialer_registry,
    );
    // The UDP NAT sweeper: evicts sessions idle in both directions (the
    // tun2socks reply readers touch the same clock on every reply).
    tunnel.spawn_background_tasks();
    if let Some(cell) = &config.dns.respect_rules_cell {
        meow_tunnel::rules_dialer::publish(
            cell,
            &tunnel,
            config.dns.respect_rules_bootstrap.clone(),
        );
    }
    // Periodic probes for url-test / fallback groups. The tasks hold a weak
    // tunnel handle, so they end with the engine.
    tunnel.reconcile_health_checks(&meow_config::extract_health_check_specs_with_default(
        config.raw.proxy_groups.as_deref().unwrap_or(&[]),
        config.general.health_check_lazy,
    ));

    let mut handles: Vec<tokio::task::JoinHandle<()>> = Vec::new();

    let proxy_providers: Arc<DashMap<_, _>> =
        Arc::new(config.proxy_providers.into_iter().collect());
    let rule_providers = Arc::new(RwLock::new(config.rule_providers));
    // No DNS listener: tun2socks answers in-TUN queries in-process.
    let dns_server = Arc::new(RwLock::new(None));
    let live_dns = Arc::new(live_dns::LiveDns::new(
        profile_dns,
        loaded_from,
        upstreams,
        Arc::clone(&captive_portal),
        Arc::clone(&raw_config),
        Arc::clone(&rule_providers),
        Arc::clone(&dns_server),
    ));

    // `interval:` refresh loops for rule and proxy providers.
    let rule_provider_refresh =
        Arc::new(meow_config::rule_provider_refresh::RefreshSupervisor::default());
    rule_provider_refresh.reconcile(&rule_providers);
    // The providers the load left out, recorded once now that it is the
    // running config: a DNS fallback loads the profile twice.
    config.dropped_providers.record();
    let proxy_provider_refresh =
        Arc::new(meow_config::proxy_provider_refresh::ProxyProviderRefreshSupervisor::default());
    proxy_provider_refresh.reconcile(&proxy_providers, config.raw.proxy_providers.as_ref());

    // Providers the load left owing a remote fetch (served from their cache,
    // cut off by the deadline, failed, or with a `proxy:` that could not
    // resolve before `update_routing`) fetch now, retrying with backoff.
    meow_config::proxy_provider::spawn_deferred_initial_fetches(&proxy_providers);

    meow_api::routes::tailscale::commit_tailscale_generation(
        &tunnel,
        &config.raw,
        config.tailscale_nodes,
    );

    let listeners_for_api = config.listeners.named.clone();
    let log_tx = log_broadcast_tx().clone();

    if let Some(api_addr) = config.api.external_controller {
        let api_server = ApiServer::new(
            tunnel.clone(),
            Some(api_addr),
            config.api.secret.clone(),
            config.api.cors.clone(),
            // No config path: the app restarts the engine to apply a config,
            // and `PUT /configs` must not persist into the stripped copy.
            None,
            raw_config,
            Arc::new(meow_config::DiskConfigBaseline::new()),
            log_tx,
            Arc::clone(&proxy_providers),
            rule_providers,
            rule_provider_refresh,
            proxy_provider_refresh,
            listeners_for_api,
            // No external web UI dashboard — the app talks to the API
            // directly (added in meow-rs v0.15.1, #223).
            None,
            None,
            dns_server,
            config.provider_dialer_registry.clone(),
            // Android has no NTP supervisor to reconcile on API commits.
            None,
            Arc::clone(&config.listeners.lan_acl_slot),
        );
        handles.push(tokio::spawn(async move {
            if let Err(e) = api_server.run().await {
                tracing::error!("API server error: {}", e);
            }
        }));
    }

    // No SOCKS5 / HTTP loopback listener — tun2socks dispatches every flow
    // through `meow_tunnel::tcp::handle_tcp` in-process (same path as
    // meow-ios). The `listeners.*` block in user configs is intentionally
    // ignored on Android.

    logging::bridge_log(&format!(
        "start_engine_async: all tasks spawned, handles={}",
        handles.len()
    ));
    // Last: a start that fails from here on is recorded as a failed stop.
    meow_common::logbook::engine_started(&config_source);
    Ok(EngineState {
        tunnel,
        api_secret,
        tun_ipv6,
        live_dns,
        proxy_providers,
        _handles: handles,
    })
}

// ---------------------------------------------------------------------------
// JNI entry points
// ---------------------------------------------------------------------------

#[no_mangle]
pub extern "system" fn Java_io_github_madeye_meow_core_MeowCore_nativeInit(
    _env: JNIEnv,
    _class: JClass,
) {
    logging::init_android_logger();
    logging::bridge_log("nativeInit: android logger initialized");
    // Process-wide engine policy, set before any config load (engine start
    // in `:vpn`, validation in the UI process):
    //  * tun2socks names each flow's owner (owner.rs), so PROCESS-NAME / UID
    //    rules stay live; their liveness is fixed when rules are built.
    //  * A provider feed must not hold the VPN start: the tunnel only comes
    //    up once the config has loaded (and with "Block connections without
    //    VPN" no fetch can succeed before then). Uncached providers get this
    //    long; stragglers land in the background, failures retry there.
    meow_common::process_lookup::enable_inbound_process_info();
    meow_config::set_provider_fetch_deadline(Some(PROVIDER_FETCH_DEADLINE));
}

/// How long a config load waits for provider downloads with no cache.
const PROVIDER_FETCH_DEADLINE: std::time::Duration = std::time::Duration::from_secs(3);

#[no_mangle]
pub extern "system" fn Java_io_github_madeye_meow_core_MeowCore_nativeSetHomeDir(
    mut env: JNIEnv,
    _class: JClass,
    dir: JString,
) {
    let dir_str: String = env.get_string(&dir).map(|s| s.into()).unwrap_or_default();
    logging::bridge_log(&format!("nativeSetHomeDir: {}", dir_str));
    if dir_str.is_empty() {
        *HOME_DIR.lock() = None;
    } else {
        // meow-config resolves geodata at `$XDG_CONFIG_HOME/meow/Country.mmdb`.
        // Our home dir is `.../no_backup/meow`, so XDG_CONFIG_HOME is its
        // parent. Set it here (not only in start_engine) so config validation
        // — used by the YAML editor and config import before any VPN start —
        // can load the bundled GeoIP DB instead of failing on the default
        // relative `./meow/Country.mmdb` path.
        if let Some(parent) = std::path::Path::new(&dir_str).parent() {
            std::env::set_var("XDG_CONFIG_HOME", parent);
        }
        *HOME_DIR.lock() = Some(dir_str);
    }
}

/// Drains and returns the buffered engine log lines as a single newline-joined
/// string (empty if none pending). Kotlin splits it back into a list for the
/// logs screen. Safe to call whether or not the engine is running.
#[no_mangle]
pub extern "system" fn Java_io_github_madeye_meow_core_MeowCore_nativeGetLogs(
    env: JNIEnv,
    _class: JClass,
) -> jstring {
    let joined = drain_log_buffer().join("\n");
    env.new_string(joined)
        .map(|s| s.into_raw())
        .unwrap_or(std::ptr::null_mut())
}

#[no_mangle]
pub extern "system" fn Java_io_github_madeye_meow_core_MeowCore_nativeStartEngine(
    mut env: JNIEnv,
    _class: JClass,
    addr: JString,
    secret: JString,
    mode: JString,
    builtin_dns: jboolean,
    ipv6: jboolean,
    captive_portal_bypass: jboolean,
    captive_portal_rules: JObjectArray,
) -> jint {
    let addr_str: String = env.get_string(&addr).map(|s| s.into()).unwrap_or_default();
    let secret_str: String = env
        .get_string(&secret)
        .map(|s| s.into())
        .unwrap_or_default();
    let mode_str: String = env.get_string(&mode).map(|s| s.into()).unwrap_or_default();
    let custom_rules = system_dns::read_string_array(&mut env, &captive_portal_rules);
    let captive_portal =
        engine::CaptivePortalPolicy::new(captive_portal_bypass != JNI_FALSE, &custom_rules);
    start_engine_with_captive_portal(
        Some(addr_str),
        Some(secret_str),
        parse_mode_override(&mode_str),
        dns_upstreams(builtin_dns),
        ipv6 != JNI_FALSE,
        captive_portal,
    )
}

/// Settings' "Built-in DNS" switch: on ignores the profile's upstreams.
fn dns_upstreams(builtin_dns: jboolean) -> engine::DnsUpstreams {
    if builtin_dns == JNI_FALSE {
        engine::DnsUpstreams::Profile
    } else {
        engine::DnsUpstreams::Builtin
    }
}

/// Applies Settings' "Built-in DNS" switch to the running engine, keeping
/// the VPN up (see `live_dns`). Returns 0 when it is applied or nothing is
/// running, -1 with `nativeGetLastError` set when the engine keeps its DNS.
#[no_mangle]
pub extern "system" fn Java_io_github_madeye_meow_core_MeowCore_nativeSetBuiltinDns(
    _env: JNIEnv,
    _class: JClass,
    builtin_dns: jboolean,
) -> jint {
    match live_dns::switch(dns_upstreams(builtin_dns)) {
        Ok(()) => 0,
        Err(e) => {
            logging::bridge_log(&format!("nativeSetBuiltinDns: ERROR: {e:#}"));
            set_error(format!("{e:#}"));
            -1
        }
    }
}

/// Empty means "keep the config's `mode:`". An unknown value is logged and
/// ignored rather than failing the start: a stale pick must not brick the VPN.
fn parse_mode_override(raw: &str) -> Option<TunnelMode> {
    if raw.is_empty() {
        return None;
    }
    match raw.parse() {
        Ok(mode) => Some(mode),
        Err(e) => {
            logging::bridge_log(&format!("nativeStartEngine: ignoring route mode: {e}"));
            None
        }
    }
}

#[no_mangle]
pub extern "system" fn Java_io_github_madeye_meow_core_MeowCore_nativeStopEngine(
    _env: JNIEnv,
    _class: JClass,
) {
    stop_engine();
}

fn stop_engine() {
    // A probe holds a route snapshot, so it would keep dialing through the
    // stopped engine's proxies until its own budget ran out.
    probe::cancel_all();
    tun2socks::stop();
    protect::clear();
    owner::clear();
    let taken = {
        let mut engine = ENGINE.lock();
        // Under the lock: a start or a DNS switch (`live_dns`) still running
        // would otherwise install its resolver after this.
        *DNS_RESOLVER.write() = None;
        *CAPTIVE_PORTAL.write() = None;
        engine.take()
    };
    if let Some(state) = taken {
        // What the connections carried since the last minute's flush, while
        // the tunnel still holds them.
        meow_common::traffic_ledger::flush();
        // Ends the tun2socks UDP reply readers now rather than at their next
        // idle check.
        state.tunnel.close_all_udp_sessions();
        for handle in state._handles {
            handle.abort();
        }
        let tunnel = state.tunnel.clone();
        let resolver = state.tunnel.resolver();
        let shutdown = async move {
            meow_api::routes::tailscale::shutdown_tailscale_runtime(&tunnel).await;
            match tokio::task::spawn_blocking(move || resolver.shutdown_fake_ip()).await {
                Ok(Ok(())) => {}
                Ok(Err(e)) => tracing::warn!("fakeip: final shutdown persist failed: {e}"),
                Err(e) => tracing::warn!("fakeip: final shutdown persist task failed: {e}"),
            }
        };
        if tokio::runtime::Handle::try_current().is_err() {
            block_on_worker(shutdown);
        } else {
            get_runtime().spawn(shutdown);
        }
        meow_common::clear_host_resolver();
        meow_common::logbook::engine_stopped(meow_common::logbook::Stop::Requested("app"));
    }
}

#[no_mangle]
pub extern "system" fn Java_io_github_madeye_meow_core_MeowCore_nativeStartTun2Socks(
    mut env: JNIEnv,
    _class: JClass,
    vpn_service: JObject,
    fd: jint,
    dns_port: jint,
) -> jint {
    logging::bridge_log(&format!(
        "nativeStartTun2Socks: fd={}, dns={}",
        fd, dns_port
    ));

    if fd < 0 {
        set_error("invalid file descriptor".to_string());
        return -1;
    }

    // Install the global SocketProtector — every outbound TCP/UDP fd
    // meow-rs opens (proxy adapters + the DNS resolver's default
    // SocketFactory) will fire VpnService.protect() before connect/bind.
    protect::install(&env, &vpn_service);
    // Lets tun2socks tag each connection with the app that opened it.
    owner::install(&mut env, &vpn_service);

    match tun2socks::start(fd, dns_port as u16) {
        Ok(()) => {
            logging::bridge_log("nativeStartTun2Socks: started successfully");
            0
        }
        Err(e) => {
            logging::bridge_log(&format!("nativeStartTun2Socks: ERROR: {}", e));
            set_error(e);
            -1
        }
    }
}

#[no_mangle]
pub extern "system" fn Java_io_github_madeye_meow_core_MeowCore_nativeIsRunning(
    _env: JNIEnv,
    _class: JClass,
) -> jboolean {
    if ENGINE.lock().is_some() {
        JNI_TRUE
    } else {
        JNI_FALSE
    }
}

#[no_mangle]
pub extern "system" fn Java_io_github_madeye_meow_core_MeowCore_nativeGetUploadTraffic(
    _env: JNIEnv,
    _class: JClass,
) -> jlong {
    let engine = ENGINE.lock();
    match engine.as_ref() {
        Some(state) => state.tunnel.statistics().snapshot().0,
        None => 0,
    }
}

#[no_mangle]
pub extern "system" fn Java_io_github_madeye_meow_core_MeowCore_nativeGetDownloadTraffic(
    _env: JNIEnv,
    _class: JClass,
) -> jlong {
    let engine = ENGINE.lock();
    match engine.as_ref() {
        Some(state) => state.tunnel.statistics().snapshot().1,
        None => 0,
    }
}

fn validate_config(yaml_str: String) -> Result<(), anyhow::Error> {
    // Validate what the engine will actually load: the started engine runs
    // the config through strip_and_inject (drops listener ports, sniffer,
    // external-controller, pins DNS to fake-IP, …) and falls back to the
    // built-in DNS when the profile's cannot be set up, so validating the
    // raw YAML rejects configs that would run fine — e.g. mihomo's
    // `external-controller: :9090` shorthand, stripped at start but fatal
    // to a raw parse.
    let home = HOME_DIR
        .lock()
        .clone()
        .ok_or_else(|| anyhow::anyhow!("engine home is not prepared"))?;
    block_on_worker(async move {
        crate::engine::validate_config(&yaml_str, std::path::Path::new(&home))
            .await
            .map(|_| ())
    })
}

#[no_mangle]
pub extern "system" fn Java_io_github_madeye_meow_core_MeowCore_nativeValidateConfig(
    mut env: JNIEnv,
    _class: JClass,
    yaml: JString,
) -> jint {
    let yaml_str: String = env.get_string(&yaml).map(|s| s.into()).unwrap_or_default();
    match validate_config(yaml_str) {
        Ok(()) => 0,
        Err(e) => {
            set_error(format!("validate config: {}", e));
            -1
        }
    }
}

#[no_mangle]
pub extern "system" fn Java_io_github_madeye_meow_core_MeowCore_nativeGetLastError(
    env: JNIEnv,
    _class: JClass,
) -> jstring {
    let msg = get_error();
    env.new_string(&msg)
        .unwrap_or_else(|_| env.new_string("").unwrap())
        .into_raw()
}

/// The running engine's API secret, for `MeowInstance` to hand to the UI
/// process; empty when the engine is stopped or runs without one.
#[no_mangle]
pub extern "system" fn Java_io_github_madeye_meow_core_MeowCore_nativeApiSecret(
    env: JNIEnv,
    _class: JClass,
) -> jstring {
    let secret = ENGINE
        .lock()
        .as_ref()
        .map(|s| s.api_secret.clone())
        .unwrap_or_default();
    env.new_string(&secret)
        .map(|s| s.into_raw())
        .unwrap_or(std::ptr::null_mut())
}

/// Whether `VpnService` routes IPv6 into the TUN for the running engine
/// (Settings' IPv6 switch, written into `ipv6:` — see `engine::tun_ipv6`);
/// false when the engine is stopped.
#[no_mangle]
pub extern "system" fn Java_io_github_madeye_meow_core_MeowCore_nativeTunIpv6(
    _env: JNIEnv,
    _class: JClass,
) -> jboolean {
    if ENGINE.lock().as_ref().is_some_and(|s| s.tun_ipv6) {
        JNI_TRUE
    } else {
        JNI_FALSE
    }
}

/// What Settings shows as the engine version; `build.rs` reads the release
/// (or the release plus the commit, for a pin to one) from Cargo.lock.
const ENGINE_VERSION: &str = concat!("meow-rs v", env!("MEOW_RS_VERSION"));

#[no_mangle]
pub extern "system" fn Java_io_github_madeye_meow_core_MeowCore_nativeVersion(
    env: JNIEnv,
    _class: JClass,
) -> jstring {
    env.new_string(ENGINE_VERSION)
        .unwrap_or_else(|_| env.new_string("").unwrap())
        .into_raw()
}

#[cfg(test)]
mod tests {
    use super::ENGINE_VERSION;

    #[test]
    fn the_engine_version_is_the_pinned_release() {
        let version = ENGINE_VERSION.strip_prefix("meow-rs ").unwrap();
        let pin = match version.split_once('+') {
            Some((_, rev)) => format!("rev = \"{rev}"),
            None => format!("tag = \"{version}\""),
        };
        assert!(
            include_str!("../Cargo.toml").contains(&pin),
            "{ENGINE_VERSION} is not what Cargo.toml pins",
        );
    }

    #[test]
    fn validation_requires_a_prepared_engine_home() {
        let _serial = crate::test_support::SERIAL.lock();
        let previous = super::HOME_DIR.lock().take();
        let result = super::validate_config("rules: ['MATCH,DIRECT']".into());
        *super::HOME_DIR.lock() = previous;
        assert_eq!(
            result.unwrap_err().to_string(),
            "engine home is not prepared"
        );
    }

    #[test]
    fn engine_start_validate_and_dns_switch_succeed_from_a_1mb_stack_thread() {
        let _serial = crate::test_support::SERIAL.lock();
        let dir = std::env::temp_dir().join(format!("meow-1mb-stack-{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&dir);
        let home = dir.join("meow");
        std::fs::create_dir_all(&home).unwrap();
        let yaml = "\
dns:
  nameserver:
    - 1.1.1.1
proxies: []
rules:
  - MATCH,DIRECT
";
        std::fs::write(home.join("config.yaml"), yaml).unwrap();
        *crate::HOME_DIR.lock() = Some(home.to_str().unwrap().to_string());

        // Mirrors Android's 1 MB Java / Kotlin coroutine / Binder thread stack.
        let handle = std::thread::Builder::new()
            .name("android-1mb-caller".into())
            .stack_size(1024 * 1024)
            .spawn(move || {
                super::validate_config(yaml.to_string()).expect("validate_config");
                let rc = super::start_engine_with_captive_portal(
                    None,
                    None,
                    None,
                    crate::engine::DnsUpstreams::Builtin,
                    false,
                    crate::engine::CaptivePortalPolicy::default(),
                );
                let err = super::get_error();
                assert_eq!(rc, 0, "start_engine failed: {err}");
                crate::live_dns::switch(crate::engine::DnsUpstreams::Profile)
                    .expect("live_dns::switch");
                super::stop_engine();
            })
            .expect("spawn 1 MB caller thread");

        let joined = handle.join();
        super::stop_engine();
        *crate::HOME_DIR.lock() = None;
        meow_common::logbook::uninstall();
        let _ = std::fs::remove_dir_all(&dir);
        joined.expect("1 MB caller thread panicked");
    }

    #[test]
    fn v0_34_protocols_and_quic_dns_are_compiled_in() {
        // Throwaway test key material (not real credentials).
        const MASQUE_SEC1: &str = "MHcCAQEEIJCrtswrYZwmb8p21CcYA0rvN/udndmQtFJZPKNTbEGDoAoGCCqGSM49AwEHoUQDQgAE+D4id65dWu1FAYkhNCsuxGJxjMqQ9SGjxi1TAiyotUpW03Jrm/J4Z3j7r6kx+BOyOXZG1yQNzVm8ssSSUCobBg==";
        const MASQUE_SPKI: &str = "MFkwEwYHKoZIzj0CAQYIKoZIzj0DAQcDQgAE+D4id65dWu1FAYkhNCsuxGJxjMqQ9SGjxi1TAiyotUpW03Jrm/J4Z3j7r6kx+BOyOXZG1yQNzVm8ssSSUCobBg==";
        let yaml = format!(
            "\
dns:
  nameserver:
    - quic://1.1.1.1
proxies:
  - name: ss-obfs
    type: ss
    server: 192.0.2.1
    port: 8388
    cipher: aes-128-gcm
    password: secret
    plugin: obfs
    plugin-opts:
      mode: tls
      host: example.test
  - name: ss-v2ray
    type: ss
    server: 192.0.2.2
    port: 8388
    cipher: aes-128-gcm
    password: secret
    plugin: v2ray-plugin
    plugin-opts:
      mode: websocket
      host: example.test
  - name: tuic-node
    type: tuic
    server: 192.0.2.3
    port: 443
    uuid: 3c7b0f6e-2f19-4e7a-9f3b-5a1c8d2e6b40
    password: secret
  - name: wg-node
    type: wireguard
    server: 192.0.2.4
    port: 51820
    private-key: dwdtCnMYpX08FsFyUbJmRd9ML4frwJkqsXf7pR25LCo=
    public-key: 3p7bfXt9wbTTW2HC7OQ1Nz+DQ8hbeGdNrfx+FG+IK08=
    ip: 10.0.0.2/32
  - name: masque-node
    type: masque
    server: 192.0.2.5
    port: 443
    private-key: {MASQUE_SEC1}
    public-key: {MASQUE_SPKI}
    ip: 172.16.0.2/32
  - name: ts-node
    type: tailscale
    hostname: meow-android-test
rules:
  - MATCH,DIRECT
"
        );
        let stripped =
            crate::engine::strip_and_inject(&yaml, crate::engine::DnsUpstreams::Profile, false)
                .expect("strip_and_inject");
        let cfg =
            crate::block_on_worker(
                async move { meow_config::load_config_from_str(&stripped).await },
            )
            .expect("all v0.34.1 protocols and QUIC DNS should parse");
        for name in [
            "ss-obfs",
            "ss-v2ray",
            "tuic-node",
            "wg-node",
            "masque-node",
            "ts-node",
        ] {
            assert!(
                cfg.proxies.contains_key(name),
                "missing parsed proxy '{name}'"
            );
        }
    }
}
