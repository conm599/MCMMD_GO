//! 负责将 CPU/GPU 蒙皮数据编码为 Minecraft 1.21.5 可上传的受检缓冲区。

use crate::model::{
    CpuHeadFilter, GpuSkinningDraw, GpuSkinningTopology, MmdModel, SubMesh, IDENTITY_BONE,
    MAX_PALETTE_BONES,
};
use crate::texture::Texture;
use rayon::prelude::*;
use std::sync::Arc;

use super::{BridgeError, BridgeResult};

mod iris_quads;
mod iris_velocity;
#[cfg(test)]
mod tests;

pub use iris_quads::{copy_iris_quads, copy_iris_quads_batch};
pub(crate) use iris_quads::StaticTriUvData;
pub(crate) use iris_velocity::IrisVelocityState;
use iris_quads::compute_static_tri_uv;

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
    pub(super) tri_uv_data: Vec<StaticTriUvData>,
}

pub(super) fn static_render_cache(model: &MmdModel) -> std::sync::Arc<StaticRenderCache> {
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
    crate::model::is_face_material_name(&material.name)
}

fn compute_should_outline(model: &MmdModel, material_index: usize) -> bool {
    let Some(material) = model.materials.get(material_index) else {
        return false;
    };
    let texture = usize::try_from(material.texture_index)
        .ok()
        .and_then(|index| model.texture_paths.get(index))
        .map_or("", String::as_str);
    crate::model::material_should_outline(&material.name, texture)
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

pub(super) fn quantize_normal(value: f32) -> i8 {
    (value.clamp(-1.0, 1.0) * 127.0).round() as i8
}

fn pack_rgba8(red: f32, green: f32, blue: f32, alpha: f32) -> u32 {
    crate::model::pack_material_rgba8(red, green, blue, alpha)
}

fn checked_u32(value: usize) -> BridgeResult<u32> {
    u32::try_from(value).map_err(|_| BridgeError::SizeOverflow)
}

fn checked_u64(value: usize) -> BridgeResult<u64> {
    u64::try_from(value).map_err(|_| BridgeError::SizeOverflow)
}

pub(super) fn put_i32(destination: &mut [u8], offset: usize, value: i32) {
    destination[offset..offset + 4].copy_from_slice(&value.to_le_bytes());
}

pub(super) fn put_u16(destination: &mut [u8], offset: usize, value: u16) {
    destination[offset..offset + 2].copy_from_slice(&value.to_le_bytes());
}

fn put_u32(destination: &mut [u8], offset: usize, value: u32) {
    destination[offset..offset + 4].copy_from_slice(&value.to_le_bytes());
}

pub(super) fn put_u64(destination: &mut [u8], offset: usize, value: u64) {
    destination[offset..offset + 8].copy_from_slice(&value.to_le_bytes());
}

pub(super) fn put_f32(destination: &mut [u8], offset: usize, value: f32) {
    destination[offset..offset + 4].copy_from_slice(&value.to_le_bytes());
}
