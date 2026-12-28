use super::hand_pose::{
    LEFT_INDEX_ROOT_NAMES, LEFT_LITTLE_ROOT_NAMES, LEFT_MIDDLE_ROOT_NAMES,
    LEFT_RING_ROOT_NAMES, LEFT_THUMB_ROOT_NAMES, RIGHT_INDEX_ROOT_NAMES,
    RIGHT_LITTLE_ROOT_NAMES, RIGHT_MIDDLE_ROOT_NAMES, RIGHT_RING_ROOT_NAMES,
    RIGHT_THUMB_ROOT_NAMES,
};
use super::*;
use crate::skeleton::{AppendConfig, BoneFlags, BoneLink, BoneManager};

#[test]
fn derive_hand_bind_pose_should_use_finger_axes_for_rotation() {
    let (bones, wrist_idx) = make_test_hand_bind_pose(
        HandSide::Right,
        Vec3::new(0.55, 0.8, 0.0),
        Vec3::new(0.3, 1.0, 0.0),
        Vec3::new(0.1, 1.0, 0.0),
        Vec3::new(-0.1, 1.0, 0.0),
        Vec3::new(-0.3, 1.0, 0.0),
    );
    let bind_pose =
        derive_hand_bind_pose_from_finger_axes(&bones, wrist_idx, HandSide::Right).unwrap();

    let x_axis = bind_pose.rotation_offset * Vec3::X;
    let y_axis = bind_pose.rotation_offset * Vec3::Y;
    let z_axis = bind_pose.rotation_offset * Vec3::Z;
    assert_vec3_eq(y_axis, Vec3::new(0.0, 1.0, 0.0));
    assert_vec3_eq(z_axis, Vec3::new(-1.0, 0.0, 0.0));
    assert_vec3_eq(x_axis, Vec3::new(0.0, 0.0, 1.0));
}

#[test]
fn resolve_wrist_target_should_apply_geometry_derived_bind_pose() {
    let (bones, wrist_idx) = make_test_hand_bind_pose(
        HandSide::Right,
        Vec3::new(0.55, 0.8, 0.0),
        Vec3::new(0.3, 1.0, 0.0),
        Vec3::new(0.1, 1.0, 0.0),
        Vec3::new(-0.1, 1.0, 0.0),
        Vec3::new(-0.3, 1.0, 0.0),
    );
    let target = VrTrackedPose {
        position: Vec3::new(4.0, 5.0, 6.0),
        rotation: Quat::from_rotation_y(std::f32::consts::FRAC_PI_2),
        valid: true,
    };

    let bind_pose =
        derive_hand_bind_pose_from_finger_axes(&bones, wrist_idx, HandSide::Right).unwrap();
    let mut solver = VrIkSolver::new();
    let wrist_target = solver.resolve_wrist_target(
        &bones,
        wrist_idx,
        &target,
        HandSide::Right,
        Vec3::ZERO,
        false,
        Quat::IDENTITY,
    );
    let expected_rotation = target.rotation
        * bind_pose.rotation_offset
        * controller_mount_rotation(HandSide::Right);
    let expected_position = target.position + target.rotation * bind_pose.position_offset;

    assert_vec3_eq(wrist_target.position, expected_position);
    assert_quat_eq(wrist_target.rotation, expected_rotation);
    assert_vec3_eq(
        wrist_target.auto_wrist_offset_model,
        bind_pose.wrist_from_palm_model,
    );
}

#[test]
fn resolve_wrist_target_should_add_manual_wrist_offset_after_geometry_offset() {
    let (bones, wrist_idx) = make_test_hand_bind_pose(
        HandSide::Right,
        Vec3::new(0.55, 0.8, 0.0),
        Vec3::new(0.3, 1.0, 0.0),
        Vec3::new(0.1, 1.0, 0.0),
        Vec3::new(-0.1, 1.0, 0.0),
        Vec3::new(-0.3, 1.0, 0.0),
    );
    let mut solver = VrIkSolver::new();
    let manual_offset = Vec3::new(0.25, -0.1, 0.05);
    let target = VrTrackedPose {
        position: Vec3::new(4.0, 5.0, 6.0),
        rotation: Quat::from_rotation_y(std::f32::consts::FRAC_PI_2),
        valid: true,
    };

    let bind_pose =
        derive_hand_bind_pose_from_finger_axes(&bones, wrist_idx, HandSide::Right).unwrap();
    let wrist_target = solver.resolve_wrist_target(
        &bones,
        wrist_idx,
        &target,
        HandSide::Right,
        manual_offset,
        false,
        Quat::IDENTITY,
    );

    assert_vec3_eq(
        wrist_target.position,
        target.position + target.rotation * bind_pose.position_offset + manual_offset,
    );
    assert_vec3_eq(
        wrist_target.auto_wrist_offset_model,
        bind_pose.wrist_from_palm_model,
    );
}

#[test]
fn controller_mount_rotation_should_flip_palm_normal_without_changing_finger_axis() {
    let bind_pose = fallback_hand_bind_pose(HandSide::Right);
    let corrected =
        (bind_pose.rotation_offset * controller_mount_rotation(HandSide::Right)).normalize();

    let raw_finger = bind_pose.rotation_offset * Vec3::Y;
    let corrected_finger = corrected * Vec3::Y;
    let raw_palm = bind_pose.rotation_offset * Vec3::X;
    let corrected_palm = corrected * Vec3::X;

    assert_vec3_eq(corrected_finger, raw_finger);
    assert_vec3_eq(corrected_palm, -raw_palm);
}

#[test]
fn resolve_wrist_target_should_flip_palm_normal_after_bind_pose_when_requested() {
    let (bones, wrist_idx) = make_test_hand_bind_pose(
        HandSide::Right,
        Vec3::new(0.55, 0.8, 0.0),
        Vec3::new(0.3, 1.0, 0.0),
        Vec3::new(0.1, 1.0, 0.0),
        Vec3::new(-0.1, 1.0, 0.0),
        Vec3::new(-0.3, 1.0, 0.0),
    );
    let target = VrTrackedPose {
        position: Vec3::ZERO,
        rotation: Quat::from_rotation_z(std::f32::consts::FRAC_PI_4),
        valid: true,
    };
    let mut solver = VrIkSolver::new();
    let normal = solver.resolve_wrist_target(
        &bones,
        wrist_idx,
        &target,
        HandSide::Right,
        Vec3::ZERO,
        false,
        Quat::IDENTITY,
    );
    let flipped = solver.resolve_wrist_target(
        &bones,
        wrist_idx,
        &target,
        HandSide::Right,
        Vec3::ZERO,
        true,
        Quat::IDENTITY,
    );

    let normal_finger = normal.rotation * Vec3::Y;
    let flipped_finger = flipped.rotation * Vec3::Y;
    let normal_palm = normal.rotation * Vec3::X;
    let flipped_palm = flipped.rotation * Vec3::X;

    assert_vec3_eq(flipped_finger, normal_finger);
    assert_vec3_eq(flipped_palm, -normal_palm);
}

#[test]
fn resolve_wrist_target_should_apply_manual_rotation_offset_after_bind_pose() {
    let (bones, wrist_idx) = make_test_hand_bind_pose(
        HandSide::Right,
        Vec3::new(0.55, 0.8, 0.0),
        Vec3::new(0.3, 1.0, 0.0),
        Vec3::new(0.1, 1.0, 0.0),
        Vec3::new(-0.1, 1.0, 0.0),
        Vec3::new(-0.3, 1.0, 0.0),
    );
    let target = VrTrackedPose {
        position: Vec3::ZERO,
        rotation: Quat::from_rotation_z(std::f32::consts::FRAC_PI_4),
        valid: true,
    };
    let adjust = Quat::from_rotation_z(std::f32::consts::FRAC_PI_2);
    let mut solver = VrIkSolver::new();
    let base = solver.resolve_wrist_target(
        &bones,
        wrist_idx,
        &target,
        HandSide::Right,
        Vec3::ZERO,
        false,
        Quat::IDENTITY,
    );
    let adjusted = solver.resolve_wrist_target(
        &bones,
        wrist_idx,
        &target,
        HandSide::Right,
        Vec3::ZERO,
        false,
        adjust,
    );

    assert_quat_eq(adjusted.rotation, (base.rotation * adjust).normalize());
}

#[test]
fn fallback_bind_pose_should_still_define_hand_forward_rotation() {
    let bind_pose = fallback_hand_bind_pose(HandSide::Left);
    assert_vec3_eq(
        bind_pose.rotation_offset * Vec3::Y,
        Vec3::new(-1.0, 0.0, 0.0),
    );
    assert_vec3_eq(bind_pose.position_offset, Vec3::ZERO);
}

#[test]
fn derive_hand_bind_pose_should_fallback_to_wrist_children_when_finger_roots_are_missing() {
    let (bones, wrist_idx, palm_a, palm_b) = make_test_wrist_children_pose(HandSide::Right);
    let bind_pose =
        derive_hand_bind_pose_from_wrist_children(&bones, wrist_idx, HandSide::Right).unwrap();
    let expected_anchor = (palm_a + palm_b) * 0.5;

    assert_vec3_eq(
        bind_pose.wrist_from_palm_model,
        Vec3::ZERO - expected_anchor,
    );
    assert!(
        bind_pose.position_offset.length_squared() > 1e-6,
        "expected non-zero fallback position offset"
    );
}

#[test]
fn derive_hand_bind_pose_should_ignore_obvious_helper_wrist_children() {
    let (bones, wrist_idx, palm_a, palm_b) =
        make_test_wrist_children_pose_with_helper(HandSide::Right);
    let bind_pose =
        derive_hand_bind_pose_from_wrist_children(&bones, wrist_idx, HandSide::Right).unwrap();
    let expected_anchor = (palm_a + palm_b) * 0.5;

    assert_vec3_eq(
        bind_pose.wrist_from_palm_model,
        Vec3::ZERO - expected_anchor,
    );
}

#[test]
fn distribute_forearm_twist_should_respect_ratio_bounds() {
    let lower_arm_rotation = Quat::IDENTITY;
    let wrist_rotation = Quat::from_rotation_y(0.8);
    let axis_world = Vec3::Y;

    let no_twist =
        distribute_forearm_twist(lower_arm_rotation, wrist_rotation, axis_world, 0.0);
    let full_twist =
        distribute_forearm_twist(lower_arm_rotation, wrist_rotation, axis_world, 1.0);

    assert_quat_eq(no_twist, lower_arm_rotation);
    assert_quat_eq(full_twist, wrist_rotation);
}

#[test]
fn solve_tracking_frame_should_move_wrist_one_to_one_when_head_and_hands_translate_together() {
    let (_, calibration) = make_tracking_test_skeleton();
    let mut solver = VrIkSolver::new();
    let rest = make_tracking_frame(
        calibration.head_rest_anchor_model,
        Vec3::new(-4.8, 11.7, 1.8),
        Vec3::new(4.8, 11.7, 1.8),
        calibration,
    );
    let delta = Vec3::new(1.25, 0.5, -0.75);
    let moved = make_tracking_frame(
        calibration.head_rest_anchor_model + delta,
        rest.left_palm.position + delta,
        rest.right_palm.position + delta,
        calibration,
    );

    let (mut rest_bones, _) = make_tracking_test_skeleton();
    let rest_debug = solver.solve_tracking_frame(&mut rest_bones, &rest, 1.0);
    let (mut moved_bones, _) = make_tracking_test_skeleton();
    let moved_debug = solver.solve_tracking_frame(&mut moved_bones, &moved, 1.0);

    assert_vec3_near(
        moved_debug.left_wrist_solved_model - rest_debug.left_wrist_solved_model,
        delta,
        0.2,
    );
    assert_vec3_near(
        moved_debug.right_wrist_solved_model - rest_debug.right_wrist_solved_model,
        delta,
        0.2,
    );
}

#[test]
fn solve_tracking_frame_should_limit_head_only_hand_drift() {
    let (_, calibration) = make_tracking_test_skeleton();
    let mut solver = VrIkSolver::new();
    let rest = make_tracking_frame(
        calibration.head_rest_anchor_model,
        Vec3::new(-4.8, 11.7, 1.8),
        Vec3::new(4.8, 11.7, 1.8),
        calibration,
    );
    let moved_head = make_tracking_frame(
        calibration.head_rest_anchor_model + Vec3::new(0.8, 0.3, -0.6),
        rest.left_palm.position,
        rest.right_palm.position,
        calibration,
    );

    let (mut rest_bones, _) = make_tracking_test_skeleton();
    let rest_debug = solver.solve_tracking_frame(&mut rest_bones, &rest, 1.0);
    let (mut moved_bones, _) = make_tracking_test_skeleton();
    let moved_debug = solver.solve_tracking_frame(&mut moved_bones, &moved_head, 1.0);

    let left_drift =
        (moved_debug.left_wrist_solved_model - rest_debug.left_wrist_solved_model).length();
    let right_drift =
        (moved_debug.right_wrist_solved_model - rest_debug.right_wrist_solved_model).length();

    assert!(
        left_drift <= 0.25,
        "left wrist drift too large: {left_drift:?}"
    );
    assert!(
        right_drift <= 0.25,
        "right wrist drift too large: {right_drift:?}"
    );
}

#[test]
fn solve_tracking_frame_should_keep_reachable_controller_motion_close_to_one_to_one() {
    let (_, calibration) = make_tracking_test_skeleton();
    let mut solver = VrIkSolver::new();
    let rest = make_tracking_frame(
        calibration.head_rest_anchor_model,
        Vec3::new(-4.8, 11.7, 1.8),
        Vec3::new(4.8, 11.7, 1.8),
        calibration,
    );
    let delta = Vec3::new(0.0, 0.0, -1.25);
    let moved_right = make_tracking_frame(
        calibration.head_rest_anchor_model,
        rest.left_palm.position,
        rest.right_palm.position + delta,
        calibration,
    );

    let (mut rest_bones, _) = make_tracking_test_skeleton();
    let rest_debug = solver.solve_tracking_frame(&mut rest_bones, &rest, 1.0);
    let (mut moved_bones, _) = make_tracking_test_skeleton();
    let moved_debug = solver.solve_tracking_frame(&mut moved_bones, &moved_right, 1.0);

    assert_vec3_near(
        moved_debug.right_wrist_solved_model - rest_debug.right_wrist_solved_model,
        delta,
        0.2,
    );
}

#[test]
fn apply_body_tracking_should_translate_one_to_one_when_follow_is_full_and_unclamped() {
    let (mut rest_bones, calibration) = make_tracking_test_skeleton();
    let (mut moved_bones, _) = make_tracking_test_skeleton();
    let mut solver = VrIkSolver::new();

    solver.ensure_cache(&rest_bones);
    solver.ensure_cache(&moved_bones);

    let strict_calibration = BodyTrackingCalibration {
        horizontal_translation_follow_gain: 1.0,
        vertical_translation_follow_gain: 1.0,
        body_translation_clamp_model: -1.0,
        ..calibration
    };
    let rest_frame = make_tracking_frame(
        calibration.head_rest_anchor_model,
        Vec3::new(-4.8, 11.7, 1.8),
        Vec3::new(4.8, 11.7, 1.8),
        strict_calibration,
    );
    let moved_head_delta = Vec3::new(1.1, 0.6, -0.9);
    let moved_frame = make_tracking_frame(
        calibration.head_rest_anchor_model + moved_head_delta,
        Vec3::new(-4.8, 11.7, 1.8),
        Vec3::new(4.8, 11.7, 1.8),
        strict_calibration,
    );

    let rest_state = solver.apply_body_tracking(&mut rest_bones, &rest_frame, 1.0);
    let moved_state = solver.apply_body_tracking(&mut moved_bones, &moved_frame, 1.0);

    assert_vec3_near(
        moved_state.body_anchor_model - rest_state.body_anchor_model,
        moved_head_delta,
        1e-5,
    );
    assert_vec3_near(moved_state.head_residual_model, Vec3::ZERO, 1e-5);
}

#[test]
fn solve_tracking_frame_should_refresh_append_twist_children_after_arm_ik() {
    let (mut bones, calibration, elbow_idx, append_idx) =
        make_tracking_test_skeleton_with_append_twist();
    let mut solver = VrIkSolver::new();
    let frame = make_tracking_frame(
        calibration.head_rest_anchor_model,
        Vec3::new(-4.8, 11.7, 1.8),
        Vec3::new(6.2, 11.9, 0.5),
        calibration,
    );

    solver.solve_tracking_frame(&mut bones, &frame, 1.0);

    let elbow_rotation = mat4_rotation(bones.get_global_transform(elbow_idx));
    let append_rotation = mat4_rotation(bones.get_global_transform(append_idx));
    let relative = (elbow_rotation.inverse() * append_rotation).normalize();
    let similarity = relative.dot(Quat::IDENTITY).abs();

    assert!(
        (1.0 - similarity) > 1e-3,
        "expected append twist child to receive a non-identity relative rotation after VR IK"
    );
}

#[test]
fn solve_tracking_frame_should_distribute_real_lower_arm_chain_helpers() {
    let (mut bones, calibration, elbow_idx, helper_idx, wrist_idx, helper_ratio) =
        make_tracking_test_skeleton_with_lower_arm_helper();
    let mut solver = VrIkSolver::new();
    let frame = make_tracking_frame(
        calibration.head_rest_anchor_model,
        Vec3::new(-4.8, 11.7, 1.8),
        Vec3::new(6.6, 11.7, 0.5),
        calibration,
    );

    solver.solve_tracking_frame(&mut bones, &frame, 1.0);

    let elbow = mat4_translation(bones.get_global_transform(elbow_idx));
    let helper = mat4_translation(bones.get_global_transform(helper_idx));
    let wrist = mat4_translation(bones.get_global_transform(wrist_idx));
    let expected_helper = elbow.lerp(wrist, helper_ratio);

    assert_vec3_near(helper, expected_helper, 2e-4);
    assert!(
        (helper - elbow).length() > 1e-4,
        "expected real helper bone to move away from elbow after IK"
    );
}

#[test]
fn solve_tracking_frame_should_preserve_lower_arm_local_translations_when_helper_chain_exists()
{
    let (mut bones, calibration, elbow_idx, helper_idx, wrist_idx, _) =
        make_tracking_test_skeleton_with_lower_arm_helper();
    let mut solver = VrIkSolver::new();
    let frame = make_tracking_frame(
        calibration.head_rest_anchor_model,
        Vec3::new(-4.8, 11.7, 1.8),
        Vec3::new(6.6, 11.7, 0.5),
        calibration,
    );
    let initial_wrist = mat4_translation(bones.get_global_transform(wrist_idx));
    let initial_local_translations = [elbow_idx, helper_idx, wrist_idx].map(|index| {
        bones
            .get_bone(index)
            .map(|bone| bone.animation_translate)
            .unwrap()
    });

    solver.solve_tracking_frame(&mut bones, &frame, 1.0);

    for (bone_idx, expected_translation) in [elbow_idx, helper_idx, wrist_idx]
        .into_iter()
        .zip(initial_local_translations)
    {
        let actual_translation = bones
            .get_bone(bone_idx)
            .map(|bone| bone.animation_translate)
            .unwrap();
        assert_vec3_near(actual_translation, expected_translation, 1e-5);
    }

    let solved_wrist = mat4_translation(bones.get_global_transform(wrist_idx));
    assert!(
        (solved_wrist - initial_wrist).length() > 1e-2,
        "expected wrist to move even though local translations stay unchanged"
    );
}

#[test]
fn solve_tracking_frame_should_report_actual_wrist_error_after_rotation_only_update() {
    let (mut bones, calibration, _, _, wrist_idx, _) =
        make_tracking_test_skeleton_with_lower_arm_helper();
    let mut solver = VrIkSolver::new();
    let frame = make_tracking_frame(
        calibration.head_rest_anchor_model,
        Vec3::new(-4.8, 11.7, 1.8),
        Vec3::new(6.6, 11.7, 0.5),
        calibration,
    );
    let wrist_target = solver.resolve_wrist_target(
        &bones,
        wrist_idx,
        &frame.right_palm,
        HandSide::Right,
        Vec3::ZERO,
        false,
        Quat::IDENTITY,
    );

    let debug = solver.solve_tracking_frame(&mut bones, &frame, 1.0);
    let expected_error = wrist_error_cm(debug.right_wrist_solved_model, wrist_target.position);

    assert!(
        (debug.right_wrist_error_cm - expected_error).abs() <= 1e-4,
        "expected reported wrist error to match actual solved wrist position"
    );
}

#[test]
fn solve_tracking_frame_should_not_accumulate_body_anchor_translation_for_identical_frames() {
    let (mut bones, calibration) = make_tracking_test_skeleton();
    let mut solver = VrIkSolver::new();
    let frame = make_tracking_frame(
        calibration.head_rest_anchor_model + Vec3::new(1.25, 0.8, -0.65),
        Vec3::new(-4.8, 11.7, 1.8),
        Vec3::new(6.6, 11.7, 0.5),
        calibration,
    );

    solver.solve_tracking_frame(&mut bones, &frame, 1.0);
    let body_idx = solver.body_anchor_index().expect("body anchor");
    let first_position = mat4_translation(bones.get_global_transform(body_idx));

    solver.solve_tracking_frame(&mut bones, &frame, 1.0);
    let second_position = mat4_translation(bones.get_global_transform(body_idx));

    assert_vec3_near(second_position, first_position, 1e-5);
}

#[test]
fn solve_tracking_frame_should_not_accumulate_body_yaw_for_identical_frames() {
    let (mut bones, calibration) = make_tracking_test_skeleton();
    let mut solver = VrIkSolver::new();
    let frame = VrTrackingFrame {
        head: VrTrackedPose {
            position: calibration.head_rest_anchor_model,
            rotation: Quat::from_rotation_y(std::f32::consts::FRAC_PI_2),
            valid: true,
        },
        left_palm: VrTrackedPose {
            position: Vec3::new(-4.8, 11.7, 1.8),
            rotation: Quat::IDENTITY,
            valid: true,
        },
        right_palm: VrTrackedPose {
            position: Vec3::new(6.6, 11.7, 0.5),
            rotation: Quat::IDENTITY,
            valid: true,
        },
        arm_ik_calibration: ArmIkCalibration::default(),
        body_calibration: BodyTrackingCalibration {
            body_yaw_follow_gain: 1.0,
            ..calibration
        },
    };

    solver.solve_tracking_frame(&mut bones, &frame, 1.0);
    let body_idx = solver.body_anchor_index().expect("body anchor");
    let first_rotation = mat4_rotation(bones.get_global_transform(body_idx));

    solver.solve_tracking_frame(&mut bones, &frame, 1.0);
    let second_rotation = mat4_rotation(bones.get_global_transform(body_idx));

    assert_quat_eq(second_rotation, first_rotation);
}

fn make_test_hand_bind_pose(
    side: HandSide,
    thumb: Vec3,
    index: Vec3,
    middle: Vec3,
    ring: Vec3,
    little: Vec3,
) -> (BoneManager, usize) {
    let mut bones = BoneManager::new();

    let mut root = BoneLink::new("root".to_string());
    root.initial_position = Vec3::ZERO;
    root.parent_index = -1;
    bones.add_bone(root);

    let wrist_name = match side {
        HandSide::Left => "左手首",
        HandSide::Right => "右手首",
    };
    let mut wrist = BoneLink::new(wrist_name.to_string());
    wrist.initial_position = Vec3::ZERO;
    wrist.parent_index = 0;
    bones.add_bone(wrist);

    let finger_names = match side {
        HandSide::Left => [
            LEFT_THUMB_ROOT_NAMES[0],
            LEFT_INDEX_ROOT_NAMES[0],
            LEFT_MIDDLE_ROOT_NAMES[0],
            LEFT_RING_ROOT_NAMES[0],
            LEFT_LITTLE_ROOT_NAMES[0],
        ],
        HandSide::Right => [
            RIGHT_THUMB_ROOT_NAMES[0],
            RIGHT_INDEX_ROOT_NAMES[0],
            RIGHT_MIDDLE_ROOT_NAMES[0],
            RIGHT_RING_ROOT_NAMES[0],
            RIGHT_LITTLE_ROOT_NAMES[0],
        ],
    };
    for (name, position) in finger_names
        .into_iter()
        .zip([thumb, index, middle, ring, little])
    {
        let mut bone = BoneLink::new(name.to_string());
        bone.initial_position = position;
        bone.parent_index = 1;
        bones.add_bone(bone);
    }

    bones.build_hierarchy();
    (bones, 1)
}

fn make_test_wrist_children_pose(side: HandSide) -> (BoneManager, usize, Vec3, Vec3) {
    let mut bones = BoneManager::new();

    let mut root = BoneLink::new("root".to_string());
    root.initial_position = Vec3::ZERO;
    root.parent_index = -1;
    bones.add_bone(root);

    let wrist_name = match side {
        HandSide::Left => "左手首",
        HandSide::Right => "右手首",
    };
    let mut wrist = BoneLink::new(wrist_name.to_string());
    wrist.initial_position = Vec3::ZERO;
    wrist.parent_index = 0;
    bones.add_bone(wrist);

    let palm_a = Vec3::new(0.2, 0.9, 0.15);
    let palm_b = Vec3::new(-0.2, 0.85, 0.2);
    for (index, position) in [palm_a, palm_b].into_iter().enumerate() {
        let mut child = BoneLink::new(format!("palm_child_{index}"));
        child.initial_position = position;
        child.parent_index = 1;
        bones.add_bone(child);
    }

    bones.build_hierarchy();
    (bones, 1, palm_a, palm_b)
}

fn make_test_wrist_children_pose_with_helper(
    side: HandSide,
) -> (BoneManager, usize, Vec3, Vec3) {
    let mut bones = BoneManager::new();

    let mut root = BoneLink::new("root".to_string());
    root.initial_position = Vec3::ZERO;
    root.parent_index = -1;
    bones.add_bone(root);

    let wrist_name = match side {
        HandSide::Left => "左手首",
        HandSide::Right => "右手首",
    };
    let mut wrist = BoneLink::new(wrist_name.to_string());
    wrist.initial_position = Vec3::ZERO;
    wrist.parent_index = 0;
    bones.add_bone(wrist);

    let helper = Vec3::new(0.0, 0.1, -0.7);
    let palm_a = Vec3::new(0.2, 0.9, 0.15);
    let palm_b = Vec3::new(-0.2, 0.85, 0.2);
    let helper_name = match side {
        HandSide::Left => "左手捩",
        HandSide::Right => "右手捩",
    };
    for (name, position) in [
        (helper_name.to_string(), helper),
        ("palm_child_0".to_string(), palm_a),
        ("rightIndexProximal".to_string(), palm_b),
    ] {
        let mut child = BoneLink::new(name);
        child.initial_position = position;
        child.parent_index = 1;
        bones.add_bone(child);
    }

    bones.build_hierarchy();
    (bones, 1, palm_a, palm_b)
}

fn make_tracking_test_skeleton() -> (BoneManager, BodyTrackingCalibration) {
    let mut bones = BoneManager::new();

    let mut root = BoneLink::new("root".to_string());
    root.initial_position = Vec3::ZERO;
    root.parent_index = -1;
    bones.add_bone(root);

    let mut upper_body = BoneLink::new("上半身".to_string());
    upper_body.initial_position = Vec3::new(0.0, 10.0, 0.0);
    upper_body.parent_index = 0;
    bones.add_bone(upper_body);

    let mut chest = BoneLink::new("上半身2".to_string());
    chest.initial_position = Vec3::new(0.0, 12.0, 0.0);
    chest.parent_index = 1;
    bones.add_bone(chest);

    let mut neck = BoneLink::new("首".to_string());
    neck.initial_position = Vec3::new(0.0, 15.0, 0.0);
    neck.parent_index = 2;
    bones.add_bone(neck);

    let mut head = BoneLink::new("頭".to_string());
    head.initial_position = Vec3::new(0.0, 17.0, 0.0);
    head.parent_index = 3;
    bones.add_bone(head);

    add_tracking_arm(&mut bones, HandSide::Left, 2, -1.0);
    add_tracking_arm(&mut bones, HandSide::Right, 2, 1.0);
    bones.build_hierarchy();

    (
        bones,
        BodyTrackingCalibration {
            head_rest_anchor_model: Vec3::new(0.0, 17.0, 0.0),
            shoulder_width_model: 4.0,
            shoulder_depth_model: 0.9,
            body_yaw_follow_gain: 0.65,
            horizontal_translation_follow_gain: 0.9,
            vertical_translation_follow_gain: 0.95,
            body_translation_clamp_model: 2.0,
            shoulder_follow_gain: 0.45,
        },
    )
}

fn make_tracking_test_skeleton_with_append_twist(
) -> (BoneManager, BodyTrackingCalibration, usize, usize) {
    let (mut bones, calibration) = make_tracking_test_skeleton();
    let elbow_idx = bones.find_bone_by_name("右ひじ").expect("right elbow");

    let mut append_bone = BoneLink::new("右手捩".to_string());
    append_bone.initial_position = Vec3::new(4.35, 11.85, 1.25);
    append_bone.parent_index = elbow_idx as i32;
    append_bone.flags = BoneFlags::ROTATABLE | BoneFlags::APPEND_ROTATE;
    append_bone.append_config = Some(AppendConfig {
        parent: elbow_idx as i32,
        rate: 0.5,
    });
    bones.add_bone(append_bone);
    bones.build_hierarchy();

    let append_idx = bones
        .find_bone_by_name("右手捩")
        .expect("append twist bone");
    (bones, calibration, elbow_idx, append_idx)
}

fn make_tracking_test_skeleton_with_lower_arm_helper() -> (
    BoneManager,
    BodyTrackingCalibration,
    usize,
    usize,
    usize,
    f32,
) {
    let mut bones = BoneManager::new();

    let mut root = BoneLink::new("root".to_string());
    root.initial_position = Vec3::ZERO;
    root.parent_index = -1;
    bones.add_bone(root);

    let mut upper_body = BoneLink::new("上半身".to_string());
    upper_body.initial_position = Vec3::new(0.0, 10.0, 0.0);
    upper_body.parent_index = 0;
    bones.add_bone(upper_body);

    let mut chest = BoneLink::new("上半身2".to_string());
    chest.initial_position = Vec3::new(0.0, 12.0, 0.0);
    chest.parent_index = 1;
    bones.add_bone(chest);

    let mut neck = BoneLink::new("首".to_string());
    neck.initial_position = Vec3::new(0.0, 15.0, 0.0);
    neck.parent_index = 2;
    bones.add_bone(neck);

    let mut head = BoneLink::new("頭".to_string());
    head.initial_position = Vec3::new(0.0, 17.0, 0.0);
    head.parent_index = 3;
    bones.add_bone(head);

    add_tracking_arm(&mut bones, HandSide::Left, 2, -1.0);
    add_tracking_arm_with_lower_arm_helper(&mut bones, 2, 1.0);
    bones.build_hierarchy();

    let elbow_idx = bones.find_bone_by_name("右ひじ").expect("right elbow");
    let helper_idx = bones.find_bone_by_name("右手捩").expect("right helper");
    let wrist_idx = bones.find_bone_by_name("右手首").expect("right wrist");
    let elbow_pos = bones
        .get_bone(elbow_idx)
        .map(|bone| bone.initial_position)
        .unwrap();
    let helper_pos = bones
        .get_bone(helper_idx)
        .map(|bone| bone.initial_position)
        .unwrap();
    let wrist_pos = bones
        .get_bone(wrist_idx)
        .map(|bone| bone.initial_position)
        .unwrap();
    let helper_ratio = (helper_pos - elbow_pos).length() / (wrist_pos - elbow_pos).length();

    (
        bones,
        BodyTrackingCalibration {
            head_rest_anchor_model: Vec3::new(0.0, 17.0, 0.0),
            shoulder_width_model: 4.0,
            shoulder_depth_model: 0.9,
            body_yaw_follow_gain: 0.65,
            horizontal_translation_follow_gain: 0.9,
            vertical_translation_follow_gain: 0.95,
            body_translation_clamp_model: 2.0,
            shoulder_follow_gain: 0.45,
        },
        elbow_idx,
        helper_idx,
        wrist_idx,
        helper_ratio,
    )
}

fn add_tracking_arm(
    bones: &mut BoneManager,
    side: HandSide,
    parent_index: i32,
    side_sign: f32,
) {
    let shoulder_name = match side {
        HandSide::Left => "左肩",
        HandSide::Right => "右肩",
    };
    let arm_name = match side {
        HandSide::Left => "左腕",
        HandSide::Right => "右腕",
    };
    let elbow_name = match side {
        HandSide::Left => "左ひじ",
        HandSide::Right => "右ひじ",
    };
    let wrist_name = match side {
        HandSide::Left => "左手首",
        HandSide::Right => "右手首",
    };

    let mut shoulder = BoneLink::new(shoulder_name.to_string());
    shoulder.initial_position = Vec3::new(1.6 * side_sign, 12.5, 0.0);
    shoulder.parent_index = parent_index;
    bones.add_bone(shoulder);
    let shoulder_index = bones.bone_count() as i32 - 1;

    let mut arm = BoneLink::new(arm_name.to_string());
    arm.initial_position = Vec3::new(2.7 * side_sign, 12.4, 0.1);
    arm.parent_index = shoulder_index;
    bones.add_bone(arm);
    let arm_index = bones.bone_count() as i32 - 1;

    let mut elbow = BoneLink::new(elbow_name.to_string());
    elbow.initial_position = Vec3::new(3.9 * side_sign, 12.0, 0.7);
    elbow.parent_index = arm_index;
    bones.add_bone(elbow);
    let elbow_index = bones.bone_count() as i32 - 1;

    let mut wrist = BoneLink::new(wrist_name.to_string());
    wrist.initial_position = Vec3::new(4.9 * side_sign, 11.7, 1.7);
    wrist.parent_index = elbow_index;
    bones.add_bone(wrist);
    let wrist_index = bones.bone_count() as i32 - 1;

    let finger_names = match side {
        HandSide::Left => [
            LEFT_THUMB_ROOT_NAMES[0],
            LEFT_INDEX_ROOT_NAMES[0],
            LEFT_MIDDLE_ROOT_NAMES[0],
            LEFT_RING_ROOT_NAMES[0],
            LEFT_LITTLE_ROOT_NAMES[0],
        ],
        HandSide::Right => [
            RIGHT_THUMB_ROOT_NAMES[0],
            RIGHT_INDEX_ROOT_NAMES[0],
            RIGHT_MIDDLE_ROOT_NAMES[0],
            RIGHT_RING_ROOT_NAMES[0],
            RIGHT_LITTLE_ROOT_NAMES[0],
        ],
    };
    let finger_positions = [
        Vec3::new(4.5 * side_sign, 11.45, 1.95),
        Vec3::new(5.15 * side_sign, 11.95, 2.30),
        Vec3::new(4.95 * side_sign, 12.00, 2.40),
        Vec3::new(4.75 * side_sign, 11.95, 2.30),
        Vec3::new(4.55 * side_sign, 11.88, 2.18),
    ];

    for (name, position) in finger_names.into_iter().zip(finger_positions) {
        let mut finger = BoneLink::new(name.to_string());
        finger.initial_position = position;
        finger.parent_index = wrist_index;
        bones.add_bone(finger);
    }
}

fn add_tracking_arm_with_lower_arm_helper(
    bones: &mut BoneManager,
    parent_index: i32,
    side_sign: f32,
) {
    let mut shoulder = BoneLink::new("右肩".to_string());
    shoulder.initial_position = Vec3::new(1.6 * side_sign, 12.5, 0.0);
    shoulder.parent_index = parent_index;
    bones.add_bone(shoulder);
    let shoulder_index = bones.bone_count() as i32 - 1;

    let mut arm = BoneLink::new("右腕".to_string());
    arm.initial_position = Vec3::new(2.7 * side_sign, 12.4, 0.1);
    arm.parent_index = shoulder_index;
    bones.add_bone(arm);
    let arm_index = bones.bone_count() as i32 - 1;

    let mut elbow = BoneLink::new("右ひじ".to_string());
    elbow.initial_position = Vec3::new(3.9 * side_sign, 12.0, 0.7);
    elbow.parent_index = arm_index;
    bones.add_bone(elbow);
    let elbow_index = bones.bone_count() as i32 - 1;

    let mut helper = BoneLink::new("右手捩".to_string());
    helper.initial_position = Vec3::new(4.35 * side_sign, 11.85, 1.15);
    helper.parent_index = elbow_index;
    bones.add_bone(helper);
    let helper_index = bones.bone_count() as i32 - 1;

    let mut wrist = BoneLink::new("右手首".to_string());
    wrist.initial_position = Vec3::new(4.9 * side_sign, 11.7, 1.7);
    wrist.parent_index = helper_index;
    bones.add_bone(wrist);
    let wrist_index = bones.bone_count() as i32 - 1;

    for (name, position) in [
        (
            RIGHT_THUMB_ROOT_NAMES[0],
            Vec3::new(4.5 * side_sign, 11.45, 1.95),
        ),
        (
            RIGHT_INDEX_ROOT_NAMES[0],
            Vec3::new(5.15 * side_sign, 11.95, 2.30),
        ),
        (
            RIGHT_MIDDLE_ROOT_NAMES[0],
            Vec3::new(4.95 * side_sign, 12.00, 2.40),
        ),
        (
            RIGHT_RING_ROOT_NAMES[0],
            Vec3::new(4.75 * side_sign, 11.95, 2.30),
        ),
        (
            RIGHT_LITTLE_ROOT_NAMES[0],
            Vec3::new(4.55 * side_sign, 11.88, 2.18),
        ),
    ] {
        let mut finger = BoneLink::new(name.to_string());
        finger.initial_position = position;
        finger.parent_index = wrist_index;
        bones.add_bone(finger);
    }
}

fn make_tracking_frame(
    head_position: Vec3,
    left_palm: Vec3,
    right_palm: Vec3,
    calibration: BodyTrackingCalibration,
) -> VrTrackingFrame {
    VrTrackingFrame {
        head: VrTrackedPose {
            position: head_position,
            rotation: Quat::IDENTITY,
            valid: true,
        },
        left_palm: VrTrackedPose {
            position: left_palm,
            rotation: Quat::IDENTITY,
            valid: true,
        },
        arm_ik_calibration: ArmIkCalibration::default(),
        right_palm: VrTrackedPose {
            position: right_palm,
            rotation: Quat::IDENTITY,
            valid: true,
        },
        body_calibration: calibration,
    }
}

fn assert_quat_eq(actual: Quat, expected: Quat) {
    let similarity = actual.dot(expected).abs();
    assert!(
        (1.0 - similarity) < 1e-5,
        "quat mismatch: actual={actual:?} expected={expected:?}",
    );
}

fn assert_vec3_eq(actual: Vec3, expected: Vec3) {
    let delta = actual - expected;
    assert!(
        delta.length() < 1e-5,
        "vec mismatch: actual={actual:?} expected={expected:?}",
    );
}

fn assert_vec3_near(actual: Vec3, expected: Vec3, tolerance: f32) {
    let delta = actual - expected;
    assert!(
        delta.length() <= tolerance,
        "vec mismatch: actual={actual:?} expected={expected:?} tolerance={tolerance}",
    );
}
