//! 负责将 CPU/GPU 蒙皮数据编码为 Minecraft 1.21.5 可上传的受检缓冲区。

use crate::model::{
    CpuHeadFilter, GpuSkinningDraw, GpuSkinningTopology, MmdModel, SubMesh, IDENTITY_BONE,
    MAX_PALETTE_BONES,
};
use crate::texture::Texture;
use rayon::prelude::*;
use std::sync::Arc;

use super::{BridgeError, BridgeResult};

pub const ABI_VERSION: i32 = 4;
pub const VERTEX_STRIDE: usize = 28;
pub const GPU_VERTEX_STRIDE: usize = 36;
pub const DRAW_COMMAND_STRIDE: usize = 48;
pub const MESH_DESCRIPTION_SIZE: usize = 88;
pub const MATRIX_SIZE: usize = 16 * std::mem::size_of::<f32>();

const MESH_GPU_SKINNING_ACTIVE: u32 = 1 << 0;
const MESH_GPU_SKINNING_SUPPORTED: u32 = 1 << 1;
const DRAW_VISIBLE: u32 = 1 << 0;
const DRAW_DOUBLE_SIDED: u32 = 1 << 1;
const DRAW_TRANSPARENT: u32 = 1 << 2;
const DRAW_OUTLINE: u32 = 1 << 3;
const DRAW_FACE: u32 = 1 << 4;

#[repr(u32)]
#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub enum IndexFormat {
    Short = 2,
    Int = 4,
}

impl IndexFormat {
    pub const fn byte_width(self) -> usize {
        self as usize
    }
}

#[derive(Clone, Copy, Debug, PartialEq)]
pub struct MeshDescription {
    pub vertex_count: usize,
    pub index_count: usize,
    pub draw_count: usize,
    pub vertex_stride: usize,
    pub index_format: IndexFormat,
    pub vertex_revision: u64,
    pub pose_revision: u64,
    pub material_revision: u64,
    pub gpu_skinning_supported: bool,
    pub gpu_skinning_enabled: bool,
    pub palette_entry_count: usize,
}

impl MeshDescription {
    pub fn vertex_bytes(self) -> BridgeResult<usize> {
        checked_size(self.vertex_count, self.vertex_stride)
    }

    pub fn index_bytes(self) -> BridgeResult<usize> {
        checked_size(self.index_count, self.index_format.byte_width())
    }

    pub fn draw_command_bytes(self) -> BridgeResult<usize> {
        checked_size(self.draw_count, DRAW_COMMAND_STRIDE)
    }

    pub fn palette_bytes(self) -> BridgeResult<usize> {
        checked_size(self.palette_entry_count, MATRIX_SIZE)
    }
}

pub fn describe_mesh(model: &MmdModel) -> BridgeResult<MeshDescription> {
    let topology = model.gpu_skinning_topology().ok();
    let gpu_skinning_supported = topology.is_some();
    let gpu_skinning_enabled = model.gpu_skinning_enabled() && gpu_skinning_supported;
    let (vertex_count, index_count, draw_count, vertex_stride, palette_entry_count) =
        if gpu_skinning_enabled {
            let topology = topology
                .ok_or_else(|| BridgeError::InvalidData("GPU 蒙皮已启用但拓扑不可用".to_owned()))?;
            (
                topology.vertices.len(),
                topology.indices.len(),
                topology.draws.len(),
                GPU_VERTEX_STRIDE,
                topology.palette_bones.len(),
            )
        } else {
            let cache = static_render_cache(model);
            if !cache.indices_valid {
                validate_indices(model)?;
            }
            (
                model.vertices.len(),
                // 头部掩码生效时索引缓冲被过滤过，上传长度必须跟着变，
                // 否则 Java 侧会按旧长度重建缓冲并画到越界的索引。
                model.cpu_index_count(),
                model.submeshes.len(),
                VERTEX_STRIDE,
                0,
            )
        };
    Ok(MeshDescription {
        vertex_count,
        index_count,
        draw_count,
        vertex_stride,
        index_format: choose_index_format(vertex_count),
        vertex_revision: if gpu_skinning_enabled {
            model.geometry_revision()
        } else {
            model.render_revision()
        },
        pose_revision: model.pose_revision(),
        material_revision: model.material_revision(),
        gpu_skinning_supported,
        gpu_skinning_enabled,
        palette_entry_count,
    })
}

pub fn copy_mesh_description(model: &MmdModel, destination: &mut [u8]) -> BridgeResult<usize> {
    let description = describe_mesh(model)?;
    let destination = require_direct_destination(Some(destination), MESH_DESCRIPTION_SIZE)?;
    destination[..MESH_DESCRIPTION_SIZE].fill(0);
    put_u32(destination, 0, ABI_VERSION as u32);
    put_u32(destination, 4, checked_u32(description.vertex_count)?);
    put_u32(destination, 8, checked_u32(description.index_count)?);
    put_u32(destination, 12, checked_u32(description.draw_count)?);
    put_u32(destination, 16, checked_u32(description.vertex_stride)?);
    put_u32(destination, 20, description.index_format as u32);
    put_u64(destination, 24, checked_u64(description.vertex_bytes()?)?);
    put_u64(destination, 32, checked_u64(description.index_bytes()?)?);
    put_u64(destination, 40, description.vertex_revision);
    let mut flags = 0_u32;
    if description.gpu_skinning_enabled {
        flags |= MESH_GPU_SKINNING_ACTIVE;
    }
    if description.gpu_skinning_supported {
        flags |= MESH_GPU_SKINNING_SUPPORTED;
    }
    put_u32(destination, 48, flags);
    put_u32(destination, 52, DRAW_COMMAND_STRIDE as u32);
    put_u32(
        destination,
        56,
        checked_u32(description.palette_entry_count)?,
    );
    put_u32(destination, 60, MAX_PALETTE_BONES as u32);
    put_u64(destination, 64, checked_u64(description.palette_bytes()?)?);
    put_u64(destination, 72, description.pose_revision);
    put_u64(destination, 80, description.material_revision);
    Ok(MESH_DESCRIPTION_SIZE)
}

pub fn copy_indices(model: &MmdModel, destination: &mut [u8]) -> BridgeResult<usize> {
    let description = describe_mesh(model)?;
    let byte_count = description.index_bytes()?;
    let destination = require_direct_destination(Some(destination), byte_count)?;
    let topology;
    let indices = if description.gpu_skinning_enabled {
        topology = require_gpu_topology(model)?;
        topology.indices.as_slice()
    } else {
        // CPU 路径：头部掩码生效时写过滤后的索引缓冲；
        // 掩码关闭时直接写原始索引（与改动前逐字节一致）。
        match model.cpu_head_filter() {
            Some(filter) => filter.indices.as_slice(),
            None => model.indices.as_slice(),
        }
    };

    match description.index_format {
        IndexFormat::Short => {
            for (chunk, index) in destination[..byte_count]
                .chunks_exact_mut(IndexFormat::Short.byte_width())
                .zip(indices.iter().copied())
            {
                let index = u16::try_from(index).map_err(|_| {
                    BridgeError::InvalidData(format!("SHORT 索引超出范围: {index}"))
                })?;
                chunk.copy_from_slice(&index.to_le_bytes());
            }
        }
        IndexFormat::Int => {
            for (chunk, index) in destination[..byte_count]
                .chunks_exact_mut(IndexFormat::Int.byte_width())
                .zip(indices.iter().copied())
            {
                chunk.copy_from_slice(&index.to_le_bytes());
            }
        }
    }

    Ok(byte_count)
}

/// CPU 蒙皮顶点数达到该阈值时启用 rayon 并行打包（与 runtime.rs 保持一致）。
const PARALLEL_VERTEX_THRESHOLD: usize = 4_096;

#[inline]
fn encode_cpu_frame_vertex(
    index: usize,
    source: &crate::model::RuntimeVertex,
    update_positions: &[glam::Vec3],
    update_normals: &[glam::Vec3],
    update_uvs: &[glam::Vec2],
    chunk: &mut [u8],
) {
    let position = update_positions.get(index).copied().unwrap_or(source.position);
    let normal = update_normals.get(index).copied().unwrap_or(source.normal);
    let uv = update_uvs.get(index).copied().unwrap_or(source.uv);

    put_f32(chunk, 0, position.x);
    put_f32(chunk, 4, position.y);
    put_f32(chunk, 8, position.z);
    put_f32(chunk, 12, uv.x);
    put_f32(chunk, 16, uv.y);
    chunk[20..24].fill(u8::MAX);
    chunk[24] = quantize_normal(normal.x) as u8;
    chunk[25] = quantize_normal(normal.y) as u8;
    chunk[26] = quantize_normal(normal.z) as u8;
    chunk[27] = 0;
}

fn copy_cpu_frame_vertices_serial(model: &MmdModel, destination: &mut [u8]) {
    let update_positions = model.update_positions.as_slice();
    let update_normals = model.update_normals.as_slice();
    let update_uvs = model.update_uvs.as_slice();
    for (index, (chunk, source)) in destination
        .chunks_exact_mut(VERTEX_STRIDE)
        .zip(model.vertices.iter())
        .enumerate()
    {
        encode_cpu_frame_vertex(index, source, update_positions, update_normals, update_uvs, chunk);
    }
}

fn copy_cpu_frame_vertices_parallel(model: &MmdModel, destination: &mut [u8]) {
    let vertices = model.vertices.as_slice();
    let update_positions = model.update_positions.as_slice();
    let update_normals = model.update_normals.as_slice();
    let update_uvs = model.update_uvs.as_slice();
    destination
        .par_chunks_exact_mut(VERTEX_STRIDE)
        .enumerate()
        .for_each(|(index, chunk)| {
            encode_cpu_frame_vertex(
                index,
                &vertices[index],
                update_positions,
                update_normals,
                update_uvs,
                chunk,
            );
        });
}

pub fn copy_frame_vertices(model: &MmdModel, destination: &mut [u8]) -> BridgeResult<usize> {
    if model.gpu_skinning_enabled() {
        return copy_gpu_frame_vertices(model, destination);
    }
    let vertex_count = model.vertices.len();
    let byte_count = checked_size(vertex_count, VERTEX_STRIDE)?;
    let destination = require_direct_destination(Some(destination), byte_count)?;

    if vertex_count >= PARALLEL_VERTEX_THRESHOLD {
        copy_cpu_frame_vertices_parallel(model, &mut destination[..byte_count]);
    } else {
        copy_cpu_frame_vertices_serial(model, &mut destination[..byte_count]);
    }

    Ok(byte_count)
}

#[inline]
fn encode_gpu_frame_vertex(
    gpu_vertex: &crate::model::GpuSkinningVertex,
    vertices: &[crate::model::RuntimeVertex],
    update_positions: &[glam::Vec3],
    update_uvs: &[glam::Vec2],
    chunk: &mut [u8],
) -> BridgeResult<()> {
    let index = gpu_vertex.source_vertex as usize;
    let source = vertices
        .get(index)
        .ok_or_else(|| BridgeError::InvalidData(format!("GPU 顶点源索引越界: {index}")))?;
    let position = update_positions
        .get(index)
        .copied()
        .unwrap_or(source.position);
    let uv = update_uvs.get(index).copied().unwrap_or(source.uv);

    put_f32(chunk, 0, position.x);
    put_f32(chunk, 4, position.y);
    put_f32(chunk, 8, position.z);
    chunk[12..16].copy_from_slice(&gpu_vertex.weights);
    put_f32(chunk, 16, uv.x);
    put_f32(chunk, 20, uv.y);
    put_u16(chunk, 24, gpu_vertex.local_bones[0]);
    put_u16(chunk, 26, gpu_vertex.local_bones[1]);
    put_u16(chunk, 28, gpu_vertex.local_bones[2]);
    put_u16(chunk, 30, gpu_vertex.local_bones[3]);
    chunk[32] = quantize_normal(source.normal.x) as u8;
    chunk[33] = quantize_normal(source.normal.y) as u8;
    chunk[34] = quantize_normal(source.normal.z) as u8;
    chunk[35] = 0;
    Ok(())
}

fn copy_gpu_frame_vertices_serial(
    model: &MmdModel,
    topology: &GpuSkinningTopology,
    destination: &mut [u8],
) -> BridgeResult<()> {
    let vertices = model.vertices.as_slice();
    let update_positions = model.update_positions.as_slice();
    let update_uvs = model.update_uvs.as_slice();
    for (chunk, gpu_vertex) in destination
        .chunks_exact_mut(GPU_VERTEX_STRIDE)
        .zip(&topology.vertices)
    {
        encode_gpu_frame_vertex(gpu_vertex, vertices, update_positions, update_uvs, chunk)?;
    }
    Ok(())
}

fn copy_gpu_frame_vertices_parallel(
    model: &MmdModel,
    topology: &GpuSkinningTopology,
    destination: &mut [u8],
) -> BridgeResult<()> {
    let vertices = model.vertices.as_slice();
    let update_positions = model.update_positions.as_slice();
    let update_uvs = model.update_uvs.as_slice();
    destination
        .par_chunks_exact_mut(GPU_VERTEX_STRIDE)
        .zip(topology.vertices.par_iter())
        .try_for_each(|(chunk, gpu_vertex)| {
            encode_gpu_frame_vertex(gpu_vertex, vertices, update_positions, update_uvs, chunk)
        })
}

pub fn copy_gpu_frame_vertices(model: &MmdModel, destination: &mut [u8]) -> BridgeResult<usize> {
    let topology = require_gpu_topology(model)?;
    let vertex_count = topology.vertices.len();
    let byte_count = checked_size(vertex_count, GPU_VERTEX_STRIDE)?;
    let destination = require_direct_destination(Some(destination), byte_count)?;

    if vertex_count >= PARALLEL_VERTEX_THRESHOLD {
        copy_gpu_frame_vertices_parallel(model, &topology, &mut destination[..byte_count])?;
    } else {
        copy_gpu_frame_vertices_serial(model, &topology, &mut destination[..byte_count])?;
    }

    Ok(byte_count)
}

/// 将 CPU 蒙皮后的 MMD 三角形并行展开为 Iris 实体管线所需的退化四边形（支持 36B / 56B+）。
/// 返回实际写入的四边形数量（微面剔除启用时可能小于 `index_count / 3`）。
const IRIS_BATCH_CMD_STRIDE: usize = 16;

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
    let write_iris_ext = vertex_stride >= 56;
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

        let verts = [(p0, uv0, n0), (p1, uv1, n1), (p2, uv2, n2), (p2, uv2, n2)];
        for (slot, (p, uv, n)) in verts.iter().enumerate() {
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
            let written_end = if write_iris_ext {
                put_u64(out_quad, off + 36, 0);
                put_f32(out_quad, off + 44, mid_u);
                put_f32(out_quad, off + 48, mid_v);
                out_quad[off + 52] = tan_x;
                out_quad[off + 53] = tan_y;
                out_quad[off + 54] = tan_z;
                out_quad[off + 55] = 127;
                56
            } else {
                36
            };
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
    let write_iris_ext = vertex_stride >= 56;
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

        let verts = [(p0, uv0, n0), (p1, uv1, n1), (p2, uv2, n2), (p2, uv2, n2)];
        for (slot, (p, uv, n)) in verts.iter().enumerate() {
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
            let written_end = if write_iris_ext {
                put_u64(out_quad, off + 36, 0);
                put_f32(out_quad, off + 44, mid_u);
                put_f32(out_quad, off + 48, mid_v);
                out_quad[off + 52] = tan_x;
                out_quad[off + 53] = tan_y;
                out_quad[off + 54] = tan_z;
                out_quad[off + 55] = 127;
                56
            } else {
                36
            };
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

pub fn copy_bone_palette_matrices(model: &MmdModel, destination: &mut [u8]) -> BridgeResult<usize> {
    let description = describe_mesh(model)?;
    if !description.gpu_skinning_enabled {
        return Err(BridgeError::InvalidData(
            "模型未启用 GPU palette 蒙皮".to_owned(),
        ));
    }
    let topology = require_gpu_topology(model)?;
    let byte_count = description.palette_bytes()?;
    let destination = require_direct_destination(Some(destination), byte_count)?;
    let matrices = model.bone_manager.get_skinning_matrices();

    for (entry, bone) in topology.palette_bones.iter().copied().enumerate() {
        let matrix = if bone == IDENTITY_BONE {
            glam::Mat4::IDENTITY
        } else {
            matrices
                .get(bone as usize)
                .copied()
                .unwrap_or(glam::Mat4::IDENTITY)
        };
        let offset = entry * MATRIX_SIZE;
        for (component, value) in matrix.to_cols_array().into_iter().enumerate() {
            put_f32(destination, offset + component * 4, value);
        }
    }

    Ok(byte_count)
}

pub fn copy_draw_commands(model: &MmdModel, destination: &mut [u8]) -> BridgeResult<usize> {
    let byte_count = describe_mesh(model)?.draw_command_bytes()?;
    let destination = require_direct_destination(Some(destination), byte_count)?;
    if model.gpu_skinning_enabled() {
        let topology = require_gpu_topology(model)?;
        let cache = static_render_cache(model);
        for (chunk, draw) in destination[..byte_count]
            .chunks_exact_mut(DRAW_COMMAND_STRIDE)
            .zip(&topology.draws)
        {
            encode_draw_command(model, chunk, DrawSource::Gpu(draw), &cache)?;
        }
    } else {
        // CPU 路径：头部掩码生效时索引缓冲被过滤过，
        // draw command 的 firstIndex/indexCount 必须指向过滤后的区间，
        // 语义与 GPU 路径保持一致（都是相对各自索引缓冲的偏移）。
        let filter = model.cpu_head_filter();
        let cache = static_render_cache(model);
        for (chunk, (submesh_index, submesh)) in destination[..byte_count]
            .chunks_exact_mut(DRAW_COMMAND_STRIDE)
            .zip(model.submeshes.iter().enumerate())
        {
            let source = cpu_draw_source(model, filter, submesh_index, submesh, &cache)?;
            encode_draw_command(model, chunk, source, &cache)?;
        }
    }

    Ok(byte_count)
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
fn compute_static_tri_uv(uv0: glam::Vec2, uv1: glam::Vec2, uv2: glam::Vec2) -> StaticTriUvData {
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

/// 随静态模型几何与材质绑定的只读缓存，避免每帧重复扫索引校验、算质心、匹配轮廓材质和重算静态 UV 差分。
pub(crate) struct StaticRenderCache {
    vertex_count: usize,
    index_count: usize,
    submesh_count: usize,
    material_count: usize,
    indices_valid: bool,
    should_outline: Vec<bool>,
    is_face: Vec<bool>,
    submesh_centers: Vec<[f32; 3]>,
    tri_uv_data: Vec<StaticTriUvData>,
}

fn static_render_cache(model: &MmdModel) -> std::sync::Arc<StaticRenderCache> {
    let key = (
        model.vertices.len(),
        model.indices.len(),
        model.submeshes.len(),
        model.materials.len(),
    );
    {
        let guard = model
            .render_data_cache
            .lock()
            .unwrap_or_else(|p| p.into_inner());
        if let Some(ref cached) = *guard {
            if (
                cached.vertex_count,
                cached.index_count,
                cached.submesh_count,
                cached.material_count,
            ) == key
            {
                return std::sync::Arc::clone(cached);
            }
        }
    }
    let indices_valid = validate_indices(model).is_ok();
    let should_outline: Vec<bool> = (0..model.materials.len())
        .map(|i| compute_should_outline(model, i))
        .collect();
    let is_face: Vec<bool> = (0..model.materials.len())
        .map(|i| compute_is_face(model, i))
        .collect();
    let submesh_centers: Vec<[f32; 3]> = model
        .submeshes
        .iter()
        .map(|sm| {
            let begin = (sm.begin_index as usize).min(model.indices.len());
            let end = begin
                .saturating_add(sm.index_count as usize)
                .min(model.indices.len());
            static_center(model, &model.indices[begin..end])
        })
        .collect();
    let tri_count = model.indices.len() / 3;
    let base_vertices = model.vertices.as_slice();
    let max_vertex = base_vertices.len();
    // 始终从静态 base_vertices 读取 UV，避免首次建缓存时被激活的 UV Morph 永久污染只读缓存
    let tri_uv_data: Vec<StaticTriUvData> = (0..tri_count)
        .map(|t| {
            let base = t * 3;
            let i0 = model.indices[base] as usize;
            let i1 = model.indices[base + 1] as usize;
            let i2 = model.indices[base + 2] as usize;
            if i0 < max_vertex && i1 < max_vertex && i2 < max_vertex {
                compute_static_tri_uv(
                    base_vertices[i0].uv,
                    base_vertices[i1].uv,
                    base_vertices[i2].uv,
                )
            } else {
                compute_static_tri_uv(glam::Vec2::ZERO, glam::Vec2::ZERO, glam::Vec2::ZERO)
            }
        })
        .collect();
    let built = std::sync::Arc::new(StaticRenderCache {
        vertex_count: key.0,
        index_count: key.1,
        submesh_count: key.2,
        material_count: key.3,
        indices_valid,
        should_outline,
        is_face,
        submesh_centers,
        tri_uv_data,
    });
    let mut guard = model
        .render_data_cache
        .lock()
        .unwrap_or_else(|p| p.into_inner());
    *guard = Some(std::sync::Arc::clone(&built));
    built
}

/// CPU 路径的 draw 来源：子网格 + 它在（可能已过滤的）索引缓冲里的实际区间。
fn cpu_draw_source(
    model: &MmdModel,
    filter: Option<&CpuHeadFilter>,
    submesh_index: usize,
    submesh: &SubMesh,
    cache: &StaticRenderCache,
) -> BridgeResult<DrawSource<'static>> {
    let (first_index, index_count, center) = match filter {
        Some(filter) => {
            let (first_index, index_count) =
                filter.ranges.get(submesh_index).copied().unwrap_or((0, 0));
            let center = filter.centers.get(submesh_index).copied().unwrap_or([0.0; 3]);
            (first_index, index_count, center)
        }
        None => {
            let begin = submesh.begin_index as usize;
            let end = begin
                .checked_add(submesh.index_count as usize)
                .ok_or(BridgeError::SizeOverflow)?;
            if end > model.indices.len() {
                return Err(BridgeError::InvalidData(format!(
                    "子网格索引范围越界: {begin}..{end}/{}",
                    model.indices.len()
                )));
            }
            let center = cache
                .submesh_centers
                .get(submesh_index)
                .copied()
                .unwrap_or([0.0; 3]);
            (submesh.begin_index, submesh.index_count, center)
        }
    };

    Ok(DrawSource::Cpu {
        material_id: submesh.material_id,
        first_index,
        index_count,
        center,
    })
}

pub fn copy_texture_pixels(texture: &Texture, destination: &mut [u8]) -> BridgeResult<usize> {
    let expected = checked_size(
        checked_size(texture.width as usize, texture.height as usize)?,
        4,
    )?;
    if texture.data.len() != expected {
        return Err(BridgeError::InvalidData(format!(
            "纹理不是 RGBA8: 需要 {expected} 字节，实际 {} 字节",
            texture.data.len()
        )));
    }
    let destination = require_direct_destination(Some(destination), expected)?;
    destination[..expected].copy_from_slice(&texture.data);
    Ok(expected)
}

pub fn copy_matrix(matrix: glam::Mat4, destination: &mut [u8]) -> BridgeResult<usize> {
    let destination = require_direct_destination(Some(destination), MATRIX_SIZE)?;
    for (index, value) in matrix.to_cols_array().into_iter().enumerate() {
        put_f32(destination, index * std::mem::size_of::<f32>(), value);
    }
    Ok(MATRIX_SIZE)
}

pub(crate) fn require_direct_destination(
    destination: Option<&mut [u8]>,
    required: usize,
) -> BridgeResult<&mut [u8]> {
    let destination = destination.ok_or(BridgeError::NotDirectBuffer)?;
    if destination.len() < required {
        return Err(BridgeError::BufferTooSmall {
            required,
            actual: destination.len(),
        });
    }
    Ok(destination)
}

pub(crate) fn checked_size(count: usize, stride: usize) -> BridgeResult<usize> {
    count.checked_mul(stride).ok_or(BridgeError::SizeOverflow)
}

fn choose_index_format(vertex_count: usize) -> IndexFormat {
    if u16::try_from(vertex_count).is_ok() {
        IndexFormat::Short
    } else {
        IndexFormat::Int
    }
}

fn validate_indices(model: &MmdModel) -> BridgeResult<()> {
    if let Some(index) = model
        .indices
        .iter()
        .copied()
        .find(|index| *index as usize >= model.vertices.len())
    {
        return Err(BridgeError::InvalidData(format!(
            "顶点索引越界: {index}/{}",
            model.vertices.len()
        )));
    }
    Ok(())
}

fn require_gpu_topology(model: &MmdModel) -> BridgeResult<Arc<GpuSkinningTopology>> {
    model
        .gpu_skinning_topology()
        .map_err(|error| BridgeError::InvalidData(error.to_string()))
}

enum DrawSource<'a> {
    /// CPU 路径：子网格在索引缓冲里的实际区间
    /// （头部掩码生效时区间指向过滤后的缓冲，与 GPU 路径语义一致）
    Cpu {
        material_id: i32,
        first_index: u32,
        index_count: u32,
        center: [f32; 3],
    },
    Gpu(&'a GpuSkinningDraw),
}

impl DrawSource<'_> {
    fn material_id(&self) -> i32 {
        match self {
            Self::Cpu { material_id, .. } => *material_id,
            Self::Gpu(draw) => draw.material_id,
        }
    }

    fn first_index(&self) -> u32 {
        match self {
            Self::Cpu { first_index, .. } => *first_index,
            Self::Gpu(draw) => draw.first_index,
        }
    }

    fn index_count(&self) -> u32 {
        match self {
            Self::Cpu { index_count, .. } => *index_count,
            Self::Gpu(draw) => draw.index_count,
        }
    }

    fn palette_range(&self) -> (u32, u32) {
        match self {
            Self::Cpu { .. } => (0, 0),
            Self::Gpu(draw) => (draw.palette_offset, draw.palette_count),
        }
    }

    fn center(&self) -> [f32; 3] {
        match self {
            Self::Gpu(draw) => draw.center,
            Self::Cpu { center, .. } => *center,
        }
    }
}

fn encode_draw_command(
    model: &MmdModel,
    destination: &mut [u8],
    source: DrawSource<'_>,
    cache: &StaticRenderCache,
) -> BridgeResult<()> {
    let material_id = source.material_id();
    let material_index = usize::try_from(material_id)
        .map_err(|_| BridgeError::InvalidData(format!("无效材质索引: {material_id}")))?;
    let material = model
        .materials
        .get(material_index)
        .ok_or_else(|| BridgeError::InvalidData(format!("材质索引越界: {material_index}")))?;
    let diffuse = model
        .morph_manager
        .get_material_morph_result(material_index)
        .map_or(material.diffuse, |morph| {
            material.diffuse * morph.mul.diffuse + morph.add.diffuse
        });
    let alpha = diffuse.w.clamp(0.0, 1.0);
    let mut flags = 0;
    if model.is_material_visible(material_index) && alpha > f32::EPSILON {
        flags |= DRAW_VISIBLE;
    }
    if material.is_double_sided() {
        flags |= DRAW_DOUBLE_SIDED;
    }
    if alpha < 1.0 - f32::EPSILON {
        flags |= DRAW_TRANSPARENT;
    }
    if should_outline(cache, material_index) {
        flags |= DRAW_OUTLINE;
    }
    if is_face(cache, material_index) {
        flags |= DRAW_FACE;
    }
    let center = source.center();
    let (palette_offset, palette_count) = source.palette_range();

    destination.fill(0);
    put_i32(destination, 0, material_id);
    put_u32(destination, 4, source.first_index());
    put_u32(destination, 8, source.index_count());
    put_i32(destination, 12, material.texture_index);
    put_f32(destination, 16, alpha);
    put_u32(destination, 20, flags);
    put_f32(destination, 24, center[0]);
    put_f32(destination, 28, center[1]);
    put_f32(destination, 32, center[2]);
    put_u32(
        destination,
        36,
        pack_rgba8(diffuse.x, diffuse.y, diffuse.z, alpha),
    );
    put_u32(destination, 40, palette_offset);
    put_u32(destination, 44, palette_count);
    Ok(())
}

fn should_outline(cache: &StaticRenderCache, material_index: usize) -> bool {
    cache.should_outline.get(material_index).copied().unwrap_or(false)
}

fn is_face(cache: &StaticRenderCache, material_index: usize) -> bool {
    cache.is_face.get(material_index).copied().unwrap_or(false)
}

fn compute_is_face(model: &MmdModel, material_index: usize) -> bool {
    let Some(material) = model.materials.get(material_index) else {
        return false;
    };
    is_face_material_name(&material.name)
}

/// 轻量脸部材质识别（仅加载建缓存时运行一次），用于二次元 3渲2 柔和阴影与细描边。
fn is_face_material_name(name: &str) -> bool {
    const EXCLUDE_CJK: [&str; 12] = ["髮", "髪", "发", "眼", "目", "眉", "睫", "まつげ", "瞳", "口", "齿", "歯"];
    const EXCLUDE_ASCII: [&[u8]; 10] = [
        b"hair", b"eye", b"brow", b"lash", b"pupil", b"iris", b"mouth", b"tooth", b"teeth", b"lip",
    ];
    if EXCLUDE_CJK.iter().any(|t| name.contains(t)) {
        return false;
    }
    let bytes = name.as_bytes();
    for token in EXCLUDE_ASCII {
        if bytes.len() >= token.len()
            && bytes.windows(token.len()).any(|w| w.eq_ignore_ascii_case(token))
        {
            return false;
        }
    }
    const FACE_CJK: [&str; 6] = ["脸", "顔", "颜", "頬", "ほほ", "鼻"];
    const FACE_ASCII: [&[u8]; 4] = [b"skin_face", b"face", b"head", b"cheek"];
    if FACE_CJK.iter().any(|t| name.contains(t)) {
        return true;
    }
    for token in FACE_ASCII {
        if bytes.len() >= token.len()
            && bytes.windows(token.len()).any(|w| w.eq_ignore_ascii_case(token))
        {
            return true;
        }
    }
    false
}

fn compute_should_outline(model: &MmdModel, material_index: usize) -> bool {
    let Some(material) = model.materials.get(material_index) else {
        return false;
    };
    let texture = usize::try_from(material.texture_index)
        .ok()
        .and_then(|index| model.texture_paths.get(index))
        .map_or("", String::as_str);
    !contains_face_token(&material.name) && !contains_face_token(texture)
}

fn contains_face_token(s: &str) -> bool {
    const ASCII_TOKENS: [&[u8]; 4] = [b"eye", b"mouth", b"pupil", b"iris"];
    const CJK_TOKENS: [&str; 6] = ["眼", "目", "眉", "口", "瞳", "まつげ"];
    if CJK_TOKENS.iter().any(|token| s.contains(token)) {
        return true;
    }
    let bytes = s.as_bytes();
    for token in ASCII_TOKENS {
        if bytes.len() >= token.len()
            && bytes.windows(token.len()).any(|w| w.eq_ignore_ascii_case(token))
        {
            return true;
        }
    }
    false
}

/// 计算一段索引所引用顶点的中心（用于透明排序的距离估算）
fn static_center(model: &MmdModel, indices: &[u32]) -> [f32; 3] {
    let mut sum = [0.0; 3];
    let mut count = 0_u32;
    for vertex_index in indices.iter().copied() {
        let Some(source) = model.vertices.get(vertex_index as usize) else {
            continue;
        };
        sum[0] += source.position.x;
        sum[1] += source.position.y;
        sum[2] += source.position.z;
        count += 1;
    }
    if count == 0 {
        return sum;
    }
    let scale = 1.0 / count as f32;
    [sum[0] * scale, sum[1] * scale, sum[2] * scale]
}

fn quantize_normal(value: f32) -> i8 {
    (value.clamp(-1.0, 1.0) * 127.0).round() as i8
}

fn pack_rgba8(red: f32, green: f32, blue: f32, alpha: f32) -> u32 {
    let channel = |value: f32| (value.clamp(0.0, 1.0) * 255.0).round() as u32;
    channel(red) | (channel(green) << 8) | (channel(blue) << 16) | (channel(alpha) << 24)
}

fn checked_u32(value: usize) -> BridgeResult<u32> {
    u32::try_from(value).map_err(|_| BridgeError::SizeOverflow)
}

fn checked_u64(value: usize) -> BridgeResult<u64> {
    u64::try_from(value).map_err(|_| BridgeError::SizeOverflow)
}

fn put_i32(destination: &mut [u8], offset: usize, value: i32) {
    destination[offset..offset + 4].copy_from_slice(&value.to_le_bytes());
}

fn put_u16(destination: &mut [u8], offset: usize, value: u16) {
    destination[offset..offset + 2].copy_from_slice(&value.to_le_bytes());
}

fn put_u32(destination: &mut [u8], offset: usize, value: u32) {
    destination[offset..offset + 4].copy_from_slice(&value.to_le_bytes());
}

fn put_u64(destination: &mut [u8], offset: usize, value: u64) {
    destination[offset..offset + 8].copy_from_slice(&value.to_le_bytes());
}

fn put_f32(destination: &mut [u8], offset: usize, value: f32) {
    destination[offset..offset + 4].copy_from_slice(&value.to_le_bytes());
}

#[cfg(test)]
mod tests {
    use glam::{Vec2, Vec3, Vec4};

    use crate::model::{MmdMaterial, RuntimeVertex, SubMesh, VertexWeight};

    use super::*;

    #[test]
    fn frame_vertices_should_use_position_tex_color_normal_28_byte_layout() {
        let mut model = model_with_vertices(1);
        model.update_positions[0] = Vec3::new(1.0, 2.0, 3.0);
        model.update_uvs[0] = Vec2::new(0.25, 0.75);
        model.update_normals[0] = Vec3::new(-1.0, 0.0, 1.0);
        let mut output = [0_u8; VERTEX_STRIDE];

        let written = copy_frame_vertices(&model, &mut output).expect("vertex should encode");

        assert_eq!(written, VERTEX_STRIDE);
        assert_eq!(read_f32(&output, 0), 1.0);
        assert_eq!(read_f32(&output, 12), 0.25);
        assert_eq!(&output[20..24], &[255, 255, 255, 255]);
        assert_eq!(&output[24..28], &[129, 0, 127, 0]);
    }

    #[test]
    fn normal_quantization_should_clamp_and_round_to_snorm8() {
        assert_eq!(quantize_normal(-2.0), -127);
        assert_eq!(quantize_normal(-0.5), -64);
        assert_eq!(quantize_normal(0.5), 64);
        assert_eq!(quantize_normal(2.0), 127);
    }

    #[test]
    fn index_format_should_follow_vertex_count() {
        assert_eq!(choose_index_format(u16::MAX as usize), IndexFormat::Short);
        assert_eq!(choose_index_format(u16::MAX as usize + 1), IndexFormat::Int);
    }

    #[test]
    fn copy_indices_should_expand_small_indices_to_short() {
        let mut model = model_with_vertices(3);
        model.indices = vec![0, 2, 1];
        let mut output = [0_u8; 6];

        copy_indices(&model, &mut output).expect("indices should encode");

        assert_eq!(output, [0, 0, 2, 0, 1, 0]);
    }

    #[test]
    fn copy_indices_should_encode_int_when_vertex_count_exceeds_short_range() {
        let mut model = model_with_vertices(u16::MAX as usize + 1);
        model.indices = vec![0, u16::MAX as u32];
        let mut output = [0_u8; 8];

        copy_indices(&model, &mut output).expect("INT indices should encode");

        assert_eq!(&output[0..4], &0_u32.to_le_bytes());
        assert_eq!(&output[4..8], &(u16::MAX as u32).to_le_bytes());
    }

    #[test]
    fn mesh_revision_should_change_after_cpu_skinning() {
        let mut model = model_with_vertices(0);
        let before = describe_mesh(&model)
            .expect("mesh should describe")
            .vertex_revision;

        model.update();

        let after = describe_mesh(&model)
            .expect("mesh should describe")
            .vertex_revision;
        assert_ne!(after, before);
    }

    #[test]
    fn mesh_description_should_publish_stable_abi_layout() {
        let mut model = model_with_vertices(3);
        model.indices = vec![0, 1, 2];
        let mut output = [0_u8; MESH_DESCRIPTION_SIZE];

        copy_mesh_description(&model, &mut output).expect("description should encode");

        assert_eq!(read_u32(&output, 0), ABI_VERSION as u32);
        assert_eq!(read_u32(&output, 4), 3);
        assert_eq!(read_u32(&output, 16), VERTEX_STRIDE as u32);
        assert_eq!(read_u32(&output, 20), IndexFormat::Short as u32);
    }

    #[test]
    fn texture_copy_should_require_rgba8_and_preserve_pixels() {
        let texture = Texture::new(1, 1, vec![1, 2, 3, 4], true);
        let mut output = [0_u8; 4];

        copy_texture_pixels(&texture, &mut output).expect("RGBA8 texture should copy");

        assert_eq!(output, [1, 2, 3, 4]);
    }

    #[test]
    fn texture_copy_should_reject_non_rgba_source() {
        let texture = Texture::new(1, 1, vec![1, 2, 3], false);
        let mut output = [0_u8; 4];

        assert!(matches!(
            copy_texture_pixels(&texture, &mut output),
            Err(BridgeError::InvalidData(_))
        ));
    }

    #[test]
    fn hand_matrix_should_use_column_major_64_byte_layout() {
        let matrix = glam::Mat4::from_translation(Vec3::new(1.0, 2.0, 3.0));
        let mut output = [0_u8; MATRIX_SIZE];

        let written = copy_matrix(matrix, &mut output).expect("matrix should encode");

        assert_eq!(written, MATRIX_SIZE);
        assert_eq!(read_f32(&output, 0), 1.0);
        assert_eq!(read_f32(&output, 48), 1.0);
        assert_eq!(read_f32(&output, 52), 2.0);
        assert_eq!(read_f32(&output, 56), 3.0);
    }

    #[test]
    fn copy_should_reject_small_or_non_direct_destination() {
        let small = &mut [0_u8; 3];

        assert!(matches!(
            require_direct_destination(Some(small), 4),
            Err(BridgeError::BufferTooSmall {
                required: 4,
                actual: 3
            })
        ));
        assert_eq!(
            require_direct_destination(None, 1).expect_err("non-direct buffer should fail"),
            BridgeError::NotDirectBuffer
        );
    }

    #[test]
    fn checked_size_should_reject_multiplication_overflow() {
        assert_eq!(
            checked_size(usize::MAX, 2).expect_err("overflow should fail"),
            BridgeError::SizeOverflow
        );
    }

    #[test]
    fn draw_commands_should_reject_out_of_bounds_submesh() {
        let mut model = model_with_vertices(1);
        model.indices = vec![0];
        model.materials = vec![MmdMaterial::default()];
        model.submeshes = vec![SubMesh::new(1, 1, 0)];
        let mut output = [0_u8; DRAW_COMMAND_STRIDE];

        assert!(matches!(
            copy_draw_commands(&model, &mut output),
            Err(BridgeError::InvalidData(_))
        ));
    }

    #[test]
    fn draw_commands_should_apply_morph_alpha_and_flags() {
        let mut model = model_with_vertices(1);
        model.indices = vec![0];
        let material = MmdMaterial {
            diffuse: Vec4::new(1.0, 1.0, 1.0, 0.5),
            draw_flags: 0x11,
            ..MmdMaterial::default()
        };
        model.materials = vec![material];
        model.submeshes = vec![SubMesh::new(0, 1, 0)];
        model.init_material_visibility();
        let mut output = [0_u8; DRAW_COMMAND_STRIDE];

        copy_draw_commands(&model, &mut output).expect("command should encode");

        assert_eq!(read_f32(&output, 16), 0.5);
        assert_eq!(read_u32(&output, 20), 0b1111);
        assert_eq!(read_u32(&output, 36), 0x80FF_FFFF);
    }

    /// CPU 路径 + 头部掩码：索引缓冲被过滤后，
    /// draw command 的 firstIndex/indexCount 必须指向过滤后的区间。
    #[test]
    fn head_mask_should_rewrite_cpu_indices_and_draw_ranges() {
        let mut model = model_with_head_and_body();
        model.set_first_person_mode(true);

        let description = describe_mesh(&model).expect("mesh should describe");
        assert_eq!(description.index_count, 3);
        assert_eq!(description.draw_count, 2);

        let mut indices = [0_u8; 6];
        let written = copy_indices(&model, &mut indices).expect("indices should encode");
        assert_eq!(written, 6);
        // 只剩身体的 3 个索引（顶点 0/1/2）
        assert_eq!(indices, [0, 0, 1, 0, 2, 0]);

        let mut commands = [0_u8; DRAW_COMMAND_STRIDE * 2];
        copy_draw_commands(&model, &mut commands).expect("commands should encode");
        // 身体子网格：firstIndex=0，indexCount=3
        assert_eq!(read_u32(&commands, 4), 0);
        assert_eq!(read_u32(&commands, 8), 3);
        // 头部子网格：区间被清空（Java 侧遇到 indexCount==0 会跳过）
        assert_eq!(read_u32(&commands, DRAW_COMMAND_STRIDE + 4), 3);
        assert_eq!(read_u32(&commands, DRAW_COMMAND_STRIDE + 8), 0);
    }

    /// 关掉第一人称后，CPU 路径必须回到原始索引与原始区间（逐字节一致）。
    #[test]
    fn disabling_head_mask_should_restore_cpu_geometry() {
        let mut model = model_with_head_and_body();
        model.set_first_person_mode(true);
        model.set_first_person_mode(false);

        let description = describe_mesh(&model).expect("mesh should describe");
        assert_eq!(description.index_count, model.indices.len());

        let mut indices = [0_u8; 12];
        let written = copy_indices(&model, &mut indices).expect("indices should encode");
        assert_eq!(written, 12);
        assert_eq!(indices, [0, 0, 1, 0, 2, 0, 3, 0, 4, 0, 5, 0]);

        let mut commands = [0_u8; DRAW_COMMAND_STRIDE * 2];
        copy_draw_commands(&model, &mut commands).expect("commands should encode");
        assert_eq!(read_u32(&commands, 4), 0);
        assert_eq!(read_u32(&commands, 8), 3);
        assert_eq!(read_u32(&commands, DRAW_COMMAND_STRIDE + 4), 3);
        assert_eq!(read_u32(&commands, DRAW_COMMAND_STRIDE + 8), 3);
    }

    /// 造一个「身体 + 头部」两段的模型：脖子骨骼 Neck 在 Y=10，
    /// 后 3 个顶点（Y=15）属于头部。
    fn model_with_head_and_body() -> MmdModel {
        let vertex = |y: f32| RuntimeVertex {
            position: Vec3::new(0.0, y, 0.0),
            normal: Vec3::Y,
            uv: Vec2::ZERO,
        };
        let mut model = MmdModel::new();
        model.vertices = vec![
            vertex(5.0),
            vertex(5.0),
            vertex(6.0),
            vertex(15.0),
            vertex(15.0),
            vertex(16.0),
        ];
        model.update_positions = model.vertices.iter().map(|v| v.position).collect();
        model.update_normals = model.vertices.iter().map(|v| v.normal).collect();
        model.update_uvs = model.vertices.iter().map(|v| v.uv).collect();
        model.indices = vec![0, 1, 2, 3, 4, 5];
        model.weights = vec![
            VertexWeight::Bdef1 { bone: 0 },
            VertexWeight::Bdef1 { bone: 0 },
            VertexWeight::Bdef1 { bone: 0 },
            VertexWeight::Bdef1 { bone: 1 },
            VertexWeight::Bdef1 { bone: 1 },
            VertexWeight::Bdef1 { bone: 1 },
        ];
        model.materials = vec![MmdMaterial::default(), MmdMaterial::default()];
        model.submeshes = vec![SubMesh::new(0, 3, 0), SubMesh::new(3, 3, 1)];

        let mut root = crate::skeleton::BoneLink::new("root".to_string());
        root.parent_index = -1;
        model.bone_manager.add_bone(root);
        let mut neck = crate::skeleton::BoneLink::new("Neck".to_string());
        neck.initial_position = Vec3::new(0.0, 10.0, 0.0);
        neck.parent_index = 0;
        model.bone_manager.add_bone(neck);
        model.bone_manager.build_hierarchy();

        model.init_material_visibility();
        model.init_head_detection();
        model
    }

    fn model_with_vertices(count: usize) -> MmdModel {
        let vertex = RuntimeVertex {
            position: Vec3::ZERO,
            normal: Vec3::Y,
            uv: Vec2::ZERO,
        };
        let mut model = MmdModel::new();
        model.vertices = vec![vertex; count];
        model.update_positions = vec![Vec3::ZERO; count];
        model.update_normals = vec![Vec3::Y; count];
        model.update_uvs = vec![Vec2::ZERO; count];
        model
    }

    fn read_f32(source: &[u8], offset: usize) -> f32 {
        f32::from_le_bytes(source[offset..offset + 4].try_into().expect("four bytes"))
    }

    fn read_u32(source: &[u8], offset: usize) -> u32 {
        u32::from_le_bytes(source[offset..offset + 4].try_into().expect("four bytes"))
    }

    #[test]
    fn iris_quads_should_match_56_byte_layout_and_degenerate_fourth_vertex() {
        let mut model = model_with_vertices(3);
        model.update_positions = vec![
            Vec3::new(0.0, 0.0, 0.0),
            Vec3::new(1.0, 0.0, 0.0),
            Vec3::new(0.0, 1.0, 0.0),
        ];
        model.vertices[0].uv = Vec2::new(0.0, 0.0);
        model.vertices[1].uv = Vec2::new(1.0, 0.0);
        model.vertices[2].uv = Vec2::new(0.0, 1.0);
        model.update_uvs = vec![
            Vec2::new(0.0, 0.0),
            Vec2::new(1.0, 0.0),
            Vec2::new(0.0, 1.0),
        ];
        model.update_normals = vec![Vec3::Z, Vec3::Z, Vec3::Z];
        model.indices = vec![0, 1, 2];

        let mut buf = vec![0_u8; 4 * 56];
        let written = copy_iris_quads(&model, 0, 3, 0x00F0_0040, 0x000A_0000, 0x0080_FF40_u32 as i32, 0.5, 0.0, 56, 0, &mut buf)
            .expect("iris quads should encode");
        assert_eq!(written, 1);
        // 第 4 顶点 = 第 3 顶点（退化四边形）
        assert_eq!(&buf[2 * 56..3 * 56], &buf[3 * 56..4 * 56]);
        // 材质色 r=0x40, g=0xFF, b=0x80, alpha=0.5 -> 128
        assert_eq!(&buf[12..16], &[0x40, 0xFF, 0x80, 128]);
        assert_eq!(read_f32(&buf, 44), 1.0 / 3.0);
        assert_eq!(read_f32(&buf, 48), 1.0 / 3.0);
        // 切线沿 +X， handedness=127
        assert_eq!(buf[52] as i8, 127);
        assert_eq!(buf[55] as i8, 127);
    }

    #[test]
    fn iris_quads_should_cull_tiny_triangles_and_return_exact_count() {
        let mut model = model_with_vertices(6);
        model.update_positions = vec![
            Vec3::new(0.0, 0.0, 0.0),
            Vec3::new(1.0, 0.0, 0.0),
            Vec3::new(0.0, 1.0, 0.0),
            Vec3::new(0.0, 0.0, 0.0),
            Vec3::new(0.0001, 0.0, 0.0),
            Vec3::new(0.0, 0.0001, 0.0),
        ];
        model.indices = vec![0, 1, 2, 3, 4, 5];

        let mut buf = vec![0_u8; 2 * 4 * 56];
        let written = copy_iris_quads(&model, 0, 6, 0x00F0_00F0, 0, -1, 1.0, 1e-4, 56, 0, &mut buf)
            .expect("culled iris quads should encode");
        assert_eq!(written, 1);
        // 仅保留第一个大三角形
        assert_eq!(read_f32(&buf, 56), 1.0);
    }

    #[test]
    fn iris_quads_should_handle_degenerate_uv_and_stride_36() {
        let mut model = model_with_vertices(3);
        model.update_positions = vec![
            Vec3::new(0.0, 0.0, 0.0),
            Vec3::new(1.0, 0.0, 0.0),
            Vec3::new(0.0, 1.0, 0.0),
        ];
        model.update_uvs = vec![Vec2::ZERO, Vec2::ZERO, Vec2::ZERO];
        model.update_normals = vec![Vec3::Z, Vec3::Z, Vec3::Z];
        model.indices = vec![0, 1, 2];

        let mut buf56 = vec![0_u8; 4 * 56];
        assert_eq!(copy_iris_quads(&model, 0, 3, 0, 0, -1, 1.0, 0.0, 56, 0, &mut buf56).unwrap(), 1);
        let (tx, ty, tz) = (buf56[52] as i8, buf56[53] as i8, buf56[54] as i8);
        assert!(tx != 0 || ty != 0 || tz != 0, "退化 UV 也应生成有效正交切线");

        let mut buf36 = vec![0_u8; 4 * 36];
        assert_eq!(copy_iris_quads(&model, 0, 3, 0, 0, -1, 1.0, 0.0, 36, 0, &mut buf36).unwrap(), 1);
        assert_eq!(&buf36[2 * 36..3 * 36], &buf36[3 * 36..4 * 36]);
    }

    #[test]
    fn iris_quads_should_treat_zero_color_as_white_and_clear_tail_bytes() {
        let mut model = model_with_vertices(3);
        model.update_positions = vec![
            Vec3::new(0.0, 0.0, 0.0),
            Vec3::new(1.0, 0.0, 0.0),
            Vec3::new(0.0, 1.0, 0.0),
        ];
        model.indices = vec![0, 1, 2];

        // 预填 0xAA 模拟复用的脏 staging DirectByteBuffer
        let mut buf64 = vec![0xAA_u8; 4 * 64];
        assert_eq!(copy_iris_quads(&model, 0, 3, 0, 0, 0, 1.0, 0.0, 64, 0, &mut buf64).unwrap(), 1);
        // packed_mat_color == 0 必须与 Java 约定一致回退纯白
        assert_eq!(&buf64[12..16], &[255, 255, 255, 255]);
        // 56..64 尾字节必须被清零
        assert!(buf64[56..64].iter().all(|&b| b == 0));
    }

    #[test]
    fn iris_quads_batch_should_match_single_command_calls_byte_for_byte() {
        let mut model = model_with_vertices(6);
        model.update_positions = vec![
            Vec3::new(0.0, 0.0, 0.0),
            Vec3::new(1.0, 0.0, 0.0),
            Vec3::new(0.0, 1.0, 0.0),
            Vec3::new(2.0, 0.0, 0.0),
            Vec3::new(3.0, 0.0, 0.0),
            Vec3::new(2.0, 1.5, 0.0),
        ];
        model.update_normals = vec![Vec3::Z; 6];
        model.update_uvs = vec![
            glam::Vec2::new(0.0, 0.0),
            glam::Vec2::new(1.0, 0.0),
            glam::Vec2::new(0.0, 1.0),
            glam::Vec2::new(0.1, 0.2),
            glam::Vec2::new(0.9, 0.2),
            glam::Vec2::new(0.1, 0.8),
        ];
        model.indices = vec![0, 1, 2, 3, 4, 5, 0, 2, 3];

        let mut single_buf = vec![0x55_u8; 3 * 4 * 56];
        let mut q = 0;
        q += copy_iris_quads(&model, 0, 3, 0x00F0_0080, 0, 0, 1.0, 0.0, 56, q, &mut single_buf).unwrap();
        q += copy_iris_quads(&model, 3, 6, 0x00F0_0080, 0, 0xFF336699_u32 as i32, 0.5, 0.0, 56, q, &mut single_buf).unwrap();
        assert_eq!(q, 3);

        let mut cmd_meta = vec![0_u8; 2 * IRIS_BATCH_CMD_STRIDE];
        put_u32(&mut cmd_meta, 0, 0);
        put_u32(&mut cmd_meta, 4, 3);
        put_i32(&mut cmd_meta, 8, 0);
        put_f32(&mut cmd_meta, 12, 1.0);
        put_u32(&mut cmd_meta, 16, 3);
        put_u32(&mut cmd_meta, 20, 6);
        put_i32(&mut cmd_meta, 24, 0xFF336699_u32 as i32);
        put_f32(&mut cmd_meta, 28, 0.5);

        let mut batch_buf = vec![0xAA_u8; 3 * 4 * 56];
        let batch_q = copy_iris_quads_batch(
            &model,
            &cmd_meta,
            2,
            0x00F0_0080,
            0,
            56,
            0,
            &mut batch_buf,
        )
        .unwrap();
        assert_eq!(batch_q, 3);
        assert_eq!(batch_buf, single_buf);
    }

    #[test]
    fn face_material_detection_should_match_faces_and_exclude_hair_eyes_mouth() {
        for matched in ["脸", "顔", "颜", "face", "Face_Skin", "skin_face", "head", "cheek"] {
            assert!(is_face_material_name(matched), "expected face match for {matched}");
        }
        for excluded in [
            "hair", "face_hair", "eye", "eyebrow", "eyelash", "mouth", "lip",
            "前髮", "髪", "眼", "目", "眉", "睫", "口", "歯", "body", "skirt",
        ] {
            assert!(!is_face_material_name(excluded), "expected exclusion for {excluded}");
        }
    }

    fn build_varied_vertex_model(count: usize) -> MmdModel {
        let mut model = model_with_vertices(count);
        for i in 0..count {
            let f = i as f32;
            let pos = Vec3::new(
                (f * 0.13).sin() * 10.0,
                (f * 0.29).cos() * 5.0 + f * 0.001,
                (f * 0.07).sin() - 2.0,
            );
            let norm = Vec3::new((f * 0.17).sin() * 1.3, (f * 0.11).cos() * 1.2, (f * 0.23).sin());
            let uv = Vec2::new((i % 97) as f32 / 97.0, (i % 53) as f32 / 53.0);
            model.vertices[i] = RuntimeVertex {
                position: pos,
                normal: norm,
                uv,
            };
            model.update_positions[i] = pos + Vec3::new(0.25, -0.5, 1.0);
            model.update_normals[i] = norm;
            model.update_uvs[i] = uv + Vec2::new(0.01, -0.02);
        }
        model
    }

    #[test]
    fn copy_frame_vertices_serial_and_parallel_should_match_byte_for_byte_at_boundaries() {
        for count in [0_usize, 1, 4095, 4096, 4097] {
            let model = build_varied_vertex_model(count);
            let byte_count = count * VERTEX_STRIDE;

            let mut serial = vec![0xCC_u8; byte_count];
            let mut parallel = vec![0xDD_u8; byte_count];
            let mut dispatch = vec![0xEE_u8; byte_count];

            copy_cpu_frame_vertices_serial(&model, &mut serial);
            copy_cpu_frame_vertices_parallel(&model, &mut parallel);
            let written =
                copy_frame_vertices(&model, &mut dispatch).expect("copy_frame_vertices should succeed");

            assert_eq!(written, byte_count, "count={count}");
            assert_eq!(serial, parallel, "serial vs parallel mismatch for count={count}");
            assert_eq!(dispatch, serial, "dispatch vs serial mismatch for count={count}");
        }
    }

    #[test]
    fn copy_gpu_frame_vertices_serial_and_parallel_should_match_and_check_bounds() {
        for count in [0_usize, 1, 4095, 4096, 4097] {
            let mut model = build_varied_vertex_model(count);
            model.weights = (0..count)
                .map(|i| VertexWeight::Bdef2 {
                    bones: [0, 1],
                    weight: (i % 101) as f32 / 100.0,
                })
                .collect();
            let mut root = crate::skeleton::BoneLink::new("root".to_string());
            root.parent_index = -1;
            let mut child = crate::skeleton::BoneLink::new("child".to_string());
            child.parent_index = 0;
            model.bone_manager.add_bone(root);
            model.bone_manager.add_bone(child);
            model.bone_manager.build_hierarchy();
            model.materials = vec![MmdMaterial::default()];

            let mut indices = Vec::new();
            if count > 0 {
                let mut i = 0_usize;
                while i + 2 < count {
                    indices.push(i as u32);
                    indices.push((i + 1) as u32);
                    indices.push((i + 2) as u32);
                    i += 3;
                }
                if i < count {
                    let a = count.saturating_sub(3) as u32;
                    let b = count.saturating_sub(2) as u32;
                    let c = (count - 1) as u32;
                    indices.extend_from_slice(&[a, b, c]);
                }
            }
            model.submeshes = vec![SubMesh::new(0, indices.len() as u32, 0)];
            model.indices = indices;
            model.init_material_visibility();

            let topology = model
                .gpu_skinning_topology()
                .expect("GPU topology should build");
            let byte_count = topology.vertices.len() * GPU_VERTEX_STRIDE;

            let mut serial = vec![0xCC_u8; byte_count];
            let mut parallel = vec![0xDD_u8; byte_count];
            let mut dispatch = vec![0xEE_u8; byte_count];

            copy_gpu_frame_vertices_serial(&model, &topology, &mut serial)
                .expect("serial GPU copy should succeed");
            copy_gpu_frame_vertices_parallel(&model, &topology, &mut parallel)
                .expect("parallel GPU copy should succeed");
            let written = copy_gpu_frame_vertices(&model, &mut dispatch)
                .expect("dispatch GPU copy should succeed");

            assert_eq!(written, byte_count, "count={count}");
            assert_eq!(serial, parallel, "GPU serial vs parallel mismatch for count={count}");
            assert_eq!(dispatch, serial, "GPU dispatch vs serial mismatch for count={count}");
        }

        // 验证越界 source_vertex 在串行与并行路径下都严格返回 InvalidData
        let model = build_varied_vertex_model(4);
        let bad_vertices = (0..PARALLEL_VERTEX_THRESHOLD)
            .map(|i| crate::model::GpuSkinningVertex {
                source_vertex: if i == PARALLEL_VERTEX_THRESHOLD - 1 {
                    99
                } else {
                    (i % 4) as u32
                },
                local_bones: [0, 0, 0, 0],
                weights: [255, 0, 0, 0],
            })
            .collect();
        let bad_topology = GpuSkinningTopology {
            vertices: bad_vertices,
            indices: Vec::new(),
            palette_bones: Vec::new(),
            draws: Vec::new(),
        };
        let mut buf = vec![0_u8; PARALLEL_VERTEX_THRESHOLD * GPU_VERTEX_STRIDE];
        assert!(matches!(
            copy_gpu_frame_vertices_serial(&model, &bad_topology, &mut buf),
            Err(BridgeError::InvalidData(_))
        ));
        assert!(matches!(
            copy_gpu_frame_vertices_parallel(&model, &bad_topology, &mut buf),
            Err(BridgeError::InvalidData(_))
        ));
    }

    #[test]
    fn static_render_cache_should_cache_static_uv_and_outline_flags() {
        let mut model = model_with_vertices(6);
        model.vertices[0].uv = Vec2::new(0.0, 0.0);
        model.vertices[1].uv = Vec2::new(1.0, 0.0);
        model.vertices[2].uv = Vec2::new(0.0, 1.0);
        model.vertices[3].uv = Vec2::new(0.5, 0.5);
        model.vertices[4].uv = Vec2::new(0.5, 0.5);
        model.vertices[5].uv = Vec2::new(0.5, 0.5);
        model.update_uvs = model.vertices.iter().map(|v| v.uv).collect();
        model.indices = vec![0, 1, 2, 3, 4, 5];

        let mut body_mat = MmdMaterial::default();
        body_mat.name = "body_cloth".to_string();
        let mut eye_mat = MmdMaterial::default();
        eye_mat.name = "left_eye".to_string();
        model.materials = vec![body_mat, eye_mat];
        model.submeshes = vec![SubMesh::new(0, 3, 0), SubMesh::new(3, 3, 1)];

        let cache = static_render_cache(&model);
        assert!(cache.indices_valid);
        assert_eq!(cache.should_outline, vec![true, false]);
        assert_eq!(cache.tri_uv_data.len(), 2);

        let t0 = cache.tri_uv_data[0];
        assert!((t0.mid_u - 1.0 / 3.0).abs() < 1e-6);
        assert!((t0.mid_v - 1.0 / 3.0).abs() < 1e-6);
        assert_eq!(t0.dv1, 0.0);
        assert_eq!(t0.dv2, 1.0);
        assert!(t0.has_valid_det);
        assert!((t0.inv_det - 1.0).abs() < 1e-6);

        let t1 = cache.tri_uv_data[1];
        assert!((t1.mid_u - 0.5).abs() < 1e-6);
        assert!((t1.mid_v - 0.5).abs() < 1e-6);
        assert!(!t1.has_valid_det);
        assert_eq!(t1.inv_det, 0.0);
    }

    #[test]
    fn iris_quads_tangent_must_update_when_dynamic_vertices_move_with_cached_static_uv() {
        let mut model = model_with_vertices(3);
        model.vertices[0].uv = Vec2::new(0.0, 0.0);
        model.vertices[1].uv = Vec2::new(1.0, 0.0);
        model.vertices[2].uv = Vec2::new(0.0, 1.0);
        model.update_uvs = model.vertices.iter().map(|v| v.uv).collect();
        model.indices = vec![0, 1, 2];

        // Frame 1: edge p1-p0 points along +X -> tangent = (+1, 0, 0)
        model.update_positions = vec![
            Vec3::new(0.0, 0.0, 0.0),
            Vec3::new(1.0, 0.0, 0.0),
            Vec3::new(0.0, 1.0, 0.0),
        ];
        model.update_normals = vec![Vec3::Z; 3];

        let mut buf1 = vec![0_u8; 4 * 56];
        let mut cmd_meta = vec![0_u8; IRIS_BATCH_CMD_STRIDE];
        put_u32(&mut cmd_meta, 0, 0);
        put_u32(&mut cmd_meta, 4, 3);
        put_i32(&mut cmd_meta, 8, 0);
        put_f32(&mut cmd_meta, 12, 1.0);
        let mut batch1 = vec![0_u8; 4 * 56];

        assert_eq!(copy_iris_quads(&model, 0, 3, 0, 0, 0, 1.0, 0.0, 56, 0, &mut buf1).unwrap(), 1);
        assert_eq!(copy_iris_quads_batch(&model, &cmd_meta, 1, 0, 0, 56, 0, &mut batch1).unwrap(), 1);
        assert_eq!(buf1, batch1);
        assert_eq!((buf1[52] as i8, buf1[53] as i8, buf1[54] as i8), (127, 0, 0));

        // 确认静态缓存已建立且后续复用同一个 Arc
        let cache_ptr_before = Arc::as_ptr(&static_render_cache(&model));

        // Frame 2: 模拟骨骼蒙皮旋转 90° 绕 Z 轴，edge p1-p0 指向 +Y -> tangent 必须实时更新为 (0, +1, 0)
        model.update_positions = vec![
            Vec3::new(0.0, 0.0, 0.0),
            Vec3::new(0.0, 1.0, 0.0),
            Vec3::new(-1.0, 0.0, 0.0),
        ];

        let mut buf2 = vec![0_u8; 4 * 56];
        let mut batch2 = vec![0_u8; 4 * 56];
        assert_eq!(copy_iris_quads(&model, 0, 3, 0, 0, 0, 1.0, 0.0, 56, 0, &mut buf2).unwrap(), 1);
        assert_eq!(copy_iris_quads_batch(&model, &cmd_meta, 1, 0, 0, 56, 0, &mut batch2).unwrap(), 1);
        assert_eq!(buf2, batch2);

        let cache_ptr_after = Arc::as_ptr(&static_render_cache(&model));
        assert_eq!(cache_ptr_before, cache_ptr_after, "static cache should be reused across frames");
        assert_eq!((buf2[52] as i8, buf2[53] as i8, buf2[54] as i8), (0, 127, 0));
        // 静态 mid_uv 保持一致
        assert_eq!(read_f32(&buf2, 44), 1.0 / 3.0);
        assert_eq!(read_f32(&buf2, 48), 1.0 / 3.0);
    }

    #[test]
    fn iris_quads_should_bypass_static_uv_cache_when_uv_morph_active_or_unaligned() {
        let mut model = model_with_vertices(4);
        model.vertices[0].uv = Vec2::new(0.0, 0.0);
        model.vertices[1].uv = Vec2::new(1.0, 0.0);
        model.vertices[2].uv = Vec2::new(0.0, 1.0);
        model.vertices[3].uv = Vec2::new(1.0, 1.0);
        model.update_uvs = model.vertices.iter().map(|v| v.uv).collect();
        model.update_positions = vec![
            Vec3::new(0.0, 0.0, 0.0),
            Vec3::new(1.0, 0.0, 0.0),
            Vec3::new(0.0, 1.0, 0.0),
            Vec3::new(1.0, 1.0, 0.0),
        ];
        model.indices = vec![0, 1, 2, 3];

        // 预热静态缓存
        let _ = static_render_cache(&model);

        // 1) UV Morph 激活：必须读到更新后的 mid_uv
        model.uv_morph_active = true;
        model.update_uvs[0] = Vec2::new(0.3, 0.6);
        model.update_uvs[1] = Vec2::new(0.3, 0.6);
        model.update_uvs[2] = Vec2::new(0.3, 0.6);
        let mut buf = vec![0_u8; 4 * 56];
        assert_eq!(copy_iris_quads(&model, 0, 3, 0, 0, 0, 1.0, 0.0, 56, 0, &mut buf).unwrap(), 1);
        assert!((read_f32(&buf, 44) - 0.3).abs() < 1e-6);
        assert!((read_f32(&buf, 48) - 0.6).abs() < 1e-6);

        // 2) 非 3 倍数 first_index：不能误用 tri 0 的静态缓存
        model.uv_morph_active = false;
        model.update_uvs = model.vertices.iter().map(|v| v.uv).collect();
        assert_eq!(copy_iris_quads(&model, 1, 3, 0, 0, 0, 1.0, 0.0, 56, 0, &mut buf).unwrap(), 1);
        // indices[1..4] = [1, 2, 3] => u=(1+0+1)/3=2/3, v=(0+1+1)/3=2/3
        assert!((read_f32(&buf, 44) - 2.0 / 3.0).abs() < 1e-6);
        assert!((read_f32(&buf, 48) - 2.0 / 3.0).abs() < 1e-6);
    }

    #[test]
    fn static_render_cache_should_ignore_dynamic_update_uvs_during_first_build() {
        let mut model = model_with_vertices(3);
        model.vertices[0].uv = Vec2::new(0.0, 0.0);
        model.vertices[1].uv = Vec2::new(1.0, 0.0);
        model.vertices[2].uv = Vec2::new(0.0, 1.0);
        model.indices = vec![0, 1, 2];
        model.update_positions = vec![
            Vec3::new(0.0, 0.0, 0.0),
            Vec3::new(1.0, 0.0, 0.0),
            Vec3::new(0.0, 1.0, 0.0),
        ];
        // 首次建缓存时故意模拟 UV Morph 偏移已写入 update_uvs
        model.uv_morph_active = true;
        model.update_uvs = vec![
            Vec2::new(0.9, 0.9),
            Vec2::new(0.95, 0.9),
            Vec2::new(0.9, 0.95),
        ];

        let cache = static_render_cache(&model);
        assert!((cache.tri_uv_data[0].mid_u - 1.0 / 3.0).abs() < 1e-6);
        assert!((cache.tri_uv_data[0].mid_v - 1.0 / 3.0).abs() < 1e-6);

        // Morph 归零后切回静态缓存，必须得到原始 base_vertices UV 的 mid_uv
        model.uv_morph_active = false;
        model.update_uvs = model.vertices.iter().map(|v| v.uv).collect();
        let mut buf = vec![0_u8; 4 * 56];
        assert_eq!(copy_iris_quads(&model, 0, 3, 0, 0, 0, 1.0, 0.0, 56, 0, &mut buf).unwrap(), 1);
        assert!((read_f32(&buf, 44) - 1.0 / 3.0).abs() < 1e-6);
        assert!((read_f32(&buf, 48) - 1.0 / 3.0).abs() < 1e-6);
    }

    #[test]
    fn iris_quads_should_reject_nan_alpha_in_batch_and_cull_nan_area() {
        let mut model = model_with_vertices(3);
        model.vertices[0].uv = Vec2::new(0.0, 0.0);
        model.vertices[1].uv = Vec2::new(1.0, 0.0);
        model.vertices[2].uv = Vec2::new(0.0, 1.0);
        model.update_uvs = model.vertices.iter().map(|v| v.uv).collect();
        model.indices = vec![0, 1, 2];
        model.update_positions = vec![
            Vec3::new(f32::NAN, 0.0, 0.0),
            Vec3::new(1.0, 0.0, 0.0),
            Vec3::new(0.0, 1.0, 0.0),
        ];

        let mut buf = vec![0_u8; 4 * 56];
        // 微面剔除开启时，NaN 面积三角形必须被剔除
        assert_eq!(copy_iris_quads(&model, 0, 3, 0, 0, 0, 1.0, 1e-6, 56, 0, &mut buf).unwrap(), 0);

        // batch 模式遇到 NaN alpha 必须返回错误而非静默写成 0
        let mut cmd_meta = vec![0_u8; 16];
        cmd_meta[0..4].copy_from_slice(&0_i32.to_le_bytes());
        cmd_meta[4..8].copy_from_slice(&3_i32.to_le_bytes());
        cmd_meta[8..12].copy_from_slice(&0_i32.to_le_bytes());
        cmd_meta[12..16].copy_from_slice(&f32::NAN.to_le_bytes());
        assert!(copy_iris_quads_batch(&model, &cmd_meta, 1, 0, 0, 56, 0, &mut buf).is_err());
    }
}
