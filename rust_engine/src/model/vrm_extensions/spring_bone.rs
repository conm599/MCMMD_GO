//! VRM 0.x / 1.0 SpringBone（二级物理骨骼）解析

use gltf::json as gltf_json;
use serde_json::{Map, Value};
use std::collections::{HashMap, HashSet};

use super::json_helpers::{parse_f32_array3, parse_vec3_object};
use super::types::{
    ColliderShape, SpringBoneCollider, SpringBoneColliderGroup, SpringBoneData,
    SpringBoneJoint, SpringBoneSpring,
};

const VRM_TO_PMX_SCALE: f32 = 12.5;

pub(super) fn scale_spring_vec3(v: [f32; 3]) -> [f32; 3] {
    [
        if v[0].is_finite() { v[0] * VRM_TO_PMX_SCALE } else { 0.0 },
        if v[1].is_finite() { v[1] * VRM_TO_PMX_SCALE } else { 0.0 },
        if v[2].is_finite() { v[2] * VRM_TO_PMX_SCALE } else { 0.0 },
    ]
}

pub(super) fn scale_spring_radius(r: f32) -> f32 {
    if r.is_finite() && r > 0.0 {
        r * VRM_TO_PMX_SCALE
    } else {
        0.0
    }
}

pub(super) fn parse_spring_bones_0x(vrm: &Value, json_root: &gltf_json::Root) -> SpringBoneData {
    let mut data = SpringBoneData::default();
    let Some(secondary) = vrm.get("secondaryAnimation") else {
        return data;
    };

    if let Some(groups) = secondary.get("colliderGroups").and_then(Value::as_array) {
        for group_value in groups {
            let node = group_value.get("node").and_then(Value::as_u64).unwrap_or(0) as usize;
            let mut collider_indices = Vec::new();
            if let Some(colliders) = group_value.get("colliders").and_then(Value::as_array) {
                for collider in colliders {
                    let offset = scale_spring_vec3(parse_vec3_object(
                        collider.get("offset"),
                        [0.0, 0.0, 0.0],
                    ));
                    let radius = scale_spring_radius(
                        collider
                            .get("radius")
                            .and_then(Value::as_f64)
                            .unwrap_or(0.0) as f32,
                    );
                    let index = data.colliders.len();
                    data.colliders.push(SpringBoneCollider {
                        node,
                        shape: ColliderShape::Sphere { offset, radius },
                    });
                    collider_indices.push(index);
                }
            }
            data.collider_groups.push(SpringBoneColliderGroup {
                colliders: collider_indices,
            });
        }
    }

    if let Some(bone_groups) = secondary.get("boneGroups").and_then(Value::as_array) {
        let children_map = build_node_children_map(json_root);
        for group in bone_groups {
            let stiffness = group
                .get("stiffiness")
                .or_else(|| group.get("stiffness"))
                .and_then(Value::as_f64)
                .unwrap_or(1.0) as f32;
            let gravity_power = group
                .get("gravityPower")
                .and_then(Value::as_f64)
                .unwrap_or(0.0) as f32;
            let gravity_dir = parse_vec3_object(group.get("gravityDir"), [0.0, -1.0, 0.0]);
            let drag_force = group
                .get("dragForce")
                .and_then(Value::as_f64)
                .unwrap_or(0.5) as f32;
            let hit_radius = scale_spring_radius(
                group
                    .get("hitRadius")
                    .and_then(Value::as_f64)
                    .unwrap_or(0.0) as f32,
            );
            let center = group
                .get("center")
                .and_then(Value::as_i64)
                .and_then(|value| (value >= 0).then_some(value as usize));
            let collider_groups = group
                .get("colliderGroups")
                .and_then(Value::as_array)
                .map(|array| {
                    array
                        .iter()
                        .filter_map(|value| value.as_u64().map(|index| index as usize))
                        .collect::<Vec<_>>()
                })
                .unwrap_or_default();
            let root_bones = group
                .get("bones")
                .and_then(Value::as_array)
                .map(|array| {
                    array
                        .iter()
                        .filter_map(|value| value.as_u64().map(|index| index as usize))
                        .collect::<Vec<_>>()
                })
                .unwrap_or_default();

            for root_node in root_bones {
                let chain = collect_bone_chain(root_node, &children_map);
                if chain.is_empty() {
                    continue;
                }
                let joints = chain
                    .into_iter()
                    .map(|node| SpringBoneJoint {
                        node,
                        hit_radius,
                        stiffness,
                        gravity_power,
                        gravity_dir,
                        drag_force,
                    })
                    .collect::<Vec<_>>();
                data.springs.push(SpringBoneSpring {
                    joints,
                    collider_groups: collider_groups.clone(),
                    center,
                });
            }
        }
    }

    data
}

pub(super) fn parse_spring_bones_1_0(others: &Map<String, Value>) -> SpringBoneData {
    let mut data = SpringBoneData::default();
    let Some(sb) = others.get("VRMC_springBone") else {
        return data;
    };

    if let Some(colliders) = sb.get("colliders").and_then(Value::as_array) {
        for collider in colliders {
            let node = collider.get("node").and_then(Value::as_u64).unwrap_or(0) as usize;
            let shape = if let Some(sphere) = collider.pointer("/shape/sphere") {
                ColliderShape::Sphere {
                    offset: scale_spring_vec3(parse_f32_array3(
                        sphere.get("offset"),
                        [0.0, 0.0, 0.0],
                    )),
                    radius: scale_spring_radius(
                        sphere.get("radius").and_then(Value::as_f64).unwrap_or(0.0) as f32,
                    ),
                }
            } else if let Some(capsule) = collider.pointer("/shape/capsule") {
                ColliderShape::Capsule {
                    offset: scale_spring_vec3(parse_f32_array3(
                        capsule.get("offset"),
                        [0.0, 0.0, 0.0],
                    )),
                    tail: scale_spring_vec3(parse_f32_array3(
                        capsule.get("tail"),
                        [0.0, 0.0, 0.0],
                    )),
                    radius: scale_spring_radius(
                        capsule.get("radius").and_then(Value::as_f64).unwrap_or(0.0) as f32,
                    ),
                }
            } else {
                continue;
            };
            data.colliders.push(SpringBoneCollider { node, shape });
        }
    }

    if let Some(groups) = sb.get("colliderGroups").and_then(Value::as_array) {
        for group in groups {
            let colliders = group
                .get("colliders")
                .and_then(Value::as_array)
                .map(|array| {
                    array
                        .iter()
                        .filter_map(|value| value.as_u64().map(|index| index as usize))
                        .collect::<Vec<_>>()
                })
                .unwrap_or_default();
            data.collider_groups
                .push(SpringBoneColliderGroup { colliders });
        }
    }

    if let Some(springs) = sb.get("springs").and_then(Value::as_array) {
        for spring in springs {
            let center = spring
                .get("center")
                .and_then(Value::as_u64)
                .map(|value| value as usize);
            let collider_groups = spring
                .get("colliderGroups")
                .and_then(Value::as_array)
                .map(|array| {
                    array
                        .iter()
                        .filter_map(|value| value.as_u64().map(|index| index as usize))
                        .collect::<Vec<_>>()
                })
                .unwrap_or_default();
            let joints = spring
                .get("joints")
                .and_then(Value::as_array)
                .map(|array| {
                    array
                        .iter()
                        .filter_map(|joint| {
                            let node = joint.get("node").and_then(Value::as_u64)? as usize;
                            Some(SpringBoneJoint {
                                node,
                                hit_radius: scale_spring_radius(
                                    joint
                                        .get("hitRadius")
                                        .and_then(Value::as_f64)
                                        .unwrap_or(0.0)
                                        as f32,
                                ),
                                stiffness: joint
                                    .get("stiffness")
                                    .and_then(Value::as_f64)
                                    .unwrap_or(1.0)
                                    as f32,
                                gravity_power: joint
                                    .get("gravityPower")
                                    .and_then(Value::as_f64)
                                    .unwrap_or(0.0)
                                    as f32,
                                gravity_dir: parse_f32_array3(
                                    joint.get("gravityDir"),
                                    [0.0, -1.0, 0.0],
                                ),
                                drag_force: joint
                                    .get("dragForce")
                                    .and_then(Value::as_f64)
                                    .unwrap_or(0.5)
                                    as f32,
                            })
                        })
                        .collect::<Vec<_>>()
                })
                .unwrap_or_default();
            if !joints.is_empty() {
                data.springs.push(SpringBoneSpring {
                    joints,
                    collider_groups,
                    center,
                });
            }
        }
    }

    data
}


fn build_node_children_map(json_root: &gltf_json::Root) -> HashMap<usize, Vec<usize>> {
    let mut map = HashMap::new();
    for (index, node) in json_root.nodes.iter().enumerate() {
        if let Some(children) = node.children.as_ref() {
            map.insert(index, children.iter().map(|child| child.value()).collect());
        }
    }
    map
}

fn collect_bone_chain(root: usize, children_map: &HashMap<usize, Vec<usize>>) -> Vec<usize> {
    let mut visited = HashSet::new();
    visited.insert(root);
    let mut chain = vec![root];
    let mut current = root;
    loop {
        let Some(children) = children_map.get(&current) else {
            break;
        };
        let Some(next) = children.first().copied() else {
            break;
        };
        if !visited.insert(next) {
            break;
        }
        chain.push(next);
        current = next;
    }
    chain
}

