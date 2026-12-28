//! MMD 物理世界管理器
//!
//! 移植自 babylon-mmd，使用 Bullet3 引擎。
//! 实现 commitBodyStates / syncBodies / stepSimulation / syncBones 全套流程。

mod leg_collision;
mod proxy_colliders;
mod stabilize;
#[cfg(test)]
mod tests;

use std::collections::HashSet;

use glam::{Mat3, Mat4, Vec3};

use mmd::pmx::joint::Joint as PmxJoint;
use mmd::pmx::rigid_body::RigidBody as PmxRigidBody;

use super::bullet_ffi::{self, BulletWorld};
use super::config::{get_config, PhysicsConfig};
use super::mmd_joint::MmdJointData;
use super::mmd_rigid_body::{MmdRigidBodyData, PhysicsMode};

use proxy_colliders::{compute_proxy_transform, ProxyCollider};
use stabilize::{
    clamp_dynamic_bone_stretch, compute_substeps_with_hysteresis,
    interpolate_bone_transforms_subset, is_micro_delta, max_dynamic_bone_stretch,
    normalize_kin_delta_sq_to_60hz,
};

const BW_TAG_DYNAMIC: i32 = 0x01;
const BW_TAG_CLOTH: i32 = 0x02;
const BW_TAG_HEAD_ACC: i32 = 0x04;
const BW_TAG_PROXY_HEAD: i32 = 0x10;
const BW_TAG_PROXY_LEG: i32 = 0x20;
const BW_TAG_PROXY_TORSO: i32 = 0x40;

#[derive(Debug, Clone)]
struct DynamicBodyMeta {
    rb_idx: usize,
    radius: f32,
    half_len: f32,
    half_width: f32,
    bullet_half_extent: f32,
    is_cloth: bool,
    is_head_accessory: bool,
    rest_outward_pelvis: Vec3,
    rest_leg_min_dist: f32,
}

/// MMD 物理世界管理器（Bullet3 引擎）
///
/// 移植自 babylon-mmd，管理 Bullet3 世界、刚体、关节。
/// 物理在模型局部空间运行（Minecraft 仅绕 Y 轴旋转，重力方向不变）。
/// 流程：build_physics → init_proxy_colliders → 每帧 step_physics_with_bones → get_dynamic_bone_transforms
pub struct MMDPhysics {
    /// MMD 关节数据列表（Drop 顺序：约束先于刚体先于代理先于世界）
    joints: Vec<MmdJointData>,
    /// MMD 刚体数据列表
    pub rigid_bodies: Vec<MmdRigidBodyData>,
    /// 原生 Bullet 代理防穿模胶囊（躯干/头/大腿/小腿/脚掌）
    proxy_colliders: Vec<ProxyCollider>,
    /// Bullet3 物理世界
    world: BulletWorld,
    /// 物理 FPS
    fps: f32,
    /// 最大子步数
    max_substep_count: i32,

    // --- 预分配缓冲区（避免每帧堆分配） ---
    /// 动态刚体关联的骨骼索引集合（构建时计算一次）
    dynamic_bone_indices: HashSet<usize>,
    /// 动态骨骼变换结果缓冲区（复用内存）
    dynamic_bone_buf: Vec<(usize, Mat4)>,
    /// 子步插值用上一帧骨骼缓存与工作缓存（零每帧堆分配）
    prev_bone_transforms: Vec<Mat4>,
    interp_bone_transforms: Vec<Mat4>,
    /// 仅包含运动学刚体与代理碰撞体真正读取的骨骼下标，避免每子步插值全身数百根骨骼
    interp_bone_indices: Vec<usize>,
    leg_work_bone_transforms: Vec<Mat4>,

    /// 上一帧模型世界位置（用于计算移动速度实现惯性）
    prev_model_position: Option<Vec3>,

    // --- 静止防抖与休眠追踪（零每帧堆分配） ---
    prev_kinematic_positions: Vec<(usize, Vec3)>,
    prev_dynamic_transforms: Vec<Option<Mat4>>,
    last_world_speed_sq: f32,
    last_max_kin_delta_sq: f32,
    last_step_dt: f32,
    last_max_dyn_lin_sq: f32,
    last_max_dyn_ang_sq: f32,
    last_collision_pushed: bool,
    idle_settled_seconds: f32,
    re_settle_grace_seconds: f32,

    // --- 全局身体与裙腿防穿模缓存（零每帧堆分配） ---
    body_collision_initialized: bool,
    pelvis_bone_idx: Option<usize>,
    pelvis_rest_rot_inv: Mat3,
    torso_bone_indices: [Option<usize>; 5], // [pelvis, spine, chest, neck, head]
    leg_chains: [Option<(usize, usize, Option<usize>, Option<usize>, Mat3)>; 2],
    dynamic_body_meta: Vec<DynamicBodyMeta>,
    dynamic_rb_order: Vec<usize>,
    cloth_body_mask: Vec<bool>,
    has_cloth_bodies: bool,
    last_soft_solver_enabled: bool,
    last_gravity_y: f32,
    last_effective_fps: f32,
    last_spring_baseline_offset: f32,
    last_kinematic_filter: bool,
    last_global_collision_enabled: bool,
    last_cloth_leg_collision_enabled: bool,
    joints_enabled: bool,
    /// Java 侧实时传入的骑乘状态（entity.isPassenger()）
    riding_mode: bool,
    /// 当前是否已将 BW_TAG_PROXY_LEG 代理胶囊挂入 Bullet 世界（仅骑乘且双腿坐平时为 true）
    riding_proxy_active: bool,
    /// 当前是否处于死亡布娃娃倒地状态（跳过基于站立 -Y 假设的腿部硬投影与骑乘代理）
    ragdoll_active: bool,
}

impl MMDPhysics {
    /// 创建新的物理世界（C++ OOM 时返回 None）
    pub fn new() -> Option<Self> {
        let config = get_config();
        let safe_fps = if config.physics_fps.is_finite() && config.physics_fps > 1.0 {
            config.physics_fps
        } else {
            60.0
        };
        let safe_gravity = if config.gravity_y.is_finite() {
            config.gravity_y
        } else {
            -98.0
        };
        let world = BulletWorld::new(0.0, safe_gravity, 0.0)?;
        world.set_collision_flags(
            config.kinematic_filter,
            config.global_collision_enabled,
            config.cloth_leg_collision_enabled,
        );
        Self::apply_solver_mode(&world, config.soft_solver_enabled, safe_fps);

        if config.debug_log {
            log::info!(
                "[Bullet3] 物理世界创建: FPS={}, 重力Y={}",
                safe_fps,
                safe_gravity
            );
        }

        Some(Self {
            joints: Vec::new(),
            rigid_bodies: Vec::new(),
            proxy_colliders: Vec::new(),
            world,
            fps: safe_fps,
            max_substep_count: config.max_substep_count.max(1),
            dynamic_bone_indices: HashSet::new(),
            dynamic_bone_buf: Vec::new(),
            prev_bone_transforms: Vec::new(),
            interp_bone_transforms: Vec::new(),
            interp_bone_indices: Vec::new(),
            leg_work_bone_transforms: Vec::new(),
            prev_model_position: None,
            prev_kinematic_positions: Vec::new(),
            prev_dynamic_transforms: Vec::new(),
            last_world_speed_sq: 0.0,
            last_max_kin_delta_sq: 0.0,
            last_step_dt: 1.0 / 60.0,
            last_max_dyn_lin_sq: 0.0,
            last_max_dyn_ang_sq: 0.0,
            last_collision_pushed: false,
            idle_settled_seconds: 0.0,
            re_settle_grace_seconds: 0.0,
            body_collision_initialized: false,
            pelvis_bone_idx: None,
            pelvis_rest_rot_inv: Mat3::IDENTITY,
            torso_bone_indices: [None; 5],
            leg_chains: [None, None],
            dynamic_body_meta: Vec::new(),
            dynamic_rb_order: Vec::new(),
            cloth_body_mask: Vec::new(),
            has_cloth_bodies: false,
            last_soft_solver_enabled: config.soft_solver_enabled,
            last_gravity_y: safe_gravity,
            last_effective_fps: safe_fps,
            last_spring_baseline_offset: config.spring_baseline_offset,
            last_kinematic_filter: config.kinematic_filter,
            last_global_collision_enabled: config.global_collision_enabled,
            last_cloth_leg_collision_enabled: config.cloth_leg_collision_enabled,
            joints_enabled: config.joints_enabled,
            riding_mode: false,
            riding_proxy_active: false,
            ragdoll_active: false,
        })
    }

    /// 构建物理系统（移植自 babylon-mmd buildPhysics）
    ///
    /// 一次性创建所有刚体和关节，并添加到 Bullet3 世界。
    /// 先将对象存入 Vec（所有权转移），再添加到世界，保证 panic 安全。
    pub fn build_physics(
        &mut self,
        pmx_rigid_bodies: &[PmxRigidBody],
        pmx_joints: &[PmxJoint],
        bone_transforms: &[Mat4],
    ) {
        let config = get_config();

        // 预分配容量
        self.rigid_bodies.reserve(pmx_rigid_bodies.len());

        // 第一步：创建所有刚体并存入 Vec（还未加入世界）
        for pmx_rb in pmx_rigid_bodies {
            let bone_transform =
                if pmx_rb.bone_index >= 0 && (pmx_rb.bone_index as usize) < bone_transforms.len() {
                    Some(bone_transforms[pmx_rb.bone_index as usize])
                } else {
                    None
                };

            let mut rb_data = MmdRigidBodyData::from_pmx(pmx_rb, bone_transform);
            let shape = MmdRigidBodyData::create_shape(pmx_rb);
            let body = shape
                .as_ref()
                .and_then(|s| rb_data.create_rigid_body(pmx_rb, s));

            if shape.is_none() || body.is_none() {
                log::warn!("[Bullet3] 刚体 '{}' 创建失败，跳过", rb_data.name);
            }

            // 先转移所有权到 rb_data，再 push 到 Vec
            rb_data.bullet_body = body;
            rb_data.bullet_shape = shape;
            self.rigid_bodies.push(rb_data);
        }

        // 第二步：统一将已存储的刚体添加到世界
        // 此时所有权已在 self.rigid_bodies 中，panic 时 Drop 链会正确清理
        for rb_data in &self.rigid_bodies {
            if let Some(ref body) = rb_data.bullet_body {
                let group = 1i32 << (rb_data.group.min(15) as i32);
                let mask = rb_data.group_mask as i32;
                self.world.add_rigid_body(body, group, mask);
            }
        }

        // 第三步：创建关节并存入 Vec
        if config.joints_enabled {
            self.joints.reserve(pmx_joints.len());

            for pmx_joint in pmx_joints {
                let rb_a_idx = pmx_joint.rigid_body_a_index as usize;
                let rb_b_idx = pmx_joint.rigid_body_b_index as usize;

                if rb_a_idx >= self.rigid_bodies.len()
                    || rb_b_idx >= self.rigid_bodies.len()
                    || rb_a_idx == rb_b_idx
                {
                    continue;
                }

                let (rb_a_body, rb_b_body, rb_a_init, rb_b_init) = {
                    let rb_a = &self.rigid_bodies[rb_a_idx];
                    let rb_b = &self.rigid_bodies[rb_b_idx];
                    match (&rb_a.bullet_body, &rb_b.bullet_body) {
                        (Some(a), Some(b)) => {
                            (a, b, rb_a.initial_transform, rb_b.initial_transform)
                        }
                        _ => continue,
                    }
                };

                let joint_data = MmdJointData::from_pmx(
                    pmx_joint,
                    rb_a_body,
                    rb_b_body,
                    rb_a_init,
                    rb_b_init,
                    config.soft_solver_enabled,
                );

                // 先存入 Vec，再添加到世界
                self.joints.push(joint_data);
            }

            // 统一添加约束到世界
            for joint_data in &self.joints {
                if let Some(ref constraint) = joint_data.constraint {
                    self.world.add_constraint(constraint, true);
                }
            }
        }

        // 第四步：预计算动态骨骼索引集合（一次性，避免每帧重算）
        self.dynamic_bone_indices = self
            .rigid_bodies
            .iter()
            .filter(|rb| rb.physics_mode != PhysicsMode::FollowBone && rb.bone_index >= 0)
            .map(|rb| rb.bone_index as usize)
            .collect();

        // 预分配动态骨骼缓冲区
        self.dynamic_bone_buf
            .reserve(self.dynamic_bone_indices.len());

        self.world.set_collision_flags(
            config.kinematic_filter,
            config.global_collision_enabled,
            config.cloth_leg_collision_enabled,
        );
        self.last_kinematic_filter = config.kinematic_filter;
        self.last_global_collision_enabled = config.global_collision_enabled;
        self.last_cloth_leg_collision_enabled = config.cloth_leg_collision_enabled;
        self.joints_enabled = config.joints_enabled;
        let iters = Self::apply_solver_mode(&self.world, config.soft_solver_enabled, self.fps);
        for joint in &self.joints {
            joint.apply_step_damping(
                config.soft_solver_enabled,
                self.fps,
                iters,
                config.spring_baseline_offset,
            );
        }
        self.last_effective_fps = self.fps;
        self.last_soft_solver_enabled = config.soft_solver_enabled;
        self.last_spring_baseline_offset = config.spring_baseline_offset;

        // 先记录动态刚体元数据并预分配防抖/运动学缓存，稍后在 init_proxy_colliders 补全标签与代理碰撞体
        self.dynamic_body_meta.clear();
        self.dynamic_rb_order.clear();
        self.cloth_body_mask.clear();
        self.has_cloth_bodies = false;
        self.interp_bone_indices.clear();
        self.prev_dynamic_transforms.resize(self.rigid_bodies.len(), None);
        self.prev_kinematic_positions.clear();
        for (idx, rb_data) in self.rigid_bodies.iter().enumerate() {
            if rb_data.physics_mode == PhysicsMode::FollowBone {
                self.prev_kinematic_positions
                    .push((idx, rb_data.initial_transform.w_axis.truncate()));
                continue;
            }
            if let Some(pmx_rb) = pmx_rigid_bodies.get(idx) {
                let radius = pmx_rb.size[0].max(pmx_rb.size[2]).clamp(0.16, 0.85);
                let half_len = pmx_rb.size[1].max(pmx_rb.size[0]).clamp(0.16, 1.60);
                let half_width = pmx_rb.size[0].clamp(0.10, 0.85);
                let bullet_half_extent = match pmx_rb.shape {
                    mmd::pmx::rigid_body::RigidBodyShape::Sphere => pmx_rb.size[0].max(0.05),
                    mmd::pmx::rigid_body::RigidBodyShape::Capsule => pmx_rb.size[0].max(0.05),
                    mmd::pmx::rigid_body::RigidBodyShape::Box => {
                        pmx_rb.size[0].min(pmx_rb.size[2]).max(0.05)
                    }
                };
                if let Some(ref body) = rb_data.bullet_body {
                    body.set_user_index(BW_TAG_DYNAMIC);
                }
                self.dynamic_body_meta.push(DynamicBodyMeta {
                    rb_idx: idx,
                    radius,
                    half_len,
                    half_width,
                    bullet_half_extent,
                    is_cloth: false,
                    is_head_accessory: false,
                    rest_outward_pelvis: Vec3::ZERO,
                    rest_leg_min_dist: f32::MAX,
                });
                self.dynamic_rb_order.push(idx);
            }
        }

        let (kinematic_count, dynamic_count, dynamic_bone_count) =
            self.rigid_bodies
                .iter()
                .fold((0, 0, 0), |(k, d, db), rb| match rb.physics_mode {
                    PhysicsMode::FollowBone => (k + 1, d, db),
                    PhysicsMode::Physics => (k, d + 1, db),
                    PhysicsMode::PhysicsWithBone => (k, d, db + 1),
                });

        log::info!(
            "Bullet3 物理构建完成: {} 刚体 ({}跟骨 + {}物理 + {}物理跟骨), {} 关节",
            self.rigid_bodies.len(),
            kinematic_count,
            dynamic_count,
            dynamic_bone_count,
            self.joints.len()
        );
    }

    /// 同步运动学刚体位置（babylon-mmd syncBodies）
    ///
    /// 在每帧物理步进前调用。将 FollowBone 模式的刚体位置
    /// 同步为骨骼变换推导的物理空间（左手）变换。
    pub fn sync_bodies(&self, bone_transforms: &[Mat4]) {
        for rb_data in &self.rigid_bodies {
            if rb_data.physics_mode != PhysicsMode::FollowBone {
                continue;
            }
            let bone_idx = rb_data.bone_index;
            if bone_idx < 0 || (bone_idx as usize) >= bone_transforms.len() {
                continue;
            }
            if let Some(ref body) = rb_data.bullet_body {
                // 骨骼(右手) → inv_z → 左手，再计算刚体位置
                let bone_left = super::inv_z(bone_transforms[bone_idx as usize]);
                let body_matrix = rb_data.compute_body_matrix(bone_left);
                body.set_transform(body_matrix);
            }
        }
    }

    /// 同步运动学刚体并传递模型移动速度（实现惯性）
    ///
    /// 原理：物理在模型局部空间运行，角色世界移动对物理不可见。
    /// 第一步：同步 FollowBone 刚体到骨骼位置。
    /// 第二步：计算模型世界速度，转换到物理空间后取反，
    ///        对动态刚体施加 F = m * (-v_local) / dt，
    ///        产生与移动方向相反的惯性力（头发/裙子自然后拽）。
    pub fn sync_bodies_with_model_velocity(
        &mut self,
        bone_transforms: &[Mat4],
        delta_time: f32,
        model_transform: Mat4,
        config: &PhysicsConfig,
    ) {
        let dt = if delta_time.is_finite() {
            delta_time.clamp(0.001, 0.1)
        } else {
            0.016
        };
        let curr_pos = model_transform.w_axis.truncate();
        if !curr_pos.is_finite() {
            self.last_world_speed_sq = 0.0;
            self.last_max_kin_delta_sq = self.sync_bodies_tracking_delta(bone_transforms);
            return;
        }

        // 计算模型世界速度
        let model_velocity = if let Some(prev_pos) = self.prev_model_position {
            (curr_pos - prev_pos) / dt
        } else {
            Vec3::ZERO
        };
        self.prev_model_position = Some(curr_pos);
        self.last_world_speed_sq = model_velocity.length_squared();

        // 第一步：同步运动学刚体位置并按 60Hz 等效步长追踪运动学位移幅度
        let raw_kin_delta_sq = self.sync_bodies_tracking_delta(bone_transforms);
        self.last_step_dt = dt;
        self.last_max_kin_delta_sq = normalize_kin_delta_sq_to_60hz(raw_kin_delta_sq, dt);

        if !config.idle_stabilize_enabled
            || self.last_world_speed_sq >= 0.002
            || self.last_max_kin_delta_sq >= 0.000025
        {
            self.idle_settled_seconds = 0.0;
        }

        // 第二步：给动态刚体施加惯性力
        self.apply_inertia_forces(model_velocity, dt, model_transform, config);
    }

    fn apply_inertia_forces(
        &self,
        model_velocity: Vec3,
        dt: f32,
        model_transform: Mat4,
        config: &PhysicsConfig,
    ) {
        if config.inertia_strength > 0.0 && model_velocity.length_squared() > 1e-8 {
            // 钳制世界速度（20 blocks/s 覆盖疾跑+速度药水，超出视为传送）
            let speed_sq = model_velocity.length_squared();
            let max_speed = 20.0_f32;
            let world_vel = if speed_sq > max_speed * max_speed {
                model_velocity * (max_speed / speed_sq.sqrt())
            } else {
                model_velocity
            };

            // 世界速度 → 模型局部空间（R^T * v_world）
            let rot_inv = Mat3::from_mat4(model_transform).transpose();
            let local_vel = rot_inv * world_vel;

            // 模型局部空间惯性（Z-flip 坐标系中 Z 方向需取反）
            let inertia_vel = Vec3::new(
                -local_vel.x * config.inertia_strength,
                -local_vel.y * config.inertia_strength,
                local_vel.z * config.inertia_strength,
            );

            // 最大加速度 = max_linear_velocity * physics_fps
            let max_accel = config.max_linear_velocity * self.fps;

            for (rb_idx, rb_data) in self.rigid_bodies.iter().enumerate() {
                if rb_data.physics_mode == PhysicsMode::FollowBone {
                    continue;
                }
                if let Some(ref body) = rb_data.bullet_body {
                    let mass = rb_data.mass;
                    if mass > 0.0 {
                        let effective_vel = if self.cloth_body_mask.get(rb_idx).copied().unwrap_or(false) {
                            let h_scale = if config.cloth_leg_collision_enabled {
                                0.25
                            } else if config.global_collision_enabled {
                                0.72
                            } else {
                                1.0
                            };
                            let up_scale = if config.global_collision_enabled {
                                0.60
                            } else {
                                1.0
                            };
                            let vy = if inertia_vel.y > 0.0 {
                                inertia_vel.y * up_scale
                            } else {
                                inertia_vel.y
                            };
                            Vec3::new(inertia_vel.x * h_scale, vy, inertia_vel.z * h_scale)
                        } else {
                            inertia_vel
                        };
                        let mut force = effective_vel * mass / dt;
                        let max_force = max_accel * mass;
                        let force_sq = force.length_squared();
                        if !force.is_finite() || !force_sq.is_finite() {
                            continue;
                        }
                        if force_sq > max_force * max_force {
                            force *= max_force / force_sq.sqrt();
                        }
                        body.apply_central_force(force.x, force.y, force.z);
                    }
                }
            }
        }
    }

    fn sync_kinematic_only(&self, bone_transforms: &[Mat4]) {
        for rb_data in &self.rigid_bodies {
            if rb_data.physics_mode != PhysicsMode::FollowBone {
                continue;
            }
            let bone_idx = rb_data.bone_index;
            if bone_idx < 0 || (bone_idx as usize) >= bone_transforms.len() {
                continue;
            }
            if let Some(ref body) = rb_data.bullet_body {
                let bone_left = super::inv_z(bone_transforms[bone_idx as usize]);
                let body_matrix = rb_data.compute_body_matrix(bone_left);
                body.set_transform(body_matrix);
            }
        }
    }

    pub fn set_riding_mode(&mut self, riding: bool) {
        self.riding_mode = riding;
    }

    pub fn set_ragdoll_active(&mut self, active: bool) {
        self.ragdoll_active = active;
    }

    fn sync_bodies_tracking_delta(&mut self, bone_transforms: &[Mat4]) -> f32 {
        let mut max_delta_sq = 0.0_f32;
        for (rb_idx, prev_pos) in &mut self.prev_kinematic_positions {
            let Some(rb_data) = self.rigid_bodies.get(*rb_idx) else {
                continue;
            };
            let bone_idx = rb_data.bone_index;
            if bone_idx < 0 || (bone_idx as usize) >= bone_transforms.len() {
                continue;
            }
            if let Some(ref body) = rb_data.bullet_body {
                let bone_left = super::inv_z(bone_transforms[bone_idx as usize]);
                let body_matrix = rb_data.compute_body_matrix(bone_left);
                let new_pos = body_matrix.w_axis.truncate();
                if new_pos.is_finite() {
                    let d_sq = (new_pos - *prev_pos).length_squared();
                    if d_sq > max_delta_sq {
                        max_delta_sq = d_sq;
                    }
                    *prev_pos = new_pos;
                }
                body.set_transform(body_matrix);
            }
        }
        max_delta_sq
    }

    /// 步进物理模拟（Bullet3 stepSimulation）+ 速度钳制 + 静止防抖稳定
    ///
    /// Bullet3 没有内置全局速度限制，需在每步后手动截断超速刚体，
    /// 防止卡顿帧或极端力导致的物理爆炸；完全静止且稳定后自动跳过子步休眠省电。
    pub fn joints_enabled(&self) -> bool {
        self.joints_enabled
    }

    pub fn step_simulation(&mut self, delta_time: f32, config: &PhysicsConfig) {
        if !delta_time.is_finite() || delta_time <= 0.0 {
            return;
        }
        let safe_fps = if config.physics_fps.is_finite() {
            config.physics_fps.clamp(1.0, 240.0)
        } else {
            60.0
        };
        let safe_gravity = if config.gravity_y.is_finite() {
            config.gravity_y
        } else {
            -98.0
        };
        self.max_substep_count = config.max_substep_count.max(1);

        let gravity_changed = (safe_gravity - self.last_gravity_y).abs() > 1.0e-4;
        if gravity_changed {
            self.world.set_gravity(0.0, safe_gravity, 0.0);
            self.last_gravity_y = safe_gravity;
            self.idle_settled_seconds = 0.0;
        }

        self.sync_collision_filter_if_needed(config);

        let fps_changed = (safe_fps - self.fps).abs() > 0.5;
        let solver_changed = config.soft_solver_enabled != self.last_soft_solver_enabled;
        let baseline_changed =
            (config.spring_baseline_offset - self.last_spring_baseline_offset).abs() > 0.1;
        if solver_changed || fps_changed || baseline_changed {
            self.fps = safe_fps;
            self.last_effective_fps = safe_fps;
            self.last_spring_baseline_offset = config.spring_baseline_offset;
            let iters = Self::apply_solver_mode(&self.world, config.soft_solver_enabled, safe_fps);
            for joint in &self.joints {
                if solver_changed {
                    joint.apply_solver_mode(config.soft_solver_enabled);
                }
                joint.apply_step_damping(
                    config.soft_solver_enabled,
                    safe_fps,
                    iters,
                    config.spring_baseline_offset,
                );
            }
            if solver_changed {
                self.last_soft_solver_enabled = config.soft_solver_enabled;
            }
            if baseline_changed || solver_changed {
                self.re_settle_grace_seconds = 0.60;
                for rb_data in &self.rigid_bodies {
                    if rb_data.physics_mode != PhysicsMode::FollowBone {
                        if let Some(ref body) = rb_data.bullet_body {
                            body.force_activation_state(super::bullet_ffi::DISABLE_DEACTIVATION);
                        }
                    }
                }
            }
            self.idle_settled_seconds = 0.0;
        }
        if config.idle_stabilize_enabled && self.idle_settled_seconds >= 0.25 {
            return;
        }

        let dt = delta_time.clamp(0.001, 0.1);
        self.last_step_dt = dt;
        let fixed_dt = 1.0 / self.fps.max(1.0);
        self.world
            .step(dt, self.max_substep_count.max(1), fixed_dt);

        self.clamp_velocities_and_update_idle(dt, config);
    }

    /// 新一代统一物理步进：
    /// - 代理胶囊碰撞直接在 Bullet 世界内与 6DOF 关节联合求解（彻底消除帧末 set_transform 硬投影扯断关节的问题）；
    /// - 多子步帧对运动学骨骼与代理胶囊做线性/球面插值，避免低帧率时大腿/躯干瞬移劈穿裙摆；
    /// - 静止阻尼与休眠按真实 `dt` 归一化，30 / 60 / 120 FPS 手感一致。
    pub fn step_physics_with_bones(
        &mut self,
        bone_transforms: &[Mat4],
        bone_manager: &crate::skeleton::BoneManager,
        delta_time: f32,
        model_transform: Mat4,
        config: &PhysicsConfig,
    ) {
        if !delta_time.is_finite() || delta_time <= 0.0 {
            return;
        }
        if !self.body_collision_initialized {
            self.init_proxy_colliders(bone_manager, bone_transforms);
        }

        let dt = delta_time.clamp(0.001, 0.1);
        self.last_step_dt = dt;
        let safe_fps = if config.physics_fps.is_finite() {
            config.physics_fps.clamp(15.0, 240.0)
        } else {
            60.0
        };
        let safe_max_substeps = config.max_substep_count.max(1);
        let safe_gravity = if config.gravity_y.is_finite() {
            config.gravity_y
        } else {
            -98.0
        };
        self.fps = safe_fps;
        self.max_substep_count = safe_max_substeps;

        if (safe_gravity - self.last_gravity_y).abs() > 1.0e-4 {
            self.world.set_gravity(0.0, safe_gravity, 0.0);
            self.last_gravity_y = safe_gravity;
            self.idle_settled_seconds = 0.0;
        }
        self.sync_collision_filter_if_needed(config);
        self.sync_riding_proxy_mode(bone_transforms, config);

        let substeps = compute_substeps_with_hysteresis(dt, safe_fps, safe_max_substeps);
        let sub_dt = dt / (substeps as f32);
        let effective_fps = (1.0 / sub_dt).clamp(15.0, 240.0);

        // 注意：必须在静止休眠早退之前同步求解器模式、帧率与蓬松度基准偏移，
        // 否则玩家站立不动进设置调整滑块后，物理引擎不会从静止状态唤醒刷新。
        let solver_changed = config.soft_solver_enabled != self.last_soft_solver_enabled;
        let baseline_changed =
            (config.spring_baseline_offset - self.last_spring_baseline_offset).abs() > 0.1;
        let fps_drift_threshold = (self.last_effective_fps * 0.08).max(2.0);
        if solver_changed
            || baseline_changed
            || (effective_fps - self.last_effective_fps).abs() > fps_drift_threshold
        {
            self.last_effective_fps = effective_fps;
            self.last_spring_baseline_offset = config.spring_baseline_offset;
            let iters =
                Self::apply_solver_mode(&self.world, config.soft_solver_enabled, effective_fps);
            for joint in &self.joints {
                if solver_changed {
                    joint.apply_solver_mode(config.soft_solver_enabled);
                }
                joint.apply_step_damping(
                    config.soft_solver_enabled,
                    effective_fps,
                    iters,
                    config.spring_baseline_offset,
                );
            }
            if solver_changed {
                self.last_soft_solver_enabled = config.soft_solver_enabled;
            }
            if baseline_changed || solver_changed {
                self.idle_settled_seconds = 0.0;
                self.re_settle_grace_seconds = 0.60;
                for rb_data in &self.rigid_bodies {
                    if rb_data.physics_mode != PhysicsMode::FollowBone {
                        if let Some(ref body) = rb_data.bullet_body {
                            body.force_activation_state(super::bullet_ffi::DISABLE_DEACTIVATION);
                        }
                    }
                }
            }
        }

        let curr_pos = model_transform.w_axis.truncate();
        let model_velocity = if curr_pos.is_finite() {
            let v = if let Some(prev_pos) = self.prev_model_position {
                (curr_pos - prev_pos) / dt
            } else {
                Vec3::ZERO
            };
            self.prev_model_position = Some(curr_pos);
            self.last_world_speed_sq = v.length_squared();
            v
        } else {
            self.last_world_speed_sq = 0.0;
            Vec3::ZERO
        };

        let raw_kin_delta_sq = self.measure_kinematic_delta(bone_transforms);
        self.last_max_kin_delta_sq = normalize_kin_delta_sq_to_60hz(raw_kin_delta_sq, dt);

        if !config.idle_stabilize_enabled
            || self.last_world_speed_sq >= 0.002
            || self.last_max_kin_delta_sq >= 0.000025
        {
            self.idle_settled_seconds = 0.0;
        }

        if config.idle_stabilize_enabled && self.idle_settled_seconds >= 0.25 {
            self.prev_bone_transforms.clear();
            self.prev_bone_transforms.extend_from_slice(bone_transforms);
            return;
        }

        let can_interpolate =
            substeps > 1 && self.prev_bone_transforms.len() == bone_transforms.len();
        if can_interpolate {
            self.interp_bone_transforms
                .resize(bone_transforms.len(), Mat4::IDENTITY);
        }

        for s in 1..=substeps {
            let step_pose: &[Mat4] = if can_interpolate && s < substeps {
                let alpha = (s as f32) / (substeps as f32);
                interpolate_bone_transforms_subset(
                    &self.prev_bone_transforms,
                    bone_transforms,
                    &self.interp_bone_indices,
                    alpha,
                    &mut self.interp_bone_transforms,
                );
                &self.interp_bone_transforms
            } else {
                bone_transforms
            };
            self.sync_kinematic_only(step_pose);
            self.sync_proxy_colliders(step_pose);
            self.apply_inertia_forces(model_velocity, dt, model_transform, config);
            // max_substeps = 0：Bullet 按精确 sub_dt 步进单步，无局部累加器丢步/残余力积攒
            self.world.step(sub_dt, 0, sub_dt);
        }

        self.resolve_leg_cloth_collisions(bone_transforms, bone_manager, config);
        self.clamp_velocities_and_update_idle(dt, config);
        self.prev_bone_transforms.clear();
        self.prev_bone_transforms.extend_from_slice(bone_transforms);
    }

    fn sync_collision_filter_if_needed(&mut self, config: &PhysicsConfig) {
        if config.kinematic_filter != self.last_kinematic_filter
            || config.global_collision_enabled != self.last_global_collision_enabled
            || config.cloth_leg_collision_enabled != self.last_cloth_leg_collision_enabled
        {
            self.world.set_collision_flags(
                config.kinematic_filter,
                config.global_collision_enabled,
                config.cloth_leg_collision_enabled,
            );
            self.last_kinematic_filter = config.kinematic_filter;
            self.last_global_collision_enabled = config.global_collision_enabled;
            self.last_cloth_leg_collision_enabled = config.cloth_leg_collision_enabled;
            self.idle_settled_seconds = 0.0;
        }
    }

    fn measure_kinematic_delta(&mut self, bone_transforms: &[Mat4]) -> f32 {
        let mut max_delta_sq = 0.0_f32;
        for (rb_idx, prev_pos) in &mut self.prev_kinematic_positions {
            let Some(rb_data) = self.rigid_bodies.get(*rb_idx) else {
                continue;
            };
            let bone_idx = rb_data.bone_index;
            if bone_idx < 0 || (bone_idx as usize) >= bone_transforms.len() {
                continue;
            }
            let bone_left = super::inv_z(bone_transforms[bone_idx as usize]);
            let body_matrix = rb_data.compute_body_matrix(bone_left);
            let new_pos = body_matrix.w_axis.truncate();
            if new_pos.is_finite() {
                let d_sq = (new_pos - *prev_pos).length_squared();
                if d_sq > max_delta_sq {
                    max_delta_sq = d_sq;
                }
                *prev_pos = new_pos;
            }
        }
        max_delta_sq
    }

    /// 将动态刚体变换同步回骨骼（babylon-mmd syncBones）
    ///
    /// 从 Bullet3 读取左手空间变换，通过 inv_z 转回右手空间写入骨骼。
    pub fn sync_bones(&self, bone_transforms: &mut [Mat4]) {
        for rb_data in &self.rigid_bodies {
            if rb_data.physics_mode == PhysicsMode::FollowBone {
                continue;
            }
            let bone_idx = rb_data.bone_index;
            if bone_idx < 0 || (bone_idx as usize) >= bone_transforms.len() {
                continue;
            }
            if let Some(ref body) = rb_data.bullet_body {
                let rb_matrix = body.get_transform();
                if !rb_matrix.is_finite() {
                    continue;
                }
                let new_bone_left = match rb_data.physics_mode {
                    PhysicsMode::Physics => rb_data.compute_bone_matrix(rb_matrix),
                    PhysicsMode::PhysicsWithBone => {
                        // 骨骼位置(右手) → inv_z → 左手
                        let bone_right = bone_transforms[bone_idx as usize];
                        let pos_left = Vec3::new(
                            bone_right.w_axis.x,
                            bone_right.w_axis.y,
                            -bone_right.w_axis.z,
                        );
                        rb_data.compute_bone_matrix_rotation_only(rb_matrix, pos_left)
                    }
                    PhysicsMode::FollowBone => unreachable!(),
                };
                // 左手 → inv_z → 右手
                let bone_right = super::inv_z(new_bone_left);
                if bone_right.is_finite() {
                    bone_transforms[bone_idx as usize] = bone_right;
                }
            }
        }
    }

    /// 初始化物理（commitBodyStates 的初始版本）
    ///
    /// 在骨骼初始姿态确定后调用，将所有刚体设置到正确的初始位置（左手空间）。
    pub fn initialize(&mut self, bone_transforms: &[Mat4]) {
        self.prev_bone_transforms.clear();
        self.prev_bone_transforms.extend_from_slice(bone_transforms);
        for proxy in &self.proxy_colliders {
            if proxy._tag == BW_TAG_PROXY_LEG && !self.riding_proxy_active {
                continue;
            }
            if let Some(mat) = compute_proxy_transform(proxy.segment, bone_transforms) {
                proxy.body.set_transform(mat);
                proxy.body.set_linear_velocity(0.0, 0.0, 0.0);
                proxy.body.set_angular_velocity(0.0, 0.0, 0.0);
                proxy.body.clear_forces();
            }
        }
        for rb_data in &self.rigid_bodies {
            let bone_idx = rb_data.bone_index;
            if bone_idx < 0 || (bone_idx as usize) >= bone_transforms.len() {
                continue;
            }
            if let Some(ref body) = rb_data.bullet_body {
                // 骨骼(右手) → inv_z → 左手
                let bone_left = super::inv_z(bone_transforms[bone_idx as usize]);
                let body_matrix = rb_data.compute_body_matrix(bone_left);
                body.set_transform(body_matrix);
                body.set_linear_velocity(0.0, 0.0, 0.0);
                body.set_angular_velocity(0.0, 0.0, 0.0);
                body.clear_forces();
            }
        }
    }

    /// 重置物理系统
    pub fn reset(&mut self) {
        self.prev_model_position = None;
        self.prev_bone_transforms.clear();
        self.last_world_speed_sq = 0.0;
        self.last_max_kin_delta_sq = 0.0;
        self.last_step_dt = 1.0 / 60.0;
        self.last_max_dyn_lin_sq = 0.0;
        self.last_max_dyn_ang_sq = 0.0;
        self.last_collision_pushed = false;
        self.idle_settled_seconds = 0.0;
        self.prev_dynamic_transforms.fill(None);
        for (rb_idx, prev_pos) in &mut self.prev_kinematic_positions {
            if let Some(rb_data) = self.rigid_bodies.get(*rb_idx) {
                *prev_pos = rb_data.initial_transform.w_axis.truncate();
            }
        }
        for rb_data in &self.rigid_bodies {
            if let Some(ref body) = rb_data.bullet_body {
                body.set_transform(rb_data.initial_transform);
                body.set_linear_velocity(0.0, 0.0, 0.0);
                body.set_angular_velocity(0.0, 0.0, 0.0);
                body.clear_forces();
            }
        }
    }

    /// 设置重力
    pub fn set_gravity(&self, x: f32, y: f32, z: f32) {
        self.world.set_gravity(x, y, z);
    }

    pub fn rigid_body_count(&self) -> usize {
        self.rigid_bodies.len()
    }
    pub fn joint_count(&self) -> usize {
        self.joints.len()
    }

    /// 按骨骼父子拓扑顺序将动态刚体变换同步回骨骼（复用内部缓冲区，零堆分配）
    ///
    /// 对 `PhysicsWithBone` 模式，结合已更新的父骨骼全局矩阵推导当前实时枢纽坐标，
    /// 解决子段裙摆在父段被推开后仍死死钉在原动画腿内坐标的穿模问题。
    pub fn get_dynamic_bone_transforms(
        &mut self,
        current_bone_transforms: &mut [Mat4],
        bone_manager: &crate::skeleton::BoneManager,
        config: &PhysicsConfig,
    ) -> &[(usize, Mat4)] {
        self.dynamic_bone_buf.clear();
        let is_low_motion = config.idle_stabilize_enabled
            && !self.last_collision_pushed
            && self.last_world_speed_sq < 0.002
            && self.last_max_kin_delta_sq < 0.0004;
        let settled_sleep = config.idle_stabilize_enabled && self.idle_settled_seconds >= 0.25;

        let order_len = self.dynamic_rb_order.len();
        for pos in 0..order_len {
            let rb_idx = self.dynamic_rb_order[pos];
            let Some(rb_data) = self.rigid_bodies.get(rb_idx) else {
                continue;
            };
            if rb_data.physics_mode == PhysicsMode::FollowBone {
                continue;
            }
            let bone_idx = rb_data.bone_index;
            if bone_idx < 0 || (bone_idx as usize) >= current_bone_transforms.len() {
                continue;
            }
            let b_idx = bone_idx as usize;
            let Some(ref body) = rb_data.bullet_body else {
                continue;
            };

            let mut rb_matrix = if settled_sleep {
                self.prev_dynamic_transforms
                    .get(rb_idx)
                    .and_then(|opt| *opt)
                    .unwrap_or_else(|| body.get_transform())
            } else {
                body.get_transform()
            };
            if !rb_matrix.is_finite() {
                continue;
            }

            if !settled_sleep && is_low_motion {
                if let Some(prev_mat) = self.prev_dynamic_transforms.get(rb_idx).and_then(|opt| *opt) {
                    let lin_sq = body.get_linear_velocity().length_squared();
                    let ang_sq = body.get_angular_velocity().length_squared();
                    if lin_sq < 0.04
                        && ang_sq < 0.03
                        && is_micro_delta(&prev_mat, &rb_matrix, self.last_step_dt)
                    {
                        rb_matrix = prev_mat;
                    }
                }
            }
            if rb_idx < self.prev_dynamic_transforms.len() {
                self.prev_dynamic_transforms[rb_idx] = Some(rb_matrix);
            }

            let new_bone_left = match rb_data.physics_mode {
                PhysicsMode::Physics => rb_data.compute_bone_matrix(rb_matrix),
                PhysicsMode::PhysicsWithBone => {
                    let pos_right = resolve_hierarchical_bone_origin(
                        b_idx,
                        current_bone_transforms,
                        bone_manager,
                    );
                    let pos_left = Vec3::new(pos_right.x, pos_right.y, -pos_right.z);
                    rb_data.compute_bone_matrix_rotation_only(rb_matrix, pos_left)
                }
                PhysicsMode::FollowBone => unreachable!(),
            };
            let mut bone_right = super::inv_z(new_bone_left);
            // 对有父骨链的 PhysicsMode::Physics 动态布料骨做最大拉伸距离硬钳制，
            // 保留旋转并兜底杜绝刚体被挤压/拍飞时把裙子拉成大平面。
            if rb_data.physics_mode == PhysicsMode::Physics && bone_right.is_finite() {
                if let Some(bone) = bone_manager.get_bone(b_idx) {
                    if bone.parent_index >= 0 {
                        let anchor_rh = resolve_hierarchical_bone_origin(
                            b_idx,
                            current_bone_transforms,
                            bone_manager,
                        );
                        let rest_len = bone.local_to_parent.w_axis.truncate().length();
                        let max_stretch = max_dynamic_bone_stretch(rest_len, self.ragdoll_active);
                        clamp_dynamic_bone_stretch(&mut bone_right, anchor_rh, max_stretch);
                    }
                }
            }
            if bone_right.is_finite() {
                current_bone_transforms[b_idx] = bone_right;
                self.dynamic_bone_buf.push((b_idx, bone_right));
            }
        }
        &self.dynamic_bone_buf
    }

    /// 获取动态骨骼索引集合的引用（构建时已预计算，零分配）
    pub fn get_dynamic_bone_indices(&self) -> &HashSet<usize> {
        &self.dynamic_bone_indices
    }

    fn apply_solver_mode(world: &BulletWorld, soft_solver: bool, physics_fps: f32) -> i32 {
        let clamped_fps = if physics_fps.is_finite() {
            physics_fps.clamp(15.0, 240.0)
        } else {
            60.0
        };
        let low_fps_ratio = (60.0 / clamped_fps).max(1.0);
        let high_fps_cfm_scale = (60.0 / clamped_fps).min(1.0);
        if soft_solver {
            let iters = ((24.0 * low_fps_ratio.powf(0.5)).round() as i32).max(24);
            world.set_solver_params(iters, 0.0005 * high_fps_cfm_scale, 0.15);
            iters
        } else {
            // 低物理帧率下按步长比补偿迭代次数；默认 16 次迭代搭配轻量 CFM 防止闭合裙环过约束卡死，
            // 高帧率下按 60/fps 同比收缩 CFM，避免 Bullet cfm *= invTimeStep 造成 120/240Hz 软化震荡
            let iters = ((16.0 * low_fps_ratio.powf(1.25)).round() as i32).max(16);
            world.set_solver_params(iters, 0.0002 * high_fps_cfm_scale, 0.18);
            iters
        }
    }

    /// 获取 C++ 侧存活对象计数（调试用）
    pub fn alloc_stats() -> bullet_ffi::BulletAllocStats {
        bullet_ffi::get_alloc_stats()
    }
}

impl Drop for MMDPhysics {
    fn drop(&mut self) {
        // Bullet3 要求：必须在 destroy 对象前先从世界中移除。
        // Rust 默认按声明顺序 drop 字段（joints → rigid_bodies → proxy_colliders → world），
        // 如果不先移除，bw_world_destroy 会访问已释放的指针导致崩溃。
        for joint in &self.joints {
            if let Some(ref constraint) = joint.constraint {
                self.world.remove_constraint(constraint);
            }
        }
        for rb in &self.rigid_bodies {
            if let Some(ref body) = rb.bullet_body {
                self.world.remove_rigid_body(body);
            }
        }
        for proxy in &self.proxy_colliders {
            if proxy._tag != BW_TAG_PROXY_LEG || self.riding_proxy_active {
                self.world.remove_rigid_body(&proxy.body);
            }
        }
        // 之后 Rust 自动 drop 各字段（约束/刚体/代理/世界），此时世界已为空，安全释放

        // 泄漏检测日志（仅在当前实例释放后检查全局计数）
        let stats = bullet_ffi::get_alloc_stats();
        if !stats.is_clean() {
            log::warn!(
                "[Bullet3] C++ 侧仍有存活对象: worlds={}, shapes={}, bodies={}, constraints={}, motionStates={}",
                stats.worlds, stats.shapes, stats.rigid_bodies,
                stats.constraints, stats.motion_states
            );
        }
    }
}

#[inline]
fn resolve_hierarchical_bone_origin(
    bone_idx: usize,
    bone_transforms: &[Mat4],
    bone_manager: &crate::skeleton::BoneManager,
) -> Vec3 {
    if let Some(bone) = bone_manager.get_bone(bone_idx) {
        let parent_idx = bone.parent_index;
        if parent_idx >= 0 && (parent_idx as usize) < bone_transforms.len() {
            let parent_global = bone_transforms[parent_idx as usize];
            if parent_global.is_finite() && bone.local_to_parent.is_finite() {
                return (parent_global * bone.local_to_parent).w_axis.truncate();
            }
        }
    }
    bone_transforms
        .get(bone_idx)
        .map(|m| m.w_axis.truncate())
        .unwrap_or(Vec3::ZERO)
}
