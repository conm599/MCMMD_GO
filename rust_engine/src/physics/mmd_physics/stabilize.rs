use glam::{Mat4, Quat, Vec3};

use super::MMDPhysics;
use crate::physics::config::PhysicsConfig;
use crate::physics::mmd_rigid_body::PhysicsMode;

impl MMDPhysics {
    /// 清零所有动态刚体的线速度、角速度、受力与残余惯性状态（进入布娃娃瞬间防止站立惯性甩爆裙摆）。
    pub fn clear_dynamic_velocities(&mut self) {
        for rb in &self.rigid_bodies {
            if rb.physics_mode == PhysicsMode::FollowBone {
                continue;
            }
            if let Some(ref body) = rb.bullet_body {
                body.set_linear_velocity(0.0, 0.0, 0.0);
                body.set_angular_velocity(0.0, 0.0, 0.0);
                body.clear_forces();
            }
        }
        self.prev_model_position = None;
        self.last_world_speed_sq = 0.0;
        self.last_max_kin_delta_sq = 0.0;
        self.last_max_dyn_lin_sq = 0.0;
        self.last_max_dyn_ang_sq = 0.0;
        self.last_collision_pushed = false;
    }

    pub(super) fn clamp_velocities_and_update_idle(&mut self, dt: f32, config: &PhysicsConfig) {
        if self.re_settle_grace_seconds > 0.0 {
            self.re_settle_grace_seconds = (self.re_settle_grace_seconds - dt).max(0.0);
        }
        // 速度钳制与时间归一化静止消抖
        let max_lin = if config.max_linear_velocity.is_finite() && config.max_linear_velocity > 0.0
        {
            config.max_linear_velocity
        } else {
            20.0
        };
        let max_ang = if config.max_angular_velocity.is_finite() && config.max_angular_velocity > 0.0
        {
            config.max_angular_velocity
        } else {
            20.0
        };
        let max_lin_sq = max_lin * max_lin;
        let max_ang_sq = max_ang * max_ang;
        let is_low_motion = config.idle_stabilize_enabled
            && self.last_world_speed_sq < 0.002
            && self.last_max_kin_delta_sq < 0.0004;

        let mut max_dyn_lin_sq = 0.0_f32;
        let mut max_dyn_ang_sq = 0.0_f32;

        for rb_data in &self.rigid_bodies {
            if rb_data.physics_mode == PhysicsMode::FollowBone {
                continue;
            }
            if let Some(ref body) = rb_data.bullet_body {
                let mut lin_vel = body.get_linear_velocity();
                let mut lin_sq = lin_vel.length_squared();
                if !lin_vel.is_finite() {
                    lin_vel = Vec3::ZERO;
                    lin_sq = 0.0;
                    body.set_linear_velocity(0.0, 0.0, 0.0);
                } else if lin_sq > max_lin_sq {
                    lin_vel *= max_lin / lin_sq.sqrt();
                    lin_sq = max_lin_sq;
                    body.set_linear_velocity(lin_vel.x, lin_vel.y, lin_vel.z);
                }

                let mut ang_vel = body.get_angular_velocity();
                let mut ang_sq = ang_vel.length_squared();
                if !ang_vel.is_finite() {
                    ang_vel = Vec3::ZERO;
                    ang_sq = 0.0;
                    body.set_angular_velocity(0.0, 0.0, 0.0);
                } else if ang_sq > max_ang_sq {
                    ang_vel *= max_ang / ang_sq.sqrt();
                    ang_sq = max_ang_sq;
                    body.set_angular_velocity(ang_vel.x, ang_vel.y, ang_vel.z);
                }

                if is_low_motion && self.re_settle_grace_seconds <= 0.0 {
                    // 静止或轻呼吸待机下抑制 6DOF 约束 ERP 残余微抖；衰减系数按 dt 归一化到 60Hz 基准
                    let (zero_lin_sq, zero_ang_sq, damp_lin_sq, damp_ang_sq, base_damp) =
                        if config.soft_solver_enabled {
                            (0.045, 0.035, 0.85, 0.65, 0.65_f32)
                        } else {
                            (0.025, 0.020, 0.64, 0.49, 0.72_f32)
                        };
                    let damp_factor = base_damp.powf((dt * 60.0).clamp(0.25, 3.0));
                    if lin_sq < zero_lin_sq && ang_sq < zero_ang_sq {
                        lin_vel = Vec3::ZERO;
                        ang_vel = Vec3::ZERO;
                        lin_sq = 0.0;
                        ang_sq = 0.0;
                        body.set_linear_velocity(0.0, 0.0, 0.0);
                        body.set_angular_velocity(0.0, 0.0, 0.0);
                    } else if lin_sq < damp_lin_sq && ang_sq < damp_ang_sq {
                        lin_vel *= damp_factor;
                        ang_vel *= damp_factor;
                        lin_sq *= damp_factor * damp_factor;
                        ang_sq *= damp_factor * damp_factor;
                        body.set_linear_velocity(lin_vel.x, lin_vel.y, lin_vel.z);
                        body.set_angular_velocity(ang_vel.x, ang_vel.y, ang_vel.z);
                    }
                }

                if lin_sq > max_dyn_lin_sq {
                    max_dyn_lin_sq = lin_sq;
                }
                if ang_sq > max_dyn_ang_sq {
                    max_dyn_ang_sq = ang_sq;
                }
            }
        }

        self.last_max_dyn_lin_sq = max_dyn_lin_sq;
        self.last_max_dyn_ang_sq = max_dyn_ang_sq;
        self.update_idle_settled_counter(dt, config);
    }

    fn update_idle_settled_counter(&mut self, dt: f32, config: &PhysicsConfig) {
        if config.idle_stabilize_enabled
            && !self.last_collision_pushed
            && self.last_world_speed_sq < 0.002
            && self.last_max_kin_delta_sq < 0.000025
            && self.last_max_dyn_lin_sq < 0.04
            && self.last_max_dyn_ang_sq < 0.03
        {
            self.idle_settled_seconds = (self.idle_settled_seconds + dt).min(10.0);
        } else {
            self.idle_settled_seconds = 0.0;
        }
    }
}

pub(super) fn interpolate_bone_transforms_subset(
    prev: &[Mat4],
    curr: &[Mat4],
    indices: &[usize],
    alpha: f32,
    out: &mut [Mat4],
) {
    let len = prev.len().min(curr.len()).min(out.len());
    if indices.is_empty() {
        interpolate_bone_transforms(prev, curr, alpha, out);
        return;
    }
    for &i in indices {
        if i >= len {
            continue;
        }
        let a = prev[i];
        let b = curr[i];
        if !a.is_finite() || !b.is_finite() {
            out[i] = b;
            continue;
        }
        let pos_a = a.w_axis.truncate();
        let pos_b = b.w_axis.truncate();
        let rot_a = Quat::from_mat4(&a);
        let rot_b = Quat::from_mat4(&b);
        if (pos_b - pos_a).length_squared() < 1e-8 && rot_a.dot(rot_b).abs() > 0.99999 {
            out[i] = b;
        } else {
            let pos = pos_a.lerp(pos_b, alpha);
            let rot = rot_a.slerp(rot_b, alpha);
            out[i] = Mat4::from_rotation_translation(rot, pos);
        }
    }
}

fn interpolate_bone_transforms(prev: &[Mat4], curr: &[Mat4], alpha: f32, out: &mut [Mat4]) {
    let len = prev.len().min(curr.len()).min(out.len());
    for i in 0..len {
        let a = prev[i];
        let b = curr[i];
        if !a.is_finite() || !b.is_finite() {
            out[i] = b;
            continue;
        }
        let pos_a = a.w_axis.truncate();
        let pos_b = b.w_axis.truncate();
        let rot_a = Quat::from_mat4(&a);
        let rot_b = Quat::from_mat4(&b);
        if (pos_b - pos_a).length_squared() < 1e-8 && rot_a.dot(rot_b).abs() > 0.99999 {
            out[i] = b;
        } else {
            let pos = pos_a.lerp(pos_b, alpha);
            let rot = rot_a.slerp(rot_b, alpha);
            out[i] = Mat4::from_rotation_translation(rot, pos);
        }
    }
}

#[inline]
pub(super) fn max_dynamic_bone_stretch(rest_len: f32, ragdoll_active: bool) -> f32 {
    let safe_rest = if rest_len.is_finite() && rest_len > 0.0 {
        rest_len
    } else {
        0.0
    };
    if ragdoll_active {
        (safe_rest * 0.25).max(0.75)
    } else {
        (safe_rest * 0.50).max(1.60)
    }
}

#[inline]
pub(super) fn clamp_dynamic_bone_stretch(bone_right: &mut Mat4, anchor_rh: Vec3, max_stretch: f32) -> bool {
    if !bone_right.is_finite() || !anchor_rh.is_finite() || !max_stretch.is_finite() || max_stretch <= 0.0 {
        return false;
    }
    let pos = bone_right.w_axis.truncate();
    let offset = pos - anchor_rh;
    let dist_sq = offset.length_squared();
    if dist_sq <= max_stretch * max_stretch {
        return false;
    }
    let dist = dist_sq.sqrt();
    if dist > 1e-6 {
        bone_right.w_axis = (anchor_rh + offset * (max_stretch / dist)).extend(1.0);
        true
    } else {
        false
    }
}

#[inline]
pub(super) fn compute_substeps_with_hysteresis(dt: f32, safe_fps: f32, max_substeps: i32) -> i32 {
    let ratio = dt * safe_fps;
    ((ratio - 0.15).ceil() as i32).clamp(1, max_substeps.max(1))
}

#[inline]
pub(super) fn normalize_kin_delta_sq_to_60hz(raw_delta_sq: f32, dt: f32) -> f32 {
    let dt_scale = (dt * 60.0).clamp(0.25, 4.0);
    raw_delta_sq / (dt_scale * dt_scale)
}

#[inline]
pub(super) fn is_micro_delta(a: &Mat4, b: &Mat4, dt: f32) -> bool {
    let scale = (dt * 60.0).clamp(0.25, 2.0);
    let max_pos = 0.003 * scale;
    let pos_diff_sq = (a.w_axis.truncate() - b.w_axis.truncate()).length_squared();
    if pos_diff_sq > max_pos * max_pos {
        return false;
    }
    let qa = Quat::from_mat4(a);
    let qb = Quat::from_mat4(b);
    let dot = qa.dot(qb).abs().clamp(0.0, 1.0);
    let max_angle = 0.0055 * scale;
    let min_dot = 1.0 - 0.5 * max_angle * max_angle;
    dot > min_dot
}
