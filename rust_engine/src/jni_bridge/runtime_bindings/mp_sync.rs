// 负责多人联机骨骼局部姿态快照、远端姿态覆盖与 16 段布娃娃位姿读写 JNI 入口。

#[no_mangle]
pub extern "system" fn Java_com_shiroha_mmdskin_bridge_NativeBindings_GetBoneLocalPoses(
    env: JNIEnv,
    _class: JClass,
    model: jlong,
    bone_indices: JIntArray,
    out_poses7: JFloatArray,
) -> jint {
    bridge_or("GetBoneLocalPoses", 0, || {
        if bone_indices.is_null() || out_poses7.is_null() {
            return Ok(0);
        }
        let idx_len = env.get_array_length(&bone_indices).map_err(|e| {
            clear_pending_jni_exception(&env);
            BridgeError::InvalidData(format!("GetBoneLocalPoses: idx len failed: {e}"))
        })?;
        let out_len = env.get_array_length(&out_poses7).map_err(|e| {
            clear_pending_jni_exception(&env);
            BridgeError::InvalidData(format!("GetBoneLocalPoses: out len failed: {e}"))
        })?;
        let count = (idx_len as usize).min((out_len as usize) / 7);
        if count == 0 {
            return Ok(0);
        }
        let mut indices = vec![0i32; count];
        env.get_int_array_region(&bone_indices, 0, &mut indices)
            .map_err(|e| {
                clear_pending_jni_exception(&env);
                BridgeError::InvalidData(format!("GetBoneLocalPoses: read indices failed: {e}"))
            })?;
        let mut out_buf = vec![0.0f32; count * 7];
        let model_arc = NATIVE_RUNTIME.model(ModelHandle::from_raw(model)?)?;
        {
            let m = model_arc.lock()?;
            let bone_count = m.bone_manager.bone_count();
            for (slot, &raw_idx) in indices.iter().enumerate() {
                if raw_idx < 0 || (raw_idx as usize) >= bone_count {
                    out_buf[slot * 7 + 6] = 1.0;
                    continue;
                }
                if let Some(bone) = m.bone_manager.get_bone(raw_idx as usize) {
                    let t = bone.animation_translate;
                    let r = bone.animation_rotate.normalize();
                    let base = slot * 7;
                    out_buf[base] = t.x;
                    out_buf[base + 1] = t.y;
                    out_buf[base + 2] = t.z;
                    out_buf[base + 3] = r.x;
                    out_buf[base + 4] = r.y;
                    out_buf[base + 5] = r.z;
                    out_buf[base + 6] = r.w;
                } else {
                    out_buf[slot * 7 + 6] = 1.0;
                }
            }
        }
        env.set_float_array_region(&out_poses7, 0, &out_buf)
            .map_err(|e| {
                clear_pending_jni_exception(&env);
                BridgeError::InvalidData(format!("GetBoneLocalPoses: write out failed: {e}"))
            })?;
        Ok(count as jint)
    })
}

#[no_mangle]
pub extern "system" fn Java_com_shiroha_mmdskin_bridge_NativeBindings_SetRemoteBoneOverrides(
    env: JNIEnv,
    _class: JClass,
    model: jlong,
    bone_indices: JIntArray,
    poses8: JFloatArray,
    count: jint,
) {
    bridge_or("SetRemoteBoneOverrides", (), || {
        if count <= 0 || bone_indices.is_null() || poses8.is_null() {
            let model_arc = NATIVE_RUNTIME.model(ModelHandle::from_raw(model)?)?;
            model_arc.lock()?.clear_remote_bone_overrides();
            return Ok(());
        }
        let n = count as usize;
        let idx_len = env.get_array_length(&bone_indices).map_err(|e| {
            clear_pending_jni_exception(&env);
            BridgeError::InvalidData(format!("SetRemoteBoneOverrides: idx len failed: {e}"))
        })? as usize;
        let pose_len = env.get_array_length(&poses8).map_err(|e| {
            clear_pending_jni_exception(&env);
            BridgeError::InvalidData(format!("SetRemoteBoneOverrides: pose len failed: {e}"))
        })? as usize;
        let safe_n = n.min(idx_len).min(pose_len / 8);
        let mut indices = vec![0i32; safe_n];
        let mut buf = vec![0.0f32; safe_n * 8];
        env.get_int_array_region(&bone_indices, 0, &mut indices)
            .map_err(|e| {
                clear_pending_jni_exception(&env);
                BridgeError::InvalidData(format!("SetRemoteBoneOverrides: read idx failed: {e}"))
            })?;
        env.get_float_array_region(&poses8, 0, &mut buf)
            .map_err(|e| {
                clear_pending_jni_exception(&env);
                BridgeError::InvalidData(format!("SetRemoteBoneOverrides: read poses failed: {e}"))
            })?;
        let mut overrides = Vec::with_capacity(safe_n);
        for i in 0..safe_n {
            if indices[i] < 0 {
                continue;
            }
            let base = i * 8;
            let trans = glam::Vec3::new(buf[base], buf[base + 1], buf[base + 2]);
            let has_trans = buf[base + 3] > 0.5;
            let rot = glam::Quat::from_xyzw(buf[base + 4], buf[base + 5], buf[base + 6], buf[base + 7]);
            overrides.push((indices[i] as usize, trans, rot, has_trans));
        }
        let model_arc = NATIVE_RUNTIME.model(ModelHandle::from_raw(model)?)?;
        model_arc.lock()?.set_remote_bone_overrides(overrides);
        Ok(())
    });
}

#[no_mangle]
pub extern "system" fn Java_com_shiroha_mmdskin_bridge_NativeBindings_ClearRemoteBoneOverrides(
    _env: JNIEnv,
    _class: JClass,
    model: jlong,
) {
    with_model_or("ClearRemoteBoneOverrides", model, (), |m| {
        m.clear_remote_bone_overrides();
        Ok(())
    });
}

#[no_mangle]
pub extern "system" fn Java_com_shiroha_mmdskin_bridge_NativeBindings_GetRagdollBodyPoses(
    env: JNIEnv,
    _class: JClass,
    model: jlong,
    out_poses112: JFloatArray,
) -> jint {
    bridge_or("GetRagdollBodyPoses", 0, || {
        if out_poses112.is_null() {
            return Ok(0);
        }
        let out_len = env.get_array_length(&out_poses112).map_err(|e| {
            clear_pending_jni_exception(&env);
            BridgeError::InvalidData(format!("GetRagdollBodyPoses: len failed: {e}"))
        })?;
        if (out_len as usize) < crate::ragdoll::spec::BODY_COUNT * 7 {
            return Ok(0);
        }
        let model_arc = NATIVE_RUNTIME.model(ModelHandle::from_raw(model)?)?;
        let snapshot = model_arc.lock()?.snapshot_ragdoll_body_poses();
        let Some((mask, poses)) = snapshot else {
            return Ok(0);
        };
        let mut flat = [0.0f32; crate::ragdoll::spec::BODY_COUNT * 7];
        for (i, p) in poses.iter().enumerate() {
            let base = i * 7;
            flat[base] = p.0;
            flat[base + 1] = p.1;
            flat[base + 2] = p.2;
            flat[base + 3] = p.3;
            flat[base + 4] = p.4;
            flat[base + 5] = p.5;
            flat[base + 6] = p.6;
        }
        env.set_float_array_region(&out_poses112, 0, &flat)
            .map_err(|e| {
                clear_pending_jni_exception(&env);
                BridgeError::InvalidData(format!("GetRagdollBodyPoses: write failed: {e}"))
            })?;
        Ok(mask as jint)
    })
}

#[no_mangle]
pub extern "system" fn Java_com_shiroha_mmdskin_bridge_NativeBindings_SetRemoteRagdollBodyPoses(
    env: JNIEnv,
    _class: JClass,
    model: jlong,
    bone_indices: JIntArray,
    poses7: JFloatArray,
    count: jint,
) {
    bridge_or("SetRemoteRagdollBodyPoses", (), || {
        if count <= 0 || bone_indices.is_null() || poses7.is_null() {
            let model_arc = NATIVE_RUNTIME.model(ModelHandle::from_raw(model)?)?;
            model_arc.lock()?.clear_remote_ragdoll_poses();
            return Ok(());
        }
        let idx_len = env.get_array_length(&bone_indices).map_err(|e| {
            clear_pending_jni_exception(&env);
            BridgeError::InvalidData(format!("SetRemoteRagdollBodyPoses: idx len failed: {e}"))
        })? as usize;
        let pose_len = env.get_array_length(&poses7).map_err(|e| {
            clear_pending_jni_exception(&env);
            BridgeError::InvalidData(format!("SetRemoteRagdollBodyPoses: pose len failed: {e}"))
        })? as usize;
        let safe_n = (count as usize).min(idx_len).min(pose_len / 7);
        let mut indices = vec![0i32; safe_n];
        let mut buf = vec![0.0f32; safe_n * 7];
        env.get_int_array_region(&bone_indices, 0, &mut indices)
            .map_err(|e| {
                clear_pending_jni_exception(&env);
                BridgeError::InvalidData(format!("SetRemoteRagdollBodyPoses: read idx failed: {e}"))
            })?;
        env.get_float_array_region(&poses7, 0, &mut buf)
            .map_err(|e| {
                clear_pending_jni_exception(&env);
                BridgeError::InvalidData(format!("SetRemoteRagdollBodyPoses: read poses failed: {e}"))
            })?;
        let mut poses = Vec::with_capacity(safe_n);
        for i in 0..safe_n {
            if indices[i] < 0 {
                continue;
            }
            let base = i * 7;
            let pos = glam::Vec3::new(buf[base], buf[base + 1], buf[base + 2]);
            let rot = glam::Quat::from_xyzw(buf[base + 3], buf[base + 4], buf[base + 5], buf[base + 6]);
            if pos.is_finite() && rot.is_finite() {
                poses.push((
                    indices[i] as usize,
                    glam::Mat4::from_rotation_translation(rot.normalize(), pos),
                ));
            }
        }
        let model_arc = NATIVE_RUNTIME.model(ModelHandle::from_raw(model)?)?;
        model_arc.lock()?.set_remote_ragdoll_poses(poses);
        Ok(())
    });
}

#[no_mangle]
pub extern "system" fn Java_com_shiroha_mmdskin_bridge_NativeBindings_ClearRemoteRagdollBodyPoses(
    _env: JNIEnv,
    _class: JClass,
    model: jlong,
) {
    with_model_or("ClearRemoteRagdollBodyPoses", model, (), |m| {
        m.clear_remote_ragdoll_poses();
        Ok(())
    });
}

#[no_mangle]
pub extern "system" fn Java_com_shiroha_mmdskin_bridge_NativeBindings_GetEffectiveMorphWeights(
    env: JNIEnv,
    _class: JClass,
    model: jlong,
    out_weights: JFloatArray,
) -> jint {
    bridge_or("GetEffectiveMorphWeights", 0, || {
        if out_weights.is_null() {
            return Ok(0);
        }
        let out_len = env.get_array_length(&out_weights).map_err(|e| {
            clear_pending_jni_exception(&env);
            BridgeError::InvalidData(format!("GetEffectiveMorphWeights: len failed: {e}"))
        })? as usize;
        if out_len == 0 {
            return Ok(0);
        }
        let model_arc = NATIVE_RUNTIME.model(ModelHandle::from_raw(model)?)?;
        let copy = {
            let m = model_arc.lock()?;
            let weights = m.get_effective_morph_weights();
            let count = weights.len().min(out_len);
            weights[..count].to_vec()
        };
        if !copy.is_empty() {
            env.set_float_array_region(&out_weights, 0, &copy)
                .map_err(|e| {
                    clear_pending_jni_exception(&env);
                    BridgeError::InvalidData(format!("GetEffectiveMorphWeights: write failed: {e}"))
                })?;
        }
        Ok(copy.len() as jint)
    })
}
