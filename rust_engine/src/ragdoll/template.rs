//! 布娃娃静态模型分析模板缓存与骨骼/顶点哈希

use std::sync::{Arc, Mutex};

use super::spec::{self, count_dominant_vertices, match_mmd_bones, measure_radii, BODY_COUNT, UNIT_TO_M};

pub(super) struct RagdollTemplate {
    pub(super) bbox_height: f32,
    pub(super) height_m: f32,
    pub(super) matched: spec::BoneMatch,
    pub(super) base_measured: [f32; BODY_COUNT],
    pub(super) radius_scale: f32,
}

#[derive(Clone, Copy, Debug, Eq, Hash, PartialEq)]
struct RagdollTemplateKey {
    vertex_count: usize,
    bone_count: usize,
    name_hash: u64,
    sample_hash: u64,
}

fn ragdoll_template_cache() -> &'static Mutex<std::collections::HashMap<RagdollTemplateKey, Arc<RagdollTemplate>>> {
    static CACHE: std::sync::OnceLock<Mutex<std::collections::HashMap<RagdollTemplateKey, Arc<RagdollTemplate>>>> =
        std::sync::OnceLock::new();
    CACHE.get_or_init(|| Mutex::new(std::collections::HashMap::new()))
}

pub(super) fn hash_str(s: &str) -> u64 {
    let mut h: u64 = 1469598103934665603;
    for b in s.bytes() {
        h ^= b as u64;
        h = h.wrapping_mul(1099511628211);
    }
    h
}

pub(super) fn hash_vertex_samples(vertices: &[crate::model::RuntimeVertex], weights_len: usize) -> u64 {
    let mut h: u64 = 1469598103934665603 ^ (weights_len as u64);
    let len = vertices.len();
    if len == 0 {
        return h;
    }
    let samples = len.min(16);
    for s in 0..samples {
        let idx = if samples == 1 {
            0
        } else {
            s * (len - 1) / (samples - 1)
        };
        let p = vertices[idx].position;
        for bits in [p.x.to_bits(), p.y.to_bits(), p.z.to_bits()] {
            h ^= bits as u64;
            h = h.wrapping_mul(1099511628211);
        }
    }
    h
}

pub(super) fn resolve_ragdoll_template(model: &crate::model::MmdModel) -> Arc<RagdollTemplate> {
    let bones = &model.bone_manager;
    let bone_count = bones.bone_count();
    let vertex_count = model.vertices.len();
    let key = RagdollTemplateKey {
        vertex_count,
        bone_count,
        name_hash: hash_str(&model.name),
        sample_hash: hash_vertex_samples(&model.vertices, model.weights.len()),
    };
    if let Ok(guard) = ragdoll_template_cache().lock() {
        if let Some(cached) = guard.get(&key) {
            return Arc::clone(cached);
        }
    }

    let mut min_y = f32::MAX;
    let mut max_y = f32::MIN;
    for v in model.vertices.iter() {
        min_y = min_y.min(v.position.y);
        max_y = max_y.max(v.position.y);
    }
    let bbox_height = if max_y > min_y { max_y - min_y } else { 20.0 };
    let height_m = bbox_height * UNIT_TO_M;
    let radius_scale = (height_m / 1.7).max(0.25);

    let vertex_counts = count_dominant_vertices(&model.weights, bone_count);
    let matched = match_mmd_bones(bones, &vertex_counts, bbox_height);
    let base_measured = if model.vertices.is_empty() {
        [0.0f32; BODY_COUNT]
    } else {
        measure_radii(bones, &matched, &model.vertices, &model.weights, radius_scale)
    };
    let tpl = Arc::new(RagdollTemplate {
        bbox_height,
        height_m,
        matched,
        base_measured,
        radius_scale,
    });
    if let Ok(mut guard) = ragdoll_template_cache().lock() {
        if guard.len() > 64 {
            guard.clear();
        }
        guard.insert(key, Arc::clone(&tpl));
    }
    tpl
}

