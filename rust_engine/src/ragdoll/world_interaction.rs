//! 布娃娃与共享物理世界的交互、爆炸/流体冲量及坐标换算

use glam::{Mat4, Quat, Vec3};

use crate::physics::bullet_ffi::{ACTIVE_TAG, ISLAND_SLEEPING};
use crate::physics::inv_z;

use super::spec::{self, UNIT_TO_M};
use super::MmdRagdoll;

pub(super) fn local_dir_lh_to_world_lh(dir_lh: Vec3, yaw_radians: f32, unit_to_m: f32) -> Vec3 {
    let dir_rh = Vec3::new(dir_lh.x, dir_lh.y, -dir_lh.z);
    let world_rh = Quat::from_rotation_y(-yaw_radians) * (dir_rh * unit_to_m);
    Vec3::new(world_rh.x, world_rh.y, -world_rh.z)
}

pub(super) fn world_lh_to_local_lh(world_lh: Mat4, origin_rel_rh: Vec3, yaw_radians: f32, unit_to_m: f32) -> Mat4 {
    let m2u = 1.0 / unit_to_m.max(1e-6);
    let world_rh = inv_z(world_lh);
    let world_pos_rh = world_rh.w_axis.truncate();
    let world_rot_rh = Quat::from_mat4(&world_rh).normalize();
    let inv_yaw = Quat::from_rotation_y(yaw_radians);
    let local_pos_rh = inv_yaw * ((world_pos_rh - origin_rel_rh) * m2u);
    let local_rot_rh = (inv_yaw * world_rot_rh).normalize();
    inv_z(Mat4::from_rotation_translation(local_rot_rh, local_pos_rh))
}


impl MmdRagdoll {
    /// 冻结或唤醒共享世界里的刚体休眠状态
    pub fn set_shared_frozen(&self, frozen: bool) {
        if self.shared_world.is_none() {
            return;
        }
        for b in &self.bodies {
            if let Some(ref body) = b.bullet_body {
                if frozen {
                    body.set_linear_velocity(0.0, 0.0, 0.0);
                    body.set_angular_velocity(0.0, 0.0, 0.0);
                    body.force_activation_state(ISLAND_SLEEPING);
                } else {
                    body.force_activation_state(ACTIVE_TAG);
                }
            }
        }
    }

    /// 检测共享世界里冻结尸体是否被外部碰撞/水流/爆炸意外唤醒
    pub fn is_shared_woken(&self) -> bool {
        if self.shared_world.is_none() {
            return false;
        }
        for b in &self.bodies {
            if let Some(ref body) = b.bullet_body {
                let v = body.get_linear_velocity();
                let w = body.get_angular_velocity();
                if v.is_finite() && w.is_finite()
                    && (v.length_squared() > 0.03 || w.length_squared() > 0.05)
                {
                    return true;
                }
            }
        }
        false
    }

    /// 导出当前布娃娃各刚体的相对世界坐标（[part_index, wx, wy, wz, ...]，右手米制）
    pub fn probe_world_bodies(&self, out_flat: &mut [f32]) -> usize {
        let u2m = if self.params.unit_to_m.is_finite() && self.params.unit_to_m > 1e-6 {
            self.params.unit_to_m
        } else {
            UNIT_TO_M
        };
        let is_shared = self.shared_world.is_some();
        let yaw_rot = Quat::from_rotation_y(-self.yaw_radians);
        let mut count = 0usize;
        for b in &self.bodies {
            if (count + 1) * 4 > out_flat.len() {
                break;
            }
            let Some(ref body) = b.bullet_body else {
                continue;
            };
            let pos_lh = body.get_position();
            if !pos_lh.is_finite() {
                continue;
            }
            let pos_rh = if is_shared {
                Vec3::new(pos_lh.x, pos_lh.y, -pos_lh.z)
            } else {
                let local_rh = Vec3::new(pos_lh.x, pos_lh.y, -pos_lh.z);
                self.origin_rel + yaw_rot * (local_rh * u2m)
            };
            let base = count * 4;
            out_flat[base] = b.part_index as f32;
            out_flat[base + 1] = pos_rh.x;
            out_flat[base + 2] = pos_rh.y;
            out_flat[base + 3] = pos_rh.z;
            count += 1;
        }
        count
    }

    /// 批量施加水体浮力/推力/阻尼速度增量（每条 4 float: [part_index, dvx, dvy, dvz] 右手世界 m/s）
    pub fn apply_world_body_impulses(&mut self, impulses_flat: &[f32]) {
        if self.shared_world.is_none() {
            return;
        }
        for chunk in impulses_flat.chunks_exact(4) {
            let part_idx = chunk[0].round() as usize;
            let (dvx, dvy, dvz) = (chunk[1], chunk[2], -chunk[3]);
            if !dvx.is_finite() || !dvy.is_finite() || !dvz.is_finite() {
                continue;
            }
            let Some(Some(body_idx)) = self.body_index_by_part.get(part_idx).copied() else {
                continue;
            };
            let Some(ref body) = self.bodies[body_idx].bullet_body else {
                continue;
            };
            if dvx * dvx + dvy * dvy + dvz * dvz > 1e-6 {
                body.force_activation_state(ACTIVE_TAG);
            }
            let v = body.get_linear_velocity();
            if v.is_finite() {
                let nv = Vec3::new(v.x + dvx, v.y + dvy, v.z + dvz);
                if !nv.is_finite() {
                    continue;
                }
                let max_v = 18.0;
                let len = nv.length();
                let clamped = if !len.is_finite() {
                    Vec3::ZERO
                } else if len > max_v {
                    nv * (max_v / len)
                } else {
                    nv
                };
                body.set_linear_velocity(clamped.x, clamped.y, clamped.z);
            }
        }
    }

    /// 施加世界空间爆炸冲击（相对锚点右手坐标 cx/cy/cz, 半径 radius, 档位 tier）
    pub fn apply_world_explosion(&mut self, cx: f32, cy: f32, cz: f32, radius: f32, tier: i32) {
        if self.shared_world.is_none()
            || !cx.is_finite()
            || !cy.is_finite()
            || !cz.is_finite()
            || !radius.is_finite()
            || radius <= 0.0
        {
            return;
        }
        let center_lh = Vec3::new(cx, cy, -cz);
        let tier_scale = match tier {
            0 => 0.0f32,
            2 => 1.0f32,
            _ => 0.5f32,
        };
        let max_range = radius * (2.0 + tier_scale) + 3.0;
        let base_speed = (8.5 + radius * 2.4).min(24.0);
        let up_boost = (3.8 + radius * 0.95).min(11.0);

        for b in &self.bodies {
            let Some(ref body) = b.bullet_body else {
                continue;
            };
            let pos = body.get_position();
            if !pos.is_finite() {
                continue;
            }
            let diff = pos - center_lh;
            let dist = diff.length();
            if dist >= max_range {
                continue;
            }
            let falloff = (1.0 - dist / max_range).clamp(0.0, 1.0);
            let dir = if dist > 0.05 {
                diff / dist
            } else {
                Vec3::Y
            };
            // 各部位略微不同的微扰让爆炸抛飞呈翻滚散开状
            let part_factor = 0.85 + ((b.part_index % 5) as f32) * 0.08;
            let impulse_v = Vec3::new(
                dir.x * base_speed * falloff * part_factor,
                (dir.y.max(0.15) * base_speed * 0.7 + up_boost) * falloff * part_factor,
                dir.z * base_speed * falloff * part_factor,
            );
            body.force_activation_state(ACTIVE_TAG);
            let cur_v = body.get_linear_velocity();
            let next_v = if cur_v.is_finite() { cur_v + impulse_v } else { impulse_v };
            if !next_v.is_finite() {
                continue;
            }
            let len = next_v.length();
            let capped = if !len.is_finite() {
                Vec3::ZERO
            } else if len > 24.0 {
                next_v * (24.0 / len)
            } else {
                next_v
            };
            body.set_linear_velocity(capped.x, capped.y, capped.z);

            let spin = Vec3::new(
                ((b.part_index as f32 * 1.7).sin()) * 8.0 * falloff,
                ((b.part_index as f32 * 2.3).cos()) * 6.0 * falloff,
                ((b.part_index as f32 * 3.1).sin()) * 8.0 * falloff,
            );
            let cur_w = body.get_angular_velocity();
            let next_w = if cur_w.is_finite() { cur_w + spin } else { spin };
            body.set_angular_velocity(next_w.x, next_w.y, next_w.z);
        }
    }

    /// 施加速度增量（模型局部 Bullet 空间，单位/秒）
    pub fn apply_velocity_delta(&mut self, delta: Vec3, upper_body_only: bool) {
        if !delta.is_finite() {
            return;
        }
        let u2m = if self.params.unit_to_m.is_finite() && self.params.unit_to_m > 1e-6 {
            self.params.unit_to_m
        } else {
            UNIT_TO_M
        };
        let world_delta = if self.shared_world.is_some() {
            local_dir_lh_to_world_lh(delta, self.yaw_radians, u2m)
        } else {
            delta
        };
        for b in &self.bodies {
            if upper_body_only && b.part_index > spec::UPPER_BODY_MAX_PART {
                continue;
            }
            if let Some(ref body) = b.bullet_body {
                if self.shared_world.is_some() {
                    body.force_activation_state(ACTIVE_TAG);
                }
                let v = body.get_linear_velocity();
                if v.is_finite() {
                    body.set_linear_velocity(
                        v.x + world_delta.x,
                        v.y + world_delta.y,
                        v.z + world_delta.z,
                    );
                }
            }
        }
    }
}
