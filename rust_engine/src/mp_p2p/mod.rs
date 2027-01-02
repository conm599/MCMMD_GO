//! 纯 Rust P2P 穿透引擎（完全替代原裁剪版 `libjuice` C 实现）。
//!
//! 架构特点：
//! - **零 C 代码 / 零重型异步依赖**：仅依赖 `std` 标准库，彻底移除 `deps/libjuice` 与 `build.rs` C 编译配置；
//! - **双轨并存提升穿透率**：同时运行标准 RFC 8445 ICE/STUN（兼容旧版 `libjuice` 客户端）与借鉴自
//!   EasyTier 的增强型打洞算法（Observed-Source 反射、按出口 NAT 分类、LAN 发夹弯规避、
//!   `BothEasySym` 中点预测 socket 数组、`SymToCone` 线性步长 + 全周期 LCG 端口喷洒、
//!   启动前即时刷新 `base_port`、轻量 UPnP IGD / NAT-PMP 端口映射、以及 TCP 同时打开回落通道）；
//! - **单线程共享轮询**：50 人 Mesh 共用 1 个非阻塞 UDP/TCP 后台线程（另加 1 个惰性端口映射守护线程），
//!   事件写入受限队列供 JNI 拉取，上层接口完全兼容。

pub mod addr;
pub mod crypto;
pub mod easytier;
pub mod engine;
pub mod ice;
pub mod port_mapping;
pub mod stun;
pub mod tcp_punch;

#[cfg(test)]
mod tests;

use std::collections::HashMap;
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::mpsc;
use std::sync::{Arc, Mutex, OnceLock};

use engine::{engine_tx, parse_remote_candidate, parse_remote_description, AgentOptions, AgentShared, EngineCommand};
use ice::{parse_tcp_candidate_sdp, IceDescription};

pub const JUICE_STATE_DISCONNECTED: i32 = 0;
pub const JUICE_STATE_GATHERING: i32 = 1;
pub const JUICE_STATE_CONNECTING: i32 = 2;
pub const JUICE_STATE_CONNECTED: i32 = 3;
pub const JUICE_STATE_COMPLETED: i32 = 4;
pub const JUICE_STATE_FAILED: i32 = 5;

pub const MAX_EVENT_QUEUE: usize = 256;
pub const MAX_PACKET_LEN: usize = 2048;

#[derive(Debug, Clone)]
pub enum P2pEvent {
    StateChanged(i32),
    Candidate(String),
    GatheringDone,
    Data(Vec<u8>),
}

static NEXT_ID: AtomicU64 = AtomicU64::new(1);
static AGENTS: OnceLock<Mutex<HashMap<u64, Arc<AgentShared>>>> = OnceLock::new();

fn registry() -> &'static Mutex<HashMap<u64, Arc<AgentShared>>> {
    AGENTS.get_or_init(|| Mutex::new(HashMap::new()))
}

pub(crate) fn create_agent_with_options(opts: AgentOptions) -> u64 {
    let local_desc = IceDescription::new_local();
    let initial_sdp = local_desc.generate_sdp();
    let shared = Arc::new(AgentShared::new(initial_sdp));
    let id = NEXT_ID.fetch_add(1, Ordering::Relaxed);

    if let Ok(mut map) = registry().lock() {
        map.insert(id, Arc::clone(&shared));
    } else {
        return 0;
    }

    if engine_tx()
        .send(EngineCommand::Create {
            id,
            opts,
            local_desc,
            shared,
        })
        .is_err()
    {
        if let Ok(mut map) = registry().lock() {
            map.remove(&id);
        }
        return 0;
    }
    id
}

pub fn create_agent(stun_host: Option<&str>, stun_port: u16) -> u64 {
    create_agent_with_options(AgentOptions::production(stun_host, stun_port))
}

/// 使用多个 STUN 服务器创建 Agent（对齐 EasyTier `stun/client.rs`：单 socket 访问 ≥2 个不同 STUN 源即可精确区分 Cone / Symmetric）。
pub fn create_agent_with_stuns(stuns: &[(&str, u16)]) -> u64 {
    let mut cleaned: Vec<(String, u16)> = stuns
        .iter()
        .filter_map(|(h, p)| {
            let t = h.trim();
            if t.is_empty() || *p == 0 {
                None
            } else {
                Some((t.to_owned(), *p))
            }
        })
        .collect();
    if cleaned.is_empty() {
        return create_agent(None, 0);
    }
    let (primary_host, primary_port) = cleaned.remove(0);
    let mut opts = AgentOptions::production(Some(&primary_host), primary_port);
    opts.extra_stun_servers = cleaned;
    create_agent_with_options(opts)
}

pub fn destroy_agent(id: u64) {
    let removed = registry().lock().ok().and_then(|mut map| map.remove(&id));
    if let Some(shared) = removed {
        shared.destroyed.store(true, Ordering::Release);
        let (ack_tx, ack_rx) = mpsc::channel();
        if engine_tx()
            .send(EngineCommand::Destroy { id, ack: ack_tx })
            .is_ok()
        {
            let _ = ack_rx.recv();
        }
    }
}

pub fn get_local_description(id: u64) -> Option<String> {
    let shared = registry().lock().ok()?.get(&id).cloned()?;
    shared.local_sdp.lock().ok().map(|s| s.clone())
}

pub fn gather_candidates(id: u64) -> bool {
    let exists = registry()
        .lock()
        .ok()
        .is_some_and(|map| map.contains_key(&id));
    if !exists {
        return false;
    }
    engine_tx().send(EngineCommand::Gather { id }).is_ok()
}

pub fn set_remote_description(id: u64, sdp: &str) -> bool {
    let Some(desc) = parse_remote_description(sdp) else {
        return false;
    };
    let exists = registry()
        .lock()
        .ok()
        .is_some_and(|map| map.contains_key(&id));
    if !exists {
        return false;
    }
    let (ack_tx, ack_rx) = mpsc::channel();
    if engine_tx()
        .send(EngineCommand::SetRemoteDesc {
            id,
            desc,
            ack: ack_tx,
        })
        .is_err()
    {
        return false;
    }
    ack_rx.recv().unwrap_or(false)
}

pub fn add_remote_candidate(id: u64, candidate: &str) -> bool {
    let exists = registry()
        .lock()
        .ok()
        .is_some_and(|map| map.contains_key(&id));
    if !exists {
        return false;
    }
    if let Some((cand_type, addr)) = parse_tcp_candidate_sdp(candidate) {
        let (ack_tx, ack_rx) = mpsc::channel();
        if engine_tx()
            .send(EngineCommand::AddRemoteTcpCandidate {
                id,
                cand_type,
                addr,
                ack: ack_tx,
            })
            .is_err()
        {
            return false;
        }
        return ack_rx.recv().unwrap_or(false);
    }
    let Some(cand) = parse_remote_candidate(candidate) else {
        return false;
    };
    let (ack_tx, ack_rx) = mpsc::channel();
    if engine_tx()
        .send(EngineCommand::AddRemoteCandidate {
            id,
            cand,
            ack: ack_tx,
        })
        .is_err()
    {
        return false;
    }
    ack_rx.recv().unwrap_or(false)
}

pub fn set_remote_gathering_done(id: u64) -> bool {
    let exists = registry()
        .lock()
        .ok()
        .is_some_and(|map| map.contains_key(&id));
    if !exists {
        return false;
    }
    engine_tx()
        .send(EngineCommand::SetRemoteGatheringDone { id })
        .is_ok()
}

pub fn send(id: u64, data: &[u8]) -> bool {
    if data.is_empty() || data.len() > MAX_PACKET_LEN {
        return false;
    }
    let shared = registry()
        .lock()
        .ok()
        .and_then(|map| map.get(&id).cloned());
    shared.is_some_and(|s| s.send_direct(data))
}

pub fn state(id: u64) -> i32 {
    let Ok(map) = registry().lock() else {
        return JUICE_STATE_FAILED;
    };
    let Some(shared) = map.get(&id) else {
        return JUICE_STATE_DISCONNECTED;
    };
    shared.state.load(Ordering::Acquire)
}

pub fn drain_events(id: u64, limit: usize) -> Vec<P2pEvent> {
    let shared = registry()
        .lock()
        .ok()
        .and_then(|map| map.get(&id).cloned());
    shared.map_or_else(Vec::new, |s| s.inbox.drain(limit))
}
