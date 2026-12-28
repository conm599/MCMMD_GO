//! GPU 蒙皮拓扑缓存、子网格二进制打包与 CPU 蒙皮内核

use crate::morph::MorphType;
use glam::{Mat4, Vec2, Vec3};
use std::sync::{Arc, MutexGuard};

use super::super::{
    is_face_material_name, material_should_outline, pack_material_rgba8, GpuMaterialMergeKey,
    GpuSkinningError, GpuSkinningTopology, RuntimeVertex, VertexWeight,
};
use super::MmdModel;

impl MmdModel {
    /// 取 GPU 拓扑缓存锁。
    ///
    /// 用 `unwrap_or_else` 吞掉 poison：上一次持锁线程 panic 不应该让模型彻底不可用。
    pub(super) fn gpu_skinning_topology_cache(
        &self,
    ) -> MutexGuard<'_, Option<Result<Arc<GpuSkinningTopology>, GpuSkinningError>>> {
        self.gpu_skinning_topology
            .lock()
            .unwrap_or_else(|error| error.into_inner())
    }

    /// 初始化动画状态

    /// 切换 RenderPipeline 顶点着色器蒙皮，返回请求是否可由当前模型满足。
    pub fn set_gpu_skinning_enabled(&mut self, enabled: bool) -> bool {
        let accepted = !enabled || self.gpu_skinning_topology().is_ok();
        let active = enabled && accepted;
        if self.gpu_skinning_enabled != active {
            self.gpu_skinning_enabled = active;
            // 从 CPU 蒙皮切回 GPU 蒙皮时 update_positions 存的是上一帧蒙皮后坐标，必须强迫清回基线；
            // 从 GPU 切到 CPU 时若尸体已冻结不再 tick，也必须立刻用当前骨骼补跑一次 CPU 蒙皮。
            self.had_active_morph = true;
            if !self.update_positions.is_empty() {
                self.update_morph_animation_inner(false);
                if !active {
                    self.update();
                }
            }
            self.render_revision = self.render_revision.wrapping_add(1);
        }
        accepted
    }

    /// 返回当前帧是否保留 Morph 后、蒙皮前的顶点数据。
    pub fn gpu_skinning_enabled(&self) -> bool {
        self.gpu_skinning_enabled
    }

    /// 取 GPU 蒙皮拓扑（带懒加载与失效重建）。
    ///
    /// 返回 `Arc` 是为了避免每帧深拷贝整份拓扑：
    /// 这个函数每帧会被 describe/copy 路径调用好几次，
    /// 克隆 `Arc` 只是引用计数 +1，克隆拓扑本身则要复制上万个顶点。
    ///
    /// 缓存被作废的时机：头部顶点掩码状态变化（`refresh_head_mask_geometry`）。
    /// 重建出来的拓扑会带上掩码过滤后的索引缓冲，Java 侧靠
    /// `description.indexCount()/indexBytes()/drawCommandCount()` 与
    /// `MmdGpuDrawDevice.GpuMesh.matches()` 的比较自动重新拷贝缓冲，无需改 Java。
    pub(crate) fn gpu_skinning_topology(
        &self,
    ) -> Result<Arc<GpuSkinningTopology>, GpuSkinningError> {
        // 快路径：实例缓存命中直接复用
        {
            let cache = self.gpu_skinning_topology_cache();
            if let Some(cached) = cache.as_ref() {
                return clone_topology_result(cached);
            }
        }

        // 若处于默认态（无头掩码且全材质可见），优先跨同款实例懒共享 PmxAsset 上的默认拓扑
        let use_shared_default = !self.head_mask_active()
            && self.material_visible.iter().all(|&v| v);
        if use_shared_default {
            if let Some(ref asset) = self.pmx_asset {
                let mut shared_guard = asset
                    .default_gpu_topology
                    .lock()
                    .unwrap_or_else(|p| p.into_inner());
                let built = match shared_guard.as_ref() {
                    Some(existing) => clone_topology_result(existing),
                    None => {
                        let newly_built = self.build_gpu_skinning_topology_uncached();
                        *shared_guard = Some(newly_built.clone());
                        newly_built
                    }
                };
                *self.gpu_skinning_topology_cache() = Some(built.clone());
                return built;
            }
        }

        // 慢路径：独立重建（含头掩码或部分材质隐藏）
        let mut cache = self.gpu_skinning_topology_cache();
        if cache.is_none() {
            *cache = Some(self.build_gpu_skinning_topology_uncached());
        }
        clone_topology_result(
            cache
                .as_ref()
                .expect("gpu skinning topology should be cached after build"),
        )
    }

    fn build_gpu_skinning_topology_uncached(
        &self,
    ) -> Result<Arc<GpuSkinningTopology>, GpuSkinningError> {
        let morph_affected = self
            .morph_manager
            .material_morph_affected_flags(self.materials.len());
        let merge_keys: Vec<GpuMaterialMergeKey> = self
            .materials
            .iter()
            .enumerate()
            .map(|(idx, mat)| {
                let texture_path = usize::try_from(mat.texture_index)
                    .ok()
                    .and_then(|ti| self.texture_paths.get(ti))
                    .map_or("", String::as_str);
                let visible = self.is_material_visible(idx);
                let alpha = mat.diffuse.w.clamp(0.0, 1.0);
                let opaque = alpha >= 1.0 - f32::EPSILON && alpha > f32::EPSILON;
                let affected_by_morph = morph_affected.get(idx).copied().unwrap_or(false);
                GpuMaterialMergeKey {
                    texture_index: mat.texture_index,
                    double_sided: mat.is_double_sided(),
                    should_outline: material_should_outline(&mat.name, texture_path),
                    is_face: is_face_material_name(&mat.name),
                    packed_rgba: pack_material_rgba8(
                        mat.diffuse.x,
                        mat.diffuse.y,
                        mat.diffuse.z,
                        alpha,
                    ),
                    can_merge: visible && opaque && !affected_by_morph,
                }
            })
            .collect();
        GpuSkinningTopology::build_with_batching(
            &self.vertices,
            &self.indices,
            &self.weights,
            &self.submeshes,
            self.bone_manager.bone_count(),
            self.effective_head_mask(),
            Some(&merge_keys),
        )
        .map(Arc::new)
    }

    /// 批量获取所有子网格的渲染元数据，避免 Java 侧逐子网格 JNI 调用
    ///
    /// 输出布局（每子网格 20 字节）：
    /// - offset  0: i32 materialID
    /// - offset  4: i32 beginIndex
    /// - offset  8: i32 vertexCount
    /// - offset 12: f32 alpha（基础材质 alpha，Java 侧再叠加 morph）
    /// - offset 16: u8  isVisible (0/1)
    /// - offset 17: u8  bothFace  (0/1)
    /// - offset 18: u16 padding
    ///
    /// 返回写入的子网格数量
    pub fn batch_get_sub_mesh_data(&self, output: &mut [u8]) -> usize {
        const STRIDE: usize = 20;
        let count = self.submeshes.len();
        if output.len() < count * STRIDE {
            return 0;
        }

        for (i, submesh) in self.submeshes.iter().enumerate() {
            let mat_id = submesh.material_id;
            let begin = submesh.begin_index as i32;
            let vert_count = submesh.index_count as i32;
            let alpha = self
                .materials
                .get(submesh.material_id as usize)
                .map(|m| m.diffuse.w)
                .unwrap_or(1.0f32);
            let visible: u8 = if self.is_material_visible(submesh.material_id as usize) {
                1
            } else {
                0
            };
            let both_face: u8 = self
                .materials
                .get(submesh.material_id as usize)
                .map(|m| if m.is_double_sided() { 1u8 } else { 0u8 })
                .unwrap_or(0u8);

            unsafe {
                let p = output.as_mut_ptr().add(i * STRIDE);
                (p as *mut i32).write_unaligned(mat_id);
                (p.add(4) as *mut i32).write_unaligned(begin);
                (p.add(8) as *mut i32).write_unaligned(vert_count);
                (p.add(12) as *mut f32).write_unaligned(alpha);
                *p.add(16) = visible;
                *p.add(17) = both_face;
                // padding bytes 18-19 left as-is
            }
        }

        count
    }

}

/// 克隆缓存里的拓扑结果（Arc 克隆只是引用计数 +1，错误则原样复制）
fn clone_topology_result(
    cached: &Result<Arc<GpuSkinningTopology>, GpuSkinningError>,
) -> Result<Arc<GpuSkinningTopology>, GpuSkinningError> {
    match cached {
        Ok(topology) => Ok(Arc::clone(topology)),
        Err(error) => Err(error.clone()),
    }
}

pub(super) fn is_geometry_morph(kind: &MorphType) -> bool {
    matches!(
        kind,
        MorphType::Vertex
            | MorphType::Uv
            | MorphType::AdditionalUv1
            | MorphType::AdditionalUv2
            | MorphType::AdditionalUv3
            | MorphType::AdditionalUv4
    )
}

type SkinningWorkItem<'a> = (
    (
        (((&'a mut Vec3, &'a mut Vec3), &'a mut [f32]), &'a mut [f32]),
        &'a RuntimeVertex,
    ),
    &'a VertexWeight,
);

pub(super) fn write_uv((destination, uv): (&mut [f32], &Vec2)) {
    destination[0] = uv.x;
    destination[1] = uv.y;
}

pub(super) fn write_skinned_vertex(
    (((((position, normal), position_raw), normal_raw), vertex), weight): SkinningWorkItem<'_>,
    bone_matrices: &[Mat4],
) {
    let (skinned_position, skinned_normal) =
        compute_vertex_skinning(*position, vertex.normal, weight, bone_matrices);
    *position = skinned_position;
    *normal = skinned_normal;
    position_raw.copy_from_slice(&skinned_position.to_array());
    normal_raw.copy_from_slice(&skinned_normal.to_array());
}

/// 计算单个顶点的蒙皮
pub(super) fn compute_vertex_skinning(
    position: Vec3,
    normal: Vec3,
    weight: &VertexWeight,
    matrices: &[Mat4],
) -> (Vec3, Vec3) {
    match weight {
        VertexWeight::Bdef1 { bone } => {
            let m = matrices.get(*bone as usize).unwrap_or(&Mat4::IDENTITY);
            let pos = m.transform_point3(position);
            let norm = m.transform_vector3(normal).normalize_or_zero();
            (pos, norm)
        }
        VertexWeight::Bdef2 { bones, weight } => {
            let w0 = *weight;
            let w1 = 1.0 - w0;
            if w1.abs() <= 1e-6 {
                let m0 = matrices.get(bones[0] as usize).unwrap_or(&Mat4::IDENTITY);
                return (m0.transform_point3(position), m0.transform_vector3(normal).normalize_or_zero());
            }
            if w0.abs() <= 1e-6 {
                let m1 = matrices.get(bones[1] as usize).unwrap_or(&Mat4::IDENTITY);
                return (m1.transform_point3(position), m1.transform_vector3(normal).normalize_or_zero());
            }
            let m0 = matrices.get(bones[0] as usize).unwrap_or(&Mat4::IDENTITY);
            let m1 = matrices.get(bones[1] as usize).unwrap_or(&Mat4::IDENTITY);
            let pos = m0.transform_point3(position) * w0 + m1.transform_point3(position) * w1;
            let norm = (m0.transform_vector3(normal) * w0 + m1.transform_vector3(normal) * w1)
                .normalize_or_zero();
            (pos, norm)
        }
        VertexWeight::Bdef4 { bones, weights } => {
            let mut pos = Vec3::ZERO;
            let mut norm = Vec3::ZERO;

            for i in 0..4 {
                let w = weights[i];
                if w == 0.0 {
                    continue;
                }
                let m = matrices.get(bones[i] as usize).unwrap_or(&Mat4::IDENTITY);
                pos += m.transform_point3(position) * w;
                norm += m.transform_vector3(normal) * w;
            }

            (pos, norm.normalize_or_zero())
        }
        VertexWeight::Sdef {
            bones,
            weight,
            c: _,
            r0: _,
            r1: _,
        } => {
            // SDEF 球面变形 - 简化实现：退化为 BDEF2（带单权重快路径）
            let w0 = *weight;
            let w1 = 1.0 - w0;
            if w1.abs() <= 1e-6 {
                let m0 = matrices.get(bones[0] as usize).unwrap_or(&Mat4::IDENTITY);
                return (m0.transform_point3(position), m0.transform_vector3(normal).normalize_or_zero());
            }
            if w0.abs() <= 1e-6 {
                let m1 = matrices.get(bones[1] as usize).unwrap_or(&Mat4::IDENTITY);
                return (m1.transform_point3(position), m1.transform_vector3(normal).normalize_or_zero());
            }
            let m0 = matrices.get(bones[0] as usize).unwrap_or(&Mat4::IDENTITY);
            let m1 = matrices.get(bones[1] as usize).unwrap_or(&Mat4::IDENTITY);
            let pos = m0.transform_point3(position) * w0 + m1.transform_point3(position) * w1;
            let norm = (m0.transform_vector3(normal) * w0 + m1.transform_vector3(normal) * w1)
                .normalize_or_zero();
            (pos, norm)
        }
        VertexWeight::Qdef { bones, weights } => {
            // QDEF 与 BDEF4 相同处理
            let mut pos = Vec3::ZERO;
            let mut norm = Vec3::ZERO;

            for i in 0..4 {
                let w = weights[i];
                if w == 0.0 {
                    continue;
                }
                let m = matrices.get(bones[i] as usize).unwrap_or(&Mat4::IDENTITY);
                pos += m.transform_point3(position) * w;
                norm += m.transform_vector3(normal) * w;
            }

            (pos, norm.normalize_or_zero())
        }
    }
}
