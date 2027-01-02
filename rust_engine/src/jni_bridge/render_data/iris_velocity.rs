//! 负责为 Super Resolution `iris_velocity_ext`（`at_velocity` / `irisExt_velocity`）
//! 维护每模型逐顶点上一帧局部空间位置，并在 `vertex_stride >= 68` 时按需输出 `float3` 速度向量。
//! 标准 56B Iris 或 64B 兼容路径会在加锁前直接返回 `None`，保持零分配、零锁开销。

use std::sync::Arc;

use glam::Vec3;

use crate::model::MmdModel;

use super::put_f32;

pub(super) const IRIS_ENTITY_BASE_STRIDE: usize = 56;
pub(super) const IRIS_VELOCITY_BYTES: usize = 12;
pub(super) const IRIS_VELOCITY_STRIDE: usize = IRIS_ENTITY_BASE_STRIDE + IRIS_VELOCITY_BYTES;
/// 单帧局部空间位移平方上限（4 方块/帧），超过或非有限时归零以防瞬移/切换动作产生拖影尖刺。
pub(super) const MAX_VELOCITY_SQ: f32 = 16.0;

pub(crate) struct IrisVelocityState {
    prev_positions: Vec<Vec3>,
    last_velocities: Arc<Vec<Vec3>>,
    last_pose_revision: u64,
    valid: bool,
}

impl Default for IrisVelocityState {
    fn default() -> Self {
        Self {
            prev_positions: Vec::new(),
            last_velocities: Arc::new(Vec::new()),
            last_pose_revision: 0,
            valid: false,
        }
    }
}

impl IrisVelocityState {
    /// 基于当前帧局部顶点位置与 `pose_revision` 更新或复用逐顶点速度快照。
    /// - 首次调用或顶点数变化时返回全零速度并建立基线；
    /// - 同帧多材质重复调用（`pose_revision` 未变）时直接复用上一快照，避免重复覆盖 `prev_positions`；
    /// - 新 `pose_revision` 时逐顶点计算 `curr - prev` 并应用非有限/瞬移钳制。
    pub(crate) fn update_positions(&mut self, pose_revision: u64, current: &[Vec3]) -> Arc<Vec<Vec3>> {
        let count = current.len();
        if self.valid && self.prev_positions.len() == count && self.last_pose_revision == pose_revision {
            return Arc::clone(&self.last_velocities);
        }

        let velocities = if !self.valid || self.prev_positions.len() != count {
            vec![Vec3::ZERO; count]
        } else {
            let mut vels = Vec::with_capacity(count);
            for (curr, prev) in current.iter().copied().zip(self.prev_positions.iter().copied()) {
                vels.push(compute_vertex_velocity(curr, prev, MAX_VELOCITY_SQ));
            }
            vels
        };

        self.prev_positions.clear();
        self.prev_positions.extend_from_slice(current);
        let shared = Arc::new(velocities);
        self.last_velocities = Arc::clone(&shared);
        self.last_pose_revision = pose_revision;
        self.valid = true;
        shared
    }
}

/// 纯函数：计算单个顶点的局部空间帧间位移，非有限或超过 `max_disp_sq` 时返回 `Vec3::ZERO`。
#[inline]
pub(super) fn compute_vertex_velocity(curr: Vec3, prev: Vec3, max_disp_sq: f32) -> Vec3 {
    let delta = curr - prev;
    let len_sq = delta.length_squared();
    if !delta.is_finite() || !len_sq.is_finite() || len_sq > max_disp_sq {
        Vec3::ZERO
    } else {
        delta
    }
}

/// 仅当目标顶点布局可容纳 `[velocity_offset, velocity_offset + 12)` 时生成速度快照。
/// 对标准 56B Iris 或 64B 测试缓冲立即返回 `None`，不触碰互斥锁也不分配内存。
pub(super) fn snapshot_for_model(
    model: &MmdModel,
    velocity_offset: usize,
    vertex_stride: usize,
) -> Option<Arc<Vec<Vec3>>> {
    let required_stride = velocity_offset.checked_add(IRIS_VELOCITY_BYTES)?;
    if vertex_stride < required_stride {
        return None;
    }

    let vertex_count = model.vertices.len();
    let pose_rev = model.pose_revision();

    let mut guard = model
        .iris_velocity_state
        .lock()
        .unwrap_or_else(|poisoned| poisoned.into_inner());
    let state = guard.get_or_insert_with(IrisVelocityState::default);

    if state.valid && state.prev_positions.len() == vertex_count && state.last_pose_revision == pose_rev {
        return Some(Arc::clone(&state.last_velocities));
    }

    let update_positions = model.update_positions.as_slice();
    let current = if update_positions.len() == vertex_count {
        state.update_positions(pose_rev, update_positions)
    } else {
        let base_vertices = model.vertices.as_slice();
        let mut fallback = Vec::with_capacity(vertex_count);
        for vi in 0..vertex_count {
            fallback.push(
                update_positions
                    .get(vi)
                    .copied()
                    .unwrap_or(base_vertices[vi].position),
            );
        }
        state.update_positions(pose_rev, &fallback)
    };
    Some(current)
}

#[inline]
pub(super) fn write_velocity_bytes(
    out_quad: &mut [u8],
    vertex_off: usize,
    velocity_offset: usize,
    velocity: Vec3,
) {
    let base = vertex_off + velocity_offset;
    put_f32(out_quad, base, velocity.x);
    put_f32(out_quad, base + 4, velocity.y);
    put_f32(out_quad, base + 8, velocity.z);
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::jni_bridge::render_data::{copy_iris_quads, copy_iris_quads_batch};
    use crate::model::{MmdMaterial, RuntimeVertex};
    use glam::{Vec2, Vec4};

    fn test_model(vertex_count: usize) -> MmdModel {
        let mut model = MmdModel::new();
        let mut vertices = Vec::with_capacity(vertex_count);
        for i in 0..vertex_count {
            vertices.push(RuntimeVertex {
                position: Vec3::new(i as f32, 0.0, 0.0),
                normal: Vec3::Y,
                uv: Vec2::new(if i == 1 { 1.0 } else { 0.0 }, if i == 2 { 1.0 } else { 0.0 }),
            });
        }
        model.update_positions = vertices.iter().map(|v| v.position).collect();
        model.update_normals = vertices.iter().map(|v| v.normal).collect();
        model.update_uvs = vertices.iter().map(|v| v.uv).collect();
        model.vertices = Arc::new(vertices);
        model.indices = Arc::new((0..vertex_count as u32).collect());
        model.materials = Arc::new(vec![MmdMaterial {
            name: "mat".to_owned(),
            diffuse: Vec4::ONE,
            ..MmdMaterial::default()
        }]);
        model
    }

    fn read_f32(buf: &[u8], off: usize) -> f32 {
        f32::from_le_bytes([buf[off], buf[off + 1], buf[off + 2], buf[off + 3]])
    }

    #[test]
    fn compute_velocity_should_clamp_non_finite_and_teleports() {
        assert_eq!(
            compute_vertex_velocity(Vec3::new(1.5, -0.5, 0.25), Vec3::new(1.0, -0.25, 0.0), MAX_VELOCITY_SQ),
            Vec3::new(0.5, -0.25, 0.25)
        );
        assert_eq!(
            compute_vertex_velocity(Vec3::new(10.0, 0.0, 0.0), Vec3::ZERO, MAX_VELOCITY_SQ),
            Vec3::ZERO
        );
        assert_eq!(
            compute_vertex_velocity(Vec3::new(f32::NAN, 0.0, 0.0), Vec3::ZERO, MAX_VELOCITY_SQ),
            Vec3::ZERO
        );
        assert_eq!(
            compute_vertex_velocity(Vec3::new(f32::INFINITY, 0.0, 0.0), Vec3::ZERO, MAX_VELOCITY_SQ),
            Vec3::ZERO
        );
    }

    #[test]
    fn state_should_be_zero_on_first_frame_idempotent_same_rev_and_reset_on_vertex_change() {
        let mut state = IrisVelocityState::default();

        let f0 = state.update_positions(1, &[Vec3::new(0.0, 0.0, 0.0), Vec3::new(1.0, 0.0, 0.0)]);
        assert_eq!(*f0, vec![Vec3::ZERO, Vec3::ZERO]);

        let f1 = state.update_positions(2, &[Vec3::new(0.25, 0.0, 0.0), Vec3::new(1.0, 0.5, 0.0)]);
        assert_eq!(*f1, vec![Vec3::new(0.25, 0.0, 0.0), Vec3::new(0.0, 0.5, 0.0)]);

        // 同帧（pose_revision 未变）重复查询必须保持一致
        let f1_repeat = state.update_positions(2, &[Vec3::new(0.25, 0.0, 0.0), Vec3::new(1.0, 0.5, 0.0)]);
        assert_eq!(*f1_repeat, *f1);
        assert!(Arc::ptr_eq(&f1, &f1_repeat));

        // 顶点静止且 pose_revision 前进时必须归零
        let f2 = state.update_positions(3, &[Vec3::new(0.25, 0.0, 0.0), Vec3::new(1.0, 0.5, 0.0)]);
        assert_eq!(*f2, vec![Vec3::ZERO, Vec3::ZERO]);

        // 顶点数变化时重建基线并返回零
        let f3 = state.update_positions(4, &[Vec3::new(2.0, 0.0, 0.0)]);
        assert_eq!(*f3, vec![Vec3::ZERO]);
    }

    #[test]
    fn snapshot_should_skip_56_and_64_byte_layouts_without_allocating_state() {
        let model = test_model(3);
        assert!(snapshot_for_model(&model, IRIS_ENTITY_BASE_STRIDE, 56).is_none());
        assert!(snapshot_for_model(&model, IRIS_ENTITY_BASE_STRIDE, 64).is_none());
        assert!(model.iris_velocity_state.lock().unwrap().is_none());
    }

    #[test]
    fn copy_iris_quads_and_batch_should_encode_velocity_at_offset_56_for_68_byte_stride() {
        let mut model = test_model(3);
        let mut out = vec![0xAA_u8; 4 * IRIS_VELOCITY_STRIDE];

        // 帧 1：建立基线，速度全为 0
        assert_eq!(
            copy_iris_quads(&model, 0, 3, 0, 0, 0, 1.0, 0.0, IRIS_VELOCITY_STRIDE, 0, &mut out).unwrap(),
            1
        );
        for slot in 0..4 {
            let off = slot * IRIS_VELOCITY_STRIDE + IRIS_ENTITY_BASE_STRIDE;
            assert_eq!(read_f32(&out, off), 0.0);
            assert_eq!(read_f32(&out, off + 4), 0.0);
            assert_eq!(read_f32(&out, off + 8), 0.0);
        }

        // 帧 2：推进 pose_revision 并移动顶点 0/1/2
        model.update_positions[0] += Vec3::new(0.1, 0.2, 0.3);
        model.update_positions[1] += Vec3::new(-0.4, 0.0, 0.2);
        model.update_positions[2] += Vec3::new(0.0, 0.5, -0.1);
        model.update(); // 注意：空骨会重置 positions；改为直接用 update_positions 验证
        model.update_positions[0] = Vec3::new(0.1, 0.2, 0.3);
        model.update_positions[1] = Vec3::new(0.6, 0.0, 0.2);
        model.update_positions[2] = Vec3::new(2.0, 0.5, -0.1);

        let mut cmd_meta = vec![0_u8; 16];
        cmd_meta[4..8].copy_from_slice(&3_u32.to_le_bytes());
        cmd_meta[12..16].copy_from_slice(&1.0_f32.to_le_bytes());
        assert_eq!(
            copy_iris_quads_batch(&model, &cmd_meta, 1, 0, 0, IRIS_VELOCITY_STRIDE, 0, &mut out).unwrap(),
            1
        );

        let expected = [
            Vec3::new(0.1, 0.2, 0.3),
            Vec3::new(-0.4, 0.0, 0.2),
            Vec3::new(0.0, 0.5, -0.1),
            Vec3::new(0.0, 0.5, -0.1),
        ];
        for (slot, exp) in expected.iter().enumerate() {
            let off = slot * IRIS_VELOCITY_STRIDE + IRIS_ENTITY_BASE_STRIDE;
            assert!((read_f32(&out, off) - exp.x).abs() < 1e-6);
            assert!((read_f32(&out, off + 4) - exp.y).abs() < 1e-6);
            assert!((read_f32(&out, off + 8) - exp.z).abs() < 1e-6);
        }

        // 同帧再调一次单材质 copy_iris_quads，速度结果必须幂等一致
        let mut out_single = vec![0_u8; 4 * IRIS_VELOCITY_STRIDE];
        assert_eq!(
            copy_iris_quads(&model, 0, 3, 0, 0, 0, 1.0, 0.0, IRIS_VELOCITY_STRIDE, 0, &mut out_single).unwrap(),
            1
        );
        assert_eq!(out, out_single);
    }
}
