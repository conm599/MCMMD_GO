use glam::{Vec2, Vec3, Vec4};

use crate::model::{is_face_material_name, MmdMaterial, RuntimeVertex, SubMesh, VertexWeight};

use super::iris_quads::IRIS_BATCH_CMD_STRIDE;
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
    model.indices = std::sync::Arc::new(vec![0, 2, 1]);
    let mut output = [0_u8; 6];

    copy_indices(&model, &mut output).expect("indices should encode");

    assert_eq!(output, [0, 0, 2, 0, 1, 0]);
}

#[test]
fn copy_indices_should_encode_int_when_vertex_count_exceeds_short_range() {
    let mut model = model_with_vertices(u16::MAX as usize + 1);
    model.indices = std::sync::Arc::new(vec![0, u16::MAX as u32]);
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
    model.indices = std::sync::Arc::new(vec![0, 1, 2]);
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
    model.indices = std::sync::Arc::new(vec![0]);
    model.materials = std::sync::Arc::new(vec![MmdMaterial::default()]);
    model.submeshes = std::sync::Arc::new(vec![SubMesh::new(1, 1, 0)]);
    let mut output = [0_u8; DRAW_COMMAND_STRIDE];

    assert!(matches!(
        copy_draw_commands(&model, &mut output),
        Err(BridgeError::InvalidData(_))
    ));
}

#[test]
fn draw_commands_should_apply_morph_alpha_and_flags() {
    let mut model = model_with_vertices(1);
    model.indices = std::sync::Arc::new(vec![0]);
    let material = MmdMaterial {
        diffuse: Vec4::new(1.0, 1.0, 1.0, 0.5),
        draw_flags: 0x11,
        ..MmdMaterial::default()
    };
    model.materials = std::sync::Arc::new(vec![material]);
    model.submeshes = std::sync::Arc::new(vec![SubMesh::new(0, 1, 0)]);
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
    model.vertices = std::sync::Arc::new(vec![
        vertex(5.0),
        vertex(5.0),
        vertex(6.0),
        vertex(15.0),
        vertex(15.0),
        vertex(16.0),
    ]);
    model.update_positions = model.vertices.iter().map(|v| v.position).collect();
    model.update_normals = model.vertices.iter().map(|v| v.normal).collect();
    model.update_uvs = model.vertices.iter().map(|v| v.uv).collect();
    model.indices = std::sync::Arc::new(vec![0, 1, 2, 3, 4, 5]);
    model.weights = std::sync::Arc::new(vec![
        VertexWeight::Bdef1 { bone: 0 },
        VertexWeight::Bdef1 { bone: 0 },
        VertexWeight::Bdef1 { bone: 0 },
        VertexWeight::Bdef1 { bone: 1 },
        VertexWeight::Bdef1 { bone: 1 },
        VertexWeight::Bdef1 { bone: 1 },
    ]);
    model.materials = std::sync::Arc::new(vec![MmdMaterial::default(), MmdMaterial::default()]);
    model.submeshes = std::sync::Arc::new(vec![SubMesh::new(0, 3, 0), SubMesh::new(3, 3, 1)]);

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
    model.vertices = std::sync::Arc::new(vec![vertex; count]);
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
    std::sync::Arc::make_mut(&mut model.vertices)[0].uv = Vec2::new(0.0, 0.0);
    std::sync::Arc::make_mut(&mut model.vertices)[1].uv = Vec2::new(1.0, 0.0);
    std::sync::Arc::make_mut(&mut model.vertices)[2].uv = Vec2::new(0.0, 1.0);
    model.update_uvs = vec![
        Vec2::new(0.0, 0.0),
        Vec2::new(1.0, 0.0),
        Vec2::new(0.0, 1.0),
    ];
    model.update_normals = vec![Vec3::Z, Vec3::Z, Vec3::Z];
    model.indices = std::sync::Arc::new(vec![0, 1, 2]);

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
    model.indices = std::sync::Arc::new(vec![0, 1, 2, 3, 4, 5]);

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
    model.indices = std::sync::Arc::new(vec![0, 1, 2]);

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
    model.indices = std::sync::Arc::new(vec![0, 1, 2]);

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
    model.indices = std::sync::Arc::new(vec![0, 1, 2, 3, 4, 5, 0, 2, 3]);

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
        std::sync::Arc::make_mut(&mut model.vertices)[i] = RuntimeVertex {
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
        model.weights = std::sync::Arc::new((0..count)
            .map(|i| VertexWeight::Bdef2 {
                bones: [0, 1],
                weight: (i % 101) as f32 / 100.0,
            })
            .collect());
        let mut root = crate::skeleton::BoneLink::new("root".to_string());
        root.parent_index = -1;
        let mut child = crate::skeleton::BoneLink::new("child".to_string());
        child.parent_index = 0;
        model.bone_manager.add_bone(root);
        model.bone_manager.add_bone(child);
        model.bone_manager.build_hierarchy();
        model.materials = std::sync::Arc::new(vec![MmdMaterial::default()]);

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
        model.submeshes = std::sync::Arc::new(vec![SubMesh::new(0, indices.len() as u32, 0)]);
        model.indices = std::sync::Arc::new(indices);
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
    std::sync::Arc::make_mut(&mut model.vertices)[0].uv = Vec2::new(0.0, 0.0);
    std::sync::Arc::make_mut(&mut model.vertices)[1].uv = Vec2::new(1.0, 0.0);
    std::sync::Arc::make_mut(&mut model.vertices)[2].uv = Vec2::new(0.0, 1.0);
    std::sync::Arc::make_mut(&mut model.vertices)[3].uv = Vec2::new(0.5, 0.5);
    std::sync::Arc::make_mut(&mut model.vertices)[4].uv = Vec2::new(0.5, 0.5);
    std::sync::Arc::make_mut(&mut model.vertices)[5].uv = Vec2::new(0.5, 0.5);
    model.update_uvs = model.vertices.iter().map(|v| v.uv).collect();
    model.indices = std::sync::Arc::new(vec![0, 1, 2, 3, 4, 5]);

    let mut body_mat = MmdMaterial::default();
    body_mat.name = "body_cloth".to_string();
    let mut eye_mat = MmdMaterial::default();
    eye_mat.name = "left_eye".to_string();
    model.materials = std::sync::Arc::new(vec![body_mat, eye_mat]);
    model.submeshes = std::sync::Arc::new(vec![SubMesh::new(0, 3, 0), SubMesh::new(3, 3, 1)]);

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
    std::sync::Arc::make_mut(&mut model.vertices)[0].uv = Vec2::new(0.0, 0.0);
    std::sync::Arc::make_mut(&mut model.vertices)[1].uv = Vec2::new(1.0, 0.0);
    std::sync::Arc::make_mut(&mut model.vertices)[2].uv = Vec2::new(0.0, 1.0);
    model.update_uvs = model.vertices.iter().map(|v| v.uv).collect();
    model.indices = std::sync::Arc::new(vec![0, 1, 2]);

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
    std::sync::Arc::make_mut(&mut model.vertices)[0].uv = Vec2::new(0.0, 0.0);
    std::sync::Arc::make_mut(&mut model.vertices)[1].uv = Vec2::new(1.0, 0.0);
    std::sync::Arc::make_mut(&mut model.vertices)[2].uv = Vec2::new(0.0, 1.0);
    std::sync::Arc::make_mut(&mut model.vertices)[3].uv = Vec2::new(1.0, 1.0);
    model.update_uvs = model.vertices.iter().map(|v| v.uv).collect();
    model.update_positions = vec![
        Vec3::new(0.0, 0.0, 0.0),
        Vec3::new(1.0, 0.0, 0.0),
        Vec3::new(0.0, 1.0, 0.0),
        Vec3::new(1.0, 1.0, 0.0),
    ];
    model.indices = std::sync::Arc::new(vec![0, 1, 2, 3]);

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
    std::sync::Arc::make_mut(&mut model.vertices)[0].uv = Vec2::new(0.0, 0.0);
    std::sync::Arc::make_mut(&mut model.vertices)[1].uv = Vec2::new(1.0, 0.0);
    std::sync::Arc::make_mut(&mut model.vertices)[2].uv = Vec2::new(0.0, 1.0);
    model.indices = std::sync::Arc::new(vec![0, 1, 2]);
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
    std::sync::Arc::make_mut(&mut model.vertices)[0].uv = Vec2::new(0.0, 0.0);
    std::sync::Arc::make_mut(&mut model.vertices)[1].uv = Vec2::new(1.0, 0.0);
    std::sync::Arc::make_mut(&mut model.vertices)[2].uv = Vec2::new(0.0, 1.0);
    model.update_uvs = model.vertices.iter().map(|v| v.uv).collect();
    model.indices = std::sync::Arc::new(vec![0, 1, 2]);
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
