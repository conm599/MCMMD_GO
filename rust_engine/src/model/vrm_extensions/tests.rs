use super::spring_bone::*;
use super::types::*;
use super::vrm0::*;
use super::vrm1::*;
use gltf::json as gltf_json;
use serde_json::{json, Map};
use std::collections::HashMap;

fn test_root() -> gltf_json::Root {
    serde_json::from_value(json!({
        "asset": { "version": "2.0" },
        "nodes": [
            { "mesh": 0 },
            { "mesh": 1 }
        ],
        "meshes": [
            { "primitives": [{ "attributes": {}, "material": 0 }, { "attributes": {}, "material": 1 }] },
            { "primitives": [{ "attributes": {}, "material": 2 }] }
        ],
        "materials": [{}, {}, {}]
    }))
    .expect("valid glTF json root")
}

#[test]
fn parse_first_person_0x_should_map_mesh_annotations_to_materials() {
    let root = test_root();
    let vrm = json!({
        "firstPerson": {
            "firstPersonBone": 5,
            "firstPersonBoneOffset": { "x": 0.1, "y": 0.2, "z": 0.3 },
            "meshAnnotations": [
                { "mesh": 0, "firstPersonFlag": "ThirdPersonOnly" },
                { "mesh": 1, "firstPersonFlag": "FirstPersonOnly" }
            ]
        }
    });

    let config = parse_first_person_0x(&vrm, &root);

    assert_eq!(config.bone, Some(5));
    assert_eq!(config.bone_offset, [0.1, 0.2, 0.3]);
    assert_eq!(config.mesh_annotations.len(), 2);
    assert_eq!(config.mesh_annotations[0].material_ids, vec![0, 1]);
    assert_eq!(
        config.mesh_annotations[0].first_person_type,
        FirstPersonType::ThirdPersonOnly
    );
    assert_eq!(config.mesh_annotations[1].material_ids, vec![2]);
    assert_eq!(
        config.mesh_annotations[1].first_person_type,
        FirstPersonType::FirstPersonOnly
    );
}

#[test]
fn parse_first_person_1_0_should_map_node_annotations_to_materials() {
    let root = test_root();
    let vrmc = json!({
        "firstPerson": {
            "meshAnnotations": [
                { "node": 1, "type": "firstPersonOnly" }
            ]
        }
    });

    let config = parse_first_person_1_0(&vrmc, &root);

    assert_eq!(config.mesh_annotations.len(), 1);
    assert_eq!(config.mesh_annotations[0].material_ids, vec![2]);
    assert_eq!(
        config.mesh_annotations[0].first_person_type,
        FirstPersonType::FirstPersonOnly
    );
}

#[test]
fn parse_look_at_configs_should_capture_linear_ranges() {
    let vrm = json!({
        "firstPerson": {
            "firstPersonBoneOffset": { "x": 0.0, "y": 1.0, "z": 2.0 },
            "lookAtTypeName": "Expression",
            "lookAtHorizontalOuter": { "xRange": 45.0, "yRange": 0.7 }
        }
    });
    let vrmc = json!({
        "lookAt": {
            "offsetFromHeadBone": [0.0, 0.4, 0.1],
            "type": "bone",
            "rangeMapHorizontalOuter": { "inputMaxValue": 35.0, "outputScale": 22.0 }
        }
    });

    let v0 = parse_look_at_0x(&vrm).expect("0.x look-at");
    let v1 = parse_look_at_1_0(&vrmc).expect("1.0 look-at");

    assert_eq!(v0.look_at_type, LookAtType::Expression);
    assert_eq!(v0.offset_from_head_bone, [0.0, 1.0, 2.0]);
    assert_eq!(v0.range_map_horizontal_outer.input_max_value, 45.0);
    assert_eq!(v0.range_map_horizontal_outer.output_scale, 0.7);

    assert_eq!(v1.look_at_type, LookAtType::Bone);
    assert_eq!(v1.offset_from_head_bone, [0.0, 0.4, 0.1]);
    assert_eq!(v1.range_map_horizontal_outer.input_max_value, 35.0);
    assert_eq!(v1.range_map_horizontal_outer.output_scale, 22.0);
}

#[test]
fn parse_expression_group_should_normalize_names_and_binary_flags() {
    let mut map = HashMap::new();
    let group = json!({
        "BlinkLeft": {
            "isBinary": true,
            "overrideBlink": "block",
            "morphTargetBinds": [{ "index": 3, "weight": 0.9 }]
        }
    });

    parse_expression_group(Some(&group), &mut map);

    let clip = map.get("blinkleft").expect("normalized key");
    assert!(clip.is_binary);
    assert_eq!(clip.override_blink, ExpressionOverride::Block);
    assert_eq!(clip.morph_target_binds, vec![(3, 0.9)]);
}

#[test]
fn parse_node_constraints_should_capture_roll_aim_and_rotation() {
    let root: gltf_json::Root = serde_json::from_value(json!({
        "asset": { "version": "2.0" },
        "nodes": [
            {
                "extensions": {
                    "VRMC_node_constraint": {
                        "constraint": {
                            "roll": { "source": 2, "rollAxis": "Y", "weight": 0.5 }
                        }
                    }
                }
            },
            {
                "extensions": {
                    "VRMC_node_constraint": {
                        "constraint": {
                            "aim": { "source": 3, "aimAxis": "NegativeZ", "weight": 0.75 }
                        }
                    }
                }
            },
            {
                "extensions": {
                    "VRMC_node_constraint": {
                        "constraint": {
                            "rotation": { "source": 4, "weight": 1.0 }
                        }
                    }
                }
            }
        ]
    }))
    .expect("valid glTF root");

    let constraints = parse_node_constraints_1_0(&root);

    assert_eq!(constraints.len(), 3);
    assert_eq!(
        constraints[0],
        NodeConstraint {
            target: 0,
            kind: NodeConstraintKind::Roll {
                source: 2,
                roll_axis: ConstraintAxis::Y,
                weight: 0.5,
            },
        }
    );
    assert_eq!(
        constraints[1],
        NodeConstraint {
            target: 1,
            kind: NodeConstraintKind::Aim {
                source: 3,
                aim_axis: ConstraintAxis::NegativeZ,
                weight: 0.75,
            },
        }
    );
    assert_eq!(
        constraints[2],
        NodeConstraint {
            target: 2,
            kind: NodeConstraintKind::Rotation {
                source: 4,
                weight: 1.0,
            },
        }
    );
}

#[test]
fn parse_spring_bones_should_scale_geometry_by_vrm_to_pmx_scale() {
    let root: gltf_json::Root = serde_json::from_value(json!({
        "asset": { "version": "2.0" },
        "nodes": [{ "children": [1] }, {}]
    }))
    .expect("valid glTF root");
    let vrm0 = json!({
        "secondaryAnimation": {
            "colliderGroups": [{
                "node": 0,
                "colliders": [{ "offset": { "x": 0.1, "y": 0.2, "z": 0.3 }, "radius": 0.05 }]
            }],
            "boneGroups": [{
                "bones": [0],
                "hitRadius": 0.04,
                "colliderGroups": [0]
            }]
        }
    });
    let sb0 = parse_spring_bones_0x(&vrm0, &root);
    match sb0.colliders[0].shape {
        ColliderShape::Sphere { offset, radius } => {
            assert!((offset[0] - 1.25).abs() < 1e-5);
            assert!((offset[1] - 2.5).abs() < 1e-5);
            assert!((offset[2] - 3.75).abs() < 1e-5);
            assert!((radius - 0.625).abs() < 1e-5);
        }
        _ => panic!("expected sphere collider"),
    }
    assert!((sb0.springs[0].joints[0].hit_radius - 0.5).abs() < 1e-5);

    let mut others = Map::new();
    others.insert(
        "VRMC_springBone".to_string(),
        json!({
            "colliders": [{
                "node": 0,
                "shape": {
                    "capsule": {
                        "offset": [0.1, 0.0, 0.0],
                        "tail": [0.0, 0.2, 0.0],
                        "radius": 0.08
                    }
                }
            }],
            "colliderGroups": [{ "colliders": [0] }],
            "springs": [{
                "joints": [{ "node": 0, "hitRadius": 0.02 }],
                "colliderGroups": [0]
            }]
        }),
    );
    let sb1 = parse_spring_bones_1_0(&others);
    assert_eq!(
        sb1.colliders[0].shape,
        ColliderShape::Capsule {
            offset: [1.25, 0.0, 0.0],
            tail: [0.0, 2.5, 0.0],
            radius: 1.0,
        }
    );
    assert_eq!(sb1.springs[0].joints[0].hit_radius, 0.25);
}
