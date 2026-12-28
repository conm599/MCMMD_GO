use super::*;
use crate::animation::VmdAnimation;
use crate::morph::MorphType;
use crate::skeleton::BoneLink;
use crate::vr::{VrTrackedPose, XR_TO_MODEL_SCALE};
use crate::vrm_runtime::{ArmIkCalibration, ArmIkHandCalibration, BodyTrackingCalibration};

#[test]
fn set_first_person_mode_should_restore_user_material_visibility() {
    let mut model = make_material_visibility_test_model();
    model.set_material_visible(2, false);

    model.set_first_person_mode(true);

    assert!(model.is_material_visible(0));
    assert!(!model.is_material_visible(1));
    assert!(!model.is_material_visible(2));
    assert_eq!(
        model.user_material_visibility_snapshot(),
        vec![true, true, false]
    );

    model.set_first_person_mode(false);

    assert!(model.is_material_visible(0));
    assert!(model.is_material_visible(1));
    assert!(!model.is_material_visible(2));
    assert_eq!(
        model.user_material_visibility_snapshot(),
        vec![true, true, false]
    );
}

#[test]
fn set_vr_tracking_data_should_preserve_arm_and_body_calibration() {
    let mut model = MmdModel::new();
    let arm_ik_calibration = ArmIkCalibration {
        left: ArmIkHandCalibration {
            wrist_offset_model: Vec3::new(1.0, 2.0, 3.0),
            wrist_rotation_offset_model: Quat::from_rotation_z(0.1),
        },
        right: ArmIkHandCalibration {
            wrist_offset_model: Vec3::new(-1.0, -2.0, -3.0),
            wrist_rotation_offset_model: Quat::from_rotation_z(-0.2),
        },
        forearm_twist_ratio: 0.75,
        hand_face_flip: false,
    };
    let body_calibration = BodyTrackingCalibration {
        head_rest_anchor_model: Vec3::new(0.0, 17.0, 0.0),
        shoulder_width_model: XR_TO_MODEL_SCALE * 0.3,
        shoulder_depth_model: XR_TO_MODEL_SCALE * 0.08,
        body_yaw_follow_gain: 0.65,
        horizontal_translation_follow_gain: 0.9,
        vertical_translation_follow_gain: 0.95,
        body_translation_clamp_model: 2.0,
        shoulder_follow_gain: 0.45,
    };
    model.set_vr_tracking_frame(Some(VrTrackingFrame {
        head: VrTrackedPose::default(),
        right_palm: VrTrackedPose::default(),
        left_palm: VrTrackedPose::default(),
        arm_ik_calibration,
        body_calibration,
    }));

    model.set_vr_tracking_data(&[0.0; 21]);

    let frame = model
        .vr_tracking_frame
        .expect("tracking frame should exist");
    assert_eq!(
        frame.arm_ik_calibration.left.wrist_offset_model,
        arm_ik_calibration.left.wrist_offset_model
    );
    assert_eq!(
        frame.arm_ik_calibration.right.wrist_offset_model,
        arm_ik_calibration.right.wrist_offset_model
    );
    let left_similarity = frame
        .arm_ik_calibration
        .left
        .wrist_rotation_offset_model
        .dot(arm_ik_calibration.left.wrist_rotation_offset_model)
        .abs();
    assert!(left_similarity > 1.0 - 1e-6);
    let right_similarity = frame
        .arm_ik_calibration
        .right
        .wrist_rotation_offset_model
        .dot(arm_ik_calibration.right.wrist_rotation_offset_model)
        .abs();
    assert!(right_similarity > 1.0 - 1e-6);
    assert_eq!(
        frame.arm_ik_calibration.forearm_twist_ratio,
        arm_ik_calibration.forearm_twist_ratio
    );
    assert_eq!(
        frame.body_calibration.head_rest_anchor_model,
        body_calibration.head_rest_anchor_model
    );
    assert_eq!(
        frame.body_calibration.shoulder_width_model,
        body_calibration.shoulder_width_model
    );
}

fn make_material_visibility_test_model() -> MmdModel {
    let mut model = MmdModel::new();
    model.materials = std::sync::Arc::new(vec![
        MmdMaterial::default(),
        MmdMaterial::default(),
        MmdMaterial::default(),
    ]);
    model.submeshes = std::sync::Arc::new(vec![
        SubMesh::new(0, 3, 0),
        SubMesh::new(3, 3, 1),
        SubMesh::new(6, 3, 2),
    ]);
    model.head_submesh_flags = vec![false, true, false];
    model.head_detection_initialized = true;
    model
        .bone_manager
        .add_bone(BoneLink::new("Head".to_string()));
    model.init_material_visibility();
    model
}

/// 造一个「身体 + 头部」两段的模型：
/// 前 3 个顶点在 Y=5（身体），后 3 个顶点在 Y=15（头部），
/// 脖子骨骼 Neck 在 Y=10，所以分界线把后 3 个顶点判成头部。
fn make_head_mask_test_model() -> MmdModel {
    let vertex = |y: f32| RuntimeVertex {
        position: Vec3::new(0.0, y, 0.0),
        normal: Vec3::Y,
        uv: Vec2::ZERO,
    };
    let mut model = MmdModel::new();
    model.vertices = std::sync::Arc::new(vec![
        vertex(5.0),
        vertex(5.0),
        vertex(6.0),
        vertex(15.0),
        vertex(15.0),
        vertex(16.0),
    ]);
    model.update_positions = model.vertices.iter().map(|v| v.position).collect();
    model.update_normals = model.vertices.iter().map(|v| v.normal).collect();
    model.update_uvs = model.vertices.iter().map(|v| v.uv).collect();
    model.indices = std::sync::Arc::new(vec![0, 1, 2, 3, 4, 5]);
    model.weights = std::sync::Arc::new(vec![
        VertexWeight::Bdef1 { bone: 0 },
        VertexWeight::Bdef1 { bone: 0 },
        VertexWeight::Bdef1 { bone: 0 },
        VertexWeight::Bdef1 { bone: 1 },
        VertexWeight::Bdef1 { bone: 1 },
        VertexWeight::Bdef1 { bone: 1 },
    ]);
    let mut body_mat = MmdMaterial::default();
    body_mat.texture_index = 0;
    let mut head_mat = MmdMaterial::default();
    head_mat.texture_index = 1;
    model.materials = std::sync::Arc::new(vec![body_mat, head_mat]);
    model.submeshes = std::sync::Arc::new(vec![SubMesh::new(0, 3, 0), SubMesh::new(3, 3, 1)]);

    let mut root = BoneLink::new("root".to_string());
    root.parent_index = -1;
    model.bone_manager.add_bone(root);
    let mut neck = BoneLink::new("Neck".to_string());
    neck.initial_position = Vec3::new(0.0, 10.0, 0.0);
    neck.parent_index = 0;
    model.bone_manager.add_bone(neck);
    let mut head = BoneLink::new("Head".to_string());
    head.initial_position = Vec3::new(0.0, 12.0, 0.0);
    head.parent_index = 1;
    model.bone_manager.add_bone(head);
    model.bone_manager.build_hierarchy();

    model.init_material_visibility();
    model
}

#[test]
fn head_vertex_mask_should_follow_neck_cutoff() {
    let mut model = make_head_mask_test_model();

    model.init_head_detection();

    assert_eq!(model.head_cutoff_y, Some(10.0));
    assert_eq!(
        model.head_vertex_mask,
        vec![false, false, false, true, true, true]
    );
}

#[test]
fn first_person_should_filter_head_triangles_from_cpu_geometry() {
    let mut model = make_head_mask_test_model();
    model.init_head_detection();

    model.set_first_person_mode(true);

    let filter = model
        .cpu_head_filter()
        .expect("head filter should be active in first person");
    // 头部三角形整块被剔除，只剩身体的 3 个索引
    assert_eq!(filter.indices, vec![0, 1, 2]);
    // 头部子网格的区间被清空（firstIndex 指向过滤后缓冲的末尾，indexCount = 0）
    assert_eq!(filter.ranges, vec![(0, 3), (3, 0)]);
    assert_eq!(model.cpu_index_count(), 3);
}

#[test]
fn disabling_first_person_should_restore_original_indices() {
    let mut model = make_head_mask_test_model();
    model.init_head_detection();
    model.set_first_person_mode(true);

    model.set_first_person_mode(false);

    assert!(model.cpu_head_filter().is_none());
    assert_eq!(model.cpu_index_count(), model.indices.len());
    assert_eq!(*model.indices, vec![0, 1, 2, 3, 4, 5]);
}

#[test]
fn gpu_topology_should_follow_head_mask_state() {
    let mut model = make_head_mask_test_model();
    model.init_head_detection();

    let unmasked = model
        .gpu_skinning_topology()
        .expect("topology should build");
    assert_eq!(unmasked.indices.len(), 6);
    assert_eq!(unmasked.draws.len(), 2);

    model.set_first_person_mode(true);

    let masked = model
        .gpu_skinning_topology()
        .expect("topology should build");
    assert_eq!(masked.indices.len(), 3);
    assert_eq!(masked.draws.len(), 1);
    assert_eq!(masked.draws[0].material_id, 0);

    model.set_first_person_mode(false);

    let restored = model
        .gpu_skinning_topology()
        .expect("topology should build");
    assert_eq!(restored.indices.len(), 6);
    assert_eq!(restored.draws.len(), 2);
}

#[test]
fn head_detection_should_not_hide_high_shoulder_or_arm_vertices_or_shared_material() {
    let vertex = |y: f32| RuntimeVertex {
        position: Vec3::new(0.0, y, 0.0),
        normal: Vec3::Y,
        uv: Vec2::ZERO,
    };
    let mut model = MmdModel::new();
    // 0..3: 肩膀/手臂顶点（即使 Y >= neck_y 也不应隐藏）
    // 3..6: 同材质下的头部/头发子骨骼顶点（应隐藏）
    // 6..9: 独立纯脸部材质顶点（应整块隐藏）
    model.vertices = std::sync::Arc::new(vec![
        vertex(11.0),
        vertex(13.0),
        vertex(14.0),
        vertex(13.5),
        vertex(14.5),
        vertex(15.5),
        vertex(13.0),
        vertex(14.0),
        vertex(15.0),
    ]);
    model.update_positions = model.vertices.iter().map(|v| v.position).collect();
    model.update_normals = model.vertices.iter().map(|v| v.normal).collect();
    model.update_uvs = model.vertices.iter().map(|v| v.uv).collect();
    model.indices = std::sync::Arc::new(vec![0, 1, 2, 3, 4, 5, 6, 7, 8]);
    // 骨骼: 0=上半身2, 1=首(y=10), 2=頭(y=12), 3=前髪(parent=2), 4=左肩(y=10.5, parent=0), 5=左腕(y=10.5, parent=4)
    let mut chest = BoneLink::new("上半身2".to_string());
    chest.initial_position = Vec3::new(0.0, 8.0, 0.0);
    chest.parent_index = -1;
    model.bone_manager.add_bone(chest);

    let mut neck = BoneLink::new("首".to_string());
    neck.initial_position = Vec3::new(0.0, 10.0, 0.0);
    neck.parent_index = 0;
    model.bone_manager.add_bone(neck);

    let mut head = BoneLink::new("頭".to_string());
    head.initial_position = Vec3::new(0.0, 12.0, 0.0);
    head.parent_index = 1;
    model.bone_manager.add_bone(head);

    let mut hair = BoneLink::new("前髪".to_string());
    hair.initial_position = Vec3::new(0.0, 13.0, 0.5);
    hair.parent_index = 2;
    model.bone_manager.add_bone(hair);

    let mut shoulder = BoneLink::new("左肩".to_string());
    shoulder.initial_position = Vec3::new(1.0, 10.5, 0.0);
    shoulder.parent_index = 0;
    model.bone_manager.add_bone(shoulder);

    let mut arm = BoneLink::new("左腕".to_string());
    arm.initial_position = Vec3::new(2.0, 10.5, 0.0);
    arm.parent_index = 4;
    model.bone_manager.add_bone(arm);

    model.bone_manager.build_hierarchy();

    model.weights = std::sync::Arc::new(vec![
        VertexWeight::Bdef1 { bone: 4 },
        VertexWeight::Bdef2 {
            bones: [4, 5],
            weight: 0.5,
        },
        VertexWeight::Bdef4 {
            bones: [1, 4, 0, 0],
            weights: [0.4, 0.3, 0.3, 0.0],
        },
        VertexWeight::Bdef1 { bone: 3 },
        VertexWeight::Bdef2 {
            bones: [2, 1],
            weight: 0.6,
        },
        VertexWeight::Sdef {
            bones: [2, 3],
            weight: 0.5,
            c: Vec3::ZERO,
            r0: Vec3::ZERO,
            r1: Vec3::ZERO,
        },
        VertexWeight::Bdef1 { bone: 2 },
        VertexWeight::Bdef1 { bone: 2 },
        VertexWeight::Bdef1 { bone: 3 },
    ]);
    let mut body_mat = MmdMaterial::default();
    body_mat.texture_index = 0;
    let mut head_mat = MmdMaterial::default();
    head_mat.texture_index = 1;
    model.materials = std::sync::Arc::new(vec![body_mat, head_mat]);
    // submesh 0 是“身体+肩+部分头部”共用材质 0；submesh 1 是纯脸部材质 1
    model.submeshes = std::sync::Arc::new(vec![SubMesh::new(0, 6, 0), SubMesh::new(6, 3, 1)]);
    model.init_material_visibility();

    model.init_head_detection();

    assert_eq!(
        model.head_vertex_mask,
        vec![false, false, false, true, true, true, true, true, true]
    );
    // 共用材质 0 绝不整块隐藏，纯头部材质 1 整块隐藏
    assert_eq!(model.head_submesh_flags, vec![false, true]);

    model.set_first_person_mode(true);
    assert!(model.is_material_visible(0));
    assert!(!model.is_material_visible(1));
    let filter = model.cpu_head_filter().expect("cpu head filter");
    assert_eq!(filter.indices, vec![0, 1, 2]);
}

#[test]
fn head_detection_should_fallback_to_head_bone_y_for_weightless_vertices() {
    let vertex = |y: f32| RuntimeVertex {
        position: Vec3::new(0.0, y, 0.0),
        normal: Vec3::Y,
        uv: Vec2::ZERO,
    };
    let mut model = MmdModel::new();
    model.vertices = std::sync::Arc::new(vec![vertex(10.5), vertex(12.5)]);
    model.weights = std::sync::Arc::new(vec![
        VertexWeight::Bdef1 { bone: -1 },
        VertexWeight::Bdef4 {
            bones: [-1, -1, -1, -1],
            weights: [0.0; 4],
        },
    ]);

    let mut neck = BoneLink::new("首".to_string());
    neck.initial_position = Vec3::new(0.0, 10.0, 0.0);
    neck.parent_index = -1;
    model.bone_manager.add_bone(neck);

    let mut head = BoneLink::new("頭".to_string());
    head.initial_position = Vec3::new(0.0, 12.0, 0.0);
    head.parent_index = 0;
    model.bone_manager.add_bone(head);
    model.bone_manager.build_hierarchy();

    model.init_head_detection();

    // 无有效骨骼权重的顶点只回退到 head_bone_y (12.0)，不用 neck_y (10.0)
    assert_eq!(model.head_vertex_mask, vec![false, true]);
}

#[test]
fn cpu_skinning_should_reset_positions_each_frame_without_active_morphs_and_when_toggling_to_gpu() {
    let mut model = MmdModel::new();
    model.vertices = std::sync::Arc::new(vec![RuntimeVertex {
        position: Vec3::new(0.0, 1.0, 0.0),
        normal: Vec3::Y,
        uv: Vec2::ZERO,
    }]);
    model.weights = std::sync::Arc::new(vec![VertexWeight::Bdef1 { bone: 0 }]);
    model.update_positions = vec![Vec3::new(0.0, 1.0, 0.0)];
    model.update_normals = vec![Vec3::Y];
    model.update_uvs = vec![Vec2::ZERO];

    let mut root = BoneLink::new("root".to_string());
    root.initial_position = Vec3::ZERO;
    root.parent_index = -1;
    model.bone_manager.add_bone(root);
    model.bone_manager.build_hierarchy();
    model
        .bone_manager
        .set_skinning_matrix(0, Mat4::from_translation(Vec3::new(2.0, 0.0, 0.0)));

    // 第 1 帧 CPU 蒙皮（无激活 Morph）
    model.update_morph_animation();
    model.update();
    let skinned_x = model.update_positions[0].x;
    assert!((skinned_x - 2.0).abs() < 1e-4, "frame1 x={skinned_x}");

    // 第 2 帧同样无激活 Morph：CPU 蒙皮不得把上一帧的 2.0 再次累加到 4.0
    model.update_morph_animation();
    model.update();
    let frame2_x = model.update_positions[0].x;
    assert!(
        (frame2_x - 2.0).abs() < 1e-4,
        "CPU skinning compounded across frames: x={frame2_x}"
    );

    // 切回 GPU 蒙皮时必须立刻清回原始顶点坐标 0.0（即使冻结不再 tick）
    model.materials = std::sync::Arc::new(vec![MmdMaterial::default()]);
    model.submeshes = std::sync::Arc::new(vec![SubMesh::new(0, 3, 0)]);
    model.indices = std::sync::Arc::new(vec![0, 0, 0]);
    assert!(model.set_gpu_skinning_enabled(true));
    assert!(
        model.update_positions[0].x.abs() < 1e-4,
        "switching back to GPU skinning left CPU-skinned vertex dirty: {}",
        model.update_positions[0].x
    );

    // 模拟冻结尸体在 GPU 蒙皮下切回 CPU 蒙皮（不调用 tick/update_morph_animation）：
    // 必须立即用当前保持的骨骼矩阵完成一次 CPU 蒙皮，避免退回绑定姿势或双倍蒙皮
    model.set_ragdoll_frozen(true);
    assert!(model.set_gpu_skinning_enabled(false));
    assert!(
        (model.update_positions[0].x - 2.0).abs() < 1e-4,
        "switching frozen corpse from GPU to CPU skinning did not bake pose: {}",
        model.update_positions[0].x
    );
    // 再次切回 GPU 必须清回基线 0.0，避免 GPU 二次蒙皮
    assert!(model.set_gpu_skinning_enabled(true));
    assert!(
        model.update_positions[0].x.abs() < 1e-4,
        "switching frozen corpse from CPU back to GPU left skinned vertex dirty: {}",
        model.update_positions[0].x
    );
}

#[test]
fn first_person_pitch_tilts_upper_body_and_arms_clamped() {
    let mut model = make_head_mask_test_model();
    let mut upper = BoneLink::new("上半身2".to_string());
    upper.parent_index = -1;
    let mut r_arm = BoneLink::new("右腕".to_string());
    r_arm.parent_index = -1;
    let mut l_arm = BoneLink::new("左腕".to_string());
    l_arm.parent_index = -1;
    model.bone_manager.add_bone(upper);
    model.bone_manager.add_bone(r_arm);
    model.bone_manager.add_bone(l_arm);
    model.bone_manager.build_hierarchy();
    let upper_idx = model.bone_manager.find_bone_by_name("上半身2").unwrap();
    let r_idx = model.bone_manager.find_bone_by_name("右腕").unwrap();
    let l_idx = model.bone_manager.find_bone_by_name("左腕").unwrap();

    // 非第一人称不应倾斜手臂
    model.set_first_person_mode(false);
    model.set_head_angle(1.5, 0.0, 0.0);
    model.apply_head_rotation();
    assert!(model.bone_manager.get_bone(r_idx).unwrap().animation_rotate.x.abs() < 1e-5);

    // 第一人称下按 ±60° 限幅叠加 pitch（上半身2 30%，左右大臂 65%）
    model.set_first_person_mode(true);
    model.set_head_angle(2.5, 0.0, 0.0); // 超过 60° 应被截断到 π/3
    model.apply_head_rotation();
    let clamped = 60.0 * std::f32::consts::PI / 180.0;
    let expected_torso_x = (clamped * 0.30 * 0.5).sin();
    let expected_arm_x = (clamped * 0.65 * 0.5).sin();
    assert!((model.bone_manager.get_bone(upper_idx).unwrap().animation_rotate.x - expected_torso_x).abs() < 1e-3);
    assert!((model.bone_manager.get_bone(r_idx).unwrap().animation_rotate.x - expected_arm_x).abs() < 1e-3);
    assert!((model.bone_manager.get_bone(l_idx).unwrap().animation_rotate.x - expected_arm_x).abs() < 1e-3);
}

#[test]
fn manual_neck_cut_plane_slices_by_height_and_skips_blanket_material_hide() {
    let mut model = make_head_mask_test_model();
    model.set_first_person_mode(true);
    assert!(!model.is_material_visible(1), "auto mode hides pure head material");

    // 开启手动切割平面，偏移 0.0 -> 平面 = head_cutoff_y (10.0)
    model.set_first_person_neck_cut(true, 0.0);
    assert!(model.is_material_visible(1), "manual plane must not blanket-hide head material");
    let at_zero: Vec<bool> = model.head_vertex_mask.clone();
    for (i, v) in model.vertices.iter().enumerate() {
        assert_eq!(at_zero[i], v.position.y >= 10.0);
    }

    // 抬高平面 +2.0 -> 隐藏更少顶点；降低平面 -2.0 -> 隐藏更多顶点
    model.set_first_person_neck_cut(true, 2.0);
    let higher_masked = model.head_vertex_mask.iter().filter(|&&x| x).count();
    model.set_first_person_neck_cut(true, -2.0);
    let lower_masked = model.head_vertex_mask.iter().filter(|&&x| x).count();
    assert!(higher_masked <= lower_masked);

    // 非有限数值回退 0.0，且关闭后恢复自动骨骼权重掩码
    model.set_first_person_neck_cut(true, f32::NAN);
    assert_eq!(model.first_person_neck_cut_offset, 0.0);
    model.set_first_person_neck_cut(false, 0.0);
    assert!(!model.is_material_visible(1), "disabling manual plane restores auto hiding");
}

#[test]
fn animation_morph_toggle_should_preserve_static_morphs_bones_and_quantize_jitter() {
    use crate::animation::{
        BoneKeyframe, BoneMotionTrack, MorphKeyframe, MorphMotionTrack, Motion,
    };
    use crate::morph::Morph;

    let mut model = MmdModel::new();
    assert!(model.animation_morph_evaluation_enabled());

    let mut root = BoneLink::new("センター".to_string());
    root.parent_index = -1;
    model.bone_manager.add_bone(root);
    model.bone_manager.build_hierarchy();

    let smile = Morph::new("にこり".to_string(), MorphType::Vertex);
    model.morph_manager.add_morph(smile);
    let static_morph = Morph::new("custom".to_string(), MorphType::Vertex);
    model.morph_manager.add_morph(static_morph);

    let mut motion = Motion::new();
    let mut bone_track = BoneMotionTrack::new();
    bone_track.insert_keyframe(BoneKeyframe::with_transform(
        0,
        Vec3::new(1.0, 0.0, 0.0),
        Quat::IDENTITY,
    ));
    bone_track.insert_keyframe(BoneKeyframe::with_transform(
        30,
        Vec3::new(3.0, 0.0, 0.0),
        Quat::IDENTITY,
    ));
    motion.bone_tracks.insert("センター".to_string(), bone_track);

    let mut morph_track = MorphMotionTrack::new();
    morph_track.insert_keyframe(MorphKeyframe::new(0, 0.2));
    morph_track.insert_keyframe(MorphKeyframe::new(30, 0.9));
    motion.morph_tracks.insert("にこり".to_string(), morph_track);

    let anim = Arc::new(VmdAnimation::from_motion(motion));
    model.animation_layer_manager.set_layer_animation(0, Some(anim));
    model.animation_layer_manager.play_layer(0);

    // 先手动设置静态表情并建立基线 revision
    model.morph_manager.set_morph_weight(1, 0.5);
    model.set_animation_morph_evaluation_enabled(false);
    assert!(!model.animation_morph_evaluation_enabled());

    model.tick_animation_internal(0.0);
    let baseline_rev = model.geometry_revision();
    let bone_x_0 = model.bone_manager.get_bone(0).unwrap().animation_translate.x;

    // (a) 关闭动画 Morph 评估后推进帧：VMD Morph 不得写入、geometry_revision 不得增加，但骨骼仍须更新
    model.tick_animation_internal(0.5);
    assert_eq!(model.morph_manager.get_morph_weight(0), 0.0);
    assert_eq!(model.geometry_revision(), baseline_rev);
    let bone_x_1 = model.bone_manager.get_bone(0).unwrap().animation_translate.x;
    assert!(
        (bone_x_1 - bone_x_0).abs() > 0.5,
        "bone animation should still evaluate: x0={bone_x_0}, x1={bone_x_1}"
    );

    // (b) 手动静态 Morph 必须保持原值，且在层过渡期间也不被覆盖
    assert!((model.morph_manager.get_morph_weight(1) - 0.5).abs() < 1e-6);
    let anim2 = model.animation_layer_manager.get_layer(0).unwrap().max_frame();
    assert_eq!(anim2, 30);
    let mut transition_motion = Motion::new();
    let mut transition_morph = MorphMotionTrack::new();
    transition_morph.insert_keyframe(MorphKeyframe::new(0, 0.8));
    transition_motion
        .morph_tracks
        .insert("custom".to_string(), transition_morph);
    model.animation_layer_manager.transition_layer_to(
        0,
        Some(Arc::new(VmdAnimation::from_motion(transition_motion))),
        0.2,
        &model.bone_manager,
        &model.morph_manager,
    );
    model.tick_animation_internal(0.05);
    assert!(
        (model.morph_manager.get_morph_weight(1) - 0.5).abs() < 1e-6,
        "transition must not overwrite manual static morph when animation morphs are disabled"
    );
    assert_eq!(model.geometry_revision(), baseline_rev);

    // (c) 量化阈值内的浮点微抖动不得推进 geometry_revision
    model.morph_manager.set_morph_weight(0, 0.0004);
    model.refresh_morph_revisions();
    assert_eq!(model.geometry_revision(), baseline_rev);
    model.morph_manager.set_morph_weight(0, -0.0004);
    model.refresh_morph_revisions();
    assert_eq!(model.geometry_revision(), baseline_rev);
    model.morph_manager.set_morph_weight(0, 0.0);
    model.morph_manager.set_morph_weight(1, 0.5005);
    model.refresh_morph_revisions();
    assert_eq!(model.geometry_revision(), baseline_rev);

    // 显著的手动变化仍须正常推进 geometry_revision
    model.morph_manager.set_morph_weight(1, 0.75);
    model.refresh_morph_revisions();
    assert_eq!(model.geometry_revision(), baseline_rev + 1);
}

#[test]
fn two_phase_update_should_be_idempotent_and_reset_on_cancelled_frame() {
    let mut model = make_head_mask_test_model();
    model.set_gpu_skinning_enabled(false);
    let initial_pose_rev = model.pose_revision();

    // Phase 1 执行后不立即步进 pose_revision，但记录 pending_post_physics_dt
    assert!(model.tick_pre_physics(0.05));
    assert_eq!(model.pending_post_physics_dt, Some(0.05));
    assert_eq!(model.pose_revision(), initial_pose_rev);

    // 模拟中途取消未进入 Phase 2：下一帧 Phase 1 覆盖旧值
    assert!(model.tick_pre_physics(0.02));
    assert_eq!(model.pending_post_physics_dt, Some(0.02));

    // 正常消费 Phase 2（串行蒙皮路径）
    model.tick_post_physics(None, false);
    assert_eq!(model.pending_post_physics_dt, None);
    let after_pose_rev = model.pose_revision();
    assert!(after_pose_rev > initial_pose_rev);

    // 再次空参调用 Phase 2 必须幂等跳过
    model.tick_post_physics(None, false);
    assert_eq!(model.pose_revision(), after_pose_rev);

    // 冻结尸体短路守卫：即使外部误传 Some(dt) 也必须直接跳过
    model.ragdoll_frozen = true;
    model.pending_post_physics_dt = Some(0.05);
    model.tick_post_physics(Some(0.05), true);
    assert_eq!(model.pending_post_physics_dt, None);
    assert_eq!(model.pose_revision(), after_pose_rev);
}
