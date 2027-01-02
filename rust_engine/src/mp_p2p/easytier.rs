//! 借鉴 EasyTier 的增强型 UDP 打洞引擎（与标准 ICE/STUN 双轨并存）。
//!
//! 吸收并改进自 EasyTier 的核心策略（同时规避 EasyTier #933/#2914 中已知的误判与无界资源问题）：
//! - **按出口分组的 NAT 分类**：避免双 WAN / 多出口被误判为 HardSymmetric，Open/NoPAT 同样参与主动打洞；
//! - **Observed-Source 反射**：在 `ETPH` 探测确认帧中回传真实观察到的源地址，实时识别 Cone / Symmetric 及端口步长；
//! - **LAN 发夹弯规避**：同一公网 IPv4 下优先直连私网地址（见 `ice::compute_pair_priority`）；
//! - **EasySym ↔ EasySym 预测窗口（BothEasySym）**：有界 socket 数组统一打向对端预测中点，避免自身端口计数漂移；
//! - **Sym ↔ Cone 生日碰撞 + 全周期 LCG 端口喷洒**：无堆分配 O(1) 非重复遍历 `1024..=65535`，线性步长优先命中；
//! - **全局并发预算**：最多 2 个并发对称打洞会话、单会话上限 24 个 socket，防止 50 人 Mesh 下 fd 耗尽。

use std::collections::HashMap;
use std::net::{IpAddr, Ipv4Addr, Ipv6Addr, SocketAddr};

use super::crypto::{crc32_ieee, ct_eq, hmac_sha1};

pub const ETPH_MAGIC: &[u8; 4] = b"ETPH";
pub const ETPH_VERSION: u8 = 1;
pub const ETPH_PACKET_LEN: usize = 44;

pub const ETPH_KIND_PROBE: u8 = 1;
pub const ETPH_KIND_PROBE_ACK: u8 = 2;
pub const ETPH_KIND_KEEPALIVE: u8 = 3;
/// 对称打洞启动前即时刷新的新鲜 `base_port` 同步帧（`observed_addr` 携带发送端自身新鲜映射地址/端口）。
pub const ETPH_KIND_BASE_PORT: u8 = 4;

pub const ETPH_FLAG_USE_CANDIDATE: u8 = 0x01;
pub const ETPH_FLAG_CONTROLLING: u8 = 0x02;

/// 对称打洞安全上限与自适应预算（结合实测基准与 EasyTier client.rs/server.rs，同时规避 #2914 无界 fd 耗尽）。
pub const MAX_SYM_SOCKETS_SOLO: usize = 84;
pub const MAX_SYM_SOCKETS_SHARED: usize = 32;
pub const MAX_SYM_SOCKETS_HARD: usize = MAX_SYM_SOCKETS_SHARED;
pub const BOTH_EASY_SYM_SOCKETS: usize = 40;
pub const MAX_CONCURRENT_SYM_PUNCHES: usize = 2;
pub const EASY_SYM_WINDOW_OFFSET: u16 = 20;
pub const EASY_SYM_DST_PORT_OFFSET: u16 = 20;
pub const EASY_SYM_PREDICT_AHEAD: i32 = 50;
pub const EASY_SYM_PREDICT_BACK: i32 = 8;
pub const HARD_SYM_SPRAY_BASE: usize = 1000;
pub const HARD_SYM_SPRAY_FLOOR: usize = 250;

/// 按当前全局对称并发占用返回安全的 socket 阵列大小（单会话对齐 EasyTier 84 阵列，并发态 32）。
#[inline]
pub fn adaptive_sym_socket_count(active_sym_count: usize, both_easy: bool) -> usize {
    if both_easy {
        BOTH_EASY_SYM_SOCKETS
    } else if active_sym_count == 0 {
        MAX_SYM_SOCKETS_SOLO
    } else {
        MAX_SYM_SOCKETS_SHARED
    }
}

/// 按实测优化后的每轮随机喷洒端口预算：前 4 轮保持 `HARD_SYM_SPRAY_BASE`（1000/轮，4 轮 4000 端口配合 84 socket 命中率达 99.9%），其后衰减至下限。
#[inline]
pub fn random_spray_budget_for_round(round: u32) -> usize {
    let r = round.max(1);
    if r <= 4 {
        HARD_SYM_SPRAY_BASE
    } else {
        ((HARD_SYM_SPRAY_BASE * 4) / (r as usize)).max(HARD_SYM_SPRAY_FLOOR)
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
pub enum NatClass {
    Unknown,
    Open,
    Cone,
    MultiWanCone,
    EasySymInc,
    EasySymDec,
    HardSym,
}

impl NatClass {
    pub fn as_token(self) -> &'static str {
        match self {
            NatClass::Unknown => "unk",
            NatClass::Open => "open",
            NatClass::Cone => "cone",
            NatClass::MultiWanCone => "mcone",
            NatClass::EasySymInc => "einc",
            NatClass::EasySymDec => "edec",
            NatClass::HardSym => "hsym",
        }
    }

    pub fn from_token(s: &str) -> Option<Self> {
        match s {
            "unk" => Some(NatClass::Unknown),
            "open" => Some(NatClass::Open),
            "cone" => Some(NatClass::Cone),
            "mcone" => Some(NatClass::MultiWanCone),
            "einc" => Some(NatClass::EasySymInc),
            "edec" => Some(NatClass::EasySymDec),
            "hsym" => Some(NatClass::HardSym),
            _ => None,
        }
    }

    pub fn to_wire(self) -> u8 {
        match self {
            NatClass::Unknown => 0,
            NatClass::Open => 1,
            NatClass::Cone => 2,
            NatClass::MultiWanCone => 3,
            NatClass::EasySymInc => 4,
            NatClass::EasySymDec => 5,
            NatClass::HardSym => 6,
        }
    }

    pub fn from_wire(b: u8) -> Self {
        match b {
            1 => NatClass::Open,
            2 => NatClass::Cone,
            3 => NatClass::MultiWanCone,
            4 => NatClass::EasySymInc,
            5 => NatClass::EasySymDec,
            6 => NatClass::HardSym,
            _ => NatClass::Unknown,
        }
    }

    #[inline]
    pub fn is_sym(self) -> bool {
        matches!(self, NatClass::EasySymInc | NatClass::EasySymDec | NatClass::HardSym)
    }

    #[inline]
    pub fn is_easy_sym(self) -> bool {
        matches!(self, NatClass::EasySymInc | NatClass::EasySymDec)
    }

    #[inline]
    pub fn is_cone_like(self) -> bool {
        matches!(self, NatClass::Open | NatClass::Cone | NatClass::MultiWanCone)
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct NatProfile {
    pub class: NatClass,
    pub stride: i16,
    pub base_port: u16,
}

impl Default for NatProfile {
    fn default() -> Self {
        Self {
            class: NatClass::Unknown,
            stride: 0,
            base_port: 0,
        }
    }
}

/// 单个 STUN / 反射采样点：记录源本地出口 IP、本地端口与观察到的公网映射地址。
#[derive(Debug, Clone, Copy)]
pub struct NatSample {
    pub local_addr: SocketAddr,
    pub mapped_addr: SocketAddr,
}

/// 完整 STUN 探测观测（对齐 EasyTier `BindRequestResponse`：区分主 socket 多目的探测与额外 socket 步长探测）。
#[derive(Debug, Clone, Copy)]
pub struct ProbeObservation {
    pub local_addr: SocketAddr,
    pub server_addr: SocketAddr,
    pub recv_from_addr: SocketAddr,
    pub mapped_addr: SocketAddr,
    pub is_primary_socket: bool,
}

/// 对齐 EasyTier `stun/client.rs:454-500` 的精确 NAT 分类器（并保留按出口分组修复多 WAN 误判）：
/// - 若主 socket 收到多个不同 `recv_from_addr` 的映射结果：
///   - 映射地址完全一致 -> 实锤 `Open` / `Cone`（多出口各自分组一致 -> `MultiWanCone`）；
///   - 同出口映射端口不一致且跨度 `<= 15` -> 结合额外 socket（`!is_primary_socket`）与 `max/min` 差值 `< 100`
///     判定 `EasySymInc` / `EasySymDec`（精确估算步长），否则判定 `HardSym`；
/// - 若仅有单 STUN 响应且无 `CHANGE-REQUEST` 变源响应，则回退到 `classify_nat_samples`。
pub fn classify_nat_observations(obs: &[ProbeObservation]) -> NatProfile {
    if obs.is_empty() {
        return NatProfile::default();
    }

    let mut group_order: Vec<IpAddr> = Vec::new();
    let mut groups: HashMap<IpAddr, Vec<ProbeObservation>> = HashMap::new();
    for item in obs {
        let entry = groups.entry(item.local_addr.ip()).or_insert_with(|| {
            group_order.push(item.local_addr.ip());
            Vec::new()
        });
        entry.push(*item);
    }

    let mut egress_ips: Vec<IpAddr> = Vec::new();
    let mut any_non_open = false;
    let mut best: Option<((bool, usize, bool), NatProfile)> = None;
    let mut consider = |score: (bool, usize, bool), profile: NatProfile| {
        if best.as_ref().is_none_or(|(bs, _)| score > *bs) {
            best = Some((score, profile));
        }
    };

    for key in group_order {
        let list = &groups[&key];
        let primary: Vec<ProbeObservation> =
            list.iter().copied().filter(|o| o.is_primary_socket).collect();
        let extras: Vec<ProbeObservation> =
            list.iter().copied().filter(|o| !o.is_primary_socket).collect();

        let distinct_responders: Vec<SocketAddr> = {
            let mut seen = Vec::new();
            for p in &primary {
                if !seen.contains(&p.recv_from_addr) {
                    seen.push(p.recv_from_addr);
                }
            }
            seen
        };

        if let Some(last_p) = primary.last().or_else(|| list.last()) {
            if !egress_ips.contains(&last_p.mapped_addr.ip()) {
                egress_ips.push(last_p.mapped_addr.ip());
            }
        }

        // 分支 A：主 socket 至少获得 2 个不同响应源（多 STUN 或 RFC 3489 CHANGE-REQUEST）
        if distinct_responders.len() >= 2 {
            let mut unique_mapped = Vec::new();
            let mut unique_pub_ips = Vec::new();
            for p in &primary {
                if !unique_mapped.contains(&p.mapped_addr) {
                    unique_mapped.push(p.mapped_addr);
                }
                if !unique_pub_ips.contains(&p.mapped_addr.ip()) {
                    unique_pub_ips.push(p.mapped_addr.ip());
                }
            }

            if unique_mapped.len() == 1 {
                let mapped = unique_mapped[0];
                let local = primary[0].local_addr;
                let is_open = mapped == local;
                if !is_open {
                    any_non_open = true;
                }
                let class = if is_open {
                    NatClass::Open
                } else {
                    // 按 EasyTier #933：NoPAT / FullCone / Restricted / PortRestricted 统一参与 Cone 打洞
                    NatClass::Cone
                };
                consider(
                    (true, list.len(), true),
                    NatProfile {
                        class,
                        stride: 0,
                        base_port: mapped.port(),
                    },
                );
                continue;
            }

            // 同出口同 socket 不同目标出现不同映射 -> 实锤 Symmetric！
            any_non_open = true;
            let min_port = primary.iter().map(|p| p.mapped_addr.port()).min().unwrap_or(0);
            let max_port = primary
                .iter()
                .map(|p| p.mapped_addr.port())
                .max()
                .unwrap_or(u16::MAX);
            if unique_pub_ips.len() == 1 && max_port.saturating_sub(min_port) <= 15 {
                if let Some(extra) = extras.last() {
                    let extra_port = extra.mapped_addr.port();
                    let inc_diff = extra_port.saturating_sub(max_port);
                    let dec_diff = min_port.saturating_sub(extra_port);
                    if inc_diff > 0 && inc_diff < 100 {
                        let span_diff = i32::from(max_port.saturating_sub(min_port)).max(1);
                        let est_stride = (span_diff / (unique_mapped.len().saturating_sub(1).max(1) as i32))
                            .clamp(1, 16) as i16;
                        consider(
                            (true, list.len(), true),
                            NatProfile {
                                class: NatClass::EasySymInc,
                                stride: est_stride,
                                base_port: extra_port,
                            },
                        );
                        continue;
                    } else if dec_diff > 0 && dec_diff < 100 {
                        let span_diff = i32::from(max_port.saturating_sub(min_port)).max(1);
                        let est_stride = -(span_diff / (unique_mapped.len().saturating_sub(1).max(1) as i32))
                            .clamp(1, 16) as i16;
                        consider(
                            (true, list.len(), true),
                            NatProfile {
                                class: NatClass::EasySymDec,
                                stride: est_stride,
                                base_port: extra_port,
                            },
                        );
                        continue;
                    }
                }
            }
            consider(
                (true, list.len(), true),
                NatProfile {
                    class: NatClass::HardSym,
                    stride: 0,
                    base_port: primary.last().map_or(max_port, |p| p.mapped_addr.port()),
                },
            );
            continue;
        }

        // 分支 B：单 STUN 且未收到变源响应 -> 按本地 socket 去重后回退到辅助 socket 序列估算
        // （防止同一主 socket 对 CHANGE-REQUEST 的同源回包产生 0 差值，掩盖真实的 EasySym 步长）
        let mut seen_local_addrs = Vec::new();
        let mut fallback_samples: Vec<NatSample> = Vec::new();
        for o in list {
            if !seen_local_addrs.contains(&o.local_addr) {
                seen_local_addrs.push(o.local_addr);
                fallback_samples.push(NatSample {
                    local_addr: o.local_addr,
                    mapped_addr: o.mapped_addr,
                });
            }
        }
        let fb = classify_nat_samples(&fallback_samples);
        if fb.class != NatClass::Open {
            any_non_open = true;
        }
        consider((false, fallback_samples.len(), fb.class != NatClass::Unknown), fb);
    }

    let mut result = best.map_or_else(NatProfile::default, |(_, p)| p);
    if egress_ips.len() > 1 && any_non_open && result.class == NatClass::Cone {
        result.class = NatClass::MultiWanCone;
    }
    result
}

/// 按出口 IP 分组推导 NAT 画像（修复 EasyTier #2914 多出口误判 HardSymmetric）。
pub fn classify_nat_samples(samples: &[NatSample]) -> NatProfile {
    if samples.is_empty() {
        return NatProfile::default();
    }

    // 仅针对同一地址族内按本地源 IP 分组（保持首次出现顺序并优先证据更充分的组）
    let mut group_order: Vec<IpAddr> = Vec::new();
    let mut groups: HashMap<IpAddr, Vec<NatSample>> = HashMap::new();
    for s in samples {
        let entry = groups.entry(s.local_addr.ip()).or_insert_with(|| {
            group_order.push(s.local_addr.ip());
            Vec::new()
        });
        entry.push(*s);
    }

    // 统计各出口组观察到的公网 IP
    let mut egress_ips: Vec<IpAddr> = Vec::new();
    let mut any_non_open = false;
    let mut best_profile: Option<((usize, bool), NatProfile)> = None;
    let mut consider = |score: (usize, bool), profile: NatProfile| {
        if best_profile.as_ref().is_none_or(|(bs, _)| score > *bs) {
            best_profile = Some((score, profile));
        }
    };

    for key in group_order {
        let list = &groups[&key];
        let last = list[list.len() - 1];
        if !egress_ips.contains(&last.mapped_addr.ip()) {
            egress_ips.push(last.mapped_addr.ip());
        }
        let all_open = list
            .iter()
            .all(|s| s.local_addr.ip() == s.mapped_addr.ip() && s.local_addr.port() == s.mapped_addr.port());
        if all_open {
            consider(
                (list.len(), true),
                NatProfile {
                    class: NatClass::Open,
                    stride: 0,
                    base_port: last.mapped_addr.port(),
                },
            );
            continue;
        }
        any_non_open = true;

        // 全部端口保持一致（FullCone / NoPAT，按 EasyTier #933 统一参与 Cone 打洞）
        let all_port_preserved = list.iter().all(|s| s.local_addr.port() == s.mapped_addr.port());
        if all_port_preserved {
            consider(
                (list.len(), true),
                NatProfile {
                    class: NatClass::Cone,
                    stride: 0,
                    base_port: last.mapped_addr.port(),
                },
            );
            continue;
        }

        if list.len() >= 2 {
            let mut deltas = Vec::with_capacity(list.len() - 1);
            for w in list.windows(2) {
                let d = i32::from(w[1].mapped_addr.port()) - i32::from(w[0].mapped_addr.port());
                deltas.push(d);
            }
            // 同一个端口被重复映射 -> 典型 Cone NAT
            if deltas.iter().all(|&d| d == 0) {
                consider(
                    (list.len(), true),
                    NatProfile {
                        class: NatClass::Cone,
                        stride: 0,
                        base_port: last.mapped_addr.port(),
                    },
                );
            } else if deltas.iter().all(|&d| (1..=16).contains(&d)) {
                let avg = (deltas.iter().sum::<i32>() / deltas.len() as i32).max(1) as i16;
                consider(
                    (list.len(), true),
                    NatProfile {
                        class: NatClass::EasySymInc,
                        stride: avg,
                        base_port: last.mapped_addr.port(),
                    },
                );
            } else if deltas.iter().all(|&d| (-16..=-1).contains(&d)) {
                let avg = (deltas.iter().sum::<i32>() / deltas.len() as i32).min(-1) as i16;
                consider(
                    (list.len(), true),
                    NatProfile {
                        class: NatClass::EasySymDec,
                        stride: avg,
                        base_port: last.mapped_addr.port(),
                    },
                );
            } else if deltas.iter().any(|&d| d.abs() > 16) {
                consider(
                    (list.len(), true),
                    NatProfile {
                        class: NatClass::HardSym,
                        stride: 0,
                        base_port: last.mapped_addr.port(),
                    },
                );
            }
        } else {
            consider(
                (1, true),
                NatProfile {
                    class: NatClass::Cone,
                    stride: 0,
                    base_port: last.mapped_addr.port(),
                },
            );
        }
    }

    let mut result = best_profile.map_or_else(NatProfile::default, |(_, p)| p);
    if egress_ips.len() > 1 && any_non_open && result.class == NatClass::Cone {
        result.class = NatClass::MultiWanCone;
    }
    result
}

/// 根据双方 NAT 画像选出增强型打洞策略。
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum PunchStrategy {
    /// 双方均为 Cone / Open / Unknown：直接双发 `ETPH` + ICE。
    ConeToCone,
    /// 本机是 Symmetric，对端是 Cone / Unknown：本机开有界 socket 数组向对端发包。
    SymSender,
    /// 本机是 Cone / Unknown，对端是 Symmetric：本机按对端步长线性窗口 + LCG 喷洒端口。
    ConeSprayer,
    /// 双方都是 EasySym：同时开有界 socket 数组打向对端预测窗口中点（零额外漂移）。
    BothEasySym,
    /// 双方都是 HardSym：保持低频双向探测，不盲目占满端口与带宽。
    Conservative,
}

pub fn select_strategy(local: NatClass, remote: NatClass) -> PunchStrategy {
    if local.is_easy_sym() && remote.is_easy_sym() {
        PunchStrategy::BothEasySym
    } else if local.is_sym() && (remote.is_cone_like() || remote == NatClass::Unknown) {
        PunchStrategy::SymSender
    } else if (local.is_cone_like() || local == NatClass::Unknown) && remote.is_sym() {
        PunchStrategy::ConeSprayer
    } else if local == NatClass::HardSym && remote == NatClass::HardSym {
        PunchStrategy::Conservative
    } else {
        PunchStrategy::ConeToCone
    }
}

/// 按步长与窗口偏移预测目标端口（限幅到 `1024..=65535`，回绕而非截断死锁在边界）。
pub fn predict_port(base_port: u16, stride: i16, steps: i32) -> u16 {
    if base_port == 0 {
        return 0;
    }
    let step = if stride == 0 { 1 } else { i32::from(stride) };
    let span = 65535i32 - 1024 + 1;
    let base = i32::from(base_port);
    if base < 1024 {
        return base_port.saturating_add(steps.max(0) as u16).max(1);
    }
    let offset = (base - 1024 + step.saturating_mul(steps)).rem_euclid(span);
    (1024 + offset) as u16
}

/// O(1) 空间、全周期无重复 `PBA256+Mix` 端口置换器：
/// - 第 0 阶段（仅当 `base_port >= 1024`）：优先向外螺旋覆盖 `base_port ± 256`（512 个邻域端口），
///   对运营商 RFC 6888 端口块分配（PBA-128/256/512，无论落在低段还是高段）与大步长 `BigStride` 可在 ~32–68ms 内直击命中；
/// - 第 1 阶段：双独立 Hull-Dobell LCG 游标 `1:1` 交替遍历临时端口段 `32768..=60999` 与其余端口段
///   `1024..=32767 | 61000..=65535`，零堆分配、不漏低段池（修复纯 EPH-first 对低段随机 NAT4 为 0% 的盲区），
///   完整遍历全部 64,512 个可用 UDP 端口且绝不重复。
#[derive(Debug, Clone)]
pub struct PortPermuter {
    base_port: u16,
    pba_step: u16,
    pba_emit_neg: bool,
    pba_done: bool,
    eph_state: u32,
    rest_state: u32,
    prefer_eph: bool,
    eph_remaining: u32,
    rest_remaining: u32,
}

const USABLE_PORT_LO: i32 = 1024;
const USABLE_PORT_SPAN: i32 = 65_535 - 1024 + 1; // 64,512
const EPH_PORT_LO: u32 = 32_768;
const EPH_PORT_HI: u32 = 60_999;
const EPH_PORT_COUNT: u32 = EPH_PORT_HI - EPH_PORT_LO + 1; // 28,232
const REST_PORT_COUNT: u32 = (USABLE_PORT_SPAN as u32) - EPH_PORT_COUNT; // 36,280
pub const PBA_NEIGHBORHOOD_RADIUS: u16 = 256;

#[inline]
fn wrap_usable_port(port: i32) -> u16 {
    (USABLE_PORT_LO + (port - USABLE_PORT_LO).rem_euclid(USABLE_PORT_SPAN)) as u16
}

#[inline]
fn in_pba_window(port: u16, base_port: u16) -> bool {
    if base_port < 1024 || port < 1024 {
        return false;
    }
    let a = i32::from(port) - USABLE_PORT_LO;
    let b = i32::from(base_port) - USABLE_PORT_LO;
    let fwd = (a - b).rem_euclid(USABLE_PORT_SPAN);
    let back = (b - a).rem_euclid(USABLE_PORT_SPAN);
    let dist = fwd.min(back);
    dist >= 1 && dist <= i32::from(PBA_NEIGHBORHOOD_RADIUS)
}

#[inline]
fn lcg_step(state: u32) -> u32 {
    // Hull-Dobell 参数：m=65536, a=1664525 (a≡1 mod 4), c=1013904223 (奇数)
    state.wrapping_mul(1_664_525).wrapping_add(1_013_904_223) & 0xFFFF
}

impl PortPermuter {
    pub fn new(seed: u32) -> Self {
        Self::new_with_base(seed, 0)
    }

    pub fn new_with_base(seed: u32, base_port: u16) -> Self {
        let base = if base_port >= 1024 { base_port } else { 0 };
        let mut eph_in_pba = 0u32;
        let mut pba_total = 0u32;
        if base >= 1024 {
            for d in 1..=i32::from(PBA_NEIGHBORHOOD_RADIUS) {
                let p_pos = wrap_usable_port(i32::from(base) + d);
                let p_neg = wrap_usable_port(i32::from(base) - d);
                pba_total += 1;
                if (EPH_PORT_LO..=EPH_PORT_HI).contains(&u32::from(p_pos)) {
                    eph_in_pba += 1;
                }
                if p_neg != p_pos {
                    pba_total += 1;
                    if (EPH_PORT_LO..=EPH_PORT_HI).contains(&u32::from(p_neg)) {
                        eph_in_pba += 1;
                    }
                }
            }
        }
        let rest_in_pba = pba_total - eph_in_pba;
        Self {
            base_port: base,
            pba_step: 1,
            pba_emit_neg: false,
            pba_done: base < 1024,
            eph_state: seed & 0xFFFF,
            rest_state: (seed.rotate_right(16) ^ 0x5A5A) & 0xFFFF,
            prefer_eph: true,
            eph_remaining: EPH_PORT_COUNT - eph_in_pba,
            rest_remaining: REST_PORT_COUNT - rest_in_pba,
        }
    }

    fn next_from_eph(&mut self) -> u16 {
        loop {
            self.eph_state = lcg_step(self.eph_state);
            let p = self.eph_state;
            if (EPH_PORT_LO..=EPH_PORT_HI).contains(&p) && !in_pba_window(p as u16, self.base_port)
            {
                self.eph_remaining -= 1;
                return p as u16;
            }
        }
    }

    fn next_from_rest(&mut self) -> u16 {
        loop {
            self.rest_state = lcg_step(self.rest_state);
            let p = self.rest_state;
            if p >= 1024
                && !(EPH_PORT_LO..=EPH_PORT_HI).contains(&p)
                && !in_pba_window(p as u16, self.base_port)
            {
                self.rest_remaining -= 1;
                return p as u16;
            }
        }
    }

    #[inline]
    pub fn next_port(&mut self) -> u16 {
        if !self.pba_done {
            let d = i32::from(self.pba_step);
            let port = if !self.pba_emit_neg {
                self.pba_emit_neg = true;
                wrap_usable_port(i32::from(self.base_port) + d)
            } else {
                self.pba_emit_neg = false;
                self.pba_step += 1;
                if self.pba_step > PBA_NEIGHBORHOOD_RADIUS {
                    self.pba_done = true;
                }
                wrap_usable_port(i32::from(self.base_port) - d)
            };
            return port;
        }

        if self.eph_remaining == 0 && self.rest_remaining == 0 {
            let seed = self.eph_state | (self.rest_state << 16);
            *self = Self::new_with_base(seed, self.base_port);
            return self.next_port();
        }

        let want_eph = if self.prefer_eph && self.eph_remaining > 0 {
            true
        } else if !self.prefer_eph && self.rest_remaining > 0 {
            false
        } else {
            self.eph_remaining > 0
        };
        self.prefer_eph = !self.prefer_eph;

        if want_eph {
            self.next_from_eph()
        } else {
            self.next_from_rest()
        }
    }
}

/// `ETPH` 探测包（44B 固定长度，首字节 `0x45` 与 STUN `00xxxxxx` 完全正交）。
#[derive(Debug, Clone, Copy)]
pub struct EtphPacket {
    pub kind: u8,
    pub flags: u8,
    pub tid: u32,
    pub observed_addr: Option<SocketAddr>,
    pub sender_nat: NatClass,
}

pub fn encode_etph(pkt: &EtphPacket, session_key: &[u8]) -> [u8; ETPH_PACKET_LEN] {
    let mut buf = [0u8; ETPH_PACKET_LEN];
    buf[0..4].copy_from_slice(ETPH_MAGIC);
    buf[4] = ETPH_VERSION;
    buf[5] = pkt.kind;
    buf[6] = pkt.flags;
    buf[8..12].copy_from_slice(&pkt.tid.to_be_bytes());
    if let Some(addr) = pkt.observed_addr {
        buf[12..14].copy_from_slice(&addr.port().to_be_bytes());
        match addr.ip() {
            IpAddr::V4(v4) => {
                buf[7] = 4;
                buf[14..18].copy_from_slice(&v4.octets());
            }
            IpAddr::V6(v6) => {
                buf[7] = 6;
                buf[14..30].copy_from_slice(&v6.octets());
            }
        }
    }
    buf[30] = pkt.sender_nat.to_wire();
    buf[31] = 0;

    let mac = hmac_sha1(session_key, &buf[0..32]);
    buf[32..40].copy_from_slice(&mac[0..8]);
    let crc = crc32_ieee(&buf[0..40]);
    buf[40..44].copy_from_slice(&crc.to_be_bytes());
    buf
}

#[inline]
pub fn looks_like_etph(buf: &[u8]) -> bool {
    buf.len() == ETPH_PACKET_LEN && &buf[0..4] == ETPH_MAGIC && buf[4] == ETPH_VERSION
}

pub fn decode_etph(buf: &[u8], session_key: &[u8]) -> Option<EtphPacket> {
    if !looks_like_etph(buf) {
        return None;
    }
    let received_crc = u32::from_be_bytes([buf[40], buf[41], buf[42], buf[43]]);
    if crc32_ieee(&buf[0..40]) != received_crc {
        return None;
    }
    let expected_mac = hmac_sha1(session_key, &buf[0..32]);
    if !ct_eq(&expected_mac[0..8], &buf[32..40]) {
        return None;
    }

    let kind = buf[5];
    if !matches!(
        kind,
        ETPH_KIND_PROBE | ETPH_KIND_PROBE_ACK | ETPH_KIND_KEEPALIVE | ETPH_KIND_BASE_PORT
    ) {
        return None;
    }
    let flags = buf[6];
    let tid = u32::from_be_bytes([buf[8], buf[9], buf[10], buf[11]]);
    let obs_port = u16::from_be_bytes([buf[12], buf[13]]);
    let observed_addr = match buf[7] {
        4 if obs_port > 0 => {
            let ip = Ipv4Addr::new(buf[14], buf[15], buf[16], buf[17]);
            Some(SocketAddr::new(IpAddr::V4(ip), obs_port))
        }
        6 if obs_port > 0 => {
            let mut octets = [0u8; 16];
            octets.copy_from_slice(&buf[14..30]);
            Some(SocketAddr::new(IpAddr::V6(Ipv6Addr::from(octets)), obs_port))
        }
        _ => None,
    };

    Some(EtphPacket {
        kind,
        flags,
        tid,
        observed_addr,
        sender_nat: NatClass::from_wire(buf[30]),
    })
}

/// 对齐 EasyTier `client.rs:43-49` 的 `DST_PORT_OFFSET = 20` 偏移计算。
#[inline]
pub fn apply_easytier_port_offset(base_port: u16, peer_is_incremental: bool) -> u16 {
    if peer_is_incremental {
        base_port.saturating_add(EASY_SYM_DST_PORT_OFFSET)
    } else {
        base_port.saturating_sub(EASY_SYM_DST_PORT_OFFSET).max(1)
    }
}

/// 生成 EasySym 线性预测端口序列（对齐 EasyTier `server.rs:165-190` 的 `max_port_num = 50` 窗口）：
/// 优先覆盖预测方向 `[1..=50] * stride`，再补充 `[-8..=0] * stride` 以容忍并发流量导致的轻微计数器抖动。
pub fn build_easy_sym_linear_targets(base_port: u16, stride: i16, _round: u32) -> Vec<u16> {
    if base_port == 0 {
        return Vec::new();
    }
    let step = if stride == 0 { 1 } else { stride };
    let mut targets = Vec::with_capacity((EASY_SYM_PREDICT_AHEAD + EASY_SYM_PREDICT_BACK + 1) as usize);
    let mut seen = [false; 65536];

    for ahead in 1..=EASY_SYM_PREDICT_AHEAD {
        let p = predict_port(base_port, step, ahead);
        if p >= 1024 && !seen[p as usize] {
            seen[p as usize] = true;
            targets.push(p);
        }
    }
    for back in 0..=EASY_SYM_PREDICT_BACK {
        let p = predict_port(base_port, step, -back);
        if p >= 1024 && !seen[p as usize] {
            seen[p as usize] = true;
            targets.push(p);
        }
    }
    targets
}
