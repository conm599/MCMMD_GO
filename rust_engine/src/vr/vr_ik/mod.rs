//! 负责将 VR 追踪姿态求解为骨架 IK 结果。

mod hand_pose;
#[cfg(test)]
mod tests;

use glam::{Mat4, Quat, Vec3};

use crate::skeleton::BoneManager;
use crate::vrm_runtime::{ArmIkCalibration, BodyTrackingCalibration};

use self::hand_pose::{
    bone_bind_global_rotation, bone_bind_position, clamp_scalar, collect_parent_chain,
    controller_mount_rotation, derive_hand_bind_pose_from_finger_axes,
    derive_hand_bind_pose_from_wrist_children, distribute_forearm_twist, extract_yaw_rotation,
    fallback_hand_bind_pose, find_first_existing, manual_wrist_offset,
    manual_wrist_rotation_offset, mat4_rotation, mat4_translation, rotate_bone_direction,
    wrist_error_cm,
};

pub(crate) const XR_TO_MODEL_SCALE: f32 = 12.5;
const TRACK_POINT_SIZE: usize = 7;
const BONE_HEAD_NAMES: &[&str] = &["頭", "head", "Head"];
const BONE_NECK_NAMES: &[&str] = &["首", "neck", "Neck"];
const BONE_ROOT_NAMES: &[&str] = &["全ての親", "root", "Root"];
const BONE_CENTER_NAMES: &[&str] = &["センター", "center", "Center"];
const BONE_GROOVE_NAMES: &[&str] = &["グルーブ", "groove", "Groove"];
const BONE_HIPS_NAMES: &[&str] = &["下半身", "hips", "Hips", "pelvis", "Pelvis"];
const BONE_UPPER_BODY_NAMES: &[&str] = &["上半身", "spine", "Spine", "chest", "Chest"];
const BONE_CHEST_NAMES: &[&str] = &["上半身2", "chest", "Chest"];
const BONE_UPPER_CHEST_NAMES: &[&str] = &["上半身3", "upperChest", "UpperChest"];
const BONE_LEFT_SHOULDER_NAMES: &[&str] = &[
    "左肩",
    "leftShoulder",
    "LeftShoulder",
    "left_shoulder",
    "clavicle_l",
];
const BONE_RIGHT_SHOULDER_NAMES: &[&str] = &[
    "右肩",
    "rightShoulder",
    "RightShoulder",
    "right_shoulder",
    "clavicle_r",
];
const BONE_LEFT_ARM_NAMES: &[&str] = &[
    "左腕",
    "leftUpperArm",
    "LeftUpperArm",
    "left_arm",
    "LeftArm",
];
const BONE_LEFT_ELBOW_NAMES: &[&str] = &[
    "左ひじ",
    "leftLowerArm",
    "LeftLowerArm",
    "left_elbow",
    "LeftElbow",
];
const BONE_LEFT_WRIST_NAMES: &[&str] =
    &["左手首", "leftHand", "LeftHand", "left_wrist", "LeftWrist"];
const BONE_RIGHT_ARM_NAMES: &[&str] = &[
    "右腕",
    "rightUpperArm",
    "RightUpperArm",
    "right_arm",
    "RightArm",
];
const BONE_RIGHT_ELBOW_NAMES: &[&str] = &[
    "右ひじ",
    "rightLowerArm",
    "RightLowerArm",
    "right_elbow",
    "RightElbow",
];
const BONE_RIGHT_WRIST_NAMES: &[&str] = &[
    "右手首",
    "rightHand",
    "RightHand",
    "right_wrist",
    "RightWrist",
];

#[derive(Clone, Copy, Debug, Default)]
pub(crate) struct VrTrackedPose {
    pub(crate) position: Vec3,
    pub(crate) rotation: Quat,
    pub(crate) valid: bool,
}

impl VrTrackedPose {
    fn from_slice(data: &[f32]) -> Self {
        let raw_rotation = Quat::from_xyzw(data[3], data[4], data[5], data[6]);
        let valid = raw_rotation.length_squared() > 1e-6;
        Self {
            position: Vec3::new(data[0], data[1], data[2]),
            rotation: if valid {
                raw_rotation.normalize()
            } else {
                Quat::IDENTITY
            },
            valid,
        }
    }

    fn write_to_slice(self, output: &mut [f32]) {
        if self.valid {
            output[0] = self.position.x;
            output[1] = self.position.y;
            output[2] = self.position.z;
            output[3] = self.rotation.x;
            output[4] = self.rotation.y;
            output[5] = self.rotation.z;
            output[6] = self.rotation.w;
        } else {
            output.fill(0.0);
        }
    }
}

#[derive(Clone, Copy, Debug, Default)]
pub(crate) struct VrTrackingFrame {
    pub(crate) head: VrTrackedPose,
    pub(crate) right_palm: VrTrackedPose,
    pub(crate) left_palm: VrTrackedPose,
    pub(crate) arm_ik_calibration: ArmIkCalibration,
    pub(crate) body_calibration: BodyTrackingCalibration,
}

impl VrTrackingFrame {
    pub(crate) fn from_tracking_packet(
        tracking_data: &[f32; 21],
        arm_ik_calibration: ArmIkCalibration,
        body_calibration: BodyTrackingCalibration,
    ) -> Self {
        Self {
            head: VrTrackedPose::from_slice(&tracking_data[0..TRACK_POINT_SIZE]),
            right_palm: VrTrackedPose::from_slice(
                &tracking_data[TRACK_POINT_SIZE..TRACK_POINT_SIZE * 2],
            ),
            left_palm: VrTrackedPose::from_slice(
                &tracking_data[TRACK_POINT_SIZE * 2..TRACK_POINT_SIZE * 3],
            ),
            arm_ik_calibration,
            body_calibration,
        }
    }

    pub(crate) fn to_tracking_packet(self) -> [f32; 21] {
        let mut packet = [0.0f32; 21];
        self.head.write_to_slice(&mut packet[0..TRACK_POINT_SIZE]);
        self.right_palm
            .write_to_slice(&mut packet[TRACK_POINT_SIZE..TRACK_POINT_SIZE * 2]);
        self.left_palm
            .write_to_slice(&mut packet[TRACK_POINT_SIZE * 2..TRACK_POINT_SIZE * 3]);
        packet
    }
}

#[derive(Clone, Copy, Debug, Default)]
pub(crate) struct VrDebugState {
    pub(crate) head_local_model: Vec3,
    pub(crate) body_anchor_model: Vec3,
    pub(crate) left_palm_target_model: Vec3,
    pub(crate) right_palm_target_model: Vec3,
    pub(crate) left_auto_wrist_offset_model: Vec3,
    pub(crate) right_auto_wrist_offset_model: Vec3,
    pub(crate) left_wrist_solved_model: Vec3,
    pub(crate) right_wrist_solved_model: Vec3,
    pub(crate) left_wrist_error_cm: f32,
    pub(crate) right_wrist_error_cm: f32,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub(super) enum HandSide {
    Left,
    Right,
}

impl HandSide {
    fn from_left(is_left: bool) -> Self {
        if is_left {
            Self::Left
        } else {
            Self::Right
        }
    }

    pub(super) fn side_sign(self) -> f32 {
        match self {
            Self::Left => -1.0,
            Self::Right => 1.0,
        }
    }
}

#[derive(Clone, Copy, Debug)]
struct WristTarget {
    position: Vec3,
    rotation: Quat,
    auto_wrist_offset_model: Vec3,
}

#[derive(Clone, Copy, Debug)]
pub(super) struct HandBindPose {
    pub(super) rotation_offset: Quat,
    pub(super) position_offset: Vec3,
    pub(super) wrist_from_palm_model: Vec3,
}

#[derive(Clone, Copy, Debug, Default)]
struct BodySolveState {
    body_anchor_model: Vec3,
    head_residual_model: Vec3,
}

#[derive(Clone, Copy, Debug, Default)]
struct ArmSolveResult {
    auto_wrist_offset_model: Vec3,
    wrist_target_model: Vec3,
    solved_wrist_model: Vec3,
    wrist_error_cm: f32,
}

#[derive(Clone, Debug)]
struct LowerArmChain {
    indices: Vec<usize>,
    old_positions: Vec<Vec3>,
    segment_lengths: Vec<f32>,
    total_length: f32,
}

impl LowerArmChain {
    fn from_bones(bones: &BoneManager, elbow_idx: usize, wrist_idx: usize) -> Self {
        let indices = collect_parent_chain(bones, elbow_idx, wrist_idx)
            .filter(|chain| chain.len() >= 2)
            .unwrap_or_else(|| vec![elbow_idx, wrist_idx]);
        let old_positions = indices
            .iter()
            .map(|&index| mat4_translation(bones.get_global_transform(index)))
            .collect::<Vec<_>>();
        let segment_lengths = old_positions
            .windows(2)
            .map(|pair| (pair[1] - pair[0]).length())
            .collect::<Vec<_>>();
        let total_length = segment_lengths.iter().copied().sum();
        Self {
            indices,
            old_positions,
            segment_lengths,
            total_length,
        }
    }

    fn target_positions(&self, elbow_target: Vec3, wrist_target: Vec3) -> Vec<Vec3> {
        let direction = (wrist_target - elbow_target).normalize_or_zero();
        let mut positions = Vec::with_capacity(self.indices.len());
        positions.push(elbow_target);

        let mut traveled = 0.0;
        for length in &self.segment_lengths {
            traveled += *length;
            positions.push(elbow_target + direction * traveled);
        }
        if let Some(last) = positions.last_mut() {
            *last = wrist_target;
        }
        positions
    }

    fn segment_count(&self) -> usize {
        self.indices.len().saturating_sub(1)
    }
}

#[derive(Default)]
struct BoneCache {
    root: Option<usize>,
    center: Option<usize>,
    groove: Option<usize>,
    hips: Option<usize>,
    head: Option<usize>,
    neck: Option<usize>,
    upper_body: Option<usize>,
    chest: Option<usize>,
    upper_chest: Option<usize>,
    left_shoulder: Option<usize>,
    right_shoulder: Option<usize>,
    left_arm: Option<usize>,
    left_elbow: Option<usize>,
    left_wrist: Option<usize>,
    right_arm: Option<usize>,
    right_elbow: Option<usize>,
    right_wrist: Option<usize>,
    initialized: bool,
}

pub struct VrIkSolver {
    cache: BoneCache,
    left_zero_wrist_offset_warned: bool,
    right_zero_wrist_offset_warned: bool,
}

impl Default for VrIkSolver {
    fn default() -> Self {
        Self::new()
    }
}

impl VrIkSolver {
    pub fn new() -> Self {
        Self {
            cache: BoneCache::default(),
            left_zero_wrist_offset_warned: false,
            right_zero_wrist_offset_warned: false,
        }
    }

    fn ensure_cache(&mut self, bones: &BoneManager) {
        if self.cache.initialized {
            return;
        }
        self.cache.initialized = true;
        self.cache.root = find_first_existing(bones, BONE_ROOT_NAMES);
        self.cache.center = find_first_existing(bones, BONE_CENTER_NAMES);
        self.cache.groove = find_first_existing(bones, BONE_GROOVE_NAMES);
        self.cache.hips = find_first_existing(bones, BONE_HIPS_NAMES);
        self.cache.head = find_first_existing(bones, BONE_HEAD_NAMES);
        self.cache.neck = find_first_existing(bones, BONE_NECK_NAMES);
        self.cache.upper_body = find_first_existing(bones, BONE_UPPER_BODY_NAMES);
        self.cache.chest = find_first_existing(bones, BONE_CHEST_NAMES);
        self.cache.upper_chest = find_first_existing(bones, BONE_UPPER_CHEST_NAMES);
        self.cache.left_shoulder = find_first_existing(bones, BONE_LEFT_SHOULDER_NAMES);
        self.cache.right_shoulder = find_first_existing(bones, BONE_RIGHT_SHOULDER_NAMES);
        self.cache.left_arm = find_first_existing(bones, BONE_LEFT_ARM_NAMES);
        self.cache.left_elbow = find_first_existing(bones, BONE_LEFT_ELBOW_NAMES);
        self.cache.left_wrist = find_first_existing(bones, BONE_LEFT_WRIST_NAMES);
        self.cache.right_arm = find_first_existing(bones, BONE_RIGHT_ARM_NAMES);
        self.cache.right_elbow = find_first_existing(bones, BONE_RIGHT_ELBOW_NAMES);
        self.cache.right_wrist = find_first_existing(bones, BONE_RIGHT_WRIST_NAMES);

        log::info!(
            "VR IK bone cache: root={:?}/{:?}/{:?}/{:?} head={:?} neck={:?} upper_body={:?}/{:?}/{:?} shoulders={:?}/{:?} L_chain={:?}/{:?}/{:?} R_chain={:?}/{:?}/{:?}",
            self.cache.root,
            self.cache.center,
            self.cache.groove,
            self.cache.hips,
            self.cache.head,
            self.cache.neck,
            self.cache.upper_body,
            self.cache.chest,
            self.cache.upper_chest,
            self.cache.left_shoulder,
            self.cache.right_shoulder,
            self.cache.left_arm,
            self.cache.left_elbow,
            self.cache.left_wrist,
            self.cache.right_arm,
            self.cache.right_elbow,
            self.cache.right_wrist,
        );
    }

    pub fn solve(&mut self, bones: &mut BoneManager, tracking_data: &[f32; 21], strength: f32) {
        let arm_ik_calibration = ArmIkCalibration::default();
        let body_calibration = BodyTrackingCalibration::default();
        let frame = VrTrackingFrame::from_tracking_packet(
            tracking_data,
            arm_ik_calibration,
            body_calibration,
        );
        let _ = self.solve_tracking_frame(bones, &frame, strength);
    }

    pub(crate) fn solve_tracking_frame(
        &mut self,
        bones: &mut BoneManager,
        frame: &VrTrackingFrame,
        strength: f32,
    ) -> VrDebugState {
        if strength <= 0.0 {
            return VrDebugState::default();
        }
        self.ensure_cache(bones);

        let body_state = self.apply_body_tracking(bones, frame, strength);
        self.apply_head_tracking(bones, &frame.head, strength);
        let right_result = self.solve_arm_ik(
            bones,
            self.cache.right_shoulder,
            self.cache.right_arm,
            self.cache.right_elbow,
            self.cache.right_wrist,
            &frame.right_palm,
            &frame.arm_ik_calibration,
            &frame.body_calibration,
            body_state.head_residual_model,
            strength,
            false,
        );
        let left_result = self.solve_arm_ik(
            bones,
            self.cache.left_shoulder,
            self.cache.left_arm,
            self.cache.left_elbow,
            self.cache.left_wrist,
            &frame.left_palm,
            &frame.arm_ik_calibration,
            &frame.body_calibration,
            body_state.head_residual_model,
            strength,
            true,
        );

        // Re-run the standard before-physics transform pass so append/twist helper bones
        // can react to the updated arm/head/body animation values we just wrote.
        bones.update_transforms(false);

        let left_wrist_solved_model = self
            .cache
            .left_wrist
            .map(|index| mat4_translation(bones.get_global_transform(index)))
            .unwrap_or(left_result.solved_wrist_model);
        let right_wrist_solved_model = self
            .cache
            .right_wrist
            .map(|index| mat4_translation(bones.get_global_transform(index)))
            .unwrap_or(right_result.solved_wrist_model);

        VrDebugState {
            head_local_model: frame.head.position,
            body_anchor_model: self
                .body_anchor_index()
                .map(|index| mat4_translation(bones.get_global_transform(index)))
                .unwrap_or(body_state.body_anchor_model),
            left_palm_target_model: frame.left_palm.position,
            right_palm_target_model: frame.right_palm.position,
            left_auto_wrist_offset_model: left_result.auto_wrist_offset_model,
            right_auto_wrist_offset_model: right_result.auto_wrist_offset_model,
            left_wrist_solved_model,
            right_wrist_solved_model,
            left_wrist_error_cm: self
                .cache
                .left_wrist
                .map(|_| wrist_error_cm(left_wrist_solved_model, left_result.wrist_target_model))
                .unwrap_or(left_result.wrist_error_cm),
            right_wrist_error_cm: self
                .cache
                .right_wrist
                .map(|_| wrist_error_cm(right_wrist_solved_model, right_result.wrist_target_model))
                .unwrap_or(right_result.wrist_error_cm),
        }
    }

    fn apply_head_tracking(&self, bones: &mut BoneManager, head: &VrTrackedPose, strength: f32) {
        if !head.valid {
            return;
        }
        let head_idx = match self.cache.head {
            Some(index) => index,
            None => return,
        };

        let head_model_rotation =
            (head.rotation * Quat::from_rotation_y(std::f32::consts::PI)).normalize();
        let parent_global_rot = self
            .cache
            .neck
            .map(|index| mat4_rotation(bones.get_global_transform(index)))
            .unwrap_or(Quat::IDENTITY);
        let local_rot = parent_global_rot.inverse() * head_model_rotation;

        if strength >= 1.0 {
            bones.set_bone_rotation(head_idx, local_rot);
        } else if let Some(bone) = bones.get_bone(head_idx) {
            bones.set_bone_rotation(head_idx, bone.animation_rotate.slerp(local_rot, strength));
        }

        bones.update_single_bone_global(head_idx);
    }

    fn apply_body_tracking(
        &self,
        bones: &mut BoneManager,
        frame: &VrTrackingFrame,
        strength: f32,
    ) -> BodySolveState {
        let calibration = frame.body_calibration;
        let body_idx = self.body_anchor_index();
        let Some(body_idx) = body_idx else {
            return BodySolveState::default();
        };

        let current_transform = bones.get_global_transform(body_idx);
        let current_position = mat4_translation(current_transform);
        let current_rotation = mat4_rotation(current_transform);
        let bind_position = bone_bind_position(bones, body_idx).unwrap_or(current_position);
        let bind_rotation = bone_bind_global_rotation(bones, body_idx);
        let head_delta = if frame.head.valid {
            frame.head.position - calibration.head_rest_anchor_model
        } else {
            Vec3::ZERO
        };
        let body_translation = Vec3::new(
            clamp_scalar(
                head_delta.x * calibration.horizontal_translation_follow_gain,
                calibration.body_translation_clamp_model,
            ),
            head_delta.y * calibration.vertical_translation_follow_gain,
            clamp_scalar(
                head_delta.z * calibration.horizontal_translation_follow_gain,
                calibration.body_translation_clamp_model,
            ),
        );
        let head_residual_model = head_delta - body_translation;
        let body_target_position = bind_position + body_translation;
        let body_yaw = if frame.head.valid {
            extract_yaw_rotation(frame.head.rotation)
        } else {
            Quat::IDENTITY
        };
        let yaw_follow = Quat::IDENTITY.slerp(body_yaw, calibration.body_yaw_follow_gain);
        let body_target_rotation = (yaw_follow * bind_rotation).normalize();

        if strength >= 1.0 {
            bones.set_global_transform(
                body_idx,
                Mat4::from_rotation_translation(body_target_rotation, body_target_position),
            );
        } else {
            let blended = Mat4::from_rotation_translation(
                current_rotation.slerp(body_target_rotation, strength),
                current_position.lerp(body_target_position, strength),
            );
            bones.set_global_transform(body_idx, blended);
        }

        BodySolveState {
            body_anchor_model: mat4_translation(bones.get_global_transform(body_idx)),
            head_residual_model,
        }
    }

    #[expect(
        clippy::too_many_arguments,
        reason = "手臂 IK 热路径直接借用骨架与标定值，避免逐帧上下文分配"
    )]
    fn solve_arm_ik(
        &mut self,
        bones: &mut BoneManager,
        shoulder_idx: Option<usize>,
        arm_idx: Option<usize>,
        elbow_idx: Option<usize>,
        wrist_idx: Option<usize>,
        target: &VrTrackedPose,
        arm_ik_calibration: &ArmIkCalibration,
        calibration: &BodyTrackingCalibration,
        head_residual_model: Vec3,
        strength: f32,
        is_left: bool,
    ) -> ArmSolveResult {
        if !target.valid {
            return ArmSolveResult::default();
        }
        let (arm_idx, elbow_idx, wrist_idx) = match (arm_idx, elbow_idx, wrist_idx) {
            (Some(arm), Some(elbow), Some(wrist)) => (arm, elbow, wrist),
            _ => return ArmSolveResult::default(),
        };

        let arm_pos = mat4_translation(bones.get_global_transform(arm_idx));
        let lower_chain = LowerArmChain::from_bones(bones, elbow_idx, wrist_idx);
        let elbow_pos = lower_chain
            .old_positions
            .first()
            .copied()
            .unwrap_or_else(|| mat4_translation(bones.get_global_transform(elbow_idx)));
        let upper_len = (elbow_pos - arm_pos).length();
        let lower_len = lower_chain.total_length;
        if upper_len < 1e-4 || lower_len < 1e-4 {
            return ArmSolveResult::default();
        }

        let side = HandSide::from_left(is_left);
        let wrist_target = self.resolve_wrist_target(
            bones,
            wrist_idx,
            target,
            side,
            manual_wrist_offset(arm_ik_calibration, side),
            arm_ik_calibration.hand_face_flip,
            manual_wrist_rotation_offset(arm_ik_calibration, side),
        );
        let arm_origin = self.resolve_arm_origin(
            bones,
            shoulder_idx,
            arm_idx,
            wrist_target.position,
            calibration,
            head_residual_model,
            upper_len + lower_len,
            strength,
            is_left,
        );
        let target_pos = wrist_target.position;
        let to_target = target_pos - arm_origin;
        let chain_len = upper_len + lower_len;
        let target_dist = to_target.length().min(chain_len * 0.999);
        if target_dist < 1e-4 {
            return ArmSolveResult::default();
        }

        let forward = to_target / to_target.length();
        let elbow_offset = elbow_pos - arm_origin;
        let elbow_proj = forward * elbow_offset.dot(forward);
        let hint_raw = elbow_offset - elbow_proj;
        let hint_dir = if hint_raw.length_squared() > 1e-4 {
            hint_raw.normalize()
        } else {
            let default_hint = if is_left {
                Vec3::new(-0.3, -0.5, -0.7)
            } else {
                Vec3::new(0.3, -0.5, -0.7)
            };
            let proj = forward * default_hint.dot(forward);
            (default_hint - proj).normalize_or_zero()
        };

        let cos_a = ((upper_len * upper_len + target_dist * target_dist - lower_len * lower_len)
            / (2.0 * upper_len * target_dist))
            .clamp(-1.0, 1.0);
        let angle_a = cos_a.acos();

        let elbow_new = arm_origin
            + forward * (angle_a.cos() * upper_len)
            + hint_dir * (angle_a.sin() * upper_len);
        let elbow_to_target = (target_pos - elbow_new).normalize_or_zero();
        let wrist_new = elbow_new + elbow_to_target * lower_len;
        let lower_chain_targets = lower_chain.target_positions(elbow_new, wrist_new);

        let solved_wrist_model = self.apply_arm_result(
            bones,
            arm_idx,
            arm_origin,
            elbow_new,
            &lower_chain,
            &lower_chain_targets,
            &wrist_target,
            arm_ik_calibration.forearm_twist_ratio.clamp(0.0, 1.0),
            strength,
        );

        ArmSolveResult {
            auto_wrist_offset_model: wrist_target.auto_wrist_offset_model,
            wrist_target_model: wrist_target.position,
            solved_wrist_model,
            wrist_error_cm: wrist_error_cm(solved_wrist_model, wrist_target.position),
        }
    }

    #[expect(
        clippy::too_many_arguments,
        reason = "应用 IK 结果需要一组紧密相关的骨骼索引且不产生临时分配"
    )]
    fn apply_arm_result(
        &self,
        bones: &mut BoneManager,
        arm_idx: usize,
        arm_origin: Vec3,
        new_elbow: Vec3,
        lower_chain: &LowerArmChain,
        lower_chain_targets: &[Vec3],
        wrist_target: &WristTarget,
        forearm_twist_ratio: f32,
        strength: f32,
    ) -> Vec3 {
        let arm_transform = bones.get_global_transform(arm_idx);
        let arm_rot = mat4_rotation(arm_transform);
        let arm_position = mat4_translation(arm_transform);
        let current_elbow = lower_chain
            .indices
            .first()
            .map(|&index| mat4_translation(bones.get_global_transform(index)))
            .unwrap_or(new_elbow);
        let new_arm_rot = rotate_bone_direction(arm_position, current_elbow, new_elbow, arm_rot);
        let lower_segment_count = lower_chain.segment_count().max(1) as f32;

        bones.set_global_transform(
            arm_idx,
            Mat4::from_rotation_translation(
                arm_rot.slerp(new_arm_rot, strength.min(1.0)),
                if strength >= 1.0 {
                    arm_origin
                } else {
                    arm_position.lerp(arm_origin, strength)
                },
            ),
        );

        for (segment_index, &bone_idx) in lower_chain.indices.iter().enumerate() {
            let current_transform = bones.get_global_transform(bone_idx);
            let current_position = mat4_translation(current_transform);
            let current_rotation = mat4_rotation(current_transform);
            let target_rotation = if segment_index + 1 < lower_chain.indices.len() {
                let child_idx = lower_chain.indices[segment_index + 1];
                let current_child_position =
                    mat4_translation(bones.get_global_transform(child_idx));
                let target_direction = (lower_chain_targets[segment_index + 1]
                    - lower_chain_targets[segment_index])
                    .normalize_or_zero();
                let current_segment_length = (current_child_position - current_position).length();
                let desired_child_position =
                    current_position + target_direction * current_segment_length;
                let solved_rotation = rotate_bone_direction(
                    current_position,
                    current_child_position,
                    desired_child_position,
                    current_rotation,
                );
                let forearm_axis_world =
                    (desired_child_position - current_position).normalize_or_zero();
                let twist_share = forearm_twist_ratio
                    * ((segment_index + 1) as f32 / lower_segment_count).clamp(0.0, 1.0);
                distribute_forearm_twist(
                    solved_rotation,
                    wrist_target.rotation,
                    forearm_axis_world,
                    twist_share,
                )
            } else {
                wrist_target.rotation
            };

            bones.set_global_transform(
                bone_idx,
                Mat4::from_rotation_translation(
                    current_rotation.slerp(target_rotation, strength.min(1.0)),
                    current_position,
                ),
            );
        }

        lower_chain
            .indices
            .last()
            .map(|&index| mat4_translation(bones.get_global_transform(index)))
            .unwrap_or(new_elbow)
    }

    #[expect(
        clippy::too_many_arguments,
        reason = "手臂原点求解直接读取骨架状态以保持热路径无分配"
    )]
    fn resolve_arm_origin(
        &self,
        bones: &mut BoneManager,
        shoulder_idx: Option<usize>,
        arm_idx: usize,
        wrist_target_position: Vec3,
        calibration: &BodyTrackingCalibration,
        head_residual_model: Vec3,
        chain_len: f32,
        strength: f32,
        is_left: bool,
    ) -> Vec3 {
        let fallback_origin = bone_bind_position(bones, arm_idx)
            .unwrap_or_else(|| mat4_translation(bones.get_global_transform(arm_idx)));
        let mut origin = shoulder_idx
            .and_then(|index| bone_bind_position(bones, index))
            .unwrap_or(fallback_origin);

        let shoulder_follow = Vec3::new(
            head_residual_model.x,
            head_residual_model.y * 0.5,
            head_residual_model.z,
        ) * calibration.shoulder_follow_gain;
        origin += shoulder_follow;

        let to_target = wrist_target_position - origin;
        let overflow = (to_target.length() - chain_len).max(0.0);
        if overflow > 1e-4 {
            let side_sign = if is_left { -1.0 } else { 1.0 };
            let lateral_bias = Vec3::new(
                side_sign * calibration.shoulder_width_model * 0.05,
                0.0,
                -calibration.shoulder_depth_model * 0.15,
            );
            origin += (to_target.normalize_or_zero() + lateral_bias).normalize_or_zero()
                * (overflow * calibration.shoulder_follow_gain)
                    .min(calibration.shoulder_depth_model);
        }

        if let Some(shoulder_idx) = shoulder_idx {
            let current_transform = bones.get_global_transform(shoulder_idx);
            let current_rotation = mat4_rotation(current_transform);
            let current_position = mat4_translation(current_transform);
            let target_transform = if strength >= 1.0 {
                Mat4::from_rotation_translation(current_rotation, origin)
            } else {
                Mat4::from_rotation_translation(
                    current_rotation,
                    current_position.lerp(origin, strength),
                )
            };
            bones.set_global_transform(shoulder_idx, target_transform);
            mat4_translation(bones.get_global_transform(arm_idx))
        } else {
            origin
        }
    }

    fn body_anchor_index(&self) -> Option<usize> {
        self.cache
            .center
            .or(self.cache.groove)
            .or(self.cache.hips)
            .or(self.cache.root)
            .or(self.cache.upper_body)
            .or(self.cache.chest)
            .or(self.cache.upper_chest)
    }

    #[expect(
        clippy::too_many_arguments,
        reason = "腕部目标由实时追踪与标定共同决定，参数均为无分配借用或小值"
    )]
    fn resolve_wrist_target(
        &mut self,
        bones: &BoneManager,
        wrist_idx: usize,
        target: &VrTrackedPose,
        side: HandSide,
        manual_wrist_offset_model: Vec3,
        hand_face_flip: bool,
        manual_wrist_rotation_offset_model: Quat,
    ) -> WristTarget {
        let bind_pose = self.derive_hand_bind_pose(bones, wrist_idx, side);
        let mut rotation_offset =
            (bind_pose.rotation_offset * controller_mount_rotation(side)).normalize();
        if hand_face_flip {
            rotation_offset =
                (rotation_offset * Quat::from_rotation_y(std::f32::consts::PI)).normalize();
        }
        rotation_offset = (rotation_offset * manual_wrist_rotation_offset_model).normalize();
        WristTarget {
            position: target.position
                + target.rotation * bind_pose.position_offset
                + manual_wrist_offset_model,
            rotation: (target.rotation * rotation_offset).normalize(),
            auto_wrist_offset_model: bind_pose.wrist_from_palm_model,
        }
    }

    fn derive_hand_bind_pose(
        &mut self,
        bones: &BoneManager,
        wrist_idx: usize,
        side: HandSide,
    ) -> HandBindPose {
        if let Some(bind_pose) = derive_hand_bind_pose_from_finger_axes(bones, wrist_idx, side) {
            return bind_pose;
        }

        if let Some(bind_pose) = derive_hand_bind_pose_from_wrist_children(bones, wrist_idx, side) {
            return bind_pose;
        }

        self.warn_zero_wrist_offset_once(side);
        fallback_hand_bind_pose(side)
    }

    fn warn_zero_wrist_offset_once(&mut self, side: HandSide) {
        let warned = match side {
            HandSide::Left => &mut self.left_zero_wrist_offset_warned,
            HandSide::Right => &mut self.right_zero_wrist_offset_warned,
        };
        if *warned {
            return;
        }

        *warned = true;
        log::warn!(
            "VR IK could not derive a wrist offset for {:?} hand; falling back to zero palm-to-wrist offset",
            side
        );
    }
}
