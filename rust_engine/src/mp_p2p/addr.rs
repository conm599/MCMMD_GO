//! 纯标准库跨平台网络地址探测与分类（零 C/libc/unsafe 依赖）。
//!
//! 通过零报文 UDP `connect` 探测路由表出口地址（Windows / Linux / macOS / Android /
//! LoongArch / RISC-V 全平台通用），避免维护平台相关 `getifaddrs` / `GetAdaptersAddresses`。

use std::collections::HashSet;
use std::io;
use std::net::{IpAddr, Ipv4Addr, Ipv6Addr, SocketAddr, ToSocketAddrs, UdpSocket};

const IPV4_ROUTE_PROBES: &[&str] = &[
    "223.5.5.5:80",
    "114.114.114.114:80",
    "1.1.1.1:80",
    "8.8.8.8:80",
    "192.168.0.1:80",
    "192.168.1.1:80",
    "10.0.0.1:80",
    "172.16.0.1:80",
];

const IPV6_ROUTE_PROBES: &[&str] = &[
    "[2400:3200::1]:80",
    "[2001:4860:4860::8888]:80",
    "[2606:4700:4700::1111]:80",
];

/// 判断 IPv4 是否为内网/私有/CGNAT/链路本地地址。
pub fn is_private_or_local_ip(ip: IpAddr) -> bool {
    match ip {
        IpAddr::V4(v4) => {
            v4.is_private()
                || v4.is_loopback()
                || v4.is_link_local()
                || is_cgnat_v4(v4)
                || v4.is_unspecified()
        }
        IpAddr::V6(v6) => {
            v6.is_loopback()
                || v6.is_unspecified()
                || v6.is_unicast_link_local()
                || is_ula_v6(v6)
        }
    }
}

/// 判断是否为 RFC 6598 运营商级 NAT（100.64.0.0/10）。
#[inline]
pub fn is_cgnat_v4(ip: Ipv4Addr) -> bool {
    let o = ip.octets();
    o[0] == 100 && (64..=127).contains(&o[1])
}

/// 判断是否为 IPv6 唯一本地地址（fc00::/7）。
#[inline]
pub fn is_ula_v6(ip: Ipv6Addr) -> bool {
    (ip.segments()[0] & 0xfe00) == 0xfc00
}

/// 判断是否为可公网路由的 IPv6 地址（排除回环、链路本地、ULA、组播、未指定）。
pub fn is_global_ipv6(ip: IpAddr) -> bool {
    match ip {
        IpAddr::V6(v6) => {
            !v6.is_loopback()
                && !v6.is_unspecified()
                && !v6.is_multicast()
                && !v6.is_unicast_link_local()
                && !is_ula_v6(v6)
                && v6.to_ipv4_mapped().is_none()
        }
        IpAddr::V4(_) => false,
    }
}

/// 判断两个地址是否同属一个 IP 地址族（忽略 IPv4-mapped IPv6）。
#[inline]
pub fn same_family(a: SocketAddr, b: SocketAddr) -> bool {
    a.is_ipv4() == b.is_ipv4()
}

/// 标准化 IP（将 `::ffff:a.b.c.d` 解包为 IPv4）。
pub fn normalize_addr(addr: SocketAddr) -> SocketAddr {
    match addr {
        SocketAddr::V6(v6) => {
            if let Some(v4) = v6.ip().to_ipv4_mapped() {
                SocketAddr::new(IpAddr::V4(v4), v6.port())
            } else {
                addr
            }
        }
        v4 => v4,
    }
}

/// 判断 IP 是否可用于实际候选地址（过滤未指定、组播、链路本地）。
pub fn is_usable_host_ip(ip: IpAddr, allow_loopback: bool) -> bool {
    match ip {
        IpAddr::V4(v4) => {
            if v4.is_unspecified() || v4.is_multicast() || v4.is_broadcast() || v4.is_link_local() {
                return false;
            }
            allow_loopback || !v4.is_loopback()
        }
        IpAddr::V6(v6) => {
            if v6.is_unspecified()
                || v6.is_multicast()
                || v6.is_unicast_link_local()
                || v6.to_ipv4_mapped().is_some()
            {
                return false;
            }
            allow_loopback || !v6.is_loopback()
        }
    }
}

/// 通过路由表探测收集本机活跃出口 IPv4 / IPv6 地址（不发送任何网络包）。
pub fn discover_local_ips(stun_addr: Option<SocketAddr>, allow_loopback_if_empty: bool) -> Vec<IpAddr> {
    let mut seen = HashSet::new();
    let mut ips = Vec::new();

    let mut push_if_valid = |ip: IpAddr, allow_loopback: bool| {
        if is_usable_host_ip(ip, allow_loopback) && seen.insert(ip) {
            ips.push(ip);
        }
    };

    if let Some(stun) = stun_addr {
        if let Some(local) = probe_route_ip(stun) {
            push_if_valid(local, stun.ip().is_loopback());
        }
    }

    for target in IPV4_ROUTE_PROBES {
        if let Ok(addr) = target.parse::<SocketAddr>() {
            if let Some(local) = probe_route_ip(addr) {
                push_if_valid(local, false);
            }
        }
    }

    for target in IPV6_ROUTE_PROBES {
        if let Ok(addr) = target.parse::<SocketAddr>() {
            if let Some(local) = probe_route_ip(addr) {
                push_if_valid(local, false);
            }
        }
    }

    if ips.is_empty() && allow_loopback_if_empty {
        ips.push(IpAddr::V4(Ipv4Addr::LOCALHOST));
        if UdpSocket::bind(SocketAddr::new(IpAddr::V6(Ipv6Addr::LOCALHOST), 0)).is_ok() {
            ips.push(IpAddr::V6(Ipv6Addr::LOCALHOST));
        }
    }

    ips
}

fn probe_route_ip(target: SocketAddr) -> Option<IpAddr> {
    let bind_addr = if target.is_ipv4() {
        SocketAddr::new(IpAddr::V4(Ipv4Addr::UNSPECIFIED), 0)
    } else {
        SocketAddr::new(IpAddr::V6(Ipv6Addr::UNSPECIFIED), 0)
    };
    let sock = UdpSocket::bind(bind_addr).ok()?;
    sock.connect(target).ok()?;
    Some(sock.local_addr().ok()?.ip())
}

/// 解析 `host:port`（最多返回 4 个去重地址，优先保留 IPv4 与 IPv6 各至少一个）。
pub fn resolve_host_port(host: &str, port: u16) -> Vec<SocketAddr> {
    if port == 0 || host.trim().is_empty() {
        return Vec::new();
    }
    let trimmed = host.trim();
    if let Ok(ip) = trimmed.parse::<IpAddr>() {
        return vec![SocketAddr::new(ip, port)];
    }
    let Ok(iter) = (trimmed, port).to_socket_addrs() else {
        return Vec::new();
    };
    let mut out = Vec::new();
    let mut seen = HashSet::new();
    for addr in iter {
        let norm = normalize_addr(addr);
        if seen.insert(norm) {
            out.push(norm);
            if out.len() >= 4 {
                break;
            }
        }
    }
    out
}

/// 判断 UDP I/O 错误是否属于可忽略的瞬态错误（兼容 Windows `WSAECONNRESET` 10054）。
#[inline]
pub fn is_benign_udp_error(err: &io::Error) -> bool {
    matches!(
        err.kind(),
        io::ErrorKind::WouldBlock
            | io::ErrorKind::TimedOut
            | io::ErrorKind::Interrupted
            | io::ErrorKind::ConnectionReset
            | io::ErrorKind::ConnectionRefused
            | io::ErrorKind::HostUnreachable
            | io::ErrorKind::NetworkUnreachable
            | io::ErrorKind::AddrNotAvailable
    )
}

/// 判断 UDP recv 错误是否为 Windows `WSAECONNRESET` 等 ICMP 端口不可达反馈（应跳过继续排空队列而非提前 break）。
#[inline]
pub fn is_udp_icmp_error(err: &io::Error) -> bool {
    matches!(
        err.kind(),
        io::ErrorKind::Interrupted
            | io::ErrorKind::ConnectionReset
            | io::ErrorKind::ConnectionRefused
            | io::ErrorKind::HostUnreachable
            | io::ErrorKind::NetworkUnreachable
    )
}
