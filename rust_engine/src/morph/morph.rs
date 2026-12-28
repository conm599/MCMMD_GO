//! Morph 定义

use std::sync::Arc;

use super::{
    BoneMorphOffset, GroupMorphOffset, MaterialMorphOffset, MorphType, UvMorphOffset,
    VertexMorphOffset,
};

/// Morph 变形（只读偏移表采用 Arc 共享，61 个同款实例仅保留 1 份堆内存）
#[derive(Clone, Debug)]
pub struct Morph {
    pub name: String,
    pub morph_type: MorphType,
    pub weight: f32,

    // 顶点 Morph
    pub vertex_offsets: Arc<Vec<VertexMorphOffset>>,

    // 骨骼 Morph
    pub bone_offsets: Arc<Vec<BoneMorphOffset>>,

    // 材质 Morph
    pub material_offsets: Arc<Vec<MaterialMorphOffset>>,

    // UV Morph
    pub uv_offsets: Arc<Vec<UvMorphOffset>>,

    // Group Morph 子项
    pub group_offsets: Arc<Vec<GroupMorphOffset>>,
}

impl Morph {
    pub fn new(name: String, morph_type: MorphType) -> Self {
        Self {
            name,
            morph_type,
            weight: 0.0,
            vertex_offsets: Arc::new(Vec::new()),
            bone_offsets: Arc::new(Vec::new()),
            material_offsets: Arc::new(Vec::new()),
            uv_offsets: Arc::new(Vec::new()),
            group_offsets: Arc::new(Vec::new()),
        }
    }

    pub fn get_name(&self) -> &str {
        &self.name
    }

    pub fn get_weight(&self) -> f32 {
        self.weight
    }

    pub fn set_weight(&mut self, weight: f32) {
        self.weight = weight;
    }

    pub fn reset(&mut self) {
        self.weight = 0.0;
    }
}

impl Default for Morph {
    fn default() -> Self {
        Self::new(String::new(), MorphType::Vertex)
    }
}
