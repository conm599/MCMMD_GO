//! RFC 8445 精简 ICE 描述、候选编解码与优先级计算（完全兼容 `libjuice` SDP 格式，并通过尾随扩展属性携带 EasyTier NAT 画像）。

use std::net::{IpAddr, SocketAddr};

use super::addr::is_private_or_local_ip;
use super::crypto::random_ice_token;
use super::easytier::NatClass;

pub const MAX_CANDIDATES_PER_SIDE: usize = 32;
const MAX_SDP_LINE_LEN: usize = 512;

#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
pub enum CandidateType {
    Host,
    PeerReflexive,
    ServerReflexive,
    Relayed,
}

impl CandidateType {
    fn type_pref(self) -> u32 {
        match self {
            CandidateType::Host => 126,
            CandidateType::PeerReflexive => 110,
            CandidateType::ServerReflexive => 100,
            CandidateType::Relayed => 0,
        }
    }

    fn as_sdp(self) -> &'static str {
        match self {
            CandidateType::Host => "host",
            CandidateType::PeerReflexive => "prflx",
            CandidateType::ServerReflexive => "srflx",
            CandidateType::Relayed => "relay",
        }
    }

    fn from_sdp(s: &str) -> Option<Self> {
        match s.to_ascii_lowercase().as_str() {
            "host" => Some(CandidateType::Host),
            "prflx" => Some(CandidateType::PeerReflexive),
            "srflx" => Some(CandidateType::ServerReflexive),
            "relay" => Some(CandidateType::Relayed),
            _ => None,
        }
    }
}

/// 附着在 `a=candidate:` 尾部的 EasyTier 扩展字段（符合 RFC 8445 §5.1 `<extension-att-list>`，旧 `libjuice` `sscanf` 会自动忽略）。
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct EtCandidateExt {
    pub nat: NatClass,
    pub stride: i16,
    pub base_port: u16,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Candidate {
    pub foundation: String,
    pub component: u8,
    pub priority: u32,
    pub addr: SocketAddr,
    pub cand_type: CandidateType,
    pub et_ext: Option<EtCandidateExt>,
}

#[derive(Debug, Clone, Default)]
pub struct IceDescription {
    pub ufrag: String,
    pub pwd: String,
    pub ice_lite: bool,
    pub finished: bool,
    pub supports_et: bool,
    pub supports_tcp: bool,
    pub candidates: Vec<Candidate>,
    pub tcp_candidates: Vec<(CandidateType, SocketAddr)>,
}

impl IceDescription {
    pub fn new_local() -> Self {
        Self {
            ufrag: random_ice_token(6),
            pwd: random_ice_token(24),
            ice_lite: false,
            finished: false,
            supports_et: true,
            supports_tcp: true,
            candidates: Vec::new(),
            tcp_candidates: Vec::new(),
        }
    }

    pub fn add_candidate(&mut self, mut cand: Candidate) -> bool {
        if self.candidates.len() >= MAX_CANDIDATES_PER_SIDE {
            return false;
        }
        if let Some(existing) = self
            .candidates
            .iter_mut()
            .find(|c| c.addr == cand.addr && c.cand_type == cand.cand_type)
        {
            if existing.et_ext.is_none() && cand.et_ext.is_some() {
                existing.et_ext = cand.et_ext;
            }
            return false;
        }
        if cand.foundation.is_empty() || cand.foundation == "-" {
            cand.foundation = (self.candidates.len() + 1).to_string();
        }
        self.candidates.push(cand);
        self.candidates.sort_by(|a, b| b.priority.cmp(&a.priority));
        true
    }

    pub fn add_tcp_candidate(&mut self, cand_type: CandidateType, addr: SocketAddr) -> bool {
        if addr.port() == 0 || self.tcp_candidates.len() >= MAX_CANDIDATES_PER_SIDE {
            return false;
        }
        if self
            .tcp_candidates
            .iter()
            .any(|(t, a)| *t == cand_type && *a == addr)
        {
            return false;
        }
        self.tcp_candidates.push((cand_type, addr));
        true
    }

    pub fn generate_sdp(&self) -> String {
        let mut out = String::with_capacity(256);
        if !self.ice_lite {
            out.push_str(&format!("a=ice-ufrag:{}\r\na=ice-pwd:{}\r\n", self.ufrag, self.pwd));
        } else {
            out.push_str(&format!(
                "a=ice-lite\r\na=ice-ufrag:{}\r\na=ice-pwd:{}\r\n",
                self.ufrag, self.pwd
            ));
        }
        if self.supports_et {
            out.push_str("a=x-et-cap:1\r\n");
        }
        if self.supports_tcp {
            out.push_str("a=x-et-tcp:1\r\n");
        }
        for c in &self.candidates {
            if c.cand_type == CandidateType::PeerReflexive {
                continue;
            }
            out.push_str(&generate_candidate_sdp(c));
            out.push_str("\r\n");
        }
        for (ct, addr) in &self.tcp_candidates {
            out.push_str(&generate_tcp_candidate_sdp(*ct, *addr));
            out.push_str("\r\n");
        }
        if self.finished {
            out.push_str("a=end-of-candidates\r\na=ice-options:ice2\r\n");
        } else {
            out.push_str("a=ice-options:ice2 trickle\r\n");
        }
        out
    }
}

/// 按 RFC 8445 §5.1.2.1 计算候选优先级（IPv6 > IPv4，host > prflx > srflx > relay）。
pub fn compute_candidate_priority(cand_type: CandidateType, ip: IpAddr, component: u8, index: usize) -> u32 {
    let type_pref = cand_type.type_pref();
    let base_local = match ip {
        IpAddr::V6(_) => 8191u32,
        IpAddr::V4(_) => 4095u32,
    };
    let local_pref = base_local.saturating_sub((index.min(4095)) as u32);
    let comp_pref = 256u32.saturating_sub(u32::from(component.max(1)));
    (type_pref << 24) | (local_pref << 8) | comp_pref
}

/// 按 RFC 8445 §6.1.2.3 计算候选对优先级；若检测到双方处于同一公网 IPv4（同 NAT），额外提升私网 LAN 候选对优先级以避免 Hairpin 环回失败（EasyTier #2367 策略）。
pub fn compute_pair_priority(
    local: &Candidate,
    remote: &Candidate,
    is_controlling: bool,
    same_public_v4: bool,
) -> u64 {
    let (g, d) = if is_controlling {
        (u64::from(local.priority), u64::from(remote.priority))
    } else {
        (u64::from(remote.priority), u64::from(local.priority))
    };
    let mut score = (g.min(d) << 32) + (g.max(d) << 1) + u64::from(g > d);

    // 同公网 IP 下，私网直连优先于公网 srflx 发夹弯
    if same_public_v4
        && local.cand_type == CandidateType::Host
        && remote.cand_type == CandidateType::Host
        && local.addr.is_ipv4()
        && is_private_or_local_ip(local.addr.ip())
        && is_private_or_local_ip(remote.addr.ip())
    {
        score = score.saturating_add(1u64 << 61);
    }
    score
}

pub fn generate_candidate_sdp(c: &Candidate) -> String {
    let mut line = match c.cand_type {
        CandidateType::ServerReflexive | CandidateType::Relayed => format!(
            "a=candidate:{} {} UDP {} {} {} typ {} raddr 0.0.0.0 rport 0",
            c.foundation,
            c.component,
            c.priority,
            c.addr.ip(),
            c.addr.port(),
            c.cand_type.as_sdp()
        ),
        CandidateType::Host | CandidateType::PeerReflexive => format!(
            "a=candidate:{} {} UDP {} {} {} typ {}",
            c.foundation,
            c.component,
            c.priority,
            c.addr.ip(),
            c.addr.port(),
            c.cand_type.as_sdp()
        ),
    };
    if let Some(ext) = c.et_ext {
        line.push_str(&format!(
            " etnat {} etstride {} etbase {}",
            ext.nat.as_token(),
            ext.stride,
            ext.base_port
        ));
    }
    line
}

pub fn generate_tcp_candidate_sdp(cand_type: CandidateType, addr: SocketAddr) -> String {
    format!(
        "a=x-et-tcp-cand:{} {} {}",
        cand_type.as_sdp(),
        addr.ip(),
        addr.port()
    )
}

pub fn parse_tcp_candidate_sdp(raw: &str) -> Option<(CandidateType, SocketAddr)> {
    let line = raw.trim();
    if line.is_empty() || line.len() > MAX_SDP_LINE_LEN {
        return None;
    }
    let rest = line.strip_prefix("a=x-et-tcp-cand:")?;
    let mut parts = rest.split_whitespace();
    let cand_type = CandidateType::from_sdp(parts.next()?)?;
    let ip: IpAddr = parts.next()?.parse().ok()?;
    let port: u16 = parts.next()?.parse().ok()?;
    if port == 0 || parts.next().is_some() {
        return None;
    }
    Some((cand_type, SocketAddr::new(ip, port)))
}

pub fn parse_sdp(sdp: &str) -> Result<IceDescription, &'static str> {
    let mut desc = IceDescription::default();
    for raw_line in sdp.lines() {
        let line = raw_line.trim();
        if line.is_empty() || line.len() > MAX_SDP_LINE_LEN {
            continue;
        }
        if let Some(val) = line.strip_prefix("a=ice-ufrag:") {
            let tok = val.split_whitespace().next().unwrap_or("");
            if !tok.is_empty() && tok.len() <= 128 {
                desc.ufrag = tok.to_owned();
            }
        } else if let Some(val) = line.strip_prefix("a=ice-pwd:") {
            let tok = val.split_whitespace().next().unwrap_or("");
            if !tok.is_empty() && tok.len() <= 256 {
                desc.pwd = tok.to_owned();
            }
        } else if line.starts_with("a=ice-lite") {
            desc.ice_lite = true;
        } else if line.starts_with("a=end-of-candidates") {
            desc.finished = true;
        } else if line.starts_with("a=x-et-cap:") {
            desc.supports_et = true;
        } else if line.starts_with("a=x-et-tcp:") {
            desc.supports_tcp = true;
        } else if line.starts_with("a=x-et-tcp-cand:") {
            if let Some((ct, addr)) = parse_tcp_candidate_sdp(line) {
                desc.supports_tcp = true;
                desc.add_tcp_candidate(ct, addr);
            }
        } else if line.starts_with("a=candidate:") || line.starts_with("candidate:") {
            if let Some(c) = parse_candidate_sdp(line) {
                desc.add_candidate(c);
            }
        }
    }
    if desc.ufrag.is_empty() {
        return Err("missing ice-ufrag");
    }
    if desc.pwd.is_empty() {
        return Err("missing ice-pwd");
    }
    Ok(desc)
}

pub fn parse_candidate_sdp(raw: &str) -> Option<Candidate> {
    let line = raw.trim();
    if line.is_empty() || line.len() > MAX_SDP_LINE_LEN {
        return None;
    }
    let rest = line
        .strip_prefix("a=candidate:")
        .or_else(|| line.strip_prefix("candidate:"))?;

    let tokens: Vec<&str> = rest.split_whitespace().collect();
    if tokens.len() < 8 {
        return None;
    }
    let foundation = tokens[0];
    if foundation.is_empty() || foundation.len() > 32 {
        return None;
    }
    let component: u8 = tokens[1].parse().ok()?;
    if component != 1 {
        return None;
    }
    if !tokens[2].eq_ignore_ascii_case("UDP") {
        return None;
    }
    let priority: u32 = tokens[3].parse().ok()?;
    let ip: IpAddr = tokens[4].parse().ok()?;
    let port: u16 = tokens[5].parse().ok()?;
    if port == 0 {
        return None;
    }
    if !tokens[6].eq_ignore_ascii_case("typ") {
        return None;
    }
    let cand_type = CandidateType::from_sdp(tokens[7])?;

    let mut et_nat: Option<NatClass> = None;
    let mut et_stride: i16 = 0;
    let mut et_base: u16 = port;
    let mut i = 8;
    while i + 1 < tokens.len() {
        match tokens[i] {
            "etnat" => {
                et_nat = NatClass::from_token(tokens[i + 1]);
            }
            "etstride" => {
                if let Ok(v) = tokens[i + 1].parse::<i16>() {
                    // 严格限幅，防止恶意远端构造极大步长
                    et_stride = v.clamp(-64, 64);
                }
            }
            "etbase" => {
                if let Ok(v) = tokens[i + 1].parse::<u16>() {
                    et_base = v;
                }
            }
            _ => {}
        }
        i += 2;
    }

    let et_ext = et_nat.map(|nat| EtCandidateExt {
        nat,
        stride: et_stride,
        base_port: et_base,
    });

    Some(Candidate {
        foundation: foundation.to_owned(),
        component,
        priority,
        addr: SocketAddr::new(ip, port),
        cand_type,
        et_ext,
    })
}

/// 生成双方一致的 32 字节会话认证键（无视 Controlling/Controlled 角色差异）。
pub fn shared_et_key(local_ufrag: &str, local_pwd: &str, remote_ufrag: &str, remote_pwd: &str) -> String {
    if (local_ufrag, local_pwd) <= (remote_ufrag, remote_pwd) {
        format!("{local_ufrag}:{remote_ufrag}:{local_pwd}:{remote_pwd}")
    } else {
        format!("{remote_ufrag}:{local_ufrag}:{remote_pwd}:{local_pwd}")
    }
}
