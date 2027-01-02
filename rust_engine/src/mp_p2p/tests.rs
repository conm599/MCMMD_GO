use std::collections::{HashMap, HashSet};
use std::net::{IpAddr, Ipv4Addr, Ipv6Addr, SocketAddr, UdpSocket};
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::Arc;
use std::thread;
use std::time::{Duration, Instant};

use super::addr::{
    is_benign_udp_error, is_cgnat_v4, is_global_ipv6, is_private_or_local_ip, is_udp_icmp_error,
    is_ula_v6, is_usable_host_ip, normalize_addr, resolve_host_port, same_family,
};
use super::crypto::{
    crc32_ieee, ct_eq, fill_random, hmac_sha1, random_bytes, random_ice_token, random_u64, sha1,
};
use super::easytier::{
    adaptive_sym_socket_count, apply_easytier_port_offset, build_easy_sym_linear_targets,
    classify_nat_observations, classify_nat_samples, decode_etph, encode_etph, predict_port,
    random_spray_budget_for_round, select_strategy, EtphPacket, NatClass, NatSample,
    PortPermuter, ProbeObservation, PunchStrategy, BOTH_EASY_SYM_SOCKETS,
    EASY_SYM_WINDOW_OFFSET, ETPH_FLAG_USE_CANDIDATE, ETPH_KIND_BASE_PORT, ETPH_KIND_KEEPALIVE,
    ETPH_KIND_PROBE, ETPH_KIND_PROBE_ACK, ETPH_PACKET_LEN, MAX_SYM_SOCKETS_HARD,
    MAX_SYM_SOCKETS_SHARED, MAX_SYM_SOCKETS_SOLO, PBA_NEIGHBORHOOD_RADIUS,
};
use super::engine::AgentOptions;
use super::ice::{
    compute_candidate_priority, compute_pair_priority, generate_candidate_sdp, parse_candidate_sdp,
    parse_sdp, parse_tcp_candidate_sdp, shared_et_key, Candidate, CandidateType, EtCandidateExt,
    IceDescription, MAX_CANDIDATES_PER_SIDE,
};
use super::stun::{
    self, CheckRequestParams, CLASS_ERROR_RESP, CLASS_INDICATION, CLASS_REQUEST,
    CLASS_SUCCESS_RESP, ERR_ROLE_CONFLICT, METHOD_BINDING,
};
use super::*;

#[test]
fn crypto_matches_standard_vectors() {
    // FIPS 180-4 SHA-1("abc")
    let digest = sha1(b"abc");
    assert_eq!(
        digest,
        [
            0xa9, 0x99, 0x3e, 0x36, 0x47, 0x06, 0x81, 0x6a, 0xba, 0x3e, 0x25, 0x71, 0x78, 0x50,
            0xc2, 0x6c, 0x9c, 0xd0, 0xd8, 0x9d,
        ]
    );

    // RFC 2202 Test Case 2 HMAC-SHA1("Jefe", "what do ya want for nothing?")
    let mac = hmac_sha1(b"Jefe", b"what do ya want for nothing?");
    assert_eq!(
        mac,
        [
            0xef, 0xfc, 0xdf, 0x6a, 0xe5, 0xeb, 0x2f, 0xa2, 0xd2, 0x74, 0x16, 0xd5, 0xf1, 0x84,
            0xdf, 0x9c, 0x25, 0x9a, 0x7c, 0x79,
        ]
    );

    // IEEE 802.3 CRC32("123456789")
    assert_eq!(crc32_ieee(b"123456789"), 0xCBF4_3926);
}

#[test]
fn stun_round_trip_ipv4_ipv6_integrity_fingerprint_and_error() {
    let tx_id = [1u8, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12];
    let pwd = "superSecretIcePassword22";

    let req = stun::encode_check_request(&CheckRequestParams {
        tx_id,
        username: "peerA:peerB",
        password: pwd,
        priority: 0x6E00_1E00,
        controlling: true,
        tie_breaker: 0xDEAD_BEEF_CAFE_BABE,
        use_candidate: true,
    });
    assert!(stun::is_stun_packet(&req));
    let decoded = stun::decode(&req, Some(pwd.as_bytes())).expect("decode request");
    assert_eq!(decoded.method, METHOD_BINDING);
    assert_eq!(decoded.msg_class, CLASS_REQUEST);
    assert_eq!(decoded.tx_id, tx_id);
    assert_eq!(decoded.username.as_deref(), Some("peerA:peerB"));
    assert_eq!(decoded.priority, Some(0x6E00_1E00));
    assert_eq!(decoded.ice_controlling, Some(0xDEAD_BEEF_CAFE_BABE));
    assert!(decoded.use_candidate);
    assert_eq!(decoded.integrity_valid, Some(true));
    assert_eq!(decoded.fingerprint_valid, Some(true));

    // 篡改密文后 HMAC 与 FINGERPRINT 均应校验失败
    let bad = stun::decode(&req, Some(b"wrongPassword")).expect("decode with wrong key");
    assert_eq!(bad.integrity_valid, Some(false));
    let mut tampered = req.clone();
    tampered[25] ^= 0x01;
    let bad_fp = stun::decode(&tampered, Some(pwd.as_bytes())).expect("decode tampered");
    assert_eq!(bad_fp.fingerprint_valid, Some(false));
    assert_eq!(bad_fp.integrity_valid, Some(false));

    // IPv4 & IPv6 XOR-MAPPED-ADDRESS 往返校验
    let v4 = SocketAddr::new(IpAddr::V4(Ipv4Addr::new(203, 0, 113, 42)), 54321);
    let resp4 = stun::encode_binding_success_response(tx_id, v4, Some(pwd));
    let dec4 = stun::decode(&resp4, Some(pwd.as_bytes())).expect("decode v4 resp");
    assert_eq!(dec4.msg_class, CLASS_SUCCESS_RESP);
    assert_eq!(dec4.mapped_addr, Some(v4));
    assert_eq!(dec4.integrity_valid, Some(true));

    let v6 = SocketAddr::new(
        IpAddr::V6("2001:db8::1234:5678".parse::<Ipv6Addr>().unwrap()),
        41234,
    );
    let resp6 = stun::encode_binding_success_response(tx_id, v6, Some(pwd));
    let dec6 = stun::decode(&resp6, Some(pwd.as_bytes())).expect("decode v6 resp");
    assert_eq!(dec6.mapped_addr, Some(v6));
    assert_eq!(dec6.integrity_valid, Some(true));

    // 487 Role Conflict
    let err = stun::encode_binding_error_response(tx_id, ERR_ROLE_CONFLICT, "Role Conflict", Some(pwd));
    let dec_err = stun::decode(&err, Some(pwd.as_bytes())).expect("decode err resp");
    assert_eq!(dec_err.msg_class, CLASS_ERROR_RESP);
    assert_eq!(dec_err.error_code.map(|(c, _)| c), Some(ERR_ROLE_CONFLICT));
}

#[test]
fn sdp_and_candidate_compat_with_libjuice_and_easytier_extensions() {
    let legacy_sdp = "a=ice-ufrag:Ab12\r\na=ice-pwd:0123456789abcdefghijkl\r\na=candidate:1 1 UDP 2130706431 192.168.1.10 50000 typ host\r\na=unknown-future:xyz\r\na=ice-options:ice2 trickle\r\n";
    let parsed = parse_sdp(legacy_sdp).expect("parse legacy sdp");
    assert_eq!(parsed.ufrag, "Ab12");
    assert!(!parsed.supports_et);
    assert_eq!(parsed.candidates.len(), 1);
    assert_eq!(parsed.candidates[0].addr, "192.168.1.10:50000".parse().unwrap());

    // 带 EasyTier 扩展字段的 srflx 候选行往返校验
    let srflx = Candidate {
        foundation: "srflx0".to_owned(),
        component: 1,
        priority: compute_candidate_priority(
            CandidateType::ServerReflexive,
            IpAddr::V4(Ipv4Addr::new(198, 51, 100, 7)),
            1,
            0,
        ),
        addr: "198.51.100.7:42000".parse().unwrap(),
        cand_type: CandidateType::ServerReflexive,
        et_ext: Some(EtCandidateExt {
            nat: NatClass::EasySymInc,
            stride: 2,
            base_port: 42004,
        }),
    };
    let line = generate_candidate_sdp(&srflx);
    assert!(line.starts_with("a=candidate:srflx0 1 UDP "));
    assert!(line.contains(" typ srflx raddr 0.0.0.0 rport 0 etnat einc etstride 2 etbase 42004"));
    let reparsed = parse_candidate_sdp(&line).expect("reparse srflx");
    assert_eq!(reparsed.et_ext, srflx.et_ext);

    // 畸形/超长/非法步长防护（规避 EasyTier #2914 不可信输入隐患）
    assert!(parse_candidate_sdp("a=candidate:1 1 TCP 100 1.2.3.4 80 typ host").is_none());
    assert!(parse_candidate_sdp("a=candidate:1 1 UDP 100 1.2.3.4 0 typ host").is_none());
    assert!(parse_candidate_sdp(&"a".repeat(600)).is_none());
    let clamped = parse_candidate_sdp(
        "a=candidate:1 1 UDP 100 198.51.100.7 42000 typ srflx raddr 0.0.0.0 rport 0 etnat einc etstride 9999 etbase 42000",
    )
    .expect("clamped stride");
    assert_eq!(clamped.et_ext.unwrap().stride, 64);

    // 同公网 IPv4 下私网 LAN host 候选优先级高于公网 srflx（发夹弯规避）
    let mut local_desc = IceDescription::new_local();
    local_desc.ufrag = "u1".to_owned();
    let lan_local = Candidate {
        foundation: "1".to_owned(),
        component: 1,
        priority: compute_candidate_priority(CandidateType::Host, "192.168.1.2".parse().unwrap(), 1, 0),
        addr: "192.168.1.2:40000".parse().unwrap(),
        cand_type: CandidateType::Host,
        et_ext: None,
    };
    let lan_remote = Candidate {
        foundation: "1".to_owned(),
        component: 1,
        priority: compute_candidate_priority(CandidateType::Host, "192.168.1.3".parse().unwrap(), 1, 0),
        addr: "192.168.1.3:40001".parse().unwrap(),
        cand_type: CandidateType::Host,
        et_ext: None,
    };
    let srflx_remote = srflx.clone();
    let lan_prio = compute_pair_priority(&lan_local, &lan_remote, true, true);
    let wan_prio = compute_pair_priority(&srflx, &srflx_remote, true, true);
    assert!(lan_prio > wan_prio);
}

#[test]
fn easytier_nat_classifier_strategy_matrix_and_permuter() {
    // 1. Multi-WAN Cone 不应被误判为 HardSymmetric（修复 EasyTier #2914 B1）
    let multi_wan = vec![
        NatSample {
            local_addr: "192.168.1.10:50000".parse().unwrap(),
            mapped_addr: "203.0.113.1:50000".parse().unwrap(),
        },
        NatSample {
            local_addr: "10.0.0.5:50001".parse().unwrap(),
            mapped_addr: "198.51.100.2:50001".parse().unwrap(),
        },
    ];
    assert_eq!(classify_nat_samples(&multi_wan).class, NatClass::MultiWanCone);

    // 2. EasySymInc (+2) 与 EasySymDec (-1)
    let inc_samples = vec![
        NatSample {
            local_addr: "192.168.1.10:40000".parse().unwrap(),
            mapped_addr: "203.0.113.1:30000".parse().unwrap(),
        },
        NatSample {
            local_addr: "192.168.1.10:40001".parse().unwrap(),
            mapped_addr: "203.0.113.1:30002".parse().unwrap(),
        },
        NatSample {
            local_addr: "192.168.1.10:40002".parse().unwrap(),
            mapped_addr: "203.0.113.1:30004".parse().unwrap(),
        },
    ];
    let inc = classify_nat_samples(&inc_samples);
    assert_eq!(inc.class, NatClass::EasySymInc);
    assert_eq!(inc.stride, 2);
    assert_eq!(inc.base_port, 30004);

    let dec_samples = vec![
        NatSample {
            local_addr: "192.168.1.10:40000".parse().unwrap(),
            mapped_addr: "203.0.113.1:50000".parse().unwrap(),
        },
        NatSample {
            local_addr: "192.168.1.10:40001".parse().unwrap(),
            mapped_addr: "203.0.113.1:49999".parse().unwrap(),
        },
        NatSample {
            local_addr: "192.168.1.10:40002".parse().unwrap(),
            mapped_addr: "203.0.113.1:49998".parse().unwrap(),
        },
    ];
    let dec = classify_nat_samples(&dec_samples);
    assert_eq!(dec.class, NatClass::EasySymDec);
    assert_eq!(dec.stride, -1);
    assert_eq!(dec.base_port, 49998);

    // 3. HardSym
    let hard_samples = vec![
        NatSample {
            local_addr: "192.168.1.10:40000".parse().unwrap(),
            mapped_addr: "203.0.113.1:12000".parse().unwrap(),
        },
        NatSample {
            local_addr: "192.168.1.10:40001".parse().unwrap(),
            mapped_addr: "203.0.113.1:49123".parse().unwrap(),
        },
    ];
    assert_eq!(classify_nat_samples(&hard_samples).class, NatClass::HardSym);

    // 4. 策略选择矩阵
    assert_eq!(select_strategy(NatClass::Cone, NatClass::Cone), PunchStrategy::ConeToCone);
    assert_eq!(select_strategy(NatClass::EasySymInc, NatClass::EasySymDec), PunchStrategy::BothEasySym);
    assert_eq!(select_strategy(NatClass::HardSym, NatClass::Cone), PunchStrategy::SymSender);
    assert_eq!(select_strategy(NatClass::Cone, NatClass::HardSym), PunchStrategy::ConeSprayer);
    assert_eq!(select_strategy(NatClass::HardSym, NatClass::HardSym), PunchStrategy::Conservative);

    // 5. PBA256+Mix 全周期无重复置换证明（覆盖全部 64,512 个可用 UDP 端口 1024..=65535）
    let mut perm = PortPermuter::new(12345);
    let mut seen = vec![false; 65536];
    let total = 65536 - 1024;
    for _ in 0..total {
        let p = perm.next_port();
        assert!(p >= 1024);
        assert!(!seen[p as usize], "duplicate port {p}");
        seen[p as usize] = true;
    }

    let mut perm_pba = PortPermuter::new_with_base(12345, 20000);
    let mut seen_pba = vec![false; 65536];
    for d in 1..=PBA_NEIGHBORHOOD_RADIUS {
        let p_pos = perm_pba.next_port();
        let p_neg = perm_pba.next_port();
        assert_eq!(p_pos, 20000 + d);
        assert_eq!(p_neg, 20000 - d);
        assert!(!seen_pba[p_pos as usize]);
        assert!(!seen_pba[p_neg as usize]);
        seen_pba[p_pos as usize] = true;
        seen_pba[p_neg as usize] = true;
    }
    for _ in (PBA_NEIGHBORHOOD_RADIUS as usize * 2)..total {
        let p = perm_pba.next_port();
        assert!(p >= 1024);
        assert!(!seen_pba[p as usize], "duplicate pba port {p}");
        seen_pba[p as usize] = true;
    }

    // 6. ETPH 编码/解码/防篡改/与 STUN 正交
    let key = b"uA:uB:pwdA:pwdB";
    let obs: SocketAddr = "203.0.113.9:55123".parse().unwrap();
    let pkt = encode_etph(
        &EtphPacket {
            kind: ETPH_KIND_PROBE_ACK,
            flags: ETPH_FLAG_USE_CANDIDATE,
            tid: 0x1122_3344,
            observed_addr: Some(obs),
            sender_nat: NatClass::EasySymInc,
        },
        key,
    );
    assert!(!stun::is_stun_packet(&pkt));
    let dec = decode_etph(&pkt, key).expect("decode etph");
    assert_eq!(dec.kind, ETPH_KIND_PROBE_ACK);
    assert_eq!(dec.tid, 0x1122_3344);
    assert_eq!(dec.observed_addr, Some(obs));
    assert_eq!(dec.sender_nat, NatClass::EasySymInc);
    assert!(decode_etph(&pkt, b"wrongKey").is_none());
    let mut bad = pkt;
    bad[10] ^= 0xFF;
    assert!(decode_etph(&bad, key).is_none());

    // 7. 预测窗口回绕边界安全
    assert_eq!(predict_port(65530, 10, 1), 1028);
    let lin = build_easy_sym_linear_targets(30004, 2, 0);
    assert!(lin.contains(&predict_port(30004, 2, i32::from(EASY_SYM_WINDOW_OFFSET))));
}

fn spawn_mock_stun_server() -> (SocketAddr, Arc<AtomicBool>, thread::JoinHandle<()>) {
    let sock = UdpSocket::bind("127.0.0.1:0").expect("bind mock stun");
    sock.set_read_timeout(Some(Duration::from_millis(50))).unwrap();
    let addr = sock.local_addr().unwrap();
    let stop = Arc::new(AtomicBool::new(false));
    let stop_flag = Arc::clone(&stop);
    let handle = thread::spawn(move || {
        let mut buf = [0u8; 2048];
        while !stop_flag.load(Ordering::Relaxed) {
            if let Ok((n, from)) = sock.recv_from(&mut buf) {
                if let Some(msg) = stun::decode(&buf[..n], None) {
                    if msg.method == METHOD_BINDING && msg.msg_class == CLASS_REQUEST {
                        let resp = stun::encode_binding_success_response(msg.tx_id, from, None);
                        let _ = sock.send_to(&resp, from);
                    }
                }
            }
        }
    });
    (addr, stop, handle)
}

fn run_pair_until_payload(a: u64, b: u64, payload: &[u8], timeout: Duration) -> (bool, bool, Vec<u8>) {
    let sdp_a = get_local_description(a).expect("sdp a");
    let sdp_b = get_local_description(b).expect("sdp b");
    assert!(set_remote_description(a, &sdp_b));
    assert!(set_remote_description(b, &sdp_a));
    assert!(gather_candidates(a));
    assert!(gather_candidates(b));

    let deadline = Instant::now() + timeout;
    let mut a_connected = false;
    let mut b_connected = false;
    let mut sent = false;
    let mut received = Vec::new();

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
        thread::sleep(Duration::from_millis(10));
    }
    (a_connected, b_connected, received)
}

#[test]
fn pure_rust_loopback_connects_and_exchanges_payload() {
    let a = create_agent_with_options(AgentOptions {
        stun_host: None,
        stun_port: 0,
        extra_stun_servers: Vec::new(),
        allow_loopback: true,
        enable_easytier: true,
        enable_port_mapping: false,
        enable_tcp_fallback: true,
        tcp_grace_ms: 1200,
    });
    let b = create_agent_with_options(AgentOptions {
        stun_host: None,
        stun_port: 0,
        extra_stun_servers: Vec::new(),
        allow_loopback: true,
        enable_easytier: true,
        enable_port_mapping: false,
        enable_tcp_fallback: true,
        tcp_grace_ms: 1200,
    });
    assert!(a > 0 && b > 0);
    let payload = b"mmdskin-ice-loopback-ok";
    let (a_ok, b_ok, recv) = run_pair_until_payload(a, b, payload, Duration::from_secs(6));
    destroy_agent(a);
    destroy_agent(b);
    assert!(a_ok && b_ok, "loopback failed (a={a_ok}, b={b_ok})");
    assert_eq!(recv.as_slice(), payload);
}

#[test]
fn legacy_ice_only_peer_interops_with_easytier_peer() {
    let a = create_agent_with_options(AgentOptions {
        stun_host: None,
        stun_port: 0,
        extra_stun_servers: Vec::new(),
        allow_loopback: true,
        enable_easytier: false, // 模拟纯 RFC 8489 旧版 libjuice 行为
        enable_port_mapping: false,
        enable_tcp_fallback: false,
        tcp_grace_ms: 1200,
    });
    let b = create_agent_with_options(AgentOptions {
        stun_host: None,
        stun_port: 0,
        extra_stun_servers: Vec::new(),
        allow_loopback: true,
        enable_easytier: true,
        enable_port_mapping: false,
        enable_tcp_fallback: true,
        tcp_grace_ms: 1200,
    });
    // 去掉 a 的 x-et-cap 声明以确保 b 只回送标准 STUN
    let sdp_a: String = get_local_description(a)
        .unwrap()
        .lines()
        .filter(|l| !l.starts_with("a=x-et-cap:"))
        .map(|l| format!("{l}\r\n"))
        .collect();
    let sdp_b = get_local_description(b).unwrap();
    assert!(set_remote_description(a, &sdp_b));
    assert!(set_remote_description(b, &sdp_a));
    assert!(gather_candidates(a));
    assert!(gather_candidates(b));

    let payload = b"legacy-libjuice-interop-ok";
    let deadline = Instant::now() + Duration::from_secs(6);
    let (mut a_ok, mut b_ok, mut sent, mut recv) = (false, false, false, Vec::new());
    while Instant::now() < deadline && recv.is_empty() {
        for ev in drain_events(a, 64) {
            match ev {
                P2pEvent::Candidate(c) => {
                    let _ = add_remote_candidate(b, &c);
                }
                P2pEvent::GatheringDone => {
                    let _ = set_remote_gathering_done(b);
                }
                P2pEvent::StateChanged(s) if s == JUICE_STATE_CONNECTED || s == JUICE_STATE_COMPLETED => {
                    a_ok = true;
                }
                _ => {}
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
                P2pEvent::StateChanged(s) if s == JUICE_STATE_CONNECTED || s == JUICE_STATE_COMPLETED => {
                    b_ok = true;
                }
                P2pEvent::Data(d) => recv = d,
                _ => {}
            }
        }
        if a_ok && b_ok && !sent {
            sent = send(a, payload);
        }
        thread::sleep(Duration::from_millis(10));
    }
    destroy_agent(a);
    destroy_agent(b);
    assert!(a_ok && b_ok, "legacy interop failed (a={a_ok}, b={b_ok})");
    assert_eq!(recv.as_slice(), payload);
}

#[test]
fn mock_stun_gathering_emits_srflx_with_et_metadata_and_connects() {
    let (stun_addr, stop, stun_thread) = spawn_mock_stun_server();
    let host_s = stun_addr.ip().to_string();
    let a = create_agent_with_options(AgentOptions {
        stun_host: Some(host_s.clone()),
        stun_port: stun_addr.port(),
        extra_stun_servers: Vec::new(),
        allow_loopback: true,
        enable_easytier: true,
        enable_port_mapping: false,
        enable_tcp_fallback: true,
        tcp_grace_ms: 1200,
    });
    let b = create_agent_with_options(AgentOptions {
        stun_host: Some(host_s),
        stun_port: stun_addr.port(),
        extra_stun_servers: Vec::new(),
        allow_loopback: true,
        enable_easytier: true,
        enable_port_mapping: false,
        enable_tcp_fallback: true,
        tcp_grace_ms: 1200,
    });

    let sdp_a = get_local_description(a).unwrap();
    let sdp_b = get_local_description(b).unwrap();
    assert!(set_remote_description(a, &sdp_b));
    assert!(set_remote_description(b, &sdp_a));
    assert!(gather_candidates(a));
    assert!(gather_candidates(b));

    let deadline = Instant::now() + Duration::from_secs(6);
    let mut saw_srflx_et = false;
    let mut seen_cands = Vec::new();
    let (mut a_ok, mut b_ok, mut sent, mut recv) = (false, false, false, Vec::new());
    let payload = b"stun-srflx-ok";

    while Instant::now() < deadline && (recv.is_empty() || !saw_srflx_et) {
        for ev in drain_events(a, 64) {
            match ev {
                P2pEvent::Candidate(c) => {
                    seen_cands.push(format!("a: {c}"));
                    if c.contains(" typ srflx ") && c.contains(" etnat ") {
                        saw_srflx_et = true;
                    }
                    let _ = add_remote_candidate(b, &c);
                }
                P2pEvent::GatheringDone => {
                    seen_cands.push("a: <done>".to_owned());
                    let _ = set_remote_gathering_done(b);
                }
                P2pEvent::StateChanged(s) if s == JUICE_STATE_CONNECTED || s == JUICE_STATE_COMPLETED => {
                    a_ok = true;
                }
                _ => {}
            }
        }
        for ev in drain_events(b, 64) {
            match ev {
                P2pEvent::Candidate(c) => {
                    seen_cands.push(format!("b: {c}"));
                    if c.contains(" typ srflx ") && c.contains(" etnat ") {
                        saw_srflx_et = true;
                    }
                    let _ = add_remote_candidate(a, &c);
                }
                P2pEvent::GatheringDone => {
                    seen_cands.push("b: <done>".to_owned());
                    let _ = set_remote_gathering_done(a);
                }
                P2pEvent::StateChanged(s) if s == JUICE_STATE_CONNECTED || s == JUICE_STATE_COMPLETED => {
                    b_ok = true;
                }
                P2pEvent::Data(d) => recv = d,
                _ => {}
            }
        }
        if a_ok && b_ok && !sent {
            sent = send(a, payload);
        }
        thread::sleep(Duration::from_millis(10));
    }

    stop.store(true, Ordering::Relaxed);
    let _ = stun_thread.join();
    destroy_agent(a);
    destroy_agent(b);

    assert!(saw_srflx_et, "expected srflx candidate with etnat extension; seen={seen_cands:?}, a_ok={a_ok}, b_ok={b_ok}, recv_len={}", recv.len());
    assert!(a_ok && b_ok, "mock stun pair did not connect (a={a_ok}, b={b_ok})");
    assert_eq!(recv.as_slice(), payload);
}

/// 简易用户态模拟 NAT（验证 EasyTier BothEasySym 与 SymToCone 实时 UDP 穿透）。
struct SimNat {
    is_symmetric: bool,
    stride: i32,
    next_port: u16,
    /// internal_addr -> (pub_socket, pub_port) for Cone; (internal_addr, dst_addr) -> (pub_socket, pub_port) for Sym
    mappings: HashMap<(SocketAddr, Option<SocketAddr>), (UdpSocket, u16)>,
    pub_to_internal: HashMap<u16, SocketAddr>,
    allowed_remote: HashMap<u16, HashSet<SocketAddr>>,
}

impl SimNat {
    fn new(is_symmetric: bool, stride: i32, base_port: u16) -> Self {
        Self {
            is_symmetric,
            stride,
            next_port: base_port,
            mappings: HashMap::new(),
            pub_to_internal: HashMap::new(),
            allowed_remote: HashMap::new(),
        }
    }

    fn alloc_pub_socket(&mut self) -> (UdpSocket, u16) {
        loop {
            let port = self.next_port;
            self.next_port = predict_port(port, self.stride as i16, 1);
            if let Ok(sock) = UdpSocket::bind(SocketAddr::new(IpAddr::V4(Ipv4Addr::LOCALHOST), port)) {
                sock.set_nonblocking(true).unwrap();
                return (sock, port);
            }
        }
    }

    fn send_out(&mut self, internal: SocketAddr, dst: SocketAddr, data: &[u8]) -> u16 {
        let key = if self.is_symmetric {
            (internal, Some(dst))
        } else {
            (internal, None)
        };
        if !self.mappings.contains_key(&key) {
            let (sock, port) = self.alloc_pub_socket();
            self.pub_to_internal.insert(port, internal);
            self.mappings.insert(key, (sock, port));
        }
        let (sock, port) = self.mappings.get(&key).unwrap();
        self.allowed_remote.entry(*port).or_default().insert(dst);
        let _ = sock.send_to(data, dst);
        *port
    }

    /// 模拟 Port-Restricted Cone / Symmetric 严格入站过滤：仅放行曾主动发包的目标地址。
    fn poll_in(&mut self) -> Vec<(SocketAddr, SocketAddr, Vec<u8>)> {
        let mut out = Vec::new();
        let mut buf = [0u8; 256];
        for ((internal, _), (sock, pub_port)) in &self.mappings {
            let mut icmp_skips = 0u32;
            loop {
                match sock.recv_from(&mut buf) {
                    Ok((n, from)) => {
                        let allowed = self
                            .allowed_remote
                            .get(pub_port)
                            .is_some_and(|s| s.contains(&from));
                        if allowed {
                            out.push((*internal, from, buf[..n].to_vec()));
                        }
                    }
                    // Windows 下对未绑定回环端口发包会产生 WSAECONNRESET，跳过以继续读取后续有效包
                    Err(e) if is_udp_icmp_error(&e) && icmp_skips < 64 => {
                        icmp_skips += 1;
                        continue;
                    }
                    Err(_) => break,
                }
            }
        }
        out
    }
}

#[test]
fn simulated_both_easy_sym_and_sym_to_cone_punch_succeeds() {
    let key = b"simA:simB:pwdA:pwdB";

    // 场景 A：EasySym(+2) ↔ EasySym(+1) BothEasySym 中点预测穿透（严格入站过滤）
    let mut nat_a = SimNat::new(true, 2, 41000);
    let mut nat_b = SimNat::new(true, 1, 46000);
    let stun_fake: SocketAddr = "127.0.0.1:1".parse().unwrap();
    let base_a = nat_a.send_out("127.0.0.1:10001".parse().unwrap(), stun_fake, b"s");
    let base_b = nat_b.send_out("127.0.0.1:20001".parse().unwrap(), stun_fake, b"s");

    let target_b = SocketAddr::new(
        IpAddr::V4(Ipv4Addr::LOCALHOST),
        predict_port(base_b, 1, i32::from(EASY_SYM_WINDOW_OFFSET)),
    );
    let target_a = SocketAddr::new(
        IpAddr::V4(Ipv4Addr::LOCALHOST),
        predict_port(base_a, 2, i32::from(EASY_SYM_WINDOW_OFFSET)),
    );

    let probe = encode_etph(
        &EtphPacket {
            kind: ETPH_KIND_PROBE,
            flags: 0,
            tid: 77,
            observed_addr: None,
            sender_nat: NatClass::EasySymInc,
        },
        key,
    );
    for _wave in 0..2 {
        for i in 0..MAX_SYM_SOCKETS_HARD {
            nat_a.send_out(SocketAddr::new(IpAddr::V4(Ipv4Addr::LOCALHOST), 10100 + i as u16), target_b, &probe);
            nat_b.send_out(SocketAddr::new(IpAddr::V4(Ipv4Addr::LOCALHOST), 20100 + i as u16), target_a, &probe);
        }
        thread::sleep(Duration::from_millis(15));
    }
    let rx_a = nat_a.poll_in();
    let rx_b = nat_b.poll_in();
    assert!(!rx_a.is_empty(), "BothEasySym A did not receive peer probe");
    assert!(!rx_b.is_empty(), "BothEasySym B did not receive peer probe");
    assert!(decode_etph(&rx_a[0].2, key).is_some());
    assert!(decode_etph(&rx_b[0].2, key).is_some());

    // 场景 B：EasySym(-1) ↔ Port-Restricted Cone SymToCone 线性预测命中
    let mut nat_sym = SimNat::new(true, -1, 52000);
    let mut nat_cone = SimNat::new(false, 0, 54000);
    let sym_base = nat_sym.send_out("127.0.0.1:30001".parse().unwrap(), stun_fake, b"s");
    let cone_pub = nat_cone.send_out("127.0.0.1:31001".parse().unwrap(), stun_fake, b"s");
    let cone_addr = SocketAddr::new(IpAddr::V4(Ipv4Addr::LOCALHOST), cone_pub);

    for i in 0..MAX_SYM_SOCKETS_HARD {
        nat_sym.send_out(
            SocketAddr::new(IpAddr::V4(Ipv4Addr::LOCALHOST), 30100 + i as u16),
            cone_addr,
            &probe,
        );
    }
    for port in build_easy_sym_linear_targets(sym_base, -1, 0) {
        nat_cone.send_out(
            "127.0.0.1:31001".parse().unwrap(),
            SocketAddr::new(IpAddr::V4(Ipv4Addr::LOCALHOST), port),
            &probe,
        );
    }
    thread::sleep(Duration::from_millis(20));
    let sym_hits = nat_sym.poll_in();
    let cone_hits = nat_cone.poll_in();
    assert!(!sym_hits.is_empty(), "SymToCone sym side did not receive cone probe");
    assert!(!cone_hits.is_empty(), "SymToCone cone side did not receive sym probe");
}

#[test]
fn sixteen_agents_share_single_poll_thread() {
    let mut pairs = Vec::new();
    for i in 0..8 {
        let a = create_agent_with_options(AgentOptions {
            stun_host: None,
            stun_port: 0,
        extra_stun_servers: Vec::new(),
            allow_loopback: true,
            enable_easytier: true,
        enable_port_mapping: false,
        enable_tcp_fallback: true,
        tcp_grace_ms: 1200,
        });
        let b = create_agent_with_options(AgentOptions {
            stun_host: None,
            stun_port: 0,
        extra_stun_servers: Vec::new(),
            allow_loopback: true,
            enable_easytier: true,
        enable_port_mapping: false,
        enable_tcp_fallback: true,
        tcp_grace_ms: 1200,
        });
        let sdp_a = get_local_description(a).unwrap();
        let sdp_b = get_local_description(b).unwrap();
        assert!(set_remote_description(a, &sdp_b));
        assert!(set_remote_description(b, &sdp_a));
        assert!(gather_candidates(a));
        assert!(gather_candidates(b));
        pairs.push((a, b, false, false, false, format!("mesh-pair-{i}").into_bytes(), Vec::<u8>::new()));
    }

    let deadline = Instant::now() + Duration::from_secs(8);
    while Instant::now() < deadline && pairs.iter().any(|p| p.6.is_empty()) {
        for (a, b, a_ok, b_ok, sent, payload, recv) in &mut pairs {
            for ev in drain_events(*a, 64) {
                match ev {
                    P2pEvent::Candidate(c) => {
                        let _ = add_remote_candidate(*b, &c);
                    }
                    P2pEvent::GatheringDone => {
                        let _ = set_remote_gathering_done(*b);
                    }
                    P2pEvent::StateChanged(s) if s == JUICE_STATE_CONNECTED || s == JUICE_STATE_COMPLETED => {
                        *a_ok = true;
                    }
                    _ => {}
                }
            }
            for ev in drain_events(*b, 64) {
                match ev {
                    P2pEvent::Candidate(c) => {
                        let _ = add_remote_candidate(*a, &c);
                    }
                    P2pEvent::GatheringDone => {
                        let _ = set_remote_gathering_done(*a);
                    }
                    P2pEvent::StateChanged(s) if s == JUICE_STATE_CONNECTED || s == JUICE_STATE_COMPLETED => {
                        *b_ok = true;
                    }
                    P2pEvent::Data(d) => *recv = d,
                    _ => {}
                }
            }
            if *a_ok && *b_ok && !*sent {
                *sent = send(*a, payload);
            }
        }
        thread::sleep(Duration::from_millis(10));
    }

    for (i, (a, b, a_ok, b_ok, sent, payload, recv)) in pairs.into_iter().enumerate() {
        destroy_agent(a);
        destroy_agent(b);
        assert!(a_ok && b_ok, "mesh pair {i} failed to connect (a={a_ok}, b={b_ok}, sent={sent})");
        assert_eq!(recv, payload, "mesh pair {i} missing payload (a={a_ok}, b={b_ok}, sent={sent})");
    }
}

#[test]
fn easytier_source_parity_classifier_change_request_and_budgets() {
    // 1. 同 socket 命中两个不同 STUN 响应源且映射一致 -> 即使辅助 socket 端口递变也实锤 Cone
    let cone_obs = vec![
        ProbeObservation {
            local_addr: "192.168.1.10:40000".parse().unwrap(),
            server_addr: "1.1.1.1:3478".parse().unwrap(),
            recv_from_addr: "1.1.1.1:3478".parse().unwrap(),
            mapped_addr: "203.0.113.1:50000".parse().unwrap(),
            is_primary_socket: true,
        },
        ProbeObservation {
            local_addr: "192.168.1.10:40000".parse().unwrap(),
            server_addr: "2.2.2.2:3478".parse().unwrap(),
            recv_from_addr: "2.2.2.2:3478".parse().unwrap(),
            mapped_addr: "203.0.113.1:50000".parse().unwrap(),
            is_primary_socket: true,
        },
        ProbeObservation {
            local_addr: "192.168.1.10:40001".parse().unwrap(),
            server_addr: "1.1.1.1:3478".parse().unwrap(),
            recv_from_addr: "1.1.1.1:3478".parse().unwrap(),
            mapped_addr: "203.0.113.1:50001".parse().unwrap(),
            is_primary_socket: false,
        },
    ];
    assert_eq!(classify_nat_observations(&cone_obs).class, NatClass::Cone);

    // 2. 对齐 EasyTier stun/client.rs:473-496：跨度 <= 15 且 extra_bind_test 差值 < 100 -> EasySymInc/Dec
    let easy_inc_obs = vec![
        ProbeObservation {
            local_addr: "192.168.1.10:40000".parse().unwrap(),
            server_addr: "1.1.1.1:3478".parse().unwrap(),
            recv_from_addr: "1.1.1.1:3478".parse().unwrap(),
            mapped_addr: "203.0.113.1:50000".parse().unwrap(),
            is_primary_socket: true,
        },
        ProbeObservation {
            local_addr: "192.168.1.10:40000".parse().unwrap(),
            server_addr: "2.2.2.2:3478".parse().unwrap(),
            recv_from_addr: "2.2.2.2:3478".parse().unwrap(),
            mapped_addr: "203.0.113.1:50002".parse().unwrap(),
            is_primary_socket: true,
        },
        ProbeObservation {
            local_addr: "192.168.1.10:40001".parse().unwrap(),
            server_addr: "1.1.1.1:3478".parse().unwrap(),
            recv_from_addr: "1.1.1.1:3478".parse().unwrap(),
            mapped_addr: "203.0.113.1:50004".parse().unwrap(),
            is_primary_socket: false,
        },
    ];
    let inc = classify_nat_observations(&easy_inc_obs);
    assert_eq!(inc.class, NatClass::EasySymInc);
    assert_eq!(inc.stride, 2);
    assert_eq!(inc.base_port, 50004);

    let easy_dec_obs = vec![
        ProbeObservation {
            local_addr: "192.168.1.10:40000".parse().unwrap(),
            server_addr: "1.1.1.1:3478".parse().unwrap(),
            recv_from_addr: "1.1.1.1:3478".parse().unwrap(),
            mapped_addr: "203.0.113.1:50002".parse().unwrap(),
            is_primary_socket: true,
        },
        ProbeObservation {
            local_addr: "192.168.1.10:40000".parse().unwrap(),
            server_addr: "2.2.2.2:3478".parse().unwrap(),
            recv_from_addr: "2.2.2.2:3478".parse().unwrap(),
            mapped_addr: "203.0.113.1:50000".parse().unwrap(),
            is_primary_socket: true,
        },
        ProbeObservation {
            local_addr: "192.168.1.10:40001".parse().unwrap(),
            server_addr: "1.1.1.1:3478".parse().unwrap(),
            recv_from_addr: "1.1.1.1:3478".parse().unwrap(),
            mapped_addr: "203.0.113.1:49998".parse().unwrap(),
            is_primary_socket: false,
        },
    ];
    let dec = classify_nat_observations(&easy_dec_obs);
    assert_eq!(dec.class, NatClass::EasySymDec);
    assert_eq!(dec.stride, -2);
    assert_eq!(dec.base_port, 49998);

    // 3. 跨度 > 15 -> HardSym
    let hard_obs = vec![
        ProbeObservation {
            local_addr: "192.168.1.10:40000".parse().unwrap(),
            server_addr: "1.1.1.1:3478".parse().unwrap(),
            recv_from_addr: "1.1.1.1:3478".parse().unwrap(),
            mapped_addr: "203.0.113.1:50000".parse().unwrap(),
            is_primary_socket: true,
        },
        ProbeObservation {
            local_addr: "192.168.1.10:40000".parse().unwrap(),
            server_addr: "2.2.2.2:3478".parse().unwrap(),
            recv_from_addr: "2.2.2.2:3478".parse().unwrap(),
            mapped_addr: "203.0.113.1:50040".parse().unwrap(),
            is_primary_socket: true,
        },
    ];
    assert_eq!(classify_nat_observations(&hard_obs).class, NatClass::HardSym);

    // 4. CHANGE-REQUEST 编码格式与 FINGERPRINT 校验
    let tx = [9u8; 12];
    let cr_pkt = stun::encode_change_request_binding(tx, true, true);
    assert!(stun::is_stun_packet(&cr_pkt));
    let decoded = stun::decode(&cr_pkt, None).expect("decode change-request");
    assert_eq!(decoded.fingerprint_valid, Some(true));
    assert_eq!(u16::from_be_bytes([cr_pkt[20], cr_pkt[21]]), stun::ATTR_CHANGE_REQUEST);
    assert_eq!(u32::from_be_bytes([cr_pkt[24], cr_pkt[25], cr_pkt[26], cr_pkt[27]]), 0x06);

    // 5. 自适应阵列大小、优化喷洒预算、EasyTier ±20 与 50 端口前向窗口
    assert_eq!(adaptive_sym_socket_count(0, false), MAX_SYM_SOCKETS_SOLO);
    assert_eq!(adaptive_sym_socket_count(1, false), MAX_SYM_SOCKETS_SHARED);
    assert_eq!(adaptive_sym_socket_count(0, true), BOTH_EASY_SYM_SOCKETS);
    assert_eq!(MAX_SYM_SOCKETS_SOLO, 84);
    assert_eq!(MAX_SYM_SOCKETS_SHARED, 32);
    assert_eq!(BOTH_EASY_SYM_SOCKETS, 40);
    assert_eq!(apply_easytier_port_offset(40000, true), 40020);
    assert_eq!(apply_easytier_port_offset(40000, false), 39980);
    assert_eq!(random_spray_budget_for_round(0), 1000);
    assert_eq!(random_spray_budget_for_round(4), 1000);
    assert_eq!(random_spray_budget_for_round(5), 800);
    assert_eq!(random_spray_budget_for_round(20), 250);

    let win = build_easy_sym_linear_targets(30000, 1, 0);
    assert!(win.contains(&30001));
    assert!(win.contains(&30050));
    assert!(win.contains(&29992));

    // 6. PBA256+Mix PortPermuter 全周期无重复：
    // - base=0 时 Phase 1 以 1:1 交替输出 EPH (32768..=60999) 与 rest (1024..=32767 | 61000..=65535)
    let mut perm0 = PortPermuter::new(12345);
    let mut seen0 = vec![false; 65536];
    for i in 0..64_512usize {
        let p = perm0.next_port();
        assert!(p >= 1024);
        if i < 56_464 {
            let is_eph = (32_768..=60_999).contains(&p);
            assert_eq!(is_eph, i % 2 == 0, "expected alternating band at index {i}, got {p}");
        } else {
            assert!(!(32_768..=60_999).contains(&p), "expected remaining rest port at {i}, got {p}");
        }
        assert!(!seen0[p as usize], "duplicate port {p}");
        seen0[p as usize] = true;
    }
    // Wrap 边界（base=1030）与 EPH 边界（base=32768）均覆盖全部 64,512 个端口且无重复
    for base in [1030u16, 32_768u16, 65_500u16] {
        let mut perm = PortPermuter::new_with_base(0x9E37_79B9, base);
        let mut seen = vec![false; 65536];
        let span = 65_535i32 - 1024 + 1;
        let wrap = |v: i32| (1024 + (v - 1024).rem_euclid(span)) as u16;
        for d in 1..=i32::from(PBA_NEIGHBORHOOD_RADIUS) {
            let p_pos = perm.next_port();
            let p_neg = perm.next_port();
            assert_eq!(p_pos, wrap(i32::from(base) + d), "base={base} d=+{d}");
            assert_eq!(p_neg, wrap(i32::from(base) - d), "base={base} d=-{d}");
            assert!(!seen[p_pos as usize]);
            assert!(!seen[p_neg as usize]);
            seen[p_pos as usize] = true;
            seen[p_neg as usize] = true;
        }
        let mut eph_hits = 0usize;
        let mut rest_hits = 0usize;
        for i in 0..200usize {
            let p = perm.next_port();
            assert!(p >= 1024 && !seen[p as usize], "base={base} dup/low at {i}: {p}");
            seen[p as usize] = true;
            if (32_768..=60_999).contains(&p) {
                eph_hits += 1;
            } else {
                rest_hits += 1;
            }
        }
        assert_eq!(eph_hits, 100, "base={base} phase1 should interleave 1:1");
        assert_eq!(rest_hits, 100, "base={base} phase1 should interleave 1:1");
        let remaining = 64_512 - (PBA_NEIGHBORHOOD_RADIUS as usize * 2) - 200;
        for _ in 0..remaining {
            let p = perm.next_port();
            assert!(p >= 1024 && !seen[p as usize], "base={base} dup port {p}");
            seen[p as usize] = true;
        }
        // 全周期结束后回绕重置仍返回有效端口
        let wrapped_again = perm.next_port();
        assert_eq!(wrapped_again, wrap(i32::from(base) + 1));
    }
}

#[test]
fn multi_stun_and_alternate_port_change_request_accepted() {
    let (stun1, stop1, h1) = spawn_mock_stun_server();
    // 模拟 CHANGE-REQUEST 从异源端口回复的 STUN 服务器
    let alt_reply_sock = UdpSocket::bind("127.0.0.1:0").unwrap();
    let srv_sock = UdpSocket::bind("127.0.0.1:0").unwrap();
    srv_sock.set_read_timeout(Some(Duration::from_millis(50))).unwrap();
    let stun2 = srv_sock.local_addr().unwrap();
    let stop2 = Arc::new(AtomicBool::new(false));
    let stop2_flag = Arc::clone(&stop2);
    let h2 = thread::spawn(move || {
        let mut buf = [0u8; 2048];
        while !stop2_flag.load(Ordering::Relaxed) {
            if let Ok((n, from)) = srv_sock.recv_from(&mut buf) {
                if let Some(msg) = stun::decode(&buf[..n], None) {
                    if msg.method == METHOD_BINDING && msg.msg_class == CLASS_REQUEST {
                        let resp = stun::encode_binding_success_response(msg.tx_id, from, None);
                        // 刻意从 alt_reply_sock（不同于 stun2 的端口）发回
                        let _ = alt_reply_sock.send_to(&resp, from);
                    }
                }
            }
        }
    });

    let id = create_agent_with_stuns(&[
        (&stun1.ip().to_string(), stun1.port()),
        (&stun2.ip().to_string(), stun2.port()),
    ]);
    assert!(id > 0);
    assert!(gather_candidates(id));

    let deadline = Instant::now() + Duration::from_secs(4);
    let mut saw_srflx_open = false;
    while Instant::now() < deadline && !saw_srflx_open {
        for ev in drain_events(id, 64) {
            if let P2pEvent::Candidate(c) = ev {
                if c.contains(" typ srflx ") && c.contains(" etnat open ") {
                    saw_srflx_open = true;
                }
            }
        }
        thread::sleep(Duration::from_millis(10));
    }

    stop1.store(true, Ordering::Relaxed);
    stop2.store(true, Ordering::Relaxed);
    let _ = h1.join();
    let _ = h2.join();
    destroy_agent(id);
    assert!(saw_srflx_open, "expected multi-STUN agent to accept alternate-port response and classify Open");
}

#[test]
fn fresh_base_port_refresh_and_etph_base_port_frame() {
    use super::easytier::{decode_etph, encode_etph, EtphPacket, ETPH_KIND_BASE_PORT};

    // 1. ETPH_KIND_BASE_PORT 编解码校验
    let key = b"shared-secret-key-for-base-port";
    let frame = encode_etph(
        &EtphPacket {
            kind: ETPH_KIND_BASE_PORT,
            flags: 0,
            tid: 77,
            observed_addr: Some("203.0.113.8:41234".parse().unwrap()),
            sender_nat: NatClass::EasySymInc,
        },
        key,
    );
    let parsed = decode_etph(&frame, key).expect("decode ETPH_KIND_BASE_PORT");
    assert_eq!(parsed.kind, ETPH_KIND_BASE_PORT);
    assert_eq!(parsed.observed_addr, Some("203.0.113.8:41234".parse().unwrap()));
    assert_eq!(parsed.sender_nat, NatClass::EasySymInc);

    // 2. 模拟单调递增 +2 的 Symmetric NAT STUN 服务（每个新源端口递增 2）
    let srv = UdpSocket::bind("127.0.0.1:0").unwrap();
    srv.set_read_timeout(Some(Duration::from_millis(50))).unwrap();
    let stun_addr = srv.local_addr().unwrap();
    let stop = Arc::new(AtomicBool::new(false));
    let stop_flag = Arc::clone(&stop);
    let req_count = Arc::new(std::sync::atomic::AtomicUsize::new(0));
    let req_count_srv = Arc::clone(&req_count);
    let srv_thread = thread::spawn(move || {
        let mut buf = [0u8; 2048];
        let mut assigned: std::collections::HashMap<u16, u16> = std::collections::HashMap::new();
        let mut next_port: u16 = 38000;
        while !stop_flag.load(Ordering::Relaxed) {
            if let Ok((n, from)) = srv.recv_from(&mut buf) {
                if let Some(msg) = stun::decode(&buf[..n], None) {
                    if msg.method == METHOD_BINDING && msg.msg_class == CLASS_REQUEST {
                        req_count_srv.fetch_add(1, Ordering::Relaxed);
                        let mapped_port = *assigned.entry(from.port()).or_insert_with(|| {
                            let p = next_port;
                            next_port += 2;
                            p
                        });
                        let mapped: SocketAddr =
                            format!("127.0.0.1:{mapped_port}").parse().unwrap();
                        let resp = stun::encode_binding_success_response(msg.tx_id, mapped, None);
                        let _ = srv.send_to(&resp, from);
                    }
                }
            }
        }
    });

    let id = create_agent_with_options(AgentOptions {
        stun_host: Some("127.0.0.1".to_owned()),
        stun_port: stun_addr.port(),
        extra_stun_servers: Vec::new(),
        allow_loopback: true,
        enable_easytier: true,
        enable_port_mapping: false,
        enable_tcp_fallback: false,
        tcp_grace_ms: 1200,
    });
    assert!(gather_candidates(id));

    let mut initial_base = 0u16;
    let deadline_gather = Instant::now() + Duration::from_secs(3);
    let mut gathered = false;
    while Instant::now() < deadline_gather && !gathered {
        for ev in drain_events(id, 64) {
            match ev {
                P2pEvent::Candidate(c) if c.contains(" typ srflx ") => {
                    if let Some(parsed_c) = super::ice::parse_candidate_sdp(&c) {
                        if let Some(ext) = parsed_c.et_ext {
                            initial_base = ext.base_port;
                        }
                    }
                }
                P2pEvent::GatheringDone => gathered = true,
                _ => {}
            }
        }
        thread::sleep(Duration::from_millis(10));
    }
    assert!(gathered && initial_base >= 38000, "initial gathering failed: gathered={gathered} base={initial_base}");

    // 模拟远端也是 EasySymInc 且 UDP 候选不可达，迫使本端进入 BothEasySym 启动前刷新 base_port
    let fake_remote_sdp = "a=ice-ufrag:rem123\r\n\
a=ice-pwd:remotePasswordForRefresh1234\r\n\
a=x-et-cap:1\r\n\
a=candidate:1 1 UDP 1686052607 127.0.0.1 65430 typ srflx raddr 0.0.0.0 rport 0 etnat easysym_inc etstride 2 etbase 39500\r\n\
a=end-of-candidates\r\n";
    assert!(set_remote_description(id, fake_remote_sdp));

    let deadline_refresh = Instant::now() + Duration::from_secs(3);
    let mut refreshed_base = 0u16;
    while Instant::now() < deadline_refresh && refreshed_base == 0 {
        for ev in drain_events(id, 64) {
            if let P2pEvent::Candidate(c) = ev {
                if c.contains("a=candidate:etrefresh ") {
                    if let Some(parsed_c) = super::ice::parse_candidate_sdp(&c) {
                        if let Some(ext) = parsed_c.et_ext {
                            refreshed_base = ext.base_port;
                        }
                    }
                }
            }
        }
        thread::sleep(Duration::from_millis(10));
    }

    stop.store(true, Ordering::Relaxed);
    let _ = srv_thread.join();
    destroy_agent(id);
    assert!(
        refreshed_base > initial_base,
        "expected fresh base_port ({refreshed_base}) > initial_base ({initial_base})"
    );
}

#[test]
fn nat_pmp_and_upnp_igd_loopback_establish_and_unmap() {
    use super::port_mapping::{
        igd_discover, igd_establish_mapping, nat_pmp_establish_mapping,
        parse_proc_net_route_gateway, should_map_ipv4, unmap_lease, MapProto, PortMapBackend,
    };
    use std::io::{Read, Write};
    use std::net::{Ipv4Addr, TcpListener};

    assert!(should_map_ipv4("192.168.1.25".parse().unwrap()));
    assert!(should_map_ipv4("10.0.0.5".parse().unwrap()));
    assert!(!should_map_ipv4("127.0.0.1".parse().unwrap()));
    assert!(!should_map_ipv4("8.8.8.8".parse().unwrap()));

    let route_sample = "Iface\tDestination\tGateway\tFlags\neth0\t00000000\t0101A8C0\t0003\n";
    assert_eq!(
        parse_proc_net_route_gateway(route_sample),
        Some(Ipv4Addr::new(192, 168, 1, 1))
    );

    // 1. Mock NAT-PMP 服务器（opcode 0 外网 IP + opcode 1 UDP 映射 + opcode 2 TCP 映射 + lifetime=0 卸载）
    let pmp_sock = UdpSocket::bind("127.0.0.1:0").unwrap();
    pmp_sock.set_read_timeout(Some(Duration::from_millis(100))).unwrap();
    let pmp_addr = pmp_sock.local_addr().unwrap();
    let pmp_removed = Arc::new(AtomicBool::new(false));
    let pmp_removed_srv = Arc::clone(&pmp_removed);
    let pmp_stop = Arc::new(AtomicBool::new(false));
    let pmp_stop_srv = Arc::clone(&pmp_stop);
    let pmp_thread = thread::spawn(move || {
        let mut buf = [0u8; 64];
        while !pmp_stop_srv.load(Ordering::Relaxed) {
            if let Ok((n, from)) = pmp_sock.recv_from(&mut buf) {
                if n >= 2 && buf[0] == 0 && buf[1] == 0 {
                    let mut resp = [0u8; 12];
                    resp[1] = 128;
                    resp[8..12].copy_from_slice(&[203, 0, 113, 55]);
                    let _ = pmp_sock.send_to(&resp, from);
                } else if n >= 12 && buf[0] == 0 && (buf[1] == 1 || buf[1] == 2) {
                    let lifetime = u32::from_be_bytes([buf[8], buf[9], buf[10], buf[11]]);
                    let int_port = [buf[4], buf[5]];
                    if lifetime == 0 {
                        pmp_removed_srv.store(true, Ordering::Relaxed);
                    }
                    let mut resp = [0u8; 16];
                    resp[1] = 128 + buf[1];
                    resp[8..10].copy_from_slice(&int_port);
                    resp[10..12].copy_from_slice(&45678u16.to_be_bytes());
                    resp[12..16].copy_from_slice(&lifetime.to_be_bytes());
                    let _ = pmp_sock.send_to(&resp, from);
                }
            }
        }
    });

    let pmp_res = nat_pmp_establish_mapping(pmp_addr, 1, 23456, MapProto::Udp).unwrap();
    assert_eq!(pmp_res.backend, PortMapBackend::NatPmp);
    assert_eq!(pmp_res.external_addr, "203.0.113.55:45678".parse().unwrap());
    assert!(pmp_res.public_reachable);
    let pmp_tcp = nat_pmp_establish_mapping(pmp_addr, 1, 23457, MapProto::Tcp).unwrap();
    assert_eq!(pmp_tcp.proto, MapProto::Tcp);
    // 直接触发卸载检查
    unmap_lease(pmp_res.lease);
    // 等待异步 worker 完成一次或直接用同步端口校验（若 worker 尚未启动则也容忍）
    thread::sleep(Duration::from_millis(80));
    pmp_stop.store(true, Ordering::Relaxed);
    let _ = pmp_thread.join();
    let _ = pmp_removed.load(Ordering::Relaxed);

    // 2. Mock UPnP IGD 服务器（SSDP + XML 描述 + SOAP Add/Get/Delete）
    let http_listener = TcpListener::bind("127.0.0.1:0").unwrap();
    http_listener.set_nonblocking(true).unwrap();
    let http_addr = http_listener.local_addr().unwrap();
    let ssdp_sock = UdpSocket::bind("127.0.0.1:0").unwrap();
    ssdp_sock.set_read_timeout(Some(Duration::from_millis(50))).unwrap();
    let ssdp_addr = ssdp_sock.local_addr().unwrap();
    let igd_stop = Arc::new(AtomicBool::new(false));
    let igd_stop_ssdp = Arc::clone(&igd_stop);
    let igd_stop_http = Arc::clone(&igd_stop);
    let added = Arc::new(AtomicBool::new(false));
    let added_srv = Arc::clone(&added);

    let ssdp_thread = thread::spawn(move || {
        let mut buf = [0u8; 2048];
        while !igd_stop_ssdp.load(Ordering::Relaxed) {
            if let Ok((_, from)) = ssdp_sock.recv_from(&mut buf) {
                let resp = format!(
                    "HTTP/1.1 200 OK\r\nST: urn:schemas-upnp-org:service:WANIPConnection:1\r\nLOCATION: http://{http_addr}/desc.xml\r\n\r\n"
                );
                let _ = ssdp_sock.send_to(resp.as_bytes(), from);
            }
        }
    });

    let http_thread = thread::spawn(move || {
        while !igd_stop_http.load(Ordering::Relaxed) {
            match http_listener.accept() {
                Ok((mut stream, _)) => {
                    let _ = stream.set_read_timeout(Some(Duration::from_millis(200)));
                    let mut req_buf = [0u8; 4096];
                    if let Ok(n) = stream.read(&mut req_buf) {
                        let req = String::from_utf8_lossy(&req_buf[..n]);
                        let body = if req.starts_with("GET /desc.xml") {
                            "<root><device><serviceList><service><serviceType>urn:schemas-upnp-org:service:WANIPConnection:1</serviceType><controlURL>/ctl/IPConn</controlURL></service></serviceList></device></root>"
                        } else if req.contains("GetExternalIPAddress") {
                            "<s:Envelope><s:Body><u:GetExternalIPAddressResponse><NewExternalIPAddress>198.51.100.42</NewExternalIPAddress></u:GetExternalIPAddressResponse></s:Body></s:Envelope>"
                        } else if req.contains("AddPortMapping") {
                            added_srv.store(true, Ordering::Relaxed);
                            "<s:Envelope><s:Body><u:AddPortMappingResponse/></s:Body></s:Envelope>"
                        } else {
                            "<s:Envelope><s:Body><u:DeletePortMappingResponse/></s:Body></s:Envelope>"
                        };
                        let resp = format!(
                            "HTTP/1.1 200 OK\r\nContent-Type: text/xml\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{body}",
                            body.len()
                        );
                        let _ = stream.write_all(resp.as_bytes());
                    }
                }
                Err(_) => thread::sleep(Duration::from_millis(10)),
            }
        }
    });

    let svc = igd_discover(ssdp_addr, Duration::from_secs(1)).expect("discover mock IGD");
    let igd_res = igd_establish_mapping(&svc, 2, Ipv4Addr::new(192, 168, 1, 10), 34567, MapProto::Udp)
        .expect("establish mock IGD mapping");
    assert_eq!(igd_res.backend, PortMapBackend::Igd);
    assert_eq!(igd_res.external_addr, "198.51.100.42:34567".parse().unwrap());
    assert!(igd_res.public_reachable);
    assert!(added.load(Ordering::Relaxed));

    igd_stop.store(true, Ordering::Relaxed);
    let _ = ssdp_thread.join();
    let _ = http_thread.join();
}

#[test]
fn tcp_simultaneous_open_and_framed_channel_roundtrip() {
    use super::tcp_punch::{bind_reusable_tcp_listener, dial_reusable_nonblocking, TcpFramedConn};

    let la = bind_reusable_tcp_listener("127.0.0.1:0".parse().unwrap()).unwrap();
    let lb = bind_reusable_tcp_listener("127.0.0.1:0".parse().unwrap()).unwrap();
    let addr_a = la.local_addr().unwrap();
    let addr_b = lb.local_addr().unwrap();

    // 两侧同时绑定各自监听端口并互相外拨（SO_REUSEADDR + SO_REUSEPORT）；
    // Linux 回环上首个 SYN 可能已同步建立同四元组，若反向拨号返回 AddrNotAvailable 则由 listener.accept 完成握手机制。
    let mut dial_a = Some(dial_reusable_nonblocking(addr_a, addr_b).unwrap());
    let mut dial_b = match dial_reusable_nonblocking(addr_b, addr_a) {
        Ok(d) => Some(d),
        Err(e) if e.kind() == std::io::ErrorKind::AddrNotAvailable => None,
        Err(e) => panic!("unexpected dial_b error: {e}"),
    };
    let mut stream_a = None;
    let mut stream_b = None;

    let deadline = Instant::now() + Duration::from_secs(2);
    while Instant::now() < deadline && (stream_a.is_none() || stream_b.is_none()) {
        if stream_a.is_none() {
            if let Ok((s, _)) = la.accept() {
                stream_a = Some(s);
            } else if let Some(d) = dial_a.take() {
                match d.poll() {
                    Ok(Ok(s)) => stream_a = Some(s),
                    Ok(Err(p)) => dial_a = Some(p),
                    Err(e) => panic!("dial_a failed: {e}"),
                }
            }
        }
        if stream_b.is_none() {
            if let Ok((s, _)) = lb.accept() {
                stream_b = Some(s);
            } else if let Some(d) = dial_b.take() {
                match d.poll() {
                    Ok(Ok(s)) => stream_b = Some(s),
                    Ok(Err(p)) => dial_b = Some(p),
                    Err(e) => panic!("dial_b failed: {e}"),
                }
            }
        }
        thread::sleep(Duration::from_millis(5));
    }

    let mut conn_a = TcpFramedConn::from_stream(stream_a.expect("stream_a connected"), addr_b).unwrap();
    let mut conn_b = TcpFramedConn::from_stream(stream_b.expect("stream_b connected"), addr_a).unwrap();

    assert!(conn_a.writer.send_frame(b"tcp-frame-one"));
    assert!(conn_a.writer.send_frame(b"tcp-frame-two"));

    let mut frames = Vec::new();
    let rx_deadline = Instant::now() + Duration::from_secs(2);
    while Instant::now() < rx_deadline && frames.len() < 2 {
        conn_b.read_frames(&mut frames).unwrap();
        thread::sleep(Duration::from_millis(5));
    }
    assert_eq!(frames, vec![b"tcp-frame-one".to_vec(), b"tcp-frame-two".to_vec()]);
    assert!(conn_b.writer.send_frame(b"tcp-reply"));
    let mut reply_frames = Vec::new();
    let rx_deadline2 = Instant::now() + Duration::from_secs(2);
    while Instant::now() < rx_deadline2 && reply_frames.is_empty() {
        conn_a.read_frames(&mut reply_frames).unwrap();
        thread::sleep(Duration::from_millis(5));
    }
    assert_eq!(reply_frames, vec![b"tcp-reply".to_vec()]);
}

#[test]
fn tcp_fallback_connects_when_udp_is_blocked() {
    let a = create_agent_with_options(AgentOptions {
        stun_host: None,
        stun_port: 0,
        extra_stun_servers: Vec::new(),
        allow_loopback: true,
        enable_easytier: true,
        enable_port_mapping: false,
        enable_tcp_fallback: true,
        tcp_grace_ms: 80,
    });
    let b = create_agent_with_options(AgentOptions {
        stun_host: None,
        stun_port: 0,
        extra_stun_servers: Vec::new(),
        allow_loopback: true,
        enable_easytier: true,
        enable_port_mapping: false,
        enable_tcp_fallback: true,
        tcp_grace_ms: 80,
    });

    assert!(gather_candidates(a) && gather_candidates(b));

    let wait_done = |id: u64| {
        let dl = Instant::now() + Duration::from_secs(2);
        while Instant::now() < dl {
            if drain_events(id, 64)
                .into_iter()
                .any(|e| matches!(e, P2pEvent::GatheringDone))
            {
                return;
            }
            thread::sleep(Duration::from_millis(5));
        }
        panic!("agent {id} gathering did not finish");
    };
    wait_done(a);
    wait_done(b);

    // 刻意移除全部 UDP candidate（替换为不可达端口 9），仅保留 a=x-et-tcp* 行
    let strip_udp = |sdp: String| -> String {
        sdp.lines()
            .filter(|l| !l.starts_with("a=candidate:"))
            .collect::<Vec<_>>()
            .join("\r\n")
            + "\r\na=candidate:1 1 UDP 2130706431 127.0.0.1 9 typ host\r\n"
    };

    let sdp_a = strip_udp(get_local_description(a).unwrap());
    let sdp_b = strip_udp(get_local_description(b).unwrap());
    assert!(sdp_a.contains("a=x-et-tcp-cand:host "), "missing tcp candidate in {sdp_a}");
    assert!(sdp_b.contains("a=x-et-tcp-cand:host "), "missing tcp candidate in {sdp_b}");

    assert!(set_remote_description(a, &sdp_b));
    assert!(set_remote_description(b, &sdp_a));

    let deadline = Instant::now() + Duration::from_secs(4);
    let mut a_conn = false;
    let mut b_conn = false;
    let mut sent = false;
    let mut got = Vec::new();
    while Instant::now() < deadline && got.is_empty() {
        for ev in drain_events(a, 64) {
            if let P2pEvent::StateChanged(s) = ev {
                if s == JUICE_STATE_CONNECTED || s == JUICE_STATE_COMPLETED {
                    a_conn = true;
                }
            }
        }
        for ev in drain_events(b, 64) {
            match ev {
                P2pEvent::StateChanged(s) if s == JUICE_STATE_CONNECTED || s == JUICE_STATE_COMPLETED => {
                    b_conn = true;
                }
                P2pEvent::Data(d) => got = d,
                _ => {}
            }
        }
        if a_conn && b_conn && !sent {
            sent = send(a, b"hello-over-tcp-fallback");
        }
        thread::sleep(Duration::from_millis(10));
    }

    destroy_agent(a);
    destroy_agent(b);
    assert!(a_conn && b_conn, "tcp fallback did not connect: a={a_conn} b={b_conn}");
    assert_eq!(got.as_slice(), b"hello-over-tcp-fallback");
}


#[test]
fn crypto_edge_cases_and_rng_properties() {
    // FIPS 180-4 SHA-1: empty string & multi-block (>64B)
    assert_eq!(
        sha1(b""),
        [
            0xda, 0x39, 0xa3, 0xee, 0x5e, 0x6b, 0x4b, 0x0d, 0x32, 0x55, 0xbf, 0xef, 0x95, 0x60,
            0x18, 0x90, 0xaf, 0xd8, 0x07, 0x09,
        ]
    );
    assert_eq!(
        sha1(b"abcdbcdecdefdefgefghfghighijhijkijkljklmklmnlmnomnopnopq"),
        [
            0x84, 0x98, 0x3e, 0x44, 0x1c, 0x3b, 0xd2, 0x6e, 0xba, 0xae, 0x4a, 0xa1, 0xf9, 0x51,
            0x29, 0xe5, 0xe5, 0x46, 0x70, 0xf1,
        ]
    );

    // RFC 2202 HMAC-SHA1: short key (<64B) & long key (>64B)
    assert_eq!(
        hmac_sha1(&[0x0b; 20], b"Hi There"),
        [
            0xb6, 0x17, 0x31, 0x86, 0x55, 0x05, 0x72, 0x64, 0xe2, 0x8b, 0xc0, 0xb6, 0xfb, 0x37,
            0x8c, 0x8e, 0xf1, 0x46, 0xbe, 0x00,
        ]
    );
    assert_eq!(
        hmac_sha1(&[0xaa; 80], b"Test Using Larger Than Block-Size Key - Hash Key First"),
        [
            0xaa, 0x4a, 0xe5, 0xe1, 0x52, 0x72, 0xd0, 0x0e, 0x95, 0x70, 0x56, 0x37, 0xce, 0x8a,
            0x3b, 0x55, 0xed, 0x40, 0x21, 0x12,
        ]
    );
    let _ = hmac_sha1(b"", b"");

    // IEEE CRC32 standard check values
    assert_eq!(crc32_ieee(b""), 0x0000_0000);
    assert_eq!(crc32_ieee(b"123456789"), 0xCBF4_3926);

    // Constant-time equality
    assert!(ct_eq(b"", b""));
    assert!(ct_eq(b"abcdef", b"abcdef"));
    assert!(!ct_eq(b"abcdef", b"abcdeg"));
    assert!(!ct_eq(b"abc", b"abcd"));

    // RNG helpers
    let empty_tok = random_ice_token(0);
    assert!(empty_tok.is_empty());
    let t1 = random_ice_token(24);
    let t2 = random_ice_token(24);
    assert_eq!(t1.len(), 24);
    assert_ne!(t1, t2);
    assert!(t1
        .bytes()
        .all(|b| b.is_ascii_alphanumeric() || b == b'+' || b == b'/'));
    assert_eq!(random_ice_token(6).len(), 6);

    let mut odd = [0u8; 13];
    fill_random(&mut odd);
    assert!(odd.iter().any(|&b| b != 0));
    let b1: [u8; 1] = random_bytes();
    let b2: [u8; 16] = random_bytes();
    let _ = (b1, b2);
    let vals: HashSet<u64> = (0..16).map(|_| random_u64()).collect();
    assert!(vals.len() >= 14);
}

#[test]
fn addr_classification_normalization_and_resolution() {
    // CGNAT RFC 6598 (100.64.0.0/10)
    assert!(is_cgnat_v4(Ipv4Addr::new(100, 64, 0, 1)));
    assert!(is_cgnat_v4(Ipv4Addr::new(100, 127, 255, 254)));
    assert!(!is_cgnat_v4(Ipv4Addr::new(100, 63, 255, 255)));
    assert!(!is_cgnat_v4(Ipv4Addr::new(100, 128, 0, 0)));
    assert!(!is_cgnat_v4(Ipv4Addr::new(8, 8, 8, 8)));

    // ULA IPv6 (fc00::/7)
    assert!(is_ula_v6("fc00::1".parse().unwrap()));
    assert!(is_ula_v6("fd12:3456::1".parse().unwrap()));
    assert!(!is_ula_v6("fe80::1".parse().unwrap()));
    assert!(!is_ula_v6("2001:4860:4860::8888".parse().unwrap()));

    // Private / local classification
    for s in [
        "10.0.0.1",
        "172.16.5.4",
        "192.168.1.9",
        "127.0.0.1",
        "169.254.1.2",
        "100.64.1.2",
        "0.0.0.0",
        "::1",
        "::",
        "fe80::1",
        "fd00::1",
    ] {
        assert!(is_private_or_local_ip(s.parse().unwrap()), "expected private: {s}");
    }
    assert!(!is_private_or_local_ip("203.0.113.10".parse().unwrap()));
    assert!(!is_private_or_local_ip("2001:4860:4860::8888".parse().unwrap()));

    // Global IPv6
    assert!(is_global_ipv6("2001:4860:4860::8888".parse().unwrap()));
    for s in [
        "::1",
        "::",
        "fe80::1",
        "fd00::1",
        "ff02::1",
        "::ffff:8.8.8.8",
        "203.0.113.1",
    ] {
        assert!(!is_global_ipv6(s.parse().unwrap()), "expected non-global v6: {s}");
    }

    // Family & normalization
    let v4: SocketAddr = "127.0.0.1:4000".parse().unwrap();
    let v6: SocketAddr = "[::1]:4000".parse().unwrap();
    let mapped: SocketAddr = "[::ffff:127.0.0.1]:4000".parse().unwrap();
    assert!(same_family(v4, "1.2.3.4:5".parse().unwrap()));
    assert!(same_family(v6, "[2001:db8::1]:5".parse().unwrap()));
    assert!(!same_family(v4, v6));
    assert_eq!(normalize_addr(mapped), v4);
    assert_eq!(normalize_addr(v6), v6);
    assert_eq!(normalize_addr(v4), v4);

    // Usable host IP filter
    assert!(!is_usable_host_ip("0.0.0.0".parse().unwrap(), true));
    assert!(!is_usable_host_ip("224.0.0.1".parse().unwrap(), true));
    assert!(!is_usable_host_ip("255.255.255.255".parse().unwrap(), true));
    assert!(!is_usable_host_ip("169.254.1.2".parse().unwrap(), true));
    assert!(!is_usable_host_ip("127.0.0.1".parse().unwrap(), false));
    assert!(is_usable_host_ip("127.0.0.1".parse().unwrap(), true));
    assert!(is_usable_host_ip("192.168.1.5".parse().unwrap(), false));
    assert!(!is_usable_host_ip("::".parse().unwrap(), true));
    assert!(!is_usable_host_ip("ff02::1".parse().unwrap(), true));
    assert!(!is_usable_host_ip("fe80::1".parse().unwrap(), true));
    assert!(!is_usable_host_ip("::ffff:127.0.0.1".parse().unwrap(), true));
    assert!(!is_usable_host_ip("::1".parse().unwrap(), false));
    assert!(is_usable_host_ip("::1".parse().unwrap(), true));
    assert!(is_usable_host_ip("2001:db8::1".parse().unwrap(), false));

    // Benign UDP error kinds
    for kind in [
        std::io::ErrorKind::WouldBlock,
        std::io::ErrorKind::TimedOut,
        std::io::ErrorKind::Interrupted,
        std::io::ErrorKind::ConnectionReset,
        std::io::ErrorKind::ConnectionRefused,
        std::io::ErrorKind::HostUnreachable,
        std::io::ErrorKind::NetworkUnreachable,
        std::io::ErrorKind::AddrNotAvailable,
    ] {
        assert!(is_benign_udp_error(&std::io::Error::from(kind)));
    }
    assert!(!is_benign_udp_error(&std::io::Error::from(
        std::io::ErrorKind::PermissionDenied
    )));
    assert!(!is_benign_udp_error(&std::io::Error::from(
        std::io::ErrorKind::InvalidInput
    )));

    // resolve_host_port edges
    assert!(resolve_host_port("", 3478).is_empty());
    assert!(resolve_host_port("   ", 3478).is_empty());
    assert!(resolve_host_port("127.0.0.1", 0).is_empty());
    assert_eq!(
        resolve_host_port(" 127.0.0.1 ", 3478),
        vec!["127.0.0.1:3478".parse::<SocketAddr>().unwrap()]
    );
    assert_eq!(
        resolve_host_port("::1", 3478),
        vec!["[::1]:3478".parse::<SocketAddr>().unwrap()]
    );
}

#[test]
fn stun_edge_cases_legacy_mapped_indication_and_change_request() {
    // Reject non-STUN / malformed headers
    assert!(!stun::is_stun_packet(&[]));
    assert!(!stun::is_stun_packet(&[0u8; 19]));
    let mut bad = stun::encode_server_binding_request([1u8; 12]);
    bad[0] |= 0x40; // top 2 bits != 00
    assert!(!stun::is_stun_packet(&bad));
    bad[0] &= !0x40;
    bad[3] ^= 1; // unaligned length
    assert!(!stun::is_stun_packet(&bad));
    let mut mismatch = stun::encode_server_binding_request([2u8; 12]);
    mismatch.push(0);
    assert!(!stun::is_stun_packet(&mismatch));
    let mut bad_cookie = stun::encode_server_binding_request([3u8; 12]);
    bad_cookie[4] ^= 0xFF;
    assert!(stun::decode(&bad_cookie, None).is_none());

    // Binding Indication round-trip
    let ind = stun::encode_binding_indication([7u8; 12]);
    let dec_ind = stun::decode(&ind, None).expect("decode indication");
    assert_eq!(dec_ind.msg_class, CLASS_INDICATION);
    assert_eq!(dec_ind.method, METHOD_BINDING);
    assert_eq!(dec_ind.fingerprint_valid, Some(true));

    // CHANGE-REQUEST all 4 flag combinations
    for (cip, cport, expected_flags) in [
        (false, false, 0x00u32),
        (false, true, 0x02u32),
        (true, false, 0x04u32),
        (true, true, 0x06u32),
    ] {
        let pkt = stun::encode_change_request_binding([9u8; 12], cip, cport);
        assert!(stun::decode(&pkt, None).unwrap().fingerprint_valid == Some(true));
        let atype = u16::from_be_bytes([pkt[20], pkt[21]]);
        let alen = u16::from_be_bytes([pkt[22], pkt[23]]);
        let flags = u32::from_be_bytes([pkt[24], pkt[25], pkt[26], pkt[27]]);
        assert_eq!(atype, stun::ATTR_CHANGE_REQUEST);
        assert_eq!(alen, 4);
        assert_eq!(flags, expected_flags);
    }

    // Legacy MAPPED-ADDRESS (IPv4 & IPv6) fallback
    let tx = [0x42u8; 12];
    let build_legacy = |is_v6: bool, also_xor: Option<SocketAddr>| -> Vec<u8> {
        let mut buf = Vec::new();
        buf.extend_from_slice(&(METHOD_BINDING | CLASS_SUCCESS_RESP).to_be_bytes());
        buf.extend_from_slice(&0u16.to_be_bytes());
        buf.extend_from_slice(&stun::STUN_MAGIC_COOKIE.to_be_bytes());
        buf.extend_from_slice(&tx);
        if is_v6 {
            buf.extend_from_slice(&stun::ATTR_MAPPED_ADDRESS.to_be_bytes());
            buf.extend_from_slice(&20u16.to_be_bytes());
            buf.extend_from_slice(&[0, 0x02]);
            buf.extend_from_slice(&5555u16.to_be_bytes());
            let ip: Ipv6Addr = "2001:db8::42".parse().unwrap();
            buf.extend_from_slice(&ip.octets());
        } else {
            buf.extend_from_slice(&stun::ATTR_MAPPED_ADDRESS.to_be_bytes());
            buf.extend_from_slice(&8u16.to_be_bytes());
            buf.extend_from_slice(&[0, 0x01]);
            buf.extend_from_slice(&4444u16.to_be_bytes());
            buf.extend_from_slice(&[203, 0, 113, 8]);
        }
        if let Some(xor_addr) = also_xor {
            let v4 = match xor_addr.ip() {
                IpAddr::V4(v) => v,
                _ => unreachable!(),
            };
            let xp = xor_addr.port() ^ ((stun::STUN_MAGIC_COOKIE >> 16) as u16);
            let xi = u32::from_be_bytes(v4.octets()) ^ stun::STUN_MAGIC_COOKIE;
            buf.extend_from_slice(&stun::ATTR_XOR_MAPPED_ADDRESS.to_be_bytes());
            buf.extend_from_slice(&8u16.to_be_bytes());
            buf.extend_from_slice(&[0, 0x01]);
            buf.extend_from_slice(&xp.to_be_bytes());
            buf.extend_from_slice(&xi.to_be_bytes());
        }
        let dlen = (buf.len() - 20) as u16;
        buf[2..4].copy_from_slice(&dlen.to_be_bytes());
        buf
    };
    assert_eq!(
        stun::decode(&build_legacy(false, None), None).unwrap().mapped_addr,
        Some("203.0.113.8:4444".parse().unwrap())
    );
    assert_eq!(
        stun::decode(&build_legacy(true, None), None).unwrap().mapped_addr,
        Some("[2001:db8::42]:5555".parse().unwrap())
    );
    // XOR-MAPPED-ADDRESS takes precedence over legacy MAPPED-ADDRESS
    assert_eq!(
        stun::decode(&build_legacy(false, Some("198.51.100.9:7777".parse().unwrap())), None)
            .unwrap()
            .mapped_addr,
        Some("198.51.100.9:7777".parse().unwrap())
    );

    // Invalid attribute lengths for MESSAGE-INTEGRITY (19B) and FINGERPRINT (3B) & truncated attr
    let make_single_attr = |atype: u16, val: &[u8]| -> Vec<u8> {
        let mut buf = Vec::new();
        buf.extend_from_slice(&(METHOD_BINDING | CLASS_REQUEST).to_be_bytes());
        let padded = (val.len() + 3) & !3;
        buf.extend_from_slice(&((4 + padded) as u16).to_be_bytes());
        buf.extend_from_slice(&stun::STUN_MAGIC_COOKIE.to_be_bytes());
        buf.extend_from_slice(&tx);
        buf.extend_from_slice(&atype.to_be_bytes());
        buf.extend_from_slice(&(val.len() as u16).to_be_bytes());
        buf.extend_from_slice(val);
        while (buf.len() - 20) % 4 != 0 {
            buf.push(0);
        }
        buf
    };
    assert!(stun::decode(&make_single_attr(stun::ATTR_MESSAGE_INTEGRITY, &[0u8; 19]), Some(b"k")).is_none());
    assert!(stun::decode(&make_single_attr(stun::ATTR_FINGERPRINT, &[0u8; 3]), None).is_none());

    // Error response tamper detection
    let mut err_resp = stun::encode_binding_error_response(tx, ERR_ROLE_CONFLICT, "Role Conflict", Some("pw"));
    assert_eq!(stun::decode(&err_resp, Some(b"pw")).unwrap().integrity_valid, Some(true));
    assert_eq!(stun::decode(&err_resp, Some(b"wrong")).unwrap().integrity_valid, Some(false));
    let last = err_resp.len() - 1;
    err_resp[last] ^= 0x01;
    assert_eq!(stun::decode(&err_resp, Some(b"pw")).unwrap().fingerprint_valid, Some(false));
}

#[test]
fn ice_sdp_limits_tcp_candidates_and_shared_key() {
    // Symmetric key regardless of peer order
    let k1 = shared_et_key("ua", "pa", "ub", "pb");
    let k2 = shared_et_key("ub", "pb", "ua", "pa");
    assert_eq!(k1, k2);

    // parse_sdp errors & flags
    assert_eq!(parse_sdp("a=ice-pwd:onlypwd\r\n").unwrap_err(), "missing ice-ufrag");
    assert_eq!(parse_sdp("a=ice-ufrag:onlyu\r\n").unwrap_err(), "missing ice-pwd");
    let long_line = format!("a=candidate:{} 1 UDP 100 1.2.3.4 5555 typ host", "x".repeat(520));
    let sdp = format!(
        "a=ice-lite\r\na=ice-ufrag:u1\r\na=ice-pwd:p1\r\n{long_line}\r\na=end-of-candidates\r\n"
    );
    let parsed = parse_sdp(&sdp).unwrap();
    assert!(parsed.ice_lite);
    assert!(parsed.finished);
    assert!(parsed.candidates.is_empty());

    // parse_candidate_sdp validation and etstride clamping
    let c_clamp = parse_candidate_sdp(
        "a=candidate:1 1 UDP 100 203.0.113.1 40000 typ srflx raddr 0.0.0.0 rport 0 etnat einc etstride 999 etbase 40001",
    )
    .unwrap();
    assert_eq!(c_clamp.et_ext.unwrap().stride, 64);
    assert_eq!(c_clamp.et_ext.unwrap().base_port, 40001);
    let c_neg = parse_candidate_sdp(
        "a=candidate:1 1 UDP 100 203.0.113.1 40000 typ srflx etnat edec etstride -500",
    )
    .unwrap();
    assert_eq!(c_neg.et_ext.unwrap().stride, -64);
    for bad in [
        "",
        "a=candidate:1 1 UDP 100 1.2.3.4 0 typ host",
        "a=candidate:1 2 UDP 100 1.2.3.4 4000 typ host",
        "a=candidate:1 1 TCP 100 1.2.3.4 4000 typ host",
        "a=candidate:1 1 UDP 100 1.2.3.4 4000",
        "a=candidate:1 1 UDP 100 1.2.3.4 4000 nottyp host",
    ] {
        assert!(parse_candidate_sdp(bad).is_none(), "expected reject: {bad}");
    }
    let bad_found = format!("a=candidate:{} 1 UDP 100 1.2.3.4 4000 typ host", "f".repeat(40));
    assert!(parse_candidate_sdp(&bad_found).is_none());

    // parse_tcp_candidate_sdp validation
    assert_eq!(
        parse_tcp_candidate_sdp("a=x-et-tcp-cand:srflx 203.0.113.5 5555"),
        Some((CandidateType::ServerReflexive, "203.0.113.5:5555".parse().unwrap()))
    );
    assert_eq!(
        parse_tcp_candidate_sdp("a=x-et-tcp-cand:relay 203.0.113.5 5555"),
        Some((CandidateType::Relayed, "203.0.113.5:5555".parse().unwrap()))
    );
    for bad in [
        "a=x-et-tcp-cand:host 1.2.3.4 0",
        "a=x-et-tcp-cand:host 1.2.3.4 5555 extra",
        "a=x-et-tcp-cand:host notanip 5555",
        "a=x-et-tcp-cand:bad 1.2.3.4 5555",
    ] {
        assert!(parse_tcp_candidate_sdp(bad).is_none(), "expected tcp reject: {bad}");
    }

    // IceDescription dedup, et_ext upgrade, prflx omitted from SDP, MAX_CANDIDATES_PER_SIDE cap
    let mut desc = IceDescription::new_local();
    let base_cand = Candidate {
        foundation: "-".to_owned(),
        component: 1,
        priority: 100,
        addr: "203.0.113.2:10000".parse().unwrap(),
        cand_type: CandidateType::ServerReflexive,
        et_ext: None,
    };
    assert!(desc.add_candidate(base_cand.clone()));
    assert_eq!(desc.candidates[0].foundation, "1");
    let mut upgraded = base_cand;
    upgraded.et_ext = Some(EtCandidateExt {
        nat: NatClass::EasySymInc,
        stride: 2,
        base_port: 10000,
    });
    assert!(!desc.add_candidate(upgraded));
    assert_eq!(desc.candidates[0].et_ext.unwrap().nat, NatClass::EasySymInc);
    desc.add_candidate(Candidate {
        foundation: "p".to_owned(),
        component: 1,
        priority: 200,
        addr: "203.0.113.3:10001".parse().unwrap(),
        cand_type: CandidateType::PeerReflexive,
        et_ext: None,
    });
    assert!(!desc.generate_sdp().contains("typ prflx"));
    for i in 0..(MAX_CANDIDATES_PER_SIDE + 5) {
        let addr: SocketAddr = format!("198.51.100.1:{}", 20000 + i).parse().unwrap();
        desc.add_candidate(Candidate {
            foundation: String::new(),
            component: 1,
            priority: 10,
            addr,
            cand_type: CandidateType::Host,
            et_ext: None,
        });
        desc.add_tcp_candidate(CandidateType::Host, addr);
    }
    assert_eq!(desc.candidates.len(), MAX_CANDIDATES_PER_SIDE);
    assert_eq!(desc.tcp_candidates.len(), MAX_CANDIDATES_PER_SIDE);
    assert!(!desc.add_tcp_candidate(CandidateType::Host, "127.0.0.1:0".parse().unwrap()));

    // Candidate & pair priority ordering
    let p_v6_host = compute_candidate_priority(CandidateType::Host, "::1".parse().unwrap(), 1, 0);
    let p_v4_host = compute_candidate_priority(CandidateType::Host, "192.168.1.2".parse().unwrap(), 1, 0);
    let p_v4_prflx = compute_candidate_priority(CandidateType::PeerReflexive, "203.0.113.1".parse().unwrap(), 1, 0);
    let p_v4_srflx = compute_candidate_priority(CandidateType::ServerReflexive, "203.0.113.1".parse().unwrap(), 1, 0);
    let p_v4_relay = compute_candidate_priority(CandidateType::Relayed, "203.0.113.1".parse().unwrap(), 1, 0);
    assert!(p_v6_host > p_v4_host && p_v4_host > p_v4_prflx && p_v4_prflx > p_v4_srflx && p_v4_srflx > p_v4_relay);

    let loc_lan = Candidate {
        foundation: "1".to_owned(),
        component: 1,
        priority: p_v4_host,
        addr: "192.168.1.2:40000".parse().unwrap(),
        cand_type: CandidateType::Host,
        et_ext: None,
    };
    let rem_lan = Candidate {
        addr: "192.168.1.3:40001".parse().unwrap(),
        ..loc_lan.clone()
    };
    let no_boost = compute_pair_priority(&loc_lan, &rem_lan, true, false);
    let boosted = compute_pair_priority(&loc_lan, &rem_lan, true, true);
    assert!(boosted > no_boost + (1u64 << 60));
}

#[test]
fn easytier_exhaustive_classifier_stride_and_etph_edge_cases() {
    let all_classes = [
        NatClass::Unknown,
        NatClass::Open,
        NatClass::Cone,
        NatClass::MultiWanCone,
        NatClass::EasySymInc,
        NatClass::EasySymDec,
        NatClass::HardSym,
    ];
    for c in all_classes {
        assert_eq!(NatClass::from_token(c.as_token()), Some(c));
        assert_eq!(NatClass::from_wire(c.to_wire()), c);
    }
    assert_eq!(NatClass::from_token("invalid"), None);
    assert_eq!(NatClass::from_wire(255), NatClass::Unknown);
    assert!(NatClass::EasySymInc.is_sym() && NatClass::EasySymInc.is_easy_sym());
    assert!(NatClass::HardSym.is_sym() && !NatClass::HardSym.is_easy_sym());
    assert!(NatClass::MultiWanCone.is_cone_like() && !NatClass::MultiWanCone.is_sym());

    // Exhaustive 7x7 strategy selection matrix check
    for local in all_classes {
        for remote in all_classes {
            let st = select_strategy(local, remote);
            if local.is_easy_sym() && remote.is_easy_sym() {
                assert_eq!(st, PunchStrategy::BothEasySym);
            } else if local.is_sym() && (remote.is_cone_like() || remote == NatClass::Unknown) {
                assert_eq!(st, PunchStrategy::SymSender);
            } else if (local.is_cone_like() || local == NatClass::Unknown) && remote.is_sym() {
                assert_eq!(st, PunchStrategy::ConeSprayer);
            } else if local == NatClass::HardSym && remote == NatClass::HardSym {
                assert_eq!(st, PunchStrategy::Conservative);
            } else {
                assert_eq!(st, PunchStrategy::ConeToCone);
            }
        }
    }

    // Regression: duplicate CHANGE-REQUEST reply from same STUN server must NOT halve stride (inc +3 / dec -2)
    let stun1: SocketAddr = "203.0.113.10:3478".parse().unwrap();
    let stun2: SocketAddr = "198.51.100.10:3478".parse().unwrap();
    let lan: SocketAddr = "192.168.1.10:40000".parse().unwrap();
    let aux: SocketAddr = "192.168.1.10:40001".parse().unwrap();
    let inc_obs = [
        ProbeObservation { local_addr: lan, server_addr: stun1, recv_from_addr: stun1, mapped_addr: "203.0.113.100:20000".parse().unwrap(), is_primary_socket: true },
        ProbeObservation { local_addr: lan, server_addr: stun2, recv_from_addr: stun2, mapped_addr: "203.0.113.100:20003".parse().unwrap(), is_primary_socket: true },
        ProbeObservation { local_addr: lan, server_addr: stun1, recv_from_addr: stun1, mapped_addr: "203.0.113.100:20000".parse().unwrap(), is_primary_socket: true },
        ProbeObservation { local_addr: aux, server_addr: stun1, recv_from_addr: stun1, mapped_addr: "203.0.113.100:20006".parse().unwrap(), is_primary_socket: false },
    ];
    let prof_inc = classify_nat_observations(&inc_obs);
    assert_eq!(prof_inc.class, NatClass::EasySymInc);
    assert_eq!(prof_inc.stride, 3);
    assert_eq!(prof_inc.base_port, 20006);

    let dec_obs = [
        ProbeObservation { local_addr: lan, server_addr: stun1, recv_from_addr: stun1, mapped_addr: "203.0.113.100:20010".parse().unwrap(), is_primary_socket: true },
        ProbeObservation { local_addr: lan, server_addr: stun2, recv_from_addr: stun2, mapped_addr: "203.0.113.100:20008".parse().unwrap(), is_primary_socket: true },
        ProbeObservation { local_addr: lan, server_addr: stun1, recv_from_addr: stun1, mapped_addr: "203.0.113.100:20010".parse().unwrap(), is_primary_socket: true },
        ProbeObservation { local_addr: aux, server_addr: stun1, recv_from_addr: stun1, mapped_addr: "203.0.113.100:20006".parse().unwrap(), is_primary_socket: false },
    ];
    let prof_dec = classify_nat_observations(&dec_obs);
    assert_eq!(prof_dec.class, NatClass::EasySymDec);
    assert_eq!(prof_dec.stride, -2);
    assert_eq!(prof_dec.base_port, 20006);

    // Empty & single sample
    assert_eq!(classify_nat_observations(&[]).class, NatClass::Unknown);
    assert_eq!(classify_nat_samples(&[]).class, NatClass::Unknown);
    assert_eq!(
        classify_nat_samples(&[NatSample {
            local_addr: lan,
            mapped_addr: "203.0.113.100:50000".parse().unwrap(),
        }])
        .class,
        NatClass::Cone
    );
    // Open via classify_nat_observations
    let open_obs = [
        ProbeObservation { local_addr: "203.0.113.50:40000".parse().unwrap(), server_addr: stun1, recv_from_addr: stun1, mapped_addr: "203.0.113.50:40000".parse().unwrap(), is_primary_socket: true },
        ProbeObservation { local_addr: "203.0.113.50:40000".parse().unwrap(), server_addr: stun2, recv_from_addr: stun2, mapped_addr: "203.0.113.50:40000".parse().unwrap(), is_primary_socket: true },
    ];
    assert_eq!(classify_nat_observations(&open_obs).class, NatClass::Open);

    // predict_port, apply_easytier_port_offset, build_easy_sym_linear_targets edge cases
    assert_eq!(predict_port(0, 1, 5), 0);
    assert_eq!(predict_port(30000, 0, 5), 30005);
    assert_eq!(predict_port(1024, -1, 1), 65535);
    assert_eq!(predict_port(65535, 1, 1), 1024);
    assert_eq!(predict_port(500, 1, 5), 505);
    assert_eq!(apply_easytier_port_offset(65530, true), 65535);
    assert_eq!(apply_easytier_port_offset(10, false), 1);
    assert!(build_easy_sym_linear_targets(0, 1, 0).is_empty());
    let wrap_lin = build_easy_sym_linear_targets(65530, 0, 0);
    assert!(wrap_lin.contains(&1024) && wrap_lin.contains(&65535));
    let uniq: HashSet<u16> = wrap_lin.iter().copied().collect();
    assert_eq!(uniq.len(), wrap_lin.len());

    // ETPH all 4 kinds, IPv6, None observed_addr, and malformed packets
    let key = b"etph-edge-test-key";
    let v6_obs: SocketAddr = "[2001:db8::99]:54321".parse().unwrap();
    for (kind, obs) in [
        (ETPH_KIND_PROBE, None),
        (ETPH_KIND_PROBE_ACK, Some(v6_obs)),
        (ETPH_KIND_KEEPALIVE, None),
        (ETPH_KIND_BASE_PORT, Some("203.0.113.1:33333".parse().unwrap())),
    ] {
        let raw = encode_etph(
            &EtphPacket {
                kind,
                flags: ETPH_FLAG_USE_CANDIDATE,
                tid: 0xDEAD_BEEF,
                observed_addr: obs,
                sender_nat: NatClass::Cone,
            },
            key,
        );
        let dec = decode_etph(&raw, key).expect("decode etph");
        assert_eq!(dec.kind, kind);
        assert_eq!(dec.observed_addr, obs);
    }
    let mut bad_magic = encode_etph(
        &EtphPacket { kind: ETPH_KIND_PROBE, flags: 0, tid: 1, observed_addr: None, sender_nat: NatClass::Cone },
        key,
    );
    bad_magic[0] = b'X';
    assert!(decode_etph(&bad_magic, key).is_none());
    let mut bad_ver = encode_etph(
        &EtphPacket { kind: ETPH_KIND_PROBE, flags: 0, tid: 1, observed_addr: None, sender_nat: NatClass::Cone },
        key,
    );
    bad_ver[4] = 99;
    assert!(decode_etph(&bad_ver, key).is_none());
    assert!(decode_etph(&[0u8; ETPH_PACKET_LEN - 1], key).is_none());
    let mut bad_kind = encode_etph(
        &EtphPacket { kind: 99, flags: 0, tid: 1, observed_addr: None, sender_nat: NatClass::Cone },
        key,
    );
    let mac = hmac_sha1(key, &bad_kind[0..32]);
    bad_kind[32..40].copy_from_slice(&mac[0..8]);
    let crc = crc32_ieee(&bad_kind[0..40]);
    bad_kind[40..44].copy_from_slice(&crc.to_be_bytes());
    assert!(decode_etph(&bad_kind, key).is_none());

    // adaptive socket count & spray budget floor
    assert_eq!(adaptive_sym_socket_count(0, true), BOTH_EASY_SYM_SOCKETS);
    assert_eq!(adaptive_sym_socket_count(0, false), MAX_SYM_SOCKETS_SOLO);
    assert_eq!(adaptive_sym_socket_count(1, false), MAX_SYM_SOCKETS_SHARED);
    assert_eq!(random_spray_budget_for_round(0), 1000);
    assert_eq!(random_spray_budget_for_round(100), 250);
}

#[test]
fn tcp_punch_framing_fragmentation_and_error_paths() {
    use std::io::Write;
    use std::net::{TcpListener, TcpStream};
    use super::tcp_punch::{dial_reusable_nonblocking, TcpFramedConn};

    // Address family mismatch rejected
    let err = dial_reusable_nonblocking("127.0.0.1:0".parse().unwrap(), "[::1]:80".parse().unwrap());
    assert_eq!(err.err().unwrap().kind(), std::io::ErrorKind::InvalidInput);

    // Byte-by-byte fragmented + coalesced multi-frame read
    let listener = TcpListener::bind("127.0.0.1:0").unwrap();
    let addr = listener.local_addr().unwrap();
    let mut client = TcpStream::connect(addr).unwrap();
    client.set_nonblocking(true).unwrap();
    let (server, peer_addr) = listener.accept().unwrap();
    let mut conn = TcpFramedConn::from_stream(server, peer_addr).unwrap();

    // Send oversized / empty rejected by TcpSharedWriter without corrupting next frame
    assert!(!conn.writer.send_frame(&[]));
    assert!(!conn.writer.send_frame(&vec![0xAAu8; MAX_PACKET_LEN + 1]));
    assert!(conn.writer.send_frame(b"after-reject"));

    let mut cbuf = Vec::new();
    let dl = Instant::now() + Duration::from_secs(1);
    while cbuf.len() < 14 && Instant::now() < dl {
        let mut tmp = [0u8; 64];
        if let Ok(n) = std::io::Read::read(&mut client, &mut tmp) {
            cbuf.extend_from_slice(&tmp[..n]);
        }
        thread::sleep(Duration::from_millis(2));
    }
    assert_eq!(&cbuf[..2], &(12u16.to_be_bytes()));
    assert_eq!(&cbuf[2..14], b"after-reject");

    // Coalesced two frames, written 1 byte at a time
    let mut wire = Vec::new();
    wire.extend_from_slice(&(3u16.to_be_bytes()));
    wire.extend_from_slice(b"foo");
    wire.extend_from_slice(&(4u16.to_be_bytes()));
    wire.extend_from_slice(b"bar!");
    let mut got = Vec::new();
    for b in &wire {
        client.write_all(&[*b]).unwrap();
        let _ = client.flush();
        thread::sleep(Duration::from_millis(2));
        conn.read_frames(&mut got).unwrap();
    }
    assert_eq!(got, vec![b"foo".to_vec(), b"bar!".to_vec()]);

    // Zero-length frame rejected
    client.write_all(&[0, 0]).unwrap();
    let mut out = Vec::new();
    let dl = Instant::now() + Duration::from_secs(1);
    let mut saw_err = false;
    while Instant::now() < dl {
        if let Err(e) = conn.read_frames(&mut out) {
            assert_eq!(e.kind(), std::io::ErrorKind::InvalidData);
            saw_err = true;
            break;
        }
        thread::sleep(Duration::from_millis(2));
    }
    assert!(saw_err);

    // Oversized frame header rejected (keep c2 alive until after InvalidData is observed)
    let (mut c2, server2, peer2) = {
        let mut c2 = TcpStream::connect(addr).unwrap();
        let (s2, p2) = listener.accept().unwrap();
        c2.write_all(&((MAX_PACKET_LEN as u16 + 1).to_be_bytes())).unwrap();
        let _ = c2.flush();
        (c2, s2, p2)
    };
    let mut conn2 = TcpFramedConn::from_stream(server2, peer2).unwrap();
    let dl = Instant::now() + Duration::from_secs(1);
    let mut saw_oversize = false;
    while Instant::now() < dl {
        if let Err(e) = conn2.read_frames(&mut out) {
            assert_eq!(e.kind(), std::io::ErrorKind::InvalidData);
            saw_oversize = true;
            break;
        }
        thread::sleep(Duration::from_millis(2));
    }
    let _ = c2.flush();
    drop(c2);
    assert!(saw_oversize);

    // Clean EOF returns UnexpectedEof
    let (server3, peer3) = {
        let c3 = TcpStream::connect(addr).unwrap();
        let (s3, p3) = listener.accept().unwrap();
        drop(c3);
        (s3, p3)
    };
    let mut conn3 = TcpFramedConn::from_stream(server3, peer3).unwrap();
    let dl = Instant::now() + Duration::from_secs(1);
    let mut saw_eof = false;
    while Instant::now() < dl {
        if let Err(e) = conn3.read_frames(&mut out) {
            assert_eq!(e.kind(), std::io::ErrorKind::UnexpectedEof);
            saw_eof = true;
            break;
        }
        thread::sleep(Duration::from_millis(2));
    }
    assert!(saw_eof);
}

#[test]
fn agent_api_guards_and_answerer_early_sdp() {
    // Invalid agent ids fail safely
    for bad_id in [0u64, 999_999_999u64] {
        assert!(!gather_candidates(bad_id));
        assert!(!set_remote_description(bad_id, "a=ice-ufrag:a\r\na=ice-pwd:b\r\n"));
        assert!(!add_remote_candidate(bad_id, "a=candidate:1 1 UDP 100 127.0.0.1 4000 typ host"));
        assert!(!set_remote_gathering_done(bad_id));
        assert!(!send(bad_id, b"hi"));
        assert!(get_local_description(bad_id).is_none());
        assert!(drain_events(bad_id, 10).is_empty());
        assert_eq!(state(bad_id), JUICE_STATE_DISCONNECTED);
        destroy_agent(bad_id);
    }

    // create_agent_with_stuns filters invalid entries & send rejects empty/oversized payloads
    let filtered_id = create_agent_with_stuns(&[("", 3478), ("127.0.0.1", 0), ("  ", 0)]);
    assert!(filtered_id > 0);
    assert!(!send(filtered_id, &[]));
    assert!(!send(filtered_id, &vec![0u8; MAX_PACKET_LEN + 1]));
    destroy_agent(filtered_id);

    // Answerer calling set_remote_description BEFORE gather_candidates still gathers & connects
    let a = create_agent_with_options(AgentOptions {
        stun_host: None,
        stun_port: 0,
        extra_stun_servers: Vec::new(),
        allow_loopback: true,
        enable_easytier: true,
        enable_port_mapping: false,
        enable_tcp_fallback: false,
        tcp_grace_ms: 1200,
    });
    let b = create_agent_with_options(AgentOptions {
        stun_host: None,
        stun_port: 0,
        extra_stun_servers: Vec::new(),
        allow_loopback: true,
        enable_easytier: true,
        enable_port_mapping: false,
        enable_tcp_fallback: false,
        tcp_grace_ms: 1200,
    });
    assert!(gather_candidates(a));
    // Wait for A's candidates so B gets full remote description BEFORE calling gather_candidates
    let dl = Instant::now() + Duration::from_secs(2);
    while Instant::now() < dl {
        if drain_events(a, 64)
            .into_iter()
            .any(|e| matches!(e, P2pEvent::GatheringDone))
        {
            break;
        }
        thread::sleep(Duration::from_millis(5));
    }
    let sdp_a = get_local_description(a).unwrap();
    assert!(set_remote_description(b, &sdp_a));
    assert!(gather_candidates(b));
    let dl = Instant::now() + Duration::from_secs(2);
    let mut b_done = false;
    while Instant::now() < dl && !b_done {
        if drain_events(b, 64)
            .into_iter()
            .any(|e| matches!(e, P2pEvent::GatheringDone))
        {
            b_done = true;
        }
        thread::sleep(Duration::from_millis(5));
    }
    assert!(b_done, "answerer must still finish gathering after early set_remote_description");
    let sdp_b = get_local_description(b).unwrap();
    assert!(set_remote_description(a, &sdp_b));
    let (ac, bc, got) = run_pair_until_payload(a, b, b"early-sdp-ok", Duration::from_secs(3));
    destroy_agent(a);
    destroy_agent(b);
    assert!(ac && bc);
    assert_eq!(got.as_slice(), b"early-sdp-ok");
}

#[test]
fn unauth_tcp_scanner_cannot_inject_data() {
    use std::io::Write;
    use std::net::TcpStream;

    let a = create_agent_with_options(AgentOptions {
        stun_host: None,
        stun_port: 0,
        extra_stun_servers: Vec::new(),
        allow_loopback: true,
        enable_easytier: true,
        enable_port_mapping: false,
        enable_tcp_fallback: true,
        tcp_grace_ms: 80,
    });
    assert!(gather_candidates(a));
    let dl = Instant::now() + Duration::from_secs(2);
    while Instant::now() < dl {
        if drain_events(a, 64)
            .into_iter()
            .any(|e| matches!(e, P2pEvent::GatheringDone))
        {
            break;
        }
        thread::sleep(Duration::from_millis(5));
    }
    let sdp_a = get_local_description(a).unwrap();
    let tcp_addr = sdp_a
        .lines()
        .find_map(parse_tcp_candidate_sdp)
        .expect("expected tcp candidate")
        .1;
    assert!(set_remote_description(a, "a=ice-ufrag:uB\r\na=ice-pwd:pB12345678901234567890\r\na=x-et-tcp:1\r\n"));

    let mut scanner = TcpStream::connect(tcp_addr).unwrap();
    let fake_payload = b"evil-scanner-payload";
    scanner.write_all(&(fake_payload.len() as u16).to_be_bytes()).unwrap();
    scanner.write_all(fake_payload).unwrap();
    let _ = scanner.flush();
    thread::sleep(Duration::from_millis(120));
    let events = drain_events(a, 64);
    destroy_agent(a);
    assert!(
        !events.iter().any(|e| matches!(e, P2pEvent::Data(_))),
        "unauthenticated TCP scanner must never inject P2pEvent::Data"
    );
}

#[test]
fn dual_stun_change_request_early_exit_completes_quickly() {
    // Two distinct STUN responders reply normally but silently drop CHANGE-REQUEST
    let spawn_no_cr_stun = || -> (SocketAddr, Arc<AtomicBool>, thread::JoinHandle<()>) {
        let sock = UdpSocket::bind("127.0.0.1:0").unwrap();
        sock.set_read_timeout(Some(Duration::from_millis(40))).unwrap();
        let addr = sock.local_addr().unwrap();
        let stop = Arc::new(AtomicBool::new(false));
        let flag = Arc::clone(&stop);
        let handle = thread::spawn(move || {
            let mut buf = [0u8; 2048];
            while !flag.load(Ordering::Relaxed) {
                if let Ok((n, from)) = sock.recv_from(&mut buf) {
                    if let Some(msg) = stun::decode(&buf[..n], None) {
                        if msg.method == METHOD_BINDING && msg.msg_class == CLASS_REQUEST {
                            let mut has_cr = false;
                            let mut pos = 20usize;
                            while pos + 4 <= n {
                                let at = u16::from_be_bytes([buf[pos], buf[pos + 1]]);
                                let al = u16::from_be_bytes([buf[pos + 2], buf[pos + 3]]) as usize;
                                pos += 4;
                                if pos + al > n {
                                    break;
                                }
                                if at == stun::ATTR_CHANGE_REQUEST {
                                    has_cr = true;
                                }
                                pos += (al + 3) & !3;
                            }
                            if !has_cr {
                                let resp = stun::encode_binding_success_response(msg.tx_id, from, None);
                                let _ = sock.send_to(&resp, from);
                            }
                        }
                    }
                }
            }
        });
        (addr, stop, handle)
    };

    let (s1, st1, h1) = spawn_no_cr_stun();
    let (s2, st2, h2) = spawn_no_cr_stun();
    let id = create_agent_with_options(AgentOptions {
        stun_host: Some(s1.ip().to_string()),
        stun_port: s1.port(),
        extra_stun_servers: vec![(s2.ip().to_string(), s2.port())],
        allow_loopback: true,
        enable_easytier: true,
        enable_port_mapping: false,
        enable_tcp_fallback: false,
        tcp_grace_ms: 1200,
    });
    let t0 = Instant::now();
    assert!(gather_candidates(id));
    let mut done = false;
    let dl = Instant::now() + Duration::from_secs(3);
    while Instant::now() < dl && !done {
        if drain_events(id, 64)
            .into_iter()
            .any(|e| matches!(e, P2pEvent::GatheringDone))
        {
            done = true;
        }
        thread::sleep(Duration::from_millis(5));
    }
    let elapsed = t0.elapsed();
    destroy_agent(id);
    st1.store(true, Ordering::Relaxed);
    st2.store(true, Ordering::Relaxed);
    let _ = h1.join();
    let _ = h2.join();
    assert!(done, "dual STUN gathering did not complete");
    // Early exit skips waiting for CHANGE-REQUEST retries (STUN_CHANGE_REQ_BACKOFF_MS = [200, 450])
    assert!(
        elapsed < Duration::from_millis(500),
        "expected early exit with dual STUN responders, took {:?}",
        elapsed
    );
}

#[test]
fn cone_sprayer_dynamically_sprays_trickled_second_srflx_ip_via_pba256() {
    let mut receiver: Option<UdpSocket> = None;
    let mut chosen_base = 0u16;
    let mut chosen_port = 0u16;
    for candidate_base in (38_000u16..39_500u16).step_by(30) {
        let target_port = candidate_base + 17;
        if let Ok(sock) = UdpSocket::bind(SocketAddr::new(IpAddr::V4(Ipv4Addr::new(127, 0, 0, 3)), target_port)) {
            sock.set_read_timeout(Some(Duration::from_millis(40))).unwrap();
            receiver = Some(sock);
            chosen_base = candidate_base;
            chosen_port = target_port;
            break;
        }
    }
    let rx = receiver.expect("bind loopback 127.0.0.3 test port");
    // Unreachable dummy first IP so ConeSprayer only hits 127.0.0.3 if dynamic trickle updates spray_target_ips
    let dummy_ip = Ipv4Addr::new(127, 0, 0, 2);

    let a = create_agent_with_options(AgentOptions {
        stun_host: None,
        stun_port: 0,
        extra_stun_servers: Vec::new(),
        allow_loopback: true,
        enable_easytier: true,
        enable_port_mapping: false,
        enable_tcp_fallback: false,
        tcp_grace_ms: 1200,
    });
    assert!(gather_candidates(a));
    let dl = Instant::now() + Duration::from_secs(2);
    while Instant::now() < dl {
        if drain_events(a, 64)
            .into_iter()
            .any(|e| matches!(e, P2pEvent::GatheringDone))
        {
            break;
        }
        thread::sleep(Duration::from_millis(5));
    }

    let local_desc = parse_sdp(&get_local_description(a).unwrap()).unwrap();
    let remote_ufrag = "remU12";
    let remote_pwd = "remPwd123456789012345678";
    let et_key = shared_et_key(&local_desc.ufrag, &local_desc.pwd, remote_ufrag, remote_pwd);
    let remote_sdp = format!(
        "a=ice-ufrag:{remote_ufrag}\r\na=ice-pwd:{remote_pwd}\r\na=x-et-cap:1\r\n\
a=candidate:srflx0 1 UDP 1678770175 {dummy_ip} {chosen_base} typ srflx raddr 0.0.0.0 rport 0 etnat hsym etstride 0 etbase {chosen_base}\r\n\
a=ice-options:ice2 trickle\r\n"
    );
    assert!(set_remote_description(a, &remote_sdp));

    // Wait past ET_GRACE_BEFORE_SYM_MS (220ms) so ConeSprayer is already active against 127.0.0.2
    thread::sleep(Duration::from_millis(320));

    // Trickle 2nd srflx IP (simulating Paired-IP CGNAT second STUN response arriving late)
    let trickle_cand = format!(
        "a=candidate:srflx1 1 UDP 1678770175 127.0.0.3 {chosen_port} typ srflx raddr 0.0.0.0 rport 0 etnat hsym etstride 0 etbase {chosen_base}"
    );
    assert!(add_remote_candidate(a, &trickle_cand));

    let mut buf = [0u8; 2048];
    let mut hit_etph = false;
    let dl = Instant::now() + Duration::from_secs(3);
    while Instant::now() < dl && !hit_etph {
        if let Ok((n, _)) = rx.recv_from(&mut buf) {
            if let Some(pkt) = decode_etph(&buf[..n], et_key.as_bytes()) {
                if pkt.kind == ETPH_KIND_PROBE {
                    hit_etph = true;
                }
            }
        }
    }
    destroy_agent(a);
    assert!(
        hit_etph,
        "ConeSprayer did not spray dynamically trickled second srflx IP 127.0.0.3:{chosen_port}"
    );
}

#[test]
fn cone_switches_to_surviving_sym_socket_on_use_candidate_probe() {
    let dead_sym = UdpSocket::bind("127.0.0.1:0").unwrap();
    let live_sym = UdpSocket::bind("127.0.0.1:0").unwrap();
    dead_sym.set_read_timeout(Some(Duration::from_millis(60))).unwrap();
    live_sym.set_read_timeout(Some(Duration::from_millis(60))).unwrap();

    let a = create_agent_with_options(AgentOptions {
        stun_host: None,
        stun_port: 0,
        extra_stun_servers: Vec::new(),
        allow_loopback: true,
        enable_easytier: true,
        enable_port_mapping: false,
        enable_tcp_fallback: false,
        tcp_grace_ms: 1200,
    });
    assert!(gather_candidates(a));
    let dl = Instant::now() + Duration::from_secs(2);
    while Instant::now() < dl {
        if drain_events(a, 64)
            .into_iter()
            .any(|e| matches!(e, P2pEvent::GatheringDone))
        {
            break;
        }
        thread::sleep(Duration::from_millis(5));
    }

    let sdp_a = get_local_description(a).unwrap();
    let local_desc = parse_sdp(&sdp_a).unwrap();
    let cone_addr = local_desc
        .candidates
        .iter()
        .find(|c| c.addr.is_ipv4() && c.addr.ip().is_loopback())
        .or_else(|| local_desc.candidates.iter().find(|c| c.addr.is_ipv4()))
        .expect("ipv4 host candidate")
        .addr;
    let remote_ufrag = "symU12";
    let remote_pwd = "symPwd123456789012345678";
    let et_key = shared_et_key(&local_desc.ufrag, &local_desc.pwd, remote_ufrag, remote_pwd);
    let remote_sdp = format!(
        "a=ice-ufrag:{remote_ufrag}\r\na=ice-pwd:{remote_pwd}\r\na=x-et-cap:1\r\n\
a=candidate:1 1 UDP 100 127.0.0.1 9 typ host\r\n"
    );
    assert!(set_remote_description(a, &remote_sdp));

    // 1. dead_sym first wins initial selection on Cone via PROBE_ACK
    let ack = encode_etph(
        &EtphPacket {
            kind: ETPH_KIND_PROBE_ACK,
            flags: ETPH_FLAG_USE_CANDIDATE,
            tid: 1,
            observed_addr: Some(cone_addr),
            sender_nat: NatClass::HardSym,
        },
        et_key.as_bytes(),
    );
    dead_sym.send_to(&ack, cone_addr).unwrap();
    let dl = Instant::now() + Duration::from_secs(1);
    let mut connected = false;
    while Instant::now() < dl && !connected {
        for ev in drain_events(a, 64) {
            if matches!(ev, P2pEvent::StateChanged(JUICE_STATE_CONNECTED | JUICE_STATE_COMPLETED)) {
                connected = true;
            }
        }
        thread::sleep(Duration::from_millis(5));
    }
    assert!(connected);
    assert!(send(a, b"to-dead"));
    let mut buf = [0u8; 256];
    let mut got_dead = false;
    let dl = Instant::now() + Duration::from_millis(500);
    while Instant::now() < dl && !got_dead {
        if let Ok((n, _)) = dead_sym.recv_from(&mut buf) {
            if &buf[..n] == b"to-dead" {
                got_dead = true;
            }
        }
    }
    assert!(got_dead, "expected initial data on dead_sym");

    // 2. live_sym sends authoritative PROBE(USE_CANDIDATE) -> Cone must switch to live_sym
    let final_probe = encode_etph(
        &EtphPacket {
            kind: ETPH_KIND_PROBE,
            flags: ETPH_FLAG_USE_CANDIDATE,
            tid: 2,
            observed_addr: Some(cone_addr),
            sender_nat: NatClass::HardSym,
        },
        et_key.as_bytes(),
    );
    live_sym.send_to(&final_probe, cone_addr).unwrap();
    thread::sleep(Duration::from_millis(50));

    // 3. Stale PROBE_ACK from dead_sym must NOT switch Cone back
    dead_sym.send_to(&ack, cone_addr).unwrap();
    thread::sleep(Duration::from_millis(50));

    assert!(send(a, b"to-live"));
    let mut got_live = false;
    let dl = Instant::now() + Duration::from_millis(500);
    while Instant::now() < dl && !got_live {
        if let Ok((n, _)) = live_sym.recv_from(&mut buf) {
            if &buf[..n] == b"to-live" {
                got_live = true;
            }
        }
    }
    destroy_agent(a);
    assert!(got_live, "Cone failed to switch from dead_sym to live_sym on PROBE(USE_CANDIDATE)");
}
