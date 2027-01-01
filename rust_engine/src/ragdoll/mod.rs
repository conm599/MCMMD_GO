//! 死亡布娃娃 —— 实体死亡后用 Bullet3 物理接管身体主骨骼
//!
//! 移植自 ragdoll-lab.html（参数见 ragdoll-params.md）：
//! 16 段解剖学刚体 + 6DOF 关节（限位从 SPH/HINGE_LIMITS 换算），
//! 独立 Bullet3 世界，跑在**模型局部 PMX 单位空间**（与 MMDPhysics 同约定：
//! 骨骼右手 / 物理左手，边界用矩阵级 inv_z 转换）。步进后把刚体位姿回写到
//! 骨骼全局矩阵，蒙皮自动跟随（CPU/GPU 同源），渲染侧零改动。
//!
//! 与 MMD 物理的关系：布娃娃在 tick 中先步进并回写身体骨骼，
//! 随后 MMD 物理（头发/衣物/配饰）照常运行 —— 它们的 FollowBone 刚体
//! 读到的就是布娃娃驱动后的姿势，因此自动挂在新身体姿态上。

mod impulse;
pub mod shared_world;
pub mod spec;
mod template;
#[cfg(test)]
mod tests;
mod world_interaction;

use std::sync::{Arc, Mutex};

use glam::{Mat4, Quat, Vec3};

use crate::physics::bullet_ffi::{
    BulletConstraint, BulletRigidBody, BulletShape, BulletWorld, RigidBodyInfo,
    BT_CONSTRAINT_STOP_CFM, BT_CONSTRAINT_STOP_ERP, BW_TAG_RAGDOLL_LEG,
    BW_TAG_RAGDOLL_SHARED,
};
use crate::physics::inv_z;
use crate::skeleton::BoneManager;

use shared_world::{
    SharedRagdollTier, SharedRagdollWorld, SharedRagdollWorldInner,
    GROUP_ENTITY, GROUP_RAGDOLL_CORE, GROUP_RAGDOLL_MINOR, GROUP_WORLD,
};
use impulse::{compute_random_part_impulse, map_rh_limits_to_inv_z, resolve_corpse_fall_direction};
#[cfg(test)]
use template::{hash_str, hash_vertex_samples};
use template::resolve_ragdoll_template;
use world_interaction::{local_dir_lh_to_world_lh, world_lh_to_local_lh};
use spec::{
    auto_fit_legs, build_spec, compute_model_basis_rh,
    BODY_COUNT, CHEST, HEAD, L_UPPER_LEG, PELVIS, R_UPPER_LEG, UNIT_TO_M, UPPER_CHEST,
};

/// 布娃娃参数（JNI RagdollEnable 传入，缺省值 = lab 手感）
#[derive(Debug, Clone)]
pub struct RagdollParams {
    /// 模型局部地面高度（单位；0 = 模型原点即脚底）
    pub ground_local_y: f32,
    /// 死亡初速度（模型局部 Bullet 空间，单位/秒；JNI 层从世界速度换算）
    pub initial_velocity: Vec3,
    /// 碰撞体厚度缩放（lab thickness）
    pub thickness: f32,
    /// 摩擦系数（lab 0.55）
    pub friction: f32,
    /// 恢复系数（lab 0.05~0.08）
    pub restitution: f32,
    /// 线性阻尼（lab 0.06）
    pub linear_damping: f32,
    /// 角阻尼（lab 0.35）
    pub angular_damping: f32,
    /// 重力 Y（模型单位/s²；默认 -9.81 m/s² ÷ 0.09 ≈ -109）
    pub gravity_y: f32,
    /// 关节限位强度（默认 1.40；越大越硬）
    pub joint_strength: f32,
    /// 总质量 kg（lab bodyMass 50）
    pub total_mass_kg: f32,
    /// 手臂关节限位乘数（lab armLimit 0.8）
    pub arm_limit: f32,
    /// 一个模型单位对应多少米（= 0.09 × 用户模型缩放；JNI 层从 params[14] 传进来）。
    ///
    /// 只用于把"世界量纲"（速度上限、逃逸深度）换算到模型单位；
    /// 碰撞体尺寸用的是模型自身比例（radius_scale），与用户缩放无关。
    pub unit_to_m: f32,
    /// 随机倒地扰动种子（0 = 关闭随机；>0 = 施加随机倾倒方向与肢体微扰）
    pub random_seed: u32,
    /// 是否加入全局共享物理世界（世界交互开启时为 true）
    pub world_interaction_enabled: bool,
    /// 尸体模型原点相对全局物理锚点的坐标（右手世界米制）
    pub world_origin_rel: Vec3,
    /// 尸体模型绕 Y 轴朝向（弧度，与 params[4] 一致）
    pub yaw_radians: f32,
}

impl Default for RagdollParams {
    fn default() -> Self {
        Self {
            ground_local_y: 0.0,
            initial_velocity: Vec3::ZERO,
            thickness: 1.0,
            friction: 0.70,
            restitution: 0.04,
            linear_damping: 0.22,
            angular_damping: 0.55,
            gravity_y: -9.81 / UNIT_TO_M,
            joint_strength: 1.40,
            total_mass_kg: 50.0,
            arm_limit: 0.8,
            unit_to_m: UNIT_TO_M,
            random_seed: 0,
            world_interaction_enabled: false,
            world_origin_rel: Vec3::ZERO,
            yaw_radians: 0.0,
        }
    }
}

// 碰撞组（每具尸体独立 Bullet 世界；语义 = lab 外科手术式过滤：
// 身体段只与地面碰撞，腿段与地面 + 其他腿碰撞，自身其余段间无接触力）
const GROUP_GROUND: i32 = 1;
const GROUP_BODY: i32 = 4;
const GROUP_LEG: i32 = 4;
const MASK_GROUND: i32 = 0xFFFF;
/// 身体段：只与地面碰撞（防关节被自身接触力顶开，lab 实测全开拉伸 96mm）
const MASK_BODY: i32 = GROUP_GROUND;
/// 腿段：与地面 + 其他腿碰撞
const MASK_LEG: i32 = GROUP_GROUND | GROUP_LEG;
/// 独立世界地板半厚（模型单位；1m ≈ 11.1u，总厚 16u ≈ 1.44m，防止高速隧道穿透）
const ISOLATED_GROUND_HALF_Y: f32 = 8.0;

/// 单段刚体
///
/// # Drop 顺序安全
/// `bullet_body` 声明在 `shape` 之前（刚体内部引用形状指针）
struct RagdollBody {
    part_index: usize,
    bone_index: usize,
    /// 刚体位姿 → 骨骼全局矩阵的偏移（左手空间）：bone_left = body_pose * offset
    bone_offset: Mat4,
    /// 初始位姿（左手空间，逃逸兜底重置用）
    initial_transform: Mat4,
    #[allow(dead_code)]
    mass_kg: f32,
    is_leg: bool,
    bullet_body: Option<BulletRigidBody>,
    /// 生命周期占位：刚体内部引用形状指针，须比刚体后释放（字段声明顺序保证）
    #[allow(dead_code)]
    shape: Option<BulletShape>,
}

struct RagdollJoint {
    #[allow(dead_code)]
    parent_part: usize,
    #[allow(dead_code)]
    child_part: usize,
    constraint: Option<BulletConstraint>,
}


/// 布娃娃实例
pub struct MmdRagdoll {
    world: Option<BulletWorld>,
    shared_world: Option<Arc<Mutex<SharedRagdollWorldInner>>>,
    bodies: Vec<RagdollBody>,
    /// part_index -> bodies 下标
    body_index_by_part: [Option<usize>; BODY_COUNT],
    joints: Vec<RagdollJoint>,
    ground: Option<BulletRigidBody>,
    #[allow(dead_code)]
    ground_shape: Option<BulletShape>,
    ground_y: f32,
    origin_rel: Vec3,
    yaw_radians: f32,
    params: RagdollParams,
    /// 接管的骨骼索引集合（BoneSet 持久跳过用）
    ragdoll_bone_indices: std::collections::HashSet<usize>,
    fps: f32,
    max_substeps: i32,
    shared_min_world_y: f32,
    frozen: bool,
}

fn is_core_stack_part(part_index: usize) -> bool {
    matches!(
        part_index,
        PELVIS | CHEST | UPPER_CHEST | HEAD | L_UPPER_LEG | R_UPPER_LEG
    )
}

impl MmdRagdoll {
    /// 从当前骨骼姿势构建布娃娃（模型局部空间）
    ///
    /// 调用时机：骨骼全局矩阵已是死亡姿势（本帧 update_node_animation(false) 之后）。
    pub fn new(model: &crate::model::MmdModel, params: RagdollParams) -> Option<Self> {
        let bones = &model.bone_manager;
        let bone_count = bones.bone_count();
        if bone_count == 0 {
            return None;
        }

        let tpl = resolve_ragdoll_template(model);
        let bbox_height = tpl.bbox_height;
        let height_m = tpl.height_m;
        let radius_scale = tpl.radius_scale;
        let matched = &tpl.matched;
        let measured = tpl.base_measured;

        // 3. 构建规格 + 腿部重叠收缩
        let mut spec = build_spec(bones, matched, radius_scale, &measured, params.arm_limit);
        auto_fit_legs(&mut spec, 0.45);

        let built_count = spec.iter().flatten().count();
        if built_count < 4 {
            log::warn!("[Ragdoll] 骨骼匹配不足（{}段），放弃布娃娃", built_count);
            return None;
        }

        // 4. 物理世界
        let mut p = params.clone();
        p.thickness = if p.thickness.is_finite() { p.thickness.max(0.1) } else { 1.0 };
        if !p.unit_to_m.is_finite() || p.unit_to_m <= 1e-6 {
            p.unit_to_m = UNIT_TO_M;
        }
        if !p.gravity_y.is_finite() {
            p.gravity_y = -9.81 / p.unit_to_m;
        }
        if !p.initial_velocity.is_finite() {
            p.initial_velocity = Vec3::ZERO;
        }
        let shared_world_arc = if p.world_interaction_enabled {
            SharedRagdollWorld::global()
        } else {
            None
        };
        let is_shared = shared_world_arc.is_some();
        let yaw_radians = if p.yaw_radians.is_finite() { p.yaw_radians } else { 0.0 };
        let origin_rel = if p.world_origin_rel.is_finite() { p.world_origin_rel } else { Vec3::ZERO };
        let u2m = p.unit_to_m;

        let isolated_world = if !is_shared {
            let w = BulletWorld::new(0.0, p.gravity_y, 0.0)?;
            // 布娃娃使用运动学地面盒与动态尸体刚体碰撞，必须保持运动学过滤与 MMD 代理开关全部关闭
            w.set_collision_flags(false, false, false);
            Some(w)
        } else {
            None
        };

        // 5. 地面（仅独立模式创建厚地板；共享模式使用真实 3D 方块碰撞盒）
        // 独立模式是模型单位（1m ≈ 11.1u），此前 0.25u 总厚仅 4.5cm 极易发生高速隧道穿透。
        let (ground_shape, ground) = if let Some(ref w) = isolated_world {
            let gs = BulletShape::r#box(160.0, ISOLATED_GROUND_HALF_Y, 160.0);
            let g = gs.as_ref().and_then(|shape| {
                let info = RigidBodyInfo {
                    mass: 0.0,
                    linear_damping: 0.0,
                    angular_damping: 0.0,
                    friction: 0.75,
                    restitution: 0.0,
                    additional_damping: false,
                    is_kinematic: false,
                    disable_deactivation: true,
                    no_contact_response: false,
                    initial_transform: Mat4::from_translation(Vec3::new(
                        0.0,
                        p.ground_local_y - ISOLATED_GROUND_HALF_Y,
                        0.0,
                    )),
                };
                BulletRigidBody::new(&info, shape)
            });
            if let Some(ref rb) = g {
                w.add_rigid_body(rb, GROUP_GROUND, MASK_GROUND);
            }
            (gs, g)
        } else {
            (None, None)
        };

        // 6. 刚体（独立模式=模型单位；共享模式=世界相对米制）
        let shape_scale = if is_shared { u2m } else { 1.0 };
        let world_yaw_rot = Quat::from_rotation_y(-yaw_radians);
        let mut bodies: Vec<RagdollBody> = Vec::with_capacity(BODY_COUNT);
        let mut body_index_by_part: [Option<usize>; BODY_COUNT] = [None; BODY_COUNT];
        for body_spec in spec.iter().flatten() {
            let (shape, ccd_radius) = if let Some(box_h) = body_spec.box_half_extents {
                let hx = (box_h.x * p.thickness * shape_scale).max(0.01);
                let hy = (box_h.y * p.thickness * shape_scale).max(0.01);
                let hz = (box_h.z * p.thickness * shape_scale).max(0.01);
                (BulletShape::r#box(hx, hy, hz), hx.min(hy).min(hz) * 0.8)
            } else {
                let r = (body_spec.capsule_radius * p.thickness * shape_scale).max(0.01);
                let hh = (body_spec.capsule_half_height * 2.0 * shape_scale).max(0.01);
                (BulletShape::capsule(r, hh), r * 0.8)
            };

            // 刚体初始位姿：把基于 T-pose 的偏移按当前死亡骨骼旋转增量对齐后再 inv_z 到左手空间
            let bone_pos_rh = body_spec.bone_bind.w_axis.truncate();
            let col_pos_rh = body_spec.anim_delta_rot * body_spec.col_pos;
            let col_rot_rh = (body_spec.anim_delta_rot * body_spec.col_rot).normalize();
            let body0_local_rh = Mat4::from_rotation_translation(col_rot_rh, bone_pos_rh + col_pos_rh);
            let body0_local_lh = inv_z(body0_local_rh);

            // 骨骼回写偏移（始终在模型局部空间）：bone_left_new = body_pose_local_left * offset
            let bone_left = inv_z(body_spec.bone_bind);
            let body0_inv = if body0_local_lh.is_finite() && body0_local_lh.determinant().abs() > 1e-8 {
                body0_local_lh.inverse()
            } else {
                Mat4::IDENTITY
            };
            let bone_offset = body0_inv * bone_left;

            let initial_bullet_transform = if is_shared {
                let pos_world_rh = origin_rel + world_yaw_rot * ((bone_pos_rh + col_pos_rh) * u2m);
                let rot_world_rh = (world_yaw_rot * col_rot_rh).normalize();
                inv_z(Mat4::from_rotation_translation(rot_world_rh, pos_world_rh))
            } else {
                body0_local_lh
            };

            let mass = body_spec.mass_kg * (p.total_mass_kg / 50.0);
            let info = RigidBodyInfo {
                mass,
                linear_damping: p.linear_damping,
                angular_damping: p.angular_damping,
                friction: p.friction,
                restitution: p.restitution,
                additional_damping: false,
                is_kinematic: false,
                disable_deactivation: !is_shared,
                no_contact_response: false,
                initial_transform: initial_bullet_transform,
            };

            let bullet_body = shape.as_ref().and_then(|s| BulletRigidBody::new(&info, s));
            if is_shared && is_core_stack_part(body_spec.part_index) {
                if let Some(ref body) = bullet_body {
                    let swept_r = ccd_radius.clamp(0.02, 0.12);
                    body.set_ccd((swept_r * 1.5).max(0.08), swept_r);
                }
            }

            body_index_by_part[body_spec.part_index] = Some(bodies.len());
            bodies.push(RagdollBody {
                part_index: body_spec.part_index,
                bone_index: body_spec.bone_index,
                bone_offset,
                initial_transform: initial_bullet_transform,
                mass_kg: mass,
                is_leg: body_spec.is_leg,
                bullet_body,
                shape,
            });
        }

        // 7. 统一加入世界 + 创建 6DOF 关节（共享模式在锁内原子完成）
        let mut joints: Vec<RagdollJoint> = Vec::with_capacity(BODY_COUNT);
        let mut shared_min_world_y = -64.0f32;
        if let Some(ref sw_arc) = shared_world_arc {
            if let Ok(mut sw) = sw_arc.lock() {
                let slot = sw.alloc_corpse_slot() as i32;
                let tier = sw.tier;
                shared_min_world_y = sw.min_world_y;
                for b in &bodies {
                    if let Some(ref body) = b.bullet_body {
                        let leg_bit = if b.is_leg { BW_TAG_RAGDOLL_LEG } else { 0 };
                        body.set_user_index(BW_TAG_RAGDOLL_SHARED | leg_bit | slot);
                        let (group, mask) = match tier {
                            SharedRagdollTier::Low => {
                                if is_core_stack_part(b.part_index) {
                                    (GROUP_RAGDOLL_CORE, GROUP_WORLD | GROUP_ENTITY | GROUP_RAGDOLL_CORE)
                                } else {
                                    (GROUP_RAGDOLL_MINOR, GROUP_WORLD | GROUP_ENTITY)
                                }
                            }
                            SharedRagdollTier::Medium | SharedRagdollTier::High => (
                                if is_core_stack_part(b.part_index) {
                                    GROUP_RAGDOLL_CORE
                                } else {
                                    GROUP_RAGDOLL_MINOR
                                },
                                GROUP_WORLD | GROUP_ENTITY | GROUP_RAGDOLL_CORE | GROUP_RAGDOLL_MINOR,
                            ),
                        };
                        sw.world.add_rigid_body(body, group, mask);
                    }
                }
                for (ci, child_spec) in spec.iter().enumerate() {
                    let Some(child) = child_spec else { continue };
                    let (Some(parent_part), Some(js)) = (child.parent, child.joint_spec.as_ref()) else {
                        continue;
                    };
                    let (Some(child_body_idx), Some(parent_body_idx)) = (
                        body_index_by_part[ci],
                        body_index_by_part[parent_part],
                    ) else {
                        continue;
                    };
                    let (Some(child_body), Some(parent_body)) = (
                        bodies[child_body_idx].bullet_body.as_ref(),
                        bodies[parent_body_idx].bullet_body.as_ref(),
                    ) else {
                        continue;
                    };
                    let parent_spec = spec[parent_part].as_ref();
                    let parent_delta_rot = parent_spec.map(|ps| ps.anim_delta_rot).unwrap_or(Quat::IDENTITY);
                    let anchor_local_rh = child.bone_bind.w_axis.truncate();
                    let anchor_world_rh = origin_rel + world_yaw_rot * (anchor_local_rh * u2m);
                    let frame_world_a = inv_z(Mat4::from_rotation_translation(
                        (world_yaw_rot * parent_delta_rot * js.frame_rot).normalize(),
                        anchor_world_rh,
                    ));
                    let frame_world_b = inv_z(Mat4::from_rotation_translation(
                        (world_yaw_rot * child.anim_delta_rot * js.frame_rot).normalize(),
                        anchor_world_rh,
                    ));
                    let parent_t = parent_body.get_transform();
                    let child_t = child_body.get_transform();
                    if !parent_t.is_finite()
                        || parent_t.determinant().abs() <= 1e-8
                        || !child_t.is_finite()
                        || child_t.determinant().abs() <= 1e-8
                    {
                        continue;
                    }
                    let frame_a = parent_t.inverse() * frame_world_a;
                    let frame_b = child_t.inverse() * frame_world_b;

                    let constraint =
                        BulletConstraint::new_6dof_spring(parent_body, child_body, frame_a, frame_b, true);
                    if let Some(ref c) = constraint {
                        c.use_frame_offset(true);
                        let erp = (0.25 * p.joint_strength).clamp(0.1, 0.6);
                        let cfm = (0.02 / p.joint_strength.max(0.1)).clamp(0.002, 0.05);
                        for axis in 0..6 {
                            c.set_param(BT_CONSTRAINT_STOP_ERP, erp, axis);
                            c.set_param(BT_CONSTRAINT_STOP_CFM, cfm, axis);
                        }
                        c.set_linear_lower_limit(-0.0005, -0.0005, -0.0005);
                        c.set_linear_upper_limit(0.0005, 0.0005, 0.0005);
                        let (bullet_lo, bullet_hi) = map_rh_limits_to_inv_z(js.ang_lower, js.ang_upper);
                        c.set_angular_lower_limit(bullet_lo.x, bullet_lo.y, bullet_lo.z);
                        c.set_angular_upper_limit(bullet_hi.x, bullet_hi.y, bullet_hi.z);
                        for i in 0..6 {
                            c.enable_spring(i, false);
                        }
                        sw.world.add_constraint(c, true);
                    }
                    joints.push(RagdollJoint {
                        parent_part,
                        child_part: ci,
                        constraint,
                    });
                }
            }
        } else if let Some(ref w) = isolated_world {
            for b in &bodies {
                if let Some(ref body) = b.bullet_body {
                    let (group, mask) = if b.is_leg {
                        (GROUP_LEG, MASK_LEG)
                    } else {
                        (GROUP_BODY, MASK_BODY)
                    };
                    w.add_rigid_body(body, group, mask);
                }
            }
            for (ci, child_spec) in spec.iter().enumerate() {
                let Some(child) = child_spec else { continue };
                let (Some(parent_part), Some(js)) = (child.parent, child.joint_spec.as_ref()) else {
                    continue;
                };
                let (Some(child_body_idx), Some(parent_body_idx)) = (
                    body_index_by_part[ci],
                    body_index_by_part[parent_part],
                ) else {
                    continue;
                };
                let (Some(child_body), Some(parent_body)) = (
                    bodies[child_body_idx].bullet_body.as_ref(),
                    bodies[parent_body_idx].bullet_body.as_ref(),
                ) else {
                    continue;
                };

                let parent_spec = spec[parent_part].as_ref();
                let parent_delta_rot = parent_spec.map(|ps| ps.anim_delta_rot).unwrap_or(Quat::IDENTITY);
                let anchor_rh = child.bone_bind.w_axis.truncate();
                let frame_world_a = inv_z(Mat4::from_rotation_translation(
                    (parent_delta_rot * js.frame_rot).normalize(),
                    anchor_rh,
                ));
                let frame_world_b = inv_z(Mat4::from_rotation_translation(
                    (child.anim_delta_rot * js.frame_rot).normalize(),
                    anchor_rh,
                ));
                let parent_t = parent_body.get_transform();
                let child_t = child_body.get_transform();
                if !parent_t.is_finite()
                    || parent_t.determinant().abs() <= 1e-8
                    || !child_t.is_finite()
                    || child_t.determinant().abs() <= 1e-8
                {
                    continue;
                }
                let frame_a = parent_t.inverse() * frame_world_a;
                let frame_b = child_t.inverse() * frame_world_b;

                let constraint =
                    BulletConstraint::new_6dof_spring(parent_body, child_body, frame_a, frame_b, true);

                if let Some(ref c) = constraint {
                    c.use_frame_offset(true);
                    let erp = (0.25 * p.joint_strength).clamp(0.1, 0.6);
                    let cfm = (0.02 / p.joint_strength.max(0.1)).clamp(0.002, 0.05);
                    for axis in 0..6 {
                        c.set_param(BT_CONSTRAINT_STOP_ERP, erp, axis);
                        c.set_param(BT_CONSTRAINT_STOP_CFM, cfm, axis);
                    }
                    c.set_linear_lower_limit(-0.001, -0.001, -0.001);
                    c.set_linear_upper_limit(0.001, 0.001, 0.001);
                    let (bullet_lo, bullet_hi) = map_rh_limits_to_inv_z(js.ang_lower, js.ang_upper);
                    c.set_angular_lower_limit(bullet_lo.x, bullet_lo.y, bullet_lo.z);
                    c.set_angular_upper_limit(bullet_hi.x, bullet_hi.y, bullet_hi.z);
                    for i in 0..6 {
                        c.enable_spring(i, false);
                    }
                    w.add_constraint(c, true);
                }

                joints.push(RagdollJoint {
                    parent_part,
                    child_part: ci,
                    constraint,
                });
            }
        }

        // 8. 接管骨骼集合 = 实际成功创建 Bullet 刚体的驱动骨
        let mut ragdoll_bone_indices = std::collections::HashSet::new();
        for b in &bodies {
            if b.bullet_body.is_some() {
                ragdoll_bone_indices.insert(b.bone_index);
            }
        }

        // 9. 初速度 + 基于模型真实前方朝向的协同随机倾倒与肢体微扰
        let (side_rh, front_rh) = compute_model_basis_rh(bones, &matched);
        let front_lh = Vec3::new(front_rh.x, 0.0, -front_rh.z).normalize_or_zero();
        let side_lh = Vec3::new(side_rh.x, 0.0, -side_rh.z).normalize_or_zero();
        let base_vel = if p.random_seed != 0 {
            let (fall_dir, _) = resolve_corpse_fall_direction(p.random_seed, front_lh, side_lh);
            let horiz_sq = p.initial_velocity.x * p.initial_velocity.x
                + p.initial_velocity.z * p.initial_velocity.z;
            let moderate_limit = 3.5 / p.unit_to_m.max(1e-6);
            if fall_dir.dot(front_lh) > -0.25 && horiz_sq <= moderate_limit * moderate_limit {
                // 轻度受击击退不再压倒前扑/侧倒的随机倾覆方向；竖直坠落速度完整保留
                Vec3::new(
                    p.initial_velocity.x * 0.25,
                    p.initial_velocity.y,
                    p.initial_velocity.z * 0.25,
                )
            } else {
                p.initial_velocity
            }
        } else {
            p.initial_velocity
        };
        for b in &bodies {
            if let Some(ref body) = b.bullet_body {
                let (rand_lin, rand_ang) = compute_random_part_impulse(
                    b.part_index,
                    p.random_seed,
                    p.unit_to_m,
                    front_lh,
                    side_lh,
                );
                let local_v = base_vel + rand_lin;
                let v = if is_shared {
                    local_dir_lh_to_world_lh(local_v, yaw_radians, u2m)
                } else {
                    local_v
                };
                body.set_linear_velocity(v.x, v.y, v.z);
                if rand_ang.length_squared() > 0.0 {
                    let ang = if is_shared {
                        local_dir_lh_to_world_lh(rand_ang, yaw_radians, 1.0)
                    } else {
                        rand_ang
                    };
                    body.set_angular_velocity(ang.x, ang.y, ang.z);
                }
            }
        }

        log::info!(
            "[Ragdoll] 构建({}): {} 刚体 / {} 关节 / 身高 {:.1}u ({:.2}m)",
            if is_shared { "共享世界" } else { "独立世界" },
            bodies.len(),
            joints.len(),
            bbox_height,
            height_m,
        );

        Some(Self {
            world: isolated_world,
            shared_world: shared_world_arc,
            bodies,
            body_index_by_part,
            joints,
            ground,
            ground_shape,
            ground_y: p.ground_local_y,
            origin_rel,
            yaw_radians,
            params: p,
            ragdoll_bone_indices,
            fps: 60.0,
            max_substeps: 5,
            shared_min_world_y,
            frozen: false,
        })
    }

    /// 设置冻结状态；冻结后未唤醒时 step() 直接短路沿用上一帧骨骼矩阵。
    pub fn set_frozen(&mut self, frozen: bool) {
        self.frozen = frozen;
    }

    pub fn is_frozen(&self) -> bool {
        self.frozen
    }

    /// 步进 + 回写骨骼（每帧调用，在 update_node_animation(false) 之前）
    pub fn step(&mut self, bones: &mut BoneManager, delta_time: f32) {
        if self.frozen {
            if self.shared_world.is_some() && self.is_shared_woken() {
                self.frozen = false;
            } else {
                return;
            }
        }
        let unit_to_m = if self.params.unit_to_m.is_finite() && self.params.unit_to_m > 1e-6 {
            self.params.unit_to_m
        } else {
            UNIT_TO_M
        };

        if let Some(ref w) = self.world {
            let dt = if delta_time.is_finite() {
                delta_time.clamp(0.001, 0.1)
            } else {
                0.016
            };
            let fixed_dt = 1.0 / self.fps.max(1.0);
            w.step(dt, self.max_substeps.max(1), fixed_dt);
        }

        let is_shared = self.shared_world.is_some();
        let max_lin = if is_shared { 22.0 } else { 20.0 / unit_to_m };
        let max_ang = 25.0;
        let (max_lin_sq, max_ang_sq) = (max_lin * max_lin, max_ang * max_ang);
        let settle_lin_sq = if is_shared { 0.002 } else { 0.08 };
        let damp_lin_sq = if is_shared { 0.04 } else { 1.2 };

        for b in &self.bodies {
            if let Some(ref body) = b.bullet_body {
                let mut v = body.get_linear_velocity();
                let sq = v.length_squared();
                if !v.is_finite() {
                    v = Vec3::ZERO;
                    body.set_linear_velocity(0.0, 0.0, 0.0);
                } else if sq > max_lin_sq {
                    v *= max_lin / sq.sqrt();
                    body.set_linear_velocity(v.x, v.y, v.z);
                }
                let mut w = body.get_angular_velocity();
                let w_sq = w.length_squared();
                if !w.is_finite() {
                    w = Vec3::ZERO;
                    body.set_angular_velocity(0.0, 0.0, 0.0);
                } else if w_sq > max_ang_sq {
                    w *= max_ang / w_sq.sqrt();
                    body.set_angular_velocity(w.x, w.y, w.z);
                }

                // 倒地静置防微抖：直接复用上面已更新的局部变量 v，省去重复 FFI 往返
                let v_sq = v.length_squared();
                let cur_w_sq = w.length_squared();
                if v.is_finite() && cur_w_sq.is_finite() {
                    if v_sq < settle_lin_sq && cur_w_sq < 0.06 {
                        body.set_linear_velocity(0.0, 0.0, 0.0);
                        body.set_angular_velocity(0.0, 0.0, 0.0);
                    } else if v_sq < damp_lin_sq && cur_w_sq < 1.0 {
                        body.set_linear_velocity(v.x * 0.85, v.y * 0.85, v.z * 0.85);
                        body.set_angular_velocity(w.x * 0.85, w.y * 0.85, w.z * 0.85);
                    }
                }
            }
        }

        // 逃逸兜底（使用构造时缓存的世界底界，避免每帧对 SHARED_WORLD 加锁）
        let rescue_y = if is_shared {
            self.shared_min_world_y - 4.0
        } else {
            self.ground_y - 1.5 / unit_to_m
        };
        // 任意单段出现 NaN 或越界时整具尸体协同复位清速，避免只瞬移一段扯爆 6DOF 约束；
        // 共享世界水平距离相对 origin_rel 计算，避免远离世界原点被误判越界。
        let mut any_invalid = false;
        for b in &self.bodies {
            let Some(ref body) = b.bullet_body else { continue };
            let t = body.get_transform();
            let pos = t.w_axis.truncate();
            let out_of_bounds = if is_shared {
                pos.y < rescue_y
                    || (pos.x - self.origin_rel.x).abs() > 2048.0
                    || (pos.z + self.origin_rel.z).abs() > 2048.0
            } else {
                pos.y < rescue_y || pos.x.abs() > 700.0 || pos.z.abs() > 700.0
            };
            if !t.is_finite() || !pos.is_finite() || out_of_bounds {
                any_invalid = true;
                break;
            }
        }
        if any_invalid {
            for b in &self.bodies {
                if let Some(ref body) = b.bullet_body {
                    body.set_transform(b.initial_transform);
                    body.set_linear_velocity(0.0, 0.0, 0.0);
                    body.set_angular_velocity(0.0, 0.0, 0.0);
                }
            }
        } else if !is_shared {
            for b in &self.bodies {
                let Some(ref body) = b.bullet_body else { continue };
                let t = body.get_transform();
                let pos = t.w_axis.truncate();
                if pos.y < self.ground_y - 3.0 {
                    // 独立世界额外防穿地钳制：极端高速/关节反弹时兜底拉回地板上方
                    let mut fixed = t;
                    fixed.w_axis.y = self.ground_y + 0.25;
                    body.set_transform(fixed);
                    let v = body.get_linear_velocity();
                    if v.y < 0.0 {
                        body.set_linear_velocity(v.x * 0.5, 0.0, v.z * 0.5);
                    }
                }
            }
        }

        // 回写：刚体 → 骨骼全局矩阵（父段先于子段，BODY_PARTS 顺序保证）
        for b in &self.bodies {
            if let Some(ref body) = b.bullet_body {
                let t = body.get_transform();
                if !t.is_finite() {
                    continue;
                }
                let local_lh = if is_shared {
                    world_lh_to_local_lh(t, self.origin_rel, self.yaw_radians, unit_to_m)
                } else {
                    t
                };
                let bone_left = local_lh * b.bone_offset;
                let bone_right = inv_z(bone_left);
                if bone_right.is_finite() {
                    bones.set_global_transform_physics(b.bone_index, bone_right);
                }
            }
        }
        // 从属骨（D骨/足先EX/手指/饰品）跟随新姿势
        bones.update_non_physics_children(&self.ragdoll_bone_indices);
    }

    /// 更新地面高度（模型局部单位，仅独立世界模式使用）
    pub fn ground_y(&self) -> f32 {
        self.ground_y
    }

    pub fn set_ground_y(&mut self, y: f32) {
        if self.shared_world.is_some() || (y - self.ground_y).abs() < 1e-4 {
            return;
        }
        self.ground_y = y;
        if let (Some(ref w), Some(ref g)) = (&self.world, &self.ground) {
            let mut t = g.get_transform();
            t.w_axis.y = y - ISOLATED_GROUND_HALF_Y;
            g.set_transform(t);
            w.refresh_rigid_body(g);
        }
    }

    pub fn params(&self) -> &RagdollParams {
        &self.params
    }

    /// 获取布娃娃当前身体中心点（优先骨盆 pelvis，其次胸部；右手模型局部坐标）
    pub fn center_local_pos(&self) -> Option<Vec3> {
        let pick = self
            .body_index_by_part[spec::PELVIS]
            .or(self.body_index_by_part[spec::CHEST])
            .and_then(|idx| self.bodies.get(idx))
            .or_else(|| self.bodies.first())?;
        let body = pick.bullet_body.as_ref()?;
        let pos_lh = body.get_position();
        if !pos_lh.is_finite() {
            return None;
        }
        if self.shared_world.is_some() {
            let u2m = if self.params.unit_to_m.is_finite() && self.params.unit_to_m > 1e-6 {
                self.params.unit_to_m
            } else {
                UNIT_TO_M
            };
            let world_rh = Vec3::new(pos_lh.x, pos_lh.y, -pos_lh.z);
            let local_rh = Quat::from_rotation_y(self.yaw_radians) * ((world_rh - self.origin_rel) / u2m);
            Some(local_rh)
        } else {
            Some(Vec3::new(pos_lh.x, pos_lh.y, -pos_lh.z))
        }
    }

    /// 接管骨骼索引集合（BoneSet 持久跳过用）
    pub fn ragdoll_bone_indices(&self) -> &std::collections::HashSet<usize> {
        &self.ragdoll_bone_indices
    }

    /// 检查所有刚体是否均已静止落定，供管理器提前休眠冻结以节省多尸体场景 CPU
    pub fn is_settled(&self) -> bool {
        let lin_sq_thresh = if self.shared_world.is_some() { 0.002 } else { 0.04 };
        for b in &self.bodies {
            let Some(ref body) = b.bullet_body else {
                continue;
            };
            let v = body.get_linear_velocity();
            let w = body.get_angular_velocity();
            if !v.is_finite() || !w.is_finite() {
                continue;
            }
            if v.length_squared() >= lin_sq_thresh || w.length_squared() >= 0.04 {
                return false;
            }
        }
        true
    }

    /// 导出 16 段刚体对应的模型局部右手骨骼位姿（px, py, pz, qx, qy, qz, qw）及有效位掩码，
    /// 供多人联机单端权威布娃娃同步使用（对端无需关心本地是否为共享物理世界）。
    pub fn snapshot_body_poses(&self) -> (u32, [(f32, f32, f32, f32, f32, f32, f32); BODY_COUNT]) {
        let mut mask = 0u32;
        let mut out = [(0.0f32, 0.0f32, 0.0f32, 0.0f32, 0.0f32, 0.0f32, 1.0f32); BODY_COUNT];
        let is_shared = self.shared_world.is_some();
        let unit_to_m = if self.params.unit_to_m.is_finite() && self.params.unit_to_m > 1e-6 {
            self.params.unit_to_m
        } else {
            UNIT_TO_M
        };
        for b in &self.bodies {
            if b.part_index >= BODY_COUNT {
                continue;
            }
            let Some(ref body) = b.bullet_body else {
                continue;
            };
            let t = body.get_transform();
            if !t.is_finite() {
                continue;
            }
            let local_lh = if is_shared {
                world_lh_to_local_lh(t, self.origin_rel, self.yaw_radians, unit_to_m)
            } else {
                t
            };
            let bone_left = local_lh * b.bone_offset;
            let bone_right = inv_z(bone_left);
            if !bone_right.is_finite() {
                continue;
            }
            let (_scale, rot, pos) = bone_right.to_scale_rotation_translation();
            if !pos.is_finite() || !rot.is_finite() {
                continue;
            }
            let q = rot.normalize();
            out[b.part_index] = (pos.x, pos.y, pos.z, q.x, q.y, q.z, q.w);
            mask |= 1u32 << b.part_index;
        }
        (mask, out)
    }

    /// 调试信息（JSON）
    pub fn debug_info(&self) -> String {
        let bodies: Vec<String> = self
            .bodies
            .iter()
            .map(|b| {
                let pos = b
                    .bullet_body
                    .as_ref()
                    .map(|bb| bb.get_position())
                    .unwrap_or(Vec3::ZERO);
                format!(
                    r#"{{"part": {}, "bone": {}, "mass": {:.2}, "pos": [{:.2},{:.2},{:.2}]}}"#,
                    b.part_index, b.bone_index, b.mass_kg, pos.x, pos.y, pos.z
                )
            })
            .collect();
        format!(
            r#"{{"active": true, "bodies": {}, "joints": {}, "ground_y": {:.2}, "detail": [{}]}}"#,
            self.bodies.len(),
            self.joints.len(),
            self.ground_y,
            bodies.join(",")
        )
    }
}

impl Drop for MmdRagdoll {
    fn drop(&mut self) {
        // Bullet3 要求：先从世界移除，再释放对象（与 MMDPhysics::drop 同约定）
        if let Some(ref sw_arc) = self.shared_world {
            if let Ok(sw) = sw_arc.lock() {
                for j in &self.joints {
                    if let Some(ref c) = j.constraint {
                        sw.world.remove_constraint(c);
                    }
                }
                for b in &self.bodies {
                    if let Some(ref body) = b.bullet_body {
                        sw.world.remove_rigid_body(body);
                    }
                }
            }
        } else if let Some(ref w) = self.world {
            for j in &self.joints {
                if let Some(ref c) = j.constraint {
                    w.remove_constraint(c);
                }
            }
            for b in &self.bodies {
                if let Some(ref body) = b.bullet_body {
                    w.remove_rigid_body(body);
                }
            }
            if let Some(ref g) = self.ground {
                w.remove_rigid_body(g);
            }
        }
    }
}
