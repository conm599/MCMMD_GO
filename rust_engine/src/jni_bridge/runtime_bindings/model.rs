// 负责模型加载、基础查询与 VRM 类型识别。

#[no_mangle]
pub extern "system" fn Java_com_shiroha_mmdskin_bridge_NativeBindings_GetVersion(
    env: JNIEnv,
    _class: JClass,
) -> jstring {
    bridge_or("GetVersion", ptr::null_mut(), || {
        Ok(jstring_from_str(&env, VERSION))
    })
}

// ============================================================================
// 模型相关函数
// ============================================================================

// 加载 PMX 模型（通过 (path, len, mtime) 缓存只读 Arc<PmxAsset>，61 个同款角色仅解析 1 次、仅存 1 份几何体）
#[no_mangle]
pub extern "system" fn Java_com_shiroha_mmdskin_bridge_NativeBindings_LoadModelPMX(
    mut env: JNIEnv,
    _class: JClass,
    filename: JString,
    _dir: JString,
    _layer_count: jlong,
) -> jlong {
    bridge_or("LoadModelPMX", 0, || {
        let filename_str = read_jstring_checked(&mut env, &filename, "LoadModelPMX")?;
        let metadata = std::fs::metadata(&filename_str).ok();
        let file_len = metadata.as_ref().map(|m| m.len());
        let file_modified = metadata.as_ref().and_then(|m| m.modified().ok());

        let loaded_model = if let Some(len) = file_len {
            if let Ok(Some(cached)) =
                crate::jni_bridge::runtime::NATIVE_RUNTIME.pmx_asset(&filename_str, len, file_modified)
            {
                log::debug!("PMX 资产缓存命中: {}", filename_str);
                Some(MmdModel::from_pmx_asset(&cached))
            } else {
                None
            }
        } else {
            None
        };

        let model_result = match loaded_model {
            Some(model) => Ok(model),
            None => load_pmx(&filename_str).map(|mut model| {
                if let Some(len) = file_len {
                    let asset = model.to_pmx_asset();
                    // 实例本身必须持有 Arc<PmxAsset>，否则 Weak 缓存在返回后会立即失效
                    model.attach_pmx_asset(std::sync::Arc::clone(&asset));
                    let _ = crate::jni_bridge::runtime::NATIVE_RUNTIME.cache_pmx_asset(
                        filename_str.clone(),
                        len,
                        file_modified,
                        asset,
                    );
                }
                model
            }),
        };

        match model_result {
            Ok(mut model) => {
                // 物理系统改为懒初始化：仅标记期望启用，在首次实际需要步进物理且通过预算检查时再创建 Bullet3 世界，
                // 避免远距/超预算的群体替换生物在加载期白建一整套物理世界与刚体。
                if !model.rigid_bodies.is_empty() {
                    log::debug!(
                        "模型包含 {} 个刚体, {} 个关节, 标记为延迟初始化物理",
                        model.rigid_bodies.len(),
                        model.joints.len()
                    );
                    model.set_physics_enabled(true);
                }
                Ok(register_model(model))
            }
            Err(e) => {
                log::error!("Failed to load PMX: {}", e);
                Ok(0)
            }
        }
    })
}

// 加载 PMD 模型（暂不支持）
#[no_mangle]
pub extern "system" fn Java_com_shiroha_mmdskin_bridge_NativeBindings_LoadModelPMD(
    _env: JNIEnv,
    _class: JClass,
    _filename: JString,
    _dir: JString,
    _layer_count: jlong,
) -> jlong {
    bridge_or("LoadModelPMD", 0, || {
        log::warn!("PMD format not supported yet");
        Ok(0)
    })
}

// 删除模型

// 更新模型
#[no_mangle]
pub extern "system" fn Java_com_shiroha_mmdskin_bridge_NativeBindings_UpdateModel(
    _env: JNIEnv,
    _class: JClass,
    model: jlong,
    delta_time: jfloat,
) {
    with_model_or("UpdateModel", model, (), |m| {
        // 更新动画（内部已包含物理更新）
        m.tick_animation(delta_time);
        Ok(())
    });
}

// 两段式更新 Phase 1（主线程同步）：求值动画/Morph/主骨骼，供骑乘与手持物 0 延迟读取。
#[no_mangle]
pub extern "system" fn Java_com_shiroha_mmdskin_bridge_NativeBindings_UpdateModelPrePhysics(
    _env: JNIEnv,
    _class: JClass,
    model: jlong,
    delta_time: jfloat,
) {
    with_model_or("UpdateModelPrePhysics", model, (), |m| {
        m.tick_pre_physics(delta_time);
        Ok(())
    });
}

// 两段式更新 Phase 2（批量 rayon 并行）：单次 JNI 推进所有非布娃娃模型的独立 Bullet3 物理与蒙皮。
#[no_mangle]
pub extern "system" fn Java_com_shiroha_mmdskin_bridge_NativeBindings_UpdateModelsPostPhysicsBatch(
    env: JNIEnv,
    _class: JClass,
    models: jni::objects::JLongArray,
    delta_times: jni::objects::JFloatArray,
) {
    use rayon::prelude::*;

    bridge_or("UpdateModelsPostPhysicsBatch", (), || {
        if models.is_null() || delta_times.is_null() {
            return Ok(());
        }
        let handle_count = env.get_array_length(&models).unwrap_or(0) as usize;
        let dt_count = env.get_array_length(&delta_times).unwrap_or(0) as usize;
        let count = handle_count.min(dt_count);
        if count == 0 {
            return Ok(());
        }
        let mut raw_handles = vec![0_i64; count];
        let mut raw_dts = vec![0.0_f32; count];
        env.get_long_array_region(&models, 0, &mut raw_handles)
            .map_err(|e| {
                clear_pending_jni_exception(&env);
                BridgeError::InvalidData(format!("get_long_array_region failed: {e}"))
            })?;
        env.get_float_array_region(&delta_times, 0, &mut raw_dts)
            .map_err(|e| {
                clear_pending_jni_exception(&env);
                BridgeError::InvalidData(format!("get_float_array_region failed: {e}"))
            })?;

        let mut parallel_batch = Vec::with_capacity(count);
        for (&raw_handle, &dt) in raw_handles.iter().zip(raw_dts.iter()) {
            let Ok(handle) = crate::jni_bridge::ModelHandle::from_raw(raw_handle) else {
                continue;
            };
            let Ok(model_arc) = crate::jni_bridge::runtime::NATIVE_RUNTIME.model(handle) else {
                continue;
            };
            parallel_batch.push((model_arc, dt));
        }
        if parallel_batch.is_empty() {
            return Ok(());
        }

        // 先把含布娃娃（可能共享物理世界）的模型留在主线程串行步进，其余非布娃娃模型进入 rayon 并行。
        // 统一传 elapsed_override = None：仅消费 Phase 1 记录的 pending_post_physics_dt，
        // 避免覆盖冻结尸体在 Phase 1 清空的短路标记。
        let mut independent = Vec::with_capacity(parallel_batch.len());
        for (model_arc, _dt) in parallel_batch {
            let is_ragdoll = model_arc
                .lock()
                .map(|m| m.has_ragdoll())
                .unwrap_or(false);
            if is_ragdoll {
                if let Ok(mut m) = model_arc.lock() {
                    m.tick_post_physics(None, true);
                }
            } else {
                independent.push(model_arc);
            }
        }

        if independent.len() >= 2 {
            independent.into_par_iter().for_each(|model_arc| {
                if let Ok(mut m) = model_arc.lock() {
                    m.tick_post_physics(None, false);
                }
            });
        } else if let Some(model_arc) = independent.into_iter().next() {
            if let Ok(mut m) = model_arc.lock() {
                m.tick_post_physics(None, true);
            }
        }
        Ok(())
    });
}

// ============================================================================
// 顶点数据函数
// ============================================================================

// 获取顶点数量
#[no_mangle]
pub extern "system" fn Java_com_shiroha_mmdskin_bridge_NativeBindings_GetVertexCount(
    _env: JNIEnv,
    _class: JClass,
    model: jlong,
) -> jlong {
    with_model_or("GetVertexCount", model, 0, |m| Ok(m.vertex_count() as jlong))
}

// ============================================================================
// 索引数据函数
// ============================================================================

// 获取索引元素大小

// 获取索引数量
#[no_mangle]
pub extern "system" fn Java_com_shiroha_mmdskin_bridge_NativeBindings_GetIndexCount(
    _env: JNIEnv,
    _class: JClass,
    model: jlong,
) -> jlong {
    with_model_or("GetIndexCount", model, 0, |m| Ok(m.index_count() as jlong))
}

// ============================================================================
// 材质相关函数
// ============================================================================

// 获取材质数量
#[no_mangle]
pub extern "system" fn Java_com_shiroha_mmdskin_bridge_NativeBindings_GetMaterialCount(
    _env: JNIEnv,
    _class: JClass,
    model: jlong,
) -> jlong {
    with_model_or("GetMaterialCount", model, 0, |m| {
        Ok(m.material_count() as jlong)
    })
}

// layer: 动画层ID（0-3），0为基础层，1-3为叠加层
#[no_mangle]
pub extern "system" fn Java_com_shiroha_mmdskin_bridge_NativeBindings_LoadModelVRM(
    mut env: JNIEnv,
    _class: JClass,
    filename: JString,
    _dir: JString,
    _layer_count: jlong,
) -> jlong {
    bridge_or("LoadModelVRM", 0, || {
        let filename_str = read_jstring_checked(&mut env, &filename, "LoadModelVRM")?;
        match load_vrm(&filename_str) {
            Ok(model) => Ok(register_model(model)),
            Err(e) => {
                log::error!("Failed to load VRM: {}", e);
                Ok(0)
            }
        }
    })
}

// 查询模型是否为 VRM 格式
#[no_mangle]
pub extern "system" fn Java_com_shiroha_mmdskin_bridge_NativeBindings_IsVrmModel(
    _env: JNIEnv,
    _class: JClass,
    model: jlong,
) -> jboolean {
    with_model_or("IsVrmModel", model, 0, |m| {
        Ok(if m.is_vrm() { 1 } else { 0 })
    })
}
