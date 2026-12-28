//! VRM 模型加载入口

use glam::{Vec2, Vec3};
use rayon::prelude::*;
use std::collections::HashMap;
use std::io::BufWriter;
use std::path::Path;

use super::runtime::MmdModel;
use super::{vrm_extensions, vrm_material, vrm_mesh, vrm_morph, vrm_skeleton};
use crate::{MmdError, Result};

pub struct LoadedVrmModel {
    pub model: MmdModel,
    pub extensions: vrm_extensions::VrmExtensions,
}

fn remap_extensions_to_runtime_bones(
    mut extensions: vrm_extensions::VrmExtensions,
    skin: &gltf::Skin,
) -> vrm_extensions::VrmExtensions {
    let node_to_bone: HashMap<usize, usize> = skin
        .joints()
        .enumerate()
        .map(|(joint_index, node)| (node.index(), joint_index + vrm_skeleton::VIRTUAL_BONE_COUNT))
        .collect();

    extensions.first_person.bone = extensions
        .first_person
        .bone
        .and_then(|node_index| node_to_bone.get(&node_index).copied());

    extensions.node_constraints = extensions
        .node_constraints
        .into_iter()
        .filter_map(|constraint| {
            let target = node_to_bone.get(&constraint.target).copied();
            let source = match &constraint.kind {
                vrm_extensions::NodeConstraintKind::Roll { source, .. }
                | vrm_extensions::NodeConstraintKind::Aim { source, .. }
                | vrm_extensions::NodeConstraintKind::Rotation { source, .. } => {
                    node_to_bone.get(source).copied()
                }
            };

            match (target, source) {
                (Some(target), Some(source)) => Some(vrm_extensions::NodeConstraint {
                    target,
                    kind: match constraint.kind {
                        vrm_extensions::NodeConstraintKind::Roll {
                            roll_axis, weight, ..
                        } => vrm_extensions::NodeConstraintKind::Roll {
                            source,
                            roll_axis,
                            weight,
                        },
                        vrm_extensions::NodeConstraintKind::Aim {
                            aim_axis, weight, ..
                        } => vrm_extensions::NodeConstraintKind::Aim {
                            source,
                            aim_axis,
                            weight,
                        },
                        vrm_extensions::NodeConstraintKind::Rotation { weight, .. } => {
                            vrm_extensions::NodeConstraintKind::Rotation { source, weight }
                        }
                    },
                }),
                _ => {
                    log::warn!(
                        "VRM constraint dropped because source/target node is not part of the skin"
                    );
                    None
                }
            }
        })
        .collect();

    let mut old_to_new_collider = HashMap::new();
    let mut remapped_colliders = Vec::new();
    for (old_index, collider) in extensions.spring_bones.colliders.into_iter().enumerate() {
        if let Some(node) = node_to_bone.get(&collider.node).copied() {
            old_to_new_collider.insert(old_index, remapped_colliders.len());
            remapped_colliders.push(vrm_extensions::SpringBoneCollider { node, ..collider });
        } else {
            log::warn!(
                "VRM spring-bone collider dropped because collider node is not part of the skin"
            );
        }
    }

    let remapped_groups = extensions
        .spring_bones
        .collider_groups
        .into_iter()
        .map(|group| vrm_extensions::SpringBoneColliderGroup {
            colliders: group
                .colliders
                .into_iter()
                .filter_map(|index| old_to_new_collider.get(&index).copied())
                .collect(),
        })
        .collect::<Vec<_>>();

    let remapped_springs = extensions
        .spring_bones
        .springs
        .into_iter()
        .filter_map(|spring| {
            let joints = spring
                .joints
                .into_iter()
                .filter_map(|joint| {
                    node_to_bone
                        .get(&joint.node)
                        .copied()
                        .map(|node| vrm_extensions::SpringBoneJoint { node, ..joint })
                })
                .collect::<Vec<_>>();

            if joints.is_empty() {
                log::warn!(
                    "VRM spring-bone chain dropped because no joints could be mapped onto the skin"
                );
                return None;
            }

            Some(vrm_extensions::SpringBoneSpring {
                joints,
                collider_groups: spring
                    .collider_groups
                    .into_iter()
                    .filter(|index| *index < remapped_groups.len())
                    .collect(),
                center: spring
                    .center
                    .and_then(|center| node_to_bone.get(&center).copied()),
            })
        })
        .collect();

    extensions.spring_bones = vrm_extensions::SpringBoneData {
        springs: remapped_springs,
        colliders: remapped_colliders,
        collider_groups: remapped_groups,
    };

    extensions
}

static VRM_TEX_BATCH_COUNTER: std::sync::atomic::AtomicU64 =
    std::sync::atomic::AtomicU64::new(1);

/// 将单张已解码图片以快速 PNG 压缩写入临时文件（保持像素无损且契约不变）
fn write_temp_png(
    full_path: &Path,
    img_data: &gltf::image::Data,
) -> std::result::Result<(), Box<dyn std::error::Error + Send + Sync>> {
    use image::codecs::png::{CompressionType, FilterType, PngEncoder};
    use image::ImageEncoder;

    let color_type = match img_data.format {
        gltf::image::Format::R8G8B8 => image::ColorType::Rgb8,
        gltf::image::Format::R8G8B8A8 => image::ColorType::Rgba8,
        gltf::image::Format::R8 => image::ColorType::L8,
        gltf::image::Format::R8G8 => image::ColorType::La8,
        _ => {
            return Err(format!("不支持的图片格式: {:?}", img_data.format).into());
        }
    };
    let file = std::fs::File::create(full_path)?;
    let writer = BufWriter::with_capacity(64 * 1024, file);
    let encoder = PngEncoder::new_with_quality(writer, CompressionType::Fast, FilterType::NoFilter);
    encoder.write_image(
        &img_data.pixels,
        img_data.width,
        img_data.height,
        color_type.into(),
    )?;
    Ok(())
}

/// 从 gltf::import 已解码的图片数据写入 PNG 临时文件，返回绝对路径与待清理路径列表。
/// 多张纹理时通过 rayon 并行导出，同时严格保持 `paths` 与 `images` 下标一一对应，
/// 避免破坏 Java 侧按路径读取贴图文件的外部契约。
fn extract_textures(
    model_dir: &Path,
    images: &[gltf::image::Data],
) -> (Vec<String>, Vec<std::path::PathBuf>) {
    let batch_id = VRM_TEX_BATCH_COUNTER.fetch_add(1, std::sync::atomic::Ordering::Relaxed);
    let pid = std::process::id();

    let encode_one = |(i, img_data): (usize, &gltf::image::Data)| -> (String, Option<std::path::PathBuf>) {
        let filename = format!(".vrm_tex_{}_{}_{}.png", pid, batch_id, i);
        let full_path = model_dir.join(&filename);
        match write_temp_png(&full_path, img_data) {
            Ok(()) => {
                log::debug!(
                    "纹理提取: {} ({}x{})",
                    filename,
                    img_data.width,
                    img_data.height
                );
                let normalized = full_path.to_string_lossy().replace('\\', "/");
                (normalized, Some(full_path))
            }
            Err(e) => {
                log::warn!("纹理写入失败 {}: {}", filename, e);
                (String::new(), None)
            }
        }
    };

    let results: Vec<(String, Option<std::path::PathBuf>)> = if images.len() > 1 {
        images.par_iter().enumerate().map(encode_one).collect()
    } else {
        images.iter().enumerate().map(encode_one).collect()
    };

    let mut paths = Vec::with_capacity(results.len());
    let mut temp_files = Vec::with_capacity(results.len());
    for (path, temp_file) in results {
        paths.push(path);
        if let Some(file) = temp_file {
            temp_files.push(file);
        }
    }

    (paths, temp_files)
}

/// 加载 VRM 模型，转换为 MmdModel 复用现有渲染管线
pub fn load_vrm<P: AsRef<Path>>(path: P) -> Result<MmdModel> {
    load_vrm_with_extensions(path).map(|loaded| loaded.model)
}

/// Loads a VRM model and returns both the runtime model and parsed VRM metadata.
pub fn load_vrm_with_extensions<P: AsRef<Path>>(path: P) -> Result<LoadedVrmModel> {
    let path = path.as_ref();
    let model_dir = path.parent().unwrap_or_else(|| Path::new("."));

    let (document, buffers, images) =
        gltf::import(path).map_err(|e| MmdError::VrmParse(format!("glTF 加载失败: {}", e)))?;

    let vrm_ext = vrm_extensions::parse_vrm_extensions(&document)?;
    let mut mesh = vrm_mesh::merge_meshes(&document, &buffers)?;

    // VRM 使用米为单位，PMX 使用 1 单位 ≈ 0.08 米，需要缩放到 PMX 单位空间
    const VRM_TO_PMX_SCALE: f32 = 12.5;
    for v in &mut mesh.vertices {
        v.position *= VRM_TO_PMX_SCALE;
    }
    for target in &mut mesh.morph_targets {
        for offset in &mut target.position_offsets {
            *offset *= VRM_TO_PMX_SCALE;
        }
    }

    let skin = document
        .skins()
        .next()
        .ok_or_else(|| MmdError::VrmParse("VRM 缺少 skin 数据".into()))?;
    let bone_manager = vrm_skeleton::build_skeleton(&document, &skin, &buffers, &vrm_ext.humanoid)?;
    let vrm_ext = remap_extensions_to_runtime_bones(vrm_ext, &skin);

    let (materials, _placeholder_paths) = vrm_material::convert_materials(&document, &vrm_ext);

    let (texture_paths, temp_texture_files) = extract_textures(model_dir, &images);

    let morph_manager = vrm_morph::convert_morph_targets(
        &mesh.morph_targets,
        &vrm_ext.expressions,
        mesh.vertices.len(),
        materials.len(),
    );

    let name = path
        .file_stem()
        .and_then(|s| s.to_str())
        .unwrap_or("vrm_model")
        .to_string();

    let update_positions: Vec<Vec3> = mesh.vertices.iter().map(|v| v.position).collect();
    let update_normals: Vec<Vec3> = mesh.vertices.iter().map(|v| v.normal).collect();
    let update_uvs: Vec<Vec2> = mesh.vertices.iter().map(|v| v.uv).collect();

    let mut model = MmdModel::new();
    model.name = name;
    model.set_vrm(true);
    model.vertices = std::sync::Arc::new(mesh.vertices);
    model.indices = std::sync::Arc::new(mesh.indices);
    model.weights = std::sync::Arc::new(mesh.weights);
    model.materials = std::sync::Arc::new(materials);
    model.submeshes = std::sync::Arc::new(mesh.submeshes);
    model.texture_paths = std::sync::Arc::new(texture_paths);
    model.temp_texture_files = temp_texture_files;
    model.rigid_bodies = std::sync::Arc::new(Vec::new());
    model.joints = std::sync::Arc::new(Vec::new());
    model.update_positions = update_positions;
    model.update_normals = update_normals;
    model.update_uvs = update_uvs;
    model.bone_manager = bone_manager;
    model.morph_manager = morph_manager;

    model
        .morph_manager
        .set_material_count(model.materials.len());
    model.morph_manager.set_vertex_count(model.vertices.len());
    model.init_material_visibility();
    model.initialize_animation();
    model.tick_animation(0.0);
    model.initialize_vrm_runtime(vrm_ext.clone());

    log::info!(
        "VRM 加载完成: {} (顶点:{}, 面:{}, 材质:{}, 骨骼:{}, 纹理:{})",
        model.name,
        model.vertex_count(),
        model.index_count() / 3,
        model.material_count(),
        model.bone_manager.bone_count(),
        model.texture_paths.len(),
    );

    Ok(LoadedVrmModel {
        model,
        extensions: vrm_ext,
    })
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::time::{SystemTime, UNIX_EPOCH};

    fn unique_temp_dir(tag: &str) -> std::path::PathBuf {
        let nanos = SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .unwrap()
            .as_nanos();
        let dir = std::env::temp_dir().join(format!("mmd_vrm_tex_test_{}_{}_{}", tag, std::process::id(), nanos));
        std::fs::create_dir_all(&dir).expect("create temp dir");
        dir
    }

    #[test]
    fn extract_textures_parallel_should_preserve_indices_pixels_and_error_isolation() {
        let dir = unique_temp_dir("parallel");
        let rgba_pixels = vec![
            255, 0, 0, 255,
            0, 255, 0, 128,
            0, 0, 255, 255,
            255, 255, 0, 0,
        ];
        let rgb_pixels = vec![
            10, 20, 30,
            40, 50, 60,
            70, 80, 90,
            100, 110, 120,
        ];
        let l8_pixels = vec![0, 64, 128, 255];
        let la8_pixels = vec![10, 255, 200, 128, 50, 0, 255, 255];

        let images = vec![
            gltf::image::Data {
                pixels: rgba_pixels.clone(),
                format: gltf::image::Format::R8G8B8A8,
                width: 2,
                height: 2,
            },
            // 不支持格式：必须占空位且不进入 temp_texture_files
            gltf::image::Data {
                pixels: vec![0; 8],
                format: gltf::image::Format::R16,
                width: 2,
                height: 2,
            },
            gltf::image::Data {
                pixels: rgb_pixels.clone(),
                format: gltf::image::Format::R8G8B8,
                width: 2,
                height: 2,
            },
            gltf::image::Data {
                pixels: l8_pixels.clone(),
                format: gltf::image::Format::R8,
                width: 2,
                height: 2,
            },
            gltf::image::Data {
                pixels: la8_pixels.clone(),
                format: gltf::image::Format::R8G8,
                width: 2,
                height: 2,
            },
        ];

        let (paths, temp_files) = extract_textures(&dir, &images);
        assert_eq!(paths.len(), 5);
        assert_eq!(temp_files.len(), 4);
        assert!(paths[1].is_empty(), "unsupported format must keep empty slot");
        for &idx in &[0_usize, 2, 3, 4] {
            assert!(!paths[idx].is_empty());
            assert!(!paths[idx].contains('\\'), "path should use forward slashes");
            assert!(Path::new(&paths[idx]).exists());
        }

        // 解码写出的 PNG，确认无损一致
        assert_eq!(image::open(&paths[0]).unwrap().to_rgba8().into_raw(), rgba_pixels);
        assert_eq!(image::open(&paths[2]).unwrap().to_rgb8().into_raw(), rgb_pixels);
        assert_eq!(image::open(&paths[3]).unwrap().to_luma8().into_raw(), l8_pixels);
        assert_eq!(image::open(&paths[4]).unwrap().to_luma_alpha8().into_raw(), la8_pixels);

        // 清理临时目录
        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn extract_textures_single_image_serial_path_should_roundtrip_losslessly() {
        let dir = unique_temp_dir("single");
        let pixels = vec![12, 34, 56, 200];
        let images = vec![gltf::image::Data {
            pixels: pixels.clone(),
            format: gltf::image::Format::R8G8B8A8,
            width: 1,
            height: 1,
        }];

        let (paths, temp_files) = extract_textures(&dir, &images);
        assert_eq!(paths.len(), 1);
        assert_eq!(temp_files.len(), 1);
        assert_eq!(image::open(&paths[0]).unwrap().to_rgba8().into_raw(), pixels);

        let _ = std::fs::remove_dir_all(&dir);
    }
}
