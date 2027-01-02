// 负责纯 Rust P2P 穿透引擎（ICE/STUN + EasyTier 双轨增强）的轻量 JNI 入口（事件采用拉取队列避免后台线程直调 JVM）。

#[no_mangle]
pub extern "system" fn Java_com_shiroha_mmdskin_bridge_NativeBindings_P2pCreateAgent(
    mut env: JNIEnv,
    _class: JClass,
    stun_host: JString,
    stun_port: jint,
) -> jlong {
    bridge_or("P2pCreateAgent", 0, || {
        let host = if stun_host.is_null() {
            None
        } else {
            Some(read_jstring_checked(&mut env, &stun_host, "P2pCreateAgent")?)
        };
        let port = u16::try_from(stun_port.clamp(0, 65535)).unwrap_or(0);
        Ok(crate::mp_p2p::create_agent(host.as_deref(), port) as jlong)
    })
}

#[no_mangle]
pub extern "system" fn Java_com_shiroha_mmdskin_bridge_NativeBindings_P2pCreateAgentWithStuns(
    mut env: JNIEnv,
    _class: JClass,
    stun_hosts: jni::objects::JObjectArray,
    stun_ports: jni::objects::JIntArray,
) -> jlong {
    bridge_or("P2pCreateAgentWithStuns", 0, || {
        if stun_hosts.is_null() || stun_ports.is_null() {
            return Ok(crate::mp_p2p::create_agent(None, 0) as jlong);
        }
        let host_len = env.get_array_length(&stun_hosts).map_err(|e| {
            clear_pending_jni_exception(&env);
            BridgeError::InvalidData(format!("P2pCreateAgentWithStuns: host len failed: {e}"))
        })?;
        let port_len = env.get_array_length(&stun_ports).map_err(|e| {
            clear_pending_jni_exception(&env);
            BridgeError::InvalidData(format!("P2pCreateAgentWithStuns: port len failed: {e}"))
        })?;
        let count = host_len.min(port_len).clamp(0, 4) as usize;
        if count == 0 {
            return Ok(crate::mp_p2p::create_agent(None, 0) as jlong);
        }
        let mut raw_ports = vec![0i32; count];
        env.get_int_array_region(&stun_ports, 0, &mut raw_ports)
            .map_err(|e| {
                clear_pending_jni_exception(&env);
                BridgeError::InvalidData(format!("P2pCreateAgentWithStuns: read ports failed: {e}"))
            })?;
        let mut owned: Vec<(String, u16)> = Vec::with_capacity(count);
        for (i, &p) in raw_ports.iter().enumerate() {
            let obj = env.get_object_array_element(&stun_hosts, i as i32).map_err(|e| {
                clear_pending_jni_exception(&env);
                BridgeError::InvalidData(format!("P2pCreateAgentWithStuns: read host[{i}] failed: {e}"))
            })?;
            if obj.is_null() {
                continue;
            }
            let jstr = JString::from(obj);
            let host = read_jstring_checked(&mut env, &jstr, "P2pCreateAgentWithStuns")?;
            let trimmed = host.trim();
            let port = u16::try_from(p.clamp(0, 65535)).unwrap_or(0);
            if !trimmed.is_empty() && port > 0 {
                owned.push((trimmed.to_owned(), port));
            }
        }
        let refs: Vec<(&str, u16)> = owned.iter().map(|(h, p)| (h.as_str(), *p)).collect();
        Ok(crate::mp_p2p::create_agent_with_stuns(&refs) as jlong)
    })
}

#[no_mangle]
pub extern "system" fn Java_com_shiroha_mmdskin_bridge_NativeBindings_P2pDestroyAgent(
    _env: JNIEnv,
    _class: JClass,
    agent_id: jlong,
) {
    if agent_id > 0 {
        crate::mp_p2p::destroy_agent(agent_id as u64);
    }
}

#[no_mangle]
pub extern "system" fn Java_com_shiroha_mmdskin_bridge_NativeBindings_P2pGetLocalDescription(
    env: JNIEnv,
    _class: JClass,
    agent_id: jlong,
) -> jstring {
    if agent_id <= 0 {
        return ptr::null_mut();
    }
    match crate::mp_p2p::get_local_description(agent_id as u64) {
        Some(sdp) => jstring_from_str(&env, &sdp),
        None => ptr::null_mut(),
    }
}

#[no_mangle]
pub extern "system" fn Java_com_shiroha_mmdskin_bridge_NativeBindings_P2pGatherCandidates(
    _env: JNIEnv,
    _class: JClass,
    agent_id: jlong,
) -> jboolean {
    u8::from(agent_id > 0 && crate::mp_p2p::gather_candidates(agent_id as u64))
}

#[no_mangle]
pub extern "system" fn Java_com_shiroha_mmdskin_bridge_NativeBindings_P2pSetRemoteDescription(
    mut env: JNIEnv,
    _class: JClass,
    agent_id: jlong,
    sdp: JString,
) -> jboolean {
    bridge_or("P2pSetRemoteDescription", 0, || {
        if agent_id <= 0 || sdp.is_null() {
            return Ok(0);
        }
        let text = read_jstring_checked(&mut env, &sdp, "P2pSetRemoteDescription")?;
        Ok(u8::from(crate::mp_p2p::set_remote_description(agent_id as u64, &text)))
    })
}

#[no_mangle]
pub extern "system" fn Java_com_shiroha_mmdskin_bridge_NativeBindings_P2pAddRemoteCandidate(
    mut env: JNIEnv,
    _class: JClass,
    agent_id: jlong,
    candidate: JString,
) -> jboolean {
    bridge_or("P2pAddRemoteCandidate", 0, || {
        if agent_id <= 0 || candidate.is_null() {
            return Ok(0);
        }
        let text = read_jstring_checked(&mut env, &candidate, "P2pAddRemoteCandidate")?;
        Ok(u8::from(crate::mp_p2p::add_remote_candidate(agent_id as u64, &text)))
    })
}

#[no_mangle]
pub extern "system" fn Java_com_shiroha_mmdskin_bridge_NativeBindings_P2pSetRemoteGatheringDone(
    _env: JNIEnv,
    _class: JClass,
    agent_id: jlong,
) -> jboolean {
    u8::from(agent_id > 0 && crate::mp_p2p::set_remote_gathering_done(agent_id as u64))
}

#[no_mangle]
pub extern "system" fn Java_com_shiroha_mmdskin_bridge_NativeBindings_P2pSend(
    env: JNIEnv,
    _class: JClass,
    agent_id: jlong,
    data: jni::objects::JByteArray,
) -> jboolean {
    bridge_or("P2pSend", 0, || {
        if agent_id <= 0 || data.is_null() {
            return Ok(0);
        }
        let bytes = env.convert_byte_array(&data).map_err(|e| {
            clear_pending_jni_exception(&env);
            BridgeError::InvalidData(format!("P2pSend: convert_byte_array failed: {e}"))
        })?;
        Ok(u8::from(crate::mp_p2p::send(agent_id as u64, &bytes)))
    })
}

#[no_mangle]
pub extern "system" fn Java_com_shiroha_mmdskin_bridge_NativeBindings_P2pGetState(
    _env: JNIEnv,
    _class: JClass,
    agent_id: jlong,
) -> jint {
    if agent_id <= 0 {
        return crate::mp_p2p::JUICE_STATE_DISCONNECTED;
    }
    crate::mp_p2p::state(agent_id as u64)
}

/// 以轻量紧凑二进制格式批量拉取事件（避免每事件跨 JNI 创建 Java 对象）：
/// 每条记录 = [type:1][len:2 BE][payload:len]
/// type: 1=StateChanged(payload=1B state), 2=Candidate(UTF-8), 3=GatheringDone(len=0), 4=Data(raw bytes)
#[no_mangle]
pub extern "system" fn Java_com_shiroha_mmdskin_bridge_NativeBindings_P2pDrainEvents(
    env: JNIEnv,
    _class: JClass,
    agent_id: jlong,
    max_events: jint,
) -> jni::sys::jbyteArray {
    if agent_id <= 0 {
        return ptr::null_mut();
    }
    let limit = max_events.clamp(1, 128) as usize;
    let events = crate::mp_p2p::drain_events(agent_id as u64, limit);
    if events.is_empty() {
        return ptr::null_mut();
    }
    let mut out = Vec::with_capacity(events.len() * 64);
    for ev in events {
        match ev {
            crate::mp_p2p::P2pEvent::StateChanged(s) => {
                out.push(1u8);
                out.extend_from_slice(&1u16.to_be_bytes());
                out.push(s as u8);
            }
            crate::mp_p2p::P2pEvent::Candidate(c) => {
                let bytes = c.as_bytes();
                if bytes.len() <= u16::MAX as usize {
                    out.push(2u8);
                    out.extend_from_slice(&(bytes.len() as u16).to_be_bytes());
                    out.extend_from_slice(bytes);
                }
            }
            crate::mp_p2p::P2pEvent::GatheringDone => {
                out.push(3u8);
                out.extend_from_slice(&0u16.to_be_bytes());
            }
            crate::mp_p2p::P2pEvent::Data(d) => {
                if d.len() <= u16::MAX as usize {
                    out.push(4u8);
                    out.extend_from_slice(&(d.len() as u16).to_be_bytes());
                    out.extend_from_slice(&d);
                }
            }
        }
    }
    match env.byte_array_from_slice(&out) {
        Ok(arr) => arr.into_raw(),
        Err(_) => {
            clear_pending_jni_exception(&env);
            ptr::null_mut()
        }
    }
}
