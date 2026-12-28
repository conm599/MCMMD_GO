//! VRM 0.x 扩展解析（Humanoid / BlendShape / MToon / FirstPerson / LookAt）

use gltf::json as gltf_json;
use serde_json::{Map, Value};
use std::collections::HashMap;

use crate::MmdError;

use super::json_helpers::{
    extract_f32_from_props, extract_vec3_from_props, material_ids_for_mesh,
    normalize_expression_name, parse_degree_map_0x, parse_vec3_object,
};
use super::spring_bone::parse_spring_bones_0x;
use super::types::{
    FirstPersonConfig, FirstPersonMeshAnnotation, FirstPersonType, HumanoidMapping,
    LookAtConfig, LookAtType, MtoonParams, VrmExpressionClip, VrmExpressions,
    VrmExtensions, VrmVersion,
};

pub(super) fn parse_vrm_0x(
    others: &Map<String, Value>,
    json_root: &gltf_json::Root,
) -> crate::Result<VrmExtensions> {
    let vrm = others
        .get("VRM")
        .ok_or_else(|| MmdError::VrmParse("missing VRM extension object".into()))?;

    let humanoid = parse_humanoid_0x(vrm)?;
    let expressions = parse_expressions_0x(vrm);
    let mtoon_materials = parse_mtoon_0x(vrm, json_root.materials.len());
    let spring_bones = parse_spring_bones_0x(vrm, json_root);
    let first_person = parse_first_person_0x(vrm, json_root);
    let look_at = parse_look_at_0x(vrm);

    Ok(VrmExtensions {
        version: VrmVersion::V0x,
        humanoid,
        expressions,
        mtoon_materials,
        spring_bones,
        first_person,
        look_at,
        node_constraints: Vec::new(),
    })
}


fn parse_humanoid_0x(vrm: &Value) -> crate::Result<HumanoidMapping> {
    let mut map = HashMap::new();
    if let Some(bones) = vrm
        .pointer("/humanoid/humanBones")
        .and_then(Value::as_array)
    {
        for bone in bones {
            let name = bone.get("bone").and_then(Value::as_str);
            let node = bone.get("node").and_then(Value::as_u64);
            if let (Some(name), Some(node)) = (name, node) {
                map.insert(node as usize, name.to_string());
            }
        }
    }
    Ok(HumanoidMapping { map })
}


fn parse_expressions_0x(vrm: &Value) -> VrmExpressions {
    let mut map = HashMap::new();
    if let Some(groups) = vrm
        .pointer("/blendShapeMaster/blendShapeGroups")
        .and_then(Value::as_array)
    {
        for group in groups {
            let preset_name = group
                .get("presetName")
                .and_then(Value::as_str)
                .filter(|name| !name.is_empty() && !name.eq_ignore_ascii_case("unknown"));
            let display_name = group.get("name").and_then(Value::as_str);
            let Some(key) = preset_name.or(display_name).map(normalize_expression_name) else {
                continue;
            };
            let mut clip = VrmExpressionClip {
                is_binary: group
                    .get("isBinary")
                    .and_then(Value::as_bool)
                    .unwrap_or(false),
                ..VrmExpressionClip::default()
            };
            if let Some(binds) = group.get("binds").and_then(Value::as_array) {
                for bind in binds {
                    let index = bind.get("index").and_then(Value::as_u64);
                    let weight = bind.get("weight").and_then(Value::as_f64);
                    if let (Some(index), Some(weight)) = (index, weight) {
                        clip.morph_target_binds
                            .push((index as usize, (weight / 100.0) as f32));
                    }
                }
            }
            map.insert(key, clip);
        }
    }
    VrmExpressions { map }
}


fn parse_mtoon_0x(vrm: &Value, material_count: usize) -> Vec<Option<MtoonParams>> {
    let mut result = vec![None; material_count];
    if let Some(props) = vrm.get("materialProperties").and_then(Value::as_array) {
        for (index, prop) in props.iter().enumerate() {
            if index >= material_count {
                break;
            }
            let shader = prop
                .get("shader")
                .and_then(Value::as_str)
                .unwrap_or_default();
            if !shader.contains("MToon") {
                continue;
            }
            let vector_props = prop.get("vectorProperties");
            let float_props = prop.get("floatProperties");
            result[index] = Some(MtoonParams {
                shade_color_factor: extract_vec3_from_props(
                    vector_props,
                    "_ShadeColor",
                    [0.8, 0.8, 0.8],
                ),
                shading_shift_factor: extract_f32_from_props(float_props, "_ShadeShift", 0.0),
                outline_color_factor: extract_vec3_from_props(
                    vector_props,
                    "_OutlineColor",
                    [0.0, 0.0, 0.0],
                ),
                outline_width_factor: extract_f32_from_props(float_props, "_OutlineWidth", 0.002),
            });
        }
    }
    result
}


pub(super) fn parse_first_person_0x(vrm: &Value, json_root: &gltf_json::Root) -> FirstPersonConfig {
    let Some(first_person) = vrm.get("firstPerson") else {
        return FirstPersonConfig::default();
    };

    let mut config = FirstPersonConfig {
        bone: first_person
            .get("firstPersonBone")
            .and_then(Value::as_i64)
            .and_then(|value| (value >= 0).then_some(value as usize)),
        bone_offset: parse_vec3_object(first_person.get("firstPersonBoneOffset"), [0.0, 0.0, 0.0]),
        ..FirstPersonConfig::default()
    };

    if let Some(annotations) = first_person
        .get("meshAnnotations")
        .and_then(Value::as_array)
    {
        for annotation in annotations {
            let mesh_index = annotation
                .get("mesh")
                .and_then(Value::as_u64)
                .map(|value| value as usize);
            let Some(mesh_index) = mesh_index else {
                continue;
            };
            let material_ids = material_ids_for_mesh(json_root, mesh_index);
            if material_ids.is_empty() {
                continue;
            }
            config.mesh_annotations.push(FirstPersonMeshAnnotation {
                material_ids,
                first_person_type: FirstPersonType::parse(annotation.get("firstPersonFlag")),
            });
        }
    }

    config
}


pub(super) fn parse_look_at_0x(vrm: &Value) -> Option<LookAtConfig> {
    let first_person = vrm.get("firstPerson")?;
    Some(LookAtConfig {
        offset_from_head_bone: parse_vec3_object(
            first_person.get("firstPersonBoneOffset"),
            [0.0, 0.0, 0.0],
        ),
        look_at_type: LookAtType::parse(first_person.get("lookAtTypeName")),
        range_map_horizontal_inner: parse_degree_map_0x(first_person.get("lookAtHorizontalInner")),
        range_map_horizontal_outer: parse_degree_map_0x(first_person.get("lookAtHorizontalOuter")),
        range_map_vertical_down: parse_degree_map_0x(first_person.get("lookAtVerticalDown")),
        range_map_vertical_up: parse_degree_map_0x(first_person.get("lookAtVerticalUp")),
    })
}

