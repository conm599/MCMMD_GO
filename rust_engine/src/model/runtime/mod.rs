//! 负责单个 MMD 模型的动画、Morph、物理与 CPU 蒙皮状态。

mod first_person;
mod morph_blink;
mod physics_ragdoll;
#[cfg(test)]
mod tests;
mod vr;

pub(crate) use first_person::CpuHeadFilter;
pub use vr::ModelVrDebugSnapshot;

use crate::animation::{AnimationLayerManager, VmdAnimation};
use crate::morph::{MorphManager, MorphType};
use crate::physics::MMDPhysics;
use crate::skeleton::BoneManager;
use crate::vr::{VrDebugState, VrIkSolver, VrTrackingFrame};
use crate::vrm_runtime::{VrmModelRuntimeState, VrmRuntimeInput, VrmRuntimeOutput};
use glam::{Mat4, Quat, Vec2, Vec3, Vec4};
use rayon::prelude::*;
use std::collections::HashMap;
use std::sync::{Arc, Mutex, MutexGuard};

use super::VrmExtensions;
use super::{
    is_face_material_name, material_should_outline, pack_material_rgba8, GpuMaterialMergeKey,
    GpuSkinningError, GpuSkinningTopology, MmdMaterial, RuntimeVertex, SubMesh, VertexWeight,
};

const PARALLEL_SKINNING_VERTEX_THRESHOLD: usize = 4_096;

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
    default_gpu_topology: Mutex<Option<Result<Arc<GpuSkinningTopology>, GpuSkinningError>>>,
}

/// MMD 运行时模型
pub struct MmdModel {
    // 静态数据（Arc 共享：同款 PMX 的 61 个实例仅保留 1 份只读堆内存）
    pub name: String,
    pub vertices: Arc<Vec<RuntimeVertex>>,
    pub indices: Arc<Vec<u32>>,
    pub weights: Arc<Vec<VertexWeight>>,
    pub materials: Arc<Vec<MmdMaterial>>,
    pub submeshes: Arc<Vec<SubMesh>>,
    pub texture_paths: Arc<Vec<String>>,
    pub(crate) temp_texture_files: Vec<std::path::PathBuf>,
    pub rigid_bodies: Arc<Vec<mmd::pmx::rigid_body::RigidBody>>,
    pub joints: Arc<Vec<mmd::pmx::joint::Joint>>,
    /// 持有所属共享 PMX 资产强引用（维持 Weak 缓存存活并实现默认 GPU 拓扑懒共享）。
    pmx_asset: Option<Arc<PmxAsset>>,

    // 运行时数据
    pub update_positions: Vec<Vec3>,
    pub update_normals: Vec<Vec3>,
    pub update_uvs: Vec<Vec2>,
    /// JNI/渲染用平铺缓冲区（避免 Vec3/Vec2 内存对齐导致错位）
    pub update_positions_raw: Vec<f32>,
    pub update_normals_raw: Vec<f32>,
    pub update_uvs_raw: Vec<f32>,
    /// UV 变化脏标记：无 UV Morph 变动时跳过每帧 rayon UV 拷写
    uvs_raw_dirty: bool,
    /// 当前是否仍有非零 UV Morph 偏移（用于 render_data 安全决定是否复用静态 UV 缓存）
    pub(crate) uv_morph_active: bool,
    /// render_data 静态缓存（indices 校验 / should_outline / submesh_centers / static tri UV）
    pub(crate) render_data_cache: Mutex<Option<Arc<crate::jni_bridge::render_data::StaticRenderCache>>>,

    // 子系统
    pub bone_manager: BoneManager,
    pub morph_manager: MorphManager,

    // 动画层系统（支持多轨并行动画）
    animation_layer_manager: AnimationLayerManager,

    // 头部旋转
    head_angle_x: f32,
    head_angle_y: f32,
    head_angle_z: f32,
    head_bone_cached: Option<usize>, // 缓存头部骨骼索引（避免每帧查找）
    head_bone_searched: bool,        // 是否已搜索过头部骨骼

    // 眼球追踪（看向摄像头）
    eye_angle_x: f32,
    eye_angle_y: f32,
    eye_tracking_enabled: bool,
    eye_bone_left: Option<usize>,  // 缓存左眼骨骼索引
    eye_bone_right: Option<usize>, // 缓存右眼骨骼索引
    eye_max_angle: f32,            // 最大眼球角度（弧度）

    // 自动眨眼
    auto_blink_enabled: bool,
    // 是否允许动画层评估 VMD Morph 轨道（默认开启；关闭后仍保留静态/手动 Morph、自动眨眼与死亡闭眼）
    animation_morph_evaluation_enabled: bool,
    blink_timer: f32,                 // 当前计时器
    blink_interval: f32,              // 眨眼间隔（秒）
    blink_duration: f32,              // 眨眼持续时间（秒）
    blink_phase: f32,                 // 眨眼进度 0-1（0=督开, 0.5=闭眼, 1=督开）
    is_blinking: bool,                // 是否正在眨眼
    blink_morph_index: Option<usize>, // 缓存眨眼 Morph 索引

    debug_logged: bool,
    render_revision: u64,
    pose_revision: u64,
    geometry_revision: u64,
    material_revision: u64,
    geometry_morph_signature: u64,
    material_morph_signature: u64,
    effective_morph_weights: Vec<f32>,
    had_active_morph: bool,
    gpu_skinning_enabled: bool,
    /// GPU 蒙皮拓扑缓存。
    ///
    /// 为什么不能用 OnceLock：拓扑里含索引缓冲，索引缓冲会被「头部顶点掩码」过滤，
    /// 而掩码要跟着第一人称开关来回切换 → 拓扑必须能失效重建。
    /// 用 Mutex 包一层既保留懒加载，又允许在掩码状态变化时整体作废。
    gpu_skinning_topology: Mutex<Option<Result<Arc<GpuSkinningTopology>, GpuSkinningError>>>,

    /// VRM 模型标志（影响坐标系处理）
    is_vrm: bool,
    vrm_runtime_state: Option<Box<VrmModelRuntimeState>>,

    // 模型全局变换
    model_transform: Mat4,

    // 物理系统
    physics: Option<MMDPhysics>,
    physics_enabled: bool,
    physics_init_failed: bool,
    riding_mode: bool,
    /// 两段拆分帧更新：Phase 1（主线程）记录的待消费物理步长，Phase 2（批量 rayon）消费后置 None。
    pending_post_physics_dt: Option<f32>,
    /// 骨骼变换缓冲区（避免每帧堆分配）
    physics_bone_transforms_buf: Vec<Mat4>,

    /// Death ragdoll (takes over the main body bones, independent of MMD physics)
    ragdoll: Option<crate::ragdoll::MmdRagdoll>,
    /// Freeze flag: when true the ragdoll stops stepping (pose is held, saves CPU)
    ragdoll_frozen: bool,

    // 材质可见性控制（用于脱外套等功能）
    material_visible: Vec<bool>,
    user_material_visible: Vec<bool>,

    /// 材质 Morph 结果展平缓存（按 material_revision 失效，避免每帧重建）
    material_morph_results_flat_cache: Vec<f32>,
    material_morph_flat_revision: u64,
    material_morph_flat_count: usize,

    // VPD 骨骼姿势覆盖（骨骼索引 -> (位移, 旋转)）
    vpd_bone_overrides: HashMap<usize, (Vec3, Quat)>,

    // ======== 第一人称模式 ========
    /// 第一人称模式是否启用
    first_person_enabled: bool,
    /// 头部骨骼索引缓存（模型加载后计算一次）
    head_bone_index: Option<usize>,
    /// 每个子网格是否属于头部（基于顶点位置自动检测）
    head_submesh_flags: Vec<bool>,
    /// 脖子分界线的 Y 坐标（模型局部空间），头部检测用
    head_cutoff_y: Option<f32>,
    /// 头部顶点掩码：true = 该顶点在脖子分界线以上（静止姿势判定）。
    ///
    /// 为什么需要顶点级掩码：材质级隐藏只能整块隐藏材质，而很多模型把
    /// 「身体皮肤 + 脖子皮肤」放在同一个材质里（如「肌2」），整块隐藏会把四肢一起弄没，
    /// 不隐藏又会让第一人称相机卡在脖子里、低头看到自己身体的内部。
    /// 只有在索引层面剔除「脖子分界线以上」的三角形，才能既去掉脖子又不影响身体。
    head_vertex_mask: Vec<bool>,
    /// 头部顶点掩码是否启用。
    ///
    /// 只由 PMX 的第一人称开关（`set_first_person_mode` 的非 VRM 分支）控制。
    /// VRM 模型的第一人称可见性由 UniVRM 的 mesh annotation 决定，
    /// 和材质级隐藏一样走独立通道（`set_first_person_mode` 的 VRM 分支会提前返回），
    /// 所以这里绝不能跟着 `first_person_enabled` 走 ——
    /// 否则会覆盖 VRM 作者自己安排的第一人称网格。
    head_mask_enabled: bool,
    /// 手动脖子水平切割平面开关（启用时绕过整块材质隐藏，按 plane_y 精确裁剪三角形）
    first_person_neck_cut_enabled: bool,
    /// 手动切割平面相对 `head_cutoff_y` 的 Y 偏移（模型局部空间单位）
    first_person_neck_cut_offset: f32,
    /// 自动骨骼权重头部掩码缓存，关闭手动切割平面时可直接恢复
    auto_head_vertex_mask: Vec<bool>,
    /// CPU 蒙皮路径的头部掩码过滤结果（None = 未过滤，索引缓冲与原始完全一致）
    cpu_head_filter: Option<CpuHeadFilter>,
    /// 头部检测是否已初始化
    head_detection_initialized: bool,
    /// 用户设置的材质可见性备份（进入第一人称前保存，退出时恢复）
    /// 眼睛骨骼索引缓存（両目 > 目 > 左目/右目 > 头部 fallback）
    eye_bone_index: Option<usize>,
    /// 左/右目的索引（用于取中点）
    eye_bone_pair: Option<(usize, usize)>,

    // ======== VR 手部模式 ========
    /// VR 手部渲染模式：0=全身, 1=仅左手, 2=仅右手
    vr_hand_mode: u8,
    /// 每个子网格的手部归属标记：0=身体, 1=左手, 2=右手
    hand_submesh_flags: Vec<u8>,
    /// 手部检测是否已初始化
    hand_detection_initialized: bool,
    /// 进入手部模式前的材质可见性备份

    // ======== VR 联动 ========
    /// VR 模式是否启用
    vr_enabled: bool,
    /// VR 追踪数据（3 追踪点 × 7 float = 21）
    vr_tracking_data: [f32; 21],
    /// 结构化 VR 追踪帧（共享 runtime 主通道）
    vr_tracking_frame: Option<VrTrackingFrame>,
    /// VR 手臂 IK 强度 (0.0~1.0)
    vr_ik_strength: f32,
    /// VR IK 求解器（缓存骨骼索引）
    vr_ik_solver: VrIkSolver,
    /// 最新一帧 VR 调试遥测
    vr_debug_state: VrDebugState,

    // ======== 局部姿态过渡 ========
    /// 缓存的局部骨骼姿态（过渡开始时的局部旋转+平移，避免蒙皮矩阵混合拉长肢体）
    transition_local_poses: Vec<(Quat, Vec3)>,
    /// 过渡进度（0.0 - 1.0）
    transition_progress: f32,
    /// 过渡时长（秒）
    transition_duration: f32,
    /// 是否正在过渡
    is_transitioning: bool,

    // ======== 手臂自动避让 ========
    arm_avoidance: crate::physics::arm_avoidance::ArmAvoidanceState,
}

impl MmdModel {
    /// 创建空模型
    pub fn new() -> Self {
        Self {
            name: String::new(),
            vertices: Arc::new(Vec::new()),
            indices: Arc::new(Vec::new()),
            weights: Arc::new(Vec::new()),
            materials: Arc::new(Vec::new()),
            submeshes: Arc::new(Vec::new()),
            texture_paths: Arc::new(Vec::new()),
            temp_texture_files: Vec::new(),
            rigid_bodies: Arc::new(Vec::new()),
            joints: Arc::new(Vec::new()),
            pmx_asset: None,
            update_positions: Vec::new(),
            update_normals: Vec::new(),
            update_uvs: Vec::new(),
            update_positions_raw: Vec::new(),
            update_normals_raw: Vec::new(),
            update_uvs_raw: Vec::new(),
            uvs_raw_dirty: true,
            uv_morph_active: false,
            render_data_cache: Mutex::new(None),
            bone_manager: BoneManager::new(),
            morph_manager: MorphManager::new(),
            animation_layer_manager: AnimationLayerManager::new(4), // 默认4层
            head_angle_x: 0.0,
            head_angle_y: 0.0,
            head_angle_z: 0.0,
            head_bone_cached: None,
            head_bone_searched: false,
            eye_angle_x: 0.0,
            eye_angle_y: 0.0,
            eye_tracking_enabled: false,
            eye_bone_left: None,
            eye_bone_right: None,
            eye_max_angle: 0.35, // 默认约 20 度
            auto_blink_enabled: false,
            animation_morph_evaluation_enabled: true,
            blink_timer: 0.0,
            blink_interval: 4.0,  // 默认 4 秒眨一次
            blink_duration: 0.15, // 眨眼持续 0.15 秒
            blink_phase: 0.0,
            is_blinking: false,
            blink_morph_index: None,
            debug_logged: false,
            render_revision: 0,
            pose_revision: 0,
            geometry_revision: 0,
            material_revision: 0,
            geometry_morph_signature: u64::MAX,
            material_morph_signature: u64::MAX,
            effective_morph_weights: Vec::new(),
            had_active_morph: true,
            gpu_skinning_enabled: false,
            gpu_skinning_topology: Mutex::new(None),
            is_vrm: false,
            vrm_runtime_state: None,
            model_transform: Mat4::IDENTITY,
            physics: None,
            physics_enabled: false,
            physics_init_failed: false,
            riding_mode: false,
            pending_post_physics_dt: None,
            physics_bone_transforms_buf: Vec::new(),
        ragdoll: None,
        ragdoll_frozen: false,
            material_visible: Vec::new(),
            user_material_visible: Vec::new(),
            material_morph_results_flat_cache: Vec::new(),
            material_morph_flat_revision: u64::MAX,
            material_morph_flat_count: 0,
            vpd_bone_overrides: HashMap::new(),
            vr_hand_mode: 0,
            hand_submesh_flags: Vec::new(),
            hand_detection_initialized: false,
            vr_enabled: false,
            vr_tracking_data: [0.0; 21],
            vr_tracking_frame: None,
            vr_ik_strength: 1.0,
            vr_ik_solver: VrIkSolver::new(),
            vr_debug_state: VrDebugState::default(),
            transition_local_poses: Vec::new(),
            transition_progress: 0.0,
            transition_duration: 0.0,
            is_transitioning: false,
            arm_avoidance: crate::physics::arm_avoidance::ArmAvoidanceState::new(),
            first_person_enabled: false,
            head_bone_index: None,
            head_submesh_flags: Vec::new(),
            head_cutoff_y: None,
            head_vertex_mask: Vec::new(),
            head_mask_enabled: false,
            first_person_neck_cut_enabled: false,
            first_person_neck_cut_offset: 0.0,
            auto_head_vertex_mask: Vec::new(),
            cpu_head_filter: None,
            head_detection_initialized: false,
            eye_bone_index: None,
            eye_bone_pair: None,
        }
    }

    /// 获取顶点数量
    pub fn vertex_count(&self) -> usize {
        self.vertices.len()
    }

    /// 获取索引数量
    pub fn index_count(&self) -> usize {
        self.indices.len()
    }

    /// 获取材质数量
    pub fn material_count(&self) -> usize {
        self.materials.len()
    }

    /// 获取子网格数量
    pub fn submesh_count(&self) -> usize {
        self.submeshes.len()
    }

    pub fn initialize_vrm_runtime(&mut self, extensions: VrmExtensions) {
        if !self.is_vrm {
            return;
        }

        let mut runtime_state = VrmModelRuntimeState::new(self, extensions);
        runtime_state.initialize_output(self);
        self.vrm_runtime_state = Some(Box::new(runtime_state));
    }

    pub fn set_vrm_runtime_input(&mut self, input: VrmRuntimeInput) {
        self.first_person_enabled = input.first_person;
        if let Some(runtime_state) = self.vrm_runtime_state.as_mut() {
            runtime_state.input = input;
        }
    }

    pub fn vrm_runtime_output(&self) -> Option<&VrmRuntimeOutput> {
        self.vrm_runtime_state
            .as_deref()
            .map(|runtime_state| &runtime_state.output)
    }

    fn with_vrm_runtime_state<R>(
        &mut self,
        f: impl FnOnce(&mut Self, &mut VrmModelRuntimeState) -> R,
    ) -> Option<R> {
        let mut runtime_state = self.vrm_runtime_state.take()?;
        let result = f(self, &mut runtime_state);
        self.vrm_runtime_state = Some(runtime_state);
        Some(result)
    }

    /// 取 GPU 拓扑缓存锁。
    ///
    /// 用 `unwrap_or_else` 吞掉 poison：上一次持锁线程 panic 不应该让模型彻底不可用。
    fn gpu_skinning_topology_cache(
        &self,
    ) -> MutexGuard<'_, Option<Result<Arc<GpuSkinningTopology>, GpuSkinningError>>> {
        self.gpu_skinning_topology
            .lock()
            .unwrap_or_else(|error| error.into_inner())
    }

    /// 初始化动画状态
    pub fn initialize_animation(&mut self) {
        self.bone_manager.reset_all_transforms();
        self.morph_manager.reset_all_weights();
    }

    /// 开始动画帧
    pub fn begin_animation(&mut self) {
        self.bone_manager.begin_update();
    }

    /// 结束动画帧
    pub fn end_animation(&mut self) {
        self.bone_manager.end_update();
    }

    /// 更新 Morph 动画（GPU 蒙皮且无激活 Morph、已清回基线时跳过数万顶点拷贝与签名扫描；
    /// CPU 蒙皮每帧会就地覆盖 update_positions，必须恢复基线后再做蒙皮）
    pub fn update_morph_animation(&mut self) {
        self.update_morph_animation_inner(true);
    }

    fn update_morph_animation_inner(&mut self, include_bones: bool) {
        let active = self.morph_manager.has_any_active_morph();
        if self.gpu_skinning_enabled && !active && !self.had_active_morph {
            return;
        }
        // 先将 update_positions 重置为原始顶点位置（因为 apply_morphs 是累加操作，且 CPU 蒙皮会就地改写）
        for (i, vertex) in self.vertices.iter().enumerate() {
            if i < self.update_positions.len() {
                self.update_positions[i] = vertex.position;
            }
        }
        // 应用所有 Morph 变形（切换蒙皮后端时跳过骨骼 Morph，避免在冻结骨骼上重复叠加）
        if include_bones {
            self.morph_manager
                .apply_morphs(&mut self.bone_manager, &mut self.update_positions);
        } else {
            self.morph_manager
                .apply_morphs_without_bones(&mut self.update_positions);
        }

        // 将 UV Morph 偏移应用到 UV 缓冲区
        let uv_deltas = self.morph_manager.get_uv_morph_deltas();
        if !uv_deltas.is_empty() && (active || self.had_active_morph) {
            let mut any_uv_delta = false;
            for (i, vertex) in self.vertices.iter().enumerate() {
                if i < self.update_uvs.len() && i < uv_deltas.len() {
                    let delta = uv_deltas[i];
                    if delta != Vec2::ZERO {
                        any_uv_delta = true;
                    }
                    self.update_uvs[i] = vertex.uv + delta;
                }
            }
            self.uv_morph_active = any_uv_delta;
            self.uvs_raw_dirty = true;
        }
        self.refresh_morph_revisions();
        self.had_active_morph = active;
    }

    /// 更新骨骼动画（物理前/后）
    pub fn update_node_animation(&mut self, after_physics: bool) {
        self.bone_manager.update_transforms(after_physics);
    }

    /// 更新顶点（蒙皮计算）- 默认允许内部 rayon 并行加速
    pub fn update(&mut self) {
        self.update_with_parallel(true);
    }

    /// 更新顶点（蒙皮计算）。外层已按模型 rayon 并行时应传入 `allow_inner_parallel = false` 避免抢线程。
    pub fn update_with_parallel(&mut self, allow_inner_parallel: bool) {
        let bone_matrices = self.bone_manager.get_skinning_matrices();
        let vertex_count = self.vertices.len();
        self.pose_revision = self.pose_revision.wrapping_add(1);

        if self.gpu_skinning_enabled {
            self.render_revision = self.render_revision.wrapping_add(1);
            if !self.debug_logged {
                self.debug_logged = true;
                log::info!(
                    "MMD Debug: vertex_count={}, bone_count={} (RenderPipeline GPU 蒙皮)",
                    vertex_count,
                    bone_matrices.len(),
                );
            }
            return;
        }

        let raw_len = vertex_count * 3;
        let write_raw_buffers = self.is_vrm;
        let use_inner_parallel =
            allow_inner_parallel && vertex_count >= PARALLEL_SKINNING_VERTEX_THRESHOLD;

        if write_raw_buffers {
            if self.update_positions_raw.len() != raw_len {
                self.update_positions_raw.resize(raw_len, 0.0);
            }
            if self.update_normals_raw.len() != raw_len {
                self.update_normals_raw.resize(raw_len, 0.0);
            }
        }
        if self.update_uvs_raw.len() != self.update_uvs.len() * 2 {
            self.update_uvs_raw.resize(self.update_uvs.len() * 2, 0.0);
            self.uvs_raw_dirty = true;
        }

        if self.uvs_raw_dirty {
            if use_inner_parallel {
                self.update_uvs_raw
                    .par_chunks_mut(2)
                    .zip(self.update_uvs.par_iter())
                    .for_each(write_uv);
            } else {
                self.update_uvs_raw
                    .chunks_mut(2)
                    .zip(self.update_uvs.iter())
                    .for_each(write_uv);
            }
            self.uvs_raw_dirty = false;
        }

        // 并行蒙皮计算（非 VRM 模型跳过无用的 *_raw 双写）
        let vertices = &self.vertices;
        let weights = &self.weights;
        let positions = &mut self.update_positions;
        let normals = &mut self.update_normals;

        if write_raw_buffers {
            let pos_raw = &mut self.update_positions_raw;
            let norm_raw = &mut self.update_normals_raw;
            if use_inner_parallel {
                positions
                    .par_iter_mut()
                    .zip(normals.par_iter_mut())
                    .zip(pos_raw.par_chunks_mut(3))
                    .zip(norm_raw.par_chunks_mut(3))
                    .zip(vertices.par_iter())
                    .zip(weights.par_iter())
                    .for_each(|entry| write_skinned_vertex(entry, bone_matrices));
            } else {
                positions
                    .iter_mut()
                    .zip(normals.iter_mut())
                    .zip(pos_raw.chunks_mut(3))
                    .zip(norm_raw.chunks_mut(3))
                    .zip(vertices.iter())
                    .zip(weights.iter())
                    .for_each(|entry| write_skinned_vertex(entry, bone_matrices));
            }
        } else if use_inner_parallel {
            positions
                .par_iter_mut()
                .zip(normals.par_iter_mut())
                .zip(vertices.par_iter())
                .zip(weights.par_iter())
                .for_each(|(((pos, norm), vertex), weight)| {
                    let (sp, sn) = compute_vertex_skinning(*pos, vertex.normal, weight, bone_matrices);
                    *pos = sp;
                    *norm = sn;
                });
        } else {
            positions
                .iter_mut()
                .zip(normals.iter_mut())
                .zip(vertices.iter())
                .zip(weights.iter())
                .for_each(|(((pos, norm), vertex), weight)| {
                    let (sp, sn) = compute_vertex_skinning(*pos, vertex.normal, weight, bone_matrices);
                    *pos = sp;
                    *norm = sn;
                });
        }

        self.render_revision = self.render_revision.wrapping_add(1);

        // 调试日志（只在首次执行）
        if !self.debug_logged {
            self.debug_logged = true;
            log::info!(
                "MMD Debug: vertex_count={}, pos_raw_len={}, uv_raw_len={} (rayon并行蒙皮)",
                vertex_count,
                self.update_positions_raw.len(),
                self.update_uvs_raw.len(),
            );
        }
    }

    /// 完整动画更新流程
    pub fn update_all_animation(&mut self, vmd: Option<&VmdAnimation>, frame: f32, _elapsed: f32) {
        self.begin_animation();

        if let Some(animation) = vmd {
            animation.evaluate(frame, &mut self.bone_manager, &mut self.morph_manager);
        }

        // 应用头部旋转
        self.apply_head_rotation();

        self.update_morph_animation();
        self.update_node_animation(false);
        self.update_node_animation(true);

        self.end_animation();
        self.update();
    }

    /// 设置指定层的动画（新版多动画层接口）
    pub fn set_layer_animation(&mut self, layer_id: usize, animation: Option<Arc<VmdAnimation>>) {
        // 如果这是第一个层且设置了动画，先评估第一帧
        // 避免骨骼瞬间回到 T-pose 导致物理系统异常
        if layer_id == 0 {
            if let Some(ref anim) = animation {
                self.initialize_animation();
                anim.evaluate(0.0, &mut self.bone_manager, &mut self.morph_manager);
                self.begin_animation();
                self.update_node_animation(false);
                self.update_node_animation(true);
                self.end_animation();
            }
        }

        self.animation_layer_manager
            .set_layer_animation(layer_id, animation);
    }

    /// 播放指定层的动画
    pub fn play_layer(&mut self, layer_id: usize) {
        self.animation_layer_manager.play_layer(layer_id);
    }

    /// 停止指定层的动画
    pub fn stop_layer(&mut self, layer_id: usize) {
        self.animation_layer_manager.stop_layer(layer_id);
    }

    /// 暂停指定层的动画
    pub fn pause_layer(&mut self, layer_id: usize) {
        self.animation_layer_manager.pause_layer(layer_id);
    }

    /// 恢复指定层的动画
    pub fn resume_layer(&mut self, layer_id: usize) {
        self.animation_layer_manager.resume_layer(layer_id);
    }

    /// 设置层权重
    pub fn set_layer_weight(&mut self, layer_id: usize, weight: f32) {
        self.animation_layer_manager
            .set_layer_weight(layer_id, weight);
    }

    /// 设置层播放速度
    pub fn set_layer_speed(&mut self, layer_id: usize, speed: f32) {
        self.animation_layer_manager
            .set_layer_speed(layer_id, speed);
    }

    /// 设置层是否循环播放
    pub fn set_layer_loop(&mut self, layer_id: usize, loop_play: bool) {
        self.animation_layer_manager
            .set_layer_loop(layer_id, loop_play);
    }

    /// 跳转到指定帧
    pub fn seek_layer(&mut self, layer_id: usize, frame: f32) {
        self.animation_layer_manager.seek_layer(layer_id, frame);
    }

    /// 设置层淡入淡出时间
    pub fn set_layer_fade_times(&mut self, layer_id: usize, fade_in: f32, fade_out: f32) {
        self.animation_layer_manager
            .set_layer_fade_times(layer_id, fade_in, fade_out);
    }

    /// 带过渡地切换层动画（矩阵插值过渡）
    ///
    /// 从当前骨骼姿态平滑过渡到新动画的第一帧，避免动作切换时的突兀感。
    ///
    /// # 参数
    /// - `layer_id`: 层 ID
    /// - `animation`: 新动画
    /// - `transition_time`: 过渡时间（秒），推荐 0.2 ~ 0.5 秒
    pub fn transition_layer_to(
        &mut self,
        layer_id: usize,
        animation: Option<Arc<VmdAnimation>>,
        transition_time: f32,
    ) {
        if transition_time > 0.0 {
            self.transition_local_poses = self.bone_manager.capture_local_poses();
            self.transition_duration = transition_time;
            self.transition_progress = 0.0;
            self.is_transitioning = true;
        }

        self.animation_layer_manager
            .set_layer_animation(layer_id, animation);
        self.animation_layer_manager.play_layer(layer_id);
    }

    /// 获取指定层的最大帧数
    pub fn get_layer_max_frame(&self, layer_id: usize) -> u32 {
        self.animation_layer_manager
            .get_layer(layer_id)
            .map(|l| l.max_frame())
            .unwrap_or(0)
    }

    /// 检测层动画是否播放完毕
    pub fn is_layer_finished(&self, layer_id: usize) -> bool {
        self.animation_layer_manager.is_layer_finished(layer_id)
    }

    /// 按根骨骼名设置层的骨骼遮罩（仅影响该骨骼及其子孙）
    pub fn set_layer_bone_mask_by_name(
        &mut self,
        layer_id: usize,
        root_bone_name: Option<&str>,
    ) -> bool {
        let mask = match root_bone_name {
            Some(name) => {
                if let Some(idx) = self.bone_manager.find_bone_by_name(name) {
                    Some(self.bone_manager.collect_descendants(idx))
                } else {
                    return false;
                }
            }
            None => None,
        };
        if let Some(layer) = self.animation_layer_manager.get_layer_mut(layer_id) {
            layer.set_bone_mask(mask);
            true
        } else {
            false
        }
    }

    /// 按根骨骼名设置层的骨骼排除集（该骨骼及其子孙不受动画影响）
    pub fn set_layer_bone_exclude_by_name(
        &mut self,
        layer_id: usize,
        root_bone_name: Option<&str>,
    ) -> bool {
        let exclude = match root_bone_name {
            Some(name) => {
                if let Some(idx) = self.bone_manager.find_bone_by_name(name) {
                    Some(self.bone_manager.collect_descendants(idx))
                } else {
                    return false;
                }
            }
            None => None,
        };
        if let Some(layer) = self.animation_layer_manager.get_layer_mut(layer_id) {
            layer.set_bone_exclude(exclude);
            true
        } else {
            false
        }
    }

    /// 获取所有活跃层中的最大帧数
    pub fn get_max_frame(&self) -> u32 {
        (0..self.animation_layer_manager.layer_count())
            .map(|i| self.get_layer_max_frame(i))
            .max()
            .unwrap_or(0)
    }

    /// 更新动画（每帧调用）- 多动画层版本（CPU蒙皮模式）
    ///
    /// 真正的实现见 {@link MmdModel::tick_animation_internal}。这里原来还留着一份
    /// 早期实现，被 `return;` 挡在后面成为死代码——其中包含第二处布娃娃步进，
    /// 一旦有人删掉那句 return 就会每帧步进两次（物理速度翻倍、肉体穿地）。
    pub fn tick_animation(&mut self, elapsed: f32) {
        self.tick_animation_internal(elapsed);
    }

    /// 应用局部骨骼姿态过渡混合（先混合局部矩阵并重建全局矩阵，最后再算蒙皮矩阵）
    fn apply_transition_blend(&mut self, elapsed: f32) {
        if !self.is_transitioning {
            return;
        }

        if self.transition_local_poses.is_empty() {
            self.is_transitioning = false;
            return;
        }

        if self.transition_duration <= 0.0 {
            self.is_transitioning = false;
            self.transition_local_poses.clear();
            return;
        }

        self.transition_progress += elapsed / self.transition_duration;

        if self.transition_progress >= 1.0 {
            self.transition_progress = 1.0;
            self.is_transitioning = false;
            self.transition_local_poses.clear();
            return;
        }

        let t = self.transition_progress;
        let smooth_t = t * t * (3.0 - 2.0 * t);

        self.bone_manager
            .apply_blended_local_poses(&self.transition_local_poses, smooth_t);
    }

    /// 设置模型全局变换
    pub fn set_model_transform(&mut self, transform: Mat4) {
        self.model_transform = transform;
    }

    /// 设置模型位置和朝向（用于惯性计算）
    pub fn set_model_position_and_yaw(&mut self, x: f32, y: f32, z: f32, yaw: f32) {
        let cos_y = yaw.cos();
        let sin_y = yaw.sin();
        self.model_transform = Mat4::from_cols(
            Vec4::new(cos_y, 0.0, sin_y, 0.0),
            Vec4::new(0.0, 1.0, 0.0, 0.0),
            Vec4::new(-sin_y, 0.0, cos_y, 0.0),
            Vec4::new(x, y, z, 1.0),
        );
    }

    /// 获取模型全局变换
    pub fn model_transform(&self) -> Mat4 {
        self.model_transform
    }

    /// 设置 VRM 模型标志
    pub fn set_vrm(&mut self, is_vrm: bool) {
        self.is_vrm = is_vrm;
    }

    /// 是否为 VRM 模型
    pub fn is_vrm(&self) -> bool {
        self.is_vrm
    }

    /// 获取右手矩阵
    pub fn get_right_hand_matrix(&self) -> Mat4 {
        let names = ["右手首", "右腕", "right_hand", "RightHand"];
        for name in &names {
            if let Some(idx) = self.bone_manager.find_bone_by_name(name) {
                return self.bone_manager.get_global_transform(idx);
            }
        }
        Mat4::IDENTITY
    }

    /// 获取左手矩阵
    pub fn get_left_hand_matrix(&self) -> Mat4 {
        let names = ["左手首", "左腕", "left_hand", "LeftHand"];
        for name in &names {
            if let Some(idx) = self.bone_manager.find_bone_by_name(name) {
                return self.bone_manager.get_global_transform(idx);
            }
        }
        Mat4::IDENTITY
    }

    /// 返回最后一次 CPU 蒙皮完成后生成的渲染修订号。
    pub fn render_revision(&self) -> u64 {
        self.render_revision
    }

    /// 返回最终骨骼矩阵发生推进的修订号。
    pub fn pose_revision(&self) -> u64 {
        self.pose_revision
    }

    /// 返回 Morph 后、蒙皮前几何发生变化的修订号。
    pub fn geometry_revision(&self) -> u64 {
        self.geometry_revision
    }

    /// 返回材质 Morph 或可见性发生变化的修订号。
    pub fn material_revision(&self) -> u64 {
        self.material_revision
    }

    /// 切换 RenderPipeline 顶点着色器蒙皮，返回请求是否可由当前模型满足。
    pub fn set_gpu_skinning_enabled(&mut self, enabled: bool) -> bool {
        let accepted = !enabled || self.gpu_skinning_topology().is_ok();
        let active = enabled && accepted;
        if self.gpu_skinning_enabled != active {
            self.gpu_skinning_enabled = active;
            // 从 CPU 蒙皮切回 GPU 蒙皮时 update_positions 存的是上一帧蒙皮后坐标，必须强迫清回基线；
            // 从 GPU 切到 CPU 时若尸体已冻结不再 tick，也必须立刻用当前骨骼补跑一次 CPU 蒙皮。
            self.had_active_morph = true;
            if !self.update_positions.is_empty() {
                self.update_morph_animation_inner(false);
                if !active {
                    self.update();
                }
            }
            self.render_revision = self.render_revision.wrapping_add(1);
        }
        accepted
    }

    /// 返回当前帧是否保留 Morph 后、蒙皮前的顶点数据。
    pub fn gpu_skinning_enabled(&self) -> bool {
        self.gpu_skinning_enabled
    }

    /// 取 GPU 蒙皮拓扑（带懒加载与失效重建）。
    ///
    /// 返回 `Arc` 是为了避免每帧深拷贝整份拓扑：
    /// 这个函数每帧会被 describe/copy 路径调用好几次，
    /// 克隆 `Arc` 只是引用计数 +1，克隆拓扑本身则要复制上万个顶点。
    ///
    /// 缓存被作废的时机：头部顶点掩码状态变化（`refresh_head_mask_geometry`）。
    /// 重建出来的拓扑会带上掩码过滤后的索引缓冲，Java 侧靠
    /// `description.indexCount()/indexBytes()/drawCommandCount()` 与
    /// `MmdGpuDrawDevice.GpuMesh.matches()` 的比较自动重新拷贝缓冲，无需改 Java。
    pub(crate) fn gpu_skinning_topology(
        &self,
    ) -> Result<Arc<GpuSkinningTopology>, GpuSkinningError> {
        // 快路径：实例缓存命中直接复用
        {
            let cache = self.gpu_skinning_topology_cache();
            if let Some(cached) = cache.as_ref() {
                return clone_topology_result(cached);
            }
        }

        // 若处于默认态（无头掩码且全材质可见），优先跨同款实例懒共享 PmxAsset 上的默认拓扑
        let use_shared_default = !self.head_mask_active()
            && self.material_visible.iter().all(|&v| v);
        if use_shared_default {
            if let Some(ref asset) = self.pmx_asset {
                let mut shared_guard = asset
                    .default_gpu_topology
                    .lock()
                    .unwrap_or_else(|p| p.into_inner());
                let built = match shared_guard.as_ref() {
                    Some(existing) => clone_topology_result(existing),
                    None => {
                        let newly_built = self.build_gpu_skinning_topology_uncached();
                        *shared_guard = Some(newly_built.clone());
                        newly_built
                    }
                };
                *self.gpu_skinning_topology_cache() = Some(built.clone());
                return built;
            }
        }

        // 慢路径：独立重建（含头掩码或部分材质隐藏）
        let mut cache = self.gpu_skinning_topology_cache();
        if cache.is_none() {
            *cache = Some(self.build_gpu_skinning_topology_uncached());
        }
        clone_topology_result(
            cache
                .as_ref()
                .expect("gpu skinning topology should be cached after build"),
        )
    }

    fn build_gpu_skinning_topology_uncached(
        &self,
    ) -> Result<Arc<GpuSkinningTopology>, GpuSkinningError> {
        let morph_affected = self
            .morph_manager
            .material_morph_affected_flags(self.materials.len());
        let merge_keys: Vec<GpuMaterialMergeKey> = self
            .materials
            .iter()
            .enumerate()
            .map(|(idx, mat)| {
                let texture_path = usize::try_from(mat.texture_index)
                    .ok()
                    .and_then(|ti| self.texture_paths.get(ti))
                    .map_or("", String::as_str);
                let visible = self.is_material_visible(idx);
                let alpha = mat.diffuse.w.clamp(0.0, 1.0);
                let opaque = alpha >= 1.0 - f32::EPSILON && alpha > f32::EPSILON;
                let affected_by_morph = morph_affected.get(idx).copied().unwrap_or(false);
                GpuMaterialMergeKey {
                    texture_index: mat.texture_index,
                    double_sided: mat.is_double_sided(),
                    should_outline: material_should_outline(&mat.name, texture_path),
                    is_face: is_face_material_name(&mat.name),
                    packed_rgba: pack_material_rgba8(
                        mat.diffuse.x,
                        mat.diffuse.y,
                        mat.diffuse.z,
                        alpha,
                    ),
                    can_merge: visible && opaque && !affected_by_morph,
                }
            })
            .collect();
        GpuSkinningTopology::build_with_batching(
            &self.vertices,
            &self.indices,
            &self.weights,
            &self.submeshes,
            self.bone_manager.bone_count(),
            self.effective_head_mask(),
            Some(&merge_keys),
        )
        .map(Arc::new)
    }

    fn refresh_morph_revisions(&mut self) {
        let morph_count = self.morph_manager.morph_count();
        self.effective_morph_weights.resize(morph_count, 0.0);
        self.effective_morph_weights.fill(0.0);
        self.morph_manager
            .compute_effective_weights_into(&mut self.effective_morph_weights);

        const FNV_OFFSET: u64 = 0xcbf2_9ce4_8422_2325;
        const FNV_PRIME: u64 = 0x0000_0100_0000_01b3;
        let mut geometry_signature = FNV_OFFSET;
        let mut material_signature = FNV_OFFSET;
        for (index, weight) in self.effective_morph_weights.iter().copied().enumerate() {
            // 按 1/255 量化过滤浮点微抖动，避免接近零或亚步长噪声无谓推进 revision
            let quantized = if weight.is_finite() {
                (weight * 255.0).round() as i32
            } else {
                0
            };
            if quantized == 0 {
                continue;
            }
            let Some(morph) = self.morph_manager.get_morph(index) else {
                continue;
            };
            let q_bits = (quantized as u32) as u64;
            if is_geometry_morph(&morph.morph_type) {
                geometry_signature ^= index as u64;
                geometry_signature = geometry_signature.wrapping_mul(FNV_PRIME);
                geometry_signature ^= q_bits;
                geometry_signature = geometry_signature.wrapping_mul(FNV_PRIME);
            } else if morph.morph_type == MorphType::Material {
                material_signature ^= index as u64;
                material_signature = material_signature.wrapping_mul(FNV_PRIME);
                material_signature ^= q_bits;
                material_signature = material_signature.wrapping_mul(FNV_PRIME);
            }
        }
        if self.geometry_morph_signature != geometry_signature {
            self.geometry_morph_signature = geometry_signature;
            self.geometry_revision = self.geometry_revision.wrapping_add(1);
        }
        if self.material_morph_signature != material_signature {
            self.material_morph_signature = material_signature;
            self.material_revision = self.material_revision.wrapping_add(1);
        }
    }

    // ========== 批量子网格元数据（G3 优化）==========

    /// 批量获取所有子网格的渲染元数据，避免 Java 侧逐子网格 JNI 调用
    ///
    /// 输出布局（每子网格 20 字节）：
    /// - offset  0: i32 materialID
    /// - offset  4: i32 beginIndex
    /// - offset  8: i32 vertexCount
    /// - offset 12: f32 alpha（基础材质 alpha，Java 侧再叠加 morph）
    /// - offset 16: u8  isVisible (0/1)
    /// - offset 17: u8  bothFace  (0/1)
    /// - offset 18: u16 padding
    ///
    /// 返回写入的子网格数量
    pub fn batch_get_sub_mesh_data(&self, output: &mut [u8]) -> usize {
        const STRIDE: usize = 20;
        let count = self.submeshes.len();
        if output.len() < count * STRIDE {
            return 0;
        }

        for (i, submesh) in self.submeshes.iter().enumerate() {
            let mat_id = submesh.material_id;
            let begin = submesh.begin_index as i32;
            let vert_count = submesh.index_count as i32;
            let alpha = self
                .materials
                .get(submesh.material_id as usize)
                .map(|m| m.diffuse.w)
                .unwrap_or(1.0f32);
            let visible: u8 = if self.is_material_visible(submesh.material_id as usize) {
                1
            } else {
                0
            };
            let both_face: u8 = self
                .materials
                .get(submesh.material_id as usize)
                .map(|m| if m.is_double_sided() { 1u8 } else { 0u8 })
                .unwrap_or(0u8);

            unsafe {
                let p = output.as_mut_ptr().add(i * STRIDE);
                (p as *mut i32).write_unaligned(mat_id);
                (p.add(4) as *mut i32).write_unaligned(begin);
                (p.add(8) as *mut i32).write_unaligned(vert_count);
                (p.add(12) as *mut f32).write_unaligned(alpha);
                *p.add(16) = visible;
                *p.add(17) = both_face;
                // padding bytes 18-19 left as-is
            }
        }

        count
    }

    // ========== VPD 骨骼姿势覆盖 ==========

    /// 设置 VPD 骨骼姿势覆盖
    pub fn set_vpd_bone_override(&mut self, bone_index: usize, translation: Vec3, rotation: Quat) {
        self.vpd_bone_overrides
            .insert(bone_index, (translation, rotation));
    }

    /// 清除所有 VPD 骨骼姿势覆盖
    pub fn clear_vpd_bone_overrides(&mut self) {
        self.vpd_bone_overrides.clear();
    }

    /// 应用 VPD 骨骼姿势覆盖到 BoneManager
    fn apply_vpd_bone_overrides(&mut self) {
        for (&bone_index, &(translation, rotation)) in &self.vpd_bone_overrides {
            let t = self.bone_manager.convert_vmd_translation(translation);
            let r = self.bone_manager.convert_vmd_rotation(rotation);
            self.bone_manager.set_bone_translation(bone_index, t);
            self.bone_manager.set_bone_rotation(bone_index, r);
        }
    }

    // ========== 物理系统方法 ==========

    /// 两段式更新 Phase 1（主线程同步）：动画层求值、Morph、首次骨骼传播、手臂避让、VR IK 与过渡混合。
    /// 手部与臀部主骨骼立即可用；返回 `false` 表示冻结尸体已短路无需进入 Phase 2。
    pub fn tick_pre_physics(&mut self, elapsed: f32) -> bool {
        // 冻结尸体彻底短路：未唤醒时不跑动画层、表情、物理与蒙皮，沿用上一帧骨骼矩阵与顶点。
        if self.ragdoll_frozen {
            if let Some(ref mut ragdoll) = self.ragdoll {
                if ragdoll.is_shared_woken() {
                    self.ragdoll_frozen = false;
                    ragdoll.set_frozen(false);
                } else {
                    self.pending_post_physics_dt = None;
                    return false;
                }
            }
        }
        self.with_vrm_runtime_state(|model, runtime_state| {
            runtime_state.apply_inputs(model);
        });

        self.animation_layer_manager.update(elapsed);
        self.begin_animation();
        self.bone_manager.reset_all_ik_enabled();
        // While the ragdoll drives the body, IK is disabled so leg/hand IK
        // cannot overwrite the physical pose.
        if self.ragdoll.is_some() {
            self.bone_manager.set_all_ik_enabled(false);
        }

        if self.animation_morph_evaluation_enabled {
            self.animation_layer_manager
                .evaluate_normalized(&mut self.bone_manager, &mut self.morph_manager);
        } else {
            self.animation_layer_manager
                .evaluate_normalized_bones_only(&mut self.bone_manager, &self.morph_manager);
        }

        self.apply_vpd_bone_overrides();
        self.update_auto_blink(elapsed);

        if !self.vr_enabled {
            self.apply_head_rotation();
        }

        self.with_vrm_runtime_state(|model, runtime_state| {
            runtime_state.process_expressions(model);
        });

        if self.ragdoll.is_some() {
            let target_weight = if crate::physics::config::get_config().ragdoll_close_eyes_on_death {
                1.0
            } else {
                0.0
            };
            self.apply_death_eye_morph(target_weight);
        }

        self.update_morph_animation();

        // 死亡布娃娃步进 + 回写（放在骨骼全局更新之前：
        // 接管骨被 update_transforms 跳过，其从属骨由 pass 1 从新姿势传播）。
        if let Some(ragdoll) = self.ragdoll.as_mut() {
            if !self.ragdoll_frozen {
                ragdoll.step(&mut self.bone_manager, elapsed);
            }
        }

        self.update_node_animation(false);

        if !self.is_vrm && !self.vr_enabled && self.ragdoll.is_none() {
            let physics_cfg = crate::physics::config::get_config();
            if self.arm_avoidance.solve(
                &mut self.bone_manager,
                &self.rigid_bodies,
                physics_cfg.arm_avoidance_enabled,
                physics_cfg.arm_avoidance_distance,
                elapsed,
            ) {
                self.update_node_animation(false);
            }
        } else {
            self.arm_avoidance.reset_smoothing();
        }

        // 布娃娃接管骨骼时不做 VR IK：否则 IK 会去改手臂/头部骨骼，
        // 和布娃娃刚回写的姿势打架（表现为手臂被拽回、抖动）。
        if self.vr_enabled && self.ragdoll.is_none() {
            let strength = self.vr_ik_strength;
            if let Some(frame) = self.vr_tracking_frame {
                self.vr_debug_state = self.vr_ik_solver.solve_tracking_frame(
                    &mut self.bone_manager,
                    &frame,
                    strength,
                );
            } else {
                let tracking = self.vr_tracking_data;
                self.vr_ik_solver
                    .solve(&mut self.bone_manager, &tracking, strength);
                self.vr_debug_state = VrDebugState::default();
            }
        } else {
            self.vr_debug_state = VrDebugState::default();
        }

        self.with_vrm_runtime_state(|model, runtime_state| {
            runtime_state.process_post_ik(model, elapsed);
        });

        // 在物理模拟前混合局部骨骼姿态（此时刚体跟随骨骼也会平滑过渡，不会一帧瞬移拉扯裙摆，
        // 且动态物理骨骼的后续 Bullet 解算结果不会被覆盖）。布娃娃激活时跳过过渡混合。
        if self.ragdoll.is_none() {
            self.apply_transition_blend(elapsed);
        }

        self.pending_post_physics_dt = Some(elapsed);
        true
    }

    /// 两段式更新 Phase 2（支持按模型 rayon 并行）：懒初始化 Bullet3、步进独立物理世界、收尾蒙皮。
    /// 若本帧未经过 Phase 1 且未传入 `elapsed_override`，则安全空转（幂等复位）。
    pub fn tick_post_physics(&mut self, elapsed_override: Option<f32>, allow_inner_parallel: bool) {
        if self.ragdoll_frozen {
            self.pending_post_physics_dt = None;
            return;
        }
        let Some(elapsed) = self.pending_post_physics_dt.take().or(elapsed_override) else {
            return;
        };

        // 延迟初始化 Bullet3 物理世界：只在真正需要物理步进且全局开关开启时构建。
        if !self.is_vrm
            && self.physics_enabled
            && self.physics.is_none()
            && !self.rigid_bodies.is_empty()
            && !self.physics_init_failed
            && crate::physics::config::get_config().enabled
        {
            if !self.init_physics() {
                self.physics_init_failed = true;
            }
        }

        let physics_enabled = !self.is_vrm && self.physics_enabled && self.physics.is_some();
        if physics_enabled {
            self.update_physics(elapsed);
            self.update_node_animation(true);
            self.end_physics_update();
        }

        self.end_animation();

        self.with_vrm_runtime_state(|model, runtime_state| {
            runtime_state.refresh_output(model);
        });

        self.update_with_parallel(allow_inner_parallel);
    }

    /// 单步完整更新（内部直接复用 Phase 1 + Phase 2）。
    fn tick_animation_internal(&mut self, elapsed: f32) {
        if self.tick_pre_physics(elapsed) {
            self.tick_post_physics(Some(elapsed), true);
        }
    }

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
            bone_manager_template: self.bone_manager.clone_with_new_id(),
            morph_manager_template: self.morph_manager.clone_with_new_id(),
            initial_positions: Arc::new(self.update_positions.clone()),
            initial_normals: Arc::new(self.update_normals.clone()),
            initial_uvs: Arc::new(self.update_uvs.clone()),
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

impl Drop for MmdModel {
    fn drop(&mut self) {
        for path in &self.temp_texture_files {
            if let Err(err) = std::fs::remove_file(path) {
                if err.kind() != std::io::ErrorKind::NotFound {
                    log::debug!("清理 VRM 临时纹理 {:?} 失败: {}", path, err);
                }
            }
        }
    }
}

impl Default for MmdModel {
    fn default() -> Self {
        Self::new()
    }
}

/// 克隆缓存里的拓扑结果（Arc 克隆只是引用计数 +1，错误则原样复制）
fn clone_topology_result(
    cached: &Result<Arc<GpuSkinningTopology>, GpuSkinningError>,
) -> Result<Arc<GpuSkinningTopology>, GpuSkinningError> {
    match cached {
        Ok(topology) => Ok(Arc::clone(topology)),
        Err(error) => Err(error.clone()),
    }
}

fn is_geometry_morph(kind: &MorphType) -> bool {
    matches!(
        kind,
        MorphType::Vertex
            | MorphType::Uv
            | MorphType::AdditionalUv1
            | MorphType::AdditionalUv2
            | MorphType::AdditionalUv3
            | MorphType::AdditionalUv4
    )
}

type SkinningWorkItem<'a> = (
    (
        (((&'a mut Vec3, &'a mut Vec3), &'a mut [f32]), &'a mut [f32]),
        &'a RuntimeVertex,
    ),
    &'a VertexWeight,
);

fn write_uv((destination, uv): (&mut [f32], &Vec2)) {
    destination[0] = uv.x;
    destination[1] = uv.y;
}

fn write_skinned_vertex(
    (((((position, normal), position_raw), normal_raw), vertex), weight): SkinningWorkItem<'_>,
    bone_matrices: &[Mat4],
) {
    let (skinned_position, skinned_normal) =
        compute_vertex_skinning(*position, vertex.normal, weight, bone_matrices);
    *position = skinned_position;
    *normal = skinned_normal;
    position_raw.copy_from_slice(&skinned_position.to_array());
    normal_raw.copy_from_slice(&skinned_normal.to_array());
}

/// 计算单个顶点的蒙皮
fn compute_vertex_skinning(
    position: Vec3,
    normal: Vec3,
    weight: &VertexWeight,
    matrices: &[Mat4],
) -> (Vec3, Vec3) {
    match weight {
        VertexWeight::Bdef1 { bone } => {
            let m = matrices.get(*bone as usize).unwrap_or(&Mat4::IDENTITY);
            let pos = m.transform_point3(position);
            let norm = m.transform_vector3(normal).normalize_or_zero();
            (pos, norm)
        }
        VertexWeight::Bdef2 { bones, weight } => {
            let w0 = *weight;
            let w1 = 1.0 - w0;
            if w1.abs() <= 1e-6 {
                let m0 = matrices.get(bones[0] as usize).unwrap_or(&Mat4::IDENTITY);
                return (m0.transform_point3(position), m0.transform_vector3(normal).normalize_or_zero());
            }
            if w0.abs() <= 1e-6 {
                let m1 = matrices.get(bones[1] as usize).unwrap_or(&Mat4::IDENTITY);
                return (m1.transform_point3(position), m1.transform_vector3(normal).normalize_or_zero());
            }
            let m0 = matrices.get(bones[0] as usize).unwrap_or(&Mat4::IDENTITY);
            let m1 = matrices.get(bones[1] as usize).unwrap_or(&Mat4::IDENTITY);
            let pos = m0.transform_point3(position) * w0 + m1.transform_point3(position) * w1;
            let norm = (m0.transform_vector3(normal) * w0 + m1.transform_vector3(normal) * w1)
                .normalize_or_zero();
            (pos, norm)
        }
        VertexWeight::Bdef4 { bones, weights } => {
            let mut pos = Vec3::ZERO;
            let mut norm = Vec3::ZERO;

            for i in 0..4 {
                let w = weights[i];
                if w == 0.0 {
                    continue;
                }
                let m = matrices.get(bones[i] as usize).unwrap_or(&Mat4::IDENTITY);
                pos += m.transform_point3(position) * w;
                norm += m.transform_vector3(normal) * w;
            }

            (pos, norm.normalize_or_zero())
        }
        VertexWeight::Sdef {
            bones,
            weight,
            c: _,
            r0: _,
            r1: _,
        } => {
            // SDEF 球面变形 - 简化实现：退化为 BDEF2（带单权重快路径）
            let w0 = *weight;
            let w1 = 1.0 - w0;
            if w1.abs() <= 1e-6 {
                let m0 = matrices.get(bones[0] as usize).unwrap_or(&Mat4::IDENTITY);
                return (m0.transform_point3(position), m0.transform_vector3(normal).normalize_or_zero());
            }
            if w0.abs() <= 1e-6 {
                let m1 = matrices.get(bones[1] as usize).unwrap_or(&Mat4::IDENTITY);
                return (m1.transform_point3(position), m1.transform_vector3(normal).normalize_or_zero());
            }
            let m0 = matrices.get(bones[0] as usize).unwrap_or(&Mat4::IDENTITY);
            let m1 = matrices.get(bones[1] as usize).unwrap_or(&Mat4::IDENTITY);
            let pos = m0.transform_point3(position) * w0 + m1.transform_point3(position) * w1;
            let norm = (m0.transform_vector3(normal) * w0 + m1.transform_vector3(normal) * w1)
                .normalize_or_zero();
            (pos, norm)
        }
        VertexWeight::Qdef { bones, weights } => {
            // QDEF 与 BDEF4 相同处理
            let mut pos = Vec3::ZERO;
            let mut norm = Vec3::ZERO;

            for i in 0..4 {
                let w = weights[i];
                if w == 0.0 {
                    continue;
                }
                let m = matrices.get(bones[i] as usize).unwrap_or(&Mat4::IDENTITY);
                pos += m.transform_point3(position) * w;
                norm += m.transform_vector3(normal) * w;
            }

            (pos, norm.normalize_or_zero())
        }
    }
}
