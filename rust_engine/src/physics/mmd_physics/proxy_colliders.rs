use std::collections::HashSet;

use glam::{Mat3, Mat4, Quat, Vec3};

use super::leg_collision::{
    find_leg_chain, is_cloth_or_skirt_name, is_hair_or_non_cloth_name, is_head_or_hair_name,
};
use super::{
    MMDPhysics, BW_TAG_CLOTH, BW_TAG_DYNAMIC, BW_TAG_HEAD_ACC, BW_TAG_PROXY_HEAD, BW_TAG_PROXY_LEG,
    BW_TAG_PROXY_TORSO,
};
use crate::physics::bullet_ffi::{
    BulletRigidBody, BulletShape, RigidBodyInfo, DISABLE_DEACTIVATION,
};
use crate::physics::config::PhysicsConfig;
use crate::physics::inv_z;
use crate::physics::mmd_rigid_body::{MmdRigidBodyData, PhysicsMode};

#[derive(Debug, Clone, Copy)]
pub(super) enum ProxySegment {
    BoneToBone {
        bone_a: usize,
        bone_b: usize,
    },
    BoneUpOffset {
        bone_a: usize,
        up_len: f32,
    },
}

pub(super) struct ProxyCollider {
    // Drop 顺序保证：body 先于 shape 先于 world
    pub(super) body: BulletRigidBody,
    _shape: BulletShape,
    pub(super) segment: ProxySegment,
    pub(super) _tag: i32,
}

impl MMDPhysics {
    pub(super) fn sync_proxy_colliders(&self, bone_transforms: &[Mat4]) {
        for proxy in &self.proxy_colliders {
            if proxy._tag == BW_TAG_PROXY_LEG && !self.riding_proxy_active {
                continue;
            }
            if let Some(mat) = compute_proxy_transform(proxy.segment, bone_transforms) {
                proxy.body.set_transform(mat);
            }
        }
    }

    fn count_seated_legs(&self, bone_transforms: &[Mat4]) -> usize {
        let mut seated = 0usize;
        for chain in self.leg_chains.iter().flatten() {
            let (Some(hip_mat), Some(knee_mat)) =
                (bone_transforms.get(chain.0), bone_transforms.get(chain.1))
            else {
                continue;
            };
            if !hip_mat.is_finite() || !knee_mat.is_finite() {
                continue;
            }
            let thigh_vec = knee_mat.w_axis.truncate() - hip_mat.w_axis.truncate();
            let thigh_len = thigh_vec.length();
            if thigh_len > 1e-4 && thigh_vec.y / thigh_len > -0.60 {
                seated += 1;
            }
        }
        seated
    }

    pub(super) fn sync_riding_proxy_mode(&mut self, bone_transforms: &[Mat4], config: &PhysicsConfig) {
        let want_proxy_leg = !self.ragdoll_active
            && self.riding_mode
            && config.cloth_leg_collision_enabled
            && self.count_seated_legs(bone_transforms) >= 2;
        if want_proxy_leg == self.riding_proxy_active {
            return;
        }
        if want_proxy_leg {
            for proxy in &self.proxy_colliders {
                if proxy._tag == BW_TAG_PROXY_LEG {
                    if let Some(mat) = compute_proxy_transform(proxy.segment, bone_transforms) {
                        proxy.body.set_transform(mat);
                    }
                    self.world.add_rigid_body(&proxy.body, 1, -1);
                }
            }
        } else {
            for proxy in &self.proxy_colliders {
                if proxy._tag == BW_TAG_PROXY_LEG {
                    self.world.remove_rigid_body(&proxy.body);
                }
            }
        }
        self.riding_proxy_active = want_proxy_leg;
        self.idle_settled_seconds = 0.0;
        for rb_data in &self.rigid_bodies {
            if rb_data.physics_mode != PhysicsMode::FollowBone {
                if let Some(ref body) = rb_data.bullet_body {
                    body.force_activation_state(DISABLE_DEACTIVATION);
                }
            }
        }
    }


    /// 在 `build_physics` 之后调用：标记动态刚体所属部位，并按模型真实静息骨架生成
    /// 经过间隙标定的 Bullet 原生运动学代理胶囊（躯干/头/大腿/小腿/脚掌）。
    ///
    /// 代理胶囊进入 Bullet 世界与 6DOF 关节同轮次求解，彻底消除帧末硬投影扯断关节导致的裙摆捏尖/鼓包。
    pub fn init_proxy_colliders(
        &mut self,
        bone_manager: &crate::skeleton::BoneManager,
        bone_transforms: &[Mat4],
    ) {
        if self.body_collision_initialized {
            return;
        }
        self.initialize_collision_metadata(bone_transforms, bone_manager);
        self.build_calibrated_proxy_colliders(bone_manager, bone_transforms);
        self.rebuild_interp_bone_indices();
    }

    fn initialize_collision_metadata(
        &mut self,
        _bone_transforms: &[Mat4],
        bone_manager: &crate::skeleton::BoneManager,
    ) {
        self.body_collision_initialized = true;

        let pelvis_idx = find_any_bone(bone_manager, &["下半身", "腰", "hips", "Hips", "pelvis"]);
        let spine_idx = find_any_bone(bone_manager, &["上半身", "spine", "Spine"]);
        let chest_idx = find_any_bone(bone_manager, &["上半身2", "chest", "Chest", "upperChest"]);
        let neck_idx = find_any_bone(bone_manager, &["首", "neck", "Neck"]);
        let head_idx = find_any_bone(bone_manager, &["頭", "head", "Head"]);

        self.pelvis_bone_idx = pelvis_idx;
        self.torso_bone_indices = [pelvis_idx, spine_idx, chest_idx, neck_idx, head_idx];

        let pelvis_rest_mat_lh = pelvis_idx
            .and_then(|idx| bone_manager.get_bone(idx))
            .filter(|b| b.bind_global.is_finite())
            .map(|b| inv_z(b.bind_global))
            .unwrap_or(Mat4::IDENTITY);
        let pelvis_rest_inv = if pelvis_rest_mat_lh.determinant().abs() > 1e-6 {
            pelvis_rest_mat_lh.inverse()
        } else {
            Mat4::IDENTITY
        };
        self.pelvis_rest_rot_inv = Mat3::from_mat4(pelvis_rest_mat_lh).transpose();

        self.leg_chains[0] = find_leg_chain(
            bone_manager,
            &["左足", "leftUpperLeg", "LeftUpperLeg"],
            &["左ひざ", "左膝", "leftLowerLeg", "LeftLowerLeg"],
            &["左足首", "leftFoot", "LeftFoot"],
            &["左つま先", "左足先EX", "leftToes", "LeftToes"],
        );
        self.leg_chains[1] = find_leg_chain(
            bone_manager,
            &["右足", "rightUpperLeg", "RightUpperLeg"],
            &["右ひざ", "右膝", "rightLowerLeg", "RightLowerLeg"],
            &["右足首", "rightFoot", "RightFoot"],
            &["右つま先", "右足先EX", "rightToes", "RightToes"],
        );

        let rest_bone_lh = |idx: usize| -> Option<Vec3> {
            bone_manager.get_bone(idx).map(|b| {
                let p = b.initial_position;
                Vec3::new(p.x, p.y, -p.z)
            })
        };
        let mut rest_leg_capsules: [Option<(Vec3, Vec3, f32)>; 6] = [None; 6];
        let mut rest_leg_count = 0usize;
        for chain in self.leg_chains.iter().flatten() {
            let (Some(hip_lh), Some(knee_lh)) = (rest_bone_lh(chain.0), rest_bone_lh(chain.1)) else {
                continue;
            };
            let thigh_len = (knee_lh - hip_lh).length();
            if thigh_len < 0.2 {
                continue;
            }
            let leg_scale = (thigh_len / 4.2).clamp(0.4, 2.0);
            if rest_leg_count < rest_leg_capsules.len() {
                rest_leg_capsules[rest_leg_count] = Some((hip_lh, knee_lh, 0.80 * leg_scale));
                rest_leg_count += 1;
            }
            if let Some(ankle_idx) = chain.2 {
                if let Some(ankle_lh) = rest_bone_lh(ankle_idx) {
                    if (ankle_lh - knee_lh).length_squared() > 0.04
                        && rest_leg_count < rest_leg_capsules.len()
                    {
                        rest_leg_capsules[rest_leg_count] =
                            Some((knee_lh, ankle_lh, 0.60 * leg_scale));
                        rest_leg_count += 1;
                    }
                    if rest_leg_count < rest_leg_capsules.len() {
                        if let Some(toe_idx) = chain.3 {
                            if let Some(toe_lh) = rest_bone_lh(toe_idx) {
                                if (toe_lh - ankle_lh).length_squared() > 0.02 {
                                    rest_leg_capsules[rest_leg_count] =
                                        Some((ankle_lh, toe_lh, 0.40 * leg_scale));
                                    rest_leg_count += 1;
                                }
                            }
                        } else {
                            let foot_len = 0.95 * leg_scale;
                            let dir_world_lh = Vec3::new(0.0, -0.22, -1.0).normalize();
                            rest_leg_capsules[rest_leg_count] = Some((
                                ankle_lh,
                                ankle_lh + dir_world_lh * foot_len,
                                0.40 * leg_scale,
                            ));
                            rest_leg_count += 1;
                        }
                    }
                }
            }
        }

        let mut head_descendants = HashSet::new();
        if let Some(idx) = head_idx {
            head_descendants.extend(bone_manager.collect_descendants(idx));
        }
        let mut arm_descendants = HashSet::new();
        for arm_name in [
            "左肩",
            "左腕",
            "右肩",
            "右腕",
            "leftShoulder",
            "leftUpperArm",
            "rightShoulder",
            "rightUpperArm",
        ] {
            if let Some(idx) = bone_manager.find_bone_by_name(arm_name) {
                arm_descendants.extend(bone_manager.collect_descendants(idx));
            }
        }
        let mut lower_body_descendants = HashSet::new();
        for root_name in ["下半身", "腰", "hips", "Hips", "pelvis"] {
            if let Some(idx) = bone_manager.find_bone_by_name(root_name) {
                lower_body_descendants.extend(bone_manager.collect_descendants(idx));
            }
        }
        let mut leg_and_excluded_bones = HashSet::new();
        leg_and_excluded_bones.extend(&head_descendants);
        leg_and_excluded_bones.extend(&arm_descendants);
        for excl_name in ["左足", "右足", "leftUpperLeg", "rightUpperLeg"] {
            if let Some(idx) = bone_manager.find_bone_by_name(excl_name) {
                leg_and_excluded_bones.extend(bone_manager.collect_descendants(idx));
            }
        }

        for meta in &mut self.dynamic_body_meta {
            let Some(rb) = self.rigid_bodies.get(meta.rb_idx) else {
                continue;
            };
            let b_idx_opt = if rb.bone_index >= 0 {
                Some(rb.bone_index as usize)
            } else {
                None
            };
            let bone_name = b_idx_opt
                .and_then(|bi| bone_manager.get_bone(bi))
                .map(|b| b.name.as_str())
                .unwrap_or("");

            meta.is_head_accessory = b_idx_opt.is_some_and(|bi| head_descendants.contains(&bi))
                || is_head_or_hair_name(&rb.name)
                || is_head_or_hair_name(bone_name);

            let is_non_cloth = is_hair_or_non_cloth_name(&rb.name)
                || (!bone_name.is_empty() && is_hair_or_non_cloth_name(bone_name))
                || b_idx_opt.is_some_and(|bi| leg_and_excluded_bones.contains(&bi));

            meta.is_cloth = if is_non_cloth {
                false
            } else if is_cloth_or_skirt_name(&rb.name)
                || (!bone_name.is_empty() && is_cloth_or_skirt_name(bone_name))
            {
                true
            } else {
                b_idx_opt.is_some_and(|bi| lower_body_descendants.contains(&bi))
            };

            let init_pos_lh = rb.initial_transform.w_axis.truncate();
            let rel_pos = pelvis_rest_inv.transform_point3(init_pos_lh);
            let horiz = Vec3::new(rel_pos.x, 0.0, rel_pos.z);
            meta.rest_outward_pelvis = if horiz.length_squared() > 0.02 {
                horiz.normalize()
            } else {
                Vec3::ZERO
            };

            if meta.is_cloth && rest_leg_count > 0 {
                let down_axis = -rb.initial_transform.y_axis.truncate().normalize_or_zero();
                let side_axis = rb.initial_transform.x_axis.truncate().normalize_or_zero();
                let mut rest_pts = [Vec3::ZERO; 6];
                rest_pts[0] = init_pos_lh;
                rest_pts[1] = init_pos_lh + down_axis * (0.35 * meta.half_len);
                rest_pts[2] = init_pos_lh + down_axis * (0.70 * meta.half_len);
                rest_pts[3] = init_pos_lh + down_axis * meta.half_len;
                let mut rest_pt_count = 4usize;
                if meta.half_width > 0.22 && side_axis.length_squared() > 0.5 {
                    let mid_pt = init_pos_lh + down_axis * (0.65 * meta.half_len);
                    rest_pts[4] = mid_pt + side_axis * (0.42 * meta.half_width);
                    rest_pts[5] = mid_pt - side_axis * (0.42 * meta.half_width);
                    rest_pt_count = 6;
                }
                let mut min_dist = f32::MAX;
                let mut min_cap_r = 0.0f32;
                for cap in rest_leg_capsules.iter().take(rest_leg_count).flatten() {
                    let (a, b, cap_r) = *cap;
                    let ab = b - a;
                    let ab_len_sq = ab.length_squared();
                    if ab_len_sq < 1e-6 {
                        continue;
                    }
                    for &pt in rest_pts.iter().take(rest_pt_count) {
                        let t = ((pt - a).dot(ab) / ab_len_sq).clamp(0.0, 1.0);
                        let d = pt.distance(a + ab * t);
                        if d < min_dist {
                            min_dist = d;
                            min_cap_r = cap_r;
                        }
                    }
                }
                if min_dist < f32::MAX * 0.5 {
                    let default_min = min_cap_r + meta.radius * 0.58;
                    meta.rest_leg_min_dist = if min_dist >= default_min {
                        f32::MAX
                    } else {
                        // 静止态靠近大腿不应把小腿/脚的防穿模距离压成 0，保留至少 0.78 倍胶囊半径底线
                        (min_dist * 0.94).max(min_cap_r * 0.78)
                    };
                }
            }

            if let Some(ref body) = rb.bullet_body {
                let mut tag = BW_TAG_DYNAMIC;
                if meta.is_cloth {
                    tag |= BW_TAG_CLOTH;
                }
                if meta.is_head_accessory {
                    tag |= BW_TAG_HEAD_ACC;
                }
                body.set_user_index(tag);
            }
        }

        let rigid_bodies = &self.rigid_bodies;
        self.dynamic_body_meta
            .sort_by_key(|meta| bone_depth_of(rigid_bodies, meta.rb_idx, bone_manager));
        self.dynamic_rb_order = self
            .dynamic_body_meta
            .iter()
            .map(|m| m.rb_idx)
            .collect();
        self.cloth_body_mask.clear();
        self.cloth_body_mask.resize(self.rigid_bodies.len(), false);
        self.has_cloth_bodies = false;
        for m in &self.dynamic_body_meta {
            if m.is_cloth {
                if let Some(slot) = self.cloth_body_mask.get_mut(m.rb_idx) {
                    *slot = true;
                    self.has_cloth_bodies = true;
                }
            }
        }
    }

    fn build_calibrated_proxy_colliders(
        &mut self,
        bone_manager: &crate::skeleton::BoneManager,
        bone_transforms: &[Mat4],
    ) {
        let rest_bone_lh = |idx: usize| -> Option<Vec3> {
            bone_manager
                .get_bone(idx)
                .map(|b| {
                    let p = b.initial_position;
                    Vec3::new(p.x, p.y, -p.z)
                })
                .or_else(|| {
                    bone_transforms.get(idx).filter(|m| m.is_finite()).map(|m| {
                        let p = m.w_axis.truncate();
                        Vec3::new(p.x, p.y, -p.z)
                    })
                })
        };

        let mut body_scale = 1.0_f32;
        if let (Some(p_lh), Some(h_lh)) = (
            self.torso_bone_indices[0].and_then(&rest_bone_lh),
            self.torso_bone_indices[4].and_then(&rest_bone_lh),
        ) {
            let h = (h_lh - p_lh).length();
            if h > 0.5 {
                body_scale = (h / 7.2).clamp(0.45, 2.0);
            }
        }

        let mut specs: Vec<(Vec3, Vec3, f32, f32, ProxySegment, i32)> = Vec::with_capacity(12);

        // 1. 躯干/骨盆/胸/颈代理胶囊
        let torso_radii = [0.54 * body_scale, 0.60 * body_scale, 0.46 * body_scale];
        let mut torso_chain = [0usize; 4];
        let mut torso_len = 0usize;
        for idx_opt in self.torso_bone_indices.iter().take(4) {
            if let Some(idx) = *idx_opt {
                torso_chain[torso_len] = idx;
                torso_len += 1;
            }
        }
        for (i, pair) in torso_chain[..torso_len].windows(2).take(3).enumerate() {
            if let (Some(a), Some(b)) = (rest_bone_lh(pair[0]), rest_bone_lh(pair[1])) {
                if (b - a).length_squared() > 0.04 {
                    specs.push((
                        a,
                        b,
                        torso_radii[i.min(torso_radii.len() - 1)],
                        body_scale,
                        ProxySegment::BoneToBone {
                            bone_a: pair[0],
                            bone_b: pair[1],
                        },
                        BW_TAG_PROXY_TORSO,
                    ));
                }
            }
        }

        // 2. 头部代理胶囊
        if let Some(head_idx) = self.torso_bone_indices[4] {
            if let Some(h_lh) = rest_bone_lh(head_idx) {
                let up_len = 1.25 * body_scale;
                specs.push((
                    h_lh,
                    h_lh + Vec3::Y * up_len,
                    0.74 * body_scale,
                    body_scale,
                    ProxySegment::BoneUpOffset {
                        bone_a: head_idx,
                        up_len,
                    },
                    BW_TAG_PROXY_HEAD,
                ));
            }
        }

        // 3. 腿部（大腿+小腿）Bullet 原生运动学代理胶囊：与 6DOF 关节在同一个求解器内联合收敛，
        // 彻底避免帧末 set_transform 硬瞬移扯开线性约束导致的坐姿锯齿震荡。
        for chain in self.leg_chains.iter().flatten() {
            if let (Some(hip_lh), Some(knee_lh)) = (rest_bone_lh(chain.0), rest_bone_lh(chain.1)) {
                let thigh_len = (knee_lh - hip_lh).length();
                if thigh_len >= 0.2 {
                    let leg_scale = (thigh_len / 4.2).clamp(0.4, 2.0);
                    specs.push((
                        hip_lh,
                        knee_lh,
                        0.72 * leg_scale,
                        leg_scale,
                        ProxySegment::BoneToBone {
                            bone_a: chain.0,
                            bone_b: chain.1,
                        },
                        BW_TAG_PROXY_LEG,
                    ));
                    if let Some(ankle_idx) = chain.2 {
                        if let Some(ankle_lh) = rest_bone_lh(ankle_idx) {
                            if (ankle_lh - knee_lh).length_squared() > 0.04 {
                                specs.push((
                                    knee_lh,
                                    ankle_lh,
                                    0.60 * leg_scale,
                                    leg_scale,
                                    ProxySegment::BoneToBone {
                                        bone_a: chain.1,
                                        bone_b: ankle_idx,
                                    },
                                    BW_TAG_PROXY_LEG,
                                ));
                            }
                        }
                    }
                }
            }
        }

        // 对每条代理胶囊用真实静息态动态刚体做安全半径标定，避免静止态直接撑爆或微抖
        for (a_rest, b_rest, desired_r, scale, segment, tag) in specs {
            let seg_len = (b_rest - a_rest).length();
            if seg_len < 0.05 {
                continue;
            }
            let radius = self.calibrate_proxy_radius(a_rest, b_rest, desired_r, scale, tag);
            let Some(shape) = BulletShape::capsule(radius, seg_len) else {
                continue;
            };
            let init_mat = compute_proxy_transform(segment, bone_transforms)
                .unwrap_or_else(|| segment_transform_lh(a_rest, b_rest).unwrap_or(Mat4::IDENTITY));
            let info = RigidBodyInfo {
                mass: 0.0,
                linear_damping: 0.0,
                angular_damping: 0.0,
                friction: if tag == BW_TAG_PROXY_LEG { 0.0 } else { 0.08 },
                restitution: 0.0,
                additional_damping: false,
                is_kinematic: true,
                disable_deactivation: true,
                no_contact_response: false,
                initial_transform: init_mat,
            };
            let Some(body) = BulletRigidBody::new(&info, &shape) else {
                continue;
            };
            body.set_user_index(tag);
            // 腿部代理胶囊仅在骑乘且双腿坐平时动态挂入 Bullet 世界，非骑乘状态不参与任何碰撞计算
            if tag != BW_TAG_PROXY_LEG {
                self.world.add_rigid_body(&body, 1, -1);
            }
            self.proxy_colliders.push(ProxyCollider {
                body,
                _shape: shape,
                segment,
                _tag: tag,
            });
        }
    }

    fn rebuild_interp_bone_indices(&mut self) {
        self.interp_bone_indices.clear();
        for rb_data in &self.rigid_bodies {
            if rb_data.physics_mode == PhysicsMode::FollowBone && rb_data.bone_index >= 0 {
                self.interp_bone_indices.push(rb_data.bone_index as usize);
            }
        }
        for proxy in &self.proxy_colliders {
            match proxy.segment {
                ProxySegment::BoneToBone { bone_a, bone_b } => {
                    self.interp_bone_indices.push(bone_a);
                    self.interp_bone_indices.push(bone_b);
                }
                ProxySegment::BoneUpOffset { bone_a, .. } => {
                    self.interp_bone_indices.push(bone_a);
                }
            }
        }
        self.interp_bone_indices.sort_unstable();
        self.interp_bone_indices.dedup();
    }

    fn calibrate_proxy_radius(
        &self,
        a_rest: Vec3,
        b_rest: Vec3,
        desired_r: f32,
        scale: f32,
        tag: i32,
    ) -> f32 {
        let ab = b_rest - a_rest;
        let ab_len_sq = ab.length_squared();
        if ab_len_sq < 1e-6 {
            return desired_r;
        }
        let mut safe_r = desired_r;
        for meta in &self.dynamic_body_meta {
            let relevant = match tag {
                BW_TAG_PROXY_HEAD => !meta.is_head_accessory,
                BW_TAG_PROXY_LEG => meta.is_cloth,
                BW_TAG_PROXY_TORSO => true,
                _ => false,
            };
            if !relevant {
                continue;
            }
            let Some(rb) = self.rigid_bodies.get(meta.rb_idx) else {
                continue;
            };
            let p = rb.initial_transform.w_axis.truncate();
            let t = ((p - a_rest).dot(ab) / ab_len_sq).clamp(0.0, 1.0);
            let dist = p.distance(a_rest + ab * t);
            let dyn_r = meta.bullet_half_extent.min(meta.radius);
            if dist > dyn_r + 0.04 * scale {
                let margin_r = (dist - dyn_r - 0.015).max(0.06 * scale);
                safe_r = safe_r.min(margin_r);
            }
        }
        safe_r.max(0.06 * scale)
    }
}

#[inline]
fn segment_transform_lh(a_lh: Vec3, b_lh: Vec3) -> Option<Mat4> {
    let diff = b_lh - a_lh;
    let len_sq = diff.length_squared();
    if len_sq < 1e-6 {
        return None;
    }
    let dir = diff / len_sq.sqrt();
    let center = (a_lh + b_lh) * 0.5;
    let rot = Quat::from_rotation_arc(Vec3::Y, dir);
    Some(Mat4::from_rotation_translation(rot, center))
}

#[inline]
pub(super) fn compute_proxy_transform(segment: ProxySegment, bone_transforms: &[Mat4]) -> Option<Mat4> {
    match segment {
        ProxySegment::BoneToBone { bone_a, bone_b } => {
            let ma = bone_transforms.get(bone_a).filter(|m| m.is_finite())?;
            let mb = bone_transforms.get(bone_b).filter(|m| m.is_finite())?;
            let pa = ma.w_axis.truncate();
            let pb = mb.w_axis.truncate();
            segment_transform_lh(
                Vec3::new(pa.x, pa.y, -pa.z),
                Vec3::new(pb.x, pb.y, -pb.z),
            )
        }
        ProxySegment::BoneUpOffset { bone_a, up_len } => {
            let ma = bone_transforms.get(bone_a).filter(|m| m.is_finite())?;
            let pa_rh = ma.w_axis.truncate();
            let up_rh = ma.y_axis.truncate().normalize_or_zero();
            let pb_rh = pa_rh + up_rh * up_len;
            segment_transform_lh(
                Vec3::new(pa_rh.x, pa_rh.y, -pa_rh.z),
                Vec3::new(pb_rh.x, pb_rh.y, -pb_rh.z),
            )
        }
    }
}

fn find_any_bone(bone_manager: &crate::skeleton::BoneManager, names: &[&str]) -> Option<usize> {
    names
        .iter()
        .find_map(|name| bone_manager.find_bone_by_name(name))
}

fn bone_depth_of(
    rigid_bodies: &[MmdRigidBodyData],
    rb_idx: usize,
    bone_manager: &crate::skeleton::BoneManager,
) -> usize {
    let mut depth = 0usize;
    if let Some(rb) = rigid_bodies.get(rb_idx) {
        let mut cur = rb.bone_index;
        let mut guard = 0usize;
        while cur >= 0 && guard < 64 {
            guard += 1;
            let Some(b) = bone_manager.get_bone(cur as usize) else {
                break;
            };
            depth += 1;
            cur = b.parent_index;
        }
    }
    depth
}
