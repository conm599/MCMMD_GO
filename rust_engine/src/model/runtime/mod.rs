//! 负责单个 MMD 模型的动画、Morph、物理与 CPU 蒙皮状态。

mod animation;
mod asset;
mod first_person;
mod morph_blink;
mod physics_ragdoll;
mod skinning_topology;
#[cfg(test)]
mod tests;
mod vr;

pub use asset::PmxAsset;
pub(crate) use first_person::CpuHeadFilter;
pub use vr::ModelVrDebugSnapshot;

use crate::animation::AnimationLayerManager;
use crate::morph::{MorphManager, MorphType};
use crate::physics::MMDPhysics;
use crate::skeleton::BoneManager;
use crate::vr::{VrDebugState, VrIkSolver, VrTrackingFrame};
use crate::vrm_runtime::{VrmModelRuntimeState, VrmRuntimeInput, VrmRuntimeOutput};
use glam::{Mat4, Quat, Vec2, Vec3, Vec4};
use rayon::prelude::*;
use skinning_topology::{compute_vertex_skinning, is_geometry_morph, write_skinned_vertex, write_uv};
use std::collections::HashMap;
use std::sync::{Arc, Mutex};

use super::VrmExtensions;
use super::{GpuSkinningError, GpuSkinningTopology, MmdMaterial, RuntimeVertex, SubMesh, VertexWeight};

const PARALLEL_SKINNING_VERTEX_THRESHOLD: usize = 4_096;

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
    /// Super Resolution `iris_velocity_ext`（68B+ 顶点格式）懒初始化逐顶点速度状态
    pub(crate) iris_velocity_state: Mutex<Option<crate::jni_bridge::render_data::IrisVelocityState>>,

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

    // 联机远端骨骼局部姿态覆盖（骨骼索引, 平移, 旋转, 是否覆盖平移）—— 应用于物理步进前，保持本地头发/裙摆物理
    remote_bone_overrides: Vec<(usize, Vec3, Quat, bool)>,

    // 联机远端 16 段布娃娃权威姿态覆盖（模型局部右手骨骼矩阵），跳过本地 Bullet 模拟
    remote_ragdoll_poses: Vec<(usize, Mat4)>,
    remote_ragdoll_bone_set: std::collections::HashSet<usize>,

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
            iris_velocity_state: Mutex::new(None),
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
            remote_bone_overrides: Vec::new(),
            remote_ragdoll_poses: Vec::new(),
            remote_ragdoll_bone_set: std::collections::HashSet::new(),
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

    /// 设置联机远端骨骼局部姿态覆盖（应用在物理前，允许本地头发/裙摆继续物理飘动）。
    pub fn set_remote_bone_overrides(&mut self, overrides: Vec<(usize, Vec3, Quat, bool)>) {
        self.remote_bone_overrides = overrides;
    }

    /// 清除联机远端骨骼局部姿态覆盖（切回本地动画）。
    pub fn clear_remote_bone_overrides(&mut self) {
        self.remote_bone_overrides.clear();
    }

    fn apply_remote_bone_overrides(&mut self) {
        if self.remote_bone_overrides.is_empty() || self.ragdoll.is_some() {
            return;
        }
        for &(bone_index, trans, rot, has_trans) in &self.remote_bone_overrides {
            if bone_index >= self.bone_manager.bone_count() {
                continue;
            }
            if has_trans && trans.is_finite() {
                self.bone_manager.set_bone_translation(bone_index, trans);
            }
            if rot.is_finite() {
                self.bone_manager.set_bone_rotation(bone_index, rot.normalize());
            }
        }
    }

    /// 设置联机远端 16 段布娃娃权威姿态覆盖（不创建本地 Bullet 世界）。
    pub fn set_remote_ragdoll_poses(&mut self, poses: Vec<(usize, Mat4)>) {
        self.remote_ragdoll_bone_set.clear();
        for &(bone_idx, _) in &poses {
            self.remote_ragdoll_bone_set.insert(bone_idx);
        }
        self.remote_ragdoll_poses = poses;
        if !self.remote_ragdoll_bone_set.is_empty() {
            self.bone_manager
                .set_ragdoll_bone_indices(&self.remote_ragdoll_bone_set);
            self.bone_manager.set_all_ik_enabled(false);
            if let Some(ref mut physics) = self.physics {
                physics.set_ragdoll_active(true);
            }
        }
    }

    /// 清除联机远端布娃娃权威姿态覆盖。
    pub fn clear_remote_ragdoll_poses(&mut self) {
        if !self.remote_ragdoll_poses.is_empty() {
            self.remote_ragdoll_poses.clear();
            self.remote_ragdoll_bone_set.clear();
            if self.ragdoll.is_none() {
                self.bone_manager.clear_ragdoll_bone_indices();
                self.bone_manager.reset_all_ik_enabled();
                if let Some(ref mut physics) = self.physics {
                    physics.set_ragdoll_active(false);
                }
            }
        }
    }

    /// 导出本机 16 段布娃娃局部右手姿态，供多人联机同步。
    pub fn snapshot_ragdoll_body_poses(
        &self,
    ) -> Option<(u32, [(f32, f32, f32, f32, f32, f32, f32); crate::ragdoll::spec::BODY_COUNT])> {
        self.ragdoll.as_ref().map(|r| r.snapshot_body_poses())
    }

    /// 返回当前模型的 morph 有效权重快照。
    pub fn get_effective_morph_weights(&self) -> &[f32] {
        &self.effective_morph_weights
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
            } else {
                self.ragdoll_frozen = false;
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
        self.apply_remote_bone_overrides();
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
        } else if !self.remote_ragdoll_poses.is_empty() {
            for &(bone_index, mat) in &self.remote_ragdoll_poses {
                if mat.is_finite() {
                    self.bone_manager.set_global_transform_physics(bone_index, mat);
                }
            }
            self.bone_manager
                .update_non_physics_children(&self.remote_ragdoll_bone_set);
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
