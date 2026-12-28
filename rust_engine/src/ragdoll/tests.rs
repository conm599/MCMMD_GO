use super::*;

#[test]
fn inv_z_limit_mapping_keeps_forward_thigh_and_prevents_backward_hyperextension() {
    const DEG: f32 = std::f32::consts::PI / 180.0;
    // 右手大腿限位：fwd=-105°, back=+28°, swing=±58°, twist=±40°
    let rh_lo = Vec3::new(-105.0 * DEG, -58.0 * DEG, -40.0 * DEG);
    let rh_hi = Vec3::new(28.0 * DEG, 58.0 * DEG, 40.0 * DEG);
    let (b_lo, b_hi) = map_rh_limits_to_inv_z(rh_lo, rh_hi);

    assert!((b_lo.x - (-28.0 * DEG)).abs() < 1e-5);
    assert!((b_hi.x - (105.0 * DEG)).abs() < 1e-5);
    assert!(b_lo.y.abs() <= 82.0 * DEG && b_hi.y.abs() <= 82.0 * DEG);
    assert!((b_lo.z - (-40.0 * DEG)).abs() < 1e-5);
}

#[test]
fn random_pose_impulses_cover_forward_side_and_backward_falls() {
    let front_lh = Vec3::new(0.0, 0.0, -1.0);
    let side_lh = Vec3::X;
    assert_eq!(
        compute_random_part_impulse(spec::CHEST, 0, UNIT_TO_M, front_lh, side_lh),
        (Vec3::ZERO, Vec3::ZERO)
    );

    let mut forward_count = 0;
    let mut backward_count = 0;
    let mut side_count = 0;
    for seed in 1..=200 {
        let (lin, _) = compute_random_part_impulse(
            spec::UPPER_CHEST,
            seed * 977 + 13,
            UNIT_TO_M,
            front_lh,
            side_lh,
        );
        let fwd = lin.dot(front_lh);
        let sid = lin.dot(side_lh).abs();
        if fwd > 5.0 {
            forward_count += 1;
        } else if fwd < -5.0 {
            backward_count += 1;
        }
        if sid > 5.0 {
            side_count += 1;
        }
    }
    assert!(forward_count >= 40, "前扑样本过少: {forward_count}");
    assert!(backward_count >= 20, "后仰样本过少: {backward_count}");
    assert!(side_count >= 40, "侧倒样本过少: {side_count}");

    let (l_arm_lin, l_arm_ang) =
        compute_random_part_impulse(spec::L_UPPER_ARM, 424242, UNIT_TO_M, front_lh, side_lh);
    let (r_arm_lin, r_arm_ang) =
        compute_random_part_impulse(spec::R_UPPER_ARM, 424242, UNIT_TO_M, front_lh, side_lh);
    assert!((l_arm_lin - r_arm_lin).length() > 0.5);
    assert!((l_arm_ang - r_arm_ang).length() > 0.5);
}

#[test]
fn kinematic_ground_blocks_dynamic_ragdoll_body_by_default() {
    let world = BulletWorld::new(0.0, -9.81 / UNIT_TO_M, 0.0).expect("BulletWorld 创建失败");
    let ground_half_y = 0.25f32;
    let ground_shape = BulletShape::r#box(160.0, ground_half_y, 160.0).unwrap();
    let ground_info = RigidBodyInfo {
        mass: 0.0,
        linear_damping: 0.0,
        angular_damping: 0.0,
        friction: 0.75,
        restitution: 0.0,
        additional_damping: false,
        is_kinematic: true,
        disable_deactivation: true,
        no_contact_response: false,
        initial_transform: Mat4::from_translation(Vec3::new(0.0, -ground_half_y, 0.0)),
    };
    let ground = BulletRigidBody::new(&ground_info, &ground_shape).unwrap();
    world.add_rigid_body(&ground, GROUP_GROUND, MASK_GROUND);

    let radius = 0.5f32;
    let body_shape = BulletShape::capsule(radius, 1.0).unwrap();
    let body_info = RigidBodyInfo {
        mass: 5.0,
        linear_damping: 0.22,
        angular_damping: 0.55,
        friction: 0.70,
        restitution: 0.04,
        additional_damping: false,
        is_kinematic: false,
        disable_deactivation: true,
        no_contact_response: false,
        initial_transform: Mat4::from_translation(Vec3::new(0.0, 2.0, 0.0)),
    };
    let body = BulletRigidBody::new(&body_info, &body_shape).unwrap();
    world.add_rigid_body(&body, GROUP_BODY, MASK_BODY);

    for _ in 0..90 {
        world.step(1.0 / 60.0, 5, 1.0 / 60.0);
    }

    let final_y = body.get_position().y;
    assert!(
        final_y > 0.35,
        "动态刚体应被运动学地面托住而不能穿透下沉，当前 final_y={final_y}"
    );
}

#[test]
fn ragdoll_template_key_distinguishes_geometry_and_name() {
    let v_a = crate::model::RuntimeVertex {
        position: Vec3::new(0.0, 1.0, 0.0),
        normal: Vec3::Y,
        uv: glam::Vec2::ZERO,
    };
    let mut v_b = v_a.clone();
    v_b.position = Vec3::new(0.0, 2.0, 0.0);
    let h_a1 = hash_vertex_samples(&[v_a.clone(), v_a.clone()], 2);
    let h_a2 = hash_vertex_samples(&[v_a.clone(), v_a.clone()], 2);
    let h_b = hash_vertex_samples(&[v_a, v_b], 2);
    assert_eq!(h_a1, h_a2);
    assert_ne!(h_a1, h_b);
    assert_ne!(hash_str("modelA"), hash_str("modelB"));
}
