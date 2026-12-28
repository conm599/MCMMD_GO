//! VRM 0.x / 1.0 扩展数据结构定义

use serde_json::Value;
use std::collections::HashMap;

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum VrmVersion {
    V0x,
    V1_0,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum ExpressionOverride {
    None,
    Block,
    Blend,
}

impl ExpressionOverride {
    pub(super) fn parse(value: Option<&Value>) -> Self {
        match value
            .and_then(Value::as_str)
            .unwrap_or("none")
            .to_ascii_lowercase()
            .as_str()
        {
            "block" => Self::Block,
            "blend" => Self::Blend,
            _ => Self::None,
        }
    }
}

#[derive(Debug, Clone)]
pub struct VrmExpressionClip {
    pub morph_target_binds: Vec<(usize, f32)>,
    pub is_binary: bool,
    pub override_blink: ExpressionOverride,
    pub override_look_at: ExpressionOverride,
    pub override_mouth: ExpressionOverride,
}

impl Default for VrmExpressionClip {
    fn default() -> Self {
        Self {
            morph_target_binds: Vec::new(),
            is_binary: false,
            override_blink: ExpressionOverride::None,
            override_look_at: ExpressionOverride::None,
            override_mouth: ExpressionOverride::None,
        }
    }
}

#[derive(Debug, Clone, Default)]
pub struct VrmExpressions {
    pub map: HashMap<String, VrmExpressionClip>,
}

#[derive(Debug, Clone, Default)]
pub struct HumanoidMapping {
    pub map: HashMap<usize, String>,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum FirstPersonType {
    Auto,
    Both,
    ThirdPersonOnly,
    FirstPersonOnly,
}

impl FirstPersonType {
    pub(super) fn parse(value: Option<&Value>) -> Self {
        match value
            .and_then(Value::as_str)
            .unwrap_or("auto")
            .to_ascii_lowercase()
            .as_str()
        {
            "both" => Self::Both,
            "thirdpersononly" | "third_person_only" => Self::ThirdPersonOnly,
            "firstpersononly" | "first_person_only" => Self::FirstPersonOnly,
            _ => Self::Auto,
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct FirstPersonMeshAnnotation {
    pub material_ids: Vec<usize>,
    pub first_person_type: FirstPersonType,
}

#[derive(Debug, Clone, Default)]
pub struct FirstPersonConfig {
    pub bone: Option<usize>,
    pub bone_offset: [f32; 3],
    pub mesh_annotations: Vec<FirstPersonMeshAnnotation>,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum LookAtType {
    Bone,
    Expression,
}

impl LookAtType {
    pub(super) fn parse(value: Option<&Value>) -> Self {
        match value
            .and_then(Value::as_str)
            .unwrap_or("bone")
            .to_ascii_lowercase()
            .as_str()
        {
            "expression" | "expressions" => Self::Expression,
            _ => Self::Bone,
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq)]
pub struct LookAtRangeMap {
    pub input_max_value: f32,
    pub output_scale: f32,
}

impl Default for LookAtRangeMap {
    fn default() -> Self {
        Self {
            input_max_value: 90.0,
            output_scale: 1.0,
        }
    }
}

#[derive(Debug, Clone)]
pub struct LookAtConfig {
    pub offset_from_head_bone: [f32; 3],
    pub look_at_type: LookAtType,
    pub range_map_horizontal_inner: LookAtRangeMap,
    pub range_map_horizontal_outer: LookAtRangeMap,
    pub range_map_vertical_down: LookAtRangeMap,
    pub range_map_vertical_up: LookAtRangeMap,
}

impl Default for LookAtConfig {
    fn default() -> Self {
        Self {
            offset_from_head_bone: [0.0, 0.0, 0.0],
            look_at_type: LookAtType::Bone,
            range_map_horizontal_inner: LookAtRangeMap::default(),
            range_map_horizontal_outer: LookAtRangeMap::default(),
            range_map_vertical_down: LookAtRangeMap::default(),
            range_map_vertical_up: LookAtRangeMap::default(),
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum ConstraintAxis {
    X,
    Y,
    Z,
    NegativeX,
    NegativeY,
    NegativeZ,
}

impl ConstraintAxis {
    pub(super) fn parse(value: Option<&Value>) -> Self {
        match value
            .and_then(Value::as_str)
            .unwrap_or("X")
            .to_ascii_lowercase()
            .as_str()
        {
            "y" => Self::Y,
            "z" => Self::Z,
            "negativex" | "-x" => Self::NegativeX,
            "negativey" | "-y" => Self::NegativeY,
            "negativez" | "-z" => Self::NegativeZ,
            _ => Self::X,
        }
    }
}

#[derive(Debug, Clone, PartialEq)]
pub enum NodeConstraintKind {
    Roll {
        source: usize,
        roll_axis: ConstraintAxis,
        weight: f32,
    },
    Aim {
        source: usize,
        aim_axis: ConstraintAxis,
        weight: f32,
    },
    Rotation {
        source: usize,
        weight: f32,
    },
}

#[derive(Debug, Clone, PartialEq)]
pub struct NodeConstraint {
    pub target: usize,
    pub kind: NodeConstraintKind,
}

#[derive(Debug, Clone, PartialEq)]
pub enum ColliderShape {
    Sphere {
        offset: [f32; 3],
        radius: f32,
    },
    Capsule {
        offset: [f32; 3],
        tail: [f32; 3],
        radius: f32,
    },
}

#[derive(Debug, Clone)]
pub struct SpringBoneCollider {
    pub node: usize,
    pub shape: ColliderShape,
}

#[derive(Debug, Clone)]
pub struct SpringBoneColliderGroup {
    pub colliders: Vec<usize>,
}

#[derive(Debug, Clone)]
pub struct SpringBoneJoint {
    pub node: usize,
    pub hit_radius: f32,
    pub stiffness: f32,
    pub gravity_power: f32,
    pub gravity_dir: [f32; 3],
    pub drag_force: f32,
}

#[derive(Debug, Clone)]
pub struct SpringBoneSpring {
    pub joints: Vec<SpringBoneJoint>,
    pub collider_groups: Vec<usize>,
    pub center: Option<usize>,
}

#[derive(Debug, Clone, Default)]
pub struct SpringBoneData {
    pub springs: Vec<SpringBoneSpring>,
    pub colliders: Vec<SpringBoneCollider>,
    pub collider_groups: Vec<SpringBoneColliderGroup>,
}

#[derive(Debug, Clone)]
pub struct MtoonParams {
    pub shade_color_factor: [f32; 3],
    pub shading_shift_factor: f32,
    pub outline_color_factor: [f32; 3],
    pub outline_width_factor: f32,
}

impl Default for MtoonParams {
    fn default() -> Self {
        Self {
            shade_color_factor: [0.8, 0.8, 0.8],
            shading_shift_factor: 0.0,
            outline_color_factor: [0.0, 0.0, 0.0],
            outline_width_factor: 0.002,
        }
    }
}

#[derive(Debug, Clone)]
pub struct VrmExtensions {
    pub version: VrmVersion,
    pub humanoid: HumanoidMapping,
    pub expressions: VrmExpressions,
    pub mtoon_materials: Vec<Option<MtoonParams>>,
    pub spring_bones: SpringBoneData,
    pub first_person: FirstPersonConfig,
    pub look_at: Option<LookAtConfig>,
    pub node_constraints: Vec<NodeConstraint>,
}

