//! VRM JSON 字段提取、向量/角度映射解析与节点材质查询工具

use gltf::json as gltf_json;
use serde_json::Value;
use std::collections::HashSet;

use super::types::LookAtRangeMap;

pub(super) fn normalize_expression_name(name: &str) -> String {
    name.trim().to_ascii_lowercase()
}

pub(super) fn extract_vec3_from_props(props: Option<&Value>, key: &str, default: [f32; 3]) -> [f32; 3] {
    props
        .and_then(|value| value.get(key))
        .and_then(Value::as_array)
        .map(|array| {
            [
                array
                    .first()
                    .and_then(Value::as_f64)
                    .unwrap_or(default[0] as f64) as f32,
                array
                    .get(1)
                    .and_then(Value::as_f64)
                    .unwrap_or(default[1] as f64) as f32,
                array
                    .get(2)
                    .and_then(Value::as_f64)
                    .unwrap_or(default[2] as f64) as f32,
            ]
        })
        .unwrap_or(default)
}

pub(super) fn extract_f32_from_props(props: Option<&Value>, key: &str, default: f32) -> f32 {
    props
        .and_then(|value| value.get(key))
        .and_then(Value::as_f64)
        .map(|value| value as f32)
        .unwrap_or(default)
}

pub(super) fn parse_degree_map_0x(value: Option<&Value>) -> LookAtRangeMap {
    let Some(value) = value else {
        return LookAtRangeMap::default();
    };
    LookAtRangeMap {
        input_max_value: value.get("xRange").and_then(Value::as_f64).unwrap_or(90.0) as f32,
        output_scale: value.get("yRange").and_then(Value::as_f64).unwrap_or(1.0) as f32,
    }
}

pub(super) fn parse_degree_map_1_0(value: Option<&Value>) -> LookAtRangeMap {
    let Some(value) = value else {
        return LookAtRangeMap::default();
    };
    LookAtRangeMap {
        input_max_value: value
            .get("inputMaxValue")
            .and_then(Value::as_f64)
            .unwrap_or(90.0) as f32,
        output_scale: value
            .get("outputScale")
            .and_then(Value::as_f64)
            .unwrap_or(1.0) as f32,
    }
}

pub(super) fn parse_vec3_object(value: Option<&Value>, default: [f32; 3]) -> [f32; 3] {
    match value {
        Some(value) => [
            value
                .get("x")
                .and_then(Value::as_f64)
                .unwrap_or(default[0] as f64) as f32,
            value
                .get("y")
                .and_then(Value::as_f64)
                .unwrap_or(default[1] as f64) as f32,
            value
                .get("z")
                .and_then(Value::as_f64)
                .unwrap_or(default[2] as f64) as f32,
        ],
        None => default,
    }
}

pub(super) fn parse_f32_array3(value: Option<&Value>, default: [f32; 3]) -> [f32; 3] {
    value
        .and_then(Value::as_array)
        .map(|array| {
            [
                array
                    .first()
                    .and_then(Value::as_f64)
                    .unwrap_or(default[0] as f64) as f32,
                array
                    .get(1)
                    .and_then(Value::as_f64)
                    .unwrap_or(default[1] as f64) as f32,
                array
                    .get(2)
                    .and_then(Value::as_f64)
                    .unwrap_or(default[2] as f64) as f32,
            ]
        })
        .unwrap_or(default)
}

pub(super) fn material_ids_for_node(json_root: &gltf_json::Root, node_index: usize) -> Vec<usize> {
    let Some(node) = json_root.nodes.get(node_index) else {
        return Vec::new();
    };
    let Some(mesh_index) = node.mesh.as_ref().map(|index| index.value()) else {
        return Vec::new();
    };
    material_ids_for_mesh(json_root, mesh_index)
}

pub(super) fn material_ids_for_mesh(json_root: &gltf_json::Root, mesh_index: usize) -> Vec<usize> {
    let Some(mesh) = json_root.meshes.get(mesh_index) else {
        return Vec::new();
    };
    let mut seen = HashSet::new();
    let mut material_ids = Vec::new();
    for primitive in &mesh.primitives {
        if let Some(material) = primitive.material.as_ref().map(|index| index.value()) {
            if seen.insert(material) {
                material_ids.push(material);
            }
        }
    }
    material_ids
}

