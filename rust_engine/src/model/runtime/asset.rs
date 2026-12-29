//! 只读共享 PMX 静态资产快照与内存占用统计

use crate::morph::MorphManager;
use crate::skeleton::BoneManager;
use glam::{Mat4, Quat, Vec2, Vec3};
use std::sync::{Arc, Mutex};

use super::super::{GpuSkinningError, GpuSkinningTopology, MmdMaterial, RuntimeVertex, SubMesh, VertexWeight};
use super::MmdModel;

/// 只读共享 PMX 静态资产：61 个同款角色仅解析 1 次、仅存 1 份几何/材质/Morph 偏移/刚体表。
pub struct PmxAsset {
    name: String,
    vertices: Arc<Vec<RuntimeVertex>>,
    indices: Arc<Vec<u32>>,
    weights: Arc<Vec<VertexWeight>>,
    materials: Arc<Vec<MmdMaterial>>,
    submeshes: Arc<Vec<SubMesh>>,
    texture_paths: Arc<Vec<String>>,
    rigid_bodies: Arc<Vec<mmd::pmx::rigid_body::RigidBody>>,
    joints: Arc<Vec<mmd::pmx::joint::Joint>>,
    bone_manager_template: BoneManager,
    morph_manager_template: MorphManager,
    initial_positions: Arc<Vec<Vec3>>,
    initial_normals: Arc<Vec<Vec3>>,
    initial_uvs: Arc<Vec<Vec2>>,
    render_data_cache: Option<Arc<crate::jni_bridge::render_data::StaticRenderCache>>,
    pub(super) default_gpu_topology: Mutex<Option<Result<Arc<GpuSkinningTopology>, GpuSkinningError>>>,
}

impl MmdModel {
    /// 从已加载并完成初始蒙皮的 PMX 模型提取只读共享静态资产（供后续同款实例零解析复用）。
    pub fn to_pmx_asset(&self) -> Arc<PmxAsset> {
        let render_data_cache = self
            .render_data_cache
            .lock()
            .unwrap_or_else(|p| p.into_inner())
            .clone();
        let default_gpu_topology = if !self.head_mask_active()
            && self.material_visible.iter().all(|&v| v)
        {
            self.gpu_skinning_topology_cache().clone()
        } else {
            None
        };
        let mut bone_manager_template = self.bone_manager.clone_with_new_id();
        bone_manager_template.clear_physics_bone_indices();
        bone_manager_template.clear_ragdoll_bone_indices();
        bone_manager_template.reset_all_ik_enabled();
        bone_manager_template.reset_all_transforms();
        let mut morph_manager_template = self.morph_manager.clone_with_new_id();
        morph_manager_template.reset_all_weights();
        let initial_positions: Vec<Vec3> = self.vertices.iter().map(|v| v.position).collect();
        let initial_normals: Vec<Vec3> = self.vertices.iter().map(|v| v.normal).collect();
        let initial_uvs: Vec<Vec2> = self.vertices.iter().map(|v| v.uv).collect();
        Arc::new(PmxAsset {
            name: self.name.clone(),
            vertices: Arc::clone(&self.vertices),
            indices: Arc::clone(&self.indices),
            weights: Arc::clone(&self.weights),
            materials: Arc::clone(&self.materials),
            submeshes: Arc::clone(&self.submeshes),
            texture_paths: Arc::clone(&self.texture_paths),
            rigid_bodies: Arc::clone(&self.rigid_bodies),
            joints: Arc::clone(&self.joints),
            bone_manager_template,
            morph_manager_template,
            initial_positions: Arc::new(initial_positions),
            initial_normals: Arc::new(initial_normals),
            initial_uvs: Arc::new(initial_uvs),
            render_data_cache,
            default_gpu_topology: Mutex::new(default_gpu_topology),
        })
    }

    pub(crate) fn attach_pmx_asset(&mut self, asset: Arc<PmxAsset>) {
        self.pmx_asset = Some(asset);
    }

    /// 从共享 PMX 静态资产实例化一个独立运行时模型（独立骨骼/Morph 状态与唯一管理器 ID，零几何复制）。
    pub fn from_pmx_asset(asset: &Arc<PmxAsset>) -> Self {
        let mut model = Self::new();
        model.name = asset.name.clone();
        model.vertices = Arc::clone(&asset.vertices);
        model.indices = Arc::clone(&asset.indices);
        model.weights = Arc::clone(&asset.weights);
        model.materials = Arc::clone(&asset.materials);
        model.submeshes = Arc::clone(&asset.submeshes);
        model.texture_paths = Arc::clone(&asset.texture_paths);
        model.rigid_bodies = Arc::clone(&asset.rigid_bodies);
        model.joints = Arc::clone(&asset.joints);
        model.pmx_asset = Some(Arc::clone(asset));
        model.bone_manager = asset.bone_manager_template.clone_with_new_id();
        model.morph_manager = asset.morph_manager_template.clone_with_new_id();
        model.update_positions = (*asset.initial_positions).clone();
        model.update_normals = (*asset.initial_normals).clone();
        model.update_uvs = (*asset.initial_uvs).clone();
        if let Some(ref cached) = asset.render_data_cache {
            *model
                .render_data_cache
                .lock()
                .unwrap_or_else(|p| p.into_inner()) = Some(Arc::clone(cached));
        }
        if let Some(ref topo) = *asset
            .default_gpu_topology
            .lock()
            .unwrap_or_else(|p| p.into_inner())
        {
            *model.gpu_skinning_topology_cache() = Some(topo.clone());
        }
        model.init_material_visibility();
        model.update();
        model
    }

    pub fn memory_usage(&self) -> u64 {
        use std::mem::size_of;
        let mut total: u64 = 0;

        // 静态数据
        total += (self.vertices.capacity() * size_of::<RuntimeVertex>()) as u64;
        total += (self.indices.capacity() * size_of::<u32>()) as u64;
        total += (self.weights.capacity() * size_of::<VertexWeight>()) as u64;
        total += (self.materials.capacity() * size_of::<MmdMaterial>()) as u64;
        total += (self.submeshes.capacity() * size_of::<SubMesh>()) as u64;
        // texture_paths: 每个 String 有堆分配
        for s in self.texture_paths.iter() {
            total += s.capacity() as u64;
        }
        total += (self.texture_paths.capacity() * size_of::<String>()) as u64;

        // PMX 原始数据（刚体/关节）
        total +=
            (self.rigid_bodies.capacity() * size_of::<mmd::pmx::rigid_body::RigidBody>()) as u64;
        total += (self.joints.capacity() * size_of::<mmd::pmx::joint::Joint>()) as u64;

        // 运行时更新缓冲区
        total += (self.update_positions.capacity() * size_of::<Vec3>()) as u64;
        total += (self.update_normals.capacity() * size_of::<Vec3>()) as u64;
        total += (self.update_uvs.capacity() * size_of::<Vec2>()) as u64;
        total += (self.update_positions_raw.capacity() * size_of::<f32>()) as u64;
        total += (self.update_normals_raw.capacity() * size_of::<f32>()) as u64;
        total += (self.update_uvs_raw.capacity() * size_of::<f32>()) as u64;

        // 材质 Morph 结果缓存
        total += (self.material_morph_results_flat_cache.capacity() * size_of::<f32>()) as u64;

        // 物理缓冲区
        total += (self.physics_bone_transforms_buf.capacity() * size_of::<Mat4>()) as u64;
        total += (self.transition_local_poses.capacity() * size_of::<(glam::Quat, glam::Vec3)>()) as u64;

        // 材质可见性
        total += (self.material_visible.capacity() * size_of::<bool>()) as u64;
        total += (self.head_submesh_flags.capacity() * size_of::<bool>()) as u64;

        // 第一人称头部掩码与 CPU 路径过滤结果
        total += (self.head_vertex_mask.capacity() * size_of::<bool>()) as u64;
        if let Some(filter) = &self.cpu_head_filter {
            total += (filter.indices.capacity() * size_of::<u32>()) as u64;
            total += (filter.ranges.capacity() * size_of::<(u32, u32)>()) as u64;
        }

        // 子系统估算
        total += self.bone_manager.memory_usage();
        total += self.morph_manager.memory_usage();

        // VPD 骨骼覆盖
        total += (self.vpd_bone_overrides.capacity()
            * (size_of::<usize>() + size_of::<(Vec3, Quat)>())) as u64;

        total
    }
}
