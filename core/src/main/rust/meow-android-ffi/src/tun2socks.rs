//! tun2socks using lwip netstack: reads raw IP packets from the Android
//! TUN fd, routes TCP through a userspace TCP/IP stack (lwip), and
//! dispatches every accepted flow in-process via
//! `meow_tunnel::tcp::handle_tcp` — same pattern as meow-ios.
//!
//! DNS is handled in-process: UDP/53 packets are intercepted pre-stack and
//! every query goes to `DnsServer::handle_query` — A/AAAA for fake-IP
//! synthesis, other qtypes forwarded over the same upstreams. No loopback
//! DNS server socket exists.

use crate::engine;
use crate::logging;
use crate::owner;
use futures::{SinkExt, StreamExt};
use meow_common::{ConnType, Metadata, Network, ProxyConn};
use meow_dns::DnsServer;
use meow_tunnel::tunnel::TunnelInner;
use meow_tunnel::udp::{UdpFlushWatch, UdpSession};
use parking_lot::Mutex;
use std::collections::HashMap;
use std::io;
use std::net::SocketAddr;
use std::os::raw::c_void;
use std::os::unix::io::RawFd;
use std::pin::Pin;
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::sync::Arc;
use std::task::{Context, Poll};
use std::time::{Duration, SystemTime, UNIX_EPOCH};
use tokio::io::unix::AsyncFd;
use tokio::io::{AsyncRead, AsyncWrite, Interest, ReadBuf};
use tokio::sync::{mpsc, watch, Notify, Semaphore};
use tokio::task::JoinHandle;
use tracing::{trace, warn};

type UdpMsg = (Vec<u8>, SocketAddr, SocketAddr);
type AnyIpPktFrame = Vec<u8>;
type FlowTasks = Mutex<Vec<JoinHandle<()>>>;
type NatKey = (SocketAddr, SocketAddr);
/// The NAT session each running reply reader serves, by NAT key. Holding the
/// session (not just the key) lets a replacement session get its own reader
/// while the evicted one's reader is still winding down.
type ReplyReaders = Arc<Mutex<HashMap<NatKey, ReplyReader>>>;

struct ReplyReader {
    session: Arc<UdpSession>,
    // The reader drops its sender after cleaning up the NAT entry.
    closed: watch::Receiver<()>,
}

static TUN2SOCKS_ACTIVE: AtomicBool = AtomicBool::new(false);
static TUN2SOCKS_STOP_REQUESTED: AtomicBool = AtomicBool::new(false);
// Wakes the TUN reader, which sleeps until the fd is readable and so would
// not notice the flag above on an idle VPN.
static TUN2SOCKS_STOP_NOTIFY: Notify = Notify::const_new();
// Handle of the running session's top-level task, so `stop()` can wait for
// it to finish touching the TUN fd before Kotlin closes it.
static TUN2SOCKS_TASK: Mutex<Option<JoinHandle<()>>> = Mutex::new(None);
const TUN2SOCKS_STOP_TIMEOUT: Duration = Duration::from_secs(3);

const DNS_BURST_CAP: usize = 256;
const DNS_TASK_TIMEOUT: Duration = Duration::from_secs(5);
static DNS_CAP_LOG_LAST_MS: AtomicU64 = AtomicU64::new(0);

const UDP_FLOW_QUEUE_CAP: usize = 64;
// Allow 64 full queues of ordinary MTU-sized datagrams across the TUN.
// Charge the first packet too, including for tiny or empty datagrams.
const UDP_MIN_CHARGE: usize = 2048;
const UDP_QUEUE_BYTES: usize = 64 * UDP_FLOW_QUEUE_CAP * UDP_MIN_CHARGE;
const UDP_SETUP_CAP: usize = 256;

struct PendingDatagram {
    bytes: Vec<u8>,
    _charge: tokio::sync::OwnedSemaphorePermit,
}

impl PendingDatagram {
    fn admit(bytes: Vec<u8>, budget: &Arc<Semaphore>) -> Option<Self> {
        let cost = u32::try_from(bytes.capacity().max(UDP_MIN_CHARGE)).ok()?;
        let charge = Arc::clone(budget).try_acquire_many_owned(cost).ok()?;
        Some(Self {
            bytes,
            _charge: charge,
        })
    }
}

/// How often a UDP reply reader checks whether its session is still live.
/// A DIRECT session's read never ends on its own, so this bounds how long a
/// reader outlives a swept (or flushed) session.
const UDP_REPLY_CHECK_INTERVAL: Duration = Duration::from_secs(5);

fn warn_capped(slot: &AtomicU64, msg: &str) {
    let now_ms = SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_millis() as u64)
        .unwrap_or(0);
    let last = slot.load(Ordering::Relaxed);
    if now_ms.saturating_sub(last) >= 1000
        && slot
            .compare_exchange(last, now_ms, Ordering::Relaxed, Ordering::Relaxed)
            .is_ok()
    {
        warn!("{}", msg);
    }
}

pub fn start(fd: i32, _dns_port: u16) -> Result<(), String> {
    // Serialize publication with stop: a successful start always has a join
    // handle before a host stop can return and close its fd.
    let mut task = TUN2SOCKS_TASK.lock();
    if TUN2SOCKS_ACTIVE
        .compare_exchange(false, true, Ordering::SeqCst, Ordering::SeqCst)
        .is_err()
    {
        return Err("tun2socks already running".into());
    }
    TUN2SOCKS_STOP_REQUESTED.store(false, Ordering::SeqCst);

    logging::bridge_log(&format!("tun2socks starting: fd={}", fd));

    if let Err(error) = set_nonblocking(fd) {
        TUN2SOCKS_ACTIVE.store(false, Ordering::SeqCst);
        return Err(error.to_string());
    }

    let rt = crate::get_runtime();
    let handle = rt.spawn(async move {
        if let Err(e) = run_tun2socks(fd).await {
            logging::bridge_log(&format!("tun2socks error: {}", e));
        }
        TUN2SOCKS_STOP_REQUESTED.store(false, Ordering::SeqCst);
        TUN2SOCKS_ACTIVE.store(false, Ordering::SeqCst);
        logging::bridge_log("tun2socks exited");
    });
    *task = Some(handle);

    Ok(())
}

// Establish the reader/writer precondition before publishing a session. Keep
// all existing status flags and report either fcntl failure to the JNI caller.
fn set_nonblocking(fd: RawFd) -> io::Result<()> {
    let flags = unsafe { libc::fcntl(fd, libc::F_GETFL) };
    if flags < 0 || unsafe { libc::fcntl(fd, libc::F_SETFL, flags | libc::O_NONBLOCK) } < 0 {
        return Err(io::Error::last_os_error());
    }
    Ok(())
}

/// JNI callers join the reader, writer and lwIP core before Kotlin closes
/// the fd. A runtime caller only requests stop and retains the join handle.
pub fn stop() {
    let mut task = TUN2SOCKS_TASK.lock();
    TUN2SOCKS_STOP_REQUESTED.store(true, Ordering::SeqCst);
    TUN2SOCKS_STOP_NOTIFY.notify_waiters();
    if tokio::runtime::Handle::try_current().is_ok() {
        return;
    }
    let Some(mut handle) = task.take() else {
        return;
    };
    crate::get_runtime().block_on(async {
        if tokio::time::timeout(TUN2SOCKS_STOP_TIMEOUT, &mut handle)
            .await
            .is_err()
        {
            // A timeout is diagnostic, never permission to detach tasks that
            // can still touch the host fd or lwIP's process-global state.
            logging::bridge_log("tun2socks: waiting for shutdown beyond budget");
            let _ = handle.await;
        }
    });
}

// ---------------------------------------------------------------------------
// Main tun2socks loop
// ---------------------------------------------------------------------------

async fn run_tun2socks(fd: RawFd) -> io::Result<()> {
    logging::bridge_log("tun2socks: building lwip netstack");

    let (mut stack, mut tcp_listener, udp_socket) =
        lwip::NetStack::with_buffer_size(1024, 256).map_err(|e| io::Error::other(e.to_string()))?;

    let (udp_write, mut udp_read) = udp_socket.split();

    let (udp_reply_tx, mut udp_reply_rx) = mpsc::channel::<UdpMsg>(256);
    let udp = Arc::new(UdpDispatch {
        queues: Mutex::new(HashMap::new()),
        budget: Arc::new(Semaphore::new(UDP_QUEUE_BYTES)),
        setups: Semaphore::new(UDP_SETUP_CAP),
        reply_tx: udp_reply_tx,
        reply_readers: Arc::new(Mutex::new(HashMap::new())),
        reply_tasks: FlowTasks::default(),
    });

    let (stack_ingress_tx, mut stack_ingress_rx) = mpsc::channel::<AnyIpPktFrame>(256);
    let (egress_tx, mut egress_rx) = mpsc::unbounded_channel::<Vec<u8>>();
    let dns_sem = Arc::new(Semaphore::new(DNS_BURST_CAP));
    let flow_tasks = Arc::new(FlowTasks::default());

    let egress_tx_lwip = egress_tx.clone();
    let udp_lwip = udp.clone();
    let flow_tasks_lwip = flow_tasks.clone();
    let flow_tasks_dns = flow_tasks.clone();
    // lwip's Rust listener/socket wrappers are backed by C callbacks that
    // mutate Rust queues and wakers through raw pointers. Keep all wrapper
    // polling and UDP writes on one task; detached tasks only own accepted
    // streams or proxy-side work.
    let lwip_handle = tokio::spawn(async move {
        loop {
            tokio::select! {
                pkt = stack_ingress_rx.recv() => {
                    match pkt {
                        Some(frame) => {
                            if let Err(e) = stack.send(frame).await {
                                logging::bridge_log(&format!("stack send error: {}", e));
                                break;
                            }
                        }
                        None => break,
                    }
                }
                pkt = stack.next() => {
                    match pkt {
                        Some(Ok(frame)) => { let _ = egress_tx_lwip.send(frame); }
                        Some(Err(e)) => {
                            logging::bridge_log(&format!("stack recv error: {}", e));
                            break;
                        }
                        None => break,
                    }
                }
                accepted = tcp_listener.next() => {
                    match accepted {
                        Some((stream, local_addr, remote_addr)) => {
                            if remote_addr.port() == 53 {
                                drop(stream);
                                continue;
                            }
                            let handle = tokio::spawn(async move {
                                dispatch_tcp(stream, local_addr, remote_addr).await;
                            });
                            track_flow_task(&flow_tasks_lwip, handle);
                        }
                        None => break,
                    }
                }
                udp_pkt = udp_read.next() => {
                    match udp_pkt {
                        Some((payload, src, dst)) => {
                            udp_lwip.enqueue((src, dst), payload, &flow_tasks_lwip);
                        }
                        None => break,
                    }
                }
                msg = udp_reply_rx.recv() => {
                    match msg {
                        Some(msg) => {
                            if let Err(e) = udp_write.send_to(&msg.0, &msg.1, &msg.2) {
                                logging::bridge_log(&format!("tun2socks: UDP reply send error: {}", e));
                                break;
                            }
                        }
                        None => break,
                    }
                }
            }
        }
    });

    let tun_writer_handle = tokio::spawn(async move {
        while let Some(pkt) = egress_rx.recv().await {
            let mut retries = 0u32;
            loop {
                let written = unsafe { libc::write(fd, pkt.as_ptr() as *const c_void, pkt.len()) };
                if written >= 0 {
                    break;
                }
                let errno = std::io::Error::last_os_error().raw_os_error().unwrap_or(0);
                if errno == libc::EAGAIN && retries < 3 {
                    retries += 1;
                    tokio::task::yield_now().await;
                    continue;
                }
                break;
            }
        }
    });

    // TUN reader: reads raw IP packets, intercepts DNS pre-stack. It sleeps in
    // epoll until the fd is readable: an idle VPN must not keep waking the
    // CPU, as polling the fd every 200 µs did (~750 wakeups a second).
    let tun_reader_handle = tokio::spawn(async move {
        // Taken before the flag is read: notify_waiters() reaches a Notified
        // from the moment it exists, so a stop() in between is not lost.
        let stopped = TUN2SOCKS_STOP_NOTIFY.notified();
        tokio::pin!(stopped);
        if TUN2SOCKS_STOP_REQUESTED.load(Ordering::SeqCst) {
            return;
        }
        // Dropped when this task ends, which stop() waits for, so the fd
        // leaves epoll before Kotlin closes it.
        // SAFETY: for that reason `fd` stays open, and the same TUN, for the
        // AsyncFd's whole life.
        let tun = match unsafe { AsyncFd::register_with_interest(fd, Interest::READABLE) } {
            Ok(tun) => tun,
            Err(e) => {
                logging::bridge_log(&format!("tun2socks: cannot poll the TUN fd: {}", e));
                return;
            }
        };
        let mut read_buf = vec![0u8; 65535];

        loop {
            let mut ready = tokio::select! {
                _ = &mut stopped => break,
                ready = tun.readable() => match ready {
                    Ok(ready) => ready,
                    Err(e) => {
                        logging::bridge_log(&format!("tun2socks: TUN poll error: {}", e));
                        break;
                    }
                },
            };

            loop {
                let n =
                    unsafe { libc::read(fd, read_buf.as_mut_ptr() as *mut c_void, read_buf.len()) };
                if n <= 0 {
                    // EAGAIN: drained. Any other failure also waits for the
                    // next packet rather than retrying at once, which would
                    // spin.
                    ready.clear_ready();
                    break;
                }
                let n = n as usize;
                let ip_data = &read_buf[..n];

                // In-process DNS: intercept UDP/53 pre-stack.
                if parse_udp_packet(ip_data).is_some_and(|p| p.dst_port == 53) {
                    let permit = match dns_sem.clone().try_acquire_owned() {
                        Ok(p) => p,
                        Err(_) => {
                            warn_capped(
                                &DNS_CAP_LOG_LAST_MS,
                                "tun2socks: DNS burst cap reached, dropping query",
                            );
                            continue;
                        }
                    };
                    let request = ip_data.to_vec();
                    let egress = egress_tx.clone();
                    let handle = tokio::spawn(async move {
                        let _permit = permit;
                        let work = async {
                            let Some(parsed) = parse_udp_packet(&request) else {
                                return;
                            };
                            // Every qtype, not just A/AAAA: HTTPS, TXT, MX,
                            // PTR, … then use the upstreams Settings' Built-in
                            // DNS switch picked, and HTTPS/SVCB answers for a
                            // fake-IP name lose the address hints that would
                            // route around it.
                            let Some(resolver) = crate::DNS_RESOLVER.read().clone() else {
                                trace!("tun2socks: DNS dropped — resolver not ready");
                                return;
                            };
                            let response_payload =
                                match DnsServer::handle_query(parsed.payload, &resolver).await {
                                    Ok(bytes) => bytes,
                                    Err(e) => {
                                        trace!("tun2socks: DnsServer::handle_query error: {}", e);
                                        return;
                                    }
                                };
                            let Some(reply_pkt) = build_udp_reply(&request, &response_payload)
                            else {
                                return;
                            };
                            let _ = egress.send(reply_pkt);
                        };
                        if tokio::time::timeout(DNS_TASK_TIMEOUT, work).await.is_err() {
                            trace!(
                                "tun2socks: DNS task exceeded {:?}, aborting",
                                DNS_TASK_TIMEOUT
                            );
                        }
                    });
                    track_flow_task(&flow_tasks_dns, handle);
                    continue;
                }

                let frame: AnyIpPktFrame = ip_data.to_vec();
                if !send_ingress(&stack_ingress_tx, frame, &mut stopped).await {
                    return;
                }
            }
        }
    });

    let _ = tun_reader_handle.await;

    abort_flow_tasks(&flow_tasks).await;
    let _ = lwip_handle.await;
    abort_flow_tasks(&flow_tasks).await;
    // Closing lwIP's reply receiver wakes idle readers as well as active
    // ones. No dispatch task can start another reader after the joins above.
    let reply_tasks = std::mem::take(&mut *udp.reply_tasks.lock());
    for reader in reply_tasks {
        let _ = reader.await;
    }
    tun_writer_handle.abort();
    let _ = tun_writer_handle.await;

    logging::bridge_log("tun2socks: exiting");
    Ok(())
}

async fn send_ingress(
    tx: &mpsc::Sender<AnyIpPktFrame>,
    frame: AnyIpPktFrame,
    stopped: &mut (impl std::future::Future<Output = ()> + Unpin),
) -> bool {
    // A full ingress queue must not hide stop from the TUN reader. Cancelling
    // send drops this whole packet; it never leaves a partial frame queued.
    tokio::select! {
        biased;
        () = stopped => false,
        result = tx.send(frame) => result.is_ok(),
    }
}

fn track_flow_task(flow_tasks: &FlowTasks, handle: JoinHandle<()>) {
    let mut tasks = flow_tasks.lock();
    tasks.retain(|task| !task.is_finished());
    tasks.push(handle);
}

async fn abort_flow_tasks(flow_tasks: &FlowTasks) {
    let tasks = {
        let mut tasks = flow_tasks.lock();
        tasks.drain(..).collect::<Vec<_>>()
    };
    for task in tasks {
        task.abort();
        let _ = task.await;
    }
}

// ---------------------------------------------------------------------------
// TCP dispatch
// ---------------------------------------------------------------------------

async fn dispatch_tcp(stream: lwip::TcpStream, src_addr: SocketAddr, dst_addr: SocketAddr) {
    let tunnel = match engine::tunnel() {
        Some(t) => t,
        None => {
            warn!(
                "tun2socks: TCP {} -> {} dropped: engine not running",
                src_addr, dst_addr
            );
            return;
        }
    };

    tracing::debug!("tun2socks: dispatch {} -> {}", src_addr, dst_addr);

    let mut metadata = Metadata {
        network: Network::Tcp,
        conn_type: ConnType::Inner,
        src_ip: Some(src_addr.ip()),
        src_port: src_addr.port(),
        dst_ip: Some(dst_addr.ip()),
        dst_port: dst_addr.port(),
        ..Default::default()
    };
    let inner = tunnel.inner().clone();
    if let Some(policy) = engine::active_captive_portal() {
        apply_captive_portal_bypass(
            &mut metadata,
            dst_addr.ip(),
            &inner.resolver(),
            *inner.mode.read(),
            &policy,
        );
    }
    apply_owner(
        &mut metadata,
        owner::lookup(owner::IPPROTO_TCP, src_addr, dst_addr).await,
    );

    let proxy_conn: Box<dyn ProxyConn> = Box::new(NetstackConn(stream));
    meow_tunnel::tcp::handle_tcp(&inner, proxy_conn, metadata).await;
    tracing::debug!("tun2socks: flow done {} -> {}", src_addr, dst_addr);
}

/// Ensures captive-portal flows resolve back to their hostname when `fake-ip-filter`
/// returned a real IP (including on newer meow-rs versions that scope snooping to
/// `ConnType::Tun`) and force `DIRECT` even under `Global` mode — for both
/// domain rules and raw gateway IP/CIDR literals like `1.2.3.4/32` — so pre-auth
/// Wi-Fi portals do not deadlock behind an unreachable proxy.
fn apply_captive_portal_bypass(
    metadata: &mut Metadata,
    dst_ip: std::net::IpAddr,
    resolver: &meow_dns::Resolver,
    mode: meow_common::TunnelMode,
    policy: &engine::CaptivePortalPolicy,
) {
    if !policy.is_enabled() {
        return;
    }
    let in_fake_ip = resolver.in_fake_ip_range(dst_ip);
    let mut matched = !in_fake_ip && policy.matches_ip(dst_ip);
    if let Some(host) = resolver.reverse_lookup(dst_ip) {
        if policy.matches_host(&host) {
            matched = true;
            if !in_fake_ip && metadata.host.is_empty() {
                metadata.host = host;
                metadata.dns_mode = meow_common::DnsMode::Mapping;
            }
        }
    }
    if matched && mode == meow_common::TunnelMode::Global {
        metadata.set_special_route(Some("DIRECT"), None);
    }
}

/// Tag a flow with the app that opened it (see [`owner`]): the uid feeds
/// UID rules, the package name PROCESS-NAME rules and the connections list.
fn apply_owner(metadata: &mut Metadata, owner: Option<owner::Owner>) {
    let Some(owner) = owner else {
        return;
    };
    metadata.uid = Some(owner.uid);
    if let Some(package) = owner.package {
        metadata.process = (&*package).into();
    }
}

struct NetstackConn(lwip::TcpStream);

impl AsyncRead for NetstackConn {
    fn poll_read(
        mut self: Pin<&mut Self>,
        cx: &mut Context<'_>,
        buf: &mut ReadBuf<'_>,
    ) -> Poll<io::Result<()>> {
        Pin::new(&mut self.0).poll_read(cx, buf)
    }
}

impl AsyncWrite for NetstackConn {
    fn poll_write(
        mut self: Pin<&mut Self>,
        cx: &mut Context<'_>,
        buf: &[u8],
    ) -> Poll<io::Result<usize>> {
        Pin::new(&mut self.0).poll_write(cx, buf)
    }

    fn poll_flush(mut self: Pin<&mut Self>, cx: &mut Context<'_>) -> Poll<io::Result<()>> {
        Pin::new(&mut self.0).poll_flush(cx)
    }

    fn poll_shutdown(mut self: Pin<&mut Self>, cx: &mut Context<'_>) -> Poll<io::Result<()>> {
        Pin::new(&mut self.0).poll_shutdown(cx)
    }
}

impl ProxyConn for NetstackConn {}

// ---------------------------------------------------------------------------
// UDP dispatch
// ---------------------------------------------------------------------------

struct UdpDispatch {
    // Keyed by the addresses from lwIP, before fake-IP rewriting or DNS.
    queues: Mutex<HashMap<NatKey, UdpQueue>>,
    budget: Arc<Semaphore>,
    setups: Semaphore,
    reply_tx: mpsc::Sender<UdpMsg>,
    reply_readers: ReplyReaders,
    reply_tasks: FlowTasks,
}

struct UdpQueue {
    tx: mpsc::Sender<PendingDatagram>,
    flush: UdpFlushWatch,
}

impl UdpDispatch {
    fn enqueue(self: &Arc<Self>, key: NatKey, payload: Vec<u8>, flow_tasks: &FlowTasks) {
        let Some(payload) = PendingDatagram::admit(payload, &self.budget) else {
            return;
        };
        let mut queues = self.queues.lock();
        let payload =
            if let Some(queue) = queues.get(&key).filter(|queue| !queue.flush.is_flushed()) {
                match queue.tx.try_send(payload) {
                    Err(mpsc::error::TrySendError::Closed(payload)) => payload,
                    // A full queue only loses the new datagram.
                    _ => return,
                }
            } else {
                payload
            };
        let Some(tunnel) = engine::tunnel() else {
            return;
        };
        let inner = tunnel.inner();
        let flush = inner.udp_flush_watch();
        let queue_flush = inner.udp_flush_watch();
        // Both watches belong to the same admission. A concurrent flush
        // discards this packet before it can enter a replacement flow.
        if flush.is_flushed() {
            return;
        }
        let (tx, rx) = mpsc::channel(UDP_FLOW_QUEUE_CAP);
        queues.insert(
            key,
            UdpQueue {
                tx: tx.clone(),
                flush: queue_flush,
            },
        );
        let udp = Arc::clone(self);
        let inner = Arc::clone(inner);
        track_flow_task(
            flow_tasks,
            tokio::spawn(udp.run(key, payload, rx, tx, inner, flush)),
        );
    }

    async fn run(
        self: Arc<Self>,
        key: NatKey,
        mut payload: PendingDatagram,
        mut rx: mpsc::Receiver<PendingDatagram>,
        tx: mpsc::Sender<PendingDatagram>,
        inner: Arc<TunnelInner>,
        mut flush: UdpFlushWatch,
    ) {
        loop {
            let closed = tokio::select! {
                biased;
                () = flush.flushed() => break,
                result = dispatch_udp(payload, key, &self, &inner) => result,
            };
            if let Some(mut closed) = closed {
                tokio::select! {
                    biased;
                    () = flush.flushed() => break,
                    next = rx.recv() => {
                        let Some(next) = next else { return };
                        payload = next;
                        continue;
                    }
                    _ = closed.changed() => {}
                }
            }
            // The association ended or setup failed. Under the same lock as
            // enqueue, either take the next queued packet (which can redial)
            // or retire the empty queue so the next arrival starts a worker.
            let mut queues = self.queues.lock();
            if !queues
                .get(&key)
                .is_some_and(|queue| tx.same_channel(&queue.tx))
            {
                return;
            }
            match rx.try_recv() {
                Ok(next) => payload = next,
                Err(_) => {
                    queues.remove(&key);
                    return;
                }
            }
        }
        let mut queues = self.queues.lock();
        if queues
            .get(&key)
            .is_some_and(|queue| tx.same_channel(&queue.tx))
        {
            queues.remove(&key);
        }
    }
}

async fn dispatch_udp(
    payload: PendingDatagram,
    (src, dst): NatKey,
    udp: &UdpDispatch,
    inner: &Arc<TunnelInner>,
) -> Option<watch::Receiver<()>> {
    let reader_flush = inner.udp_flush_watch();

    let mut metadata = Metadata {
        network: Network::Udp,
        conn_type: ConnType::Inner,
        src_ip: Some(src.ip()),
        src_port: src.port(),
        dst_ip: Some(dst.ip()),
        dst_port: dst.port(),
        ..Default::default()
    };

    if let Some(policy) = engine::active_captive_portal() {
        apply_captive_portal_bypass(
            &mut metadata,
            dst.ip(),
            &inner.resolver(),
            *inner.mode.read(),
            &policy,
        );
    }

    // Derive the NAT key exactly as `handle_udp` does, so the session it
    // creates is the one found below. An unmapped fake-IP is dropped (#618),
    // and a fake-IP rewritten back to its hostname still needs a real
    // address even when no rule asks for one.
    if matches!(
        inner.pre_handle_metadata(&mut metadata),
        meow_tunnel::PreHandleVerdict::Drop
    ) {
        return None;
    }
    inner.pre_resolve(&mut metadata).await;
    if metadata.dst_ip.is_none() && !metadata.host.is_empty() {
        metadata.dst_ip = inner.resolver().resolve_ip_real(&metadata.host).await;
    }
    let resolved_ip = metadata.dst_ip?;
    let key = (src, SocketAddr::new(resolved_ip, metadata.dst_port));

    // Rules run once per flow, on the packet that opens its session; the
    // packets after it skip the owner lookup's binder round trip.
    let _setup;
    if !inner.nat_table.contains_key(&key) {
        // Waiting holds only this flow's charged packet, never the lwIP loop.
        _setup = udp.setups.acquire().await.ok()?;
        apply_owner(
            &mut metadata,
            owner::lookup(owner::IPPROTO_UDP, src, dst).await,
        );
    }

    if reader_flush.is_flushed() {
        return None;
    }
    meow_tunnel::udp::handle_udp(inner, &payload.bytes, src, metadata).await;
    if reader_flush.is_flushed() {
        return None;
    }

    let session = inner.nat_table.get(&key).map(|r| Arc::clone(r.value()))?;
    let mut readers = udp.reply_readers.lock();
    if let Some(reader) = readers
        .get(&key)
        .filter(|reader| Arc::ptr_eq(&reader.session, &session))
    {
        return Some(reader.closed.clone());
    }
    let (alive, closed) = watch::channel(());
    readers.insert(
        key,
        ReplyReader {
            session: Arc::clone(&session),
            closed: closed.clone(),
        },
    );
    track_flow_task(
        &udp.reply_tasks,
        spawn_udp_reply_reader(
            key,
            session,
            (src, dst),
            udp,
            Arc::clone(inner),
            alive,
            reader_flush,
        ),
    );
    Some(closed)
}

fn spawn_udp_reply_reader(
    key: NatKey,
    session: Arc<UdpSession>,
    (app_src, app_dst): NatKey,
    udp: &UdpDispatch,
    tunnel_inner: Arc<meow_tunnel::tunnel::TunnelInner>,
    alive: watch::Sender<()>,
    mut flush: UdpFlushWatch,
) -> JoinHandle<()> {
    let reply_tx = udp.reply_tx.clone();
    let reply_readers = udp.reply_readers.clone();
    tokio::spawn(async move {
        let relay = relay_udp_replies(&session, app_src, app_dst, &reply_tx);
        tokio::pin!(relay);
        // The read is polled in place rather than raced against a timeout:
        // cancelling a read mid-datagram would desync a stream-framed
        // (Trojan, VLESS, …) packet conn.
        let mut check = tokio::time::interval(UDP_REPLY_CHECK_INTERVAL);
        check.tick().await;
        loop {
            tokio::select! {
                biased;
                () = flush.flushed() => break,
                () = &mut relay => break,
                () = reply_tx.closed() => break,
                _ = check.tick() => {
                    // Stop once the session left the NAT table (swept, failed
                    // a write, flushed) or went idle both ways.
                    let live = tunnel_inner
                        .nat_table
                        .get(&key)
                        .is_some_and(|s| Arc::ptr_eq(s.value(), &session));
                    if !live || session.idle_for() >= meow_tunnel::udp::DEFAULT_UDP_IDLE {
                        break;
                    }
                }
            }
        }
        // Compare-and-remove: a newer session under the same key keeps its
        // NAT entry and its own reader.
        tunnel_inner
            .nat_table
            .remove_if(&key, |_, s| Arc::ptr_eq(s, &session));
        let mut readers = reply_readers.lock();
        if readers
            .get(&key)
            .is_some_and(|reader| Arc::ptr_eq(&reader.session, &session))
        {
            readers.remove(&key);
        }
        drop(alive);
    })
}

// Keep a single in-place read for stream-framed adapters. A full-size buffer
// avoids both silent truncation and buffer-too-small errors on legal replies.
async fn relay_udp_replies(
    session: &UdpSession,
    app_src: SocketAddr,
    app_dst: SocketAddr,
    reply_tx: &mpsc::Sender<UdpMsg>,
) {
    let mut buf = vec![0u8; 65535];
    while let Ok((n, _from)) = session.conn.read_packet(&mut buf).await {
        // Replies are activity too: refresh the NAT sweeper's idle clock.
        session.touch();
        let msg: UdpMsg = (buf[..n].to_vec(), app_dst, app_src);
        // Backpressure loses this datagram without ending the association.
        if matches!(
            reply_tx.try_send(msg),
            Err(mpsc::error::TrySendError::Closed(_))
        ) {
            break;
        }
    }
}

// ---------------------------------------------------------------------------
// UDP / IP packet helpers
// ---------------------------------------------------------------------------

struct ParsedUdp<'a> {
    dst_port: u16,
    payload: &'a [u8],
}

fn parse_udp_packet(ip_data: &[u8]) -> Option<ParsedUdp<'_>> {
    if ip_data.len() < 28 {
        return None;
    }
    if (ip_data[0] >> 4) != 4 {
        return None;
    }
    if ip_data[9] != 17 {
        return None;
    }
    let ihl = (ip_data[0] & 0x0F) as usize * 4;
    if ip_data.len() < ihl + 8 {
        return None;
    }
    let dst_port = u16::from_be_bytes([ip_data[ihl + 2], ip_data[ihl + 3]]);
    let udp_len = u16::from_be_bytes([ip_data[ihl + 4], ip_data[ihl + 5]]) as usize;
    let start = ihl + 8;
    let end = (ihl + udp_len).min(ip_data.len());
    if start > end {
        return None;
    }
    Some(ParsedUdp {
        dst_port,
        payload: &ip_data[start..end],
    })
}

fn build_udp_reply(orig_ip_data: &[u8], reply_payload: &[u8]) -> Option<Vec<u8>> {
    if orig_ip_data.len() < 28 || (orig_ip_data[0] >> 4) != 4 || orig_ip_data[9] != 17 {
        return None;
    }
    let ihl = (orig_ip_data[0] & 0x0F) as usize * 4;
    if ihl < 20 || orig_ip_data.len() < ihl + 8 {
        return None;
    }
    let total_len = 20u16
        .checked_add(8)
        .and_then(|n| n.checked_add(u16::try_from(reply_payload.len()).ok()?))?;
    let udp_len = 8u16.checked_add(u16::try_from(reply_payload.len()).ok()?)?;

    let mut pkt = Vec::with_capacity(usize::from(total_len));
    pkt.push(0x45);
    pkt.push(0x00);
    pkt.extend_from_slice(&total_len.to_be_bytes());
    pkt.extend_from_slice(&[0, 0]);
    pkt.extend_from_slice(&[0x40, 0x00]);
    pkt.push(64);
    pkt.push(17);
    pkt.extend_from_slice(&[0, 0]);
    pkt.extend_from_slice(&orig_ip_data[16..20]); // src = original dst
    pkt.extend_from_slice(&orig_ip_data[12..16]); // dst = original src

    let cksum = ipv4_header_checksum(&pkt[0..20]);
    pkt[10..12].copy_from_slice(&cksum.to_be_bytes());

    pkt.extend_from_slice(&orig_ip_data[ihl + 2..ihl + 4]); // src port = original dst port
    pkt.extend_from_slice(&orig_ip_data[ihl..ihl + 2]); // dst port = original src port
    pkt.extend_from_slice(&udp_len.to_be_bytes());
    pkt.extend_from_slice(&[0, 0]);
    pkt.extend_from_slice(reply_payload);

    Some(pkt)
}

fn ipv4_header_checksum(h: &[u8]) -> u16 {
    let mut s: u32 = 0;
    for i in (0..h.len()).step_by(2) {
        s += if i + 1 < h.len() {
            ((h[i] as u32) << 8) | h[i + 1] as u32
        } else {
            (h[i] as u32) << 8
        };
    }
    while s >> 16 != 0 {
        s = (s & 0xFFFF) + (s >> 16);
    }
    !s as u16
}

#[cfg(test)]
mod tests {
    #[tokio::test]
    async fn full_ingress_queue_does_not_delay_stop() {
        let (tx, mut rx) = mpsc::channel(1);
        tx.send(vec![1]).await.unwrap();
        let notify = Notify::new();
        let stopped = notify.notified();
        tokio::pin!(stopped);
        let pending = send_ingress(&tx, vec![2], &mut stopped);
        tokio::pin!(pending);
        tokio::select! {
            biased;
            _ = &mut pending => panic!("full queue must wait"),
            _ = tokio::task::yield_now() => {}
        }
        notify.notify_waiters();
        let sent = tokio::time::timeout(Duration::from_millis(100), &mut pending)
            .await
            .expect("stop must cancel a full-queue wait");
        assert!(!sent);
        assert_eq!(rx.recv().await, Some(vec![1]));
        assert!(rx.try_recv().is_err(), "cancelled frame must not be queued");
    }

    #[tokio::test]
    async fn stop_wins_over_a_ready_ingress_queue() {
        let (tx, mut rx) = mpsc::channel(1);
        let notify = Notify::new();
        let stopped = notify.notified();
        tokio::pin!(stopped);
        notify.notify_waiters();
        assert!(!send_ingress(&tx, vec![1], &mut stopped).await);
        assert!(rx.try_recv().is_err());
    }

    #[tokio::test]
    async fn ingress_send_preserves_packets_and_reports_closed_queue() {
        let (tx, mut rx) = mpsc::channel(1);
        let notify = Notify::new();
        let stopped = notify.notified();
        tokio::pin!(stopped);
        assert!(send_ingress(&tx, vec![1, 2, 3], &mut stopped).await);
        assert_eq!(rx.recv().await, Some(vec![1, 2, 3]));
        drop(rx);
        assert!(!send_ingress(&tx, vec![4], &mut stopped).await);
    }

    #[test]
    fn nonblocking_setup_preserves_existing_flags() {
        use std::os::fd::AsRawFd;
        let (socket, _peer) = std::os::unix::net::UnixStream::pair().unwrap();
        let fd = socket.as_raw_fd();
        let before = unsafe { libc::fcntl(fd, libc::F_GETFL) };
        assert!(before >= 0);
        set_nonblocking(fd).unwrap();
        let after = unsafe { libc::fcntl(fd, libc::F_GETFL) };
        assert_eq!(after, before | libc::O_NONBLOCK);
        set_nonblocking(fd).unwrap();
        assert_eq!(unsafe { libc::fcntl(fd, libc::F_GETFL) }, after);
    }

    #[cfg(target_os = "linux")]
    #[test]
    fn setfl_failure_does_not_publish_or_leave_active_session() {
        use std::os::fd::{AsRawFd, FromRawFd, OwnedFd};
        let _serial = SERIAL.lock();
        let path = std::ffi::CString::new("/dev/null").unwrap();
        let raw = unsafe { libc::open(path.as_ptr(), libc::O_PATH | libc::O_CLOEXEC) };
        assert!(raw >= 0);
        let fd = unsafe { OwnedFd::from_raw_fd(raw) };
        assert!(unsafe { libc::fcntl(fd.as_raw_fd(), libc::F_GETFL) } >= 0);
        let result = start(fd.as_raw_fd(), 1053);
        let published = TUN2SOCKS_TASK.lock().is_some();
        if result.is_ok() {
            stop();
        }
        assert!(result.is_err(), "F_SETFL failure must reach the caller");
        assert!(!published);
        assert!(!TUN2SOCKS_ACTIVE.load(Ordering::SeqCst));
    }

    #[test]
    fn invalid_tun_fd_is_reported_before_session_publication() {
        let _serial = SERIAL.lock();
        let result = start(-1, 1053);
        let published = TUN2SOCKS_TASK.lock().is_some();
        // Clean up the old implementation before asserting its failure.
        if result.is_ok() {
            stop();
        }
        assert!(
            result.is_err(),
            "invalid fd must not report startup success"
        );
        assert!(!published, "failed setup must not publish a session");
        assert!(!TUN2SOCKS_ACTIVE.load(Ordering::SeqCst));
    }

    use super::*;
    use crate::test_support::{dns_query, from_the_profile_nameserver, txt_nameserver, SERIAL};
    use std::collections::HashSet;
    use std::net::{SocketAddrV4, UdpSocket};
    use std::os::fd::{FromRawFd, OwnedFd};
    use std::os::unix::net::UnixDatagram;
    use std::time::Instant;

    #[test]
    fn runtime_stop_leaves_the_join_for_the_fd_owner() {
        let _serial = SERIAL.lock();
        let rt = crate::get_runtime();
        let (release, blocked) = tokio::sync::oneshot::channel();
        *TUN2SOCKS_TASK.lock() = Some(rt.spawn(async move {
            let _ = blocked.await;
        }));

        rt.block_on(async { stop() });
        let retained = TUN2SOCKS_TASK.lock().is_some();
        release.send(()).unwrap();
        stop();
        assert!(retained, "runtime stop detached the session");
    }

    #[test]
    fn native_stop_deadline_does_not_detach_the_session() {
        let _serial = SERIAL.lock();
        let finished = Arc::new(AtomicBool::new(false));
        let flag = Arc::clone(&finished);
        *TUN2SOCKS_TASK.lock() = Some(crate::get_runtime().spawn(async move {
            tokio::time::sleep(TUN2SOCKS_STOP_TIMEOUT + Duration::from_millis(350)).await;
            flag.store(true, Ordering::SeqCst);
        }));

        stop();
        assert!(
            finished.load(Ordering::SeqCst),
            "deadline detached a live session"
        );
    }

    #[test]
    fn active_session_is_published_under_the_join_lock() {
        use std::os::fd::AsRawFd;
        let _serial = SERIAL.lock();
        let (tun, _peer) = std::os::unix::net::UnixDatagram::pair().unwrap();
        let fd = tun.as_raw_fd();
        let publication = TUN2SOCKS_TASK.lock();
        let (entered_tx, entered_rx) = std::sync::mpsc::channel();
        let active_before_publication = std::thread::scope(|scope| {
            let starter = scope.spawn(|| {
                entered_tx.send(()).unwrap();
                start(fd, 0).unwrap();
            });
            entered_rx.recv().unwrap();
            let deadline = Instant::now() + Duration::from_millis(100);
            while !TUN2SOCKS_ACTIVE.load(Ordering::SeqCst) && Instant::now() < deadline {
                std::thread::yield_now();
            }
            let active = TUN2SOCKS_ACTIVE.load(Ordering::SeqCst);
            drop(publication);
            starter.join().unwrap();
            active
        });
        stop();
        assert!(!active_before_publication, "start raced handle publication");
    }

    struct ReplyConn {
        packets: Mutex<std::collections::VecDeque<Vec<u8>>>,
        reject_small_buffer: bool,
    }

    #[async_trait::async_trait]
    impl meow_common::ProxyPacketConn for ReplyConn {
        async fn read_packet(&self, buf: &mut [u8]) -> meow_common::Result<(usize, SocketAddr)> {
            let packet = self.packets.lock().pop_front();
            let Some(packet) = packet else {
                return Err(io::Error::from(io::ErrorKind::BrokenPipe).into());
            };
            if self.reject_small_buffer && packet.len() > buf.len() {
                return Err(io::Error::from(io::ErrorKind::InvalidInput).into());
            }
            let n = packet.len().min(buf.len());
            buf[..n].copy_from_slice(&packet[..n]);
            Ok((n, "127.0.0.1:53".parse().unwrap()))
        }

        async fn write_packet(&self, _: &[u8], _: &SocketAddr) -> meow_common::Result<usize> {
            unreachable!("reply-only test connection")
        }

        fn local_addr(&self) -> meow_common::Result<SocketAddr> {
            Ok("127.0.0.1:40000".parse().unwrap())
        }

        fn close(&self) -> meow_common::Result<()> {
            Ok(())
        }
    }

    #[tokio::test]
    async fn large_udp_replies_are_intact_and_the_flow_survives() {
        // Cover adapters that truncate and adapters that reject undersized
        // buffers. Include both IP families' maximum payloads and a later
        // small reply on the same flow; neither corruption nor teardown is OK.
        for reject_small_buffer in [false, true] {
            let packets: Vec<Vec<u8>> = [65507, 65527, 4097, 32]
                .into_iter()
                .map(|size| (0..size).map(|i| (i % 251) as u8).collect())
                .collect();
            let session = UdpSession::new(
                Box::new(ReplyConn {
                    packets: Mutex::new(packets.clone().into()),
                    reject_small_buffer,
                }),
                Arc::from("test"),
            );
            let app_src = "172.19.0.2:40000".parse().unwrap();
            let app_dst = "198.51.100.1:53".parse().unwrap();
            let (tx, mut rx) = mpsc::channel(4);
            relay_udp_replies(&session, app_src, app_dst, &tx).await;
            for payload in packets {
                let (received, from, to) = rx.try_recv().expect("flow lost a reply");
                assert_eq!(received, payload);
                assert_eq!((from, to), (app_dst, app_src));
            }
        }
    }

    /// `stop()` runs on JNI threads, which are outside the runtime.
    #[test]
    fn stop_from_a_non_runtime_thread_waits_for_the_session() {
        let _serial = SERIAL.lock();
        let finished = Arc::new(AtomicBool::new(false));
        let flag = Arc::clone(&finished);
        let handle = crate::get_runtime().spawn(async move {
            while !TUN2SOCKS_STOP_REQUESTED.load(Ordering::SeqCst) {
                tokio::time::sleep(Duration::from_millis(5)).await;
            }
            flag.store(true, Ordering::SeqCst);
        });
        *TUN2SOCKS_TASK.lock() = Some(handle);

        stop();

        assert!(finished.load(Ordering::SeqCst));
        TUN2SOCKS_STOP_REQUESTED.store(false, Ordering::SeqCst);
    }

    /// A session on one end of a datagram socketpair, which keeps packet
    /// boundaries and polls like a TUN fd. Returns the other end.
    fn start_on_fake_tun() -> (RawFd, RawFd) {
        let mut fds = [0; 2];
        let rc = unsafe { libc::socketpair(libc::AF_UNIX, libc::SOCK_DGRAM, 0, fds.as_mut_ptr()) };
        assert_eq!(rc, 0);
        start(fds[0], 0).unwrap();
        (fds[0], fds[1])
    }

    fn stop_and_close((tun, peer): (RawFd, RawFd)) {
        stop();
        unsafe {
            libc::close(tun);
            libc::close(peer);
        }
    }

    struct UdpTun {
        home: std::path::PathBuf,
        tun: Option<(OwnedFd, UnixDatagram)>,
    }

    impl UdpTun {
        fn start() -> Self {
            let home = std::env::temp_dir().join(format!("meow-udp-{}", std::process::id()));
            let meow = home.join("meow");
            std::fs::create_dir_all(&meow).unwrap();
            std::fs::write(
                meow.join("config.yaml"),
                "mode: rule\nrules: ['MATCH,DIRECT']\ndns:\n  nameserver: ['udp://127.0.0.1:9']\n",
            )
            .unwrap();
            *crate::HOME_DIR.lock() = Some(meow.to_str().unwrap().to_string());
            let mut running = Self { home, tun: None };
            assert_eq!(
                crate::start_engine(None, None, None, engine::DnsUpstreams::Profile, false),
                0,
                "{}",
                crate::get_error()
            );
            let (tun, peer) = start_on_fake_tun();
            running.tun =
                Some(unsafe { (OwnedFd::from_raw_fd(tun), UnixDatagram::from_raw_fd(peer)) });
            running
                .peer()
                .set_write_timeout(Some(Duration::from_secs(2)))
                .unwrap();
            running
        }

        fn peer(&self) -> &UnixDatagram {
            &self.tun.as_ref().unwrap().1
        }

        fn send(&self, remote: &UdpSocket, seq: u32) {
            let SocketAddr::V4(dst) = remote.local_addr().unwrap() else {
                unreachable!();
            };
            let packet = udp_packet(dst, seq);
            let deadline = Instant::now() + Duration::from_secs(2);
            loop {
                match self.peer().send(&packet) {
                    Ok(n) => {
                        assert_eq!(n, packet.len());
                        break;
                    }
                    // macOS can report ENOBUFS while the socketpair's peer
                    // queue fills, even though this socket is blocking.
                    Err(e)
                        if e.raw_os_error() == Some(libc::ENOBUFS) && Instant::now() < deadline =>
                    {
                        std::thread::yield_now();
                    }
                    Err(e) => panic!("TUN send failed: {e}"),
                }
            }
        }
    }

    impl Drop for UdpTun {
        fn drop(&mut self) {
            crate::stop_engine();
            *crate::HOME_DIR.lock() = None;
            let _ = std::fs::remove_dir_all(&self.home);
        }
    }

    /// An IPv4 UDP datagram from 172.19.0.2:40000, with a sequence number.
    fn udp_packet(dst: SocketAddrV4, seq: u32) -> [u8; 32] {
        let mut pkt = [0; 32];
        pkt[0] = 0x45;
        pkt[2..4].copy_from_slice(&32u16.to_be_bytes());
        pkt[8] = 64;
        pkt[9] = 17;
        pkt[12..16].copy_from_slice(&[172, 19, 0, 2]);
        pkt[16..20].copy_from_slice(&dst.ip().octets());
        let sum = ipv4_header_checksum(&pkt[..20]);
        pkt[10..12].copy_from_slice(&sum.to_be_bytes());
        pkt[20..22].copy_from_slice(&40000u16.to_be_bytes());
        pkt[22..24].copy_from_slice(&dst.port().to_be_bytes());
        pkt[24..26].copy_from_slice(&12u16.to_be_bytes());
        pkt[28..32].copy_from_slice(&seq.to_be_bytes());
        pkt
    }

    fn udp_remote() -> UdpSocket {
        let socket = UdpSocket::bind("127.0.0.1:0").unwrap();
        socket
            .set_read_timeout(Some(Duration::from_secs(2)))
            .unwrap();
        socket
    }

    fn recv_sequence(remote: &UdpSocket) -> io::Result<(u32, SocketAddr)> {
        let mut buf = [0; 4];
        let (len, from) = remote.recv_from(&mut buf)?;
        assert_eq!(len, buf.len());
        Ok((u32::from_be_bytes(buf), from))
    }

    fn recv_tun_sequence(peer: &UnixDatagram, remote_port: u16) -> io::Result<u32> {
        let mut pkt = [0; 1500];
        loop {
            let n = peer.recv(&mut pkt)?;
            let Some(reply) = parse_udp_packet(&pkt[..n]) else {
                continue;
            };
            let ihl = usize::from(pkt[0] & 0x0f) * 4;
            if reply.dst_port == 40000 && pkt[ihl..ihl + 2] == remote_port.to_be_bytes() {
                return Ok(u32::from_be_bytes(reply.payload.try_into().unwrap()));
            }
        }
    }

    #[test]
    fn udp_dispatch_preserves_order_on_an_established_flow() {
        let _serial = SERIAL.lock();
        let remote = udp_remote();
        let tun = UdpTun::start();
        tun.send(&remote, 0);
        let (first, association) = recv_sequence(&remote).unwrap();
        assert_eq!(first, 0);

        // Each burst fits in the per-flow queue. Read it before the next burst
        // so socket buffering and queue overflow don't dominate the result.
        const BATCH: u32 = 48;
        const SENT: u32 = 24 * BATCH;
        let mut received = Vec::new();
        remote
            .set_read_timeout(Some(Duration::from_millis(150)))
            .unwrap();
        for first in (1..=SENT).step_by(BATCH as usize) {
            for seq in first..first + BATCH {
                tun.send(&remote, seq);
            }
            for _ in 0..BATCH {
                match recv_sequence(&remote) {
                    Ok((seq, from)) => {
                        assert_eq!(from, association);
                        received.push(seq);
                    }
                    Err(e)
                        if matches!(
                            e.kind(),
                            io::ErrorKind::WouldBlock | io::ErrorKind::TimedOut
                        ) =>
                    {
                        break
                    }
                    Err(e) => panic!("{e}"),
                }
            }
        }
        let inversions = received.windows(2).filter(|pair| pair[0] > pair[1]).count();
        let lost = SENT as usize - received.iter().copied().collect::<HashSet<_>>().len();
        println!(
            "order: sent={SENT} received={} adjacent_inversions={inversions} lost={lost}",
            received.len()
        );
        assert_eq!(lost, 0, "dispatch lost requests");
        assert_eq!(inversions, 0, "dispatch reordered requests");
        assert_eq!(
            received.len(),
            SENT as usize,
            "dispatch duplicated requests"
        );
    }

    struct HeldDirectDial {
        direct: Arc<dyn meow_common::Proxy>,
        bound: std::sync::mpsc::Sender<SocketAddr>,
        release: Arc<Semaphore>,
        reply_progress: Option<std::sync::mpsc::Sender<()>>,
    }

    #[async_trait::async_trait]
    impl meow_common::adapter::ProxyAdapter for HeldDirectDial {
        fn name(&self) -> &str {
            self.direct.name()
        }

        fn adapter_type(&self) -> meow_common::AdapterType {
            self.direct.adapter_type()
        }

        fn addr(&self) -> &str {
            self.direct.addr()
        }

        fn support_udp(&self) -> bool {
            true
        }

        fn health(&self) -> &meow_common::adapter::ProxyHealth {
            self.direct.health()
        }

        async fn dial_tcp(&self, metadata: &Metadata) -> meow_common::Result<Box<dyn ProxyConn>> {
            self.direct.dial_tcp(metadata).await
        }

        async fn dial_udp(
            &self,
            metadata: &Metadata,
        ) -> meow_common::Result<Box<dyn meow_common::ProxyPacketConn>> {
            let conn = self.direct.dial_udp(metadata).await?;
            self.bound.send(conn.local_addr()?).unwrap();
            // Hold the real DIRECT socket open before handle_udp can publish
            // it in the NAT table. The test releases all dials together.
            let _ = self.release.acquire().await;
            if let Some(progress) = &self.reply_progress {
                Ok(Box::new(BatchedReplies {
                    conn,
                    progress: progress.clone(),
                    batch_pending: AtomicBool::new(true),
                    batch: Mutex::new(std::collections::VecDeque::new()),
                }))
            } else {
                Ok(conn)
            }
        }
    }

    fn gate_direct(
        reply_progress: Option<std::sync::mpsc::Sender<()>>,
    ) -> (std::sync::mpsc::Receiver<SocketAddr>, Arc<Semaphore>) {
        let tunnel = engine::tunnel().unwrap();
        let route = tunnel.route_snapshot();
        let mut proxies = (*route.proxies).clone();
        let (bound, dials) = std::sync::mpsc::channel();
        let release = Arc::new(Semaphore::new(0));
        let direct = Arc::new(meow_config::proxy_parser::WrappedProxy::new(Box::new(
            HeldDirectDial {
                direct: Arc::clone(&proxies["DIRECT"]),
                bound,
                release: Arc::clone(&release),
                reply_progress,
            },
        )));
        proxies.insert("DIRECT".into(), direct);
        tunnel.update_proxies(proxies, route.dialer_registry.clone());
        (dials, release)
    }

    #[test]
    fn udp_queue_budget_limits_small_and_large_packets_and_returns_on_drop() {
        let budget = Arc::new(Semaphore::new(3 * UDP_MIN_CHARGE));
        let first = PendingDatagram::admit(Vec::new(), &budget).unwrap();
        let large =
            PendingDatagram::admit(Vec::with_capacity(2 * UDP_MIN_CHARGE), &budget).unwrap();
        assert!(PendingDatagram::admit(vec![0], &budget).is_none());
        drop(first);
        assert!(PendingDatagram::admit(vec![0], &budget).is_some());
        assert!(PendingDatagram::admit(Vec::with_capacity(UDP_MIN_CHARGE + 1), &budget).is_none());
        drop(large);
        assert_eq!(budget.available_permits(), 3 * UDP_MIN_CHARGE);
    }

    #[test]
    fn udp_flush_cancels_a_pending_dial_and_discards_its_queue() {
        let _serial = SERIAL.lock();
        let remote = udp_remote();
        let tun = UdpTun::start();
        let (dials, release) = gate_direct(None);
        tun.send(&remote, 0);
        let _pending = dials.recv_timeout(Duration::from_secs(2)).unwrap();
        tun.send(&remote, 1);
        tun.send(&remote, 2);
        // A different tuple on the same TUN confirms that lwIP has consumed
        // the earlier packets before the network change.
        let SocketAddr::V4(dst) = remote.local_addr().unwrap() else {
            unreachable!()
        };
        let mut probe = udp_packet(dst, 100);
        probe[20..22].copy_from_slice(&40001u16.to_be_bytes());
        tun.peer().send(&probe).unwrap();
        dials.recv_timeout(Duration::from_secs(2)).unwrap();

        let tunnel = engine::tunnel().unwrap();
        tunnel.close_all_udp_sessions();
        tun.send(&remote, 3);
        let replacement = dials.recv_timeout(Duration::from_secs(2)).unwrap();
        release.close();
        let (seq, from) = recv_sequence(&remote).unwrap();
        assert_eq!(seq, 3);
        assert_eq!(from.port(), replacement.port());
        remote
            .set_read_timeout(Some(Duration::from_millis(100)))
            .unwrap();
        assert!(
            recv_sequence(&remote).is_err(),
            "old queued packet escaped the flush"
        );
    }

    #[test]
    fn udp_dispatch_dials_once_for_a_burst_on_a_new_flow() {
        let _serial = SERIAL.lock();
        let remote = udp_remote();
        let tun = UdpTun::start();
        let (dials, release) = gate_direct(None);

        const SENT: u32 = 32;
        tun.send(&remote, 0);
        let first = dials.recv_timeout(Duration::from_secs(2)).unwrap();
        for seq in 1..SENT {
            tun.send(&remote, seq);
        }
        // The peer can see only the winning association. Observe the sockets
        // bound while the first one is still held out of the NAT table.
        let mut bound_ports = HashSet::from([first.port()]);
        let limit = Instant::now() + Duration::from_millis(150);
        while bound_ports.len() < SENT as usize {
            match dials.recv_timeout(limit.saturating_duration_since(Instant::now())) {
                Ok(addr) => {
                    bound_ports.insert(addr.port());
                }
                Err(_) => break,
            }
        }
        release.close();

        let mut remote_ports = HashSet::new();
        let mut received = HashSet::new();
        for _ in 0..SENT {
            let (seq, from) = recv_sequence(&remote).unwrap();
            remote_ports.insert(from.port());
            received.insert(seq);
        }
        bound_ports.extend(dials.try_iter().map(|addr| addr.port()));
        println!(
            "setup: sent={SENT} received={} bound_ports={} remote_ports={}",
            received.len(),
            bound_ports.len(),
            remote_ports.len()
        );
        assert_eq!(received, (0..SENT).collect());
        assert_eq!(remote_ports.len(), 1);
        assert_eq!(bound_ports.len(), 1, "redundant DIRECT UDP dials");
    }

    const REPLY_BURST: u32 = 3072;
    const REPLY_GROUP: u32 = 32;

    // Buffer real DIRECT replies, then make them ready in one read poll even
    // if the kernel spreads their delivery across many wakeups.
    struct BatchedReplies {
        conn: Box<dyn meow_common::ProxyPacketConn>,
        progress: std::sync::mpsc::Sender<()>,
        batch_pending: AtomicBool,
        batch: Mutex<std::collections::VecDeque<([u8; 4], SocketAddr)>>,
    }

    #[async_trait::async_trait]
    impl meow_common::ProxyPacketConn for BatchedReplies {
        async fn read_packet(&self, buf: &mut [u8]) -> meow_common::Result<(usize, SocketAddr)> {
            if self.batch_pending.swap(false, Ordering::Relaxed) {
                let mut batch = std::collections::VecDeque::new();
                for received in 1..=REPLY_BURST {
                    let mut seq = [0; 4];
                    let (n, from) = self.conn.read_packet(&mut seq).await?;
                    assert_eq!(n, seq.len());
                    batch.push_back((seq, from));
                    if received % REPLY_GROUP == 0 {
                        let _ = self.progress.send(());
                    }
                }
                *self.batch.lock() = batch;
            }
            let packet = self.batch.lock().pop_front();
            if let Some((seq, from)) = packet {
                buf[..seq.len()].copy_from_slice(&seq);
                Ok((seq.len(), from))
            } else {
                self.conn.read_packet(buf).await
            }
        }

        async fn write_packet(&self, buf: &[u8], addr: &SocketAddr) -> meow_common::Result<usize> {
            self.conn.write_packet(buf, addr).await
        }

        fn local_addr(&self) -> meow_common::Result<SocketAddr> {
            self.conn.local_addr()
        }

        fn close(&self) -> meow_common::Result<()> {
            self.conn.close()
        }
    }

    #[test]
    fn udp_flow_survives_a_buffered_reply_burst() {
        let _serial = SERIAL.lock();
        let remote = udp_remote();
        let tun = UdpTun::start();
        let (progress, received) = std::sync::mpsc::channel();
        let (_dials, release) = gate_direct(Some(progress));
        release.close();
        tun.send(&remote, 0);
        let (_, first) = recv_sequence(&remote).unwrap();
        let remote_port = remote.local_addr().unwrap().port();

        let peer = tun.peer();
        peer.set_read_timeout(Some(Duration::from_secs(2))).unwrap();
        let delivered = std::thread::scope(|scope| {
            let drain = scope.spawn(|| {
                let mut count = 0;
                loop {
                    match recv_tun_sequence(peer, remote_port) {
                        Ok(_) => {
                            count += 1;
                            if count == 1 {
                                peer.set_read_timeout(Some(Duration::from_millis(150)))
                                    .unwrap();
                            }
                        }
                        Err(e)
                            if matches!(
                                e.kind(),
                                io::ErrorKind::WouldBlock | io::ErrorKind::TimedOut
                            ) =>
                        {
                            return count
                        }
                        Err(e) => panic!("{e}"),
                    }
                }
            });
            // Pace the prefetch so the kernel doesn't drop packets before
            // they reach the code under test. The adapter releases one burst.
            for seq in 1..=REPLY_BURST {
                remote.send_to(&seq.to_be_bytes(), first).unwrap();
                if seq % REPLY_GROUP == 0 {
                    received.recv_timeout(Duration::from_secs(2)).unwrap();
                }
            }
            drain.join().unwrap()
        });

        tun.send(&remote, REPLY_BURST + 1);
        let (seq, follow_up) = recv_sequence(&remote).unwrap();
        assert_eq!(seq, REPLY_BURST + 1);
        println!(
            "replies: sent={REPLY_BURST} delivered={delivered} first={first} follow_up={follow_up}"
        );
        assert!(delivered > 0);
        assert_eq!(first, follow_up, "reply burst replaced the UDP association");
        remote.send_to(&seq.to_be_bytes(), follow_up).unwrap();
        assert_eq!(
            recv_tun_sequence(peer, remote_port).expect("no reply after the burst"),
            seq
        );
    }

    #[tokio::test]
    async fn udp_reply_reader_polls_past_a_full_queue() {
        let packets = [vec![1], vec![2], vec![3]];
        let session = UdpSession::new(
            Box::new(ReplyConn {
                packets: Mutex::new(packets.into()),
                reject_small_buffer: false,
            }),
            Arc::from("test"),
        );
        let src = "172.19.0.2:40000".parse().unwrap();
        let dst = "127.0.0.1:12345".parse().unwrap();
        let (tx, mut rx) = mpsc::channel(1);
        relay_udp_replies(&session, src, dst, &tx).await;
        assert_eq!(rx.try_recv().unwrap(), (vec![1], dst, src));
        let mut buf = [0];
        let unread = session.conn.read_packet(&mut buf).await.is_ok();
        println!("forced full reply queue: unread_reply_after_relay={unread}");
        assert!(!unread, "a full reply queue stopped the reader");
    }

    /// Voluntary context switches of the runtime's threads so far.
    #[cfg(target_os = "linux")]
    fn worker_wakeups() -> u64 {
        let mut total = 0;
        for task in std::fs::read_dir("/proc/self/task").unwrap().flatten() {
            // "tokio-rt-worker", "tokio-runtime-worker" before tokio 1.50.
            let comm = std::fs::read_to_string(task.path().join("comm")).unwrap_or_default();
            if !comm.starts_with("tokio-") {
                continue;
            }
            let status = std::fs::read_to_string(task.path().join("status")).unwrap_or_default();
            total += status
                .lines()
                .find_map(|l| l.strip_prefix("voluntary_ctxt_switches:"))
                .and_then(|v| v.trim().parse::<u64>().ok())
                .unwrap_or(0);
        }
        total
    }

    /// An idle VPN must leave the CPU asleep. Polling the fd every 200 µs
    /// cost ~1400 context switches a second here; what remains (~8) is
    /// mostly lwIP's own 250 ms timer.
    #[cfg(target_os = "linux")]
    #[test]
    fn an_idle_session_does_not_wake_the_cpu() {
        let _serial = SERIAL.lock();
        let fds = start_on_fake_tun();

        // Exclude startup from the idle measurement.
        std::thread::sleep(Duration::from_millis(200));
        let before = worker_wakeups();
        std::thread::sleep(Duration::from_secs(1));
        let wakeups = worker_wakeups() - before;

        stop_and_close(fds);
        assert!(wakeups < 50, "{wakeups} worker wakeups in an idle second");
    }

    /// An IPv4 TCP SYN from 172.19.0.2:40000 to 198.51.100.1:80.
    fn tcp_syn() -> Vec<u8> {
        let (src, dst) = ([172, 19, 0, 2], [198, 51, 100, 1]);
        let mut pkt = vec![0u8; 40];
        pkt[0] = 0x45;
        pkt[2..4].copy_from_slice(&40u16.to_be_bytes());
        pkt[8] = 64;
        pkt[9] = 6;
        pkt[12..16].copy_from_slice(&src);
        pkt[16..20].copy_from_slice(&dst);
        let sum = ipv4_header_checksum(&pkt[..20]);
        pkt[10..12].copy_from_slice(&sum.to_be_bytes());
        pkt[20..22].copy_from_slice(&40000u16.to_be_bytes());
        pkt[22..24].copy_from_slice(&80u16.to_be_bytes());
        pkt[24..28].copy_from_slice(&1u32.to_be_bytes());
        pkt[32] = 0x50; // 20-byte header
        pkt[33] = 0x02; // SYN
        pkt[34..36].copy_from_slice(&65535u16.to_be_bytes());
        let mut pseudo = [&src[..], &dst[..], &[0, 6, 0, 20]].concat();
        pseudo.extend_from_slice(&pkt[20..]);
        let sum = ipv4_header_checksum(&pseudo);
        pkt[36..38].copy_from_slice(&sum.to_be_bytes());
        pkt
    }

    /// The reader sleeps until the fd is readable, so a packet must wake it:
    /// lwIP answers the SYN.
    #[test]
    fn a_packet_wakes_the_reader() {
        let _serial = SERIAL.lock();
        let fds = start_on_fake_tun();
        let (_, peer) = fds;

        let syn = tcp_syn();
        let sent = unsafe { libc::write(peer, syn.as_ptr() as *const c_void, syn.len()) };
        assert_eq!(sent, syn.len() as isize);

        let mut pfd = libc::pollfd {
            fd: peer,
            events: libc::POLLIN,
            revents: 0,
        };
        let ready = unsafe { libc::poll(&mut pfd, 1, 3000) };
        let mut reply = [0u8; 1500];
        let n = if ready == 1 {
            unsafe { libc::read(peer, reply.as_mut_ptr() as *mut c_void, reply.len()) }
        } else {
            0
        };

        stop_and_close(fds);
        assert!(n >= 40, "no reply to the SYN");
        assert_eq!(reply[9], 6, "not TCP");
        assert_eq!(
            &reply[20..24],
            &[0, 80, 0x9c, 0x40],
            "not from :80 to :40000"
        );
        assert_eq!(reply[33] & 0x12, 0x12, "not a SYN-ACK");
    }

    /// An IPv4 UDP packet from 172.19.0.1:40001 to the VPN's DNS address,
    /// asking for `name`'s records of `qtype`.
    fn dns_query_packet(name: &str, qtype: u16) -> Vec<u8> {
        let dns = dns_query(name, qtype);
        let mut pkt = vec![0u8; 28];
        pkt[0] = 0x45;
        pkt[2..4].copy_from_slice(&((28 + dns.len()) as u16).to_be_bytes());
        pkt[8] = 64;
        pkt[9] = 17;
        pkt[12..16].copy_from_slice(&[172, 19, 0, 1]);
        pkt[16..20].copy_from_slice(&[172, 19, 0, 2]);
        let sum = ipv4_header_checksum(&pkt[..20]);
        pkt[10..12].copy_from_slice(&sum.to_be_bytes());
        pkt[20..22].copy_from_slice(&40001u16.to_be_bytes());
        pkt[22..24].copy_from_slice(&53u16.to_be_bytes());
        pkt[24..26].copy_from_slice(&((8 + dns.len()) as u16).to_be_bytes());
        pkt.extend_from_slice(&dns);
        pkt
    }

    /// A TXT query — like HTTPS, MX or PTR, not an address — is answered
    /// through the engine's resolver, so it reaches the nameserver the
    /// profile names instead of a fixed pool.
    #[test]
    fn non_address_queries_use_the_engine_upstreams() {
        let _serial = SERIAL.lock();
        let rt = crate::get_runtime();
        let nameserver = rt.block_on(txt_nameserver());
        let profile =
            format!("dns:\n  nameserver: [\"udp://{nameserver}\"]\nrules: ['MATCH,DIRECT']\n");
        let stripped =
            engine::strip_and_inject(&profile, engine::DnsUpstreams::Profile, false).unwrap();
        let config = rt
            .block_on(meow_config::load_config_from_str(&stripped))
            .unwrap();
        *crate::DNS_RESOLVER.write() = Some(Arc::clone(&config.dns.resolver));
        let fds = start_on_fake_tun();
        let (_, peer) = fds;

        let query = dns_query_packet("meow-test.invalid", 16);
        let sent = unsafe { libc::write(peer, query.as_ptr() as *const c_void, query.len()) };
        assert_eq!(sent, query.len() as isize);
        let mut pfd = libc::pollfd {
            fd: peer,
            events: libc::POLLIN,
            revents: 0,
        };
        let deadline = Instant::now() + Duration::from_secs(5);
        let mut reply = [0u8; 1500];
        let answer_len = loop {
            let remaining = deadline.saturating_duration_since(Instant::now());
            if remaining.is_zero()
                || unsafe { libc::poll(&mut pfd, 1, remaining.as_millis() as i32) } != 1
            {
                break None;
            }
            let n = unsafe { libc::read(peer, reply.as_mut_ptr().cast(), reply.len()) };
            // A newly started lwIP interface may also emit IPv6 control frames.
            if n > 28 && reply[0] == 0x45 && reply[9] == 17 && reply[20..24] == [0, 53, 0x9c, 0x41]
            {
                break Some(n as usize);
            }
        };

        stop_and_close(fds);
        *crate::DNS_RESOLVER.write() = None;
        let reply = &reply[..answer_len.expect("no answer to the TXT query")];
        assert!(
            from_the_profile_nameserver(&reply[28..]),
            "the answer did not come from the profile's nameserver"
        );
    }

    /// With the reader asleep on an idle fd, stop() has to wake it rather
    /// than wait out TUN2SOCKS_STOP_TIMEOUT.
    #[test]
    fn stop_wakes_an_idle_reader() {
        let _serial = SERIAL.lock();
        let fds = start_on_fake_tun();

        // Exercise a reader already waiting for the fd.
        std::thread::sleep(Duration::from_millis(200));
        let started = Instant::now();
        stop_and_close(fds);

        assert!(
            started.elapsed() < Duration::from_secs(1),
            "stop took {:?}",
            started.elapsed()
        );
        assert!(!TUN2SOCKS_ACTIVE.load(Ordering::SeqCst));
    }

    #[test]
    fn owner_tags_uid_and_package() {
        let mut metadata = Metadata::default();
        apply_owner(
            &mut metadata,
            Some(owner::Owner {
                uid: 10_123,
                package: Some("com.example.app".into()),
            }),
        );
        assert_eq!(metadata.uid, Some(10_123));
        assert_eq!(metadata.process, "com.example.app");
    }

    #[test]
    fn owner_without_package_tags_only_uid() {
        let mut metadata = Metadata::default();
        apply_owner(
            &mut metadata,
            Some(owner::Owner {
                uid: 1051,
                package: None,
            }),
        );
        assert_eq!(metadata.uid, Some(1051));
        assert!(metadata.process.is_empty());

        let mut untouched = Metadata::default();
        apply_owner(&mut untouched, None);
        assert_eq!(untouched.uid, None);
        assert!(untouched.process.is_empty());
    }

    #[tokio::test]
    async fn captive_portal_bypass_maps_real_ips_and_overrides_global_mode() {
        let policy = crate::engine::CaptivePortalPolicy::new(
            true,
            &[
                "+.custom-hotel.cn".to_string(),
                "10.99.0.0/16".to_string(),
                "28.0.0.0/8".to_string(),
            ],
        );
        let stripped = crate::engine::strip_and_inject_with_policy(
            "mode: rule\nrules:\n  - MATCH,DIRECT\n",
            crate::engine::DnsUpstreams::Builtin,
            false,
            &policy,
        )
        .unwrap();
        let config = meow_config::load_config_from_str(&stripped).await.unwrap();
        let resolver = &config.dns.resolver;

        let portal_ip: std::net::IpAddr = "10.88.1.1".parse().unwrap();
        resolver.preload_cache("wiportal.wiwide.com", &[portal_ip], Duration::from_secs(60));
        let custom_ip: std::net::IpAddr = "10.88.1.2".parse().unwrap();
        resolver.preload_cache(
            "auth.custom-hotel.cn",
            &[custom_ip],
            Duration::from_secs(60),
        );
        let other_ip: std::net::IpAddr = "203.0.113.5".parse().unwrap();
        resolver.preload_cache("example.com", &[other_ip], Duration::from_secs(60));
        let gateway_ip: std::net::IpAddr = "1.2.3.4".parse().unwrap();
        let custom_cidr_ip: std::net::IpAddr = "10.99.5.6".parse().unwrap();
        let fake_ip = resolver.lookup_ipv4("ordinary.example").await.unwrap();
        assert!(resolver.in_fake_ip_range(fake_ip));

        // Rule mode: restores hostname in Mapping mode without setting special_proxy.
        let mut rule_md = Metadata {
            dst_ip: Some(portal_ip),
            dst_port: 80,
            ..Default::default()
        };
        apply_captive_portal_bypass(
            &mut rule_md,
            portal_ip,
            resolver,
            meow_common::TunnelMode::Rule,
            &policy,
        );
        assert_eq!(rule_md.host, "wiportal.wiwide.com");
        assert_eq!(rule_md.dns_mode, meow_common::DnsMode::Mapping);
        assert!(rule_md.special_proxy().is_empty());

        // Global mode: custom rules also force DIRECT so portal auth works under Global mode.
        let mut global_md = Metadata {
            dst_ip: Some(custom_ip),
            dst_port: 80,
            ..Default::default()
        };
        apply_captive_portal_bypass(
            &mut global_md,
            custom_ip,
            resolver,
            meow_common::TunnelMode::Global,
            &policy,
        );
        assert_eq!(global_md.host, "auth.custom-hotel.cn");
        assert_eq!(global_md.dns_mode, meow_common::DnsMode::Mapping);
        assert_eq!(global_md.special_proxy(), "DIRECT");

        // Raw gateway IP (no reverse_lookup entry): untouched in Rule mode (rules handle DIRECT),
        // forced DIRECT in Global mode for both built-in 1.2.3.4/32 and custom CIDRs.
        let mut raw_rule_md = Metadata {
            dst_ip: Some(gateway_ip),
            dst_port: 2060,
            ..Default::default()
        };
        apply_captive_portal_bypass(
            &mut raw_rule_md,
            gateway_ip,
            resolver,
            meow_common::TunnelMode::Rule,
            &policy,
        );
        assert!(raw_rule_md.host.is_empty());
        assert!(raw_rule_md.special_proxy().is_empty());

        for ip in [gateway_ip, custom_cidr_ip] {
            let mut raw_global_md = Metadata {
                dst_ip: Some(ip),
                dst_port: 2060,
                ..Default::default()
            };
            apply_captive_portal_bypass(
                &mut raw_global_md,
                ip,
                resolver,
                meow_common::TunnelMode::Global,
                &policy,
            );
            assert!(raw_global_md.host.is_empty());
            assert_eq!(raw_global_md.special_proxy(), "DIRECT", "must bypass {ip}");
        }

        // Fake-IPs never match IP-CIDR bypass rules (their real target is the resolved domain).
        let mut fake_md = Metadata {
            dst_ip: Some(fake_ip),
            dst_port: 443,
            ..Default::default()
        };
        apply_captive_portal_bypass(
            &mut fake_md,
            fake_ip,
            resolver,
            meow_common::TunnelMode::Global,
            &policy,
        );
        assert!(fake_md.host.is_empty());
        assert!(fake_md.special_proxy().is_empty());

        // Disabled policy leaves built-in captive-portal domains and gateway IPs untouched.
        for ip in [portal_ip, gateway_ip] {
            let mut disabled_md = Metadata {
                dst_ip: Some(ip),
                dst_port: 80,
                ..Default::default()
            };
            apply_captive_portal_bypass(
                &mut disabled_md,
                ip,
                resolver,
                meow_common::TunnelMode::Global,
                &crate::engine::CaptivePortalPolicy::disabled(),
            );
            assert!(disabled_md.host.is_empty());
            assert!(disabled_md.special_proxy().is_empty());
        }

        // Non-portal hosts are left completely untouched.
        let mut other_md = Metadata {
            dst_ip: Some(other_ip),
            dst_port: 443,
            ..Default::default()
        };
        apply_captive_portal_bypass(
            &mut other_md,
            other_ip,
            resolver,
            meow_common::TunnelMode::Global,
            &policy,
        );
        assert!(other_md.host.is_empty());
        assert!(other_md.special_proxy().is_empty());
    }
}
