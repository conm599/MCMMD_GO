//! 单线程非阻塞 UDP 轮询引擎：同时驱动标准 RFC 8445 ICE/STUN 与 EasyTier 增强打洞双轨状态机。
//!
//! - 所有对端（50 人 Mesh）共享同一个后台轮询线程，空闲（0 Agent）时完全阻塞休眠（0% CPU）；
//! - 任一引擎率先完成双向可达性校验即切换 `CONNECTED` 并绑定零拷贝 `UdpSocket` 直发通道；
//! - 若后续检测到更高优先级路径（如局域网 LAN 或公网 IPv6 直连），平滑切换至更优路径。

use std::collections::{HashMap, HashSet, VecDeque};
use std::net::{IpAddr, Ipv4Addr, SocketAddr, TcpListener, UdpSocket};
use std::sync::atomic::{AtomicBool, AtomicI32, Ordering};
use std::sync::mpsc::{self, Receiver, RecvTimeoutError, Sender};
use std::sync::{Arc, Mutex, OnceLock};
use std::thread;
use std::time::{Duration, Instant};

use super::addr::{
    discover_local_ips, is_benign_udp_error, is_udp_icmp_error, normalize_addr, resolve_host_port,
    same_family,
};
use super::crypto::{random_bytes, random_u32, random_u64};
use super::easytier::{
    adaptive_sym_socket_count, apply_easytier_port_offset, build_easy_sym_linear_targets,
    classify_nat_observations, decode_etph, encode_etph, looks_like_etph, predict_port,
    random_spray_budget_for_round, select_strategy, EtphPacket, NatClass, NatProfile,
    PortPermuter, ProbeObservation, PunchStrategy, BOTH_EASY_SYM_SOCKETS,
    EASY_SYM_WINDOW_OFFSET, ETPH_FLAG_CONTROLLING, ETPH_FLAG_USE_CANDIDATE, ETPH_KIND_BASE_PORT,
    ETPH_KIND_KEEPALIVE, ETPH_KIND_PROBE, ETPH_KIND_PROBE_ACK, MAX_CONCURRENT_SYM_PUNCHES,
};
use super::ice::{
    compute_candidate_priority, compute_pair_priority, generate_candidate_sdp,
    generate_tcp_candidate_sdp, parse_candidate_sdp, parse_sdp, shared_et_key, Candidate,
    CandidateType, EtCandidateExt, IceDescription, MAX_CANDIDATES_PER_SIDE,
};
use super::port_mapping::{self, MapProto, PortMapLease, PortMapResult};
use super::stun::{
    self, CheckRequestParams, CLASS_ERROR_RESP, CLASS_INDICATION, CLASS_REQUEST,
    CLASS_SUCCESS_RESP, ERR_ROLE_CONFLICT, METHOD_BINDING,
};
use super::tcp_punch::{self, PendingTcpDial, TcpFramedConn, TcpSharedWriter};
use super::{
    P2pEvent, JUICE_STATE_COMPLETED, JUICE_STATE_CONNECTED, JUICE_STATE_CONNECTING,
    JUICE_STATE_DISCONNECTED, JUICE_STATE_FAILED, JUICE_STATE_GATHERING, MAX_EVENT_QUEUE,
    MAX_PACKET_LEN,
};

const STUN_GATHER_BACKOFF_MS: &[u64] = &[200, 450, 900, 1200];
const STUN_CHANGE_REQ_BACKOFF_MS: &[u64] = &[200, 450];
const STUN_AUX_PROBES_SINGLE_SERVER: usize = 2;
const STUN_AUX_PROBES_MULTI_SERVER: usize = 1;
const ICE_CHECK_PACING_MS: u64 = 40;
const ICE_CHECK_BASE_RTO_MS: u64 = 250;
const ICE_CHECK_MAX_RETRIES: u8 = 7;
const ET_GRACE_BEFORE_SYM_MS: u64 = 220;
const ET_BASE_REFRESH_RETRY_MS: u64 = 100;
const ET_BASE_REFRESH_TIMEOUT_MS: u64 = 260;
const ET_PROBE_INTERVAL_MS: u64 = 120;
const ET_SYM_BURST_TICK_MS: u64 = 20;
const ET_SYM_ROUND_MS: u64 = 1600;
const ET_MAX_SYM_ROUNDS: u32 = 4;
const ET_SPRAY_PER_TICK: usize = 20;
const ET_TCP_GRACE_MS: u64 = 1200;
const TCP_DIAL_INTERVAL_MS: u64 = 400;
const TCP_MAX_DIAL_ROUNDS: u32 = 8;
const TCP_MAX_CONNS_PER_AGENT: usize = 6;
const TCP_PATH_PRIORITY: u64 = 1u64 << 50;
const NOMINATION_SETTLE_MS: u64 = 1500;
const CONNECT_TIMEOUT_NORMAL_MS: u64 = 14_000;
const CONNECT_TIMEOUT_SYM_MS: u64 = 20_000;
const KEEPALIVE_INTERVAL_MS: u64 = 5_000;
const CONSENT_TIMEOUT_MS: u64 = 30_000;
const MAX_LOCAL_SOCKETS_PER_AGENT: usize = 8;
const MAX_PAIRS_PER_AGENT: usize = 64;

#[derive(Debug, Clone)]
pub struct AgentOptions {
    pub stun_host: Option<String>,
    pub stun_port: u16,
    pub extra_stun_servers: Vec<(String, u16)>,
    pub allow_loopback: bool,
    pub enable_easytier: bool,
    pub enable_port_mapping: bool,
    pub enable_tcp_fallback: bool,
    pub tcp_grace_ms: u64,
}

impl AgentOptions {
    pub fn production(stun_host: Option<&str>, stun_port: u16) -> Self {
        let host = stun_host
            .map(str::trim)
            .filter(|h| !h.is_empty())
            .map(str::to_owned);
        let port = if host.is_some() { stun_port } else { 0 };
        Self {
            stun_host: host,
            stun_port: port,
            extra_stun_servers: Vec::new(),
            allow_loopback: false,
            enable_easytier: true,
            enable_port_mapping: true,
            enable_tcp_fallback: true,
            tcp_grace_ms: ET_TCP_GRACE_MS,
        }
    }
}

pub struct AgentInbox {
    events: Mutex<VecDeque<P2pEvent>>,
}

impl AgentInbox {
    pub fn new() -> Self {
        Self {
            events: Mutex::new(VecDeque::new()),
        }
    }

    pub fn push(&self, event: P2pEvent) {
        if let Ok(mut q) = self.events.lock() {
            if q.len() >= MAX_EVENT_QUEUE {
                // 队列满时优先丢弃旧的 Data 包，避免阻塞关键 State/Candidate 事件
                if let Some(pos) = q.iter().position(|e| matches!(e, P2pEvent::Data(_))) {
                    q.remove(pos);
                } else {
                    q.pop_front();
                }
            }
            q.push_back(event);
        }
    }

    pub fn drain(&self, limit: usize) -> Vec<P2pEvent> {
        let Ok(mut q) = self.events.lock() else {
            return Vec::new();
        };
        let n = q.len().min(limit);
        q.drain(..n).collect()
    }
}

#[derive(Clone)]
pub enum SelectedTransport {
    Udp(Arc<UdpSocket>, SocketAddr),
    Tcp(Arc<TcpSharedWriter>, SocketAddr),
}

#[derive(Clone)]
pub struct SelectedPath {
    pub transport: SelectedTransport,
    pub priority: u64,
    pub via_easytier: bool,
}

/// 供调用线程无锁/低延迟访问的共享句柄（不阻塞轮询线程）。
pub struct AgentShared {
    pub inbox: Arc<AgentInbox>,
    pub state: AtomicI32,
    pub local_sdp: Mutex<String>,
    pub selected: Mutex<Option<SelectedPath>>,
    pub destroyed: AtomicBool,
}

impl AgentShared {
    pub fn new(initial_sdp: String) -> Self {
        Self {
            inbox: Arc::new(AgentInbox::new()),
            state: AtomicI32::new(JUICE_STATE_DISCONNECTED),
            local_sdp: Mutex::new(initial_sdp),
            selected: Mutex::new(None),
            destroyed: AtomicBool::new(false),
        }
    }

    pub fn send_direct(&self, data: &[u8]) -> bool {
        if data.is_empty() || data.len() > MAX_PACKET_LEN || self.destroyed.load(Ordering::Acquire) {
            return false;
        }
        let guard = match self.selected.lock() {
            Ok(g) => g,
            Err(_) => return false,
        };
        let Some(ref path) = *guard else {
            return false;
        };
        match path.transport {
            SelectedTransport::Udp(ref sock, remote) => sock.send_to(data, remote).is_ok(),
            SelectedTransport::Tcp(ref writer, _) => writer.send_frame(data),
        }
    }
}

pub enum EngineCommand {
    Create {
        id: u64,
        opts: AgentOptions,
        local_desc: IceDescription,
        shared: Arc<AgentShared>,
    },
    Destroy {
        id: u64,
        ack: Sender<()>,
    },
    Gather {
        id: u64,
    },
    SetRemoteDesc {
        id: u64,
        desc: IceDescription,
        ack: Sender<bool>,
    },
    AddRemoteCandidate {
        id: u64,
        cand: Candidate,
        ack: Sender<bool>,
    },
    AddRemoteTcpCandidate {
        id: u64,
        cand_type: CandidateType,
        addr: SocketAddr,
        ack: Sender<bool>,
    },
    SetRemoteGatheringDone {
        id: u64,
    },
}

struct EngineHandle {
    tx: Sender<EngineCommand>,
}

static ENGINE: OnceLock<EngineHandle> = OnceLock::new();

pub fn engine_tx() -> &'static Sender<EngineCommand> {
    &ENGINE
        .get_or_init(|| {
            let (tx, rx) = mpsc::channel();
            let _ = thread::Builder::new()
                .name("mmd-p2p-poll".to_owned())
                .spawn(move || run_engine(rx));
            EngineHandle { tx }
        })
        .tx
}

struct StunGatherTx {
    seq: usize,
    socket_idx: usize,
    is_aux: bool,
    is_change_req: bool,
    change_ip: bool,
    change_port: bool,
    aux_socket: Option<Arc<UdpSocket>>,
    local_addr: SocketAddr,
    server_addr: SocketAddr,
    tx_id: [u8; 12],
    attempt: usize,
    next_send: Instant,
    done: bool,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum PairState {
    Waiting,
    InProgress,
    Succeeded,
    Failed,
}

struct CandidatePair {
    local_idx: usize,
    local_cand_idx: usize,
    remote_addr: SocketAddr,
    priority: u64,
    state: PairState,
    tx_id: [u8; 12],
    retries: u8,
    next_send: Instant,
    nominated: bool,
}

struct EtSymState {
    strategy: PunchStrategy,
    sockets: Vec<Arc<UdpSocket>>,
    round: u32,
    round_started: Instant,
    next_tick: Instant,
    spray_targets: Vec<SocketAddr>,
    spray_target_ips: Vec<IpAddr>,
    linear_ports: Vec<u16>,
    linear_cursor: usize,
    permuter: PortPermuter,
    spray_sent_this_round: usize,
    spray_budget_this_round: usize,
    both_easy_fanout_tick: u32,
    holds_budget: bool,
}

struct AgentState {
    id: u64,
    opts: AgentOptions,
    shared: Arc<AgentShared>,
    local_desc: IceDescription,
    remote_desc: Option<IceDescription>,
    remote_gathering_done: bool,
    et_key: Option<Vec<u8>>,
    et_tid: u32,
    controlling: bool,
    role_locked: bool,
    tie_breaker: u64,
    state: i32,
    gathering_started: bool,
    local_gathering_done: bool,
    stun_addrs: Vec<SocketAddr>,
    sockets: Vec<Arc<UdpSocket>>,
    socket_local_ips: Vec<IpAddr>,
    gather_txs: Vec<StunGatherTx>,
    probe_obs: Vec<(usize, ProbeObservation)>,
    local_nat: NatProfile,
    remote_nat: NatProfile,
    srflx_emitted: bool,
    pairs: Vec<CandidatePair>,
    pending_pair_refresh: bool,
    next_check_pacing: Instant,
    next_et_probe: Instant,
    connect_started: Option<Instant>,
    connected_at: Option<Instant>,
    last_rx_valid: Option<Instant>,
    next_keepalive: Instant,
    selected_local_idx: Option<usize>,
    selected_sym_socket: Option<Arc<UdpSocket>>,
    selected_remote: Option<SocketAddr>,
    selected_priority: u64,
    selected_via_et: bool,
    selected_via_tcp: bool,
    et_sym: Option<EtSymState>,
    et_sym_started: bool,
    et_sym_finished: bool,
    et_base_refresh_sock: Option<Arc<UdpSocket>>,
    et_base_refresh_tx: Option<[u8; 12]>,
    et_base_refresh_server: Option<SocketAddr>,
    et_base_refresh_started: Option<Instant>,
    et_base_refresh_retried: bool,
    et_base_refresh_done: bool,
    remote_base_port_updates: u8,
    et_peer_observed_primary: Option<SocketAddr>,
    same_public_v4: bool,
    port_map_leases: Vec<PortMapLease>,
    tcp_listener: Option<TcpListener>,
    tcp_local_addr: Option<SocketAddr>,
    tcp_pending: Vec<PendingTcpDial>,
    tcp_conns: Vec<TcpFramedConn>,
    tcp_selected: Option<Arc<TcpSharedWriter>>,
    tcp_next_dial: Instant,
    tcp_dial_rounds: u32,
}

impl AgentState {
    fn new(id: u64, opts: AgentOptions, mut local_desc: IceDescription, shared: Arc<AgentShared>) -> Self {
        local_desc.supports_tcp = false;
        let now = Instant::now();
        Self {
            id,
            opts,
            shared,
            local_desc,
            remote_desc: None,
            remote_gathering_done: false,
            et_key: None,
            et_tid: random_u32().max(1),
            controlling: true,
            role_locked: false,
            tie_breaker: random_u64(),
            state: JUICE_STATE_DISCONNECTED,
            gathering_started: false,
            local_gathering_done: false,
            stun_addrs: Vec::new(),
            sockets: Vec::new(),
            socket_local_ips: Vec::new(),
            gather_txs: Vec::new(),
            probe_obs: Vec::new(),
            local_nat: NatProfile::default(),
            remote_nat: NatProfile::default(),
            srflx_emitted: false,
            pairs: Vec::new(),
            pending_pair_refresh: false,
            next_check_pacing: now,
            next_et_probe: now,
            connect_started: None,
            connected_at: None,
            last_rx_valid: None,
            next_keepalive: now,
            selected_local_idx: None,
            selected_sym_socket: None,
            selected_remote: None,
            selected_priority: 0,
            selected_via_et: false,
            selected_via_tcp: false,
            et_sym: None,
            et_sym_started: false,
            et_sym_finished: false,
            et_base_refresh_sock: None,
            et_base_refresh_tx: None,
            et_base_refresh_server: None,
            et_base_refresh_started: None,
            et_base_refresh_retried: false,
            et_base_refresh_done: false,
            remote_base_port_updates: 0,
            et_peer_observed_primary: None,
            same_public_v4: false,
            port_map_leases: Vec::new(),
            tcp_listener: None,
            tcp_local_addr: None,
            tcp_pending: Vec::new(),
            tcp_conns: Vec::new(),
            tcp_selected: None,
            tcp_next_dial: now,
            tcp_dial_rounds: 0,
        }
    }

    fn set_state(&mut self, new_state: i32) {
        if self.state == new_state {
            return;
        }
        self.state = new_state;
        self.shared.state.store(new_state, Ordering::Release);
        self.shared.inbox.push(P2pEvent::StateChanged(new_state));
    }

    fn sync_local_sdp(&self) {
        if let Ok(mut s) = self.shared.local_sdp.lock() {
            *s = self.local_desc.generate_sdp();
        }
    }

    fn emit_candidate(&mut self, cand: Candidate) {
        if self.local_desc.add_candidate(cand.clone()) {
            self.sync_local_sdp();
            self.shared
                .inbox
                .push(P2pEvent::Candidate(generate_candidate_sdp(&cand)));
        }
    }

    fn start_gathering(&mut self, now: Instant, port_map_tx: &Sender<PortMapResult>) {
        if self.gathering_started {
            return;
        }
        self.gathering_started = true;
        self.set_state(JUICE_STATE_GATHERING);

        let mut stun_addrs = Vec::new();
        if let Some(ref h) = self.opts.stun_host {
            for a in resolve_host_port(h, self.opts.stun_port) {
                if !stun_addrs.contains(&a) {
                    stun_addrs.push(a);
                }
            }
        }
        for (eh, ep) in &self.opts.extra_stun_servers {
            for a in resolve_host_port(eh, *ep) {
                if !stun_addrs.contains(&a) && stun_addrs.len() < 4 {
                    stun_addrs.push(a);
                }
            }
        }
        self.stun_addrs = stun_addrs.clone();

        let primary_stun = stun_addrs.first().copied();
        let allow_loopback = self.opts.allow_loopback || stun_addrs.is_empty();
        let mut local_ips = discover_local_ips(primary_stun, allow_loopback);
        if allow_loopback && !local_ips.iter().any(|ip| ip.is_ipv4() && ip.is_loopback()) {
            local_ips.push(IpAddr::V4(Ipv4Addr::LOCALHOST));
        }

        // 确保每种发现的地址族都绑定至少一个非阻塞 UDP socket（上限 8 个）
        let mut bound_count = 0usize;
        for (idx, ip) in local_ips.into_iter().enumerate() {
            if self.sockets.len() >= MAX_LOCAL_SOCKETS_PER_AGENT {
                break;
            }
            let bind_addr = SocketAddr::new(ip, 0);
            let Ok(sock) = UdpSocket::bind(bind_addr) else {
                continue;
            };
            if sock.set_nonblocking(true).is_err() {
                continue;
            }
            let Ok(actual) = sock.local_addr() else {
                continue;
            };
            let socket_idx = self.sockets.len();
            let sock = Arc::new(sock);
            self.sockets.push(sock);
            self.socket_local_ips.push(actual.ip());
            bound_count += 1;

            if self.opts.enable_port_mapping && socket_idx == 0 {
                if let IpAddr::V4(v4) = actual.ip() {
                    port_mapping::request_port_map(
                        self.id,
                        v4,
                        actual.port(),
                        MapProto::Udp,
                        port_map_tx.clone(),
                    );
                }
            }

            let prio = compute_candidate_priority(CandidateType::Host, actual.ip(), 1, idx);
            let host_cand = Candidate {
                foundation: (socket_idx + 1).to_string(),
                component: 1,
                priority: prio,
                addr: actual,
                cand_type: CandidateType::Host,
                et_ext: None,
            };
            self.emit_candidate(host_cand);

            // 若配置了 STUN 服务器且地址族匹配：
            // 对主 IPv4 socket 发送多 STUN + RFC 3489 CHANGE-REQUEST（对齐 EasyTier stun/client.rs:657-673）
            let family_stuns: Vec<SocketAddr> = stun_addrs
                .iter()
                .copied()
                .filter(|s| same_family(*s, actual))
                .collect();
            if let Some(&first_stun) = family_stuns.first() {
                let mut next_seq = 0usize;
                if self.opts.enable_easytier && actual.is_ipv4() && socket_idx == 0 {
                    for &srv in family_stuns.iter().take(3) {
                        let tx_id = random_bytes::<12>();
                        let req = stun::encode_server_binding_request(tx_id);
                        if self.sockets[socket_idx].send_to(&req, srv).is_ok() {
                            self.gather_txs.push(StunGatherTx {
                                seq: next_seq,
                                socket_idx,
                                is_aux: false,
                                is_change_req: false,
                                change_ip: false,
                                change_port: false,
                                aux_socket: None,
                                local_addr: actual,
                                server_addr: srv,
                                tx_id,
                                attempt: 1,
                                next_send: now + Duration::from_millis(STUN_GATHER_BACKOFF_MS[0]),
                                done: false,
                            });
                            next_seq += 1;
                        }
                    }

                    // CHANGE-REQUEST 探针：仅短重试，现代纯 RFC 5389 服务器丢弃时不会拖慢收集
                    for (chg_ip, chg_port) in [(false, true), (true, true)] {
                        let tx_id = random_bytes::<12>();
                        let req = stun::encode_change_request_binding(tx_id, chg_ip, chg_port);
                        if self.sockets[socket_idx].send_to(&req, first_stun).is_ok() {
                            self.gather_txs.push(StunGatherTx {
                                seq: next_seq,
                                socket_idx,
                                is_aux: false,
                                is_change_req: true,
                                change_ip: chg_ip,
                                change_port: chg_port,
                                aux_socket: None,
                                local_addr: actual,
                                server_addr: first_stun,
                                tx_id,
                                attempt: 1,
                                next_send: now
                                    + Duration::from_millis(STUN_CHANGE_REQ_BACKOFF_MS[0]),
                                done: false,
                            });
                            next_seq += 1;
                        }
                    }

                    // 额外 socket 采样（EasyTier get_extra_bind_result）：单 STUN 时采 2 个，多 STUN 时采 1 个
                    let aux_count = if family_stuns.len() >= 2 {
                        STUN_AUX_PROBES_MULTI_SERVER
                    } else {
                        STUN_AUX_PROBES_SINGLE_SERVER
                    };
                    for _ in 0..aux_count {
                        let Ok(aux) = UdpSocket::bind(SocketAddr::new(actual.ip(), 0)) else {
                            continue;
                        };
                        if aux.set_nonblocking(true).is_err() {
                            continue;
                        }
                        let Ok(aux_local) = aux.local_addr() else {
                            continue;
                        };
                        let aux_tx = random_bytes::<12>();
                        let aux_req = stun::encode_server_binding_request(aux_tx);
                        let _ = aux.send_to(&aux_req, first_stun);
                        self.gather_txs.push(StunGatherTx {
                            seq: next_seq,
                            socket_idx,
                            is_aux: true,
                            is_change_req: false,
                            change_ip: false,
                            change_port: false,
                            aux_socket: Some(Arc::new(aux)),
                            local_addr: aux_local,
                            server_addr: first_stun,
                            tx_id: aux_tx,
                            attempt: 1,
                            next_send: now + Duration::from_millis(STUN_GATHER_BACKOFF_MS[0]),
                            done: false,
                        });
                        next_seq += 1;
                    }
                } else {
                    let tx_id = random_bytes::<12>();
                    let req = stun::encode_server_binding_request(tx_id);
                    if self.sockets[socket_idx].send_to(&req, first_stun).is_ok() {
                        self.gather_txs.push(StunGatherTx {
                            seq: 0,
                            socket_idx,
                            is_aux: false,
                            is_change_req: false,
                            change_ip: false,
                            change_port: false,
                            aux_socket: None,
                            local_addr: actual,
                            server_addr: first_stun,
                            tx_id,
                            attempt: 1,
                            next_send: now + Duration::from_millis(STUN_GATHER_BACKOFF_MS[0]),
                            done: false,
                        });
                    }
                }
            }
        }

        if bound_count == 0 {
            self.set_state(JUICE_STATE_FAILED);
            return;
        }

        if self.opts.enable_tcp_fallback {
            if let Some(ip) = self
                .socket_local_ips
                .iter()
                .copied()
                .find(|ip| ip.is_ipv4())
                .or_else(|| self.socket_local_ips.first().copied())
            {
                if let Ok(listener) = tcp_punch::bind_reusable_tcp_listener(SocketAddr::new(ip, 0)) {
                    if let Ok(tcp_addr) = listener.local_addr() {
                        self.local_desc.supports_tcp = true;
                        self.tcp_local_addr = Some(tcp_addr);
                        self.tcp_listener = Some(listener);
                        self.emit_tcp_candidate(CandidateType::Host, tcp_addr);
                        if self.opts.enable_port_mapping {
                            if let IpAddr::V4(v4) = tcp_addr.ip() {
                                port_mapping::request_port_map(
                                    self.id,
                                    v4,
                                    tcp_addr.port(),
                                    MapProto::Tcp,
                                    port_map_tx.clone(),
                                );
                            }
                        }
                    }
                }
            }
        }

        if self.gather_txs.is_empty() {
            self.finish_gathering(now);
        } else {
            self.refresh_pairs(now);
        }
    }

    fn emit_tcp_candidate(&mut self, cand_type: CandidateType, addr: SocketAddr) {
        if self.local_desc.add_tcp_candidate(cand_type, addr) {
            self.sync_local_sdp();
            self.shared
                .inbox
                .push(P2pEvent::Candidate(generate_tcp_candidate_sdp(cand_type, addr)));
        }
    }

    fn apply_port_map_result(&mut self, res: PortMapResult, now: Instant) {
        self.port_map_leases.push(res.lease);
        match res.proto {
            MapProto::Udp => {
                let nat = if res.public_reachable {
                    NatClass::Cone
                } else {
                    self.local_nat.class
                };
                let prio = compute_candidate_priority(
                    CandidateType::ServerReflexive,
                    res.external_addr.ip(),
                    1,
                    0,
                );
                let ext = if self.opts.enable_easytier {
                    Some(EtCandidateExt {
                        nat,
                        stride: if res.public_reachable {
                            0
                        } else {
                            self.local_nat.stride
                        },
                        base_port: res.external_addr.port(),
                    })
                } else {
                    None
                };
                self.emit_candidate(Candidate {
                    foundation: "upnp".to_owned(),
                    component: 1,
                    priority: prio,
                    addr: res.external_addr,
                    cand_type: CandidateType::ServerReflexive,
                    et_ext: ext,
                });
                self.update_same_public_v4();
                self.pending_pair_refresh = true;
                self.refresh_pairs(now);
            }
            MapProto::Tcp => {
                if self.opts.enable_tcp_fallback {
                    self.local_desc.supports_tcp = true;
                    self.emit_tcp_candidate(CandidateType::ServerReflexive, res.external_addr);
                }
            }
        }
    }

    fn unmap_all_leases(&mut self) {
        for lease in self.port_map_leases.drain(..) {
            port_mapping::unmap_lease(lease);
        }
    }

    fn finish_gathering(&mut self, now: Instant) {
        if self.local_gathering_done {
            return;
        }
        self.local_gathering_done = true;
        self.local_desc.finished = true;
        self.emit_srflx_with_et_profile();
        self.sync_local_sdp();
        self.shared.inbox.push(P2pEvent::GatheringDone);

        if self.remote_desc.is_some() {
            self.refresh_pairs(now);
            if self.state == JUICE_STATE_GATHERING {
                self.set_state(JUICE_STATE_CONNECTING);
                self.connect_started.get_or_insert(now);
            }
        }
    }

    fn emit_srflx_with_et_profile(&mut self) {
        if self.srflx_emitted || self.probe_obs.is_empty() {
            return;
        }
        self.probe_obs.sort_by_key(|(seq, _)| *seq);
        let ordered: Vec<ProbeObservation> = self.probe_obs.iter().map(|(_, s)| *s).collect();
        self.local_nat = classify_nat_observations(&ordered);

        // 按公网映射 IP 去重输出 srflx（优先取主 socket 采样，以便 Cone NAT 直连命中）
        let mut emitted_ips = HashSet::new();
        let mut primary_list = Vec::new();
        for s in ordered.iter().filter(|o| o.is_primary_socket).chain(ordered.iter()) {
            if emitted_ips.insert(s.mapped_addr.ip()) {
                primary_list.push(s.mapped_addr);
            }
        }
        for (idx, addr) in primary_list.into_iter().enumerate() {
            let prio = compute_candidate_priority(CandidateType::ServerReflexive, addr.ip(), 1, idx);
            let ext = if self.opts.enable_easytier {
                Some(EtCandidateExt {
                    nat: self.local_nat.class,
                    stride: self.local_nat.stride,
                    base_port: if self.local_nat.base_port > 0 {
                        self.local_nat.base_port
                    } else {
                        addr.port()
                    },
                })
            } else {
                None
            };
            self.emit_candidate(Candidate {
                foundation: format!("srflx{idx}"),
                component: 1,
                priority: prio,
                addr,
                cand_type: CandidateType::ServerReflexive,
                et_ext: ext,
            });
        }
        self.srflx_emitted = true;
        self.update_same_public_v4();
    }

    fn update_same_public_v4(&mut self) {
        let local_pub: Vec<IpAddr> = self
            .local_desc
            .candidates
            .iter()
            .filter(|c| c.cand_type == CandidateType::ServerReflexive && c.addr.is_ipv4())
            .map(|c| c.addr.ip())
            .collect();
        if local_pub.is_empty() {
            return;
        }
        if let Some(ref remote) = self.remote_desc {
            self.same_public_v4 = remote
                .candidates
                .iter()
                .filter(|c| c.cand_type == CandidateType::ServerReflexive && c.addr.is_ipv4())
                .any(|c| local_pub.contains(&c.addr.ip()));
        }
    }

    fn apply_remote_desc(&mut self, desc: IceDescription, now: Instant) -> bool {
        if desc.ufrag.is_empty() || desc.pwd.is_empty() {
            return false;
        }
        if !self.role_locked {
            // 若尚未开始本地收集或先收到远端 Offer，则本端作为 Answerer（Controlled）
            if !self.gathering_started {
                self.controlling = false;
            }
            self.role_locked = true;
        }
        let remote_done = desc.finished;
        for c in &desc.candidates {
            if let Some(ext) = c.et_ext {
                self.absorb_remote_et_ext(ext);
            }
        }
        let key = shared_et_key(
            &self.local_desc.ufrag,
            &self.local_desc.pwd,
            &desc.ufrag,
            &desc.pwd,
        );
        self.et_key = Some(key.into_bytes());
        self.remote_desc = Some(desc);
        if remote_done {
            self.remote_gathering_done = true;
        }
        self.update_same_public_v4();
        self.pending_pair_refresh = true;
        self.refresh_pairs(now);
        if self.gathering_started
            && (self.state == JUICE_STATE_GATHERING || self.state == JUICE_STATE_DISCONNECTED)
        {
            self.set_state(JUICE_STATE_CONNECTING);
            self.connect_started.get_or_insert(now);
        }
        true
    }

    fn absorb_remote_et_ext(&mut self, ext: EtCandidateExt) {
        if ext.nat != NatClass::Unknown {
            self.remote_nat.class = ext.nat;
            if ext.stride != 0 {
                self.remote_nat.stride = ext.stride;
            }
            if ext.base_port > 0 {
                self.apply_remote_fresh_base_port(ext.base_port);
            }
        }
    }

    fn apply_remote_fresh_base_port(&mut self, fresh_port: u16) {
        if fresh_port == 0 || fresh_port == self.remote_nat.base_port {
            return;
        }
        let prev_base = self.remote_nat.base_port;
        let had_prev = prev_base > 0;
        self.remote_nat.base_port = fresh_port;
        // 对端在对称打洞启动前刷新了 base_port：若本端 ConeSprayer 仍在工作，立即重算线性预测窗口或 PBA 邻域起点
        if had_prev && fresh_port != prev_base && self.remote_base_port_updates < 2 {
            if let Some(ref mut sym) = self.et_sym {
                if sym.strategy == PunchStrategy::ConeSprayer {
                    if self.remote_nat.class.is_easy_sym() {
                        self.remote_base_port_updates += 1;
                        sym.linear_ports =
                            build_easy_sym_linear_targets(fresh_port, self.remote_nat.stride, sym.round);
                        sym.linear_cursor = 0;
                    } else if sym.round == 0 && sym.spray_sent_this_round < 64 {
                        self.remote_base_port_updates += 1;
                        sym.permuter = PortPermuter::new_with_base(random_u32(), fresh_port);
                    }
                }
            }
        }
    }

    fn add_remote_tcp_candidate(&mut self, cand_type: CandidateType, addr: SocketAddr, now: Instant) -> bool {
        let Some(ref mut remote) = self.remote_desc else {
            return false;
        };
        remote.supports_tcp = true;
        if !remote.add_tcp_candidate(cand_type, addr) {
            return false;
        }
        if self.state == JUICE_STATE_GATHERING && self.gathering_started {
            self.set_state(JUICE_STATE_CONNECTING);
            self.connect_started.get_or_insert(now);
        }
        true
    }

    fn add_remote_candidate(&mut self, cand: Candidate, now: Instant) -> bool {
        if let Some(ext) = cand.et_ext {
            self.absorb_remote_et_ext(ext);
        }
        let is_v4_srflx = cand.cand_type == CandidateType::ServerReflexive && cand.addr.is_ipv4();
        let cand_addr = cand.addr;
        let Some(ref mut remote) = self.remote_desc else {
            return false;
        };
        if !remote.add_candidate(cand) {
            return false;
        }
        if is_v4_srflx {
            if let Some(ref mut sym) = self.et_sym {
                let ip = cand_addr.ip();
                if sym.spray_target_ips.len() < 4 && !sym.spray_target_ips.contains(&ip) {
                    sym.spray_target_ips.push(ip);
                }
                if sym.spray_targets.len() < 8 && !sym.spray_targets.contains(&cand_addr) {
                    sym.spray_targets.push(cand_addr);
                }
            }
        }
        self.update_same_public_v4();
        self.pending_pair_refresh = true;
        self.refresh_pairs(now);
        if self.state == JUICE_STATE_GATHERING {
            self.set_state(JUICE_STATE_CONNECTING);
            self.connect_started.get_or_insert(now);
        }
        true
    }

    fn refresh_pairs(&mut self, now: Instant) {
        let Some(ref remote) = self.remote_desc else {
            return;
        };
        self.pending_pair_refresh = false;

        let mut existing: HashSet<(usize, SocketAddr)> = self
            .pairs
            .iter()
            .map(|p| (p.local_idx, p.remote_addr))
            .collect();

        for (local_cand_idx, lc) in self.local_desc.candidates.iter().enumerate() {
            // Host 候选拥有对应 socket；srflx 复用同地址族的首个 socket
            let Some(local_idx) = self.find_socket_for_candidate(lc) else {
                continue;
            };
            for rc in &remote.candidates {
                if !same_family(lc.addr, rc.addr) {
                    continue;
                }
                if !existing.insert((local_idx, rc.addr)) {
                    continue;
                }
                if self.pairs.len() >= MAX_PAIRS_PER_AGENT {
                    break;
                }
                let priority =
                    compute_pair_priority(lc, rc, self.controlling, self.same_public_v4);
                self.pairs.push(CandidatePair {
                    local_idx,
                    local_cand_idx,
                    remote_addr: rc.addr,
                    priority,
                    state: PairState::Waiting,
                    tx_id: random_bytes::<12>(),
                    retries: 0,
                    next_send: now,
                    nominated: false,
                });
            }
        }
        self.pairs.sort_by(|a, b| b.priority.cmp(&a.priority));
    }

    fn find_socket_for_candidate(&self, cand: &Candidate) -> Option<usize> {
        if cand.cand_type == CandidateType::Host {
            for (i, sock) in self.sockets.iter().enumerate() {
                if sock.local_addr().ok() == Some(cand.addr) {
                    return Some(i);
                }
            }
        }
        self.sockets
            .iter()
            .position(|s| s.local_addr().ok().is_some_and(|a| same_family(a, cand.addr)))
    }

    fn promote_path(
        &mut self,
        local_idx: Option<usize>,
        sym_socket: Option<Arc<UdpSocket>>,
        remote_addr: SocketAddr,
        priority: u64,
        via_et: bool,
        allow_equal_switch: bool,
        now: Instant,
        sym_budget: &mut usize,
    ) {
        let should_switch = self.selected_remote.is_none()
            || priority > self.selected_priority
            || (allow_equal_switch
                && priority == self.selected_priority
                && self.selected_remote != Some(remote_addr));
        if !should_switch {
            return;
        }
        let socket = match sym_socket.clone() {
            Some(s) => s,
            None => match local_idx.and_then(|i| self.sockets.get(i).cloned()) {
                Some(s) => s,
                None => return,
            },
        };
        self.selected_local_idx = local_idx;
        self.selected_sym_socket = sym_socket;
        self.selected_remote = Some(remote_addr);
        self.selected_priority = priority;
        self.selected_via_et = via_et;
        self.selected_via_tcp = false;
        self.tcp_selected = None;
        self.tcp_pending.clear();
        self.tcp_conns.clear();
        self.last_rx_valid = Some(now);
        self.next_keepalive = now + Duration::from_millis(KEEPALIVE_INTERVAL_MS);

        if let Ok(mut guard) = self.shared.selected.lock() {
            *guard = Some(SelectedPath {
                transport: SelectedTransport::Udp(socket, remote_addr),
                priority,
                via_easytier: via_et,
            });
        }

        if self.connected_at.is_none() {
            self.connected_at = Some(now);
            self.release_et_sym(sym_budget, true);
            self.set_state(JUICE_STATE_CONNECTED);
        }
    }

    fn promote_tcp_path(
        &mut self,
        writer: Arc<TcpSharedWriter>,
        remote_addr: SocketAddr,
        now: Instant,
        sym_budget: &mut usize,
    ) {
        if self.selected_remote.is_some() && TCP_PATH_PRIORITY <= self.selected_priority {
            return;
        }
        self.selected_local_idx = None;
        self.selected_sym_socket = None;
        self.selected_remote = Some(remote_addr);
        self.selected_priority = TCP_PATH_PRIORITY;
        self.selected_via_et = true;
        self.selected_via_tcp = true;
        self.tcp_selected = Some(Arc::clone(&writer));
        self.tcp_pending.clear();
        self.last_rx_valid = Some(now);
        self.next_keepalive = now + Duration::from_millis(KEEPALIVE_INTERVAL_MS);

        if let Ok(mut guard) = self.shared.selected.lock() {
            *guard = Some(SelectedPath {
                transport: SelectedTransport::Tcp(writer, remote_addr),
                priority: TCP_PATH_PRIORITY,
                via_easytier: true,
            });
        }

        if self.connected_at.is_none() {
            self.connected_at = Some(now);
            self.release_et_sym(sym_budget, false);
            self.set_state(JUICE_STATE_CONNECTED);
        }
    }

    fn release_et_sym(&mut self, sym_budget: &mut usize, keep_selected: bool) {
        if let Some(sym) = self.et_sym.take() {
            if sym.holds_budget {
                *sym_budget = sym_budget.saturating_sub(1);
            }
            if !keep_selected {
                drop(sym.sockets);
            }
        }
    }

    fn can_send_et(&self) -> bool {
        self.opts.enable_easytier
            && self.et_key.is_some()
            && self.remote_desc.as_ref().is_some_and(|r| r.supports_et)
    }

    fn tick(&mut self, now: Instant, sym_budget: &mut usize, recv_buf: &mut [u8]) {
        if self.state == JUICE_STATE_FAILED {
            return;
        }

        // 1. 轮询所有主 socket + 辅助采样 socket + base_port 刷新 socket + EasyTier 对称打洞 socket 数组
        self.poll_gather_aux_sockets(now, recv_buf);
        self.poll_et_base_refresh(now, recv_buf);
        self.poll_main_sockets(now, sym_budget, recv_buf);
        self.poll_et_sym_sockets(now, sym_budget, recv_buf);
        if self.opts.enable_tcp_fallback {
            self.poll_tcp(now, sym_budget);
        }

        // 2. 处理 STUN gathering 重传与超时收敛
        self.drive_gathering(now);

        if self.pending_pair_refresh {
            self.refresh_pairs(now);
        }

        // 3. 处理标准 ICE STUN 连通性检查与重传
        if self.remote_desc.is_some() {
            self.drive_ice_checks(now);
        }

        // 4. 处理 EasyTier 双轨快速直连探测（与 ICE 并行共存，仅在对端支持 ET 时发出）
        if self.can_send_et() {
            self.drive_et_fast_probes(now);
            self.drive_et_sym_punch(now, sym_budget);
        }

        // 5. 若 UDP 在宽限期内仍未连通，启动 TCP 同时打开 / 直连回落
        if self.opts.enable_tcp_fallback {
            self.drive_tcp_fallback(now);
        }

        // 6. 状态收敛、保活与超时回落
        self.drive_lifecycle(now, sym_budget);
    }

    fn poll_gather_aux_sockets(&mut self, now: Instant, recv_buf: &mut [u8]) {
        let mut collected = Vec::new();
        for tx in &mut self.gather_txs {
            if tx.done || !tx.is_aux {
                continue;
            }
            let Some(ref aux) = tx.aux_socket else {
                continue;
            };
            loop {
                match aux.recv_from(recv_buf) {
                    Ok((n, _from)) => {
                        if let Some(msg) = stun::decode(&recv_buf[..n], None) {
                            if msg.method == METHOD_BINDING
                                && msg.msg_class == CLASS_SUCCESS_RESP
                                && msg.tx_id == tx.tx_id
                            {
                                if let Some(mapped) = msg.mapped_addr {
                                    collected.push((
                                        tx.seq,
                                        ProbeObservation {
                                            local_addr: tx.local_addr,
                                            server_addr: tx.server_addr,
                                            recv_from_addr: normalize_addr(_from),
                                            mapped_addr: normalize_addr(mapped),
                                            is_primary_socket: false,
                                        },
                                    ));
                                    tx.done = true;
                                    break;
                                }
                            }
                        }
                    }
                    Err(e) if is_benign_udp_error(&e) => break,
                    Err(_) => {
                        tx.done = true;
                        break;
                    }
                }
            }
        }
        if !collected.is_empty() {
            self.probe_obs.extend(collected);
        }
        let _ = now;
    }

    fn poll_main_sockets(&mut self, now: Instant, sym_budget: &mut usize, recv_buf: &mut [u8]) {
        for idx in 0..self.sockets.len() {
            let sock = self.sockets[idx].clone();
            let mut icmp_skips = 0u32;
            loop {
                match sock.recv_from(recv_buf) {
                    Ok((n, raw_from)) => {
                        let from = normalize_addr(raw_from);
                        self.handle_incoming_packet(Some(idx), None, &recv_buf[..n], from, now, sym_budget);
                    }
                    Err(e) if is_udp_icmp_error(&e) && icmp_skips < 64 => {
                        icmp_skips += 1;
                        continue;
                    }
                    Err(e) if is_benign_udp_error(&e) => break,
                    Err(_) => break,
                }
            }
        }
    }

    fn poll_et_sym_sockets(&mut self, now: Instant, sym_budget: &mut usize, recv_buf: &mut [u8]) {
        let mut hits: Vec<(Arc<UdpSocket>, Vec<u8>, SocketAddr)> = Vec::new();
        if let Some(ref sym) = self.et_sym {
            for sock in &sym.sockets {
                let mut icmp_skips = 0u32;
                loop {
                    match sock.recv_from(recv_buf) {
                        Ok((n, raw_from)) => {
                            let from = normalize_addr(raw_from);
                            hits.push((sock.clone(), recv_buf[..n].to_vec(), from));
                        }
                        Err(e) if is_udp_icmp_error(&e) && icmp_skips < 64 => {
                            icmp_skips += 1;
                            continue;
                        }
                        Err(e) if is_benign_udp_error(&e) => break,
                        Err(_) => break,
                    }
                }
            }
        }
        // 已获胜并 zero-fd 晋升的对称 socket 必须持续轮询以接收业务数据与保活包
        if let Some(ref sel) = self.selected_sym_socket {
            let already_polled = self
                .et_sym
                .as_ref()
                .is_some_and(|sym| sym.sockets.iter().any(|s| Arc::ptr_eq(s, sel)));
            if !already_polled {
                let mut icmp_skips = 0u32;
                loop {
                    match sel.recv_from(recv_buf) {
                        Ok((n, raw_from)) => {
                            let from = normalize_addr(raw_from);
                            hits.push((sel.clone(), recv_buf[..n].to_vec(), from));
                        }
                        Err(e) if is_udp_icmp_error(&e) && icmp_skips < 64 => {
                            icmp_skips += 1;
                            continue;
                        }
                        Err(e) if is_benign_udp_error(&e) => break,
                        Err(_) => break,
                    }
                }
            }
        }
        for (sock, data, from) in hits {
            self.handle_incoming_packet(None, Some(sock), &data, from, now, sym_budget);
        }
    }

    fn handle_incoming_packet(
        &mut self,
        local_idx: Option<usize>,
        sym_socket: Option<Arc<UdpSocket>>,
        data: &[u8],
        from: SocketAddr,
        now: Instant,
        sym_budget: &mut usize,
    ) {
        if data.is_empty() || data.len() > MAX_PACKET_LEN {
            return;
        }

        if stun::is_stun_packet(data) {
            self.handle_stun_packet(local_idx, sym_socket, data, from, now, sym_budget);
            return;
        }

        if self.opts.enable_easytier && looks_like_etph(data) {
            if let Some(ref key) = self.et_key {
                if let Some(pkt) = decode_etph(data, key) {
                    self.handle_etph_packet(local_idx, sym_socket, pkt, from, now, sym_budget);
                    return;
                }
            }
        }

        // 上层加密应用数据（AES-256-GCM 帧）：仅在已连通时上报并刷新活性时间
        if self.selected_remote.is_some() {
            self.last_rx_valid = Some(now);
            self.shared.inbox.push(P2pEvent::Data(data.to_vec()));
        }
    }

    fn handle_stun_packet(
        &mut self,
        local_idx: Option<usize>,
        sym_socket: Option<Arc<UdpSocket>>,
        data: &[u8],
        from: SocketAddr,
        now: Instant,
        sym_budget: &mut usize,
    ) {
        // 先检查是否匹配 STUN Server Gathering 事务（按 tx_id 匹配，允许 CHANGE-REQUEST 异源 IP/端口回包）
        if let Some(li) = local_idx {
            let mut matched_gather: Option<(usize, ProbeObservation)> = None;
            for tx in &mut self.gather_txs {
                if !tx.done && !tx.is_aux && tx.socket_idx == li {
                    if let Some(msg) = stun::decode(data, None) {
                        if msg.method == METHOD_BINDING
                            && msg.msg_class == CLASS_SUCCESS_RESP
                            && msg.tx_id == tx.tx_id
                        {
                            if let Some(mapped) = msg.mapped_addr {
                                tx.done = true;
                                matched_gather = Some((
                                    tx.seq,
                                    ProbeObservation {
                                        local_addr: tx.local_addr,
                                        server_addr: tx.server_addr,
                                        recv_from_addr: from,
                                        mapped_addr: normalize_addr(mapped),
                                        is_primary_socket: true,
                                    },
                                ));
                                break;
                            }
                        }
                    }
                }
            }
            if let Some((seq, obs)) = matched_gather {
                self.probe_obs.push((seq, obs));
                return;
            }
        }

        let Some(remote_desc) = self.remote_desc.clone() else {
            return;
        };

        let sender_sock = sym_socket
            .clone()
            .or_else(|| local_idx.and_then(|i| self.sockets.get(i).cloned()));
        let Some(sock) = sender_sock else {
            return;
        };

        // 解析 STUN 头部区分请求/响应/指示
        let msg_type = u16::from_be_bytes([data[0], data[1]]);
        let msg_class = msg_type & stun::CLASS_MASK;
        let method = msg_type & !stun::CLASS_MASK;
        if method != METHOD_BINDING {
            return;
        }

        match msg_class {
            CLASS_INDICATION => {
                if stun::decode(data, None).is_some() {
                    self.last_rx_valid = Some(now);
                }
            }
            CLASS_REQUEST => {
                let Some(msg) = stun::decode(data, Some(self.local_desc.pwd.as_bytes())) else {
                    return;
                };
                if msg.integrity_valid == Some(false) || !msg.has_message_integrity {
                    return;
                }
                if msg.has_fingerprint && msg.fingerprint_valid == Some(false) {
                    return;
                }
                let expected_user = format!("{}:{}", self.local_desc.ufrag, remote_desc.ufrag);
                if msg.username.as_deref() != Some(expected_user.as_str()) {
                    return;
                }

                // RFC 8445 §7.3.1.1 Role Conflict 仲裁
                if let Some(peer_tb) = msg.ice_controlling {
                    if self.controlling {
                        if self.tie_breaker >= peer_tb {
                            let err = stun::encode_binding_error_response(
                                msg.tx_id,
                                ERR_ROLE_CONFLICT,
                                "Role Conflict",
                                Some(&self.local_desc.pwd),
                            );
                            let _ = sock.send_to(&err, from);
                            return;
                        } else {
                            self.controlling = false;
                        }
                    }
                } else if let Some(peer_tb) = msg.ice_controlled {
                    if !self.controlling {
                        if self.tie_breaker >= peer_tb {
                            self.controlling = true;
                        } else {
                            let err = stun::encode_binding_error_response(
                                msg.tx_id,
                                ERR_ROLE_CONFLICT,
                                "Role Conflict",
                                Some(&self.local_desc.pwd),
                            );
                            let _ = sock.send_to(&err, from);
                            return;
                        }
                    }
                }

                let resp = stun::encode_binding_success_response(
                    msg.tx_id,
                    from,
                    Some(&self.local_desc.pwd),
                );
                let _ = sock.send_to(&resp, from);
                self.last_rx_valid = Some(now);

                // Peer-Reflexive (prflx) 自动学习并触发反向探测
                if let Some(li) = local_idx {
                    if !self.pairs.iter().any(|p| p.local_idx == li && p.remote_addr == from)
                        && self.pairs.len() < MAX_PAIRS_PER_AGENT
                    {
                        let prflx_prio =
                            compute_candidate_priority(CandidateType::PeerReflexive, from.ip(), 1, 0);
                        let local_prio = self
                            .local_desc
                            .candidates
                            .first()
                            .map_or(prflx_prio, |c| c.priority);
                        let pair_prio = (u64::from(local_prio.min(prflx_prio)) << 32)
                            + (u64::from(local_prio.max(prflx_prio)) << 1);
                        self.pairs.push(CandidatePair {
                            local_idx: li,
                            local_cand_idx: 0,
                            remote_addr: from,
                            priority: pair_prio,
                            state: PairState::Waiting,
                            tx_id: random_bytes::<12>(),
                            retries: 0,
                            next_send: now,
                            nominated: msg.use_candidate,
                        });
                        self.pairs.sort_by(|a, b| b.priority.cmp(&a.priority));
                    }
                }

                if msg.use_candidate && !self.controlling {
                    let prio = msg.priority.map_or(100, |p| u64::from(p) << 20);
                    self.promote_path(local_idx, sym_socket, from, prio, false, false, now, sym_budget);
                }
            }
            CLASS_SUCCESS_RESP => {
                let Some(msg) = stun::decode(data, Some(remote_desc.pwd.as_bytes())) else {
                    return;
                };
                if msg.integrity_valid == Some(false) || !msg.has_message_integrity {
                    return;
                }
                if msg.has_fingerprint && msg.fingerprint_valid == Some(false) {
                    return;
                }
                let Some(pair_idx) = self.pairs.iter().position(|p| p.tx_id == msg.tx_id) else {
                    return;
                };
                if let Some(obs) = msg.mapped_addr {
                    self.update_observed_source(local_idx, normalize_addr(obs));
                }

                let (pair_prio, pair_remote, was_nominated, pair_local_idx) = {
                    let p = &mut self.pairs[pair_idx];
                    p.state = PairState::Succeeded;
                    (p.priority, p.remote_addr, p.nominated, p.local_idx)
                };

                // Controlling 端收到首次有效响应后立即发起 Nomination，并立刻提升为可用路径
                if self.controlling && !was_nominated {
                    let nominate_tx = random_bytes::<12>();
                    let local_prio = self
                        .local_desc
                        .candidates
                        .get(self.pairs[pair_idx].local_cand_idx)
                        .map_or(compute_candidate_priority(CandidateType::Host, from.ip(), 1, 0), |c| c.priority);
                    let username = format!("{}:{}", remote_desc.ufrag, self.local_desc.ufrag);
                    let req = stun::encode_check_request(&CheckRequestParams {
                        tx_id: nominate_tx,
                        username: &username,
                        password: &remote_desc.pwd,
                        priority: local_prio,
                        controlling: true,
                        tie_breaker: self.tie_breaker,
                        use_candidate: true,
                    });
                    if let Some(s) = self.sockets.get(pair_local_idx) {
                        let _ = s.send_to(&req, pair_remote);
                    }
                    self.pairs[pair_idx].tx_id = nominate_tx;
                    self.pairs[pair_idx].nominated = true;
                }

                self.promote_path(
                    Some(pair_local_idx),
                    None,
                    pair_remote,
                    pair_prio,
                    false,
                    false,
                    now,
                    sym_budget,
                );
            }
            CLASS_ERROR_RESP => {
                let Some(msg) = stun::decode(data, Some(remote_desc.pwd.as_bytes())) else {
                    return;
                };
                if let Some((ERR_ROLE_CONFLICT, _)) = msg.error_code {
                    self.controlling = !self.controlling;
                    if let Some(p) = self.pairs.iter_mut().find(|p| p.tx_id == msg.tx_id) {
                        p.tx_id = random_bytes::<12>();
                        p.next_send = now;
                        p.state = PairState::Waiting;
                    }
                }
            }
            _ => {}
        }
    }

    fn update_observed_source(&mut self, local_idx: Option<usize>, observed: SocketAddr) {
        if local_idx != Some(0) {
            return;
        }
        self.et_peer_observed_primary = Some(observed);
        if let Some((_, first_stun)) = self
            .probe_obs
            .iter()
            .find(|(_, s)| s.is_primary_socket && s.local_addr.is_ipv4())
        {
            if observed.is_ipv4() && first_stun.mapped_addr.ip() == observed.ip() {
                if first_stun.mapped_addr.port() == observed.port() {
                    // 同一 socket 访问不同目的地址映射端口一致 -> 实锤 Cone NAT！
                    self.local_nat.class = NatClass::Cone;
                    self.local_nat.stride = 0;
                    self.local_nat.base_port = observed.port();
                } else {
                    let delta = i32::from(observed.port()) - i32::from(first_stun.mapped_addr.port());
                    if (1..=16).contains(&delta) {
                        self.local_nat.class = NatClass::EasySymInc;
                        self.local_nat.stride = delta as i16;
                        self.local_nat.base_port = observed.port();
                    } else if (-16..=-1).contains(&delta) {
                        self.local_nat.class = NatClass::EasySymDec;
                        self.local_nat.stride = delta as i16;
                        self.local_nat.base_port = observed.port();
                    } else {
                        self.local_nat.class = NatClass::HardSym;
                        self.local_nat.base_port = observed.port();
                    }
                }
            }
        }
    }

    fn handle_etph_packet(
        &mut self,
        local_idx: Option<usize>,
        sym_socket: Option<Arc<UdpSocket>>,
        pkt: EtphPacket,
        from: SocketAddr,
        now: Instant,
        sym_budget: &mut usize,
    ) {
        if let Some(ref mut remote) = self.remote_desc {
            remote.supports_et = true;
        }
        if pkt.sender_nat != NatClass::Unknown {
            self.remote_nat.class = pkt.sender_nat;
        }
        if let Some(obs) = pkt.observed_addr {
            if pkt.kind != ETPH_KIND_BASE_PORT {
                self.update_observed_source(local_idx, normalize_addr(obs));
            }
        }

        let Some(ref key) = self.et_key else {
            return;
        };
        let sock = sym_socket
            .clone()
            .or_else(|| local_idx.and_then(|i| self.sockets.get(i).cloned()));
        let Some(sock) = sock else {
            return;
        };

        let calc_et_prio = |addr: SocketAddr, is_main: bool, same_pub: bool| -> u64 {
            let is_lan_v4 = addr.is_ipv4() && super::addr::is_private_or_local_ip(addr.ip());
            if addr.is_ipv6() {
                (1u64 << 59) | (1u64 << 40)
            } else if is_lan_v4 && same_pub {
                1u64 << 60
            } else if is_main {
                (1u64 << 58) | (1u64 << 32)
            } else {
                1u64 << 57
            }
        };

        match pkt.kind {
            ETPH_KIND_KEEPALIVE => {
                self.last_rx_valid = Some(now);
            }
            ETPH_KIND_BASE_PORT => {
                if let Some(fresh) = pkt.observed_addr {
                    self.apply_remote_fresh_base_port(fresh.port());
                }
            }
            ETPH_KIND_PROBE => {
                self.last_rx_valid = Some(now);
                // 对端已确认单向可达并携带 USE_CANDIDATE：直接晋升且不再回发 PROBE_ACK，杜绝 ping-pong 放大环路；
                // 若本端为 Cone（主 socket）且此前先选中了对端已释放的另一个对称 socket，则允许切换到对端最终保留的存活 socket。
                if (pkt.flags & ETPH_FLAG_USE_CANDIDATE) != 0 {
                    let prio = calc_et_prio(from, local_idx.is_some(), self.same_public_v4);
                    let allow_equal_switch =
                        local_idx.is_some() && self.selected_sym_socket.is_none() && self.selected_via_et;
                    self.promote_path(
                        local_idx,
                        sym_socket,
                        from,
                        prio,
                        true,
                        allow_equal_switch,
                        now,
                        sym_budget,
                    );
                    return;
                }
                // 普通 Probe：立即原路回送 ProbeAck 并携带观察到的真实公网源地址（Observed-Source 反射）
                let flags = (if self.controlling { ETPH_FLAG_CONTROLLING } else { 0 })
                    | ETPH_FLAG_USE_CANDIDATE;
                let ack = encode_etph(
                    &EtphPacket {
                        kind: ETPH_KIND_PROBE_ACK,
                        flags,
                        tid: pkt.tid,
                        observed_addr: Some(from),
                        sender_nat: self.local_nat.class,
                    },
                    key,
                );
                let _ = sock.send_to(&ack, from);
                if self.selected_remote.is_none() {
                    let _ = sock.send_to(&ack, from);
                }
            }
            ETPH_KIND_PROBE_ACK => {
                let prio = calc_et_prio(from, local_idx.is_some(), self.same_public_v4);
                let should_confirm = self.selected_remote.is_none() || prio > self.selected_priority;
                // 仅在首次选定或升级更优路径时回发带 USE_CANDIDATE 的终结确认包（对端不再回包）
                if should_confirm {
                    let confirm = encode_etph(
                        &EtphPacket {
                            kind: ETPH_KIND_PROBE,
                            flags: (if self.controlling { ETPH_FLAG_CONTROLLING } else { 0 })
                                | ETPH_FLAG_USE_CANDIDATE,
                            tid: pkt.tid,
                            observed_addr: Some(from),
                            sender_nat: self.local_nat.class,
                        },
                        key,
                    );
                    let _ = sock.send_to(&confirm, from);
                    let _ = sock.send_to(&confirm, from);
                }
                self.promote_path(local_idx, sym_socket, from, prio, true, false, now, sym_budget);
            }
            _ => {}
        }
    }

    fn drive_gathering(&mut self, now: Instant) {
        if !self.gathering_started || self.local_gathering_done {
            return;
        }
        // 多 STUN 已完成且主 IPv4 socket 已获 ≥2 个不同响应源：足以精确判定 NAT 类型，
        // 无需继续干等被 NAT3 丢弃的异源 CHANGE-REQUEST 超时（可省 ~650ms 建连延迟）。
        let non_cr_pending = self.gather_txs.iter().any(|tx| !tx.done && !tx.is_change_req);
        if !non_cr_pending {
            let mut distinct_primary: Vec<SocketAddr> = Vec::new();
            for (_, o) in &self.probe_obs {
                if o.is_primary_socket && o.local_addr.is_ipv4() && !distinct_primary.contains(&o.recv_from_addr) {
                    distinct_primary.push(o.recv_from_addr);
                }
            }
            if distinct_primary.len() >= 2 {
                for tx in &mut self.gather_txs {
                    if tx.is_change_req {
                        tx.done = true;
                    }
                }
                self.finish_gathering(now);
                return;
            }
        }
        let mut any_pending = false;
        for tx in &mut self.gather_txs {
            if tx.done {
                continue;
            }
            if now < tx.next_send {
                any_pending = true;
                continue;
            }
            let schedule = if tx.is_change_req {
                STUN_CHANGE_REQ_BACKOFF_MS
            } else {
                STUN_GATHER_BACKOFF_MS
            };
            if tx.attempt >= schedule.len() {
                tx.done = true;
                continue;
            }
            let req = if tx.is_change_req {
                stun::encode_change_request_binding(tx.tx_id, tx.change_ip, tx.change_port)
            } else {
                stun::encode_server_binding_request(tx.tx_id)
            };
            let sock = if tx.is_aux {
                tx.aux_socket.as_ref()
            } else {
                self.sockets.get(tx.socket_idx)
            };
            if let Some(s) = sock {
                let _ = s.send_to(&req, tx.server_addr);
            }
            tx.next_send = now + Duration::from_millis(schedule[tx.attempt]);
            tx.attempt += 1;
            any_pending = true;
        }
        if !any_pending {
            self.finish_gathering(now);
        }
    }

    fn drive_ice_checks(&mut self, now: Instant) {
        let Some(ref remote_desc) = self.remote_desc else {
            return;
        };
        if self.state == JUICE_STATE_CONNECTED && self.connected_at.is_some_and(|t| {
            now.duration_since(t) >= Duration::from_millis(NOMINATION_SETTLE_MS)
        }) {
            return;
        }

        if now < self.next_check_pacing {
            return;
        }

        let username = format!("{}:{}", remote_desc.ufrag, self.local_desc.ufrag);
        let password = remote_desc.pwd.clone();

        let mut sent_one = false;
        for p in &mut self.pairs {
            if matches!(p.state, PairState::Succeeded | PairState::Failed) {
                continue;
            }
            if now < p.next_send {
                continue;
            }
            if p.retries >= ICE_CHECK_MAX_RETRIES {
                p.state = PairState::Failed;
                continue;
            }
            let Some(sock) = self.sockets.get(p.local_idx) else {
                p.state = PairState::Failed;
                continue;
            };
            let local_prio = self
                .local_desc
                .candidates
                .get(p.local_cand_idx)
                .map_or(compute_candidate_priority(CandidateType::Host, p.remote_addr.ip(), 1, 0), |c| c.priority);
            let req = stun::encode_check_request(&CheckRequestParams {
                tx_id: p.tx_id,
                username: &username,
                password: &password,
                priority: local_prio,
                controlling: self.controlling,
                tie_breaker: self.tie_breaker,
                use_candidate: false,
            });
            let _ = sock.send_to(&req, p.remote_addr);
            p.state = PairState::InProgress;
            let shift = u32::from(p.retries.min(4));
            let rto = ICE_CHECK_BASE_RTO_MS.saturating_mul(1u64 << shift).min(3000);
            p.retries = p.retries.saturating_add(1);
            p.next_send = now + Duration::from_millis(rto);
            self.next_check_pacing = now + Duration::from_millis(ICE_CHECK_PACING_MS);
            sent_one = true;
            break;
        }
        let _ = sent_one;
    }

    fn drive_et_fast_probes(&mut self, now: Instant) {
        if self.selected_remote.is_some() || now < self.next_et_probe {
            return;
        }
        let Some(ref key) = self.et_key else {
            return;
        };
        let Some(ref remote) = self.remote_desc else {
            return;
        };
        if remote.candidates.is_empty() || self.sockets.is_empty() {
            return;
        }

        let probe = encode_etph(
            &EtphPacket {
                kind: ETPH_KIND_PROBE,
                flags: if self.controlling { ETPH_FLAG_CONTROLLING } else { 0 },
                tid: self.et_tid,
                observed_addr: None,
                sender_nat: self.local_nat.class,
            },
            key,
        );

        // 向最高优先级的 4 个候选对双发 ETPH 探测（对齐 EasyTier 多包抗丢包策略）
        for p in self.pairs.iter().take(4) {
            if let Some(s) = self.sockets.get(p.local_idx) {
                let _ = s.send_to(&probe, p.remote_addr);
                let _ = s.send_to(&probe, p.remote_addr);
            }
        }
        self.next_et_probe = now + Duration::from_millis(ET_PROBE_INTERVAL_MS);
    }

    fn poll_et_base_refresh(&mut self, now: Instant, recv_buf: &mut [u8]) {
        if self.et_base_refresh_done {
            return;
        }
        let (Some(sock), Some(tx_id)) = (self.et_base_refresh_sock.clone(), self.et_base_refresh_tx)
        else {
            return;
        };
        let mut fresh_mapped: Option<SocketAddr> = None;
        let mut fatal_err = false;
        loop {
            match sock.recv_from(recv_buf) {
                Ok((n, _from)) => {
                    if let Some(msg) = stun::decode(&recv_buf[..n], None) {
                        if msg.method == METHOD_BINDING
                            && msg.msg_class == CLASS_SUCCESS_RESP
                            && msg.tx_id == tx_id
                        {
                            if let Some(mapped) = msg.mapped_addr {
                                fresh_mapped = Some(normalize_addr(mapped));
                                break;
                            }
                        }
                    }
                }
                Err(e) if is_benign_udp_error(&e) => break,
                Err(_) => {
                    fatal_err = true;
                    break;
                }
            }
        }

        if let Some(fresh_addr) = fresh_mapped {
            self.local_nat.base_port = fresh_addr.port();
            self.et_base_refresh_sock = None;
            self.et_base_refresh_tx = None;
            self.et_base_refresh_server = None;
            self.et_base_refresh_started = None;
            self.et_base_refresh_done = true;

            // 双通道即时同步新鲜 base_port：
            // 1) Trickle ICE candidate（经 MC 信令转发，即使双端对称 NAT 尚未打通也能送达对端）；
            let prio = compute_candidate_priority(
                CandidateType::ServerReflexive,
                fresh_addr.ip(),
                1,
                0,
            );
            self.emit_candidate(Candidate {
                foundation: "etrefresh".to_owned(),
                component: 1,
                priority: prio,
                addr: fresh_addr,
                cand_type: CandidateType::ServerReflexive,
                et_ext: Some(EtCandidateExt {
                    nat: self.local_nat.class,
                    stride: self.local_nat.stride,
                    base_port: fresh_addr.port(),
                }),
            });
            // 2) 直发 ETPH_KIND_BASE_PORT 帧给高优先级候选（若对端 Cone 可直达则零信令延迟命中）。
            if let Some(ref key) = self.et_key {
                if self.can_send_et() {
                    let pkt = encode_etph(
                        &EtphPacket {
                            kind: ETPH_KIND_BASE_PORT,
                            flags: if self.controlling { ETPH_FLAG_CONTROLLING } else { 0 },
                            tid: self.et_tid,
                            observed_addr: Some(fresh_addr),
                            sender_nat: self.local_nat.class,
                        },
                        key,
                    );
                    for p in self.pairs.iter().take(4) {
                        if let Some(s) = self.sockets.get(p.local_idx) {
                            let _ = s.send_to(&pkt, p.remote_addr);
                            let _ = s.send_to(&pkt, p.remote_addr);
                        }
                    }
                }
            }
            let _ = now;
        } else if fatal_err {
            self.et_base_refresh_sock = None;
            self.et_base_refresh_tx = None;
            self.et_base_refresh_server = None;
            self.et_base_refresh_started = None;
            self.et_base_refresh_done = true;
        }
    }

    fn drive_et_sym_punch(&mut self, now: Instant, sym_budget: &mut usize) {
        if self.selected_remote.is_some() || self.et_sym_finished {
            return;
        }
        // 等待本地与远端收集完成或达到宽限期（普通 LAN/Cone 20ms 内即连通，不会白开对称 socket）
        let Some(started) = self.connect_started else {
            return;
        };
        if now.duration_since(started) < Duration::from_millis(ET_GRACE_BEFORE_SYM_MS) {
            return;
        }
        if !self.local_gathering_done {
            return;
        }

        let strategy = select_strategy(self.local_nat.class, self.remote_nat.class);
        if matches!(strategy, PunchStrategy::ConeToCone | PunchStrategy::Conservative) {
            return;
        }

        // 启动对称打洞状态
        if !self.et_sym_started {
            let Some(ref remote) = self.remote_desc else {
                return;
            };
            let v4_targets: Vec<SocketAddr> = remote
                .candidates
                .iter()
                .filter(|c| c.cand_type == CandidateType::ServerReflexive && c.addr.is_ipv4())
                .map(|c| c.addr)
                .collect();
            if v4_targets.is_empty() {
                return;
            }
            let bind_ip = self
                .socket_local_ips
                .iter()
                .copied()
                .find(|ip| ip.is_ipv4())
                .unwrap_or(IpAddr::V4(Ipv4Addr::UNSPECIFIED));

            // 在 BothEasySym / SymSender 启动 socket 阵列前，即时刷新一次新鲜 base_port（对齐 EasyTier client.rs/server.rs）
            if matches!(strategy, PunchStrategy::SymSender | PunchStrategy::BothEasySym)
                && !self.et_base_refresh_done
            {
                if self.et_base_refresh_sock.is_none() {
                    if let Some(&stun_v4) = self.stun_addrs.iter().find(|a| a.is_ipv4()) {
                        if let Ok(rsock) = UdpSocket::bind(SocketAddr::new(bind_ip, 0)) {
                            if rsock.set_nonblocking(true).is_ok() {
                                let tx_id = random_bytes::<12>();
                                let req = stun::encode_server_binding_request(tx_id);
                                if rsock.send_to(&req, stun_v4).is_ok() {
                                    self.et_base_refresh_sock = Some(Arc::new(rsock));
                                    self.et_base_refresh_tx = Some(tx_id);
                                    self.et_base_refresh_server = Some(stun_v4);
                                    self.et_base_refresh_started = Some(now);
                                    self.et_base_refresh_retried = false;
                                    return;
                                }
                            }
                        }
                    }
                    self.et_base_refresh_done = true;
                } else if let Some(refresh_started) = self.et_base_refresh_started {
                    let elapsed = now.duration_since(refresh_started);
                    if elapsed >= Duration::from_millis(ET_BASE_REFRESH_TIMEOUT_MS) {
                        self.et_base_refresh_sock = None;
                        self.et_base_refresh_tx = None;
                        self.et_base_refresh_server = None;
                        self.et_base_refresh_started = None;
                        self.et_base_refresh_done = true;
                    } else if elapsed >= Duration::from_millis(ET_BASE_REFRESH_RETRY_MS)
                        && !self.et_base_refresh_retried
                    {
                        self.et_base_refresh_retried = true;
                        if let (Some(ref sock), Some(tx_id), Some(srv)) = (
                            self.et_base_refresh_sock.as_ref(),
                            self.et_base_refresh_tx,
                            self.et_base_refresh_server,
                        ) {
                            let req = stun::encode_server_binding_request(tx_id);
                            let _ = sock.send_to(&req, srv);
                        }
                        return;
                    } else {
                        return;
                    }
                }
            }

            let mut sockets = Vec::new();
            let mut holds_budget = false;
            if matches!(strategy, PunchStrategy::SymSender | PunchStrategy::BothEasySym) {
                if *sym_budget >= MAX_CONCURRENT_SYM_PUNCHES {
                    return;
                }
                let target_count =
                    adaptive_sym_socket_count(*sym_budget, strategy == PunchStrategy::BothEasySym);
                for _ in 0..target_count {
                    let Ok(s) = UdpSocket::bind(SocketAddr::new(bind_ip, 0)) else {
                        break;
                    };
                    if s.set_nonblocking(true).is_err() {
                        break;
                    }
                    sockets.push(Arc::new(s));
                }
                if sockets.is_empty() {
                    self.et_sym_finished = true;
                    return;
                }
                *sym_budget += 1;
                holds_budget = true;
            }

            let mut spray_target_ips: Vec<IpAddr> = Vec::with_capacity(4);
            for addr in &v4_targets {
                let ip = addr.ip();
                if !spray_target_ips.contains(&ip) {
                    spray_target_ips.push(ip);
                    if spray_target_ips.len() >= 4 {
                        break;
                    }
                }
            }

            let base = if self.remote_nat.base_port > 0 {
                self.remote_nat.base_port
            } else {
                v4_targets[0].port()
            };
            let linear_ports = if self.remote_nat.class.is_easy_sym() {
                build_easy_sym_linear_targets(base, self.remote_nat.stride, 0)
            } else {
                Vec::new()
            };

            self.et_sym_started = true;
            self.et_sym = Some(EtSymState {
                strategy,
                sockets,
                round: 0,
                round_started: now,
                next_tick: now,
                spray_targets: v4_targets,
                spray_target_ips,
                linear_ports,
                linear_cursor: 0,
                permuter: PortPermuter::new_with_base(random_u32(), base),
                spray_sent_this_round: 0,
                spray_budget_this_round: random_spray_budget_for_round(0),
                both_easy_fanout_tick: 0,
                holds_budget,
            });
        }

        let Some(ref key) = self.et_key else {
            return;
        };
        let probe = encode_etph(
            &EtphPacket {
                kind: ETPH_KIND_PROBE,
                flags: if self.controlling { ETPH_FLAG_CONTROLLING } else { 0 },
                tid: self.et_tid,
                observed_addr: None,
                sender_nat: self.local_nat.class,
            },
            key,
        );
        let want_loopback = self
            .et_sym
            .as_ref()
            .is_some_and(|s| !s.spray_target_ips.is_empty() && s.spray_target_ips.iter().all(|ip| ip.is_loopback()));
        let main_v4 = self
            .sockets
            .iter()
            .find(|s| s.local_addr().is_ok_and(|a| a.is_ipv4() && a.ip().is_loopback() == want_loopback))
            .or_else(|| {
                self.sockets
                    .iter()
                    .find(|s| s.local_addr().is_ok_and(|a| a.is_ipv4()))
            })
            .cloned();

        let mut finished_now = false;
        if let Some(ref mut sym) = self.et_sym {
            if now < sym.next_tick {
                return;
            }
            let tick_ms = if matches!(sym.strategy, PunchStrategy::SymSender | PunchStrategy::BothEasySym) {
                100
            } else {
                ET_SYM_BURST_TICK_MS
            };
            sym.next_tick = now + Duration::from_millis(tick_ms);

            if now.duration_since(sym.round_started) >= Duration::from_millis(ET_SYM_ROUND_MS) {
                sym.round += 1;
                if sym.round >= ET_MAX_SYM_ROUNDS {
                    finished_now = true;
                } else {
                    sym.round_started = now;
                    sym.spray_sent_this_round = 0;
                    sym.spray_budget_this_round = random_spray_budget_for_round(sym.round);
                    // 对齐 EasyTier client.rs:394-441 两阶段流水线：
                    // Round 0 尝试 EasySym 50 端口线性预测，未命中后 Round 1+ 自动切换为不重复 PBA256+Mix 随机喷洒
                    sym.linear_ports.clear();
                    sym.linear_cursor = 0;
                }
            }

            if !finished_now {
                let primary_target = sym.spray_targets[0];
                match sym.strategy {
                    PunchStrategy::SymSender => {
                        // 自适应 84/32 socket 阵列齐射到 Cone 对端固定映射地址（单 IP 双发；多公网 IP 时每 IP 一发覆盖 MultiWanCone）
                        if sym.spray_target_ips.len() >= 2 {
                            let mut targets: Vec<SocketAddr> = Vec::with_capacity(sym.spray_target_ips.len());
                            for &ip in &sym.spray_target_ips {
                                if let Some(&addr) = sym.spray_targets.iter().find(|a| a.ip() == ip) {
                                    targets.push(addr);
                                }
                            }
                            for s in &sym.sockets {
                                for &t in &targets {
                                    let _ = s.send_to(&probe, t);
                                }
                            }
                        } else {
                            for s in &sym.sockets {
                                let _ = s.send_to(&probe, primary_target);
                                let _ = s.send_to(&probe, primary_target);
                            }
                        }
                    }
                    PunchStrategy::BothEasySym => {
                        // Round 0 打向 40 socket 阵列精确中点（+20*stride）；
                        // Round 1 当 stride=±1 时前移一整块 40 端口窗口避免与 Round 0 重叠，否则保留 EasyTier DST_PORT_OFFSET=20 兜底；
                        // Round 2–3（仅当干净预测未命中，多为 JitterLinear/重度 churn）按 tick 在前向窗口双端口轮转扇出，不增加 PPS。
                        let base = if self.remote_nat.base_port > 0 {
                            self.remote_nat.base_port
                        } else {
                            primary_target.port()
                        };
                        let ip_count = sym.spray_target_ips.len().max(1);
                        let target_ip = sym.spray_target_ips[(sym.both_easy_fanout_tick as usize) % ip_count];
                        let (port_a, port_b) = match sym.round {
                            0 => {
                                let p = predict_port(
                                    base,
                                    self.remote_nat.stride,
                                    i32::from(EASY_SYM_WINDOW_OFFSET),
                                );
                                (p, p)
                            }
                            1 => {
                                let p = if self.remote_nat.stride.abs() == 1 {
                                    predict_port(
                                        base,
                                        self.remote_nat.stride,
                                        i32::from(EASY_SYM_WINDOW_OFFSET)
                                            + (BOTH_EASY_SYM_SOCKETS as i32),
                                    )
                                } else {
                                    apply_easytier_port_offset(base, self.remote_nat.stride >= 0)
                                };
                                (p, p)
                            }
                            _ => {
                                // 追赶扫描：本端每 tick 开 40 个新端口（前进 40*stride），目标端口前移 80*stride（净追赶 40*stride == 窗口宽），
                                // 对任意固定步长（±1/±2/±3...）无盲区覆盖 churn∈[1..1259]，单目标双发保持抗丢包与低 conntrack 占用。
                                let t = sym.both_easy_fanout_tick as i32;
                                sym.both_easy_fanout_tick = sym.both_easy_fanout_tick.wrapping_add(1);
                                let win = BOTH_EASY_SYM_SOCKETS as i32;
                                let shift = i32::from(EASY_SYM_WINDOW_OFFSET) + (2 + 2 * t) * win;
                                let p = predict_port(base, self.remote_nat.stride, shift);
                                (p, p)
                            }
                        };
                        let addr_a = SocketAddr::new(target_ip, port_a);
                        let addr_b = SocketAddr::new(target_ip, port_b);
                        for s in &sym.sockets {
                            let _ = s.send_to(&probe, addr_a);
                            let _ = s.send_to(&probe, addr_b);
                        }
                    }
                    PunchStrategy::ConeSprayer => {
                        if let Some(ref sock) = main_v4 {
                            // 阶段 1：EasySym 线性预测窗口；阶段 2：PBA256+Mix 不重复随机喷洒
                            // 多 IP CGNAT（Paired-IP/Pool）：每个已观测 srflx IP 各发 1 包（2 IP 时与单 IP 双发同带宽）；
                            // 单 IP 时：线性与 R0–R1 双发抗丢包，R2–R3 降为单发以提升限速 NAT4 下的唯一端口覆盖率。
                            let ip_count = sym.spray_target_ips.len();
                            let dup = if ip_count >= 2 || sym.round >= 2 { 1 } else { 2 };
                            let mut budget = ET_SPRAY_PER_TICK;
                            while budget > 0 && sym.linear_cursor < sym.linear_ports.len() {
                                let port = sym.linear_ports[sym.linear_cursor];
                                sym.linear_cursor += 1;
                                let lin_dup = if ip_count >= 2 { 1 } else { 2 };
                                for &ip in &sym.spray_target_ips {
                                    let dst = SocketAddr::new(ip, port);
                                    for _ in 0..lin_dup {
                                        let _ = sock.send_to(&probe, dst);
                                    }
                                }
                                budget -= 1;
                            }
                            if sym.spray_sent_this_round < sym.spray_budget_this_round {
                                while budget > 0
                                    && sym.spray_sent_this_round < sym.spray_budget_this_round
                                {
                                    let port = sym.permuter.next_port();
                                    for &ip in &sym.spray_target_ips {
                                        let dst = SocketAddr::new(ip, port);
                                        for _ in 0..dup {
                                            let _ = sock.send_to(&probe, dst);
                                        }
                                    }
                                    sym.spray_sent_this_round += 1;
                                    budget -= 1;
                                }
                            }
                        }
                    }
                    PunchStrategy::ConeToCone | PunchStrategy::Conservative => {}
                }
            }
        }

        if finished_now {
            self.et_sym_finished = true;
            self.release_et_sym(sym_budget, false);
        }
    }

    fn poll_tcp(&mut self, now: Instant, sym_budget: &mut usize) {
        // 刷出当前选中 TCP 连接的待发队列
        if let Some(ref writer) = self.tcp_selected {
            if !writer.flush() {
                self.tcp_selected = None;
                self.selected_via_tcp = false;
                if let Ok(mut guard) = self.shared.selected.lock() {
                    if matches!(guard.as_ref().map(|p| &p.transport), Some(SelectedTransport::Tcp(_, _))) {
                        *guard = None;
                    }
                }
                self.selected_remote = None;
                self.set_state(JUICE_STATE_FAILED);
                return;
            }
        }

        // 若已晋升到更高优先级的 UDP 路径，不再接受新 TCP 连接
        let udp_won = self.selected_remote.is_some() && !self.selected_via_tcp;
        if udp_won {
            self.tcp_pending.clear();
            self.tcp_conns.clear();
            return;
        }

        // 1. 接受入站 TCP 连接（Active-Passive / UPnP 映射直达）
        if self.tcp_conns.len() < TCP_MAX_CONNS_PER_AGENT {
            if let Some(ref listener) = self.tcp_listener {
                while self.tcp_conns.len() < TCP_MAX_CONNS_PER_AGENT {
                    match listener.accept() {
                        Ok((stream, raw_from)) => {
                            let from = normalize_addr(raw_from);
                            if let Ok(conn) = TcpFramedConn::from_stream(stream, from) {
                                self.tcp_conns.push(conn);
                            }
                        }
                        Err(e) if is_benign_udp_error(&e) => break,
                        Err(_) => break,
                    }
                }
            }
        }

        // 2. 轮询所有进行中的非阻塞 TCP 外拨（含 Simultaneous Open）
        let pending = std::mem::take(&mut self.tcp_pending);
        for dial in pending {
            match dial.poll() {
                Ok(Ok(stream)) => {
                    if self.tcp_conns.len() < TCP_MAX_CONNS_PER_AGENT {
                        if let Ok(remote) = stream.peer_addr().map(normalize_addr) {
                            if let Ok(conn) = TcpFramedConn::from_stream(stream, remote) {
                                self.tcp_conns.push(conn);
                            }
                        }
                    }
                }
                Ok(Err(still_pending)) => self.tcp_pending.push(still_pending),
                Err(_) => {}
            }
        }

        // 3. 在每条 TCP 连接上发送/验证 ETPH HMAC 鉴权帧并读取业务帧
        let auth_frame = self.et_key.as_ref().map(|key| {
            encode_etph(
                &EtphPacket {
                    kind: ETPH_KIND_PROBE,
                    flags: (if self.controlling { ETPH_FLAG_CONTROLLING } else { 0 })
                        | ETPH_FLAG_USE_CANDIDATE,
                    tid: self.et_tid,
                    observed_addr: None,
                    sender_nat: self.local_nat.class,
                },
                key,
            )
        });

        let mut promoted: Option<(Arc<TcpSharedWriter>, SocketAddr)> = None;
        let mut incoming_data: Vec<Vec<u8>> = Vec::new();
        let mut keep_conns = Vec::with_capacity(self.tcp_conns.len());
        let mut frames = Vec::new();

        for mut conn in std::mem::take(&mut self.tcp_conns) {
            if !conn.auth_sent {
                if let Some(ref frame) = auth_frame {
                    if conn.writer.send_frame(frame) {
                        conn.auth_sent = true;
                    }
                }
            }
            frames.clear();
            if conn.read_frames(&mut frames).is_err() {
                if self.selected_via_tcp
                    && self
                        .tcp_selected
                        .as_ref()
                        .is_some_and(|sel| Arc::ptr_eq(sel, &conn.writer))
                {
                    self.tcp_selected = None;
                    self.selected_via_tcp = false;
                    self.selected_remote = None;
                    if let Ok(mut guard) = self.shared.selected.lock() {
                        *guard = None;
                    }
                    self.set_state(JUICE_STATE_FAILED);
                }
                continue;
            }
            let _ = conn.writer.flush();

            for frame in frames.drain(..) {
                if self.opts.enable_easytier && looks_like_etph(&frame) {
                    if let Some(ref key) = self.et_key {
                        if let Some(pkt) = decode_etph(&frame, key) {
                            match pkt.kind {
                                ETPH_KIND_KEEPALIVE => {
                                    if conn.authed {
                                        self.last_rx_valid = Some(now);
                                    }
                                }
                                ETPH_KIND_PROBE | ETPH_KIND_PROBE_ACK => {
                                    conn.authed = true;
                                    self.last_rx_valid = Some(now);
                                    if promoted.is_none() && self.selected_remote.is_none() {
                                        promoted = Some((Arc::clone(&conn.writer), conn.remote));
                                    }
                                }
                                _ => {}
                            }
                            continue;
                        }
                    }
                }
                if conn.authed && !frame.is_empty() && frame.len() <= MAX_PACKET_LEN {
                    self.last_rx_valid = Some(now);
                    incoming_data.push(frame);
                }
            }
            keep_conns.push(conn);
        }
        self.tcp_conns = keep_conns;

        if let Some((writer, remote)) = promoted {
            self.promote_tcp_path(writer, remote, now, sym_budget);
        }
        for payload in incoming_data {
            self.shared.inbox.push(P2pEvent::Data(payload));
        }
    }

    fn drive_tcp_fallback(&mut self, now: Instant) {
        if self.selected_remote.is_some() || self.tcp_dial_rounds >= TCP_MAX_DIAL_ROUNDS {
            return;
        }
        if now < self.tcp_next_dial {
            return;
        }
        let Some(started) = self.connect_started else {
            return;
        };
        if now.duration_since(started) < Duration::from_millis(self.opts.tcp_grace_ms) {
            return;
        }
        let Some(local_tcp) = self.tcp_local_addr else {
            return;
        };
        if self.et_key.is_none() {
            return;
        }
        let Some(ref remote) = self.remote_desc else {
            return;
        };
        if !remote.supports_tcp || remote.tcp_candidates.is_empty() {
            return;
        }
        if self.tcp_conns.iter().any(|c| c.authed) {
            return;
        }

        self.tcp_dial_rounds += 1;
        self.tcp_next_dial = now + Duration::from_millis(TCP_DIAL_INTERVAL_MS);

        for &(_, target) in remote.tcp_candidates.iter().take(3) {
            if !same_family(local_tcp, target) {
                continue;
            }
            if self.tcp_pending.len() >= TCP_MAX_CONNS_PER_AGENT {
                break;
            }
            if self.tcp_pending.iter().any(|d| d.remote == target)
                || self.tcp_conns.iter().any(|c| c.remote == target)
            {
                continue;
            }
            if let Ok(dial) = tcp_punch::dial_reusable_nonblocking(local_tcp, target) {
                self.tcp_pending.push(dial);
            }
        }
    }

    fn drive_lifecycle(&mut self, now: Instant, sym_budget: &mut usize) {
        match self.state {
            JUICE_STATE_CONNECTING => {
                let has_sym = self.et_sym.is_some()
                    || matches!(
                        select_strategy(self.local_nat.class, self.remote_nat.class),
                        PunchStrategy::SymSender
                            | PunchStrategy::ConeSprayer
                            | PunchStrategy::BothEasySym
                    );
                let timeout = if has_sym && self.can_send_et() {
                    CONNECT_TIMEOUT_SYM_MS
                } else {
                    CONNECT_TIMEOUT_NORMAL_MS
                };
                if let Some(started) = self.connect_started {
                    if now.duration_since(started) >= Duration::from_millis(timeout) {
                        self.release_et_sym(sym_budget, false);
                        self.tcp_pending.clear();
                        self.tcp_conns.clear();
                        self.set_state(JUICE_STATE_FAILED);
                    }
                }
            }
            JUICE_STATE_CONNECTED | JUICE_STATE_COMPLETED => {
                if self.state == JUICE_STATE_CONNECTED {
                    if let Some(conn) = self.connected_at {
                        if now.duration_since(conn) >= Duration::from_millis(NOMINATION_SETTLE_MS) {
                            self.set_state(JUICE_STATE_COMPLETED);
                        }
                    }
                }
                if now >= self.next_keepalive {
                    self.send_keepalive();
                    self.next_keepalive = now + Duration::from_millis(KEEPALIVE_INTERVAL_MS);
                }
                if let Some(last) = self.last_rx_valid {
                    if now.duration_since(last) >= Duration::from_millis(CONSENT_TIMEOUT_MS) {
                        if let Ok(mut guard) = self.shared.selected.lock() {
                            *guard = None;
                        }
                        self.selected_remote = None;
                        self.selected_via_tcp = false;
                        self.tcp_selected = None;
                        self.tcp_pending.clear();
                        self.tcp_conns.clear();
                        self.release_et_sym(sym_budget, false);
                        self.set_state(JUICE_STATE_FAILED);
                    }
                }
            }
            _ => {}
        }
    }

    fn send_keepalive(&self) {
        if self.selected_via_tcp {
            if let (Some(ref writer), Some(ref key)) = (&self.tcp_selected, &self.et_key) {
                let ka = encode_etph(
                    &EtphPacket {
                        kind: ETPH_KIND_KEEPALIVE,
                        flags: 0,
                        tid: self.et_tid,
                        observed_addr: None,
                        sender_nat: self.local_nat.class,
                    },
                    key,
                );
                let _ = writer.send_frame(&ka);
            }
            return;
        }
        let Some(remote) = self.selected_remote else {
            return;
        };
        let sock = self
            .selected_sym_socket
            .as_ref()
            .or_else(|| self.selected_local_idx.and_then(|i| self.sockets.get(i)));
        let Some(sock) = sock else {
            return;
        };

        if self.selected_via_et {
            if let Some(ref key) = self.et_key {
                let ka = encode_etph(
                    &EtphPacket {
                        kind: ETPH_KIND_KEEPALIVE,
                        flags: 0,
                        tid: self.et_tid,
                        observed_addr: None,
                        sender_nat: self.local_nat.class,
                    },
                    key,
                );
                let _ = sock.send_to(&ka, remote);
                return;
            }
        }
        let ind = stun::encode_binding_indication(random_bytes::<12>());
        let _ = sock.send_to(&ind, remote);
    }

    fn needs_fast_poll(&self) -> bool {
        self.et_base_refresh_sock.is_some()
            || !self.tcp_pending.is_empty()
            || matches!(
                self.state,
                JUICE_STATE_GATHERING
                    | JUICE_STATE_CONNECTING
                    | JUICE_STATE_CONNECTED
                    | JUICE_STATE_COMPLETED
            )
    }
}

fn run_engine(rx: Receiver<EngineCommand>) {
    let mut agents: HashMap<u64, AgentState> = HashMap::new();
    let mut sym_budget: usize = 0;
    let mut recv_buf = vec![0u8; MAX_PACKET_LEN + 64];
    let (port_map_tx, port_map_rx) = mpsc::channel::<PortMapResult>();

    loop {
        let wait = if agents.is_empty() {
            None
        } else if agents
            .values()
            .any(|a| a.et_sym.is_some() || a.et_base_refresh_sock.is_some() || !a.tcp_pending.is_empty())
        {
            Some(Duration::from_millis(2))
        } else if agents.values().any(AgentState::needs_fast_poll) {
            Some(Duration::from_millis(4))
        } else {
            Some(Duration::from_millis(20))
        };

        let first_cmd = match wait {
            None => match rx.recv() {
                Ok(cmd) => Some(cmd),
                Err(_) => return,
            },
            Some(dur) => match rx.recv_timeout(dur) {
                Ok(cmd) => Some(cmd),
                Err(RecvTimeoutError::Timeout) => None,
                Err(RecvTimeoutError::Disconnected) => return,
            },
        };

        let now = Instant::now();
        if let Some(cmd) = first_cmd {
            handle_cmd(cmd, &mut agents, &mut sym_budget, &port_map_tx, now);
        }
        while let Ok(cmd) = rx.try_recv() {
            handle_cmd(cmd, &mut agents, &mut sym_budget, &port_map_tx, now);
        }
        while let Ok(res) = port_map_rx.try_recv() {
            if let Some(agent) = agents.get_mut(&res.agent_id) {
                agent.apply_port_map_result(res, now);
            } else {
                port_mapping::unmap_lease(res.lease);
            }
        }

        let tick_now = Instant::now();
        for agent in agents.values_mut() {
            agent.tick(tick_now, &mut sym_budget, &mut recv_buf);
        }
    }
}

fn handle_cmd(
    cmd: EngineCommand,
    agents: &mut HashMap<u64, AgentState>,
    sym_budget: &mut usize,
    port_map_tx: &Sender<PortMapResult>,
    now: Instant,
) {
    match cmd {
        EngineCommand::Create {
            id,
            opts,
            local_desc,
            shared,
        } => {
            agents.insert(id, AgentState::new(id, opts, local_desc, shared));
        }
        EngineCommand::Destroy { id, ack } => {
            if let Some(mut agent) = agents.remove(&id) {
                agent.shared.destroyed.store(true, Ordering::Release);
                if let Ok(mut guard) = agent.shared.selected.lock() {
                    *guard = None;
                }
                agent.release_et_sym(sym_budget, false);
                agent.tcp_pending.clear();
                agent.tcp_conns.clear();
                agent.tcp_listener = None;
                agent.unmap_all_leases();
            }
            let _ = ack.send(());
        }
        EngineCommand::Gather { id } => {
            if let Some(agent) = agents.get_mut(&id) {
                agent.start_gathering(now, port_map_tx);
            }
        }
        EngineCommand::SetRemoteDesc { id, desc, ack } => {
            let ok = agents
                .get_mut(&id)
                .is_some_and(|a| a.apply_remote_desc(desc, now));
            let _ = ack.send(ok);
        }
        EngineCommand::AddRemoteCandidate { id, cand, ack } => {
            let ok = agents
                .get_mut(&id)
                .is_some_and(|a| a.add_remote_candidate(cand, now));
            let _ = ack.send(ok);
        }
        EngineCommand::AddRemoteTcpCandidate {
            id,
            cand_type,
            addr,
            ack,
        } => {
            let ok = agents
                .get_mut(&id)
                .is_some_and(|a| a.add_remote_tcp_candidate(cand_type, addr, now));
            let _ = ack.send(ok);
        }
        EngineCommand::SetRemoteGatheringDone { id } => {
            if let Some(agent) = agents.get_mut(&id) {
                agent.remote_gathering_done = true;
            }
        }
    }
}

pub fn parse_remote_description(sdp: &str) -> Option<IceDescription> {
    parse_sdp(sdp).ok()
}

pub fn parse_remote_candidate(line: &str) -> Option<Candidate> {
    parse_candidate_sdp(line)
}

#[allow(dead_code)]
pub fn _keep_constants_used() -> usize {
    MAX_CANDIDATES_PER_SIDE
}
