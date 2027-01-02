//! 轻量纯 `std` 端口映射模块（UPnP IGD + RFC 6886 NAT-PMP），零外部依赖。
//!
//! - 借鉴 EasyTier `hole_punch/port_mapping.rs` 的双后端回落策略：优先尝试 UPnP IGD，失败后自动回退 NAT-PMP；
//! - 所有 SSDP / HTTP / SOAP / NAT-PMP 阻塞 I/O 均运行在单一惰性后台守护线程 `mmd-p2p-portmap` 中，
//!   绝不阻塞共享 UDP 轮询线程 `mmd-p2p-poll`，空闲时 0% CPU；
//! - 网关能力带正/负缓存（发现的 IGD 控制点缓存，无响应网关 5 分钟内不重复广播）；
//! - 映射句柄通过 `unmap_lease` 在 Agent 销毁时异步向路由器发 `DeletePortMapping` / `lifetime=0`。

use std::io::{Read, Write};
use std::net::{IpAddr, Ipv4Addr, SocketAddr, SocketAddrV4, TcpStream, UdpSocket};
use std::sync::mpsc::{self, Receiver, Sender};
use std::sync::OnceLock;
use std::thread;
use std::time::{Duration, Instant};

use super::addr::{is_cgnat_v4, is_private_or_local_ip};

const SSDP_MULTICAST: SocketAddrV4 = SocketAddrV4::new(Ipv4Addr::new(239, 255, 255, 250), 1900);
const NAT_PMP_PORT: u16 = 5351;
const DEFAULT_LEASE_SECS: u32 = 300;
const SSDP_TIMEOUT: Duration = Duration::from_millis(700);
const HTTP_TIMEOUT: Duration = Duration::from_millis(900);
const NAT_PMP_TIMEOUT: Duration = Duration::from_millis(500);
const NEGATIVE_CACHE_TTL: Duration = Duration::from_secs(300);
const POSITIVE_CACHE_TTL: Duration = Duration::from_secs(600);
const MAX_HTTP_RESPONSE_BYTES: usize = 64 * 1024;

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum MapProto {
    Udp,
    Tcp,
}

impl MapProto {
    fn upnp_name(self) -> &'static str {
        match self {
            MapProto::Udp => "UDP",
            MapProto::Tcp => "TCP",
        }
    }

    fn nat_pmp_opcode(self) -> u8 {
        match self {
            MapProto::Udp => 1,
            MapProto::Tcp => 2,
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum PortMapBackend {
    Igd,
    NatPmp,
}

#[derive(Debug, Clone)]
pub struct IgdService {
    pub control_url: String,
    pub host_header: String,
    pub addr: SocketAddr,
    pub path: String,
    pub service_type: String,
}

#[derive(Debug, Clone)]
pub enum PortMapLease {
    Igd {
        service: IgdService,
        proto: MapProto,
        external_port: u16,
    },
    NatPmp {
        gateway: SocketAddr,
        proto: MapProto,
        local_port: u16,
        external_port: u16,
    },
}

#[derive(Debug, Clone)]
pub struct PortMapResult {
    pub agent_id: u64,
    pub proto: MapProto,
    pub external_addr: SocketAddr,
    pub backend: PortMapBackend,
    pub lease: PortMapLease,
    /// 若路由器外网 IP 为公网 IPv4（非私网、非 CGNAT），则映射结果可直接视为 Cone/直达候选。
    pub public_reachable: bool,
}

enum WorkerMsg {
    Map {
        agent_id: u64,
        local_ip: Ipv4Addr,
        local_port: u16,
        proto: MapProto,
        reply: Sender<PortMapResult>,
    },
    Unmap {
        lease: PortMapLease,
    },
}

struct GatewayCache {
    igd: Option<(IgdService, Instant)>,
    nat_pmp_gw: Option<(SocketAddr, Instant)>,
    negative_until: Option<Instant>,
}

impl GatewayCache {
    fn new() -> Self {
        Self {
            igd: None,
            nat_pmp_gw: None,
            negative_until: None,
        }
    }

    fn is_negatively_cached(&self, now: Instant) -> bool {
        self.negative_until.is_some_and(|until| now < until)
    }
}

static PORTMAP_TX: OnceLock<Sender<WorkerMsg>> = OnceLock::new();

fn worker_tx() -> &'static Sender<WorkerMsg> {
    PORTMAP_TX.get_or_init(|| {
        let (tx, rx) = mpsc::channel();
        let _ = thread::Builder::new()
            .name("mmd-p2p-portmap".to_owned())
            .spawn(move || run_worker(rx));
        tx
    })
}

/// 判断本机 IPv4 是否适合发起路由器端口映射（对齐 EasyTier `should_map_udp_listener`）。
pub fn should_map_ipv4(ip: Ipv4Addr) -> bool {
    if ip.is_loopback() || ip.is_broadcast() || ip.is_multicast() || ip.is_unspecified() {
        return false;
    }
    ip.is_private() || ip.is_link_local()
}

/// 异步请求端口映射（立即返回，不阻塞调用线程；失败时静默忽略）。
pub fn request_port_map(
    agent_id: u64,
    local_ip: Ipv4Addr,
    local_port: u16,
    proto: MapProto,
    reply: Sender<PortMapResult>,
) {
    if local_port == 0 || !should_map_ipv4(local_ip) {
        return;
    }
    let _ = worker_tx().send(WorkerMsg::Map {
        agent_id,
        local_ip,
        local_port,
        proto,
        reply,
    });
}

/// 异步卸载已建立的端口映射租约。
pub fn unmap_lease(lease: PortMapLease) {
    if let Some(tx) = PORTMAP_TX.get() {
        let _ = tx.send(WorkerMsg::Unmap { lease });
    }
}

fn run_worker(rx: Receiver<WorkerMsg>) {
    let mut cache = GatewayCache::new();
    while let Ok(msg) = rx.recv() {
        match msg {
            WorkerMsg::Map {
                agent_id,
                local_ip,
                local_port,
                proto,
                reply,
            } => {
                if let Some(res) = map_with_cache(&mut cache, agent_id, local_ip, local_port, proto)
                {
                    let _ = reply.send(res);
                }
            }
            WorkerMsg::Unmap { lease } => {
                let _ = remove_lease(&lease);
            }
        }
    }
}

fn map_with_cache(
    cache: &mut GatewayCache,
    agent_id: u64,
    local_ip: Ipv4Addr,
    local_port: u16,
    proto: MapProto,
) -> Option<PortMapResult> {
    let now = Instant::now();
    if cache.is_negatively_cached(now) {
        return None;
    }

    // 1. 尝试缓存中的 IGD 服务
    if let Some((ref svc, expires)) = cache.igd.clone() {
        if now < expires {
            if let Ok(res) = igd_establish_mapping(svc, agent_id, local_ip, local_port, proto) {
                return Some(res);
            }
            cache.igd = None;
        } else {
            cache.igd = None;
        }
    }

    // 2. 尝试缓存中的 NAT-PMP 网关
    if let Some((gw, expires)) = cache.nat_pmp_gw {
        if now < expires {
            if let Ok(res) = nat_pmp_establish_mapping(gw, agent_id, local_port, proto) {
                return Some(res);
            }
            cache.nat_pmp_gw = None;
        } else {
            cache.nat_pmp_gw = None;
        }
    }

    // 3. 重新执行 IGD SSDP 发现 -> 建立映射
    if let Ok(svc) = igd_discover(SocketAddr::V4(SSDP_MULTICAST), SSDP_TIMEOUT) {
        if let Ok(res) = igd_establish_mapping(&svc, agent_id, local_ip, local_port, proto) {
            cache.igd = Some((svc, Instant::now() + POSITIVE_CACHE_TTL));
            cache.negative_until = None;
            return Some(res);
        }
    }

    // 4. IGD 不可用则回退 NAT-PMP（优先读取默认网关）
    if let Some(gw_ip) = detect_default_gateway_v4(local_ip) {
        let gw_addr = SocketAddr::new(IpAddr::V4(gw_ip), NAT_PMP_PORT);
        if let Ok(res) = nat_pmp_establish_mapping(gw_addr, agent_id, local_port, proto) {
            cache.nat_pmp_gw = Some((gw_addr, Instant::now() + POSITIVE_CACHE_TTL));
            cache.negative_until = None;
            return Some(res);
        }
    }

    cache.negative_until = Some(Instant::now() + NEGATIVE_CACHE_TTL);
    None
}

/// 探测本机默认 IPv4 网关：Linux 读取 `/proc/net/route`，其他平台或读取失败时按局域网 `.1` 猜测。
pub fn detect_default_gateway_v4(local_ip: Ipv4Addr) -> Option<Ipv4Addr> {
    #[cfg(target_os = "linux")]
    {
        if let Ok(content) = std::fs::read_to_string("/proc/net/route") {
            if let Some(gw) = parse_proc_net_route_gateway(&content) {
                return Some(gw);
            }
        }
    }
    let oct = local_ip.octets();
    if local_ip.is_private() {
        Some(Ipv4Addr::new(oct[0], oct[1], oct[2], 1))
    } else {
        None
    }
}

#[allow(dead_code)]
pub(crate) fn parse_proc_net_route_gateway(content: &str) -> Option<Ipv4Addr> {
    for line in content.lines().skip(1) {
        let cols: Vec<&str> = line.split_whitespace().collect();
        if cols.len() < 4 {
            continue;
        }
        let dest = cols[1];
        let gw_hex = cols[2];
        let flags = u32::from_str_radix(cols[3], 16).unwrap_or(0);
        // 0x0002 = RTF_GATEWAY
        if dest == "00000000" && (flags & 0x2) != 0 {
            if let Ok(raw) = u32::from_str_radix(gw_hex, 16) {
                let ip = Ipv4Addr::from(raw.to_le_bytes());
                if !ip.is_unspecified() && !ip.is_loopback() {
                    return Some(ip);
                }
            }
        }
    }
    None
}

/// 判断公网 IPv4 是否具备直接可达意义（非私网、非回环、非 CGNAT）。
fn is_public_routable_v4(ip: Ipv4Addr) -> bool {
    !is_private_or_local_ip(IpAddr::V4(ip)) && !is_cgnat_v4(ip) && !ip.is_unspecified()
}

// ============================================================================
// RFC 6886 NAT-PMP 客户端（可注入任意网关地址便于回环单元测试）
// ============================================================================

pub fn nat_pmp_establish_mapping(
    gateway: SocketAddr,
    agent_id: u64,
    local_port: u16,
    proto: MapProto,
) -> std::io::Result<PortMapResult> {
    let bind_addr = if gateway.is_ipv4() {
        SocketAddr::new(IpAddr::V4(Ipv4Addr::UNSPECIFIED), 0)
    } else {
        return Err(std::io::Error::new(
            std::io::ErrorKind::InvalidInput,
            "nat-pmp only supports ipv4 gateway",
        ));
    };
    let sock = UdpSocket::bind(bind_addr)?;
    sock.set_read_timeout(Some(NAT_PMP_TIMEOUT))?;
    sock.set_write_timeout(Some(NAT_PMP_TIMEOUT))?;

    // 1. opcode 0：获取网关外网 IPv4
    let ext_req = [0u8, 0u8];
    sock.send_to(&ext_req, gateway)?;
    let mut buf = [0u8; 64];
    let (n, _) = sock.recv_from(&mut buf)?;
    let external_ip = parse_nat_pmp_external_ip(&buf[..n])?;

    // 2. opcode 1 (UDP) / 2 (TCP)：申请端口映射
    let mut map_req = [0u8; 12];
    map_req[0] = 0; // version 0
    map_req[1] = proto.nat_pmp_opcode();
    map_req[4..6].copy_from_slice(&local_port.to_be_bytes());
    map_req[6..8].copy_from_slice(&local_port.to_be_bytes());
    map_req[8..12].copy_from_slice(&DEFAULT_LEASE_SECS.to_be_bytes());
    sock.send_to(&map_req, gateway)?;

    let (n, _) = sock.recv_from(&mut buf)?;
    let external_port = parse_nat_pmp_mapping_resp(&buf[..n], proto)?;

    Ok(PortMapResult {
        agent_id,
        proto,
        external_addr: SocketAddr::new(IpAddr::V4(external_ip), external_port),
        backend: PortMapBackend::NatPmp,
        lease: PortMapLease::NatPmp {
            gateway,
            proto,
            local_port,
            external_port,
        },
        public_reachable: is_public_routable_v4(external_ip),
    })
}

fn nat_pmp_remove_mapping(gateway: SocketAddr, proto: MapProto, local_port: u16) -> std::io::Result<()> {
    let sock = UdpSocket::bind(SocketAddr::new(IpAddr::V4(Ipv4Addr::UNSPECIFIED), 0))?;
    sock.set_write_timeout(Some(NAT_PMP_TIMEOUT))?;
    let mut req = [0u8; 12];
    req[0] = 0;
    req[1] = proto.nat_pmp_opcode();
    req[4..6].copy_from_slice(&local_port.to_be_bytes());
    // suggested external port = 0, lifetime = 0 表示删除映射
    sock.send_to(&req, gateway)?;
    Ok(())
}

fn parse_nat_pmp_external_ip(resp: &[u8]) -> std::io::Result<Ipv4Addr> {
    if resp.len() < 12 || resp[0] != 0 || resp[1] != 128 {
        return Err(std::io::Error::new(
            std::io::ErrorKind::InvalidData,
            "invalid nat-pmp external ip response",
        ));
    }
    let result_code = u16::from_be_bytes([resp[2], resp[3]]);
    if result_code != 0 {
        return Err(std::io::Error::other(format!(
            "nat-pmp external ip error code {result_code}"
        )));
    }
    let ip = Ipv4Addr::new(resp[8], resp[9], resp[10], resp[11]);
    if ip.is_unspecified() {
        return Err(std::io::Error::new(
            std::io::ErrorKind::InvalidData,
            "nat-pmp returned 0.0.0.0",
        ));
    }
    Ok(ip)
}

fn parse_nat_pmp_mapping_resp(resp: &[u8], proto: MapProto) -> std::io::Result<u16> {
    if resp.len() < 16 || resp[0] != 0 || resp[1] != 128 + proto.nat_pmp_opcode() {
        return Err(std::io::Error::new(
            std::io::ErrorKind::InvalidData,
            "invalid nat-pmp mapping response",
        ));
    }
    let result_code = u16::from_be_bytes([resp[2], resp[3]]);
    if result_code != 0 {
        return Err(std::io::Error::other(format!(
            "nat-pmp mapping error code {result_code}"
        )));
    }
    let ext_port = u16::from_be_bytes([resp[10], resp[11]]);
    if ext_port == 0 {
        return Err(std::io::Error::new(
            std::io::ErrorKind::InvalidData,
            "nat-pmp returned port 0",
        ));
    }
    Ok(ext_port)
}

// ============================================================================
// UPnP IGD 客户端（SSDP M-SEARCH + HTTP XML 描述解析 + SOAP 控制）
// ============================================================================

const IGD_SEARCH_TARGETS: &[&str] = &[
    "urn:schemas-upnp-org:service:WANIPConnection:1",
    "urn:schemas-upnp-org:service:WANIPConnection:2",
    "urn:schemas-upnp-org:service:WANPPPConnection:1",
];

pub fn igd_discover(ssdp_addr: SocketAddr, timeout: Duration) -> std::io::Result<IgdService> {
    let sock = UdpSocket::bind(SocketAddr::new(IpAddr::V4(Ipv4Addr::UNSPECIFIED), 0))?;
    sock.set_read_timeout(Some(Duration::from_millis(200)))?;
    sock.set_write_timeout(Some(timeout))?;

    for st in IGD_SEARCH_TARGETS {
        let req = format!(
            "M-SEARCH * HTTP/1.1\r\nHOST: {ssdp_addr}\r\nMAN: \"ssdp:discover\"\r\nMX: 1\r\nST: {st}\r\n\r\n"
        );
        let _ = sock.send_to(req.as_bytes(), ssdp_addr);
    }

    let deadline = Instant::now() + timeout;
    let mut buf = [0u8; 2048];
    let mut seen_locations = Vec::new();
    while Instant::now() < deadline {
        match sock.recv_from(&mut buf) {
            Ok((n, _)) => {
                if let Ok(text) = std::str::from_utf8(&buf[..n]) {
                    if let Some(loc) = parse_http_header_ci(text, "LOCATION") {
                        if !seen_locations.contains(&loc) {
                            seen_locations.push(loc.clone());
                            if let Ok(svc) = fetch_igd_service(&loc) {
                                return Ok(svc);
                            }
                        }
                    }
                }
            }
            Err(e)
                if e.kind() == std::io::ErrorKind::WouldBlock
                    || e.kind() == std::io::ErrorKind::TimedOut =>
            {
                continue;
            }
            Err(e) => return Err(e),
        }
    }
    Err(std::io::Error::new(
        std::io::ErrorKind::TimedOut,
        "no igd gateway responded to ssdp",
    ))
}

fn fetch_igd_service(location: &str) -> std::io::Result<IgdService> {
    let (addr, host_header, path) = parse_http_url(location)?;
    let xml = http_request(
        addr,
        &format!("GET {path} HTTP/1.1\r\nHost: {host_header}\r\nConnection: close\r\n\r\n"),
    )?;
    let (service_type, raw_control_url) = parse_igd_xml(&xml)?;
    let control_url = resolve_control_url(location, &raw_control_url)?;
    let (ctrl_addr, ctrl_host_header, ctrl_path) = parse_http_url(&control_url)?;
    Ok(IgdService {
        control_url,
        host_header: ctrl_host_header,
        addr: ctrl_addr,
        path: ctrl_path,
        service_type,
    })
}

pub fn igd_establish_mapping(
    svc: &IgdService,
    agent_id: u64,
    local_ip: Ipv4Addr,
    local_port: u16,
    proto: MapProto,
) -> std::io::Result<PortMapResult> {
    // 1. GetExternalIPAddress
    let get_ip_body = format!(
        "<?xml version=\"1.0\"?><s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\" \
s:encodingStyle=\"http://schemas.xmlsoap.org/soap/encoding/\"><s:Body>\
<u:GetExternalIPAddress xmlns:u=\"{}\"></u:GetExternalIPAddress>\
</s:Body></s:Envelope>",
        svc.service_type
    );
    let get_ip_resp = soap_call(svc, "GetExternalIPAddress", &get_ip_body)?;
    let ip_str = extract_xml_tag_value(&get_ip_resp, "NewExternalIPAddress").ok_or_else(|| {
        std::io::Error::new(
            std::io::ErrorKind::InvalidData,
            "missing NewExternalIPAddress",
        )
    })?;
    let external_ip: Ipv4Addr = ip_str.trim().parse().map_err(|_| {
        std::io::Error::new(std::io::ErrorKind::InvalidData, "invalid external ipv4")
    })?;
    if external_ip.is_unspecified() {
        return Err(std::io::Error::new(
            std::io::ErrorKind::InvalidData,
            "igd returned 0.0.0.0",
        ));
    }

    // 2. AddPortMapping
    let add_body = format!(
        "<?xml version=\"1.0\"?><s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\" \
s:encodingStyle=\"http://schemas.xmlsoap.org/soap/encoding/\"><s:Body>\
<u:AddPortMapping xmlns:u=\"{}\">\
<NewRemoteHost></NewRemoteHost>\
<NewExternalPort>{local_port}</NewExternalPort>\
<NewProtocol>{}</NewProtocol>\
<NewInternalPort>{local_port}</NewInternalPort>\
<NewInternalClient>{local_ip}</NewInternalClient>\
<NewEnabled>1</NewEnabled>\
<NewPortMappingDescription>MCMMD_GO_P2P</NewPortMappingDescription>\
<NewLeaseDuration>{DEFAULT_LEASE_SECS}</NewLeaseDuration>\
</u:AddPortMapping></s:Body></s:Envelope>",
        svc.service_type,
        proto.upnp_name()
    );
    let add_resp = soap_call(svc, "AddPortMapping", &add_body)?;
    if add_resp.contains("UPnPError") || add_resp.contains("<errorCode>") {
        return Err(std::io::Error::other("igd AddPortMapping rejected"));
    }

    Ok(PortMapResult {
        agent_id,
        proto,
        external_addr: SocketAddr::new(IpAddr::V4(external_ip), local_port),
        backend: PortMapBackend::Igd,
        lease: PortMapLease::Igd {
            service: svc.clone(),
            proto,
            external_port: local_port,
        },
        public_reachable: is_public_routable_v4(external_ip),
    })
}

fn igd_delete_mapping(svc: &IgdService, proto: MapProto, external_port: u16) -> std::io::Result<()> {
    let body = format!(
        "<?xml version=\"1.0\"?><s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\" \
s:encodingStyle=\"http://schemas.xmlsoap.org/soap/encoding/\"><s:Body>\
<u:DeletePortMapping xmlns:u=\"{}\">\
<NewRemoteHost></NewRemoteHost>\
<NewExternalPort>{external_port}</NewExternalPort>\
<NewProtocol>{}</NewProtocol>\
</u:DeletePortMapping></s:Body></s:Envelope>",
        svc.service_type,
        proto.upnp_name()
    );
    let _ = soap_call(svc, "DeletePortMapping", &body)?;
    Ok(())
}

fn remove_lease(lease: &PortMapLease) -> std::io::Result<()> {
    match lease {
        PortMapLease::Igd {
            service,
            proto,
            external_port,
        } => igd_delete_mapping(service, *proto, *external_port),
        PortMapLease::NatPmp {
            gateway,
            proto,
            local_port,
            ..
        } => nat_pmp_remove_mapping(*gateway, *proto, *local_port),
    }
}

fn soap_call(svc: &IgdService, action: &str, body: &str) -> std::io::Result<String> {
    let req = format!(
        "POST {} HTTP/1.1\r\nHost: {}\r\nContent-Type: text/xml; charset=\"utf-8\"\r\nSOAPAction: \"{}#{}\"\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{}",
        svc.path,
        svc.host_header,
        svc.service_type,
        action,
        body.len(),
        body
    );
    let resp = http_request(svc.addr, &req)?;
    let status_line = resp.lines().next().unwrap_or("");
    if !status_line.contains(" 200") && !status_line.starts_with("HTTP/1.0 200") {
        return Err(std::io::Error::other(format!("soap http status: {status_line}")));
    }
    Ok(resp)
}

fn http_request(addr: SocketAddr, request: &str) -> std::io::Result<String> {
    let mut stream = TcpStream::connect_timeout(&addr, HTTP_TIMEOUT)?;
    stream.set_read_timeout(Some(HTTP_TIMEOUT))?;
    stream.set_write_timeout(Some(HTTP_TIMEOUT))?;
    stream.write_all(request.as_bytes())?;

    let mut out = Vec::with_capacity(2048);
    let mut chunk = [0u8; 2048];
    loop {
        match stream.read(&mut chunk) {
            Ok(0) => break,
            Ok(n) => {
                if out.len() + n > MAX_HTTP_RESPONSE_BYTES {
                    return Err(std::io::Error::new(
                        std::io::ErrorKind::InvalidData,
                        "http response too large",
                    ));
                }
                out.extend_from_slice(&chunk[..n]);
            }
            Err(e) if e.kind() == std::io::ErrorKind::Interrupted => continue,
            Err(e) => {
                if !out.is_empty() {
                    break;
                }
                return Err(e);
            }
        }
    }
    String::from_utf8(out).map_err(|_| {
        std::io::Error::new(std::io::ErrorKind::InvalidData, "http response not utf-8")
    })
}

fn parse_http_header_ci(text: &str, name: &str) -> Option<String> {
    let target = format!("{}:", name.to_ascii_lowercase());
    for line in text.lines() {
        let trimmed = line.trim();
        if trimmed.len() > target.len()
            && trimmed[..target.len()].eq_ignore_ascii_case(&target)
        {
            return Some(trimmed[target.len()..].trim().to_owned());
        }
    }
    None
}

fn parse_http_url(url: &str) -> std::io::Result<(SocketAddr, String, String)> {
    let rest = url
        .trim()
        .strip_prefix("http://")
        .or_else(|| url.trim().strip_prefix("HTTP://"))
        .ok_or_else(|| std::io::Error::new(std::io::ErrorKind::InvalidInput, "not http url"))?;
    let (authority, path) = match rest.find('/') {
        Some(idx) => (&rest[..idx], &rest[idx..]),
        None => (rest, "/"),
    };
    let (host, port) = if let Some((h, p)) = authority.rsplit_once(':') {
        let port: u16 = p.parse().map_err(|_| {
            std::io::Error::new(std::io::ErrorKind::InvalidInput, "invalid url port")
        })?;
        (h.trim_matches(['[', ']']), port)
    } else {
        (authority.trim_matches(['[', ']']), 80u16)
    };
    let ip: Ipv4Addr = host.parse().map_err(|_| {
        std::io::Error::new(std::io::ErrorKind::InvalidInput, "igd url must use ipv4")
    })?;
    Ok((
        SocketAddr::new(IpAddr::V4(ip), port),
        authority.to_owned(),
        path.to_owned(),
    ))
}

fn resolve_control_url(base_location: &str, control_url: &str) -> std::io::Result<String> {
    let trimmed = control_url.trim();
    if trimmed.starts_with("http://") || trimmed.starts_with("HTTP://") {
        return Ok(trimmed.to_owned());
    }
    let rest = base_location
        .trim()
        .strip_prefix("http://")
        .or_else(|| base_location.trim().strip_prefix("HTTP://"))
        .ok_or_else(|| std::io::Error::new(std::io::ErrorKind::InvalidInput, "bad base url"))?;
    let origin = match rest.find('/') {
        Some(idx) => &rest[..idx],
        None => rest,
    };
    if trimmed.starts_with('/') {
        Ok(format!("http://{origin}{trimmed}"))
    } else {
        Ok(format!("http://{origin}/{trimmed}"))
    }
}

fn parse_igd_xml(xml: &str) -> std::io::Result<(String, String)> {
    let mut cursor = xml;
    while let Some(start) = cursor.find("<service>") {
        let after = &cursor[start + "<service>".len()..];
        let Some(end) = after.find("</service>") else {
            break;
        };
        let block = &after[..end];
        if let (Some(st), Some(ctrl)) = (
            extract_xml_tag_value(block, "serviceType"),
            extract_xml_tag_value(block, "controlURL"),
        ) {
            let st_trim = st.trim();
            if IGD_SEARCH_TARGETS.contains(&st_trim) {
                return Ok((st_trim.to_owned(), ctrl.trim().to_owned()));
            }
        }
        cursor = &after[end + "</service>".len()..];
    }
    Err(std::io::Error::new(
        std::io::ErrorKind::NotFound,
        "no supported wan connection service in igd xml",
    ))
}

fn extract_xml_tag_value(xml: &str, tag: &str) -> Option<String> {
    let open = format!("<{tag}>");
    let open_ns = format!(":{tag}>");
    let close = format!("</{tag}>");
    let close_ns = format!(":{tag}>");

    let start_idx = if let Some(i) = xml.find(&open) {
        i + open.len()
    } else {
        let ns_i = xml.find(&open_ns)?;
        ns_i + open_ns.len()
    };
    let rest = &xml[start_idx..];
    let end_idx = if let Some(i) = rest.find(&close) {
        i
    } else {
        let close_start = rest.find("</")?;
        let candidate = &rest[close_start..];
        if candidate.contains(&close_ns) {
            close_start
        } else {
            return None;
        }
    };
    Some(rest[..end_idx].to_owned())
}

#[cfg(test)]
mod parser_tests {
    use super::*;
    use std::net::TcpListener;

    #[test]
    fn should_map_and_public_routable_v4_edges() {
        assert!(should_map_ipv4(Ipv4Addr::new(192, 168, 1, 10)));
        assert!(should_map_ipv4(Ipv4Addr::new(10, 0, 0, 5)));
        assert!(should_map_ipv4(Ipv4Addr::new(172, 16, 0, 2)));
        assert!(should_map_ipv4(Ipv4Addr::new(169, 254, 1, 2)));
        assert!(!should_map_ipv4(Ipv4Addr::LOCALHOST));
        assert!(!should_map_ipv4(Ipv4Addr::UNSPECIFIED));
        assert!(!should_map_ipv4(Ipv4Addr::BROADCAST));
        assert!(!should_map_ipv4(Ipv4Addr::new(224, 0, 0, 1)));
        assert!(!should_map_ipv4(Ipv4Addr::new(8, 8, 8, 8)));

        assert!(is_public_routable_v4(Ipv4Addr::new(203, 0, 113, 10)));
        assert!(!is_public_routable_v4(Ipv4Addr::new(192, 168, 1, 1)));
        assert!(!is_public_routable_v4(Ipv4Addr::new(100, 64, 0, 2)));
        assert!(!is_public_routable_v4(Ipv4Addr::new(100, 127, 255, 1)));
        assert!(!is_public_routable_v4(Ipv4Addr::LOCALHOST));
        assert!(!is_public_routable_v4(Ipv4Addr::UNSPECIFIED));
    }

    #[test]
    fn proc_net_route_gateway_parsing() {
        let route_table = "\
Iface\tDestination\tGateway\tFlags\tRefCnt\tUse\tMetric\tMask\tMTU\tWindow\tIRTT
eth0\t00000000\t00000000\t0003\t0\t0\t100\t00000000\t0\t0\t0
eth0\t00000000\t0100007F\t0003\t0\t0\t100\t00000000\t0\t0\t0
eth0\t0001A8C0\t0101A8C0\t0003\t0\t0\t100\t00FFFFFF\t0\t0\t0
eth0\t00000000\t0101A8C0\t0001\t0\t0\t100\t00000000\t0\t0\t0
short\tline
eth0\t00000000\t0101A8C0\t0003\t0\t0\t100\t00000000\t0\t0\t0
";
        assert_eq!(
            parse_proc_net_route_gateway(route_table),
            Some(Ipv4Addr::new(192, 168, 1, 1))
        );
        assert_eq!(parse_proc_net_route_gateway("header only\n"), None);
    }

    #[test]
    fn nat_pmp_parsers_and_ipv6_rejection() {
        assert!(parse_nat_pmp_external_ip(&[0u8; 4]).is_err());
        let mut ext = [0u8; 12];
        ext[0] = 0;
        ext[1] = 128;
        ext[8..12].copy_from_slice(&[203, 0, 113, 55]);
        assert_eq!(
            parse_nat_pmp_external_ip(&ext).unwrap(),
            Ipv4Addr::new(203, 0, 113, 55)
        );
        ext[1] = 129;
        assert!(parse_nat_pmp_external_ip(&ext).is_err());
        ext[1] = 128;
        ext[2..4].copy_from_slice(&1u16.to_be_bytes());
        assert!(parse_nat_pmp_external_ip(&ext).is_err());
        ext[2..4].copy_from_slice(&0u16.to_be_bytes());
        ext[8..12].copy_from_slice(&[0, 0, 0, 0]);
        assert!(parse_nat_pmp_external_ip(&ext).is_err());

        assert!(parse_nat_pmp_mapping_resp(&[0u8; 8], MapProto::Udp).is_err());
        let mut mp = [0u8; 16];
        mp[0] = 0;
        mp[1] = 129; // UDP reply
        mp[10..12].copy_from_slice(&45678u16.to_be_bytes());
        assert_eq!(parse_nat_pmp_mapping_resp(&mp, MapProto::Udp).unwrap(), 45678);
        assert!(parse_nat_pmp_mapping_resp(&mp, MapProto::Tcp).is_err());
        mp[10..12].copy_from_slice(&0u16.to_be_bytes());
        assert!(parse_nat_pmp_mapping_resp(&mp, MapProto::Udp).is_err());
        mp[10..12].copy_from_slice(&45678u16.to_be_bytes());
        mp[2..4].copy_from_slice(&3u16.to_be_bytes());
        assert!(parse_nat_pmp_mapping_resp(&mp, MapProto::Udp).is_err());

        let v6_gw: SocketAddr = "[::1]:5351".parse().unwrap();
        assert!(nat_pmp_establish_mapping(v6_gw, 1, 12345, MapProto::Udp).is_err());
    }

    #[test]
    fn http_xml_and_url_helpers() {
        let ssdp = "HTTP/1.1 200 OK\r\nST: upnp:rootdevice\r\nlocation: http://192.168.1.1:5000/root.xml\r\n\r\n";
        assert_eq!(
            parse_http_header_ci(ssdp, "LOCATION").as_deref(),
            Some("http://192.168.1.1:5000/root.xml")
        );
        assert_eq!(parse_http_header_ci(ssdp, "MISSING"), None);

        let (addr, host, path) = parse_http_url("http://192.168.1.1/desc.xml").unwrap();
        assert_eq!(addr, "192.168.1.1:80".parse::<SocketAddr>().unwrap());
        assert_eq!(host, "192.168.1.1");
        assert_eq!(path, "/desc.xml");
        let (addr2, _, path2) = parse_http_url("HTTP://127.0.0.1:49152").unwrap();
        assert_eq!(addr2, "127.0.0.1:49152".parse::<SocketAddr>().unwrap());
        assert_eq!(path2, "/");
        assert!(parse_http_url("https://192.168.1.1/desc.xml").is_err());
        assert!(parse_http_url("http://router.local/desc.xml").is_err());
        assert!(parse_http_url("http://192.168.1.1:notaport/desc.xml").is_err());

        assert_eq!(
            resolve_control_url("http://192.168.1.1:5000/a/b.xml", "http://192.168.1.2:8080/ctl").unwrap(),
            "http://192.168.1.2:8080/ctl"
        );
        assert_eq!(
            resolve_control_url("http://192.168.1.1:5000/a/b.xml", "/ctl/IPConn").unwrap(),
            "http://192.168.1.1:5000/ctl/IPConn"
        );
        assert_eq!(
            resolve_control_url("http://192.168.1.1:5000/a/b.xml", "ctl/IPConn").unwrap(),
            "http://192.168.1.1:5000/ctl/IPConn"
        );
        assert!(resolve_control_url("ftp://192.168.1.1/a", "ctl").is_err());

        let xml_ok = "<root><service><serviceType>urn:schemas-upnp-org:service:Other:1</serviceType><controlURL>/other</controlURL></service>\
<service><serviceType>urn:schemas-upnp-org:service:WANPPPConnection:1</serviceType><controlURL>/ppp</controlURL></service></root>";
        assert_eq!(
            parse_igd_xml(xml_ok).unwrap(),
            ("urn:schemas-upnp-org:service:WANPPPConnection:1".to_owned(), "/ppp".to_owned())
        );
        let xml_bad = "<root><service><serviceType>urn:foo:bar:1</serviceType><controlURL>/x</controlURL></service></root>";
        assert!(parse_igd_xml(xml_bad).is_err());

        assert_eq!(
            extract_xml_tag_value("<u:GetExt><m:NewExternalIPAddress>203.0.113.9</m:NewExternalIPAddress></u:GetExt>", "NewExternalIPAddress").as_deref(),
            Some("203.0.113.9")
        );
        assert_eq!(extract_xml_tag_value("<NewExternalIPAddress>1.2.3.4", "NewExternalIPAddress"), None);
    }

    #[test]
    fn igd_establish_mapping_rejects_upnp_error() {
        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let addr = listener.local_addr().unwrap();
        let handle = thread::spawn(move || {
            for idx in 0..2 {
                let (mut stream, _) = listener.accept().unwrap();
                let mut req = [0u8; 4096];
                let _ = stream.read(&mut req);
                let body = if idx == 0 {
                    "<s:Envelope><s:Body><u:GetExternalIPAddressResponse><NewExternalIPAddress>203.0.113.7</NewExternalIPAddress></u:GetExternalIPAddressResponse></s:Body></s:Envelope>"
                } else {
                    "<s:Envelope><s:Body><s:Fault><detail><UPnPError><errorCode>718</errorCode></UPnPError></detail></s:Fault></s:Body></s:Envelope>"
                };
                let resp = format!("HTTP/1.1 200 OK\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{}", body.len(), body);
                let _ = stream.write_all(resp.as_bytes());
            }
        });
        let svc = IgdService {
            control_url: format!("http://{addr}/ctl"),
            host_header: addr.to_string(),
            addr,
            path: "/ctl".to_owned(),
            service_type: "urn:schemas-upnp-org:service:WANIPConnection:1".to_owned(),
        };
        let err = igd_establish_mapping(&svc, 1, Ipv4Addr::new(192, 168, 1, 20), 40000, MapProto::Udp);
        assert!(err.is_err());
        handle.join().unwrap();
    }
}
