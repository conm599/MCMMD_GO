//! VR 追踪数据包解析、开关状态、手部检测/遮罩与调试快照。

use crate::vr::{VrDebugState, VrTrackingFrame};
use crate::vrm_runtime::{
    pmx_controller_hand_tracking_calibration, resolve_java_tracking_frame_for_model,
    resolve_tracking_frame_for_model, vivecraft_body_tracking_calibration,
    vrm_controller_hand_tracking_calibration, ArmIkCalibration, BodyTrackingCalibration,
    HandTrackingCalibration, TrackedPose, VrmTrackingInput,
};
use glam::{Quat, Vec3};

use super::super::VertexWeight;
use super::MmdModel;

#[derive(Clone, Copy, Debug, Default)]
pub struct ModelVrDebugSnapshot {
    pub head_local_model: Vec3,
    pub body_anchor_model: Vec3,
    pub left_palm_target_model: Vec3,
    pub right_palm_target_model: Vec3,
    pub left_auto_wrist_offset_model: Vec3,
    pub right_auto_wrist_offset_model: Vec3,
    pub left_wrist_solved_model: Vec3,
    pub right_wrist_solved_model: Vec3,
    pub left_wrist_error_cm: f32,
    pub right_wrist_error_cm: f32,
}

fn java_tracking_input_from_packet(packet: &[f32; 21]) -> VrmTrackingInput {
    VrmTrackingInput {
        head: java_tracked_pose_from_slice(&packet[0..7]),
        right_hand: java_tracked_pose_from_slice(&packet[7..14]),
        left_hand: java_tracked_pose_from_slice(&packet[14..21]),
    }
}

fn java_tracked_pose_from_slice(values: &[f32]) -> TrackedPose {
    let rotation = Quat::from_xyzw(values[3], values[4], values[5], values[6]);
    let valid = rotation.length_squared() > 1e-6;

    TrackedPose {
        position: Vec3::new(values[0], values[1], values[2]),
        orientation: if valid {
            rotation.normalize()
        } else {
            Quat::IDENTITY
        },
        valid,
    }
}

impl MmdModel {
    pub(super) fn apply_vr_hand_material_mask(&mut self) {
        if self.vr_hand_mode == 0 {
            return;
        }

        if !self.hand_detection_initialized {
            self.init_hand_detection();
        }

        let mut hand_mat_ids = std::collections::HashSet::new();
        for (i, &flag) in self.hand_submesh_flags.iter().enumerate() {
            if flag == self.vr_hand_mode && i < self.submeshes.len() {
                hand_mat_ids.insert(self.submeshes[i].material_id as usize);
            }
        }

        for (i, vis) in self.material_visible.iter_mut().enumerate() {
            *vis = *vis && hand_mat_ids.contains(&i);
        }
        // 同上：必须让 material_revision 自增，否则 Java 侧的 draw command 缓存不会刷新。
        let visible = self.material_visible.clone();
        self.replace_material_visibility(visible);
    }

    pub fn apply_vr_tracking_input(
        &mut self,
        tracking: Option<VrmTrackingInput>,
        hand_calibration: HandTrackingCalibration,
        arm_ik_calibration: ArmIkCalibration,
        body_calibration: BodyTrackingCalibration,
    ) {
        let Some(frame) = resolve_tracking_frame_for_model(
            self,
            tracking,
            hand_calibration,
            arm_ik_calibration,
            body_calibration,
        ) else {
            self.set_vr_enabled(false);
            self.set_vr_tracking_frame(None);
            return;
        };

        self.set_vr_enabled(true);
        self.set_vr_tracking_frame(Some(frame));
    }

    pub fn apply_java_vr_tracking_input_packet(&mut self, tracking_packet: &[f32]) {
        if tracking_packet.len() != 21 {
            return;
        }

        let mut packet = [0.0f32; 21];
        packet.copy_from_slice(tracking_packet);

        let current_strength = self.vr_ik_strength;
        let hand_calibration = if self.is_vrm {
            vrm_controller_hand_tracking_calibration()
        } else {
            pmx_controller_hand_tracking_calibration()
        };
        let tracking = java_tracking_input_from_packet(&packet);
        let Some(mut frame) = resolve_java_tracking_frame_for_model(
            self,
            Some(tracking),
            hand_calibration,
            ArmIkCalibration::default(),
            BodyTrackingCalibration::default(),
        ) else {
            self.set_vr_enabled(false);
            self.set_vr_tracking_frame(None);
            return;
        };

        let defaults = frame.body_calibration;
        let calibration = vivecraft_body_tracking_calibration();
        frame.body_calibration = BodyTrackingCalibration {
            head_rest_anchor_model: defaults.head_rest_anchor_model,
            shoulder_width_model: defaults.shoulder_width_model,
            shoulder_depth_model: defaults.shoulder_depth_model,
            body_yaw_follow_gain: calibration.body_yaw_follow_gain,
            horizontal_translation_follow_gain: calibration.horizontal_translation_follow_gain,
            vertical_translation_follow_gain: calibration.vertical_translation_follow_gain,
            body_translation_clamp_model: calibration.body_translation_clamp_model,
            shoulder_follow_gain: calibration.shoulder_follow_gain,
        };

        self.set_vr_enabled(true);
        self.set_vr_tracking_frame(Some(frame));
        self.set_vr_ik_strength(current_strength);
    }


    // ======== VR 联动 ========

    pub fn set_vr_enabled(&mut self, enabled: bool) {
        self.vr_enabled = enabled;
    }

    pub fn is_vr_enabled(&self) -> bool {
        self.vr_enabled
    }

    #[cfg(test)]
    pub(crate) fn has_vr_tracking_frame(&self) -> bool {
        self.vr_tracking_frame.is_some()
    }

    pub(crate) fn set_vr_tracking_frame(&mut self, frame: Option<VrTrackingFrame>) {
        self.vr_tracking_frame = frame;
        if let Some(frame) = frame {
            self.vr_tracking_data = frame.to_tracking_packet();
        } else {
            self.vr_tracking_data = [0.0; 21];
        }
    }

    /// 设置 VR 追踪数据（长度必须为 21）
    pub fn set_vr_tracking_data(&mut self, data: &[f32]) {
        if data.len() == 21 {
            self.vr_tracking_data.copy_from_slice(data);
            let arm_ik_calibration = self
                .vr_tracking_frame
                .map(|frame| frame.arm_ik_calibration)
                .unwrap_or_default();
            let body_calibration = self
                .vr_tracking_frame
                .map(|frame| frame.body_calibration)
                .unwrap_or_default();
            self.vr_tracking_frame = Some(VrTrackingFrame::from_tracking_packet(
                &self.vr_tracking_data,
                arm_ik_calibration,
                body_calibration,
            ));
        }
    }

    pub fn set_vr_ik_strength(&mut self, strength: f32) {
        self.vr_ik_strength = strength.clamp(0.0, 1.0);
    }

    pub fn vr_tracking_data(&self) -> &[f32; 21] {
        &self.vr_tracking_data
    }

    pub fn vr_ik_strength(&self) -> f32 {
        self.vr_ik_strength
    }

    pub fn vr_debug_snapshot(&self) -> ModelVrDebugSnapshot {
        ModelVrDebugSnapshot {
            head_local_model: self.vr_debug_state.head_local_model,
            body_anchor_model: self.vr_debug_state.body_anchor_model,
            left_palm_target_model: self.vr_debug_state.left_palm_target_model,
            right_palm_target_model: self.vr_debug_state.right_palm_target_model,
            left_auto_wrist_offset_model: self.vr_debug_state.left_auto_wrist_offset_model,
            right_auto_wrist_offset_model: self.vr_debug_state.right_auto_wrist_offset_model,
            left_wrist_solved_model: self.vr_debug_state.left_wrist_solved_model,
            right_wrist_solved_model: self.vr_debug_state.right_wrist_solved_model,
            left_wrist_error_cm: self.vr_debug_state.left_wrist_error_cm,
            right_wrist_error_cm: self.vr_debug_state.right_wrist_error_cm,
        }
    }

    pub(crate) fn vr_debug_state(&self) -> VrDebugState {
        self.vr_debug_state
    }

    // ======== VR 手部模式 ========

    /// 初始化手部子网格检测（基于骨骼权重判断左/右手归属）
    fn init_hand_detection(&mut self) {
        if self.hand_detection_initialized {
            return;
        }
        self.hand_detection_initialized = true;

        // 收集左/右手骨骼索引
        let left_names = [
            "左腕",
            "左手首",
            "左親指０",
            "左親指１",
            "左親指２",
            "左人指１",
            "左人指２",
            "左人指３",
            "左中指１",
            "左中指２",
            "左中指３",
            "左薬指１",
            "左薬指２",
            "左薬指３",
            "左小指１",
            "左小指２",
            "左小指３",
        ];
        let right_names = [
            "右腕",
            "右手首",
            "右親指０",
            "右親指１",
            "右親指２",
            "右人指１",
            "右人指２",
            "右人指３",
            "右中指１",
            "右中指２",
            "右中指３",
            "右薬指１",
            "右薬指２",
            "右薬指３",
            "右小指１",
            "右小指２",
            "右小指３",
        ];

        let mut left_bones = std::collections::HashSet::new();
        let mut right_bones = std::collections::HashSet::new();

        for name in &left_names {
            if let Some(idx) = self.bone_manager.find_bone_by_name(name) {
                left_bones.insert(idx as i32);
            }
        }
        for name in &right_names {
            if let Some(idx) = self.bone_manager.find_bone_by_name(name) {
                right_bones.insert(idx as i32);
            }
        }

        log::info!(
            "VR 手部检测: 左手骨骼={}, 右手骨骼={}",
            left_bones.len(),
            right_bones.len()
        );

        if left_bones.is_empty() && right_bones.is_empty() {
            self.hand_submesh_flags = vec![0u8; self.submeshes.len()];
            log::warn!("未找到手部骨骼，手部模式不可用");
            return;
        }

        // 对每个子网格，统计顶点的骨骼权重归属
        self.hand_submesh_flags = Vec::with_capacity(self.submeshes.len());

        for submesh in self.submeshes.iter() {
            let begin = submesh.begin_index as usize;
            let count = submesh.index_count as usize;
            let mut left_weight_sum = 0.0f32;
            let mut right_weight_sum = 0.0f32;
            let mut total_weight_sum = 0.0f32;

            for idx_offset in 0..count {
                let index_pos = begin + idx_offset;
                if index_pos >= self.indices.len() {
                    break;
                }
                let vi = self.indices[index_pos] as usize;
                if vi >= self.weights.len() {
                    continue;
                }

                // 提取该顶点的骨骼索引和权重
                let pairs: Vec<(i32, f32)> = match &self.weights[vi] {
                    VertexWeight::Bdef1 { bone } => vec![(*bone, 1.0)],
                    VertexWeight::Bdef2 { bones, weight } => {
                        vec![(bones[0], *weight), (bones[1], 1.0 - *weight)]
                    }
                    VertexWeight::Bdef4 { bones, weights } => {
                        (0..4).map(|j| (bones[j], weights[j])).collect()
                    }
                    VertexWeight::Sdef { bones, weight, .. } => {
                        vec![(bones[0], *weight), (bones[1], 1.0 - *weight)]
                    }
                    VertexWeight::Qdef { bones, weights } => {
                        (0..4).map(|j| (bones[j], weights[j])).collect()
                    }
                };

                for (bone_id, w) in &pairs {
                    total_weight_sum += w;
                    if left_bones.contains(bone_id) {
                        left_weight_sum += w;
                    }
                    if right_bones.contains(bone_id) {
                        right_weight_sum += w;
                    }
                }
            }

            // 阈值：超过 60% 权重属于某只手则标记
            let flag = if total_weight_sum > 0.0 {
                let left_ratio = left_weight_sum / total_weight_sum;
                let right_ratio = right_weight_sum / total_weight_sum;
                if left_ratio > 0.6 {
                    1u8
                } else if right_ratio > 0.6 {
                    2u8
                } else {
                    0u8
                }
            } else {
                0u8
            };

            self.hand_submesh_flags.push(flag);

            if flag != 0 {
                let mat_name = self
                    .materials
                    .get(submesh.material_id as usize)
                    .map(|m| m.name.as_str())
                    .unwrap_or("?");
                let side = if flag == 1 { "左手" } else { "右手" };
                log::info!(
                    "  [{}] submesh={}, material={}",
                    side,
                    self.hand_submesh_flags.len() - 1,
                    mat_name
                );
            }
        }
    }

    /// 设置 VR 手部渲染模式
    /// mode: 0=全身（恢复）, 1=仅左手, 2=仅右手
    pub fn set_vr_hand_mode(&mut self, mode: u8) {
        if !self.hand_detection_initialized {
            self.init_hand_detection();
        }

        let old_mode = self.vr_hand_mode;
        self.vr_hand_mode = mode;

        if mode == old_mode {
            return;
        }

        self.refresh_effective_material_visibility();
    }
}
