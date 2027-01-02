//! 负责将 CPU 蒙皮后的 MMD 三角形展开为 Iris 实体管线所需的退化四边形顶点缓冲。

use crate::model::MmdModel;
use rayon::prelude::*;

use super::super::{BridgeError, BridgeResult};
use super::{
    checked_size, iris_velocity, put_f32, put_i32, put_u16, put_u64, quantize_normal,
    static_render_cache,
};

/// 将 CPU 蒙皮后的 MMD 三角形并行展开为 Iris 实体管线所需的退化四边形（支持 36B / 56B+）。
/// 返回实际写入的四边形数量（微面剔除启用时可能小于 `index_count / 3`）。
pub(super) const IRIS_BATCH_CMD_STRIDE: usize = 16;

struct IrisBatchCmd {
    first_index: usize,
    tri_end: usize,
    r_u8: u8,
    g_u8: u8,
    b_u8: u8,
    a_u8: u8,
}

#[inline]
fn unpack_mat_color_rgb(packed_mat_color: i32) -> (u8, u8, u8) {
    if packed_mat_color == 0 {
        (255_u8, 255_u8, 255_u8)
    } else {
        (
            (packed_mat_color & 0xFF) as u8,
            ((packed_mat_color >> 8) & 0xFF) as u8,
            ((packed_mat_color >> 16) & 0xFF) as u8,
        )
    }
}

/// 按模型批量展开多个材质的 Iris 退化四边形顶点（1 次 JNI / 1 次模型锁 / 1 次 rayon 调度）。
/// `cmd_meta` 每条命令 16 字节小端序：`[first_index: u32, index_count: u32, packed_mat_color: i32, alpha: f32]`。
#[allow(clippy::too_many_arguments)]
pub fn copy_iris_quads_batch(
    model: &MmdModel,
    cmd_meta: &[u8],
    cmd_count: usize,
    packed_light: i32,
    overlay: i32,
    vertex_stride: usize,
    dst_quad_offset: usize,
    destination: &mut [u8],
) -> BridgeResult<usize> {
    if cmd_count == 0 {
        return Ok(0);
    }
    if vertex_stride < 36 {
        return Err(BridgeError::InvalidData("iris vertex stride must be >= 36".to_owned()));
    }
    let meta_bytes = checked_size(cmd_count, IRIS_BATCH_CMD_STRIDE)?;
    if cmd_meta.len() < meta_bytes {
        return Err(BridgeError::BufferTooSmall {
            required: meta_bytes,
            actual: cmd_meta.len(),
        });
    }
    let indices = match model.cpu_head_filter() {
        Some(filter) => filter.indices.as_slice(),
        None => model.indices.as_slice(),
    };
    let mut cmds = Vec::with_capacity(cmd_count);
    let mut total_tris = 0_usize;
    for c in 0..cmd_count {
        let base = c * IRIS_BATCH_CMD_STRIDE;
        let first_index = u32::from_le_bytes([
            cmd_meta[base],
            cmd_meta[base + 1],
            cmd_meta[base + 2],
            cmd_meta[base + 3],
        ]) as usize;
        let index_count = u32::from_le_bytes([
            cmd_meta[base + 4],
            cmd_meta[base + 5],
            cmd_meta[base + 6],
            cmd_meta[base + 7],
        ]) as usize;
        let packed_mat_color = i32::from_le_bytes([
            cmd_meta[base + 8],
            cmd_meta[base + 9],
            cmd_meta[base + 10],
            cmd_meta[base + 11],
        ]);
        let alpha = f32::from_le_bytes([
            cmd_meta[base + 12],
            cmd_meta[base + 13],
            cmd_meta[base + 14],
            cmd_meta[base + 15],
        ]);
        let tri_count = index_count / 3;
        if tri_count == 0 {
            continue;
        }
        let end_index = first_index
            .checked_add(tri_count * 3)
            .ok_or(BridgeError::SizeOverflow)?;
        if end_index > indices.len() {
            return Err(BridgeError::InvalidData("iris batch index range out of bounds".to_owned()));
        }
        let (r_u8, g_u8, b_u8) = unpack_mat_color_rgb(packed_mat_color);
        if !alpha.is_finite() {
            return Err(BridgeError::InvalidData("iris batch alpha is not finite".to_owned()));
        }
        let a_u8 = (alpha.clamp(0.0, 1.0) * 255.0).round() as u8;
        total_tris = total_tris
            .checked_add(tri_count)
            .ok_or(BridgeError::SizeOverflow)?;
        cmds.push(IrisBatchCmd {
            first_index,
            tri_end: total_tris,
            r_u8,
            g_u8,
            b_u8,
            a_u8,
        });
    }
    if total_tris == 0 {
        return Ok(0);
    }
    let quad_bytes = checked_size(4, vertex_stride)?;
    let start_byte = checked_size(dst_quad_offset, quad_bytes)?;
    let required_bytes = checked_size(total_tris, quad_bytes)?;
    let end_byte = start_byte
        .checked_add(required_bytes)
        .ok_or(BridgeError::SizeOverflow)?;
    if end_byte > destination.len() {
        return Err(BridgeError::BufferTooSmall {
            required: end_byte,
            actual: destination.len(),
        });
    }
    let slice = &mut destination[start_byte..end_byte];
    let max_vertex = model.vertices.len();
    let block_light = (packed_light & 0xFFFF) as u16;
    let sky_light = ((packed_light as u32 >> 16) & 0xFFFF) as u16;
    let write_iris_ext = vertex_stride >= iris_velocity::IRIS_ENTITY_BASE_STRIDE;
    let velocity_snapshot = iris_velocity::snapshot_for_model(
        model,
        iris_velocity::IRIS_ENTITY_BASE_STRIDE,
        vertex_stride,
    );
    let base_vertices = model.vertices.as_slice();
    let update_positions = model.update_positions.as_slice();
    let update_normals = model.update_normals.as_slice();
    let update_uvs = model.update_uvs.as_slice();
    let static_cache = if write_iris_ext && !model.uv_morph_active && model.cpu_head_filter().is_none() {
        Some(static_render_cache(model))
    } else {
        None
    };

    let encode_tri = |out_quad: &mut [u8], t: usize| {
        let cmd_idx = cmds.partition_point(|cmd| cmd.tri_end <= t);
        let cmd = &cmds[cmd_idx];
        let local_t = if cmd_idx == 0 {
            t
        } else {
            t - cmds[cmd_idx - 1].tri_end
        };
        let base = cmd.first_index + local_t * 3;
        let i0 = indices[base] as usize;
        let i1 = indices[base + 1] as usize;
        let i2 = indices[base + 2] as usize;
        if i0 >= max_vertex || i1 >= max_vertex || i2 >= max_vertex {
            out_quad.fill(0);
            return;
        }
        let read_pos = |vi: usize| -> glam::Vec3 {
            update_positions.get(vi).copied().unwrap_or(base_vertices[vi].position)
        };
        let read_norm = |vi: usize| -> glam::Vec3 {
            update_normals.get(vi).copied().unwrap_or(base_vertices[vi].normal)
        };
        let read_uv = |vi: usize| -> glam::Vec2 {
            update_uvs.get(vi).copied().unwrap_or(base_vertices[vi].uv)
        };
        let p0 = read_pos(i0);
        let p1 = read_pos(i1);
        let p2 = read_pos(i2);
        let uv0 = read_uv(i0);
        let uv1 = read_uv(i1);
        let uv2 = read_uv(i2);
        let n0 = read_norm(i0);
        let n1 = read_norm(i1);
        let n2 = read_norm(i2);

        let (mid_u, mid_v, tan_x, tan_y, tan_z) = if write_iris_ext {
            let uv_data = static_cache
                .as_ref()
                .filter(|_| base % 3 == 0)
                .and_then(|c| c.tri_uv_data.get(base / 3).copied())
                .unwrap_or_else(|| compute_static_tri_uv(uv0, uv1, uv2));
            let (tx, ty, tz) = compute_dynamic_tangent_from_uv(p0, p1, p2, n0, uv_data);
            (uv_data.mid_u, uv_data.mid_v, tx, ty, tz)
        } else {
            (0.0, 0.0, 127, 0, 0)
        };

        let verts = [
            (i0, p0, uv0, n0),
            (i1, p1, uv1, n1),
            (i2, p2, uv2, n2),
            (i2, p2, uv2, n2),
        ];
        for (slot, (vi, p, uv, n)) in verts.iter().enumerate() {
            let off = slot * vertex_stride;
            put_f32(out_quad, off, p.x);
            put_f32(out_quad, off + 4, p.y);
            put_f32(out_quad, off + 8, p.z);
            out_quad[off + 12] = cmd.r_u8;
            out_quad[off + 13] = cmd.g_u8;
            out_quad[off + 14] = cmd.b_u8;
            out_quad[off + 15] = cmd.a_u8;
            put_f32(out_quad, off + 16, uv.x);
            put_f32(out_quad, off + 20, uv.y);
            put_i32(out_quad, off + 24, overlay);
            put_u16(out_quad, off + 28, block_light);
            put_u16(out_quad, off + 30, sky_light);
            out_quad[off + 32] = quantize_normal(n.x) as u8;
            out_quad[off + 33] = quantize_normal(n.y) as u8;
            out_quad[off + 34] = quantize_normal(n.z) as u8;
            out_quad[off + 35] = 0;
            let mut written_end = if write_iris_ext {
                put_u64(out_quad, off + 36, 0);
                put_f32(out_quad, off + 44, mid_u);
                put_f32(out_quad, off + 48, mid_v);
                out_quad[off + 52] = tan_x;
                out_quad[off + 53] = tan_y;
                out_quad[off + 54] = tan_z;
                out_quad[off + 55] = 127;
                iris_velocity::IRIS_ENTITY_BASE_STRIDE
            } else {
                36
            };
            if let Some(ref vels) = velocity_snapshot {
                let vel = vels.get(*vi).copied().unwrap_or(glam::Vec3::ZERO);
                iris_velocity::write_velocity_bytes(
                    out_quad,
                    off,
                    iris_velocity::IRIS_ENTITY_BASE_STRIDE,
                    vel,
                );
                written_end = iris_velocity::IRIS_VELOCITY_STRIDE;
            }
            if written_end < vertex_stride {
                out_quad[off + written_end..off + vertex_stride].fill(0);
            }
        }
    };

    const PARALLEL_TRI_THRESHOLD: usize = 256;
    if total_tris >= PARALLEL_TRI_THRESHOLD {
        slice
            .par_chunks_exact_mut(quad_bytes)
            .enumerate()
            .for_each(|(t, out_quad)| encode_tri(out_quad, t));
    } else {
        for (t, out_quad) in slice.chunks_exact_mut(quad_bytes).enumerate() {
            encode_tri(out_quad, t);
        }
    }
    Ok(total_tris)
}

#[allow(clippy::too_many_arguments)]
pub fn copy_iris_quads(
    model: &MmdModel,
    first_index: usize,
    index_count: usize,
    packed_light: i32,
    overlay: i32,
    packed_mat_color: i32,
    alpha: f32,
    min_area_sq: f32,
    vertex_stride: usize,
    dst_quad_offset: usize,
    destination: &mut [u8],
) -> BridgeResult<usize> {
    if vertex_stride < 36 || !alpha.is_finite() {
        return Err(BridgeError::InvalidData("invalid iris quad parameters".to_owned()));
    }
    let tri_count = index_count / 3;
    if tri_count == 0 {
        return Ok(0);
    }
    let indices = match model.cpu_head_filter() {
        Some(filter) => filter.indices.as_slice(),
        None => model.indices.as_slice(),
    };
    let end_index = first_index
        .checked_add(tri_count * 3)
        .ok_or(BridgeError::SizeOverflow)?;
    if end_index > indices.len() {
        return Err(BridgeError::InvalidData("iris quad index range out of bounds".to_owned()));
    }
    let quad_bytes = checked_size(4, vertex_stride)?;
    let start_byte = checked_size(dst_quad_offset, quad_bytes)?;
    if start_byte > destination.len() {
        return Err(BridgeError::BufferTooSmall {
            required: start_byte,
            actual: destination.len(),
        });
    }
    let available = &mut destination[start_byte..];
    let max_vertex = model.vertices.len();
    let (r_u8, g_u8, b_u8) = if packed_mat_color == 0 {
        (255_u8, 255_u8, 255_u8)
    } else {
        (
            (packed_mat_color & 0xFF) as u8,
            ((packed_mat_color >> 8) & 0xFF) as u8,
            ((packed_mat_color >> 16) & 0xFF) as u8,
        )
    };
    let a_clamped = alpha.clamp(0.0, 1.0);
    let a_u8 = (a_clamped * 255.0).round() as u8;
    let block_light = (packed_light & 0xFFFF) as u16;
    let sky_light = ((packed_light as u32 >> 16) & 0xFFFF) as u16;
    let write_iris_ext = vertex_stride >= iris_velocity::IRIS_ENTITY_BASE_STRIDE;
    let velocity_snapshot = iris_velocity::snapshot_for_model(
        model,
        iris_velocity::IRIS_ENTITY_BASE_STRIDE,
        vertex_stride,
    );
    let use_cull = min_area_sq.is_finite() && min_area_sq > 0.0;

    let base_vertices = model.vertices.as_slice();
    let update_positions = model.update_positions.as_slice();
    let update_normals = model.update_normals.as_slice();
    let update_uvs = model.update_uvs.as_slice();
    let static_cache = if write_iris_ext && !model.uv_morph_active && model.cpu_head_filter().is_none() {
        Some(static_render_cache(model))
    } else {
        None
    };

    let read_pos = |vi: usize| -> glam::Vec3 {
        update_positions
            .get(vi)
            .copied()
            .unwrap_or(base_vertices[vi].position)
    };
    let read_norm = |vi: usize| -> glam::Vec3 {
        update_normals
            .get(vi)
            .copied()
            .unwrap_or(base_vertices[vi].normal)
    };
    let read_uv = |vi: usize| -> glam::Vec2 {
        update_uvs
            .get(vi)
            .copied()
            .unwrap_or(base_vertices[vi].uv)
    };

    let encode_quad = |out_quad: &mut [u8], base: usize, i0: usize, i1: usize, i2: usize| {
        let p0 = read_pos(i0);
        let p1 = read_pos(i1);
        let p2 = read_pos(i2);
        let uv0 = read_uv(i0);
        let uv1 = read_uv(i1);
        let uv2 = read_uv(i2);
        let n0 = read_norm(i0);
        let n1 = read_norm(i1);
        let n2 = read_norm(i2);

        let (mid_u, mid_v, tan_x, tan_y, tan_z) = if write_iris_ext {
            let uv_data = static_cache
                .as_ref()
                .filter(|_| base % 3 == 0)
                .and_then(|c| c.tri_uv_data.get(base / 3).copied())
                .unwrap_or_else(|| compute_static_tri_uv(uv0, uv1, uv2));
            let (tx, ty, tz) = compute_dynamic_tangent_from_uv(p0, p1, p2, n0, uv_data);
            (uv_data.mid_u, uv_data.mid_v, tx, ty, tz)
        } else {
            (0.0, 0.0, 127, 0, 0)
        };

        let verts = [
            (i0, p0, uv0, n0),
            (i1, p1, uv1, n1),
            (i2, p2, uv2, n2),
            (i2, p2, uv2, n2),
        ];
        for (slot, (vi, p, uv, n)) in verts.iter().enumerate() {
            let off = slot * vertex_stride;
            put_f32(out_quad, off, p.x);
            put_f32(out_quad, off + 4, p.y);
            put_f32(out_quad, off + 8, p.z);
            out_quad[off + 12] = r_u8;
            out_quad[off + 13] = g_u8;
            out_quad[off + 14] = b_u8;
            out_quad[off + 15] = a_u8;
            put_f32(out_quad, off + 16, uv.x);
            put_f32(out_quad, off + 20, uv.y);
            put_i32(out_quad, off + 24, overlay);
            put_u16(out_quad, off + 28, block_light);
            put_u16(out_quad, off + 30, sky_light);
            out_quad[off + 32] = quantize_normal(n.x) as u8;
            out_quad[off + 33] = quantize_normal(n.y) as u8;
            out_quad[off + 34] = quantize_normal(n.z) as u8;
            out_quad[off + 35] = 0;
            let mut written_end = if write_iris_ext {
                put_u64(out_quad, off + 36, 0);
                put_f32(out_quad, off + 44, mid_u);
                put_f32(out_quad, off + 48, mid_v);
                out_quad[off + 52] = tan_x;
                out_quad[off + 53] = tan_y;
                out_quad[off + 54] = tan_z;
                out_quad[off + 55] = 127;
                iris_velocity::IRIS_ENTITY_BASE_STRIDE
            } else {
                36
            };
            if let Some(ref vels) = velocity_snapshot {
                let vel = vels.get(*vi).copied().unwrap_or(glam::Vec3::ZERO);
                iris_velocity::write_velocity_bytes(
                    out_quad,
                    off,
                    iris_velocity::IRIS_ENTITY_BASE_STRIDE,
                    vel,
                );
                written_end = iris_velocity::IRIS_VELOCITY_STRIDE;
            }
            if written_end < vertex_stride {
                out_quad[off + written_end..off + vertex_stride].fill(0);
            }
        }
    };

    let kept_tris: Vec<(usize, usize, usize, usize)> = if !use_cull {
        Vec::new()
    } else {
        (0..tri_count)
            .into_par_iter()
            .filter_map(|t| {
                let base = first_index + t * 3;
                let i0 = indices[base] as usize;
                let i1 = indices[base + 1] as usize;
                let i2 = indices[base + 2] as usize;
                if i0 >= max_vertex || i1 >= max_vertex || i2 >= max_vertex {
                    return None;
                }
                let p0 = read_pos(i0);
                let e1 = read_pos(i1) - p0;
                let e2 = read_pos(i2) - p0;
                let cross = e1.cross(e2);
                let area_sq = cross.length_squared();
                if !area_sq.is_finite() || area_sq < min_area_sq {
                    return None;
                }
                Some((base, i0, i1, i2))
            })
            .collect()
    };

    let out_count = if use_cull { kept_tris.len() } else { tri_count };
    let required_bytes = checked_size(out_count, quad_bytes)?;
    if required_bytes > available.len() {
        return Err(BridgeError::BufferTooSmall {
            required: start_byte.saturating_add(required_bytes),
            actual: destination.len(),
        });
    }
    let slice = &mut available[..required_bytes];
    const PARALLEL_TRI_THRESHOLD: usize = 256;
    if use_cull {
        if out_count >= PARALLEL_TRI_THRESHOLD {
            slice
                .par_chunks_exact_mut(quad_bytes)
                .zip(kept_tris.par_iter())
                .for_each(|(out_quad, &(base, i0, i1, i2))| encode_quad(out_quad, base, i0, i1, i2));
        } else {
            for (out_quad, &(base, i0, i1, i2)) in slice.chunks_exact_mut(quad_bytes).zip(&kept_tris) {
                encode_quad(out_quad, base, i0, i1, i2);
            }
        }
        return Ok(out_count);
    }

    if out_count >= PARALLEL_TRI_THRESHOLD {
        slice
            .par_chunks_exact_mut(quad_bytes)
            .enumerate()
            .for_each(|(t, out_quad)| {
                let base = first_index + t * 3;
                let i0 = indices[base] as usize;
                let i1 = indices[base + 1] as usize;
                let i2 = indices[base + 2] as usize;
                if i0 < max_vertex && i1 < max_vertex && i2 < max_vertex {
                    encode_quad(out_quad, base, i0, i1, i2);
                } else {
                    out_quad.fill(0);
                }
            });
    } else {
        for (t, out_quad) in slice.chunks_exact_mut(quad_bytes).enumerate() {
            let base = first_index + t * 3;
            let i0 = indices[base] as usize;
            let i1 = indices[base + 1] as usize;
            let i2 = indices[base + 2] as usize;
            if i0 < max_vertex && i1 < max_vertex && i2 < max_vertex {
                encode_quad(out_quad, base, i0, i1, i2);
            } else {
                out_quad.fill(0);
            }
        }
    }
    Ok(out_count)
}

/// 仅依赖静态 UV 坐标的三角形缓存项（严禁缓存蒙皮后动态切线！）。
#[derive(Clone, Copy, Debug, PartialEq)]
pub(crate) struct StaticTriUvData {
    pub(crate) mid_u: f32,
    pub(crate) mid_v: f32,
    pub(crate) dv1: f32,
    pub(crate) dv2: f32,
    pub(crate) inv_det: f32,
    pub(crate) has_valid_det: bool,
}

#[inline]
pub(super) fn compute_static_tri_uv(uv0: glam::Vec2, uv1: glam::Vec2, uv2: glam::Vec2) -> StaticTriUvData {
    let mid_u = (uv0.x + uv1.x + uv2.x) * (1.0 / 3.0);
    let mid_v = (uv0.y + uv1.y + uv2.y) * (1.0 / 3.0);
    let du1 = uv1.x - uv0.x;
    let dv1 = uv1.y - uv0.y;
    let du2 = uv2.x - uv0.x;
    let dv2 = uv2.y - uv0.y;
    let det = du1 * dv2 - du2 * dv1;
    let has_valid_det = det.abs() > 1e-8;
    let inv_det = if has_valid_det { 1.0 / det } else { 0.0 };
    StaticTriUvData {
        mid_u,
        mid_v,
        dv1,
        dv2,
        inv_det,
        has_valid_det,
    }
}

/// 根据静态 UV 差分与**当前帧动态蒙皮位置/法线**实时计算切线（严禁把切线缓存为静态）。
#[inline]
fn compute_dynamic_tangent_from_uv(
    p0: glam::Vec3,
    p1: glam::Vec3,
    p2: glam::Vec3,
    n0: glam::Vec3,
    uv_data: StaticTriUvData,
) -> (u8, u8, u8) {
    let mut tx_b: i8 = 127;
    let mut ty_b: i8 = 0;
    let mut tz_b: i8 = 0;
    if uv_data.has_valid_det {
        let e1 = p1 - p0;
        let e2 = p2 - p0;
        let inv_det = uv_data.inv_det;
        let tx = (uv_data.dv2 * e1.x - uv_data.dv1 * e2.x) * inv_det;
        let ty = (uv_data.dv2 * e1.y - uv_data.dv1 * e2.y) * inv_det;
        let tz = (uv_data.dv2 * e1.z - uv_data.dv1 * e2.z) * inv_det;
        let t_len_sq = tx * tx + ty * ty + tz * tz;
        if t_len_sq > 1e-12 && t_len_sq.is_finite() {
            let inv_len = 1.0 / t_len_sq.sqrt();
            tx_b = quantize_normal(tx * inv_len);
            ty_b = quantize_normal(ty * inv_len);
            tz_b = quantize_normal(tz * inv_len);
        }
    } else {
        let qnx = quantize_normal(n0.x) as f32 / 127.0;
        let qny = quantize_normal(n0.y) as f32 / 127.0;
        let qnz = quantize_normal(n0.z) as f32 / 127.0;
        let (ax, ay) = if qnx.abs() < 0.9 { (1.0, 0.0) } else { (0.0, 1.0) };
        let tx = ay * qnz;
        let ty = -ax * qnz;
        let tz = ax * qny - ay * qnx;
        let t_len_sq = tx * tx + ty * ty + tz * tz;
        if t_len_sq > 1e-12 && t_len_sq.is_finite() {
            let inv_len = 1.0 / t_len_sq.sqrt();
            tx_b = quantize_normal(tx * inv_len);
            ty_b = quantize_normal(ty * inv_len);
            tz_b = quantize_normal(tz * inv_len);
        }
    }
    (tx_b as u8, ty_b as u8, tz_b as u8)
}
