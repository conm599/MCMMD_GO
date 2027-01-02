//! 轻量纯 `std` TCP 同时打开（Simultaneous Open）与帧化认证回落通道。
//!
//! - 仅在 UDP 未连通（严格防火墙屏蔽 UDP 或双端 HardSym）时作为兜底直连路径启用，优先级严格低于 UDP；
//! - 同一端口复用监听与主动外拨（`SO_REUSEADDR` + Unix `SO_REUSEPORT`），支持 RFC 793 TCP Simultaneous Open；
//! - 建连后必须先通过 `ETPH` HMAC-SHA1 + CRC32 双向校验才能晋升为可用通道，杜绝公网端口扫描误触发；
//! - 传输采用 `[len: u16 BE][payload: len]` 原子帧封装与有界非阻塞发送队列，对上层 Java/JNI 完全透明。

use std::collections::VecDeque;
use std::io::{self, Read, Write};
use std::net::{IpAddr, SocketAddr, TcpListener, TcpStream};
use std::sync::{Arc, Mutex};

use super::MAX_PACKET_LEN;

const MAX_TCP_TX_QUEUE: usize = 64 * 1024;
const MAX_TCP_RX_BUF: usize = MAX_PACKET_LEN * 4;

/// 可跨线程安全发送原子长度前缀帧的 TCP 写入端句柄。
pub struct TcpSharedWriter {
    inner: Mutex<TcpWriteState>,
}

struct TcpWriteState {
    stream: TcpStream,
    pending: VecDeque<u8>,
}

impl TcpSharedWriter {
    pub fn new(stream: TcpStream) -> Self {
        Self {
            inner: Mutex::new(TcpWriteState {
                stream,
                pending: VecDeque::new(),
            }),
        }
    }

    /// 原子提交一帧；若队列将超限则整帧拒绝（返回 `false` 以便上层平滑回落中转），永不截断半帧。
    pub fn send_frame(&self, payload: &[u8]) -> bool {
        if payload.is_empty() || payload.len() > MAX_PACKET_LEN || payload.len() > u16::MAX as usize {
            return false;
        }
        let Ok(mut guard) = self.inner.lock() else {
            return false;
        };
        let total = 2 + payload.len();
        if guard.pending.len() + total > MAX_TCP_TX_QUEUE {
            return false;
        }
        let header = (payload.len() as u16).to_be_bytes();
        if guard.pending.is_empty() {
            let mut frame = Vec::with_capacity(total);
            frame.extend_from_slice(&header);
            frame.extend_from_slice(payload);
            match guard.stream.write(&frame) {
                Ok(n) if n == frame.len() => return true,
                Ok(n) => {
                    guard.pending.extend(&frame[n..]);
                    return true;
                }
                Err(e) if e.kind() == io::ErrorKind::WouldBlock || e.kind() == io::ErrorKind::Interrupted => {
                    guard.pending.extend(&frame);
                    return true;
                }
                Err(_) => return false,
            }
        }
        guard.pending.extend(&header);
        guard.pending.extend(payload);
        flush_locked(&mut guard)
    }

    /// 由后台轮询线程调用，尽可能刷出待发送字节。
    pub fn flush(&self) -> bool {
        let Ok(mut guard) = self.inner.lock() else {
            return false;
        };
        flush_locked(&mut guard)
    }
}

fn flush_locked(state: &mut TcpWriteState) -> bool {
    while !state.pending.is_empty() {
        let (first, _) = state.pending.as_slices();
        if first.is_empty() {
            state.pending.make_contiguous();
            continue;
        }
        match state.stream.write(first) {
            Ok(0) => return false,
            Ok(n) => {
                state.pending.drain(..n);
            }
            Err(e) if e.kind() == io::ErrorKind::WouldBlock || e.kind() == io::ErrorKind::Interrupted => {
                return true;
            }
            Err(_) => return false,
        }
    }
    true
}

/// 单条非阻塞帧化 TCP 连接（轮询线程独占读端，写入端经 `Arc<TcpSharedWriter>` 共享）。
pub struct TcpFramedConn {
    pub reader: TcpStream,
    pub writer: Arc<TcpSharedWriter>,
    pub remote: SocketAddr,
    pub authed: bool,
    pub auth_sent: bool,
    rx_buf: Vec<u8>,
}

impl TcpFramedConn {
    pub fn from_stream(stream: TcpStream, remote: SocketAddr) -> io::Result<Self> {
        stream.set_nonblocking(true)?;
        let _ = stream.set_nodelay(true);
        let write_clone = stream.try_clone()?;
        Ok(Self {
            reader: stream,
            writer: Arc::new(TcpSharedWriter::new(write_clone)),
            remote,
            authed: false,
            auth_sent: false,
            rx_buf: Vec::with_capacity(512),
        })
    }

    /// 非阻塞读取并拆出所有完整帧；对端断开或协议非法时返回 `Err`。
    pub fn read_frames(&mut self, out: &mut Vec<Vec<u8>>) -> io::Result<()> {
        let mut chunk = [0u8; 2048];
        loop {
            match self.reader.read(&mut chunk) {
                Ok(0) => {
                    return Err(io::Error::new(
                        io::ErrorKind::UnexpectedEof,
                        "tcp peer closed",
                    ));
                }
                Ok(n) => {
                    if self.rx_buf.len() + n > MAX_TCP_RX_BUF {
                        return Err(io::Error::new(
                            io::ErrorKind::InvalidData,
                            "tcp rx buffer overflow",
                        ));
                    }
                    self.rx_buf.extend_from_slice(&chunk[..n]);
                }
                Err(e) if e.kind() == io::ErrorKind::WouldBlock || e.kind() == io::ErrorKind::Interrupted => {
                    break;
                }
                Err(e) => return Err(e),
            }
        }

        let mut consumed = 0usize;
        while self.rx_buf.len() - consumed >= 2 {
            let frame_len =
                u16::from_be_bytes([self.rx_buf[consumed], self.rx_buf[consumed + 1]]) as usize;
            if frame_len == 0 || frame_len > MAX_PACKET_LEN {
                return Err(io::Error::new(
                    io::ErrorKind::InvalidData,
                    "invalid tcp frame length",
                ));
            }
            if self.rx_buf.len() - consumed < 2 + frame_len {
                break;
            }
            let start = consumed + 2;
            let end = start + frame_len;
            out.push(self.rx_buf[start..end].to_vec());
            consumed = end;
        }
        if consumed > 0 {
            self.rx_buf.drain(..consumed);
        }
        Ok(())
    }
}

/// 正在进行的非阻塞 TCP 外拨（含 Simultaneous Open）尝试。
pub struct PendingTcpDial {
    pub stream: TcpStream,
    pub remote: SocketAddr,
}

impl PendingTcpDial {
    /// 轮询外拨结果：`Ok(Some(stream))` 表示已建连，`Ok(None)` 表示握手仍在进行，`Err` 表示失败。
    pub fn poll(self) -> Result<Result<TcpStream, Self>, io::Error> {
        if let Ok(Some(err)) = self.stream.take_error() {
            return Err(err);
        }
        match self.stream.peer_addr() {
            Ok(_) => Ok(Ok(self.stream)),
            Err(e) if e.kind() == io::ErrorKind::NotConnected => Ok(Err(self)),
            Err(e) => Err(e),
        }
    }
}

/// 绑定支持地址/端口复用的非阻塞 TCP 监听器，使主动 `connect` 能复用同一本地端口以支持同时打开。
pub fn bind_reusable_tcp_listener(bind_addr: SocketAddr) -> io::Result<TcpListener> {
    #[cfg(any(target_os = "linux", target_os = "android", target_os = "macos"))]
    {
        if let Ok(l) = unix_sock::bind_reusable_listener(bind_addr) {
            return Ok(l);
        }
    }
    #[cfg(target_os = "windows")]
    {
        if let Ok(l) = win_sock::bind_reusable_listener(bind_addr) {
            return Ok(l);
        }
    }
    let listener = TcpListener::bind(bind_addr)?;
    listener.set_nonblocking(true)?;
    Ok(listener)
}

/// 从指定本地复用端口非阻塞拨号到 `remote`（真正启用 TCP Simultaneous Open）。
/// 若平台不支持端口复用（或地址族不匹配），自动退回普通非阻塞 `TcpStream::connect`。
pub fn dial_reusable_nonblocking(local_bind: SocketAddr, remote: SocketAddr) -> io::Result<PendingTcpDial> {
    let same_fam = matches!(
        (local_bind.ip(), remote.ip()),
        (IpAddr::V4(_), IpAddr::V4(_)) | (IpAddr::V6(_), IpAddr::V6(_))
    );
    if !same_fam {
        return Err(io::Error::new(
            io::ErrorKind::InvalidInput,
            "tcp address family mismatch",
        ));
    }

    #[cfg(any(target_os = "linux", target_os = "android", target_os = "macos"))]
    {
        let stream = unix_sock::bind_reuse_connect_nonblocking(local_bind, remote)?;
        return Ok(PendingTcpDial { stream, remote });
    }
    #[cfg(target_os = "windows")]
    {
        let stream = win_sock::bind_reuse_connect_nonblocking(local_bind, remote)?;
        return Ok(PendingTcpDial { stream, remote });
    }
    #[cfg(not(any(
        target_os = "linux",
        target_os = "android",
        target_os = "macos",
        target_os = "windows"
    )))]
    {
        let _ = local_bind;
        let stream = TcpStream::connect(remote)?;
        stream.set_nonblocking(true)?;
        Ok(PendingTcpDial { stream, remote })
    }
}

#[cfg(any(target_os = "linux", target_os = "android", target_os = "macos"))]
mod unix_sock {
    use std::io;
    use std::mem::{size_of, zeroed};
    use std::net::{SocketAddr, TcpListener, TcpStream};
    use std::os::raw::{c_int, c_void};
    use std::os::unix::io::FromRawFd;

    #[cfg(any(target_os = "linux", target_os = "android"))]
    const AF_INET: c_int = 2;
    #[cfg(any(target_os = "linux", target_os = "android"))]
    const AF_INET6: c_int = 10;
    #[cfg(any(target_os = "linux", target_os = "android"))]
    const SOCK_STREAM: c_int = 1;
    #[cfg(any(target_os = "linux", target_os = "android"))]
    const SOL_SOCKET: c_int = 1;
    #[cfg(any(target_os = "linux", target_os = "android"))]
    const SO_REUSEADDR: c_int = 2;
    #[cfg(any(target_os = "linux", target_os = "android"))]
    const SO_REUSEPORT: c_int = 15;
    #[cfg(any(target_os = "linux", target_os = "android"))]
    const F_GETFL: c_int = 3;
    #[cfg(any(target_os = "linux", target_os = "android"))]
    const F_SETFL: c_int = 4;
    #[cfg(any(target_os = "linux", target_os = "android"))]
    const O_NONBLOCK: c_int = 0x800;
    #[cfg(any(target_os = "linux", target_os = "android"))]
    const SOCK_CLOEXEC: c_int = 0x80000;
    #[cfg(any(target_os = "linux", target_os = "android"))]
    const EINPROGRESS: i32 = 115;

    #[cfg(target_os = "macos")]
    const AF_INET: c_int = 2;
    #[cfg(target_os = "macos")]
    const AF_INET6: c_int = 30;
    #[cfg(target_os = "macos")]
    const SOCK_STREAM: c_int = 1;
    #[cfg(target_os = "macos")]
    const SOL_SOCKET: c_int = 0xFFFF;
    #[cfg(target_os = "macos")]
    const SO_REUSEADDR: c_int = 0x0004;
    #[cfg(target_os = "macos")]
    const SO_REUSEPORT: c_int = 0x0200;
    #[cfg(target_os = "macos")]
    const F_GETFL: c_int = 3;
    #[cfg(target_os = "macos")]
    const F_SETFL: c_int = 4;
    #[cfg(target_os = "macos")]
    const O_NONBLOCK: c_int = 0x0004;
    #[cfg(target_os = "macos")]
    const SOCK_CLOEXEC: c_int = 0;
    #[cfg(target_os = "macos")]
    const EINPROGRESS: i32 = 36;

    #[cfg(any(target_os = "linux", target_os = "android"))]
    #[repr(C)]
    struct SockAddrIn {
        sin_family: u16,
        sin_port: u16,
        sin_addr: u32,
        sin_zero: [u8; 8],
    }

    #[cfg(target_os = "macos")]
    #[repr(C)]
    struct SockAddrIn {
        sin_len: u8,
        sin_family: u8,
        sin_port: u16,
        sin_addr: u32,
        sin_zero: [u8; 8],
    }

    #[cfg(any(target_os = "linux", target_os = "android"))]
    #[repr(C)]
    struct SockAddrIn6 {
        sin6_family: u16,
        sin6_port: u16,
        sin6_flowinfo: u32,
        sin6_addr: [u8; 16],
        sin6_scope_id: u32,
    }

    #[cfg(target_os = "macos")]
    #[repr(C)]
    struct SockAddrIn6 {
        sin6_len: u8,
        sin6_family: u8,
        sin6_port: u16,
        sin6_flowinfo: u32,
        sin6_addr: [u8; 16],
        sin6_scope_id: u32,
    }

    extern "C" {
        fn socket(domain: c_int, ty: c_int, protocol: c_int) -> c_int;
        fn setsockopt(
            sockfd: c_int,
            level: c_int,
            optname: c_int,
            optval: *const c_void,
            optlen: u32,
        ) -> c_int;
        fn bind(sockfd: c_int, addr: *const c_void, addrlen: u32) -> c_int;
        fn listen(sockfd: c_int, backlog: c_int) -> c_int;
        fn connect(sockfd: c_int, addr: *const c_void, addrlen: u32) -> c_int;
        fn fcntl(fd: c_int, cmd: c_int, ...) -> c_int;
        fn close(fd: c_int) -> c_int;
    }

    fn make_raw_sockaddr(addr: SocketAddr) -> (RawAddr, u32) {
        match addr {
            SocketAddr::V4(v4) => {
                // SAFETY: all-zero representation is valid for `SockAddrIn`.
                let mut sa: SockAddrIn = unsafe { zeroed() };
                #[cfg(target_os = "macos")]
                {
                    sa.sin_len = size_of::<SockAddrIn>() as u8;
                    sa.sin_family = AF_INET as u8;
                }
                #[cfg(any(target_os = "linux", target_os = "android"))]
                {
                    sa.sin_family = AF_INET as u16;
                }
                sa.sin_port = v4.port().to_be();
                sa.sin_addr = u32::from_ne_bytes(v4.ip().octets());
                (RawAddr::V4(sa), size_of::<SockAddrIn>() as u32)
            }
            SocketAddr::V6(v6) => {
                // SAFETY: all-zero representation is valid for `SockAddrIn6`.
                let mut sa: SockAddrIn6 = unsafe { zeroed() };
                #[cfg(target_os = "macos")]
                {
                    sa.sin6_len = size_of::<SockAddrIn6>() as u8;
                    sa.sin6_family = AF_INET6 as u8;
                }
                #[cfg(any(target_os = "linux", target_os = "android"))]
                {
                    sa.sin6_family = AF_INET6 as u16;
                }
                sa.sin6_port = v6.port().to_be();
                sa.sin6_flowinfo = v6.flowinfo();
                sa.sin6_addr = v6.ip().octets();
                sa.sin6_scope_id = v6.scope_id();
                (RawAddr::V6(sa), size_of::<SockAddrIn6>() as u32)
            }
        }
    }

    enum RawAddr {
        V4(SockAddrIn),
        V6(SockAddrIn6),
    }

    impl RawAddr {
        fn as_ptr(&self) -> *const c_void {
            match self {
                RawAddr::V4(sa) => sa as *const SockAddrIn as *const c_void,
                RawAddr::V6(sa) => sa as *const SockAddrIn6 as *const c_void,
            }
        }
    }

    fn create_reusable_nonblocking_fd(local_bind: SocketAddr) -> io::Result<c_int> {
        let domain = if local_bind.is_ipv4() { AF_INET } else { AF_INET6 };
        // SAFETY: creating a plain TCP socket descriptor with no aliasing invariants.
        let fd = unsafe { socket(domain, SOCK_STREAM | SOCK_CLOEXEC, 0) };
        if fd < 0 {
            return Err(io::Error::last_os_error());
        }
        let one: c_int = 1;
        // SAFETY: `fd` is open and `one` outlives the `setsockopt` calls.
        unsafe {
            setsockopt(
                fd,
                SOL_SOCKET,
                SO_REUSEADDR,
                &one as *const c_int as *const c_void,
                size_of::<c_int>() as u32,
            );
            let _ = setsockopt(
                fd,
                SOL_SOCKET,
                SO_REUSEPORT,
                &one as *const c_int as *const c_void,
                size_of::<c_int>() as u32,
            );
            let flags = fcntl(fd, F_GETFL);
            if flags >= 0 {
                let _ = fcntl(fd, F_SETFL, flags | O_NONBLOCK);
            }
        }

        let (raw, len) = make_raw_sockaddr(local_bind);
        // SAFETY: `raw.as_ptr()` points to a validly initialized `sockaddr_in`/`sockaddr_in6` of size `len`.
        if unsafe { bind(fd, raw.as_ptr(), len) } < 0 {
            let err = io::Error::last_os_error();
            unsafe {
                close(fd);
            }
            return Err(err);
        }
        Ok(fd)
    }

    pub fn bind_reusable_listener(local_bind: SocketAddr) -> io::Result<TcpListener> {
        let fd = create_reusable_nonblocking_fd(local_bind)?;
        // SAFETY: `fd` is a valid bound socket owned solely by this function.
        if unsafe { listen(fd, 8) } < 0 {
            let err = io::Error::last_os_error();
            unsafe {
                close(fd);
            }
            return Err(err);
        }
        // SAFETY: ownership of `fd` transfers exclusively to `TcpListener`.
        Ok(unsafe { TcpListener::from_raw_fd(fd) })
    }

    pub fn bind_reuse_connect_nonblocking(
        local_bind: SocketAddr,
        remote: SocketAddr,
    ) -> io::Result<TcpStream> {
        let fd = create_reusable_nonblocking_fd(local_bind)?;
        let (raw, len) = make_raw_sockaddr(remote);
        // SAFETY: `fd` is valid and non-blocking; `raw` is initialized for size `len`.
        let rc = unsafe { connect(fd, raw.as_ptr(), len) };
        if rc < 0 {
            let err = io::Error::last_os_error();
            let raw_errno = err.raw_os_error().unwrap_or(0);
            if raw_errno != EINPROGRESS && err.kind() != io::ErrorKind::WouldBlock {
                unsafe {
                    close(fd);
                }
                return Err(err);
            }
        }
        // SAFETY: ownership of `fd` transfers exclusively to `TcpStream`.
        Ok(unsafe { TcpStream::from_raw_fd(fd) })
    }
}

#[cfg(target_os = "windows")]
mod win_sock {
    use std::io;
    use std::mem::{size_of, zeroed};
    use std::net::{SocketAddr, TcpListener, TcpStream};
    use std::os::raw::{c_int, c_ulong, c_void};
    use std::os::windows::io::FromRawSocket;

    type RawSocket = usize;
    const INVALID_SOCKET: RawSocket = !0usize;
    const AF_INET: c_int = 2;
    const AF_INET6: c_int = 23;
    const SOCK_STREAM: c_int = 1;
    const SOL_SOCKET: c_int = 0xFFFF;
    const SO_REUSEADDR: c_int = 4;
    const FIONBIO: c_int = 0x8004_667Eu32 as c_int;
    const WSAEWOULDBLOCK: i32 = 10035;

    #[repr(C)]
    struct SockAddrIn {
        sin_family: u16,
        sin_port: u16,
        sin_addr: u32,
        sin_zero: [u8; 8],
    }

    #[repr(C)]
    struct SockAddrIn6 {
        sin6_family: u16,
        sin6_port: u16,
        sin6_flowinfo: u32,
        sin6_addr: [u8; 16],
        sin6_scope_id: u32,
    }

    enum RawAddr {
        V4(SockAddrIn),
        V6(SockAddrIn6),
    }

    impl RawAddr {
        fn as_ptr(&self) -> *const c_void {
            match self {
                RawAddr::V4(sa) => sa as *const SockAddrIn as *const c_void,
                RawAddr::V6(sa) => sa as *const SockAddrIn6 as *const c_void,
            }
        }
    }

    extern "system" {
        fn socket(af: c_int, ty: c_int, protocol: c_int) -> RawSocket;
        fn setsockopt(
            s: RawSocket,
            level: c_int,
            optname: c_int,
            optval: *const c_void,
            optlen: c_int,
        ) -> c_int;
        fn ioctlsocket(s: RawSocket, cmd: c_int, argp: *mut c_ulong) -> c_int;
        fn bind(s: RawSocket, name: *const c_void, namelen: c_int) -> c_int;
        fn listen(s: RawSocket, backlog: c_int) -> c_int;
        fn connect(s: RawSocket, name: *const c_void, namelen: c_int) -> c_int;
        fn closesocket(s: RawSocket) -> c_int;
    }

    fn make_raw_sockaddr(addr: SocketAddr) -> (RawAddr, c_int) {
        match addr {
            SocketAddr::V4(v4) => {
                // SAFETY: all-zero representation is valid for `SockAddrIn`.
                let mut sa: SockAddrIn = unsafe { zeroed() };
                sa.sin_family = AF_INET as u16;
                sa.sin_port = v4.port().to_be();
                sa.sin_addr = u32::from_ne_bytes(v4.ip().octets());
                (RawAddr::V4(sa), size_of::<SockAddrIn>() as c_int)
            }
            SocketAddr::V6(v6) => {
                // SAFETY: all-zero representation is valid for `SockAddrIn6`.
                let mut sa: SockAddrIn6 = unsafe { zeroed() };
                sa.sin6_family = AF_INET6 as u16;
                sa.sin6_port = v6.port().to_be();
                sa.sin6_flowinfo = v6.flowinfo();
                sa.sin6_addr = v6.ip().octets();
                sa.sin6_scope_id = v6.scope_id();
                (RawAddr::V6(sa), size_of::<SockAddrIn6>() as c_int)
            }
        }
    }

    fn create_reusable_nonblocking_sock(local_bind: SocketAddr) -> io::Result<RawSocket> {
        let af = if local_bind.is_ipv4() { AF_INET } else { AF_INET6 };
        // SAFETY: creating a plain TCP socket; `std` has already called WSAStartup for Rust networking.
        let s = unsafe { socket(af, SOCK_STREAM, 0) };
        if s == INVALID_SOCKET {
            return Err(io::Error::last_os_error());
        }
        let one: c_int = 1;
        let mut nonblock: c_ulong = 1;
        // SAFETY: `s` is valid and pointers outlive the WinSock calls.
        unsafe {
            setsockopt(
                s,
                SOL_SOCKET,
                SO_REUSEADDR,
                &one as *const c_int as *const c_void,
                size_of::<c_int>() as c_int,
            );
            ioctlsocket(s, FIONBIO, &mut nonblock);
        }
        let (raw, len) = make_raw_sockaddr(local_bind);
        // SAFETY: `raw` is properly initialized for `len`.
        if unsafe { bind(s, raw.as_ptr(), len) } != 0 {
            let err = io::Error::last_os_error();
            unsafe {
                closesocket(s);
            }
            return Err(err);
        }
        Ok(s)
    }

    pub fn bind_reusable_listener(local_bind: SocketAddr) -> io::Result<TcpListener> {
        let s = create_reusable_nonblocking_sock(local_bind)?;
        // SAFETY: `s` is bound and exclusively owned.
        if unsafe { listen(s, 8) } != 0 {
            let err = io::Error::last_os_error();
            unsafe {
                closesocket(s);
            }
            return Err(err);
        }
        // SAFETY: ownership transfers to `TcpListener`.
        Ok(unsafe { TcpListener::from_raw_socket(s as u64) })
    }

    pub fn bind_reuse_connect_nonblocking(
        local_bind: SocketAddr,
        remote: SocketAddr,
    ) -> io::Result<TcpStream> {
        let s = create_reusable_nonblocking_sock(local_bind)?;
        let (raw, len) = make_raw_sockaddr(remote);
        // SAFETY: `s` is valid and non-blocking; `raw` is initialized for `len`.
        let rc = unsafe { connect(s, raw.as_ptr(), len) };
        if rc != 0 {
            let err = io::Error::last_os_error();
            if err.raw_os_error() != Some(WSAEWOULDBLOCK) && err.kind() != io::ErrorKind::WouldBlock {
                unsafe {
                    closesocket(s);
                }
                return Err(err);
            }
        }
        // SAFETY: ownership transfers to `TcpStream`.
        Ok(unsafe { TcpStream::from_raw_socket(s as u64) })
    }
}
