//! 布娃娃随机倒地方向、各部位协同冲量与关节 inv_z 限位映射

use glam::Vec3;

use super::spec::{self, UNIT_TO_M};

/// 将右手空间关节欧拉限位转换为 `inv_z` 左手约束帧限位，并限制 Y 轴在 ±82° 内避免 Bullet XYZ 万向锁。
///
/// 因为 `S * R_x(x) * R_y(y) * R_z(z) * S = R_x(-x) * R_y(-y) * R_z(+z)`，
/// X 与 Y 轴角度必须取反并交换上下限，Z 轴保持不变。
#[inline]
pub(super) fn map_rh_limits_to_inv_z(ang_lower_rh: Vec3, ang_upper_rh: Vec3) -> (Vec3, Vec3) {
    const MAX_Y_RAD: f32 = 82.0 * std::f32::consts::PI / 180.0;
    let lo = Vec3::new(
        -ang_upper_rh.x,
        (-ang_upper_rh.y).clamp(-MAX_Y_RAD, MAX_Y_RAD),
        ang_lower_rh.z,
    );
    let hi = Vec3::new(
        -ang_lower_rh.x,
        (-ang_lower_rh.y).clamp(-MAX_Y_RAD, MAX_Y_RAD),
        ang_upper_rh.z,
    );
    (lo, hi)
}

#[inline]
fn splitmix64_next(state: &mut u64) -> u64 {
    *state = state.wrapping_add(0x9E37_79B9_7F4A_7C15);
    let mut z = *state;
    z = (z ^ (z >> 30)).wrapping_mul(0xBF58_476D_1CE4_E5B9);
    z = (z ^ (z >> 27)).wrapping_mul(0x94D0_49BB_1331_11EB);
    z ^ (z >> 31)
}

#[inline]
fn next_unit_signed(state: &mut u64) -> f32 {
    let bits = (splitmix64_next(state) >> 40) as u32;
    (bits as f32 / ((1u32 << 24) - 1) as f32) * 2.0 - 1.0
}

#[inline]
fn next_unit_01(state: &mut u64) -> f32 {
    let bits = (splitmix64_next(state) >> 40) as u32;
    bits as f32 / ((1u32 << 24) - 1) as f32
}

/// 从种子算出整具尸体的随机水平倾倒方向（Bullet 左手空间）与倾覆角速度强度：
/// 刻意均衡覆盖 前扑(约38%) / 左右侧倒(约38%) / 后仰(约24%)，避免因人体足底与攻击击退天然偏后仰而永远朝后倒。
pub(super) fn resolve_corpse_fall_direction(seed: u32, front_lh: Vec3, side_lh: Vec3) -> (Vec3, f32) {
    let f = if front_lh.length_squared() > 0.1 {
        Vec3::new(front_lh.x, 0.0, front_lh.z).normalize()
    } else {
        Vec3::new(0.0, 0.0, -1.0)
    };
    let s = if side_lh.length_squared() > 0.1 {
        Vec3::new(side_lh.x, 0.0, side_lh.z).normalize()
    } else {
        Vec3::X
    };
    let mut rng = (seed as u64) ^ 0xA24B_AED4_963E_E407;
    let bucket = next_unit_01(&mut rng);
    let spread = next_unit_signed(&mut rng) * 0.48; // ~±27.5° 偏角
    let (base_dir, intensity) = if bucket < 0.38 {
        // 前扑（脸朝下/斜前栽倒）：给予更高倾覆强度越过脚尖前支点
        (f, 1.15 + next_unit_01(&mut rng) * 0.45)
    } else if bucket < 0.57 {
        // 左侧卧
        (s, 0.95 + next_unit_01(&mut rng) * 0.45)
    } else if bucket < 0.76 {
        // 右侧卧
        (-s, 0.95 + next_unit_01(&mut rng) * 0.45)
    } else {
        // 后仰
        (-f, 0.85 + next_unit_01(&mut rng) * 0.40)
    };
    let rot = glam::Quat::from_rotation_y(spread);
    let dir = (rot * base_dir).normalize_or_zero();
    (dir, intensity)
}

/// 根据随机种子为各身体部位生成协同全身倾覆线速度与角速度微扰，避免每次死亡姿势雷同或只往后仰。
/// `seed == 0` 时返回双零向量（确定性原味物理）。
pub(super) fn compute_random_part_impulse(
    part_index: usize,
    seed: u32,
    unit_to_m: f32,
    front_lh: Vec3,
    side_lh: Vec3,
) -> (Vec3, Vec3) {
    if seed == 0 {
        return (Vec3::ZERO, Vec3::ZERO);
    }
    let safe_scale = if unit_to_m.is_finite() && unit_to_m > 1e-6 {
        unit_to_m
    } else {
        UNIT_TO_M
    };
    let m_to_u = 1.0 / safe_scale;

    let (fall_dir, intensity) = resolve_corpse_fall_direction(seed, front_lh, side_lh);
    // 绕 Y × fall_dir 正转可让直立刚体向 fall_dir 方向翻倒（克服 angular_damping=0.55 与脚底支撑）
    let topple_axis = Vec3::Y.cross(fall_dir).normalize_or_zero();

    let mut body_rng = (seed as u64) ^ 0x517C_C1B7_2722_0A95;
    let fall_speed = (1.10 * intensity) * m_to_u;
    let topple_omega = 5.4 * intensity;
    let spine_twist = next_unit_signed(&mut body_rng) * 2.6;
    let is_forward_fall = fall_dir.dot(front_lh) > 0.25;

    let mut part_rng =
        (seed as u64).wrapping_mul(0xD6E8_FEB8_6659_FD93) ^ ((part_index as u64 + 1) * 0x9E37_79B9);
    let leg_side = if side_lh.length_squared() > 0.1 {
        Vec3::new(side_lh.x, 0.0, side_lh.z).normalize()
    } else {
        Vec3::X
    };

    let (lin, ang) = match part_index {
        spec::PELVIS => (
            fall_dir * (fall_speed * 0.45) + Vec3::Y * (0.35 * intensity * m_to_u),
            topple_axis * (topple_omega * 0.85)
                + Vec3::new(
                    next_unit_signed(&mut part_rng) * 0.8,
                    spine_twist * 0.85,
                    next_unit_signed(&mut part_rng) * 0.8,
                ),
        ),
        spec::CHEST | spec::UPPER_CHEST => {
            let weight = if part_index == spec::CHEST { 1.15 } else { 1.50 };
            (
                fall_dir * (fall_speed * weight)
                    + Vec3::new(
                        next_unit_signed(&mut part_rng) * 0.28 * m_to_u,
                        next_unit_01(&mut part_rng) * 0.18 * m_to_u,
                        next_unit_signed(&mut part_rng) * 0.28 * m_to_u,
                    ),
                topple_axis * topple_omega
                    + Vec3::new(
                        next_unit_signed(&mut part_rng) * 1.3,
                        spine_twist,
                        next_unit_signed(&mut part_rng) * 1.3,
                    ),
            )
        }
        spec::HEAD => (
            fall_dir * (fall_speed * 1.40)
                + Vec3::new(
                    next_unit_signed(&mut part_rng) * 0.35 * m_to_u,
                    0.0,
                    next_unit_signed(&mut part_rng) * 0.35 * m_to_u,
                ),
            topple_axis * (topple_omega * 0.90)
                + Vec3::new(
                    next_unit_signed(&mut part_rng) * 4.2,
                    next_unit_signed(&mut part_rng) * 4.0,
                    next_unit_signed(&mut part_rng) * 4.2,
                ),
        ),
        spec::L_UPPER_ARM
        | spec::R_UPPER_ARM
        | spec::L_LOWER_ARM
        | spec::R_LOWER_ARM
        | spec::L_HAND
        | spec::R_HAND => {
            let is_hand = part_index == spec::L_HAND || part_index == spec::R_HAND;
            let amp = if is_hand { 0.45 } else { 0.90 };
            let ang_amp = if is_hand { 4.8 } else { 6.8 };
            (
                fall_dir * (fall_speed * 0.95)
                    + Vec3::new(
                        next_unit_signed(&mut part_rng) * amp * m_to_u,
                        next_unit_signed(&mut part_rng) * (amp * 0.45) * m_to_u,
                        next_unit_signed(&mut part_rng) * amp * m_to_u,
                    ),
                topple_axis * (topple_omega * 0.65)
                    + Vec3::new(
                        next_unit_signed(&mut part_rng) * ang_amp,
                        next_unit_signed(&mut part_rng) * ang_amp,
                        next_unit_signed(&mut part_rng) * ang_amp,
                    ),
            )
        }
        spec::L_FOOT | spec::R_FOOT => {
            // 前扑时脚底略微向后打滑离地并同向翻转，避免高摩擦鞋底卡在地板把躯干弹回后仰
            let slip = if is_forward_fall { -0.55 } else { 0.15 };
            (
                fall_dir * (fall_speed * slip)
                    + Vec3::new(
                        next_unit_signed(&mut part_rng) * 0.25 * m_to_u,
                        if is_forward_fall { 0.45 * m_to_u } else { 0.0 },
                        next_unit_signed(&mut part_rng) * 0.25 * m_to_u,
                    ),
                topple_axis * (topple_omega * 0.70)
                    + Vec3::new(
                        next_unit_signed(&mut part_rng) * 2.5,
                        next_unit_signed(&mut part_rng) * 2.0,
                        next_unit_signed(&mut part_rng) * 2.5,
                    ),
            )
        }
        spec::L_LOWER_LEG | spec::R_LOWER_LEG => {
            // 小腿：前扑时配合自然向后屈膝，让膝盖先发软跪倒再扑向地面
            let knee_flex_omega = if is_forward_fall { 4.2 } else { 0.0 };
            (
                fall_dir * (fall_speed * 0.15)
                    + Vec3::new(
                        next_unit_signed(&mut part_rng) * 0.40 * m_to_u,
                        0.0,
                        next_unit_signed(&mut part_rng) * 0.40 * m_to_u,
                    ),
                topple_axis * (topple_omega * 0.55)
                    + leg_side * knee_flex_omega
                    + Vec3::new(
                        next_unit_signed(&mut part_rng) * 3.8,
                        next_unit_signed(&mut part_rng) * 2.8,
                        next_unit_signed(&mut part_rng) * 3.8,
                    ),
            )
        }
        _ => {
            // 大腿：随骨盆同向翻转，并带不对称屈伸外展角速度
            (
                fall_dir * (fall_speed * 0.30)
                    + Vec3::new(
                        next_unit_signed(&mut part_rng) * 0.45 * m_to_u,
                        0.0,
                        next_unit_signed(&mut part_rng) * 0.45 * m_to_u,
                    ),
                topple_axis * (topple_omega * 0.75)
                    + Vec3::new(
                        next_unit_signed(&mut part_rng) * 4.2,
                        next_unit_signed(&mut part_rng) * 3.4,
                        next_unit_signed(&mut part_rng) * 4.2,
                    ),
            )
        }
    };
    (lin, ang)
}
