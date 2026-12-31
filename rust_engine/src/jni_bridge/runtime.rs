//! 负责集中管理 native 对象生命周期，并缩短 registry 锁的持有时间。

use std::collections::HashMap;
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::{Arc, Mutex, RwLock, Weak};
use std::time::{Instant, SystemTime};

use once_cell::sync::Lazy;

use crate::animation::fbx_loader::FbxCache;
use crate::animation::VmdAnimation;
use crate::model::{MmdModel, PmxAsset};
use crate::texture::Texture;

use super::{AnimationHandle, BridgeError, BridgeResult, ModelHandle, TextureHandle};

pub static NATIVE_RUNTIME: Lazy<NativeRuntime> = Lazy::new(NativeRuntime::new);

pub(crate) struct CachedVmd {
    len: u64,
    modified: Option<SystemTime>,
    /// 使用 Weak：所有动画句柄释放后自动回收，避免长时间游玩后常驻原生堆内存。
    animation: Weak<VmdAnimation>,
}

const MAX_FBX_CACHE_ENTRIES: usize = 8;

pub(crate) struct CachedFbx {
    len: u64,
    modified: Option<SystemTime>,
    last_used: Instant,
    /// FbxCache 在引擎内无其他长期强引用持有者，若用 Weak 会导致命中率归零；
    /// 因此保留强引用 Arc 并按 LRU 上限淘汰控制常驻内存。
    cache: Arc<FbxCache>,
}

pub(crate) struct CachedPmxAsset {
    len: u64,
    modified: Option<SystemTime>,
    /// 使用 Weak：所有同款实例释放后自动回收静态几何体，避免换装预览后常驻堆内存。
    asset: Weak<PmxAsset>,
}

pub(crate) struct NativeRuntime {
    next_handle: AtomicU64,
    models: RwLock<HashMap<ModelHandle, Arc<Mutex<MmdModel>>>>,
    animations: RwLock<HashMap<AnimationHandle, Arc<VmdAnimation>>>,
    textures: RwLock<HashMap<TextureHandle, Arc<Texture>>>,
    fbx_cache: RwLock<HashMap<String, CachedFbx>>,
    vmd_cache: RwLock<HashMap<String, CachedVmd>>,
    pmx_cache: RwLock<HashMap<String, CachedPmxAsset>>,
}

impl NativeRuntime {
    pub(crate) fn new() -> Self {
        Self {
            next_handle: AtomicU64::new(1),
            models: RwLock::new(HashMap::new()),
            animations: RwLock::new(HashMap::new()),
            textures: RwLock::new(HashMap::new()),
            fbx_cache: RwLock::new(HashMap::new()),
            vmd_cache: RwLock::new(HashMap::new()),
            pmx_cache: RwLock::new(HashMap::new()),
        }
    }

    pub(crate) fn register_model(&self, model: MmdModel) -> BridgeResult<ModelHandle> {
        let handle = ModelHandle::new(self.allocate_handle()?)?;
        self.models
            .write()?
            .insert(handle, Arc::new(Mutex::new(model)));
        Ok(handle)
    }

    pub(crate) fn model(&self, handle: ModelHandle) -> BridgeResult<Arc<Mutex<MmdModel>>> {
        self.models
            .read()?
            .get(&handle)
            .cloned()
            .ok_or_else(|| BridgeError::InvalidHandle(handle.raw()))
    }

    pub(crate) fn remove_model(&self, handle: ModelHandle) -> BridgeResult<bool> {
        Ok(self.models.write()?.remove(&handle).is_some())
    }

    pub(crate) fn register_animation(
        &self,
        animation: VmdAnimation,
    ) -> BridgeResult<AnimationHandle> {
        self.register_shared_animation(Arc::new(animation))
    }

    pub(crate) fn register_shared_animation(
        &self,
        animation: Arc<VmdAnimation>,
    ) -> BridgeResult<AnimationHandle> {
        let handle = AnimationHandle::new(self.allocate_handle()?)?;
        self.animations.write()?.insert(handle, animation);
        Ok(handle)
    }

    pub(crate) fn animation(&self, handle: AnimationHandle) -> BridgeResult<Arc<VmdAnimation>> {
        self.animations
            .read()?
            .get(&handle)
            .cloned()
            .ok_or_else(|| BridgeError::InvalidHandle(handle.raw()))
    }

    pub(crate) fn replace_animation(
        &self,
        handle: AnimationHandle,
        animation: Arc<VmdAnimation>,
    ) -> BridgeResult<()> {
        let previous = self.animations.write()?.insert(handle, animation);
        if previous.is_none() {
            return Err(BridgeError::InvalidHandle(handle.raw()));
        }
        Ok(())
    }

    pub(crate) fn remove_animation(&self, handle: AnimationHandle) -> BridgeResult<bool> {
        Ok(self.animations.write()?.remove(&handle).is_some())
    }

    pub(crate) fn register_texture(&self, texture: Texture) -> BridgeResult<TextureHandle> {
        let handle = TextureHandle::new(self.allocate_handle()?)?;
        self.textures
            .write()?
            .insert(handle, Arc::new(texture));
        Ok(handle)
    }

    pub(crate) fn texture(&self, handle: TextureHandle) -> BridgeResult<Arc<Texture>> {
        self.textures
            .read()?
            .get(&handle)
            .cloned()
            .ok_or_else(|| BridgeError::InvalidHandle(handle.raw()))
    }

    pub(crate) fn remove_texture(&self, handle: TextureHandle) -> BridgeResult<bool> {
        Ok(self.textures.write()?.remove(&handle).is_some())
    }

    pub(crate) fn fbx(
        &self,
        path: &str,
        len: u64,
        modified: Option<SystemTime>,
    ) -> BridgeResult<Option<Arc<FbxCache>>> {
        let mut guard = self.fbx_cache.write()?;
        if let Some(cached) = guard.get_mut(path) {
            if cached.len == len && cached.modified == modified {
                cached.last_used = Instant::now();
                return Ok(Some(cached.cache.clone()));
            }
        }
        Ok(None)
    }

    pub(crate) fn cache_fbx(
        &self,
        path: String,
        len: u64,
        modified: Option<SystemTime>,
        cache: Arc<FbxCache>,
    ) -> BridgeResult<()> {
        let mut guard = self.fbx_cache.write()?;
        if !guard.contains_key(&path) && guard.len() >= MAX_FBX_CACHE_ENTRIES {
            if let Some(oldest_key) = guard
                .iter()
                .min_by_key(|(_, entry)| entry.last_used)
                .map(|(k, _)| k.clone())
            {
                guard.remove(&oldest_key);
            }
        }
        guard.insert(
            path,
            CachedFbx {
                len,
                modified,
                last_used: Instant::now(),
                cache,
            },
        );
        Ok(())
    }

    pub(crate) fn vmd(
        &self,
        path: &str,
        len: u64,
        modified: Option<SystemTime>,
    ) -> BridgeResult<Option<Arc<VmdAnimation>>> {
        let guard = self.vmd_cache.read()?;
        Ok(guard.get(path).and_then(|cached| {
            if cached.len == len && cached.modified == modified {
                cached.animation.upgrade()
            } else {
                None
            }
        }))
    }

    pub(crate) fn cache_vmd(
        &self,
        path: String,
        len: u64,
        modified: Option<SystemTime>,
        animation: Arc<VmdAnimation>,
    ) -> BridgeResult<()> {
        let mut guard = self.vmd_cache.write()?;
        guard.retain(|_, cached| cached.animation.strong_count() > 0);
        guard.insert(
            path,
            CachedVmd {
                len,
                modified,
                animation: Arc::downgrade(&animation),
            },
        );
        Ok(())
    }

    pub(crate) fn pmx_asset(
        &self,
        path: &str,
        len: u64,
        modified: Option<SystemTime>,
    ) -> BridgeResult<Option<Arc<PmxAsset>>> {
        let guard = self.pmx_cache.read()?;
        Ok(guard.get(path).and_then(|cached| {
            if cached.len == len && cached.modified == modified {
                cached.asset.upgrade()
            } else {
                None
            }
        }))
    }

    pub(crate) fn cache_pmx_asset(
        &self,
        path: String,
        len: u64,
        modified: Option<SystemTime>,
        asset: Arc<PmxAsset>,
    ) -> BridgeResult<()> {
        let mut guard = self.pmx_cache.write()?;
        guard.retain(|_, cached| cached.asset.strong_count() > 0);
        guard.insert(
            path,
            CachedPmxAsset {
                len,
                modified,
                asset: Arc::downgrade(&asset),
            },
        );
        Ok(())
    }

    fn allocate_handle(&self) -> BridgeResult<u64> {
        self.next_handle
            .fetch_update(Ordering::Relaxed, Ordering::Relaxed, |current| {
                (current <= i64::MAX as u64).then_some(current + 1)
            })
            .map_err(|_| BridgeError::SizeOverflow)
    }
}

#[cfg(test)]
mod tests {
    use std::sync::Arc;
    use std::thread;

    use crate::model::MmdModel;

    use super::NativeRuntime;

    #[test]
    fn model_lookup_should_release_registry_lock_before_model_lock() {
        let runtime = NativeRuntime::new();
        let handle = runtime
            .register_model(MmdModel::new())
            .expect("model should register");
        let model = runtime.model(handle).expect("model should exist");

        runtime.remove_model(handle).expect("model should delete");

        assert!(runtime.model(handle).is_err());
        assert!(model.lock().is_ok());
    }

    #[test]
    fn model_lookup_should_reject_unknown_typed_handle() {
        let runtime = NativeRuntime::new();
        let handle = super::ModelHandle::from_raw(999).expect("positive handle should parse");

        assert!(runtime.model(handle).is_err());
    }

    #[test]
    fn concurrent_delete_should_not_invalidate_existing_lease() {
        let runtime = Arc::new(NativeRuntime::new());
        let handle = runtime
            .register_model(MmdModel::new())
            .expect("model should register");
        let lease = runtime.model(handle).expect("model should exist");
        let deleting_runtime = Arc::clone(&runtime);

        thread::spawn(move || deleting_runtime.remove_model(handle))
            .join()
            .expect("delete thread should finish")
            .expect("delete should succeed");

        assert!(lease.lock().is_ok());
        assert!(runtime.model(handle).is_err());
    }

    #[test]
    fn vmd_cache_should_share_arc_and_invalidate_on_metadata_change() {
        use std::time::{Duration, UNIX_EPOCH};
        use crate::animation::{Motion, VmdAnimation};

        let runtime = NativeRuntime::new();
        let t1 = Some(UNIX_EPOCH + Duration::from_secs(10));
        let t2 = Some(UNIX_EPOCH + Duration::from_secs(20));
        let anim = Arc::new(VmdAnimation::from_motion(Motion::new()));

        runtime
            .cache_vmd("walk.vmd".to_string(), 128, t1, Arc::clone(&anim))
            .expect("cache_vmd should succeed");

        let hit = runtime
            .vmd("walk.vmd", 128, t1)
            .expect("vmd lookup ok")
            .expect("same len and mtime should hit");
        assert!(Arc::ptr_eq(&hit, &anim));

        // 两个独立句柄共享同一份只读 VmdAnimation，且删除一个句柄不影响另一个句柄与缓存
        let h1 = runtime
            .register_shared_animation(Arc::clone(&hit))
            .expect("register h1");
        let h2 = runtime
            .register_shared_animation(Arc::clone(&hit))
            .expect("register h2");
        assert_ne!(h1, h2);
        runtime.remove_animation(h1).expect("remove h1");
        assert!(Arc::ptr_eq(
            &runtime.animation(h2).expect("h2 stays valid"),
            &anim
        ));

        // 文件大小或修改时间变更后必须失效
        assert!(runtime.vmd("walk.vmd", 256, t1).expect("lookup").is_none());
        assert!(runtime.vmd("walk.vmd", 128, t2).expect("lookup").is_none());

        // 释放全部强引用后 Weak 缓存应自动回收
        runtime.remove_animation(h2).expect("remove h2");
        drop(hit);
        drop(anim);
        assert!(runtime.vmd("walk.vmd", 128, t1).expect("lookup").is_none());
    }

    #[test]
    fn pmx_asset_cache_should_share_static_buffers_and_give_unique_manager_ids() {
        use std::time::{Duration, UNIX_EPOCH};
        use glam::{Vec2, Vec3};
        use crate::model::{MmdMaterial, RuntimeVertex, SubMesh, VertexWeight};
        use crate::morph::{Morph, MorphType, VertexMorphOffset};

        let mut base = MmdModel::new();
        base.name = "shared_test".to_string();
        base.vertices = Arc::new(vec![
            RuntimeVertex { position: Vec3::new(0.0, 0.0, 0.0), normal: Vec3::Y, uv: Vec2::ZERO },
            RuntimeVertex { position: Vec3::new(1.0, 0.0, 0.0), normal: Vec3::Y, uv: Vec2::ZERO },
            RuntimeVertex { position: Vec3::new(0.0, 1.0, 0.0), normal: Vec3::Y, uv: Vec2::ZERO },
        ]);
        base.indices = Arc::new(vec![0, 1, 2]);
        base.weights = Arc::new(vec![
            VertexWeight::Bdef1 { bone: 0 },
            VertexWeight::Bdef1 { bone: 0 },
            VertexWeight::Bdef1 { bone: 0 },
        ]);
        base.materials = Arc::new(vec![MmdMaterial::default()]);
        base.submeshes = Arc::new(vec![SubMesh::new(0, 3, 0)]);
        base.update_positions = base.vertices.iter().map(|v| v.position).collect();
        base.update_normals = base.vertices.iter().map(|v| v.normal).collect();
        base.update_uvs = base.vertices.iter().map(|v| v.uv).collect();
        base.bone_manager.add_bone(crate::skeleton::BoneLink::new("root".to_string()));
        base.bone_manager.build_hierarchy();
        let mut morph = Morph::new("blink".to_string(), MorphType::Vertex);
        morph.vertex_offsets = Arc::new(vec![VertexMorphOffset {
            vertex_index: 0,
            offset: Vec3::new(0.0, 0.1, 0.0),
        }]);
        base.morph_manager.add_morph(morph);
        base.morph_manager.set_material_count(1);
        base.morph_manager.set_vertex_count(3);
        base.init_material_visibility();
        base.update();

        let runtime = NativeRuntime::new();
        let t1 = Some(UNIX_EPOCH + Duration::from_secs(10));
        let t2 = Some(UNIX_EPOCH + Duration::from_secs(20));
        let asset = base.to_pmx_asset();
        runtime
            .cache_pmx_asset("model.pmx".to_string(), 4096, t1, Arc::clone(&asset))
            .expect("cache_pmx_asset ok");

        let hit = runtime
            .pmx_asset("model.pmx", 4096, t1)
            .expect("lookup ok")
            .expect("same metadata hits");
        assert!(Arc::ptr_eq(&hit, &asset));
        assert!(runtime.pmx_asset("model.pmx", 8192, t1).expect("lookup").is_none());
        assert!(runtime.pmx_asset("model.pmx", 4096, t2).expect("lookup").is_none());

        let m1 = MmdModel::from_pmx_asset(&hit);
        let m2 = MmdModel::from_pmx_asset(&hit);
        // 静态几何体、索引、权重、材质、子网格及 Morph 偏移表指针完全相同
        assert!(Arc::ptr_eq(&m1.vertices, &m2.vertices));
        assert!(Arc::ptr_eq(&m1.indices, &m2.indices));
        assert!(Arc::ptr_eq(&m1.weights, &m2.weights));
        assert!(Arc::ptr_eq(&m1.materials, &m2.materials));
        assert!(Arc::ptr_eq(&m1.submeshes, &m2.submeshes));
        assert!(Arc::ptr_eq(
            &m1.morph_manager.get_morph(0).unwrap().vertex_offsets,
            &m2.morph_manager.get_morph(0).unwrap().vertex_offsets,
        ));
        // 懒构建的默认 GPU 拓扑应跨同款实例直接共享同一个 Arc
        let t_m1 = m1.gpu_skinning_topology().expect("m1 topo");
        let t_m2 = m2.gpu_skinning_topology().expect("m2 topo");
        assert!(Arc::ptr_eq(&t_m1, &t_m2));
        // 但管理器 ID 必须独立唯一，避免动画层绑定缓存 ABA 复用
        assert_ne!(m1.bone_manager.id(), m2.bone_manager.id());
        assert_ne!(m1.morph_manager.id(), m2.morph_manager.id());

        // 释放全部强引用后 Weak 缓存应自动回收
        drop(m1);
        drop(m2);
        drop(hit);
        drop(asset);
        assert!(runtime.pmx_asset("model.pmx", 4096, t1).expect("lookup").is_none());
    }
}
