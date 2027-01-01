//! 裁剪版 libjuice（-DNO_SERVER, MPL-2.0）安全 Rust 封装。
//!
//! 设计原则：
//! - 所有对端复用 libjuice 的 `JUICE_CONCURRENCY_MODE_POLL` 单线程轮询，即使 50 人 Mesh 也不会线程爆炸；
//! - C 回调绝不直接回调 JVM，所有事件（状态变更、本地 Candidate、收到加密 UDP 包）写入受限队列供 Java 拉取；
//! - 严禁向对端发送超过 2048 字节的报文（实际协议上限 1536B + 加密头）。

use std::collections::{HashMap, VecDeque};
use std::ffi::{c_char, c_void, CStr, CString};
use std::ptr;
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::{Arc, Mutex, OnceLock};

pub const JUICE_STATE_DISCONNECTED: i32 = 0;
pub const JUICE_STATE_GATHERING: i32 = 1;
pub const JUICE_STATE_CONNECTING: i32 = 2;
pub const JUICE_STATE_CONNECTED: i32 = 3;
pub const JUICE_STATE_COMPLETED: i32 = 4;
pub const JUICE_STATE_FAILED: i32 = 5;

const MAX_EVENT_QUEUE: usize = 256;
const MAX_PACKET_LEN: usize = 2048;

#[repr(C)]
struct JuiceAgent {
    _private: [u8; 0],
}

#[repr(C)]
struct JuiceConfig {
    concurrency_mode: i32,
    stun_server_host: *const c_char,
    stun_server_port: u16,
    turn_servers: *mut c_void,
    turn_servers_count: i32,
    bind_address: *const c_char,
    local_port_range_begin: u16,
    local_port_range_end: u16,
    cb_state_changed: Option<extern "C" fn(*mut JuiceAgent, i32, *mut c_void)>,
    cb_candidate: Option<extern "C" fn(*mut JuiceAgent, *const c_char, *mut c_void)>,
    cb_gathering_done: Option<extern "C" fn(*mut JuiceAgent, *mut c_void)>,
    cb_recv: Option<extern "C" fn(*mut JuiceAgent, *const c_char, usize, *mut c_void)>,
    user_ptr: *mut c_void,
}

extern "C" {
    fn juice_create(config: *const JuiceConfig) -> *mut JuiceAgent;
    fn juice_destroy(agent: *mut JuiceAgent);
    fn juice_gather_candidates(agent: *mut JuiceAgent) -> i32;
    fn juice_get_local_description(agent: *mut JuiceAgent, buffer: *mut c_char, size: usize) -> i32;
    fn juice_set_remote_description(agent: *mut JuiceAgent, sdp: *const c_char) -> i32;
    fn juice_add_remote_candidate(agent: *mut JuiceAgent, sdp: *const c_char) -> i32;
    fn juice_set_remote_gathering_done(agent: *mut JuiceAgent) -> i32;
    fn juice_send(agent: *mut JuiceAgent, data: *const c_char, size: usize) -> i32;
    fn juice_get_state(agent: *mut JuiceAgent) -> i32;
}

#[derive(Debug, Clone)]
pub enum P2pEvent {
    StateChanged(i32),
    Candidate(String),
    GatheringDone,
    Data(Vec<u8>),
}

struct AgentInbox {
    events: Mutex<VecDeque<P2pEvent>>,
}

impl AgentInbox {
    fn push(&self, event: P2pEvent) {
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

    fn drain(&self, limit: usize) -> Vec<P2pEvent> {
        let Ok(mut q) = self.events.lock() else {
            return Vec::new();
        };
        let n = q.len().min(limit);
        q.drain(..n).collect()
    }
}

extern "C" fn on_state_changed(_agent: *mut JuiceAgent, state: i32, user_ptr: *mut c_void) {
    if user_ptr.is_null() {
        return;
    }
    let inbox = unsafe { &*(user_ptr as *const AgentInbox) };
    inbox.push(P2pEvent::StateChanged(state));
}

extern "C" fn on_candidate(_agent: *mut JuiceAgent, sdp: *const c_char, user_ptr: *mut c_void) {
    if user_ptr.is_null() || sdp.is_null() {
        return;
    }
    let inbox = unsafe { &*(user_ptr as *const AgentInbox) };
    if let Ok(text) = unsafe { CStr::from_ptr(sdp) }.to_str() {
        inbox.push(P2pEvent::Candidate(text.to_owned()));
    }
}

extern "C" fn on_gathering_done(_agent: *mut JuiceAgent, user_ptr: *mut c_void) {
    if user_ptr.is_null() {
        return;
    }
    let inbox = unsafe { &*(user_ptr as *const AgentInbox) };
    inbox.push(P2pEvent::GatheringDone);
}

extern "C" fn on_recv(_agent: *mut JuiceAgent, data: *const c_char, size: usize, user_ptr: *mut c_void) {
    if user_ptr.is_null() || data.is_null() || size == 0 || size > MAX_PACKET_LEN {
        return;
    }
    let inbox = unsafe { &*(user_ptr as *const AgentInbox) };
    let slice = unsafe { std::slice::from_raw_parts(data as *const u8, size) };
    inbox.push(P2pEvent::Data(slice.to_vec()));
}

struct ManagedAgent {
    raw: *mut JuiceAgent,
    // 保持 inbox 堆地址稳定，直到 juice_destroy 返回后才释放
    inbox: Arc<AgentInbox>,
    _stun_host: Option<CString>,
}

// libjuice 文档承诺 juice_agent_t 本身线程安全；Drop 时先 destroy 再释放 inbox
unsafe impl Send for ManagedAgent {}

impl Drop for ManagedAgent {
    fn drop(&mut self) {
        if !self.raw.is_null() {
            unsafe { juice_destroy(self.raw) };
            self.raw = ptr::null_mut();
        }
    }
}

static NEXT_ID: AtomicU64 = AtomicU64::new(1);
static AGENTS: OnceLock<Mutex<HashMap<u64, ManagedAgent>>> = OnceLock::new();

fn registry() -> &'static Mutex<HashMap<u64, ManagedAgent>> {
    AGENTS.get_or_init(|| Mutex::new(HashMap::new()))
}

pub fn create_agent(stun_host: Option<&str>, stun_port: u16) -> u64 {
    let stun_cstr = stun_host
        .filter(|h| !h.trim().is_empty())
        .and_then(|h| CString::new(h.trim()).ok());
    let inbox = Arc::new(AgentInbox {
        events: Mutex::new(VecDeque::new()),
    });
    let inbox_ptr = Arc::as_ptr(&inbox) as *mut c_void;

    let cfg = JuiceConfig {
        concurrency_mode: 0, // JUICE_CONCURRENCY_MODE_POLL（所有连接共享单线程）
        stun_server_host: stun_cstr.as_ref().map_or(ptr::null(), |s| s.as_ptr()),
        stun_server_port: if stun_cstr.is_some() { stun_port } else { 0 },
        turn_servers: ptr::null_mut(),
        turn_servers_count: 0,
        bind_address: ptr::null(),
        local_port_range_begin: 0,
        local_port_range_end: 0,
        cb_state_changed: Some(on_state_changed),
        cb_candidate: Some(on_candidate),
        cb_gathering_done: Some(on_gathering_done),
        cb_recv: Some(on_recv),
        user_ptr: inbox_ptr,
    };

    let raw = unsafe { juice_create(&cfg) };
    if raw.is_null() {
        return 0;
    }

    let id = NEXT_ID.fetch_add(1, Ordering::Relaxed);
    if let Ok(mut map) = registry().lock() {
        map.insert(
            id,
            ManagedAgent {
                raw,
                inbox,
                _stun_host: stun_cstr,
            },
        );
        id
    } else {
        unsafe { juice_destroy(raw) };
        0
    }
}

pub fn destroy_agent(id: u64) {
    let removed = registry().lock().ok().and_then(|mut map| map.remove(&id));
    drop(removed);
}

pub fn get_local_description(id: u64) -> Option<String> {
    let map = registry().lock().ok()?;
    let agent = map.get(&id)?;
    let mut buf = vec![0u8; 4096];
    let ret = unsafe { juice_get_local_description(agent.raw, buf.as_mut_ptr() as *mut c_char, buf.len()) };
    if ret != 0 {
        return None;
    }
    let cstr = unsafe { CStr::from_ptr(buf.as_ptr() as *const c_char) };
    cstr.to_str().ok().map(str::to_owned)
}

pub fn gather_candidates(id: u64) -> bool {
    let Ok(map) = registry().lock() else {
        return false;
    };
    let Some(agent) = map.get(&id) else {
        return false;
    };
    unsafe { juice_gather_candidates(agent.raw) == 0 }
}

pub fn set_remote_description(id: u64, sdp: &str) -> bool {
    let Ok(cstr) = CString::new(sdp) else {
        return false;
    };
    let Ok(map) = registry().lock() else {
        return false;
    };
    let Some(agent) = map.get(&id) else {
        return false;
    };
    unsafe { juice_set_remote_description(agent.raw, cstr.as_ptr()) == 0 }
}

pub fn add_remote_candidate(id: u64, candidate: &str) -> bool {
    let Ok(cstr) = CString::new(candidate) else {
        return false;
    };
    let Ok(map) = registry().lock() else {
        return false;
    };
    let Some(agent) = map.get(&id) else {
        return false;
    };
    unsafe { juice_add_remote_candidate(agent.raw, cstr.as_ptr()) == 0 }
}

pub fn set_remote_gathering_done(id: u64) -> bool {
    let Ok(map) = registry().lock() else {
        return false;
    };
    let Some(agent) = map.get(&id) else {
        return false;
    };
    unsafe { juice_set_remote_gathering_done(agent.raw) == 0 }
}

pub fn send(id: u64, data: &[u8]) -> bool {
    if data.is_empty() || data.len() > MAX_PACKET_LEN {
        return false;
    }
    let Ok(map) = registry().lock() else {
        return false;
    };
    let Some(agent) = map.get(&id) else {
        return false;
    };
    unsafe { juice_send(agent.raw, data.as_ptr() as *const c_char, data.len()) == 0 }
}

pub fn state(id: u64) -> i32 {
    let Ok(map) = registry().lock() else {
        return JUICE_STATE_FAILED;
    };
    let Some(agent) = map.get(&id) else {
        return JUICE_STATE_DISCONNECTED;
    };
    unsafe { juice_get_state(agent.raw) }
}

pub fn drain_events(id: u64, limit: usize) -> Vec<P2pEvent> {
    let inbox = registry()
        .lock()
        .ok()
        .and_then(|map| map.get(&id).map(|a| Arc::clone(&a.inbox)));
    inbox.map_or_else(Vec::new, |i| i.drain(limit))
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::time::{Duration, Instant};

    #[test]
    fn libjuice_loopback_connects_and_exchanges_payload() {
        let a = create_agent(None, 0);
        let b = create_agent(None, 0);
        assert!(a > 0 && b > 0);

        let sdp_a = get_local_description(a).expect("sdp a");
        let sdp_b = get_local_description(b).expect("sdp b");
        assert!(set_remote_description(a, &sdp_b));
        assert!(set_remote_description(b, &sdp_a));
        assert!(gather_candidates(a));
        assert!(gather_candidates(b));

        let deadline = Instant::now() + Duration::from_secs(6);
        let mut a_connected = false;
        let mut b_connected = false;
        let mut sent = false;
        let mut received = Vec::new();
        let payload = b"mmdskin-ice-loopback-ok";

        while Instant::now() < deadline && received.is_empty() {
            for ev in drain_events(a, 64) {
                match ev {
                    P2pEvent::Candidate(c) => {
                        let _ = add_remote_candidate(b, &c);
                    }
                    P2pEvent::GatheringDone => {
                        let _ = set_remote_gathering_done(b);
                    }
                    P2pEvent::StateChanged(s) => {
                        if s == JUICE_STATE_CONNECTED || s == JUICE_STATE_COMPLETED {
                            a_connected = true;
                        }
                    }
                    P2pEvent::Data(_) => {}
                }
            }
            for ev in drain_events(b, 64) {
                match ev {
                    P2pEvent::Candidate(c) => {
                        let _ = add_remote_candidate(a, &c);
                    }
                    P2pEvent::GatheringDone => {
                        let _ = set_remote_gathering_done(a);
                    }
                    P2pEvent::StateChanged(s) => {
                        if s == JUICE_STATE_CONNECTED || s == JUICE_STATE_COMPLETED {
                            b_connected = true;
                        }
                    }
                    P2pEvent::Data(d) => {
                        received = d;
                    }
                }
            }
            if a_connected && b_connected && !sent {
                sent = send(a, payload);
            }
            std::thread::sleep(Duration::from_millis(15));
        }

        destroy_agent(a);
        destroy_agent(b);

        assert!(a_connected && b_connected, "ICE loopback did not connect (a={a_connected}, b={b_connected})");
        assert_eq!(received.as_slice(), payload);
    }
}
