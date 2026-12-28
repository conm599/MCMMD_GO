//! VRM 1.0 扩展解析（Humanoid / Expressions / MToon / FirstPerson / LookAt / NodeConstraints）

use gltf::json as gltf_json;
use serde_json::{Map, Value};
use std::collections::HashMap;

use crate::MmdError;

use super::json_helpers::{
    material_ids_for_node, normalize_expression_name, parse_degree_map_1_0, parse_f32_array3,
};
use super::spring_bone::parse_spring_bones_1_0;
use super::types::{
    ConstraintAxis, ExpressionOverride, FirstPersonConfig, FirstPersonMeshAnnotation,
    FirstPersonType, HumanoidMapping, LookAtConfig, LookAtType, MtoonParams,
    NodeConstraint, NodeConstraintKind, VrmExpressionClip, VrmExpressions,
    VrmExtensions, VrmVersion,
};

pub(super) fn parse_vrm_1_0(
    others: &Map<String, Value>,
    json_root: &gltf_json::Root,
) -> crate::Result<VrmExtensions> {
    let vrmc = others
        .get("VRMC_vrm")
        .ok_or_else(|| MmdError::VrmParse("missing VRMC_vrm extension object".into()))?;

    let humanoid = parse_humanoid_1_0(vrmc)?;
    let expressions = parse_expressions_1_0(vrmc);
    let mtoon_materials = parse_mtoon_1_0(json_root);
    let spring_bones = parse_spring_bones_1_0(others);
    let first_person = parse_first_person_1_0(vrmc, json_root);
    let look_at = parse_look_at_1_0(vrmc);
    let node_constraints = parse_node_constraints_1_0(json_root);

    Ok(VrmExtensions {
        version: VrmVersion::V1_0,
        humanoid,
        expressions,
        mtoon_materials,
        spring_bones,
        first_person,
        look_at,
        node_constraints,
    })
}


fn parse_humanoid_1_0(vrmc: &Value) -> crate::Result<HumanoidMapping> {
    let mut map = HashMap::new();
    if let Some(bones) = vrmc
        .pointer("/humanoid/humanBones")
        .and_then(Value::as_object)
    {
        for (bone_name, bone_data) in bones {
            if let Some(node) = bone_data.get("node").and_then(Value::as_u64) {
                map.insert(node as usize, bone_name.clone());
            }
        }
    }
    Ok(HumanoidMapping { map })
}


fn parse_expressions_1_0(vrmc: &Value) -> VrmExpressions {
    let mut map = HashMap::new();
    if let Some(expressions) = vrmc.get("expressions") {
        parse_expression_group(expressions.get("preset"), &mut map);
        parse_expression_group(expressions.get("custom"), &mut map);
    }
    VrmExpressions { map }
}

pub(super) fn parse_expression_group(group: Option<&Value>, map: &mut HashMap<String, VrmExpressionClip>) {
    let Some(group) = group.and_then(Value::as_object) else {
        return;
    };

    for (name, expr_data) in group {
        let mut clip = VrmExpressionClip {
            is_binary: expr_data
                .get("isBinary")
                .and_then(Value::as_bool)
                .unwrap_or(false),
            override_blink: ExpressionOverride::parse(expr_data.get("overrideBlink")),
            override_look_at: ExpressionOverride::parse(expr_data.get("overrideLookAt")),
            override_mouth: ExpressionOverride::parse(expr_data.get("overrideMouth")),
            ..VrmExpressionClip::default()
        };
        if let Some(binds) = expr_data.get("morphTargetBinds").and_then(Value::as_array) {
            for bind in binds {
                let index = bind.get("index").and_then(Value::as_u64);
                let weight = bind.get("weight").and_then(Value::as_f64);
                if let (Some(index), Some(weight)) = (index, weight) {
                    clip.morph_target_binds
                        .push((index as usize, weight as f32));
                }
            }
        }
        map.insert(normalize_expression_name(name), clip);
    }
}


fn parse_mtoon_1_0(json_root: &gltf_json::Root) -> Vec<Option<MtoonParams>> {
    json_root
        .materials
        .iter()
        .map(|material| {
            let ext = material.extensions.as_ref()?;
            let mtoon = ext.others.get("VRMC_materials_mtoon")?;
            Some(MtoonParams {
                shade_color_factor: parse_f32_array3(
                    mtoon.get("shadeColorFactor"),
                    [0.8, 0.8, 0.8],
                ),
                shading_shift_factor: mtoon
                    .get("shadingShiftFactor")
                    .and_then(Value::as_f64)
                    .unwrap_or(0.0) as f32,
                outline_color_factor: parse_f32_array3(
                    mtoon.get("outlineColorFactor"),
                    [0.0, 0.0, 0.0],
                ),
                outline_width_factor: mtoon
                    .get("outlineWidthFactor")
                    .and_then(Value::as_f64)
                    .unwrap_or(0.002) as f32,
            })
        })
        .collect()
}


pub(super) fn parse_first_person_1_0(vrmc: &Value, json_root: &gltf_json::Root) -> FirstPersonConfig {
    let Some(first_person) = vrmc.get("firstPerson") else {
        return FirstPersonConfig::default();
    };

    let mut config = FirstPersonConfig::default();
    if let Some(annotations) = first_person
        .get("meshAnnotations")
        .and_then(Value::as_array)
    {
        for annotation in annotations {
            let node_index = annotation
                .get("node")
                .and_then(Value::as_u64)
                .map(|value| value as usize);
            let Some(node_index) = node_index else {
                continue;
            };
            let material_ids = material_ids_for_node(json_root, node_index);
            if material_ids.is_empty() {
                continue;
            }
            config.mesh_annotations.push(FirstPersonMeshAnnotation {
                material_ids,
                first_person_type: FirstPersonType::parse(annotation.get("type")),
            });
        }
    }
    config
}


pub(super) fn parse_look_at_1_0(vrmc: &Value) -> Option<LookAtConfig> {
    let look_at = vrmc.get("lookAt")?;
    Some(LookAtConfig {
        offset_from_head_bone: parse_f32_array3(look_at.get("offsetFromHeadBone"), [0.0, 0.0, 0.0]),
        look_at_type: LookAtType::parse(look_at.get("type")),
        range_map_horizontal_inner: parse_degree_map_1_0(look_at.get("rangeMapHorizontalInner")),
        range_map_horizontal_outer: parse_degree_map_1_0(look_at.get("rangeMapHorizontalOuter")),
        range_map_vertical_down: parse_degree_map_1_0(look_at.get("rangeMapVerticalDown")),
        range_map_vertical_up: parse_degree_map_1_0(look_at.get("rangeMapVerticalUp")),
    })
}

pub(super) fn parse_node_constraints_1_0(json_root: &gltf_json::Root) -> Vec<NodeConstraint> {
    json_root
        .nodes
        .iter()
        .enumerate()
        .filter_map(|(target, node)| {
            let ext = node.extensions.as_ref()?;
            let constraint_ext = ext.others.get("VRMC_node_constraint")?;
            parse_single_node_constraint(target, constraint_ext)
        })
        .collect()
}

fn parse_single_node_constraint(target: usize, constraint_ext: &Value) -> Option<NodeConstraint> {
    let constraint = constraint_ext.get("constraint")?;
    if let Some(roll) = constraint.get("roll") {
        let source = roll.get("source")?.as_u64()? as usize;
        return Some(NodeConstraint {
            target,
            kind: NodeConstraintKind::Roll {
                source,
                roll_axis: ConstraintAxis::parse(roll.get("rollAxis")),
                weight: roll.get("weight").and_then(Value::as_f64).unwrap_or(1.0) as f32,
            },
        });
    }
    if let Some(aim) = constraint.get("aim") {
        let source = aim.get("source")?.as_u64()? as usize;
        return Some(NodeConstraint {
            target,
            kind: NodeConstraintKind::Aim {
                source,
                aim_axis: ConstraintAxis::parse(aim.get("aimAxis")),
                weight: aim.get("weight").and_then(Value::as_f64).unwrap_or(1.0) as f32,
            },
        });
    }
    if let Some(rotation) = constraint.get("rotation") {
        let source = rotation.get("source")?.as_u64()? as usize;
        return Some(NodeConstraint {
            target,
            kind: NodeConstraintKind::Rotation {
                source,
                weight: rotation
                    .get("weight")
                    .and_then(Value::as_f64)
                    .unwrap_or(1.0) as f32,
            },
        });
    }
    None
}

