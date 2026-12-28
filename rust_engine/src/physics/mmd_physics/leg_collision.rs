use glam::{Mat3, Mat4, Quat, Vec3};

use super::{resolve_hierarchical_bone_origin, MMDPhysics};
use crate::physics::config::PhysicsConfig;
use crate::physics::inv_z;
use crate::physics::mmd_rigid_body::PhysicsMode;

impl MMDPhysics {
    /// 衣物/裙摆防腿穿模：
    /// - 骑乘且双腿坐平（`riding_proxy_active == true`）时由 Bullet 原生 `BW_TAG_PROXY_LEG` 联合求解，这里直接跳过避免硬瞬移拉锯抖动；
    /// - 非骑乘状态完整保留原版拓扑序铰链防穿模投影（覆盖大腿+小腿+脚掌共 6 条胶囊，含外向引导与非弹性消速）。
    pub(super) fn resolve_leg_cloth_collisions(
        &mut self,
        bone_transforms: &[Mat4],
        bone_manager: &crate::skeleton::BoneManager,
        config: &PhysicsConfig,
    ) {
        self.last_collision_pushed = false;
        if !config.cloth_leg_collision_enabled || self.riding_proxy_active || self.ragdoll_active {
            return;
        }

        let mut capsules: [Option<(Vec3, Vec3, f32)>; 6] = [None; 6];
        let mut cap_count = 0usize;
        for chain in self.leg_chains.iter().flatten() {
            let (Some(hip_mat), Some(knee_mat)) =
                (bone_transforms.get(chain.0), bone_transforms.get(chain.1))
            else {
                continue;
            };
            if !hip_mat.is_finite() || !knee_mat.is_finite() {
                continue;
            }
            let hip_rh = hip_mat.w_axis.truncate();
            let knee_rh = knee_mat.w_axis.truncate();
            let thigh_len = (knee_rh - hip_rh).length();
            if thigh_len < 0.2 {
                continue;
            }
            let leg_scale = (thigh_len / 4.2).clamp(0.4, 2.0);
            let hip_lh = Vec3::new(hip_rh.x, hip_rh.y, -hip_rh.z);
            let knee_lh = Vec3::new(knee_rh.x, knee_rh.y, -knee_rh.z);
            if cap_count < capsules.len() {
                capsules[cap_count] = Some((hip_lh, knee_lh, 0.82 * leg_scale));
                cap_count += 1;
            }

            if let Some(ankle_idx) = chain.2 {
                if let Some(ankle_mat) = bone_transforms.get(ankle_idx) {
                    if ankle_mat.is_finite() {
                        let ankle_rh = ankle_mat.w_axis.truncate();
                        let ankle_lh = Vec3::new(ankle_rh.x, ankle_rh.y, -ankle_rh.z);
                        if (ankle_lh - knee_lh).length_squared() > 0.04 && cap_count < capsules.len()
                        {
                            capsules[cap_count] = Some((knee_lh, ankle_lh, 0.72 * leg_scale));
                            cap_count += 1;
                        }
                        if cap_count < capsules.len() {
                            if let Some(toe_idx) = chain.3 {
                                if let Some(toe_mat) = bone_transforms.get(toe_idx) {
                                    if toe_mat.is_finite() {
                                        let toe_rh = toe_mat.w_axis.truncate();
                                        let toe_lh = Vec3::new(toe_rh.x, toe_rh.y, -toe_rh.z);
                                        if (toe_lh - ankle_lh).length_squared() > 0.02 {
                                            capsules[cap_count] =
                                                Some((ankle_lh, toe_lh, 0.54 * leg_scale));
                                            cap_count += 1;
                                        }
                                    }
                                }
                            } else {
                                let foot_len = 1.15 * leg_scale;
                                let dir_local_lh = Vec3::new(0.0, -0.18, -1.0).normalize();
                                let rot_lh = Mat3::from_mat4(inv_z(*ankle_mat)) * chain.4;
                                let dir_world_lh = (rot_lh * dir_local_lh).normalize_or_zero();
                                let toe_lh = ankle_lh + dir_world_lh * foot_len;
                                capsules[cap_count] = Some((ankle_lh, toe_lh, 0.54 * leg_scale));
                                cap_count += 1;
                            }
                        }
                    }
                }
            }
        }

        if cap_count == 0 || !self.has_cloth_bodies {
            return;
        }

        self.leg_work_bone_transforms.clear();
        self.leg_work_bone_transforms.extend_from_slice(bone_transforms);

        let pelvis_rot_lh = self
            .pelvis_bone_idx
            .and_then(|idx| self.leg_work_bone_transforms.get(idx))
            .filter(|m| m.is_finite())
            .map(|m| Mat3::from_mat4(inv_z(*m)) * self.pelvis_rest_rot_inv)
            .unwrap_or(Mat3::IDENTITY);

        for pass in 0..2 {
            let mut pass_pushed = false;
            for meta in &self.dynamic_body_meta {
                if !meta.is_cloth {
                    continue;
                }
                let Some(rb_data) = self.rigid_bodies.get(meta.rb_idx) else {
                    continue;
                };
                let Some(ref body) = rb_data.bullet_body else {
                    continue;
                };
                let mut rb_mat = body.get_transform();
                if !rb_mat.is_finite() {
                    continue;
                }
                let bone_idx = rb_data.bone_index;
                let bone_pivot_lh =
                    if bone_idx >= 0 && (bone_idx as usize) < self.leg_work_bone_transforms.len() {
                        let b_idx = bone_idx as usize;
                        let origin_rh = resolve_hierarchical_bone_origin(
                            b_idx,
                            &self.leg_work_bone_transforms,
                            bone_manager,
                        );
                        if origin_rh.is_finite() {
                            Some(Vec3::new(origin_rh.x, origin_rh.y, -origin_rh.z))
                        } else {
                            None
                        }
                    } else {
                        None
                    };

                let expected_outward_lh = if meta.rest_outward_pelvis.length_squared() > 0.1 {
                    (pelvis_rot_lh * meta.rest_outward_pelvis).normalize_or_zero()
                } else {
                    Vec3::ZERO
                };

                let orig_pos = rb_mat.w_axis.truncate();
                let down_axis = -rb_mat.y_axis.truncate().normalize_or_zero();
                let side_axis = rb_mat.x_axis.truncate().normalize_or_zero();

                let mut sample_pts = [Vec3::ZERO; 6];
                sample_pts[0] = orig_pos;
                sample_pts[1] = orig_pos + down_axis * (0.40 * meta.half_len);
                sample_pts[2] = orig_pos + down_axis * (0.80 * meta.half_len);
                sample_pts[3] = orig_pos + down_axis * (1.18 * meta.half_len);
                let mut sample_count = 4usize;
                if meta.half_width > 0.22 && side_axis.length_squared() > 0.5 {
                    let mid_pt = orig_pos + down_axis * (0.75 * meta.half_len);
                    sample_pts[4] = mid_pt + side_axis * (0.42 * meta.half_width);
                    sample_pts[5] = mid_pt - side_axis * (0.42 * meta.half_width);
                    sample_count = 6;
                }

                let mut best_penetration = 0.0_f32;
                let mut best_pt = orig_pos;
                let mut best_delta = Vec3::ZERO;
                let mut best_normal = Vec3::ZERO;

                for &pt in sample_pts.iter().take(sample_count) {
                    let mut cur = pt;
                    for cap in capsules.iter().take(cap_count).flatten() {
                        let (a, b, cap_r) = *cap;
                        let min_dist = (cap_r + meta.radius * 0.58).min(meta.rest_leg_min_dist);
                        if min_dist <= 1e-4 {
                            continue;
                        }
                        let ab = b - a;
                        let ab_len_sq = ab.length_squared();
                        if ab_len_sq < 1e-6 {
                            continue;
                        }
                        let t = ((cur - a).dot(ab) / ab_len_sq).clamp(0.0, 1.0);
                        let closest = a + ab * t;
                        let diff = cur - closest;
                        let dist_sq = diff.length_squared();

                        let flipped_side = should_flip_skirt_outward(
                            diff,
                            expected_outward_lh,
                            dist_sq,
                            min_dist,
                        );
                        if flipped_side {
                            let target = closest + expected_outward_lh * min_dist;
                            let step_delta = target - cur;
                            let pen = step_delta.length();
                            cur = target;
                            let total_delta = cur - pt;
                            if pen > best_penetration {
                                best_penetration = pen;
                                best_pt = pt;
                                best_delta = total_delta;
                                best_normal = expected_outward_lh;
                            }
                        } else if dist_sq < min_dist * min_dist {
                            let dist = dist_sq.sqrt();
                            let raw_n = if dist > 1e-5 {
                                diff / dist
                            } else if expected_outward_lh.length_squared() > 0.25 {
                                expected_outward_lh
                            } else if let Some(pivot) = bone_pivot_lh {
                                (pivot - closest).normalize_or_zero()
                            } else {
                                Vec3::new(cur.x.signum(), 0.0, 1.0).normalize_or_zero()
                            };
                            // 强外向引导：防止腿从两片裙条之间撞击时把裙片往左右两侧劈开（八字缝），
                            // 改为共同朝裙片自身的外法向抬起，并在非纯法向时按投影比补足推出量
                            let has_outward = expected_outward_lh.length_squared() > 0.25;
                            let n = if has_outward {
                                let dot = raw_n.dot(expected_outward_lh);
                                let downward = (-raw_n.y - 0.05).max(0.0);
                                let t = ((0.75 - dot).max(0.0) / 0.90 + downward * 1.1)
                                    .clamp(0.0, 1.0);
                                if t > 1e-4 {
                                    let out_w = 0.90 * t;
                                    (raw_n * (1.0 - out_w) + expected_outward_lh * out_w)
                                        .normalize_or_zero()
                                } else {
                                    raw_n
                                }
                            } else {
                                raw_n
                            };
                            let raw_pen = min_dist - dist;
                            let proj = raw_n.dot(n).max(0.45);
                            let pen = raw_pen / proj;
                            cur += n * pen;
                            let total_delta = cur - pt;
                            if pen > best_penetration {
                                best_penetration = pen;
                                best_pt = pt;
                                best_delta = total_delta;
                                best_normal = n;
                            }
                        }
                    }
                }

                let pushed_pos = orig_pos + best_delta;
                if best_penetration > 0.0 && pushed_pos.is_finite() {
                    self.last_collision_pushed = true;
                    pass_pushed = true;
                    let lever_min = (0.30 * meta.half_len).max(0.22);
                    let lever_min_sq = lever_min * lever_min;
                    let mut rotated = false;
                    if let Some(pivot) = bone_pivot_lh {
                        let v0 = best_pt - pivot;
                        let v1 = (best_pt + best_delta) - pivot;
                        if v0.length_squared() > lever_min_sq && v1.length_squared() > lever_min_sq {
                            let raw_rot = Quat::from_rotation_arc(v0.normalize(), v1.normalize());
                            let (axis, angle) = raw_rot.to_axis_angle();
                            // 单轮旋转上限控制在 0.48 rad（两轮累计约 55°），防止单帧暴力扭转把闭合裙环翻进欧拉万向节死锁区间
                            let clamped_angle = angle.min(0.48);
                            let rot_delta = if axis.is_finite() && clamped_angle > 1e-5 {
                                Quat::from_axis_angle(axis, clamped_angle)
                            } else {
                                Quat::IDENTITY
                            };
                            let (_, r, _) = rb_mat.to_scale_rotation_translation();
                            if r.length_squared() > 1e-6 {
                                let new_rot = (rot_delta * r.normalize()).normalize();
                                let new_pos = pivot + rot_delta * (orig_pos - pivot);
                                rb_mat = Mat4::from_rotation_translation(new_rot, new_pos);
                                rotated = true;
                            }
                        }
                    }
                    if !rotated {
                        rb_mat.w_axis = pushed_pos.extend(1.0);
                    }

                    if rb_mat.is_finite() {
                        body.set_transform(rb_mat);
                        if bone_idx >= 0
                            && (bone_idx as usize) < self.leg_work_bone_transforms.len()
                        {
                            let b_idx = bone_idx as usize;
                            let new_bone_left = match rb_data.physics_mode {
                                PhysicsMode::Physics => rb_data.compute_bone_matrix(rb_mat),
                                PhysicsMode::PhysicsWithBone => {
                                    let p_lh = bone_pivot_lh.unwrap_or(orig_pos);
                                    rb_data.compute_bone_matrix_rotation_only(rb_mat, p_lh)
                                }
                                PhysicsMode::FollowBone => unreachable!(),
                            };
                            let updated_right = inv_z(new_bone_left);
                            if updated_right.is_finite() {
                                self.leg_work_bone_transforms[b_idx] = updated_right;
                            }
                        }
                    }
                    if pass == 0 {
                        let vel = body.get_linear_velocity();
                        if vel.is_finite() && best_normal.length_squared() > 1e-6 {
                            let inward = vel.dot(best_normal);
                            if inward < 0.0 {
                                let corrected = vel - best_normal * (inward * 1.12);
                                body.set_linear_velocity(corrected.x, corrected.y, corrected.z);
                            }
                        }
                        let ang = body.get_angular_velocity();
                        if ang.is_finite() {
                            let ang_damp = 0.35_f32.powf((self.last_step_dt * 60.0).clamp(0.25, 2.0));
                            body.set_angular_velocity(ang.x * ang_damp, ang.y * ang_damp, ang.z * ang_damp);
                        }
                    }
                }
            }
            if !pass_pushed {
                break;
            }
        }
    }
}

pub(super) fn is_head_or_hair_name(name: &str) -> bool {
    let lower = name.to_lowercase();
    lower.contains("髪")
        || lower.contains("hair")
        || lower.contains("頭")
        || lower.contains("head")
        || lower.contains("耳")
        || lower.contains("ear")
        || lower.contains("ツイン")
        || lower.contains("あほ毛")
}

#[inline]
pub(super) fn should_flip_skirt_outward(
    diff: Vec3,
    expected_outward_lh: Vec3,
    dist_sq: f32,
    min_dist: f32,
) -> bool {
    expected_outward_lh.length_squared() > 0.25
        && diff.dot(expected_outward_lh) < -0.12
        && dist_sq < min_dist * min_dist
}

pub(super) fn find_leg_chain(
    bone_manager: &crate::skeleton::BoneManager,
    hip_names: &[&str],
    knee_names: &[&str],
    ankle_names: &[&str],
    toe_names: &[&str],
) -> Option<(usize, usize, Option<usize>, Option<usize>, Mat3)> {
    let hip = hip_names
        .iter()
        .find_map(|name| bone_manager.find_bone_by_name(name))?;
    let knee = knee_names
        .iter()
        .find_map(|name| bone_manager.find_bone_by_name(name))?;
    let ankle = ankle_names
        .iter()
        .find_map(|name| bone_manager.find_bone_by_name(name));
    let toe = toe_names
        .iter()
        .find_map(|name| bone_manager.find_bone_by_name(name));
    let ankle_rest_rot_inv = ankle
        .and_then(|idx| bone_manager.get_bone(idx))
        .filter(|b| b.bind_global.is_finite())
        .map(|b| Mat3::from_mat4(inv_z(b.bind_global)).transpose())
        .unwrap_or(Mat3::IDENTITY);
    Some((hip, knee, ankle, toe, ankle_rest_rot_inv))
}

pub(super) fn is_hair_or_non_cloth_name(name: &str) -> bool {
    let lower = name.to_lowercase();
    lower.contains("髪")
        || lower.contains("hair")
        || lower.contains("頭")
        || lower.contains("head")
        || lower.contains("耳")
        || lower.contains("ear")
        || lower.contains("尻尾")
        || lower.contains("tail")
        || lower.contains("胸")
        || lower.contains("乳")
        || lower.contains("bust")
        || lower.contains("袖")
        || lower.contains("arm")
        || lower.contains("腕")
        || lower.contains("手")
}

pub(super) fn is_cloth_or_skirt_name(name: &str) -> bool {
    let lower = name.to_lowercase();
    lower.contains("スカート")
        || lower.contains("skirt")
        || lower.contains("ドレス")
        || lower.contains("dress")
        || lower.contains("裙")
        || lower.contains("服")
        || lower.contains("衣")
        || lower.contains("布")
        || lower.contains("マント")
        || lower.contains("cape")
        || lower.contains("coat")
        || lower.contains("cloak")
        || lower.contains("フリル")
        || lower.contains("裾")
        || lower.contains("前垂")
        || lower.contains("後ろ")
        || lower.contains("腰")
        || lower.contains("帯")
        || lower.contains("リボン")
        || lower.contains("ribbon")
}
