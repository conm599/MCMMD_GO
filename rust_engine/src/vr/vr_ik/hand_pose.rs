//! VR 手部绑定姿态推导、前臂扭转分配与数学辅助函数。

use glam::{Mat3, Mat4, Quat, Vec3};

use crate::skeleton::BoneManager;
use crate::vrm_runtime::ArmIkCalibration;

use super::{HandBindPose, HandSide, XR_TO_MODEL_SCALE};

const MODEL_TO_WORLD_SCALE: f32 = 1.0 / XR_TO_MODEL_SCALE;
pub(super) const LEFT_THUMB_ROOT_NAMES: &[&str] = &[
    "左親指０",
    "左親指１",
    "leftThumbMetacarpal",
    "leftThumbProximal",
    "leftThumb1",
];
pub(super) const RIGHT_THUMB_ROOT_NAMES: &[&str] = &[
    "右親指０",
    "右親指１",
    "rightThumbMetacarpal",
    "rightThumbProximal",
    "rightThumb1",
];
pub(super) const LEFT_INDEX_ROOT_NAMES: &[&str] = &["左人指１", "leftIndexProximal", "leftIndex1"];
pub(super) const RIGHT_INDEX_ROOT_NAMES: &[&str] = &["右人指１", "rightIndexProximal", "rightIndex1"];
pub(super) const LEFT_MIDDLE_ROOT_NAMES: &[&str] = &["左中指１", "leftMiddleProximal", "leftMiddle1"];
pub(super) const RIGHT_MIDDLE_ROOT_NAMES: &[&str] = &["右中指１", "rightMiddleProximal", "rightMiddle1"];
pub(super) const LEFT_RING_ROOT_NAMES: &[&str] = &["左薬指１", "leftRingProximal", "leftRing1"];
pub(super) const RIGHT_RING_ROOT_NAMES: &[&str] = &["右薬指１", "rightRingProximal", "rightRing1"];
pub(super) const LEFT_LITTLE_ROOT_NAMES: &[&str] = &["左小指１", "leftLittleProximal", "leftLittle1"];
pub(super) const RIGHT_LITTLE_ROOT_NAMES: &[&str] = &["右小指１", "rightLittleProximal", "rightLittle1"];

#[inline]
pub(super) fn mat4_translation(m: Mat4) -> Vec3 {
    m.w_axis.truncate()
}

#[inline]
pub(super) fn mat4_rotation(m: Mat4) -> Quat {
    Quat::from_mat4(&m)
}

pub(super) fn bone_bind_position(bones: &BoneManager, index: usize) -> Option<Vec3> {
    bones.get_bone(index).map(|bone| bone.initial_position)
}

pub(super) fn bone_bind_global_rotation(bones: &BoneManager, index: usize) -> Quat {
    bones
        .get_bone(index)
        .map(|bone| (bone.parent_rest_rotation * bone.rest_rotation).normalize())
        .unwrap_or(Quat::IDENTITY)
}

pub(super) fn extract_yaw_rotation(rotation: Quat) -> Quat {
    let forward = rotation * Vec3::NEG_Z;
    let planar = Vec3::new(forward.x, 0.0, forward.z);
    if planar.length_squared() <= 1e-6 {
        Quat::IDENTITY
    } else {
        let yaw = planar.x.atan2(-planar.z);
        Quat::from_rotation_y(yaw)
    }
}

pub(super) fn clamp_scalar(value: f32, limit: f32) -> f32 {
    if !value.is_finite() {
        return 0.0;
    }
    if !limit.is_finite() || limit <= 1e-6 {
        value
    } else {
        value.clamp(-limit, limit)
    }
}

pub(super) fn wrist_error_cm(actual_wrist_model: Vec3, wrist_target_model: Vec3) -> f32 {
    (actual_wrist_model - wrist_target_model).length() * MODEL_TO_WORLD_SCALE * 100.0
}

pub(super) fn manual_wrist_offset(calibration: &ArmIkCalibration, side: HandSide) -> Vec3 {
    match side {
        HandSide::Left => calibration.left.wrist_offset_model,
        HandSide::Right => calibration.right.wrist_offset_model,
    }
}

pub(super) fn manual_wrist_rotation_offset(calibration: &ArmIkCalibration, side: HandSide) -> Quat {
    match side {
        HandSide::Left => calibration.left.wrist_rotation_offset_model,
        HandSide::Right => calibration.right.wrist_rotation_offset_model,
    }
}

pub(super) fn rotate_bone_direction(from: Vec3, old_to: Vec3, new_to: Vec3, current_rot: Quat) -> Quat {
    let old_dir = (old_to - from).normalize_or_zero();
    let new_dir = (new_to - from).normalize_or_zero();
    if old_dir.length_squared() < 1e-6 || new_dir.length_squared() < 1e-6 {
        return current_rot;
    }
    let delta = Quat::from_rotation_arc(old_dir, new_dir);
    (delta * current_rot).normalize()
}

pub(super) fn distribute_forearm_twist(
    lower_arm_rotation: Quat,
    wrist_rotation: Quat,
    forearm_axis_world: Vec3,
    forearm_twist_ratio: f32,
) -> Quat {
    if forearm_twist_ratio <= 1e-6 || forearm_axis_world.length_squared() <= 1e-6 {
        return lower_arm_rotation;
    }

    let relative_to_wrist = (lower_arm_rotation.inverse() * wrist_rotation).normalize();
    let forearm_axis_local =
        (lower_arm_rotation.inverse() * forearm_axis_world).normalize_or_zero();
    if forearm_axis_local.length_squared() <= 1e-6 {
        return lower_arm_rotation;
    }

    let twist_local = extract_twist(relative_to_wrist, forearm_axis_local);
    let partial_twist_local =
        Quat::IDENTITY.slerp(twist_local, forearm_twist_ratio.clamp(0.0, 1.0));
    (lower_arm_rotation * partial_twist_local).normalize()
}

fn extract_twist(rotation: Quat, axis_local: Vec3) -> Quat {
    let axis_local = axis_local.normalize_or_zero();
    if axis_local.length_squared() <= 1e-6 {
        return Quat::IDENTITY;
    }

    let imag = Vec3::new(rotation.x, rotation.y, rotation.z);
    let projected = axis_local * imag.dot(axis_local);
    let twist = Quat::from_xyzw(projected.x, projected.y, projected.z, rotation.w);
    if twist.length_squared() <= 1e-6 {
        Quat::IDENTITY
    } else {
        twist.normalize()
    }
}

pub(super) fn find_first_existing(bones: &BoneManager, names: &[&str]) -> Option<usize> {
    names.iter().find_map(|name| bones.find_bone_by_name(name))
}

pub(super) fn controller_mount_rotation(side: HandSide) -> Quat {
    match side {
        HandSide::Left | HandSide::Right => Quat::from_rotation_y(std::f32::consts::PI),
    }
}

pub(super) fn derive_hand_bind_pose_from_finger_axes(
    bones: &BoneManager,
    wrist_idx: usize,
    side: HandSide,
) -> Option<HandBindPose> {
    let wrist_pos = bones
        .get_bone(wrist_idx)
        .map(|bone| bone.initial_position)
        .unwrap_or(Vec3::ZERO);
    let finger_roots = hand_finger_root_positions(bones, side);
    if finger_roots.is_empty() {
        return None;
    }
    let thumb_pos = hand_thumb_root_position(bones, side);
    let little_pos = hand_little_root_position(bones, side);

    let knuckle_center = average_points(&finger_roots)?;
    let finger_dir = normalize_with_fallback(knuckle_center - wrist_pos, Vec3::Y);
    let little_to_thumb =
        derive_little_to_thumb_axis(wrist_pos, thumb_pos, little_pos, finger_dir, side);
    let z_axis = (-little_to_thumb).normalize_or_zero();
    let x_axis = finger_dir.cross(z_axis).normalize_or_zero();
    let y_axis = z_axis.cross(x_axis).normalize_or_zero();

    if x_axis.length_squared() > 1e-6
        && y_axis.length_squared() > 1e-6
        && z_axis.length_squared() > 1e-6
    {
        let rotation_offset = Quat::from_mat3(&Mat3::from_cols(x_axis, y_axis, z_axis)).normalize();
        let palm_anchor = derive_palm_anchor(wrist_pos, knuckle_center, thumb_pos, little_pos);
        let wrist_from_palm = wrist_pos - palm_anchor;
        let position_offset =
            controller_mount_rotation(side).inverse() * rotation_offset.inverse() * wrist_from_palm;
        Some(HandBindPose {
            rotation_offset,
            position_offset,
            wrist_from_palm_model: wrist_from_palm,
        })
    } else {
        None
    }
}

pub(super) fn derive_hand_bind_pose_from_wrist_children(
    bones: &BoneManager,
    wrist_idx: usize,
    side: HandSide,
) -> Option<HandBindPose> {
    let wrist_pos = bones
        .get_bone(wrist_idx)
        .map(|bone| bone.initial_position)
        .unwrap_or(Vec3::ZERO);
    let child_positions = filtered_wrist_child_positions(bones, wrist_idx);
    let palm_anchor = average_points(&child_positions)?;
    let wrist_from_palm = wrist_pos - palm_anchor;
    let fallback = fallback_hand_bind_pose(side);
    let position_offset = controller_mount_rotation(side).inverse()
        * fallback.rotation_offset.inverse()
        * wrist_from_palm;

    Some(HandBindPose {
        position_offset,
        wrist_from_palm_model: wrist_from_palm,
        ..fallback
    })
}

fn filtered_wrist_child_positions(bones: &BoneManager, wrist_idx: usize) -> Vec<Vec3> {
    let mut preferred = Vec::new();
    let mut fallback = Vec::new();

    for &child_idx in bones.children_of(wrist_idx) {
        let Some(child) = bones.get_bone(child_idx) else {
            continue;
        };
        if should_ignore_wrist_child(child) {
            continue;
        }
        let offset = child.initial_position
            - bones
                .get_bone(wrist_idx)
                .map(|bone| bone.initial_position)
                .unwrap_or(Vec3::ZERO);
        if offset.length_squared() <= 1e-6 {
            continue;
        }

        fallback.push(child.initial_position);
        if looks_like_palm_child_name(&child.name) {
            preferred.push(child.initial_position);
        }
    }

    if preferred.is_empty() {
        fallback
    } else {
        preferred
    }
}

fn should_ignore_wrist_child(bone: &crate::skeleton::BoneLink) -> bool {
    if bone.append_config.is_some() || bone.is_append_rotate() || bone.is_append_translate() {
        return true;
    }

    let lower_name = bone.name.to_lowercase();
    [
        "捩",
        "捻",
        "twist",
        "helper",
        "dummy",
        "attachment",
        "attach",
        "slot",
        "rigid",
        "physics",
        "cloth",
        "skirt",
        "hair",
        "髪",
        "袖",
        "補助",
        "アクセ",
        "weapon",
        "武器",
    ]
    .iter()
    .any(|token| lower_name.contains(token))
}

fn looks_like_palm_child_name(name: &str) -> bool {
    let lower_name = name.to_lowercase();
    [
        "palm",
        "thumb",
        "index",
        "middle",
        "ring",
        "little",
        "finger",
        "metacarpal",
        "proximal",
        "親指",
        "人指",
        "中指",
        "薬指",
        "小指",
        "指",
        "掌",
    ]
    .iter()
    .any(|token| lower_name.contains(token))
}

pub(super) fn collect_parent_chain(
    bones: &BoneManager,
    ancestor_idx: usize,
    descendant_idx: usize,
) -> Option<Vec<usize>> {
    let mut reversed = Vec::new();
    let mut current = descendant_idx;

    for _ in 0..bones.bone_count() {
        reversed.push(current);
        if current == ancestor_idx {
            reversed.reverse();
            return Some(reversed);
        }
        current = bones.get_bone(current)?.parent_id()?;
    }

    None
}

pub(super) fn fallback_hand_bind_pose(side: HandSide) -> HandBindPose {
    let side_sign = side.side_sign();
    HandBindPose {
        rotation_offset: Quat::from_rotation_z(-side_sign * std::f32::consts::FRAC_PI_2),
        position_offset: Vec3::ZERO,
        wrist_from_palm_model: Vec3::ZERO,
    }
}

fn hand_thumb_root_position(bones: &BoneManager, side: HandSide) -> Option<Vec3> {
    let names = match side {
        HandSide::Left => LEFT_THUMB_ROOT_NAMES,
        HandSide::Right => RIGHT_THUMB_ROOT_NAMES,
    };
    first_existing_initial_position(bones, names)
}

fn hand_little_root_position(bones: &BoneManager, side: HandSide) -> Option<Vec3> {
    let names = match side {
        HandSide::Left => LEFT_LITTLE_ROOT_NAMES,
        HandSide::Right => RIGHT_LITTLE_ROOT_NAMES,
    };
    first_existing_initial_position(bones, names)
}

fn hand_finger_root_positions(bones: &BoneManager, side: HandSide) -> Vec<Vec3> {
    let finger_sets = match side {
        HandSide::Left => [
            LEFT_INDEX_ROOT_NAMES,
            LEFT_MIDDLE_ROOT_NAMES,
            LEFT_RING_ROOT_NAMES,
            LEFT_LITTLE_ROOT_NAMES,
        ],
        HandSide::Right => [
            RIGHT_INDEX_ROOT_NAMES,
            RIGHT_MIDDLE_ROOT_NAMES,
            RIGHT_RING_ROOT_NAMES,
            RIGHT_LITTLE_ROOT_NAMES,
        ],
    };

    finger_sets
        .into_iter()
        .filter_map(|names| first_existing_initial_position(bones, names))
        .collect()
}

fn first_existing_initial_position(bones: &BoneManager, names: &[&str]) -> Option<Vec3> {
    names.iter().find_map(|name| {
        bones
            .find_bone_by_name(name)
            .and_then(|index| bones.get_bone(index))
            .map(|bone| bone.initial_position)
    })
}

fn average_points(points: &[Vec3]) -> Option<Vec3> {
    if points.is_empty() {
        None
    } else {
        Some(points.iter().copied().sum::<Vec3>() / points.len() as f32)
    }
}

fn normalize_with_fallback(value: Vec3, fallback: Vec3) -> Vec3 {
    let normalized = value.normalize_or_zero();
    if normalized.length_squared() > 1e-6 {
        normalized
    } else {
        fallback
    }
}

fn derive_little_to_thumb_axis(
    wrist_pos: Vec3,
    thumb_pos: Option<Vec3>,
    little_pos: Option<Vec3>,
    finger_dir: Vec3,
    side: HandSide,
) -> Vec3 {
    let raw = match (thumb_pos, little_pos) {
        (Some(thumb), Some(little)) => thumb - little,
        (Some(thumb), None) => thumb - wrist_pos,
        (None, Some(little)) => wrist_pos - little,
        (None, None) => Vec3::new(side.side_sign(), 0.0, 0.0),
    };

    let projected = raw - finger_dir * raw.dot(finger_dir);
    normalize_with_fallback(projected, Vec3::new(side.side_sign(), 0.0, 0.0))
}

fn derive_palm_anchor(
    wrist_pos: Vec3,
    knuckle_center: Vec3,
    thumb_pos: Option<Vec3>,
    little_pos: Option<Vec3>,
) -> Vec3 {
    let knuckle_anchor = wrist_pos.lerp(knuckle_center, 0.42);
    match (thumb_pos, little_pos) {
        (Some(thumb), Some(little)) => {
            let span_center = (thumb + little) * 0.5;
            knuckle_anchor.lerp(span_center, 0.35)
        }
        _ => knuckle_anchor,
    }
}
