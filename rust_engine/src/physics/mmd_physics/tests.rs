use super::leg_collision::should_flip_skirt_outward;
use super::*;
use crate::skeleton::{BoneLink, BoneManager};
use glam::Quat;

#[test]
fn hierarchical_bone_origin_tracks_updated_parent_transform() {
    let mut bones = BoneManager::new();
    let mut root = BoneLink::new("腰".to_string());
    root.initial_position = Vec3::ZERO;

    let mut skirt0 = BoneLink::new("スカート前_0".to_string());
    skirt0.parent_index = 0;
    skirt0.initial_position = Vec3::new(0.0, 0.0, 1.0);

    let mut skirt1 = BoneLink::new("スカート前_1".to_string());
    skirt1.parent_index = 1;
    skirt1.initial_position = Vec3::new(0.0, -1.0, 1.0);

    bones.add_link(root);
    bones.add_link(skirt0);
    bones.add_link(skirt1);
    bones.build_hierarchy();

    let lifted = Mat4::from_rotation_translation(
        Quat::from_rotation_x(-std::f32::consts::FRAC_PI_2),
        Vec3::new(0.0, 0.0, 1.0),
    );
    let transforms = vec![
        Mat4::IDENTITY,
        lifted,
        Mat4::from_translation(Vec3::new(0.0, -1.0, 1.0)),
    ];

    let origin = resolve_hierarchical_bone_origin(2, &transforms, &bones);
    assert!(
        (origin - Vec3::new(0.0, 0.0, 2.0)).length() < 1e-4,
        "子段裙摆枢纽应随抬起的父骨骼前移，实际={:?}",
        origin
    );
}

#[test]
fn micro_delta_detects_tiny_shimmer_and_real_swing() {
    let a = Mat4::IDENTITY;
    let tiny = Mat4::from_rotation_translation(
        Quat::from_rotation_x(0.002),
        Vec3::new(0.001, 0.0, 0.0),
    );
    let gentle_120hz = Mat4::from_rotation_translation(
        Quat::from_rotation_x(0.0035),
        Vec3::new(0.002, 0.0, 0.0),
    );
    let swing = Mat4::from_rotation_x(0.15);
    assert!(is_micro_delta(&a, &tiny, 1.0 / 60.0));
    assert!(!is_micro_delta(&a, &swing, 1.0 / 60.0));
    // 120 FPS 下按时间缩窄容差，正常的缓速回落摆动不会被渲染帧死锁住
    assert!(!is_micro_delta(&a, &gentle_120hz, 1.0 / 120.0));
}

#[test]
fn high_fps_120_substeps_hysteresis_and_kin_normalization() {
    // 120 FPS 伴随 ±10% 帧时间波动时，不应触发 substeps=2 翻倍跳到 240 Hz
    assert_eq!(compute_substeps_with_hysteresis(1.0 / 120.0, 120.0, 5), 1);
    assert_eq!(compute_substeps_with_hysteresis(0.0091, 120.0, 5), 1);
    // 60 FPS 渲染配合 120 FPS 物理应稳稳分拆为 2 子步
    assert_eq!(compute_substeps_with_hysteresis(1.0 / 60.0, 120.0, 5), 2);
    // 同一移动速度在 60 FPS 与 120 FPS 下的归一化位移平方一致
    let speed = 1.0_f32;
    let d60 = (speed / 60.0) * (speed / 60.0);
    let d120 = (speed / 120.0) * (speed / 120.0);
    assert!(
        (normalize_kin_delta_sq_to_60hz(d60, 1.0 / 60.0)
            - normalize_kin_delta_sq_to_60hz(d120, 1.0 / 120.0))
            .abs()
            < 1e-6
    );
}

static TEST_CONFIG_LOCK: std::sync::Mutex<()> = std::sync::Mutex::new(());

#[test]
fn proxy_colliders_include_foot_and_block_cloth_without_deforming_rest_pose() {
    let _guard = TEST_CONFIG_LOCK.lock().unwrap_or_else(|e| e.into_inner());
    let saved_cfg = crate::physics::config::get_config();
    let mut cfg = saved_cfg.clone();
    cfg.enabled = true;
    cfg.gravity_y = -98.0;
    cfg.physics_fps = 60.0;
    cfg.max_substep_count = 5;
    cfg.joints_enabled = true;
    cfg.kinematic_filter = true;
    cfg.global_collision_enabled = true;
    cfg.cloth_leg_collision_enabled = true;
    cfg.idle_stabilize_enabled = false;
    crate::physics::config::set_config(cfg.clone());

    let mut bones = BoneManager::new();
    let specs = [
        ("下半身", -1, Vec3::new(0.0, 10.0, 0.0)),
        ("上半身", 0, Vec3::new(0.0, 12.0, 0.0)),
        ("頭", 1, Vec3::new(0.0, 16.0, 0.0)),
        ("左足", 0, Vec3::new(1.0, 9.5, 0.0)),
        ("左ひざ", 3, Vec3::new(1.0, 5.5, 0.0)),
        ("左足首", 4, Vec3::new(1.0, 1.5, 0.0)),
        ("左つま先", 5, Vec3::new(1.0, 0.8, 1.0)),
        ("スカート前", 0, Vec3::new(1.0, 7.5, 0.9)),
    ];
    let mut bone_transforms = Vec::with_capacity(specs.len());
    for (name, parent, pos) in specs {
        let mut b = BoneLink::new(name.to_string());
        b.parent_index = parent;
        b.initial_position = pos;
        bones.add_link(b);
        bone_transforms.push(Mat4::from_translation(pos));
    }
    bones.build_hierarchy();
    bones.update_transforms(false);

    let rbs = vec![
        mmd::pmx::rigid_body::RigidBody {
            local_name: "下半身".to_string(),
            universal_name: String::new(),
            bone_index: 0,
            group: 0,
            un_collision_group_flag: 0xFFFF,
            shape: mmd::pmx::rigid_body::RigidBodyShape::Sphere,
            size: [0.5, 0.5, 0.5],
            position: [0.0, 10.0, 0.0],
            rotation: [0.0, 0.0, 0.0],
            mass: 1.0,
            move_attenuation: 0.5,
            rotation_attenuation: 0.5,
            repulsion: 0.0,
            friction: 0.5,
            mode: mmd::pmx::rigid_body::RigidBodyMode::Static,
        },
        mmd::pmx::rigid_body::RigidBody {
            local_name: "スカート前".to_string(),
            universal_name: String::new(),
            bone_index: 7,
            group: 1,
            un_collision_group_flag: 0xFFFF,
            shape: mmd::pmx::rigid_body::RigidBodyShape::Sphere,
            size: [0.22, 0.22, 0.22],
            position: [1.0, 7.5, -0.9],
            rotation: [0.0, 0.0, 0.0],
            mass: 5.0,
            move_attenuation: 0.4,
            rotation_attenuation: 0.4,
            repulsion: 0.0,
            friction: 0.3,
            mode: mmd::pmx::rigid_body::RigidBodyMode::Dynamic,
        },
    ];
    let joints = vec![mmd::pmx::joint::Joint {
        local_name: "skirt_anchor".to_string(),
        universal_name: String::new(),
        type_: mmd::pmx::joint::JointType::Spring6DOF,
        rigid_body_a_index: 0,
        rigid_body_b_index: 1,
        position: [1.0, 9.5, -0.9],
        rotation: [0.0, 0.0, 0.0],
        position_min: [0.0, 0.0, 0.0],
        position_max: [0.0, 0.0, 0.0],
        rotation_min: [-1.4, -0.3, -0.3],
        rotation_max: [1.4, 0.3, 0.3],
        position_spring: [0.0, 0.0, 0.0],
        rotation_spring: [1.0, 1.0, 1.0],
    }];

    let mut physics = MMDPhysics::new().expect("create physics");
    physics.build_physics(&rbs, &joints, &bone_transforms);
    physics.init_proxy_colliders(&bones, &bone_transforms);
    physics.initialize(&bone_transforms);
    // 1 torso + 1 head + 1 thigh + 1 shin 预建在 proxy_colliders（腿部仅骑乘且双腿坐平时动态挂入 Bullet 世界）
    assert_eq!(physics.proxy_colliders.len(), 4);
    assert!(!physics.riding_proxy_active);

    // 让左大腿连续平滑地向前抬起 45° 顶起裙摆前片，验证枢轴铰链防腿穿模能把裙片自然顶向前方
    let hip_pos = Vec3::new(1.0, 9.5, 0.0);
    for frame in 1..=20 {
        let angle = -std::f32::consts::FRAC_PI_4 * ((frame as f32) / 12.0).min(1.0);
        let kick_rot = Quat::from_rotation_x(angle);
        let kick_mat = Mat4::from_rotation_translation(kick_rot, hip_pos);
        bone_transforms[3] = kick_mat;
        bone_transforms[4] = kick_mat * Mat4::from_translation(Vec3::new(0.0, -4.0, 0.0));
        bone_transforms[5] = kick_mat * Mat4::from_translation(Vec3::new(0.0, -8.0, 0.0));
        bone_transforms[6] = kick_mat * Mat4::from_translation(Vec3::new(0.0, -8.7, 1.0));
        physics.step_physics_with_bones(
            &bone_transforms,
            &bones,
            1.0 / 30.0,
            Mat4::IDENTITY,
            &cfg,
        );
    }
    let mut out_transforms = bone_transforms.clone();
    let _ = physics.get_dynamic_bone_transforms(&mut out_transforms, &bones, &cfg);
    assert!(
        out_transforms[7].w_axis.z > 1.2,
        "kicked leg should push front skirt forward (+Z in RH), got z={}",
        out_transforms[7].w_axis.z
    );

    crate::physics::config::set_config(saved_cfg);
}

#[test]
fn test_low_physics_fps_dynamic_sync_and_solver_stability() {
    let _guard = TEST_CONFIG_LOCK.lock().unwrap_or_else(|e| e.into_inner());
    let saved_cfg = crate::physics::config::get_config();
    let mut cfg = saved_cfg.clone();
    cfg.enabled = true;
    cfg.gravity_y = -98.0;
    cfg.physics_fps = 30.0;
    cfg.max_substep_count = 5;
    cfg.joints_enabled = true;
    cfg.idle_stabilize_enabled = false;
    cfg.soft_solver_enabled = false;
    crate::physics::config::set_config(cfg.clone());

    let chain_len = 13usize; // 1 root Static + 12 dynamic skirt links
    let step_y = 0.25f32;
    let mut bone_transforms = Vec::with_capacity(chain_len);
    let mut bone_manager = crate::skeleton::BoneManager::new();

    for i in 0..chain_len {
        let y = 10.0 - (i as f32) * step_y;
        bone_transforms.push(Mat4::from_translation(Vec3::new(0.0, y, 0.0)));
        let mut bone = crate::skeleton::BoneLink::new(format!("b_{i}"));
        bone.initial_position = Vec3::new(0.0, y, 0.0);
        bone.parent_index = if i == 0 { -1 } else { (i - 1) as i32 };
        bone_manager.add_bone(bone);
    }
    bone_manager.build_hierarchy();
    bone_manager.update_transforms(false);

    let pmx_rbs: Vec<mmd::pmx::rigid_body::RigidBody> = (0..chain_len)
        .map(|i| mmd::pmx::rigid_body::RigidBody {
            local_name: format!("rb_{i}"),
            universal_name: String::new(),
            bone_index: i as i32,
            group: 0,
            un_collision_group_flag: 0,
            shape: mmd::pmx::rigid_body::RigidBodyShape::Sphere,
            size: [0.1, 0.1, 0.1],
            position: [0.0, 10.0 - (i as f32) * step_y, 0.0],
            rotation: [0.0, 0.0, 0.0],
            mass: 40.0 - (i as f32) * 1.5,
            move_attenuation: 0.4,
            rotation_attenuation: 0.4,
            repulsion: 0.0,
            friction: 0.5,
            mode: if i == 0 {
                mmd::pmx::rigid_body::RigidBodyMode::Static
            } else {
                mmd::pmx::rigid_body::RigidBodyMode::Dynamic
            },
        })
        .collect();
    let pmx_joints: Vec<mmd::pmx::joint::Joint> = (0..(chain_len - 1))
        .map(|i| mmd::pmx::joint::Joint {
            local_name: format!("j_{i}"),
            universal_name: String::new(),
            type_: mmd::pmx::joint::JointType::Spring6DOF,
            rigid_body_a_index: i as i32,
            rigid_body_b_index: (i + 1) as i32,
            position: [0.0, 10.0 - ((i as f32) + 0.5) * step_y, 0.0],
            rotation: [0.0, 0.0, 0.0],
            position_min: [0.0, 0.0, 0.0],
            position_max: [0.0, 0.0, 0.0],
            rotation_min: [-0.2, -0.2, -0.2],
            rotation_max: [0.2, 0.2, 0.2],
            position_spring: [0.0, 0.0, 0.0],
            rotation_spring: [10.0, 10.0, 10.0],
        })
        .collect();

    let mut physics = MMDPhysics::new().expect("create MMDPhysics");
    physics.build_physics(&pmx_rbs, &pmx_joints, &bone_transforms);
    physics.initialize(&bone_transforms);
    assert!((physics.fps - 30.0).abs() < 1e-3);

    let initial_tail_y = bone_transforms[chain_len - 1].w_axis.y;
    for _ in 0..90 {
        physics.sync_bodies_with_model_velocity(
            &bone_transforms,
            1.0 / 60.0,
            Mat4::IDENTITY,
            &cfg,
        );
        physics.step_simulation(1.0 / 60.0, &cfg);
    }
    let mut out_transforms = bone_transforms.clone();
    let _ = physics.get_dynamic_bone_transforms(&mut out_transforms, &bone_manager, &cfg);
    let tail_dy_30 = out_transforms[chain_len - 1].w_axis.y - initial_tail_y;
    assert!(
        tail_dy_30 > -0.5,
        "12-link chain collapsed at 30 FPS: dy={tail_dy_30}"
    );

    // 动态修改 physics_fps、max_substep_count、gravity_y 必须实时同步
    cfg.physics_fps = 60.0;
    cfg.max_substep_count = 8;
    cfg.gravity_y = -49.0;
    physics.step_simulation(1.0 / 60.0, &cfg);
    assert!((physics.fps - 60.0).abs() < 1e-3);
    assert_eq!(physics.max_substep_count, 8);
    assert!((physics.last_gravity_y - (-49.0)).abs() < 1e-3);

    // 验证静止休眠（idle_settled_seconds >= 0.25）时修改 spring_baseline_offset 会立即唤醒物理
    cfg.idle_stabilize_enabled = true;
    physics.idle_settled_seconds = 1.0;
    cfg.spring_baseline_offset = -45.0;
    physics.step_physics_with_bones(&bone_transforms, &bone_manager, 1.0 / 60.0, Mat4::IDENTITY, &cfg);
    assert!(
        physics.idle_settled_seconds < 0.25,
        "修改 spring_baseline_offset 后应立即唤醒静止休眠物理，当前={}",
        physics.idle_settled_seconds
    );
    assert!((physics.last_spring_baseline_offset - (-45.0)).abs() < 1e-3);

    // 验证极端高重（mass=50）+ 静态锁死关节（pmin=pmax=0, rmin=rmax=0）在 -45 蓬松偏移下也不会垂直松脱
    let locked_rbs = vec![
        mmd::pmx::rigid_body::RigidBody {
            local_name: "torso".to_string(),
            universal_name: String::new(),
            bone_index: 0,
            group: 0,
            un_collision_group_flag: 0xFFFF,
            shape: mmd::pmx::rigid_body::RigidBodyShape::Sphere,
            size: [0.4, 0.4, 0.4],
            position: [0.0, 10.0, 0.0],
            rotation: [0.0, 0.0, 0.0],
            mass: 0.0,
            move_attenuation: 0.0,
            rotation_attenuation: 0.0,
            repulsion: 0.0,
            friction: 0.5,
            mode: mmd::pmx::rigid_body::RigidBodyMode::Static,
        },
        mmd::pmx::rigid_body::RigidBody {
            local_name: "locked_collar".to_string(),
            universal_name: String::new(),
            bone_index: 1,
            group: 1,
            un_collision_group_flag: 0xFFFF,
            shape: mmd::pmx::rigid_body::RigidBodyShape::Sphere,
            size: [0.25, 0.25, 0.25],
            position: [0.0, 8.5, -1.3],
            rotation: [0.0, 0.0, 0.0],
            mass: 50.0,
            move_attenuation: 0.9,
            rotation_attenuation: 0.9,
            repulsion: 0.0,
            friction: 0.3,
            mode: mmd::pmx::rigid_body::RigidBodyMode::Dynamic,
        },
    ];
    let locked_joints = vec![mmd::pmx::joint::Joint {
        local_name: "locked_anchor".to_string(),
        universal_name: String::new(),
        type_: mmd::pmx::joint::JointType::Spring6DOF,
        rigid_body_a_index: 0,
        rigid_body_b_index: 1,
        position: [0.0, 9.2, -1.3],
        rotation: [0.0, 0.0, 0.0],
        position_min: [0.0, 0.0, 0.0],
        position_max: [0.0, 0.0, 0.0],
        rotation_min: [0.0, 0.0, 0.0],
        rotation_max: [0.0, 0.0, 0.0],
        position_spring: [0.0, 0.0, 0.0],
        rotation_spring: [0.0, 0.0, 0.0],
    }];
    let locked_bt = vec![
        Mat4::from_translation(Vec3::new(0.0, 10.0, 0.0)),
        Mat4::from_translation(Vec3::new(0.0, 8.5, 1.3)),
    ];
    let mut locked_bm = BoneManager::new();
    for (name, p_idx, pos) in [
        ("下半身", -1, Vec3::new(0.0, 10.0, 0.0)),
        ("collar", 0, Vec3::new(0.0, 8.5, 1.3)),
    ] {
        let mut b = BoneLink::new(name.to_string());
        b.parent_index = p_idx;
        b.initial_position = pos;
        locked_bm.add_link(b);
    }
    locked_bm.build_hierarchy();
    locked_bm.update_transforms(false);
    let mut locked_ph = MMDPhysics::new().expect("create locked physics");
    locked_ph.build_physics(&locked_rbs, &locked_joints, &locked_bt);
    locked_ph.initialize(&locked_bt);
    cfg.soft_solver_enabled = false;
    cfg.idle_stabilize_enabled = false;
    cfg.spring_baseline_offset = -45.0;
    for _ in 0..60 {
        locked_ph.step_physics_with_bones(
            &locked_bt,
            &locked_bm,
            1.0 / 60.0,
            Mat4::IDENTITY,
            &cfg,
        );
    }
    let locked_y = locked_ph.rigid_bodies[1]
        .bullet_body
        .as_ref()
        .unwrap()
        .get_transform()
        .w_axis
        .y;
    assert!(
        (locked_y - 8.5).abs() < 0.08,
        "静态锁死锚点在 -45 偏移下不应垂直拉扯下垂，期望≈8.5，实测={locked_y}"
    );

    crate::physics::config::set_config(saved_cfg);
}

#[test]
fn should_flip_skirt_outward_triggers_only_inside_min_dist() {
    let outward = Vec3::Z;
    assert!(should_flip_skirt_outward(
        Vec3::new(0.0, 0.0, -0.35),
        outward,
        0.35 * 0.35,
        0.8
    ));
    assert!(!should_flip_skirt_outward(
        Vec3::new(0.0, 0.0, -0.95),
        outward,
        0.95 * 0.95,
        0.8
    ));
    assert!(!should_flip_skirt_outward(
        Vec3::new(0.0, 0.0, 0.35),
        outward,
        0.35 * 0.35,
        0.8
    ));
}

#[test]
fn closed_skirt_ring_recovers_after_leg_kick_without_spinlock() {
    let _guard = TEST_CONFIG_LOCK.lock().unwrap_or_else(|e| e.into_inner());
    let saved_cfg = crate::physics::config::get_config();
    let mut cfg = saved_cfg.clone();
    cfg.enabled = true;
    cfg.gravity_y = -98.0;
    cfg.physics_fps = 60.0;
    cfg.max_substep_count = 5;
    cfg.joints_enabled = true;
    cfg.kinematic_filter = true;
    cfg.global_collision_enabled = true;
    cfg.cloth_leg_collision_enabled = true;
    cfg.idle_stabilize_enabled = true;
    cfg.soft_solver_enabled = false;
    cfg.spring_baseline_offset = 0.0;
    crate::physics::config::set_config(cfg.clone());

    // 构造带髋-膝骨链与闭合 4 片 2 层裙环的合成模型，模拟疾跑高抬腿顶开裙摆后急停回弹
    let mut bm = BoneManager::new();
    let bone_specs = [
        ("下半身", -1, Vec3::new(0.0, 10.0, 0.0)),
        ("左足", 0, Vec3::new(0.8, 9.5, 0.0)),
        ("左ひざ", 1, Vec3::new(0.8, 5.2, 0.0)),
        ("左足首", 2, Vec3::new(0.8, 1.0, 0.0)),
        ("右足", 0, Vec3::new(-0.8, 9.5, 0.0)),
        ("右ひざ", 4, Vec3::new(-0.8, 5.2, 0.0)),
        ("右足首", 5, Vec3::new(-0.8, 1.0, 0.0)),
        ("skirt_f_0", 0, Vec3::new(0.0, 9.2, 1.5)),
        ("skirt_f_1", 7, Vec3::new(0.0, 6.8, 1.8)),
        ("skirt_r_0", 0, Vec3::new(1.5, 9.2, 0.0)),
        ("skirt_r_1", 9, Vec3::new(1.8, 6.8, 0.0)),
        ("skirt_b_0", 0, Vec3::new(0.0, 9.2, -1.5)),
        ("skirt_b_1", 11, Vec3::new(0.0, 6.8, -1.8)),
        ("skirt_l_0", 0, Vec3::new(-1.5, 9.2, 0.0)),
        ("skirt_l_1", 13, Vec3::new(-1.8, 6.8, 0.0)),
    ];
    let mut bt = Vec::with_capacity(bone_specs.len());
    for (name, p_idx, pos) in bone_specs {
        let mut b = BoneLink::new(name.to_string());
        b.parent_index = p_idx;
        b.initial_position = pos;
        bm.add_link(b);
        bt.push(Mat4::from_translation(pos));
    }
    bm.build_hierarchy();
    bm.update_transforms(false);

    let mut rbs = Vec::new();
    rbs.push(mmd::pmx::rigid_body::RigidBody {
        local_name: "下半身".to_string(),
        universal_name: String::new(),
        bone_index: 0,
        group: 0,
        un_collision_group_flag: 0xFFFF,
        shape: mmd::pmx::rigid_body::RigidBodyShape::Sphere,
        size: [0.4, 0.4, 0.4],
        position: [0.0, 10.0, 0.0],
        rotation: [0.0, 0.0, 0.0],
        mass: 0.0,
        move_attenuation: 0.5,
        rotation_attenuation: 0.5,
        repulsion: 0.0,
        friction: 0.5,
        mode: mmd::pmx::rigid_body::RigidBodyMode::Static,
    });
    for &(pos_z, b_idx) in &[
        ([0.0_f32, 8.2, -1.6], 7i32),
        ([0.0, 5.8, -1.8], 8),
        ([1.6, 8.2, 0.0], 9),
        ([1.8, 5.8, 0.0], 10),
        ([0.0, 8.2, 1.6], 11),
        ([0.0, 5.8, 1.8], 12),
        ([-1.6, 8.2, 0.0], 13),
        ([-1.8, 5.8, 0.0], 14),
    ] {
        rbs.push(mmd::pmx::rigid_body::RigidBody {
            local_name: format!("Q_ring_{}", b_idx),
            universal_name: String::new(),
            bone_index: b_idx,
            group: 2,
            un_collision_group_flag: 0xFFFB,
            shape: mmd::pmx::rigid_body::RigidBodyShape::Capsule,
            size: [0.35, 1.4, 0.35],
            position: pos_z,
            rotation: [0.0, 0.0, 0.0],
            mass: 1.0,
            move_attenuation: 0.5,
            rotation_attenuation: 0.5,
            repulsion: 0.0,
            friction: 0.2,
            mode: mmd::pmx::rigid_body::RigidBodyMode::Dynamic,
        });
    }

    let mut joints = Vec::new();
    for &(parent_rb, child_rb, j_pos) in &[
        (0i32, 1i32, [0.0_f32, 9.3, -1.5]),
        (1, 2, [0.0, 6.9, -1.7]),
        (0, 3, [1.5, 9.3, 0.0]),
        (3, 4, [1.7, 6.9, 0.0]),
        (0, 5, [0.0, 9.3, 1.5]),
        (5, 6, [0.0, 6.9, 1.7]),
        (0, 7, [-1.5, 9.3, 0.0]),
        (7, 8, [-1.7, 6.9, 0.0]),
    ] {
        joints.push(mmd::pmx::joint::Joint {
            local_name: format!("Q_{}_{}", parent_rb, child_rb),
            universal_name: String::new(),
            type_: mmd::pmx::joint::JointType::Spring6DOF,
            rigid_body_a_index: parent_rb,
            rigid_body_b_index: child_rb,
            position: j_pos,
            rotation: [0.0, 0.0, 0.0],
            position_min: [0.0, 0.0, 0.0],
            position_max: [0.0, 0.0, 0.0],
            rotation_min: [-0.8, -0.4, -0.8],
            rotation_max: [0.8, 0.4, 0.8],
            position_spring: [0.0, 0.0, 0.0],
            rotation_spring: [0.0, 0.0, 0.0],
        });
    }
    // 横向闭合环约束（模拟 MMD Q横_* 关节）
    for &(a, b, pos) in &[
        (2i32, 4i32, [1.2_f32, 5.8, -1.2]),
        (4, 6, [1.2, 5.8, 1.2]),
        (6, 8, [-1.2, 5.8, 1.2]),
        (8, 2, [-1.2, 5.8, -1.2]),
    ] {
        joints.push(mmd::pmx::joint::Joint {
            local_name: format!("Q横_{}_{}", a, b),
            universal_name: String::new(),
            type_: mmd::pmx::joint::JointType::Spring6DOF,
            rigid_body_a_index: a,
            rigid_body_b_index: b,
            position: pos,
            rotation: [0.0, 0.0, 0.0],
            position_min: [-0.25, -0.25, -0.25],
            position_max: [0.25, 0.25, 0.25],
            rotation_min: [-0.6, -0.6, -0.6],
            rotation_max: [0.6, 0.6, 0.6],
            position_spring: [0.0, 0.0, 0.0],
            rotation_spring: [5.0, 5.0, 5.0],
        });
    }

    let mut ph = MMDPhysics::new().expect("create ring physics");
    ph.build_physics(&rbs, &joints, &bt);
    ph.initialize(&bt);
    for _ in 0..90 {
        ph.step_physics_with_bones(&bt, &bm, 1.0 / 60.0, Mat4::IDENTITY, &cfg);
    }
    let rest_pos: Vec<Vec3> = (1..=8)
        .map(|i| {
            ph.rigid_bodies[i]
                .bullet_body
                .as_ref()
                .unwrap()
                .get_transform()
                .w_axis
                .truncate()
        })
        .collect();

    // 模拟疾跑交替高抬腿 + 向前位移动作
    let mut pz = 0.0_f32;
    for f in 0..90 {
        let phase = (f as f32) * 0.25;
        let l_kick = phase.sin().max(0.0) * 1.05;
        let r_kick = (-phase.sin()).max(0.0) * 1.05;
        pz -= 0.12;
        let l_knee_pos = Vec3::new(0.8, 9.5 - 4.3 * l_kick.cos(), 4.3 * l_kick.sin());
        let r_knee_pos = Vec3::new(-0.8, 9.5 - 4.3 * r_kick.cos(), 4.3 * r_kick.sin());
        bt[2] = Mat4::from_rotation_translation(Quat::from_rotation_x(-l_kick), l_knee_pos);
        bt[3] = Mat4::from_translation(l_knee_pos + Vec3::new(0.0, -4.0, -0.6 * l_kick));
        bt[5] = Mat4::from_rotation_translation(Quat::from_rotation_x(-r_kick), r_knee_pos);
        bt[6] = Mat4::from_translation(r_knee_pos + Vec3::new(0.0, -4.0, -0.6 * r_kick));
        ph.step_physics_with_bones(
            &bt,
            &bm,
            1.0 / 60.0,
            Mat4::from_translation(Vec3::new(0.0, 0.0, pz)),
            &cfg,
        );
    }

    // 急停恢复站立待机：腿骨归位，运行 240 帧验证闭合裙环干净回弹且不发生旋转死锁
    bt[2] = Mat4::from_translation(Vec3::new(0.8, 5.2, 0.0));
    bt[3] = Mat4::from_translation(Vec3::new(0.8, 1.0, 0.0));
    bt[5] = Mat4::from_translation(Vec3::new(-0.8, 5.2, 0.0));
    bt[6] = Mat4::from_translation(Vec3::new(-0.8, 1.0, 0.0));
    for _ in 0..240 {
        ph.step_physics_with_bones(
            &bt,
            &bm,
            1.0 / 60.0,
            Mat4::from_translation(Vec3::new(0.0, 0.0, pz)),
            &cfg,
        );
    }
    let max_drift = (1..=8)
        .enumerate()
        .map(|(k, i)| {
            let p = ph.rigid_bodies[i]
                .bullet_body
                .as_ref()
                .unwrap()
                .get_transform()
                .w_axis
                .truncate();
            p.distance(rest_pos[k])
        })
        .fold(0.0_f32, f32::max);
    let max_ang_sq = (1..=8)
        .map(|i| {
            ph.rigid_bodies[i]
                .bullet_body
                .as_ref()
                .unwrap()
                .get_angular_velocity()
                .length_squared()
        })
        .fold(0.0_f32, f32::max);

    assert!(
        max_drift < 0.25,
        "闭合裙环急停后应稳定回弹，实测最大漂移={max_drift}"
    );
    assert!(
        max_ang_sq < 1.0,
        "闭合裙环停步后不应残留高频打转死锁，实测 max_ang_sq={max_ang_sq}"
    );

    // 额外验证 120-120 FPS 伴随常见渲染帧时间微小波动时，裙环停步后稳定收敛且不残留高频微抖
    cfg.physics_fps = 120.0;
    crate::physics::config::set_config(cfg.clone());
    let mut ph120 = MMDPhysics::new().expect("create 120Hz ring physics");
    ph120.build_physics(&rbs, &joints, &bt);
    ph120.initialize(&bt);
    for f in 0..180 {
        let dt = if f % 2 == 0 { 0.0085 } else { 0.0081 };
        ph120.step_physics_with_bones(&bt, &bm, dt, Mat4::IDENTITY, &cfg);
    }
    let mut prev_positions: Vec<Vec3> = (1..=8)
        .map(|i| {
            ph120.rigid_bodies[i]
                .bullet_body
                .as_ref()
                .unwrap()
                .get_transform()
                .w_axis
                .truncate()
        })
        .collect();
    let mut max_frame_jitter = 0.0_f32;
    for f in 0..60 {
        let dt = if f % 2 == 0 { 0.0086 } else { 0.0080 };
        ph120.step_physics_with_bones(&bt, &bm, dt, Mat4::IDENTITY, &cfg);
        let mut out120 = bt.clone();
        let _ = ph120.get_dynamic_bone_transforms(&mut out120, &bm, &cfg);
        for (k, i) in (1..=8).enumerate() {
            let p = ph120.rigid_bodies[i]
                .bullet_body
                .as_ref()
                .unwrap()
                .get_transform()
                .w_axis
                .truncate();
            max_frame_jitter = max_frame_jitter.max(p.distance(prev_positions[k]));
            prev_positions[k] = p;
        }
    }
    assert!(
        max_frame_jitter < 0.005,
        "120 FPS 下静止后裙摆帧间位移抖动应收敛到极小值，实测={max_frame_jitter}"
    );

    crate::physics::config::set_config(saved_cfg);
}

#[test]
fn riding_mode_toggles_proxy_leg_colliders_cleanly() {
    let _guard = TEST_CONFIG_LOCK.lock().unwrap_or_else(|e| e.into_inner());
    let saved_cfg = crate::physics::config::get_config();
    let mut cfg = saved_cfg.clone();
    cfg.enabled = true;
    cfg.cloth_leg_collision_enabled = true;
    cfg.global_collision_enabled = true;
    cfg.idle_stabilize_enabled = true;
    crate::physics::config::set_config(cfg.clone());

    let mut bm = BoneManager::new();
    let specs = [
        ("下半身", -1, Vec3::new(0.0, 10.0, 0.0)),
        ("左足", 0, Vec3::new(0.8, 9.5, 0.0)),
        ("左ひざ", 1, Vec3::new(0.8, 5.2, 0.0)),
        ("右足", 0, Vec3::new(-0.8, 9.5, 0.0)),
        ("右ひざ", 3, Vec3::new(-0.8, 5.2, 0.0)),
    ];
    let mut bt = Vec::with_capacity(specs.len());
    for (name, p_idx, pos) in specs {
        let mut b = BoneLink::new(name.to_string());
        b.parent_index = p_idx;
        b.initial_position = pos;
        bm.add_link(b);
        bt.push(Mat4::from_translation(pos));
    }
    bm.build_hierarchy();
    bm.update_transforms(false);

    let mut ph = MMDPhysics::new().expect("create riding gate physics");
    ph.init_proxy_colliders(&bm, &bt);
    assert_eq!(ph.proxy_colliders.len(), 2); // 1 左大腿 + 1 右大腿（无 torso/head）
    assert!(!ph.riding_proxy_active);

    // 1. 站姿 + 骑乘标记为 true：大腿未抬平，仍不启用代理胶囊
    ph.set_riding_mode(true);
    ph.step_physics_with_bones(&bt, &bm, 1.0 / 60.0, Mat4::IDENTITY, &cfg);
    assert!(!ph.riding_proxy_active);

    // 2. 双腿抬平 + 骑乘标记为 true：挂入腿部代理胶囊
    let mut sit_bt = bt.clone();
    sit_bt[2] = Mat4::from_translation(Vec3::new(0.8, 9.3, 4.3));
    sit_bt[4] = Mat4::from_translation(Vec3::new(-0.8, 9.3, 4.3));
    ph.step_physics_with_bones(&sit_bt, &bm, 1.0 / 60.0, Mat4::IDENTITY, &cfg);
    assert!(ph.riding_proxy_active);

    // 3. 即使双腿仍水平，只要退出骑乘标记（下船）立刻移除腿部代理胶囊
    ph.set_riding_mode(false);
    ph.step_physics_with_bones(&sit_bt, &bm, 1.0 / 60.0, Mat4::IDENTITY, &cfg);
    assert!(!ph.riding_proxy_active);

    // 4. 再次开启骑乘后直接 drop，验证释放无双删/泄漏
    ph.set_riding_mode(true);
    ph.step_physics_with_bones(&sit_bt, &bm, 1.0 / 60.0, Mat4::IDENTITY, &cfg);
    assert!(ph.riding_proxy_active);
    drop(ph);

    crate::physics::config::set_config(saved_cfg);
}

#[test]
fn bullet3_parallel_32_worlds_500_frames_no_crash_nan_or_leak() {
    use rayon::prelude::*;
    let _guard = TEST_CONFIG_LOCK.lock().unwrap_or_else(|e| e.into_inner());

    let cfg = crate::physics::config::get_config();
    let specs = [
        ("下半身", -1, Vec3::new(0.0, 10.0, 0.0)),
        ("上半身", 0, Vec3::new(0.0, 12.0, 0.0)),
        ("頭", 1, Vec3::new(0.0, 16.0, 0.0)),
        ("髪1", 2, Vec3::new(0.3, 15.0, -0.4)),
        ("髪2", 3, Vec3::new(0.3, 13.0, -0.4)),
        ("左足", 0, Vec3::new(1.0, 9.5, 0.0)),
        ("右足", 0, Vec3::new(-1.0, 9.5, 0.0)),
    ];
    let mut base_bones = BoneManager::new();
    let mut base_transforms = Vec::with_capacity(specs.len());
    for (name, parent, pos) in specs {
        let mut b = BoneLink::new(name.to_string());
        b.parent_index = parent;
        b.initial_position = pos;
        base_bones.add_link(b);
        base_transforms.push(Mat4::from_translation(pos));
    }
    base_bones.build_hierarchy();
    base_bones.update_transforms(false);

    let rbs = vec![
        mmd::pmx::rigid_body::RigidBody {
            local_name: "下半身".to_string(),
            universal_name: String::new(),
            bone_index: 0,
            group: 0,
            un_collision_group_flag: 0xFFFF,
            shape: mmd::pmx::rigid_body::RigidBodyShape::Sphere,
            size: [0.5, 0.5, 0.5],
            position: [0.0, 10.0, 0.0],
            rotation: [0.0, 0.0, 0.0],
            mass: 1.0,
            move_attenuation: 0.5,
            rotation_attenuation: 0.5,
            repulsion: 0.0,
            friction: 0.5,
            mode: mmd::pmx::rigid_body::RigidBodyMode::Static,
        },
        mmd::pmx::rigid_body::RigidBody {
            local_name: "髪1".to_string(),
            universal_name: String::new(),
            bone_index: 3,
            group: 1,
            un_collision_group_flag: 0xFFFF,
            shape: mmd::pmx::rigid_body::RigidBodyShape::Sphere,
            size: [0.2, 0.2, 0.2],
            position: [0.3, 15.0, 0.4],
            rotation: [0.0, 0.0, 0.0],
            mass: 1.5,
            move_attenuation: 0.3,
            rotation_attenuation: 0.3,
            repulsion: 0.0,
            friction: 0.4,
            mode: mmd::pmx::rigid_body::RigidBodyMode::Dynamic,
        },
        mmd::pmx::rigid_body::RigidBody {
            local_name: "髪2".to_string(),
            universal_name: String::new(),
            bone_index: 4,
            group: 1,
            un_collision_group_flag: 0xFFFF,
            shape: mmd::pmx::rigid_body::RigidBodyShape::Sphere,
            size: [0.2, 0.2, 0.2],
            position: [0.3, 13.0, 0.4],
            rotation: [0.0, 0.0, 0.0],
            mass: 1.5,
            move_attenuation: 0.3,
            rotation_attenuation: 0.3,
            repulsion: 0.0,
            friction: 0.4,
            mode: mmd::pmx::rigid_body::RigidBodyMode::Dynamic,
        },
    ];
    let joints = vec![
        mmd::pmx::joint::Joint {
            local_name: "hair_j1".to_string(),
            universal_name: String::new(),
            type_: mmd::pmx::joint::JointType::Spring6DOF,
            rigid_body_a_index: 0,
            rigid_body_b_index: 1,
            position: [0.3, 15.5, 0.4],
            rotation: [0.0, 0.0, 0.0],
            position_min: [0.0, 0.0, 0.0],
            position_max: [0.0, 0.0, 0.0],
            rotation_min: [-0.8, -0.4, -0.4],
            rotation_max: [0.8, 0.4, 0.4],
            position_spring: [0.0, 0.0, 0.0],
            rotation_spring: [2.0, 2.0, 2.0],
        },
        mmd::pmx::joint::Joint {
            local_name: "hair_j2".to_string(),
            universal_name: String::new(),
            type_: mmd::pmx::joint::JointType::Spring6DOF,
            rigid_body_a_index: 1,
            rigid_body_b_index: 2,
            position: [0.3, 14.0, 0.4],
            rotation: [0.0, 0.0, 0.0],
            position_min: [0.0, 0.0, 0.0],
            position_max: [0.0, 0.0, 0.0],
            rotation_min: [-0.8, -0.4, -0.4],
            rotation_max: [0.8, 0.4, 0.4],
            position_spring: [0.0, 0.0, 0.0],
            rotation_spring: [2.0, 2.0, 2.0],
        },
    ];

    let stats_before = crate::physics::bullet_ffi::get_alloc_stats();
    let results: Vec<bool> = (0..32_usize)
        .into_par_iter()
        .map(|world_idx| {
            let bones = base_bones.clone_with_new_id();
            let mut transforms = base_transforms.clone();
            let mut physics = MMDPhysics::new().expect("create parallel physics world");
            physics.build_physics(&rbs, &joints, &transforms);
            physics.init_proxy_colliders(&bones, &transforms);
            physics.initialize(&transforms);

            let phase = world_idx as f32 * 0.2;
            let mut ok = true;
            for frame in 0..500_usize {
                let t = frame as f32 * (1.0 / 60.0) + phase;
                let model_transform = Mat4::from_translation(Vec3::new(t.sin() * 0.6, 0.0, t.cos() * 0.3));
                physics.step_physics_with_bones(&transforms, &bones, 1.0 / 60.0, model_transform, &cfg);
                physics.sync_bones(&mut transforms);
                if transforms.iter().any(|m| !m.is_finite()) {
                    ok = false;
                    break;
                }
            }
            drop(physics);
            ok
        })
        .collect();

    assert!(results.iter().all(|&ok| ok), "all 32 parallel worlds must remain finite for 500 frames");
    let stats_after = crate::physics::bullet_ffi::get_alloc_stats();
    assert_eq!(stats_before.worlds, stats_after.worlds, "worlds count leak detected");
    assert_eq!(stats_before.shapes, stats_after.shapes, "shapes count leak detected");
    assert_eq!(stats_before.rigid_bodies, stats_after.rigid_bodies, "rigid_bodies count leak detected");
    assert_eq!(stats_before.constraints, stats_after.constraints, "constraints count leak detected");
    assert_eq!(stats_before.motion_states, stats_after.motion_states, "motion_states count leak detected");
}

#[test]
fn clamp_dynamic_bone_stretch_preserves_rotation_and_caps_runaway_offset() {
    let rot = Mat4::from_rotation_y(0.7);
    let mut bone_mat = Mat4::from_translation(Vec3::new(10.0, 2.0, -3.0)) * rot;
    let anchor = Vec3::new(1.0, 2.0, -3.0);
    let limit = max_dynamic_bone_stretch(2.0, true);
    assert!((limit - 0.75).abs() < 1e-5);
    assert!(clamp_dynamic_bone_stretch(&mut bone_mat, anchor, limit));
    let clamped_dist = (bone_mat.w_axis.truncate() - anchor).length();
    assert!((clamped_dist - limit).abs() < 1e-4);
    // 旋转列向量必须原样保留
    assert!((bone_mat.x_axis - rot.x_axis).length() < 1e-5);
    assert!((bone_mat.z_axis - rot.z_axis).length() < 1e-5);
    // 已在球面内的正常偏移不应被改动
    assert!(!clamp_dynamic_bone_stretch(&mut bone_mat, anchor, limit + 0.1));
}

#[test]
fn ragdoll_active_skips_standing_leg_cloth_projection_and_clears_velocity() {
    let _guard = TEST_CONFIG_LOCK.lock().unwrap_or_else(|e| e.into_inner());
    let saved_cfg = crate::physics::config::get_config();
    let mut cfg = saved_cfg.clone();
    cfg.cloth_leg_collision_enabled = true;
    crate::physics::config::set_config(cfg.clone());

    let mut bm = BoneManager::new();
    let specs = [
        ("下半身", -1, Vec3::new(0.0, 10.0, 0.0)),
        ("左足", 0, Vec3::new(1.0, 9.5, 0.0)),
        ("左ひざ", 1, Vec3::new(1.0, 5.2, 0.0)),
        ("スカート前", 0, Vec3::new(1.0, 7.5, 0.1)),
    ];
    let mut bt = Vec::new();
    for (name, p_idx, pos) in specs {
        let mut b = BoneLink::new(name.to_string());
        b.parent_index = p_idx;
        b.initial_position = pos;
        bm.add_link(b);
        bt.push(Mat4::from_translation(pos));
    }
    bm.build_hierarchy();
    bm.update_transforms(false);

    let rbs = vec![mmd::pmx::rigid_body::RigidBody {
        local_name: "スカート前".to_string(),
        universal_name: String::new(),
        bone_index: 3,
        group: 1,
        un_collision_group_flag: 0xFFFF,
        shape: mmd::pmx::rigid_body::RigidBodyShape::Sphere,
        size: [0.3, 0.3, 0.3],
        position: [1.0, 7.5, -0.1],
        rotation: [0.0, 0.0, 0.0],
        mass: 2.0,
        move_attenuation: 0.2,
        rotation_attenuation: 0.2,
        repulsion: 0.0,
        friction: 0.3,
        mode: mmd::pmx::rigid_body::RigidBodyMode::Dynamic,
    }];
    let mut ph = MMDPhysics::new().expect("create ragdoll physics test world");
    ph.build_physics(&rbs, &[], &bt);
    ph.init_proxy_colliders(&bm, &bt);
    ph.initialize(&bt);
    ph.set_ragdoll_active(true);

    // 赋予一个大的初始速度，清零后应归零；布娃娃态下 resolve_leg_cloth_collisions 必须跳过
    if let Some(ref body) = ph.rigid_bodies[0].bullet_body {
        body.set_linear_velocity(12.0, -8.0, 5.0);
        body.set_angular_velocity(3.0, 4.0, -2.0);
    }
    ph.clear_dynamic_velocities();
    if let Some(ref body) = ph.rigid_bodies[0].bullet_body {
        assert!(body.get_linear_velocity().length() < 1e-5);
        assert!(body.get_angular_velocity().length() < 1e-5);
    }
    ph.resolve_leg_cloth_collisions(&bt, &bm, &cfg);
    assert!(!ph.last_collision_pushed);

    drop(ph);
    crate::physics::config::set_config(saved_cfg);
}
