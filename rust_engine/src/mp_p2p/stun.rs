//! RFC 8489 / RFC 8445 STUN 编解码（纯 Rust，支持 IPv4/IPv6、HMAC-SHA1 MESSAGE-INTEGRITY、CRC32 FINGERPRINT 与 Role Conflict）。

use std::net::{IpAddr, Ipv4Addr, Ipv6Addr, SocketAddr};

use super::crypto::{crc32_ieee, ct_eq, hmac_sha1};

pub const STUN_HEADER_LEN: usize = 20;
pub const STUN_MAGIC_COOKIE: u32 = 0x2112_A442;
pub const STUN_FINGERPRINT_XOR: u32 = 0x5354_554E;

pub const METHOD_BINDING: u16 = 0x0001;
pub const CLASS_REQUEST: u16 = 0x0000;
pub const CLASS_INDICATION: u16 = 0x0010;
pub const CLASS_SUCCESS_RESP: u16 = 0x0100;
pub const CLASS_ERROR_RESP: u16 = 0x0110;
pub const CLASS_MASK: u16 = 0x0110;

pub const ATTR_MAPPED_ADDRESS: u16 = 0x0001;
pub const ATTR_CHANGE_REQUEST: u16 = 0x0003;
pub const ATTR_USERNAME: u16 = 0x0006;
pub const ATTR_MESSAGE_INTEGRITY: u16 = 0x0008;
pub const ATTR_ERROR_CODE: u16 = 0x0009;
pub const ATTR_XOR_MAPPED_ADDRESS: u16 = 0x0020;
pub const ATTR_PRIORITY: u16 = 0x0024;
pub const ATTR_USE_CANDIDATE: u16 = 0x0025;
pub const ATTR_SOFTWARE: u16 = 0x8022;
pub const ATTR_FINGERPRINT: u16 = 0x8028;
pub const ATTR_ICE_CONTROLLED: u16 = 0x8029;
pub const ATTR_ICE_CONTROLLING: u16 = 0x802A;

pub const ERR_BAD_REQUEST: u16 = 400;
pub const ERR_UNAUTHORIZED: u16 = 401;
pub const ERR_ROLE_CONFLICT: u16 = 487;

const SOFTWARE_TAG: &[u8] = b"mmd-go-p2p/1";

#[derive(Debug, Clone)]
pub struct StunMessage {
    pub msg_class: u16,
    pub method: u16,
    pub tx_id: [u8; 12],
    pub username: Option<String>,
    pub mapped_addr: Option<SocketAddr>,
    pub priority: Option<u32>,
    pub use_candidate: bool,
    pub ice_controlling: Option<u64>,
    pub ice_controlled: Option<u64>,
    pub error_code: Option<(u16, String)>,
    pub has_message_integrity: bool,
    pub integrity_valid: Option<bool>,
    pub has_fingerprint: bool,
    pub fingerprint_valid: Option<bool>,
}

/// 快速判别 UDP 报文是否为 STUN（前 2 位必须为 `00` 且 Magic Cookie 匹配）。
#[inline]
pub fn is_stun_packet(buf: &[u8]) -> bool {
    if buf.len() < STUN_HEADER_LEN || (buf[0] & 0xC0) != 0 {
        return false;
    }
    let declared_len = u16::from_be_bytes([buf[2], buf[3]]) as usize;
    if declared_len % 4 != 0 || STUN_HEADER_LEN + declared_len != buf.len() {
        return false;
    }
    u32::from_be_bytes([buf[4], buf[5], buf[6], buf[7]]) == STUN_MAGIC_COOKIE
}

/// 解析 STUN 报文；若传入 `integrity_key`，会严格按 RFC 8489 §14.5 校验 `MESSAGE-INTEGRITY`。
pub fn decode(buf: &[u8], integrity_key: Option<&[u8]>) -> Option<StunMessage> {
    if !is_stun_packet(buf) {
        return None;
    }
    let msg_type = u16::from_be_bytes([buf[0], buf[1]]);
    let msg_class = msg_type & CLASS_MASK;
    let method = msg_type & !CLASS_MASK;
    let mut tx_id = [0u8; 12];
    tx_id.copy_from_slice(&buf[8..20]);

    let mut msg = StunMessage {
        msg_class,
        method,
        tx_id,
        username: None,
        mapped_addr: None,
        priority: None,
        use_candidate: false,
        ice_controlling: None,
        ice_controlled: None,
        error_code: None,
        has_message_integrity: false,
        integrity_valid: None,
        has_fingerprint: false,
        fingerprint_valid: None,
    };

    let mut mapped_fallback: Option<SocketAddr> = None;
    let mut offset = STUN_HEADER_LEN;
    while offset + 4 <= buf.len() {
        let attr_type = u16::from_be_bytes([buf[offset], buf[offset + 1]]);
        let attr_len = u16::from_be_bytes([buf[offset + 2], buf[offset + 3]]) as usize;
        let val_start = offset + 4;
        let val_end = val_start.checked_add(attr_len)?;
        if val_end > buf.len() {
            return None;
        }
        let val = &buf[val_start..val_end];

        match attr_type {
            ATTR_MAPPED_ADDRESS => {
                if mapped_fallback.is_none() {
                    mapped_fallback = decode_mapped_addr(val, None);
                }
            }
            ATTR_XOR_MAPPED_ADDRESS => {
                if let Some(addr) = decode_mapped_addr(val, Some(&tx_id)) {
                    msg.mapped_addr = Some(addr);
                }
            }
            ATTR_USERNAME => {
                if let Ok(s) = std::str::from_utf8(val) {
                    msg.username = Some(s.to_owned());
                }
            }
            ATTR_PRIORITY => {
                if attr_len == 4 {
                    msg.priority = Some(u32::from_be_bytes([val[0], val[1], val[2], val[3]]));
                }
            }
            ATTR_USE_CANDIDATE => {
                msg.use_candidate = true;
            }
            ATTR_ICE_CONTROLLING => {
                if attr_len == 8 {
                    msg.ice_controlling = Some(u64::from_be_bytes(val.try_into().ok()?));
                }
            }
            ATTR_ICE_CONTROLLED => {
                if attr_len == 8 {
                    msg.ice_controlled = Some(u64::from_be_bytes(val.try_into().ok()?));
                }
            }
            ATTR_ERROR_CODE => {
                if attr_len >= 4 {
                    let class = u16::from(val[2] & 0x07);
                    let number = u16::from(val[3]);
                    let reason = String::from_utf8_lossy(&val[4..]).into_owned();
                    msg.error_code = Some((class * 100 + number, reason));
                }
            }
            ATTR_MESSAGE_INTEGRITY => {
                if attr_len != 20 {
                    return None;
                }
                msg.has_message_integrity = true;
                if let Some(key) = integrity_key {
                    let mut prefix = buf[..offset].to_vec();
                    let adjusted_len = (offset - STUN_HEADER_LEN + 24) as u16;
                    prefix[2..4].copy_from_slice(&adjusted_len.to_be_bytes());
                    let expected = hmac_sha1(key, &prefix);
                    msg.integrity_valid = Some(ct_eq(&expected, val));
                }
                // RFC 8489：MESSAGE-INTEGRITY 之后仅允许 FINGERPRINT，跳过其余未知属性即可
            }
            ATTR_FINGERPRINT => {
                if attr_len != 4 {
                    return None;
                }
                msg.has_fingerprint = true;
                let received = u32::from_be_bytes([val[0], val[1], val[2], val[3]]);
                let mut prefix = buf[..offset].to_vec();
                let adjusted_len = (offset - STUN_HEADER_LEN + 8) as u16;
                prefix[2..4].copy_from_slice(&adjusted_len.to_be_bytes());
                let expected = crc32_ieee(&prefix) ^ STUN_FINGERPRINT_XOR;
                msg.fingerprint_valid = Some(received == expected);
            }
            _ => {}
        }

        let padded = (attr_len + 3) & !3;
        offset = val_start.checked_add(padded)?;
    }

    if msg.mapped_addr.is_none() {
        msg.mapped_addr = mapped_fallback;
    }
    Some(msg)
}

/// 构造无鉴权 STUN Binding Request（用于向公网 STUN 服务器获取 `srflx` 地址）。
pub fn encode_server_binding_request(tx_id: [u8; 12]) -> Vec<u8> {
    let mut buf = init_header(METHOD_BINDING | CLASS_REQUEST, tx_id);
    append_attr(&mut buf, ATTR_SOFTWARE, SOFTWARE_TAG);
    finalize_fingerprint(&mut buf);
    buf
}

/// 构造带 RFC 3489/5780 `CHANGE-REQUEST (0x0003)` 的 STUN Binding Request（对齐 EasyTier `stun/client.rs`）。
pub fn encode_change_request_binding(tx_id: [u8; 12], change_ip: bool, change_port: bool) -> Vec<u8> {
    let mut buf = init_header(METHOD_BINDING | CLASS_REQUEST, tx_id);
    let mut flags = 0u32;
    if change_ip {
        flags |= 0x04;
    }
    if change_port {
        flags |= 0x02;
    }
    append_attr(&mut buf, ATTR_CHANGE_REQUEST, &flags.to_be_bytes());
    append_attr(&mut buf, ATTR_SOFTWARE, SOFTWARE_TAG);
    finalize_fingerprint(&mut buf);
    buf
}

/// 构造带 ICE 凭据与可选 Nomination 的 STUN Binding Request（Connectivity Check）。
pub struct CheckRequestParams<'a> {
    pub tx_id: [u8; 12],
    pub username: &'a str,
    pub password: &'a str,
    pub priority: u32,
    pub controlling: bool,
    pub tie_breaker: u64,
    pub use_candidate: bool,
}

pub fn encode_check_request(p: &CheckRequestParams<'_>) -> Vec<u8> {
    let mut buf = init_header(METHOD_BINDING | CLASS_REQUEST, p.tx_id);
    append_attr(&mut buf, ATTR_USERNAME, p.username.as_bytes());
    append_attr(&mut buf, ATTR_PRIORITY, &p.priority.to_be_bytes());
    if p.controlling {
        append_attr(&mut buf, ATTR_ICE_CONTROLLING, &p.tie_breaker.to_be_bytes());
        if p.use_candidate {
            append_attr(&mut buf, ATTR_USE_CANDIDATE, &[]);
        }
    } else {
        append_attr(&mut buf, ATTR_ICE_CONTROLLED, &p.tie_breaker.to_be_bytes());
    }
    append_integrity(&mut buf, p.password.as_bytes());
    finalize_fingerprint(&mut buf);
    buf
}

/// 构造 ICE STUN Binding Success Response（携带 `XOR-MAPPED-ADDRESS` + `MESSAGE-INTEGRITY` + `FINGERPRINT`）。
pub fn encode_binding_success_response(
    tx_id: [u8; 12],
    mapped_addr: SocketAddr,
    password: Option<&str>,
) -> Vec<u8> {
    let mut buf = init_header(METHOD_BINDING | CLASS_SUCCESS_RESP, tx_id);
    append_xor_mapped_addr(&mut buf, mapped_addr, &tx_id);
    if let Some(pwd) = password {
        append_integrity(&mut buf, pwd.as_bytes());
    }
    finalize_fingerprint(&mut buf);
    buf
}

/// 构造 STUN Binding Error Response（例如 487 Role Conflict）。
pub fn encode_binding_error_response(
    tx_id: [u8; 12],
    code: u16,
    reason: &str,
    password: Option<&str>,
) -> Vec<u8> {
    let mut buf = init_header(METHOD_BINDING | CLASS_ERROR_RESP, tx_id);
    let mut val = Vec::with_capacity(4 + reason.len());
    val.push(0);
    val.push(0);
    val.push(((code / 100) as u8) & 0x07);
    val.push((code % 100) as u8);
    val.extend_from_slice(reason.as_bytes());
    append_attr(&mut buf, ATTR_ERROR_CODE, &val);
    if let Some(pwd) = password {
        append_integrity(&mut buf, pwd.as_bytes());
    }
    finalize_fingerprint(&mut buf);
    buf
}

/// 构造 STUN Binding Indication（用于轻量级 keepalive，不触发响应）。
pub fn encode_binding_indication(tx_id: [u8; 12]) -> Vec<u8> {
    let mut buf = init_header(METHOD_BINDING | CLASS_INDICATION, tx_id);
    finalize_fingerprint(&mut buf);
    buf
}

fn init_header(msg_type: u16, tx_id: [u8; 12]) -> Vec<u8> {
    let mut buf = Vec::with_capacity(96);
    buf.extend_from_slice(&msg_type.to_be_bytes());
    buf.extend_from_slice(&0u16.to_be_bytes());
    buf.extend_from_slice(&STUN_MAGIC_COOKIE.to_be_bytes());
    buf.extend_from_slice(&tx_id);
    buf
}

fn append_attr(buf: &mut Vec<u8>, attr_type: u16, value: &[u8]) {
    buf.extend_from_slice(&attr_type.to_be_bytes());
    buf.extend_from_slice(&(value.len() as u16).to_be_bytes());
    buf.extend_from_slice(value);
    let rem = value.len() % 4;
    if rem != 0 {
        for _ in 0..(4 - rem) {
            buf.push(0);
        }
    }
}

fn append_xor_mapped_addr(buf: &mut Vec<u8>, addr: SocketAddr, tx_id: &[u8; 12]) {
    let x_port = addr.port() ^ ((STUN_MAGIC_COOKIE >> 16) as u16);
    match addr.ip() {
        IpAddr::V4(v4) => {
            let mut val = [0u8; 8];
            val[1] = 0x01;
            val[2..4].copy_from_slice(&x_port.to_be_bytes());
            let ip_xor = u32::from_be_bytes(v4.octets()) ^ STUN_MAGIC_COOKIE;
            val[4..8].copy_from_slice(&ip_xor.to_be_bytes());
            append_attr(buf, ATTR_XOR_MAPPED_ADDRESS, &val);
        }
        IpAddr::V6(v6) => {
            let mut val = [0u8; 20];
            val[1] = 0x02;
            val[2..4].copy_from_slice(&x_port.to_be_bytes());
            let cookie = STUN_MAGIC_COOKIE.to_be_bytes();
            let ip_bytes = v6.octets();
            for i in 0..4 {
                val[4 + i] = ip_bytes[i] ^ cookie[i];
            }
            for i in 0..12 {
                val[8 + i] = ip_bytes[4 + i] ^ tx_id[i];
            }
            append_attr(buf, ATTR_XOR_MAPPED_ADDRESS, &val);
        }
    }
}

fn append_integrity(buf: &mut Vec<u8>, key: &[u8]) {
    let len_with_mi = (buf.len() - STUN_HEADER_LEN + 24) as u16;
    buf[2..4].copy_from_slice(&len_with_mi.to_be_bytes());
    let mac = hmac_sha1(key, buf);
    append_attr(buf, ATTR_MESSAGE_INTEGRITY, &mac);
}

fn finalize_fingerprint(buf: &mut Vec<u8>) {
    let len_with_fp = (buf.len() - STUN_HEADER_LEN + 8) as u16;
    buf[2..4].copy_from_slice(&len_with_fp.to_be_bytes());
    let fp = crc32_ieee(buf) ^ STUN_FINGERPRINT_XOR;
    append_attr(buf, ATTR_FINGERPRINT, &fp.to_be_bytes());
}

fn decode_mapped_addr(val: &[u8], xor_tx_id: Option<&[u8; 12]>) -> Option<SocketAddr> {
    if val.len() < 4 {
        return None;
    }
    let family = val[1];
    let raw_port = u16::from_be_bytes([val[2], val[3]]);
    let port = if xor_tx_id.is_some() {
        raw_port ^ ((STUN_MAGIC_COOKIE >> 16) as u16)
    } else {
        raw_port
    };

    match family {
        0x01 if val.len() == 8 => {
            let mut octets = [val[4], val[5], val[6], val[7]];
            if xor_tx_id.is_some() {
                let cookie = STUN_MAGIC_COOKIE.to_be_bytes();
                for i in 0..4 {
                    octets[i] ^= cookie[i];
                }
            }
            Some(SocketAddr::new(IpAddr::V4(Ipv4Addr::from(octets)), port))
        }
        0x02 if val.len() == 20 => {
            let mut octets = [0u8; 16];
            octets.copy_from_slice(&val[4..20]);
            if let Some(tx_id) = xor_tx_id {
                let cookie = STUN_MAGIC_COOKIE.to_be_bytes();
                for i in 0..4 {
                    octets[i] ^= cookie[i];
                }
                for i in 0..12 {
                    octets[4 + i] ^= tx_id[i];
                }
            }
            Some(SocketAddr::new(IpAddr::V6(Ipv6Addr::from(octets)), port))
        }
        _ => None,
    }
}
