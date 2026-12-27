//! 负责集中管理 native 对象生命周期，并缩短 registry 锁的持有时间。

use std::collections::HashMap;
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::{Arc, Mutex, RwLock};
use std::time::SystemTime;

use once_cell::sync::Lazy;

use crate::animation::fbx_loader::FbxCache;
use crate::animation::VmdAnimation;
use crate::model::MmdModel;
use crate::texture::Texture;

use super::{AnimationHandle, BridgeError, BridgeResult, ModelHandle, TextureHandle};

pub static NATIVE_RUNTIME: Lazy<NativeRuntime> = Lazy::new(NativeRuntime::new);

pub(crate) struct CachedVmd {
    len: u64,
    modified: Option<SystemTime>,
    animation: Arc<VmdAnimation>,
}

pub(crate) struct NativeRuntime {
    next_handle: AtomicU64,
    models: RwLock<HashMap<ModelHandle, Arc<Mutex<MmdModel>>>>,
    animations: RwLock<HashMap<AnimationHandle, Arc<VmdAnimation>>>,
    textures: RwLock<HashMap<TextureHandle, Arc<Texture>>>,
    fbx_cache: RwLock<HashMap<String, Arc<FbxCache>>>,
    vmd_cache: RwLock<HashMap<String, CachedVmd>>,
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

    pub(crate) fn fbx(&self, path: &str) -> BridgeResult<Option<Arc<FbxCache>>> {
        Ok(self.fbx_cache.read()?.get(path).cloned())
    }

    pub(crate) fn cache_fbx(&self, path: String, cache: Arc<FbxCache>) -> BridgeResult<()> {
        self.fbx_cache.write()?.insert(path, cache);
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
            (cached.len == len && cached.modified == modified).then(|| cached.animation.clone())
        }))
    }

    pub(crate) fn cache_vmd(
        &self,
        path: String,
        len: u64,
        modified: Option<SystemTime>,
        animation: Arc<VmdAnimation>,
    ) -> BridgeResult<()> {
        self.vmd_cache.write()?.insert(
            path,
            CachedVmd {
                len,
                modified,
                animation,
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
    }
}
