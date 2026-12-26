//! 负责骨骼、表情与相机动画轨道求值。

use glam::{Mat3, Mat4, Quat, Vec3};
use std::collections::BTreeMap;
use std::ops::Bound;

use super::bezier_curve::BezierCurveFactory;
use super::interpolation::{
    coefficient, lerp_element_wise, lerp_f32, BoneKeyframeInterpolation, KeyframeInterpolationPoint,
};
use super::keyframe::{BoneKeyframe, IkKeyframe, MorphKeyframe};

/// 骨骼帧变换结果
#[derive(Debug, Clone, Copy)]
pub struct BoneFrameTransform {
    /// 平移
    pub translation: Vec3,
    /// 旋转
    pub orientation: Quat,
    /// 插值参数
    pub interpolation: BoneKeyframeInterpolation,
    /// 本地变换混合系数（用于物理过渡）
    pub local_transform_mix: Option<f32>,
    /// 是否启用物理
    pub enable_physics: bool,
    /// 是否禁用物理
    pub disable_physics: bool,
}

impl Default for BoneFrameTransform {
    fn default() -> Self {
        Self {
            translation: Vec3::ZERO,
            orientation: Quat::IDENTITY,
            interpolation: BoneKeyframeInterpolation::default(),
            local_transform_mix: None,
            enable_physics: false,
            disable_physics: false,
        }
    }
}

impl BoneFrameTransform {
    /// 混合平移（考虑 local_transform_mix）
    pub fn mixed_translation(&self, local_user_translation: Vec3) -> Vec3 {
        if let Some(coef) = self.local_transform_mix {
            local_user_translation.lerp(self.translation, coef)
        } else {
            self.translation
        }
    }

    /// 混合旋转（考虑 local_transform_mix）
    pub fn mixed_orientation(&self, local_user_orientation: Quat) -> Quat {
        if let Some(coef) = self.local_transform_mix {
            local_user_orientation.slerp(self.orientation, coef)
        } else {
            self.orientation
        }
    }
}

/// 动画轨道 trait
pub trait MotionTrack {
    type Frame;

    /// 查找精确帧
    fn find(&self, frame_index: u32) -> Option<Self::Frame>;

    /// 查找最近的前后帧索引
    fn search_closest(&self, frame_index: u32) -> (Option<u32>, Option<u32>);

    /// 求值指定帧
    fn seek(&self, frame_index: u32, bezier_factory: &dyn BezierCurveFactory) -> Self::Frame;

    /// 精确求值（支持帧间插值）
    fn seek_precisely(
        &self,
        frame_index: u32,
        amount: f32,
        bezier_factory: &dyn BezierCurveFactory,
    ) -> Self::Frame;

    /// 获取轨道长度
    fn len(&self) -> usize;

    /// 是否为空
    fn is_empty(&self) -> bool {
        self.len() == 0
    }

    /// 获取最大帧索引
    fn max_frame_index(&self) -> u32;
}

/// 骨骼动画轨道
#[derive(Debug, Clone)]
pub struct BoneMotionTrack {
    /// 关键帧映射（帧索引 -> 关键帧）
    pub keyframes: BTreeMap<u32, BoneKeyframe>,
}

impl BoneMotionTrack {
    pub fn new() -> Self {
        Self {
            keyframes: BTreeMap::new(),
        }
    }

    /// 插入关键帧
    pub fn insert_keyframe(&mut self, keyframe: BoneKeyframe) -> Option<BoneKeyframe> {
        self.keyframes.insert(keyframe.frame_index, keyframe)
    }

    /// 移除关键帧
    pub fn remove_keyframe(&mut self, frame_index: u32) -> Option<BoneKeyframe> {
        self.keyframes.remove(&frame_index)
    }

    /// 单次查表精确命中则返回 `Some`，避免无意义的第二次区间扫描。
    fn eval_exact(kf: &BoneKeyframe) -> BoneFrameTransform {
        BoneFrameTransform {
            translation: kf.translation,
            orientation: kf.orientation,
            interpolation: BoneKeyframeInterpolation::build(
                &kf.interpolation_x,
                &kf.interpolation_y,
                &kf.interpolation_z,
                &kf.interpolation_r,
            ),
            local_transform_mix: None,
            enable_physics: kf.is_physics_simulation_enabled,
            disable_physics: false,
        }
    }

    /// 给定已经定位的 `(prev, next)` 关键帧区间，求值区间内任意帧（零额外 BTreeMap 查找）。
    fn eval_from_bracket(
        frame_index: u32,
        prev_kf: Option<&BoneKeyframe>,
        next_kf: Option<&BoneKeyframe>,
        bezier_factory: &dyn BezierCurveFactory,
    ) -> BoneFrameTransform {
        if let Some(prev) = prev_kf {
            if prev.frame_index == frame_index {
                return Self::eval_exact(prev);
            }
        }
        if let Some(next) = next_kf {
            if next.frame_index == frame_index {
                return Self::eval_exact(next);
            }
        }

        match (prev_kf, next_kf) {
            (Some(prev), Some(next)) => {
                let interval = next.frame_index - prev.frame_index;
                let coef = coefficient(prev.frame_index, next.frame_index, frame_index);

                let prev_enabled = prev.is_physics_simulation_enabled;
                let next_enabled = next.is_physics_simulation_enabled;

                if prev_enabled && !next_enabled {
                    BoneFrameTransform {
                        translation: next.translation,
                        orientation: next.orientation,
                        interpolation: BoneKeyframeInterpolation::build(
                            &next.interpolation_x,
                            &next.interpolation_y,
                            &next.interpolation_z,
                            &next.interpolation_r,
                        ),
                        local_transform_mix: Some(coef),
                        enable_physics: false,
                        disable_physics: true,
                    }
                } else {
                    let translation_interpolation = [
                        KeyframeInterpolationPoint::new(&next.interpolation_x),
                        KeyframeInterpolationPoint::new(&next.interpolation_y),
                        KeyframeInterpolationPoint::new(&next.interpolation_z),
                    ];

                    let amounts = Vec3::new(
                        translation_interpolation[0].curve_value(interval, coef, bezier_factory),
                        translation_interpolation[1].curve_value(interval, coef, bezier_factory),
                        translation_interpolation[2].curve_value(interval, coef, bezier_factory),
                    );

                    let translation =
                        lerp_element_wise(prev.translation, next.translation, amounts);

                    let orientation_interpolation =
                        KeyframeInterpolationPoint::new(&next.interpolation_r);
                    let amount =
                        orientation_interpolation.curve_value(interval, coef, bezier_factory);
                    let orientation = prev.orientation.slerp(next.orientation, amount);

                    BoneFrameTransform {
                        translation,
                        orientation,
                        interpolation: BoneKeyframeInterpolation::build(
                            &next.interpolation_x,
                            &next.interpolation_y,
                            &next.interpolation_z,
                            &next.interpolation_r,
                        ),
                        local_transform_mix: None,
                        enable_physics: prev_enabled && next_enabled,
                        disable_physics: false,
                    }
                }
            }
            (Some(prev), None) => Self::eval_exact(prev),
            (None, Some(next)) => Self::eval_exact(next),
            (None, None) => BoneFrameTransform::default(),
        }
    }

    /// 查找最近的前后关键帧（O(log K)）
    fn search_closest_keyframes(
        &self,
        frame_index: u32,
    ) -> (Option<&BoneKeyframe>, Option<&BoneKeyframe>) {
        let prev = self
            .keyframes
            .range(..=frame_index)
            .next_back()
            .map(|(_, kf)| kf);
        let next = self
            .keyframes
            .range((Bound::Excluded(frame_index), Bound::Unbounded))
            .next()
            .map(|(_, kf)| kf);
        (prev, next)
    }
}

impl Default for BoneMotionTrack {
    fn default() -> Self {
        Self::new()
    }
}

impl MotionTrack for BoneMotionTrack {
    type Frame = BoneFrameTransform;

    fn find(&self, frame_index: u32) -> Option<Self::Frame> {
        self.keyframes
            .get(&frame_index)
            .map(|kf| BoneFrameTransform {
                translation: kf.translation,
                orientation: kf.orientation,
                interpolation: BoneKeyframeInterpolation::build(
                    &kf.interpolation_x,
                    &kf.interpolation_y,
                    &kf.interpolation_z,
                    &kf.interpolation_r,
                ),
                local_transform_mix: None,
                enable_physics: kf.is_physics_simulation_enabled,
                disable_physics: false,
            })
    }

    fn search_closest(&self, frame_index: u32) -> (Option<u32>, Option<u32>) {
        let prev = self
            .keyframes
            .range(..=frame_index)
            .next_back()
            .map(|(&idx, _)| idx);
        let next = self
            .keyframes
            .range((Bound::Excluded(frame_index), Bound::Unbounded))
            .next()
            .map(|(&idx, _)| idx);
        (prev, next)
    }

    fn seek(&self, frame_index: u32, bezier_factory: &dyn BezierCurveFactory) -> Self::Frame {
        let prev_kf = self
            .keyframes
            .range(..=frame_index)
            .next_back()
            .map(|(_, kf)| kf);
        if let Some(prev) = prev_kf {
            if prev.frame_index == frame_index {
                return Self::eval_exact(prev);
            }
        }
        let next_kf = self
            .keyframes
            .range((Bound::Excluded(frame_index), Bound::Unbounded))
            .next()
            .map(|(_, kf)| kf);
        Self::eval_from_bracket(frame_index, prev_kf, next_kf, bezier_factory)
    }

    fn seek_precisely(
        &self,
        frame_index: u32,
        amount: f32,
        bezier_factory: &dyn BezierCurveFactory,
    ) -> Self::Frame {
        if !(amount > 0.0) {
            return self.seek(frame_index, bezier_factory);
        }

        // 单次查找 (prev, next) 区间即可同时求值 frame_index 与 frame_index + 1：
        // 数学上 frame_index + 1 必然落在同一个 (prev, next] 区间内，最坏仅 2 次 BTreeMap 查找。
        let (prev_kf, next_kf) = self.search_closest_keyframes(frame_index);
        let f0 = Self::eval_from_bracket(frame_index, prev_kf, next_kf, bezier_factory);

        let next_frame = frame_index.saturating_add(1);
        if next_frame == frame_index || prev_kf.is_none() || next_kf.is_none() {
            return f0;
        }

        let f1 = Self::eval_from_bracket(next_frame, prev_kf, next_kf, bezier_factory);

        let local_transform_mix = match (f0.local_transform_mix, f1.local_transform_mix) {
            (Some(a0), Some(a1)) => Some(lerp_f32(a0, a1, amount)),
            (None, Some(a1)) => Some(amount * a1),
            (Some(a0), None) => Some((1.0 - amount) * a0),
            _ => None,
        };

        BoneFrameTransform {
            translation: f0.translation.lerp(f1.translation, amount),
            orientation: f0.orientation.slerp(f1.orientation, amount),
            interpolation: f0.interpolation.lerp(f1.interpolation, amount),
            local_transform_mix,
            enable_physics: f0.enable_physics && f1.enable_physics,
            disable_physics: f0.disable_physics || f1.disable_physics,
        }
    }

    fn len(&self) -> usize {
        self.keyframes.len()
    }

    fn max_frame_index(&self) -> u32 {
        self.keyframes.keys().last().copied().unwrap_or(0)
    }
}

/// Morph 动画轨道
#[derive(Debug, Clone)]
pub struct MorphMotionTrack {
    /// 关键帧映射（帧索引 -> 关键帧）
    pub keyframes: BTreeMap<u32, MorphKeyframe>,
}

impl MorphMotionTrack {
    pub fn new() -> Self {
        Self {
            keyframes: BTreeMap::new(),
        }
    }

    /// 插入关键帧
    pub fn insert_keyframe(&mut self, keyframe: MorphKeyframe) -> Option<MorphKeyframe> {
        self.keyframes.insert(keyframe.frame_index, keyframe)
    }

    /// 移除关键帧
    pub fn remove_keyframe(&mut self, frame_index: u32) -> Option<MorphKeyframe> {
        self.keyframes.remove(&frame_index)
    }

    #[inline]
    fn eval_from_bracket(
        frame_index: u32,
        prev_kf: Option<&MorphKeyframe>,
        next_kf: Option<&MorphKeyframe>,
    ) -> f32 {
        if let Some(prev) = prev_kf {
            if prev.frame_index == frame_index {
                return prev.weight;
            }
        }
        if let Some(next) = next_kf {
            if next.frame_index == frame_index {
                return next.weight;
            }
        }
        match (prev_kf, next_kf) {
            (Some(prev), Some(next)) => {
                let coef = coefficient(prev.frame_index, next.frame_index, frame_index);
                lerp_f32(prev.weight, next.weight, coef)
            }
            (Some(prev), None) => prev.weight,
            (None, Some(next)) => next.weight,
            (None, None) => 0.0,
        }
    }

    /// 查找最近的前后关键帧（O(log K)）
    fn search_closest_keyframes(
        &self,
        frame_index: u32,
    ) -> (Option<&MorphKeyframe>, Option<&MorphKeyframe>) {
        let prev = self
            .keyframes
            .range(..=frame_index)
            .next_back()
            .map(|(_, kf)| kf);
        let next = self
            .keyframes
            .range((Bound::Excluded(frame_index), Bound::Unbounded))
            .next()
            .map(|(_, kf)| kf);
        (prev, next)
    }
}

impl Default for MorphMotionTrack {
    fn default() -> Self {
        Self::new()
    }
}

impl MotionTrack for MorphMotionTrack {
    type Frame = f32;

    fn find(&self, frame_index: u32) -> Option<Self::Frame> {
        self.keyframes.get(&frame_index).map(|kf| kf.weight)
    }

    fn search_closest(&self, frame_index: u32) -> (Option<u32>, Option<u32>) {
        let prev = self
            .keyframes
            .range(..=frame_index)
            .next_back()
            .map(|(&idx, _)| idx);
        let next = self
            .keyframes
            .range((Bound::Excluded(frame_index), Bound::Unbounded))
            .next()
            .map(|(&idx, _)| idx);
        (prev, next)
    }

    fn seek(&self, frame_index: u32, _bezier_factory: &dyn BezierCurveFactory) -> Self::Frame {
        let prev_kf = self
            .keyframes
            .range(..=frame_index)
            .next_back()
            .map(|(_, kf)| kf);
        if let Some(prev) = prev_kf {
            if prev.frame_index == frame_index {
                return prev.weight;
            }
        }
        let next_kf = self
            .keyframes
            .range((Bound::Excluded(frame_index), Bound::Unbounded))
            .next()
            .map(|(_, kf)| kf);
        Self::eval_from_bracket(frame_index, prev_kf, next_kf)
    }

    fn seek_precisely(
        &self,
        frame_index: u32,
        amount: f32,
        bezier_factory: &dyn BezierCurveFactory,
    ) -> Self::Frame {
        if !(amount > 0.0) {
            return self.seek(frame_index, bezier_factory);
        }

        let (prev_kf, next_kf) = self.search_closest_keyframes(frame_index);
        let w0 = Self::eval_from_bracket(frame_index, prev_kf, next_kf);

        let next_frame = frame_index.saturating_add(1);
        if next_frame == frame_index || prev_kf.is_none() || next_kf.is_none() {
            return w0;
        }

        let w1 = Self::eval_from_bracket(next_frame, prev_kf, next_kf);
        lerp_f32(w0, w1, amount)
    }

    fn len(&self) -> usize {
        self.keyframes.len()
    }

    fn max_frame_index(&self) -> u32 {
        self.keyframes.keys().last().copied().unwrap_or(0)
    }
}

/// IK 动画轨道
#[derive(Debug, Clone)]
pub struct IkMotionTrack {
    /// 关键帧映射（帧索引 -> 关键帧）
    pub keyframes: BTreeMap<u32, IkKeyframe>,
}

impl IkMotionTrack {
    pub fn new() -> Self {
        Self {
            keyframes: BTreeMap::new(),
        }
    }

    /// 插入关键帧
    pub fn insert_keyframe(&mut self, keyframe: IkKeyframe) -> Option<IkKeyframe> {
        self.keyframes.insert(keyframe.frame_index, keyframe)
    }

    /// 查找指定帧的 IK 启用状态（O(log K)）
    pub fn is_enabled_at(&self, frame_index: u32) -> bool {
        self.keyframes
            .range(..=frame_index)
            .next_back()
            .map(|(_, kf)| kf.enabled)
            .unwrap_or(true)
    }

    /// 获取最大帧索引
    pub fn max_frame_index(&self) -> u32 {
        self.keyframes.keys().last().copied().unwrap_or(0)
    }
}

impl Default for IkMotionTrack {
    fn default() -> Self {
        Self::new()
    }
}

/// 相机帧变换结果
#[derive(Debug, Clone, Copy)]
pub struct CameraFrameTransform {
    /// 相机位置（基于 look_at + distance + angle 计算）
    pub position: Vec3,
    /// 相机旋转（欧拉角，弧度：pitch, yaw, roll）
    pub rotation: Vec3,
    /// 视场角
    pub fov: f32,
    /// 是否透视
    pub is_perspective: bool,
}

impl Default for CameraFrameTransform {
    fn default() -> Self {
        Self {
            position: Vec3::ZERO,
            rotation: Vec3::ZERO,
            fov: 30.0,
            is_perspective: true,
        }
    }
}

/// 相机原始插值参数（compute_camera_transform 前的中间表示）
/// 用于在原始参数层面做帧间插值，避免对 atan2/asin 结果插值导致的不连续跳变
#[derive(Debug, Clone, Copy)]
struct CameraRawFrame {
    look_at: Vec3,
    angle: Vec3,
    distance: f32,
    fov: f32,
    is_perspective: bool,
}

impl Default for CameraRawFrame {
    fn default() -> Self {
        Self {
            look_at: Vec3::ZERO,
            angle: Vec3::ZERO,
            distance: 0.0,
            fov: 30.0,
            is_perspective: true,
        }
    }
}

use super::keyframe::CameraKeyframe;

/// 相机动画轨道（单一轨道，不按名称分）
#[derive(Debug, Clone)]
pub struct CameraMotionTrack {
    /// 关键帧映射（帧索引 -> 关键帧）
    pub keyframes: BTreeMap<u32, CameraKeyframe>,
}

impl CameraMotionTrack {
    pub fn new() -> Self {
        Self {
            keyframes: BTreeMap::new(),
        }
    }

    /// 插入关键帧
    pub fn insert_keyframe(&mut self, keyframe: CameraKeyframe) -> Option<CameraKeyframe> {
        self.keyframes.insert(keyframe.frame_index, keyframe)
    }

    /// 是否为空
    pub fn is_empty(&self) -> bool {
        self.keyframes.is_empty()
    }

    /// 关键帧数量
    pub fn len(&self) -> usize {
        self.keyframes.len()
    }

    /// 获取最大帧索引
    pub fn max_frame_index(&self) -> u32 {
        self.keyframes.keys().last().copied().unwrap_or(0)
    }

    /// 查找最近的前后关键帧（O(log K)）
    fn search_closest_keyframes(
        &self,
        frame_index: u32,
    ) -> (Option<&CameraKeyframe>, Option<&CameraKeyframe>) {
        let prev = self
            .keyframes
            .range(..=frame_index)
            .next_back()
            .map(|(_, kf)| kf);
        let next = self
            .keyframes
            .range((Bound::Excluded(frame_index), Bound::Unbounded))
            .next()
            .map(|(_, kf)| kf);
        (prev, next)
    }

    /// 从 CameraKeyframe 计算相机世界位置与完整欧拉角（pitch/yaw/roll）
    /// 方向向量法提取 pitch/yaw 保证朝向 look_at，旋转矩阵法提取 roll 保留倾斜
    fn compute_camera_transform(
        look_at: Vec3,
        angle: Vec3,
        distance: f32,
        fov: f32,
        is_perspective: bool,
    ) -> CameraFrameTransform {
        // 四元数旋转顺序: z * x * y (mdanceio camera.rs:115-118)
        let qx = Quat::from_rotation_x(angle.x);
        let qy = Quat::from_rotation_y(angle.y);
        let qz = Quat::from_rotation_z(angle.z);
        let view_orientation = (qz * qx * qy).normalize();

        // 视图矩阵 = rotation * translation(-look_at)
        let rot_mat = Mat4::from_quat(view_orientation);
        let trans_mat = Mat4::from_translation(-look_at);
        let mut view_matrix = rot_mat * trans_mat;

        // mdanceio DISTANCE_FACTOR = -1.0
        view_matrix.w_axis.z += -distance;

        // 从视图矩阵求逆提取相机世界位置
        let inv = if view_matrix.is_finite() && view_matrix.determinant().abs() > 1e-8 {
            view_matrix.inverse()
        } else {
            Mat4::IDENTITY
        };
        let position_mmd = Vec3::new(inv.w_axis.x, inv.w_axis.y, inv.w_axis.z);

        // MMD → MC 坐标转换（Z 取反）
        let position_mc = Vec3::new(position_mmd.x, position_mmd.y, -position_mmd.z);
        let look_at_mc = Vec3::new(look_at.x, look_at.y, -look_at.z);

        // 方向向量法提取 pitch/yaw（保证相机朝向 look_at）
        let dir = (look_at_mc - position_mc).normalize_or_zero();
        let mc_pitch = (-dir.y).clamp(-1.0, 1.0).asin();
        let mc_yaw = (-dir.x).atan2(dir.z);

        // 从旋转矩阵提取 roll：比较实际 up 与无 roll 时的 up
        let cam_world = view_orientation.inverse();
        let r = Mat3::from_quat(cam_world);
        // 实际 up 向量（旋转矩阵的 Y 列），Z 取反转 MC 坐标
        let actual_up = Vec3::new(r.y_axis.x, r.y_axis.y, -r.y_axis.z);
        // 无 roll 时的 up：从 forward 和 world_up 推导
        let world_up = Vec3::Y;
        let right = dir.cross(world_up).normalize_or_zero();
        let no_roll_up = if right.length_squared() > 1e-6 {
            let up_dir = right.cross(dir);
            if up_dir.length_squared() > 1e-8 {
                up_dir.normalize()
            } else {
                Vec3::Y
            }
        } else {
            // forward 接近垂直时退化，roll 无意义
            Vec3::Y
        };
        // roll = actual_up 相对 no_roll_up 绕 forward 轴的旋转角
        let mc_roll = no_roll_up
            .cross(actual_up)
            .dot(dir)
            .atan2(no_roll_up.dot(actual_up));

        CameraFrameTransform {
            position: position_mc,
            rotation: Vec3::new(mc_pitch, mc_yaw, mc_roll),
            fov,
            is_perspective,
        }
    }

    fn eval_raw_from_bracket(
        frame_index: u32,
        prev_kf: Option<&CameraKeyframe>,
        next_kf: Option<&CameraKeyframe>,
        bezier_factory: &dyn BezierCurveFactory,
    ) -> CameraRawFrame {
        if let Some(prev) = prev_kf {
            if prev.frame_index == frame_index {
                return CameraRawFrame {
                    look_at: prev.look_at,
                    angle: prev.angle,
                    distance: prev.distance,
                    fov: prev.fov,
                    is_perspective: prev.is_perspective,
                };
            }
        }
        if let Some(next) = next_kf {
            if next.frame_index == frame_index {
                return CameraRawFrame {
                    look_at: next.look_at,
                    angle: next.angle,
                    distance: next.distance,
                    fov: next.fov,
                    is_perspective: next.is_perspective,
                };
            }
        }

        match (prev_kf, next_kf) {
            (Some(prev), Some(next)) => {
                let interval = next.frame_index - prev.frame_index;
                let coef = coefficient(prev.frame_index, next.frame_index, frame_index);
                Self::interpolate_keyframes_raw(prev, next, interval, coef, bezier_factory)
            }
            (Some(kf), None) | (None, Some(kf)) => CameraRawFrame {
                look_at: kf.look_at,
                angle: kf.angle,
                distance: kf.distance,
                fov: kf.fov,
                is_perspective: kf.is_perspective,
            },
            (None, None) => CameraRawFrame::default(),
        }
    }

    /// 求值指定帧的原始参数（整数帧，不经过 compute_camera_transform）
    fn seek_raw(
        &self,
        frame_index: u32,
        bezier_factory: &dyn BezierCurveFactory,
    ) -> CameraRawFrame {
        if self.keyframes.is_empty() {
            return CameraRawFrame::default();
        }

        let prev_kf = self
            .keyframes
            .range(..=frame_index)
            .next_back()
            .map(|(_, kf)| kf);
        if let Some(prev) = prev_kf {
            if prev.frame_index == frame_index {
                return CameraRawFrame {
                    look_at: prev.look_at,
                    angle: prev.angle,
                    distance: prev.distance,
                    fov: prev.fov,
                    is_perspective: prev.is_perspective,
                };
            }
        }
        let next_kf = self
            .keyframes
            .range((Bound::Excluded(frame_index), Bound::Unbounded))
            .next()
            .map(|(_, kf)| kf);
        Self::eval_raw_from_bracket(frame_index, prev_kf, next_kf, bezier_factory)
    }

    /// 求值指定帧（整数帧）
    pub fn seek(
        &self,
        frame_index: u32,
        bezier_factory: &dyn BezierCurveFactory,
    ) -> CameraFrameTransform {
        let raw = self.seek_raw(frame_index, bezier_factory);
        Self::compute_camera_transform(
            raw.look_at,
            raw.angle,
            raw.distance,
            raw.fov,
            raw.is_perspective,
        )
    }

    /// 精确求值（支持帧间插值）
    /// 在原始参数（look_at, angle, distance, fov）层面做帧间线性插值，
    /// 最后只调用一次 compute_camera_transform，避免对 atan2/asin 结果插值导致的不连续跳变。
    pub fn seek_precisely(
        &self,
        frame_index: u32,
        amount: f32,
        bezier_factory: &dyn BezierCurveFactory,
    ) -> CameraFrameTransform {
        if self.keyframes.is_empty() {
            return CameraFrameTransform::default();
        }
        if !(amount > 0.0) {
            return self.seek(frame_index, bezier_factory);
        }

        let (prev_kf, next_kf) = self.search_closest_keyframes(frame_index);
        let f0 = Self::eval_raw_from_bracket(frame_index, prev_kf, next_kf, bezier_factory);

        let next_frame = frame_index.saturating_add(1);
        if next_frame == frame_index || prev_kf.is_none() || next_kf.is_none() {
            return Self::compute_camera_transform(
                f0.look_at,
                f0.angle,
                f0.distance,
                f0.fov,
                f0.is_perspective,
            );
        }

        let f1 = Self::eval_raw_from_bracket(next_frame, prev_kf, next_kf, bezier_factory);

        let raw = CameraRawFrame {
            look_at: f0.look_at.lerp(f1.look_at, amount),
            angle: Vec3::new(
                lerp_f32(f0.angle.x, f1.angle.x, amount),
                lerp_f32(f0.angle.y, f1.angle.y, amount),
                lerp_f32(f0.angle.z, f1.angle.z, amount),
            ),
            distance: lerp_f32(f0.distance, f1.distance, amount),
            fov: lerp_f32(f0.fov, f1.fov, amount),
            is_perspective: f0.is_perspective,
        };
        Self::compute_camera_transform(
            raw.look_at,
            raw.angle,
            raw.distance,
            raw.fov,
            raw.is_perspective,
        )
    }

    /// 在两个关键帧之间插值原始参数（使用贝塞尔曲线）
    fn interpolate_keyframes_raw(
        prev: &CameraKeyframe,
        next: &CameraKeyframe,
        interval: u32,
        coef: f32,
        bezier_factory: &dyn BezierCurveFactory,
    ) -> CameraRawFrame {
        let interp = &next.interpolation;

        // look_at XYZ 各自贝塞尔插值
        let ip_x = KeyframeInterpolationPoint::new(&interp.lookat_x);
        let ip_y = KeyframeInterpolationPoint::new(&interp.lookat_y);
        let ip_z = KeyframeInterpolationPoint::new(&interp.lookat_z);
        let ip_angle = KeyframeInterpolationPoint::new(&interp.angle);
        let ip_distance = KeyframeInterpolationPoint::new(&interp.distance);
        let ip_fov = KeyframeInterpolationPoint::new(&interp.fov);

        let ax = ip_x.curve_value(interval, coef, bezier_factory);
        let ay = ip_y.curve_value(interval, coef, bezier_factory);
        let az = ip_z.curve_value(interval, coef, bezier_factory);
        let a_angle = ip_angle.curve_value(interval, coef, bezier_factory);
        let a_distance = ip_distance.curve_value(interval, coef, bezier_factory);
        let a_fov = ip_fov.curve_value(interval, coef, bezier_factory);

        let look_at = Vec3::new(
            lerp_f32(prev.look_at.x, next.look_at.x, ax),
            lerp_f32(prev.look_at.y, next.look_at.y, ay),
            lerp_f32(prev.look_at.z, next.look_at.z, az),
        );

        let angle = Vec3::new(
            lerp_f32(prev.angle.x, next.angle.x, a_angle),
            lerp_f32(prev.angle.y, next.angle.y, a_angle),
            lerp_f32(prev.angle.z, next.angle.z, a_angle),
        );

        let distance = lerp_f32(prev.distance, next.distance, a_distance);
        let fov = lerp_f32(prev.fov, next.fov, a_fov);

        CameraRawFrame {
            look_at,
            angle,
            distance,
            fov,
            is_perspective: prev.is_perspective,
        }
    }
}

impl Default for CameraMotionTrack {
    fn default() -> Self {
        Self::new()
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::animation::bezier_curve::BezierCurveCache;
    use crate::animation::keyframe::CameraInterpolation;

    fn make_bone_kf(
        frame_index: u32,
        translation: Vec3,
        orientation: Quat,
        interp: [u8; 4],
        physics: bool,
    ) -> BoneKeyframe {
        BoneKeyframe {
            frame_index,
            translation,
            orientation: orientation.normalize(),
            interpolation_x: interp,
            interpolation_y: [interp[0], interp[2], interp[1], interp[3]],
            interpolation_z: [20, 20, 107, 107],
            interpolation_r: interp,
            is_physics_simulation_enabled: physics,
        }
    }

    fn ref_bone_seek(
        track: &BoneMotionTrack,
        frame_index: u32,
        bezier: &dyn BezierCurveFactory,
    ) -> BoneFrameTransform {
        if let Some(frame) = track.find(frame_index) {
            return frame;
        }
        let prev = track.keyframes.range(..=frame_index).next_back().map(|(_, kf)| kf);
        let next = track
            .keyframes
            .range((Bound::Excluded(frame_index), Bound::Unbounded))
            .next()
            .map(|(_, kf)| kf);
        BoneMotionTrack::eval_from_bracket(frame_index, prev, next, bezier)
    }

    fn ref_bone_seek_precisely(
        track: &BoneMotionTrack,
        frame_index: u32,
        amount: f32,
        bezier: &dyn BezierCurveFactory,
    ) -> BoneFrameTransform {
        let f0 = ref_bone_seek(track, frame_index, bezier);
        if amount > 0.0 {
            let f1 = ref_bone_seek(track, frame_index.saturating_add(1), bezier);
            let local_transform_mix = match (f0.local_transform_mix, f1.local_transform_mix) {
                (Some(a0), Some(a1)) => Some(lerp_f32(a0, a1, amount)),
                (None, Some(a1)) => Some(amount * a1),
                (Some(a0), None) => Some((1.0 - amount) * a0),
                _ => None,
            };
            BoneFrameTransform {
                translation: f0.translation.lerp(f1.translation, amount),
                orientation: f0.orientation.slerp(f1.orientation, amount),
                interpolation: f0.interpolation.lerp(f1.interpolation, amount),
                local_transform_mix,
                enable_physics: f0.enable_physics && f1.enable_physics,
                disable_physics: f0.disable_physics || f1.disable_physics,
            }
        } else {
            f0
        }
    }

    #[test]
    fn bone_track_seek_precisely_matches_reference_forward_reverse_and_boundaries() {
        let bezier = BezierCurveCache::new();
        let mut track = BoneMotionTrack::new();
        // 空轨道
        let empty = track.seek_precisely(5, 0.5, &bezier);
        assert_eq!(empty.translation, Vec3::ZERO);
        assert_eq!(empty.orientation, Quat::IDENTITY);

        track.insert_keyframe(make_bone_kf(
            10,
            Vec3::new(0.0, 1.0, 2.0),
            Quat::from_rotation_y(0.1),
            [20, 20, 107, 107],
            true,
        ));
        track.insert_keyframe(make_bone_kf(
            20,
            Vec3::new(10.0, -3.0, 4.0),
            Quat::from_rotation_y(1.2),
            [64, 10, 80, 120],
            true,
        ));
        // 包含 physics true -> false 过渡区间
        track.insert_keyframe(make_bone_kf(
            30,
            Vec3::new(-5.0, 2.0, 8.0),
            Quat::from_rotation_x(0.8),
            [30, 90, 60, 110],
            false,
        ));
        track.insert_keyframe(make_bone_kf(
            45,
            Vec3::new(1.0, 0.0, -4.0),
            Quat::from_rotation_z(-0.5),
            [20, 20, 107, 107],
            false,
        ));

        let mut frames = vec![0_u32, 5, 9, 10, 11, 14, 19, 20, 21, 25, 29, 30, 31, 44, 45, 46, 100, u32::MAX];
        // 同时测试倒序与乱序 seek
        frames.extend(frames.clone().into_iter().rev());
        let amounts = [0.0_f32, -0.0, 0.1, 0.33, 0.5, 0.75, 0.99];

        for frame in frames {
            for &amount in &amounts {
                let actual = track.seek_precisely(frame, amount, &bezier);
                let expected = ref_bone_seek_precisely(&track, frame, amount, &bezier);
                assert!(
                    (actual.translation - expected.translation).length() < 1e-5,
                    "translation mismatch at frame={frame} amount={amount}: {:?} vs {:?}",
                    actual.translation,
                    expected.translation
                );
                assert!(
                    actual.orientation.dot(expected.orientation).abs() > 1.0 - 1e-5,
                    "orientation mismatch at frame={frame} amount={amount}: {:?} vs {:?}",
                    actual.orientation,
                    expected.orientation
                );
                assert_eq!(actual.enable_physics, expected.enable_physics, "frame={frame} amount={amount}");
                assert_eq!(actual.disable_physics, expected.disable_physics, "frame={frame} amount={amount}");
                match (actual.local_transform_mix, expected.local_transform_mix) {
                    (Some(a), Some(b)) => assert!((a - b).abs() < 1e-6, "frame={frame} amount={amount}"),
                    (None, None) => {}
                    other => panic!("mix mismatch at frame={frame} amount={amount}: {other:?}"),
                }
            }
        }
    }

    #[test]
    fn morph_and_camera_tracks_seek_precisely_match_boundaries_and_reverse_order() {
        let bezier = BezierCurveCache::new();
        let mut morph = MorphMotionTrack::new();
        assert_eq!(morph.seek_precisely(0, 0.5, &bezier), 0.0);
        morph.insert_keyframe(MorphKeyframe { frame_index: 5, weight: 0.2 });
        morph.insert_keyframe(MorphKeyframe { frame_index: 15, weight: 1.0 });
        morph.insert_keyframe(MorphKeyframe { frame_index: 25, weight: 0.0 });

        for frame in [0_u32, 4, 5, 6, 10, 14, 15, 20, 24, 25, 30, u32::MAX]
            .into_iter()
            .chain([30_u32, 25, 20, 15, 10, 5, 0])
        {
            for amount in [0.0_f32, 0.25, 0.5, 0.9] {
                let w0 = morph.seek(frame, &bezier);
                let w1 = morph.seek(frame.saturating_add(1), &bezier);
                let expected = if amount > 0.0 { lerp_f32(w0, w1, amount) } else { w0 };
                let actual = morph.seek_precisely(frame, amount, &bezier);
                assert!(
                    (actual - expected).abs() < 1e-6,
                    "morph mismatch at frame={frame} amount={amount}: {actual} vs {expected}"
                );
            }
        }

        let mut cam = CameraMotionTrack::new();
        let default_cam = cam.seek_precisely(10, 0.5, &bezier);
        assert_eq!(default_cam.fov, 30.0);

        let interp = CameraInterpolation {
            lookat_x: [20, 20, 107, 107],
            lookat_y: [40, 10, 90, 120],
            lookat_z: [20, 20, 107, 107],
            angle: [30, 80, 90, 110],
            distance: [20, 20, 107, 107],
            fov: [50, 20, 80, 100],
        };
        cam.insert_keyframe(CameraKeyframe {
            frame_index: 10,
            look_at: Vec3::new(0.0, 5.0, 0.0),
            angle: Vec3::new(0.1, 0.2, 0.0),
            distance: 20.0,
            fov: 30.0,
            is_perspective: true,
            interpolation: interp.clone(),
        });
        cam.insert_keyframe(CameraKeyframe {
            frame_index: 20,
            look_at: Vec3::new(4.0, 8.0, -2.0),
            angle: Vec3::new(0.3, 0.8, 0.1),
            distance: 35.0,
            fov: 45.0,
            is_perspective: true,
            interpolation: interp,
        });

        for frame in [0_u32, 9, 10, 11, 15, 19, 20, 25, u32::MAX]
            .into_iter()
            .chain([25_u32, 20, 15, 10, 0])
        {
            for amount in [0.0_f32, 0.3, 0.7] {
                let actual = cam.seek_precisely(frame, amount, &bezier);
                let f0 = cam.seek_raw(frame, &bezier);
                let expected = if amount > 0.0 {
                    let f1 = cam.seek_raw(frame.saturating_add(1), &bezier);
                    CameraMotionTrack::compute_camera_transform(
                        f0.look_at.lerp(f1.look_at, amount),
                        Vec3::new(
                            lerp_f32(f0.angle.x, f1.angle.x, amount),
                            lerp_f32(f0.angle.y, f1.angle.y, amount),
                            lerp_f32(f0.angle.z, f1.angle.z, amount),
                        ),
                        lerp_f32(f0.distance, f1.distance, amount),
                        lerp_f32(f0.fov, f1.fov, amount),
                        f0.is_perspective,
                    )
                } else {
                    CameraMotionTrack::compute_camera_transform(
                        f0.look_at,
                        f0.angle,
                        f0.distance,
                        f0.fov,
                        f0.is_perspective,
                    )
                };
                assert!((actual.position - expected.position).length() < 1e-4, "cam pos frame={frame} amount={amount}");
                assert!((actual.rotation - expected.rotation).length() < 1e-4, "cam rot frame={frame} amount={amount}");
                assert!((actual.fov - expected.fov).abs() < 1e-5, "cam fov frame={frame} amount={amount}");
            }
        }
    }
}
