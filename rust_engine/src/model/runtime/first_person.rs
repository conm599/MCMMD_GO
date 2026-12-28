//! 第一人称模式：头部检测、顶点/材质遮罩、脖子切割平面与头/眼/坐姿骨骼查询。

use glam::{Quat, Vec3};
use std::collections::HashSet;

use super::super::{RuntimeVertex, SubMesh, VertexWeight};
use super::MmdModel;

/// CPU 蒙皮路径的头部掩码过滤结果。
///
/// 材质级隐藏救不了「身体皮肤与脖子皮肤同材质」的模型，只能在索引层面剔除。
/// 剔除之后索引缓冲变短了，每个子网格在缓冲里的区间也会整体前移，
/// 所以 draw command 的 firstIndex/indexCount 必须用这里重算出来的区间，
/// 否则会画到别的子网格的三角形上。
pub(crate) struct CpuHeadFilter {
    /// 过滤后的索引缓冲（只含保留下来的三角形）
    pub indices: Vec<u32>,
    /// 与 `submeshes` 一一对应的 (first_index, index_count)，单位是「索引个数」
    pub ranges: Vec<(u32, u32)>,
    /// 与 `submeshes` 一一对应的静态顶点质心（构建时算一次，避免每帧扫描）
    pub centers: Vec<[f32; 3]>,
}

impl CpuHeadFilter {
    /// 按头部顶点掩码过滤三角形。
    ///
    /// 只要三角形的任意一个顶点被掩码，整块三角形都要丢掉：
    /// 只丢一部分顶点，剩下的顶点会被身体骨骼拉到脖子位置，形成从身体里长出来的尖刺。
    fn build(indices: &[u32], submeshes: &[SubMesh], mask: &[bool], vertices: &[RuntimeVertex]) -> Self {
        let mut filtered = Vec::with_capacity(indices.len());
        let mut ranges = Vec::with_capacity(submeshes.len());
        let mut centers = Vec::with_capacity(submeshes.len());

        for submesh in submeshes {
            let begin = (submesh.begin_index as usize).min(indices.len());
            let end = begin
                .saturating_add(submesh.index_count as usize)
                .min(indices.len());
            let first_index = filtered.len() as u32;
            let mut sum = [0.0_f32; 3];
            let mut count = 0_u32;
            let mut cursor = begin;
            while cursor + 3 <= end {
                let triangle = &indices[cursor..cursor + 3];
                let masked = triangle
                    .iter()
                    .any(|vertex| mask.get(*vertex as usize).copied().unwrap_or(false));
                if !masked {
                    filtered.extend_from_slice(triangle);
                    for &vi in triangle {
                        if let Some(v) = vertices.get(vi as usize) {
                            sum[0] += v.position.x;
                            sum[1] += v.position.y;
                            sum[2] += v.position.z;
                            count += 1;
                        }
                    }
                }
                cursor += 3;
            }
            ranges.push((first_index, filtered.len() as u32 - first_index));
            if count > 0 {
                let scale = 1.0 / count as f32;
                centers.push([sum[0] * scale, sum[1] * scale, sum[2] * scale]);
            } else {
                centers.push([0.0; 3]);
            }
        }

        Self {
            indices: filtered,
            ranges,
            centers,
        }
    }
}

impl MmdModel {
    pub(crate) fn tracked_head_bone_index(&self) -> Option<usize> {
        self.head_bone_index
    }

    pub(crate) fn build_first_person_heuristic_masks(
        &mut self,
        baseline_visible: &[bool],
    ) -> (Vec<bool>, Vec<bool>) {
        let (head_materials, body_materials) = self.classify_head_materials();
        let mut mirror_visible_materials = baseline_visible.to_vec();
        if mirror_visible_materials.len() != self.material_count() {
            mirror_visible_materials = vec![true; self.material_count()];
        }

        let mut hmd_visible_materials = mirror_visible_materials.clone();
        for material_id in head_materials {
            if !body_materials.contains(&material_id) && material_id < hmd_visible_materials.len() {
                hmd_visible_materials[material_id] = false;
            }
        }

        (hmd_visible_materials, mirror_visible_materials)
    }


    pub(super) fn apply_first_person_material_mask(&mut self) {
        let (head_materials, body_materials) = self.classify_head_materials();
        let mut hidden_count = 0;
        let mut visible = self.material_visible.clone();
        for material_id in head_materials {
            if body_materials.contains(&material_id) || material_id >= visible.len() {
                continue;
            }
            visible[material_id] = false;
            hidden_count += 1;
        }
        // 必须走 replace_material_visibility：它是唯一会自增 material_revision 的入口，
        // 而 Java 侧靠 material_revision 判断要不要重新拷贝 draw command
        // （MmdGpuDrawDevice.prepare 里比较 commandRevision 与 description.materialRevision()）。
        // 直接改 Vec 会让 revision 不变 → 命令缓冲里还是「全部可见」的旧命令 →
        // 第一人称下头部照旧被画出来，相机像卡在头里。
        self.replace_material_visibility(visible);
        log::info!(
            "First person material mask applied: hidden_materials={}, head_submeshes={}",
            hidden_count,
            self.head_submesh_flags.iter().filter(|&&x| x).count()
        );
    }

    pub(crate) fn classify_head_materials(&mut self) -> (HashSet<usize>, HashSet<usize>) {
        if !self.head_detection_initialized {
            self.init_head_detection();
        }

        let mut head_materials = HashSet::new();
        let mut body_materials = HashSet::new();
        for (index, submesh) in self.submeshes.iter().enumerate() {
            if submesh.index_count == 0 {
                continue;
            }
            let material_id = submesh.material_id.max(0) as usize;
            if index < self.head_submesh_flags.len() && self.head_submesh_flags[index] {
                head_materials.insert(material_id);
            } else {
                body_materials.insert(material_id);
            }
        }

        (head_materials, body_materials)
    }

    // ========== 第一人称模式 ==========

    /// 初始化头部检测（模型加载后调用一次）
    /// 基于「頭/首」骨骼子树与顶点权重判定头部/颈部，明确排除肩部、手臂和躯干子树，
    /// 仅对无有效骨骼权重的顶点回退到 `position.y >= head_bone_y`。
    pub fn init_head_detection(&mut self) {
        if self.head_detection_initialized {
            return;
        }
        self.head_detection_initialized = true;

        // 1. 查找头部与颈部骨骼
        let head_names = ["頭", "head", "Head", "あたま"];
        self.head_bone_index = head_names
            .iter()
            .find_map(|name| self.bone_manager.find_bone_by_name(name));

        let neck_names = ["首", "neck", "Neck"];
        let neck_bone_index = neck_names
            .iter()
            .find_map(|name| self.bone_manager.find_bone_by_name(name));

        let head_y = self
            .head_bone_index
            .and_then(|idx| self.bone_manager.get_bone(idx))
            .map(|bone| {
                log::info!(
                    "第一人称头部骨骼 '{}' Y={:.2}",
                    bone.name,
                    bone.initial_position.y
                );
                bone.initial_position.y
            });
        let neck_y = neck_bone_index
            .and_then(|idx| self.bone_manager.get_bone(idx))
            .map(|bone| {
                log::info!(
                    "第一人称分界线: 使用颈部骨骼 '{}' Y={:.2}",
                    bone.name,
                    bone.initial_position.y
                );
                bone.initial_position.y
            });

        let cutoff_y = match neck_y.or(head_y) {
            Some(y) => y,
            None => {
                log::warn!("颈部/头部骨骼均未找到，第一人称头部隐藏不可用");
                self.head_submesh_flags = vec![false; self.submeshes.len()];
                self.head_cutoff_y = None;
                self.head_vertex_mask.clear();
                self.refresh_head_mask_geometry();
                return;
            }
        };
        self.head_cutoff_y = Some(cutoff_y);
        let fallback_y = head_y.or(neck_y);

        // 2. 构建头部+颈部骨骼集合，并显式排除肩部/手臂/躯干子树
        //    注意：标准骨架中「上半身/上半身2 -> 首 -> 頭」，所以收集头部+颈部子树时
        //    只沿「頭/首」向下遍历并在遇到肩/臂/躯干骨骼时停下，再把肩/臂/躯干子树从排除集合中扣除头颈节点。
        const EXCLUDED_SUBTREE_ROOTS: &[&str] = &[
            "左肩", "右肩", "左肩P", "右肩P", "左肩C", "右肩C",
            "左鎖骨", "右鎖骨",
            "左腕", "右腕", "左ひじ", "右ひじ", "左手首", "右手首",
            "上半身", "上半身2", "上半身3", "下半身",
            "leftShoulder", "rightShoulder", "leftUpperArm", "rightUpperArm",
            "leftLowerArm", "rightLowerArm", "leftHand", "rightHand",
            "chest", "upperChest", "spine", "hips",
            "LeftShoulder", "RightShoulder", "LeftUpperArm", "RightUpperArm",
            "LeftLowerArm", "RightLowerArm", "LeftHand", "RightHand",
            "Chest", "UpperChest", "Spine", "Hips",
        ];

        let mut stop_roots = HashSet::new();
        for name in EXCLUDED_SUBTREE_ROOTS {
            if let Some(idx) = self.bone_manager.find_bone_by_name(name) {
                stop_roots.insert(idx);
            }
        }
        if let Some(idx) = self.head_bone_index {
            stop_roots.remove(&idx);
        }
        if let Some(idx) = neck_bone_index {
            stop_roots.remove(&idx);
        }

        let mut head_neck_bones = HashSet::new();
        let mut queue = Vec::new();
        if let Some(idx) = neck_bone_index {
            queue.push(idx);
        }
        if let Some(idx) = self.head_bone_index {
            queue.push(idx);
        }
        while let Some(idx) = queue.pop() {
            if stop_roots.contains(&idx) || !head_neck_bones.insert(idx) {
                continue;
            }
            for &child in self.bone_manager.children_of(idx) {
                queue.push(child);
            }
        }

        let mut excluded_bones = HashSet::new();
        for &root_idx in &stop_roots {
            excluded_bones.extend(self.bone_manager.collect_descendants(root_idx));
        }
        excluded_bones.retain(|idx| !head_neck_bones.contains(idx));

        // 3. 头部顶点掩码（三角形级隐藏的基础）：按骨骼权重判定
        let bone_count = self.bone_manager.bone_count();
        let mut vertex_head_weights = Vec::with_capacity(self.vertices.len());
        let mut vertex_excluded_weights = Vec::with_capacity(self.vertices.len());
        let mut vertex_total_weights = Vec::with_capacity(self.vertices.len());

        self.head_vertex_mask = Vec::with_capacity(self.vertices.len());
        for (vi, vertex) in self.vertices.iter().enumerate() {
            let mut total_weight = 0.0_f32;
            let mut head_neck_weight = 0.0_f32;
            let mut excluded_weight = 0.0_f32;
            let mut unique_bones: [Option<(usize, f32)>; 4] = [None; 4];

            if let Some(weight) = self.weights.get(vi) {
                let pairs: [(i32, f32); 4] = match weight {
                    VertexWeight::Bdef1 { bone } => [(*bone, 1.0), (-1, 0.0), (-1, 0.0), (-1, 0.0)],
                    VertexWeight::Bdef2 { bones, weight }
                    | VertexWeight::Sdef { bones, weight, .. } => {
                        let w0 = if weight.is_finite() { *weight } else { 0.0 };
                        [(bones[0], w0), (bones[1], 1.0 - w0), (-1, 0.0), (-1, 0.0)]
                    }
                    VertexWeight::Bdef4 { bones, weights }
                    | VertexWeight::Qdef { bones, weights } => [
                        (bones[0], weights[0]),
                        (bones[1], weights[1]),
                        (bones[2], weights[2]),
                        (bones[3], weights[3]),
                    ],
                };

                for (bone_id, w) in pairs {
                    if bone_id < 0 || !w.is_finite() || w <= 0.0 {
                        continue;
                    }
                    let bone_idx = bone_id as usize;
                    if bone_idx >= bone_count {
                        continue;
                    }
                    total_weight += w;
                    if head_neck_bones.contains(&bone_idx) {
                        head_neck_weight += w;
                    }
                    if excluded_bones.contains(&bone_idx) {
                        excluded_weight += w;
                    }
                    for slot in &mut unique_bones {
                        match slot {
                            Some((existing_idx, existing_w)) if *existing_idx == bone_idx => {
                                *existing_w += w;
                                break;
                            }
                            None => {
                                *slot = Some((bone_idx, w));
                                break;
                            }
                            _ => {}
                        }
                    }
                }
            }

            let dominant_is_head = unique_bones
                .into_iter()
                .flatten()
                .max_by(|a, b| a.1.total_cmp(&b.1))
                .is_some_and(|(bone_idx, _)| head_neck_bones.contains(&bone_idx));

            let is_head_vertex = if total_weight <= 1e-5 {
                fallback_y.is_some_and(|y| vertex.position.y >= y)
            } else {
                head_neck_weight > excluded_weight
                    && (head_neck_weight > 0.5 * total_weight
                        || (dominant_is_head && excluded_weight <= 1e-5))
            };

            self.head_vertex_mask.push(is_head_vertex);
            vertex_head_weights.push(head_neck_weight);
            vertex_excluded_weights.push(excluded_weight);
            vertex_total_weights.push(total_weight);
        }

        // 4. 对每个子网格，仅将纯头部/脸部/头发材质标记为整块隐藏（>90% 头颈顶点且肩/躯干权重 <5%），
        //    身体+肩+颈共用材质保持 false，交由三角形级过滤精确裁剪。
        self.head_submesh_flags = Vec::with_capacity(self.submeshes.len());

        for submesh in self.submeshes.iter() {
            let begin = submesh.begin_index as usize;
            let count = submesh.index_count as usize;

            if count == 0 {
                self.head_submesh_flags.push(false);
                continue;
            }

            let mut head_count: usize = 0;
            let mut total_count: usize = 0;
            let mut submesh_excluded_weight = 0.0_f32;
            let mut submesh_total_weight = 0.0_f32;

            for idx_offset in 0..count {
                let index_pos = begin + idx_offset;
                if index_pos >= self.indices.len() {
                    break;
                }
                let vertex_idx = self.indices[index_pos] as usize;
                if vertex_idx >= self.vertices.len() {
                    continue;
                }

                total_count += 1;
                if self.head_vertex_mask[vertex_idx] {
                    head_count += 1;
                }
                submesh_excluded_weight += vertex_excluded_weights[vertex_idx];
                submesh_total_weight += vertex_total_weights[vertex_idx];
            }

            let head_ratio = if total_count > 0 {
                head_count as f32 / total_count as f32
            } else {
                0.0
            };
            let excluded_ratio = if submesh_total_weight > 1e-5 {
                submesh_excluded_weight / submesh_total_weight
            } else {
                0.0
            };
            let is_head = total_count > 0 && head_ratio > 0.90 && excluded_ratio < 0.05;
            self.head_submesh_flags.push(is_head);

            let mat_name = self
                .materials
                .get(submesh.material_id as usize)
                .map(|m| m.name.as_str())
                .unwrap_or("?");
            if is_head {
                log::info!(
                    "  [HEAD] submesh={}, material={}, 头颈顶点={:.1}%, 排除权重={:.1}%",
                    self.head_submesh_flags.len() - 1,
                    mat_name,
                    head_ratio * 100.0,
                    excluded_ratio * 100.0
                );
            } else if head_ratio > 0.1 {
                log::info!(
                    "  [BODY] submesh={}, material={}, 头颈顶点={:.1}%, 排除权重={:.1}%",
                    self.head_submesh_flags.len() - 1,
                    mat_name,
                    head_ratio * 100.0,
                    excluded_ratio * 100.0
                );
            }
        }

        // 5. 保存自动骨骼权重掩码，并按当前模式（自动/手动切割平面）刷新两条渲染路径
        self.auto_head_vertex_mask = self.head_vertex_mask.clone();
        self.rebuild_active_head_vertex_mask();
        self.refresh_head_mask_geometry();

        // 6. 查找眼睛骨骼（用于第一人称相机位置）
        //
        //    原优先级是「両目 > 目 > 左目+右目中点」，但只看名字会选错：
        //    有些模型（如纳西妲）的「両目」是放在**头顶上方**的控制骨骼，并不在眼睛位置，
        //    直接采用会把相机顶到头顶外面去（第一人称视角变成俯视自己的头）。
        //    眼睛一定紧挨着头骨，所以这里改成：收集所有候选，挑**离头骨最近**的那个；
        //    距离相同时仍按原优先级（両目 > 目 > 左目/右目）。
        let single_eye_names: [&str; 2] = ["両目", "目"];
        let english_eye_names: [&str; 4] = ["eye", "Eye", "Eyes", "eyes"];
        let left_names: [&str; 4] = ["左目", "eye_L", "Eye_L", "LeftEye"];
        let right_names: [&str; 4] = ["右目", "eye_R", "Eye_R", "RightEye"];
        self.eye_bone_index = None;
        self.eye_bone_pair = None;

        // (优先级, 主索引, 可选的配对索引)
        let mut candidates: Vec<(u8, usize, Option<usize>)> = Vec::new();
        for (priority, name) in single_eye_names.iter().enumerate() {
            if let Some(idx) = self.bone_manager.find_bone_by_name(name) {
                candidates.push((priority as u8, idx, None));
                break;
            }
        }
        for name in english_eye_names.iter() {
            if let Some(idx) = self.bone_manager.find_bone_by_name(name) {
                candidates.push((2, idx, None));
                break;
            }
        }
        let left_idx = left_names
            .iter()
            .find_map(|name| self.bone_manager.find_bone_by_name(name));
        let right_idx = right_names
            .iter()
            .find_map(|name| self.bone_manager.find_bone_by_name(name));
        match (left_idx, right_idx) {
            (Some(left), Some(right)) => candidates.push((3, left, Some(right))),
            (Some(left), None) => candidates.push((4, left, None)),
            (None, Some(right)) => candidates.push((4, right, None)),
            (None, None) => {}
        }

        let head_y = self
            .head_bone_index
            .and_then(|idx| self.bone_manager.get_bone(idx))
            .map(|bone| bone.initial_position.y);
        let mut best: Option<(u8, f32, usize, Option<usize>)> = None;
        for (priority, index, pair) in candidates {
            let Some(bone) = self.bone_manager.get_bone(index) else {
                continue;
            };
            let y = bone.initial_position.y;
            // 没有头骨时退化成「全距离相等」，交给优先级决定。
            let distance = head_y.map(|head| (y - head).abs()).unwrap_or(0.0);
            let better = match best {
                None => true,
                Some((best_priority, best_distance, _, _)) => {
                    distance < best_distance - 0.01
                        || (distance <= best_distance + 0.01 && priority < best_priority)
                }
            };
            if better {
                best = Some((priority, distance, index, pair));
            }
        }

        match best {
            Some((_, distance, index, Some(right))) => {
                self.eye_bone_pair = Some((index, right));
                log::info!(
                    "眼睛骨骼检测: 使用左右眼中点 (索引={}/{})，离头骨距离={:.2}",
                    index,
                    right,
                    distance
                );
            }
            Some((_, distance, index, None)) => {
                self.eye_bone_index = Some(index);
                log::info!(
                    "眼睛骨骼检测: 使用单个眼睛骨骼 (索引={})，离头骨距离={:.2}",
                    index,
                    distance
                );
            }
            None => {
                log::info!("眼睛骨骼检测: 未找到可用眼睛骨骼");
            }
        }
    }

    /// 设置第一人称模式
    /// 启用时只生成临时有效遮罩，用户材质配置不被覆盖。
    pub fn set_first_person_mode(&mut self, enabled: bool) {
        if self.first_person_enabled == enabled {
            return;
        }

        self.first_person_enabled = enabled;
        if let Some(mut runtime_state) = self.vrm_runtime_state.take() {
            runtime_state.input.first_person = enabled;
            runtime_state.refresh_output(self);
            self.vrm_runtime_state = Some(runtime_state);
            return;
        }

        // 三角形级头部隐藏：材质级隐藏救不了「身体皮肤与脖子皮肤同材质」的模型，
        // 这里同步刷新顶点掩码的过滤结果（并让 GPU 拓扑缓存失效重建）。
        self.head_mask_enabled = enabled;
        self.rebuild_active_head_vertex_mask();
        self.refresh_head_mask_geometry();
        self.refresh_effective_material_visibility();
    }

    /// 设置第一人称手动脖子水平切割平面（相对 `head_cutoff_y` 的 Y 偏移，模型局部空间）。
    pub fn set_first_person_neck_cut(&mut self, enabled: bool, offset: f32) {
        let clamped_offset = if offset.is_finite() {
            offset.clamp(-4.0, 4.0)
        } else {
            0.0
        };
        if self.first_person_neck_cut_enabled == enabled
            && (self.first_person_neck_cut_offset - clamped_offset).abs() <= 1e-5
        {
            return;
        }
        self.first_person_neck_cut_enabled = enabled;
        self.first_person_neck_cut_offset = clamped_offset;
        if self.vrm_runtime_state.is_some() {
            return;
        }
        if !self.head_detection_initialized {
            self.init_head_detection();
        } else {
            self.rebuild_active_head_vertex_mask();
            self.refresh_head_mask_geometry();
        }
        self.refresh_effective_material_visibility();
    }

    fn rebuild_active_head_vertex_mask(&mut self) {
        if self.first_person_neck_cut_enabled {
            let base_y = self.head_cutoff_y.unwrap_or(0.0);
            let plane_y = base_y + self.first_person_neck_cut_offset;
            self.head_vertex_mask = self
                .vertices
                .iter()
                .map(|v| v.position.y >= plane_y)
                .collect();
        } else if !self.auto_head_vertex_mask.is_empty() {
            self.head_vertex_mask = self.auto_head_vertex_mask.clone();
        }
    }

    /// 依据当前的第一人称开关与头部顶点掩码，重算两条渲染路径要用的过滤结果。
    ///
    /// 为什么必须集中在这里做：GPU 路径的拓扑（索引缓冲 + palette + draw command）
    /// 和 CPU 路径的索引缓冲 / 子网格区间都由头部掩码决定，
    /// 掩码状态一变就必须同时失效，否则会出现「索引缓冲换了但 draw command 还是旧的」
    /// 这种错位（Java 侧会拿旧区间去画新索引缓冲，直接画错三角形）。
    ///
    /// 掩码关闭时 `cpu_head_filter` 为 None、拓扑按原始索引重建，
    /// 因此非第一人称下的索引缓冲与 draw command 与改动前逐字节一致。
    pub(super) fn refresh_head_mask_geometry(&mut self) {
        let enabled = self.head_mask_active();
        self.cpu_head_filter = if enabled {
            Some(CpuHeadFilter::build(
                &self.indices,
                &self.submeshes,
                &self.head_vertex_mask,
                &self.vertices,
            ))
        } else {
            None
        };

        // GPU 拓扑缓存必须整体作废：索引缓冲内容变了，必须重建。
        *self.gpu_skinning_topology_cache() = None;
        // 即使头身共用同一材质导致 material_visible 未变，也必须推进 material_revision，
        // 保证 Java 侧 commandRevision 与 StaticIrisCorpse 能感知到头部掩码切换。
        self.material_revision = self.material_revision.wrapping_add(1);
    }

    /// 三角形级头部隐藏当前是否真正生效（开关打开 + 掩码已经算出来）
    pub(super) fn head_mask_active(&self) -> bool {
        self.head_mask_enabled && !self.head_vertex_mask.is_empty()
    }

    /// 当前生效的头部顶点掩码（None = 不生效，拓扑与原始完全一致）
    pub(super) fn effective_head_mask(&self) -> Option<&[bool]> {
        if self.head_mask_active() {
            Some(&self.head_vertex_mask)
        } else {
            None
        }
    }

    /// CPU 蒙皮路径的头部掩码过滤结果（None = 未过滤）
    pub(crate) fn cpu_head_filter(&self) -> Option<&CpuHeadFilter> {
        self.cpu_head_filter.as_ref()
    }

    /// CPU 蒙皮路径实际要上传的索引个数（掩码生效时是过滤后的长度）
    pub(crate) fn cpu_index_count(&self) -> usize {
        match &self.cpu_head_filter {
            Some(filter) => filter.indices.len(),
            None => self.indices.len(),
        }
    }

    /// 第一人称诊断信息（供 Java 侧写日志排查用，不参与渲染）。
    ///
    /// 把「头部识别结果 / 被隐藏的材质 / 眼睛骨骼位置」一次性摊开，
    /// 避免只能靠 Rust 内部 log（游戏里看不到）来猜。
    pub fn first_person_debug_info(&mut self) -> String {
        if !self.head_detection_initialized {
            self.init_head_detection();
        }
        let head_bone = self
            .head_bone_index
            .and_then(|idx| self.bone_manager.get_bone(idx))
            .map(|b| format!("{}(y={:.2})", b.name, b.initial_position.y))
            .unwrap_or_else(|| "<无>".to_string());
        let eye_bone = self
            .eye_bone_index
            .and_then(|idx| self.bone_manager.get_bone(idx))
            .map(|b| format!("{}(y={:.2})", b.name, b.position().y))
            .unwrap_or_else(|| "<无>".to_string());
        let eye_pair = match self.eye_bone_pair {
            Some((left, right)) => format!(
                "{}/{}",
                self.bone_manager
                    .get_bone(left)
                    .map(|b| b.name.clone())
                    .unwrap_or_default(),
                self.bone_manager
                    .get_bone(right)
                    .map(|b| b.name.clone())
                    .unwrap_or_default()
            ),
            None => "<无>".to_string(),
        };
        let hidden: Vec<String> = self
            .materials
            .iter()
            .enumerate()
            .filter(|(index, _)| !self.is_material_visible(*index))
            .map(|(index, material)| format!("{}#{}", material.name, index))
            .collect();
        let head_submeshes: Vec<usize> = self
            .head_submesh_flags
            .iter()
            .enumerate()
            .filter(|(_, flag)| **flag)
            .map(|(index, _)| index)
            .collect();
        let eye_position = self.get_eye_bone_animated_position();
        // 头部顶点掩码的统计也一并打出来，方便实机确认「三角形级隐藏」是否真的生效
        let masked_vertices = self.head_vertex_mask.iter().filter(|flag| **flag).count();
        format!(
            "firstPerson={} materials={} headBone={} cutoffY={:?} headSubmeshes={:?} eyeBone={} eyePair={} eyePos=({:.2},{:.2},{:.2}) hidden={:?} headMask(active={}, vertices={}/{})",
            self.first_person_enabled,
            self.materials.len(),
            head_bone,
            self.head_cutoff_y,
            head_submeshes,
            eye_bone,
            eye_pair,
            eye_position.x,
            eye_position.y,
            eye_position.z,
            hidden,
            self.head_mask_active(),
            masked_vertices,
            self.head_vertex_mask.len()
        )
    }

    /// 获取第一人称模式是否启用
    pub fn is_first_person_enabled(&self) -> bool {
        self.first_person_enabled
    }

    /// 获取头部骨骼的初始 Y 坐标（静态休息姿势，用于相机高度）
    /// 返回值为模型局部空间的 Y 坐标
    pub fn get_head_bone_rest_position_y(&mut self) -> f32 {
        // 确保头部检测已初始化
        if !self.head_detection_initialized {
            self.init_head_detection();
        }

        match self.head_bone_index {
            Some(idx) => {
                if let Some(bone) = self.bone_manager.get_bone(idx) {
                    bone.initial_position.y
                } else {
                    0.0
                }
            }
            None => 0.0,
        }
    }

    /// 获取眼睛骨骼的当前动画位置（模型局部空间）
    /// 每帧调用，返回经过动画/物理更新后的实时位置 [x, y, z]
    /// 用于第一人称模式下的相机跟踪
    pub fn get_eye_bone_animated_position(&mut self) -> Vec3 {
        if !self.head_detection_initialized {
            self.init_head_detection();
        }

        // 优先使用左右眼中点
        if let Some((left, right)) = self.eye_bone_pair {
            let left_pos = self
                .bone_manager
                .get_bone(left)
                .map(|b| b.position())
                .unwrap_or(Vec3::ZERO);
            let right_pos = self
                .bone_manager
                .get_bone(right)
                .map(|b| b.position())
                .unwrap_or(Vec3::ZERO);
            return (left_pos + right_pos) * 0.5;
        }

        // 单一眼睛骨骼
        if let Some(idx) = self.eye_bone_index {
            return self
                .bone_manager
                .get_bone(idx)
                .map(|b| b.position())
                .unwrap_or(Vec3::ZERO);
        }

        Vec3::ZERO
    }

    pub fn current_head_rotation(&mut self) -> Quat {
        if !self.head_detection_initialized {
            self.init_head_detection();
        }

        self.head_bone_index
            .map(|index| Quat::from_mat4(&self.bone_manager.get_global_transform(index)))
            .map(|rotation| {
                if rotation.length_squared() > 1e-6 {
                    rotation.normalize()
                } else {
                    Quat::IDENTITY
                }
            })
            .unwrap_or(Quat::IDENTITY)
    }

    /// 获取第一人称头部完全跟随相机的实时位置与朝向四元数（模型局部空间）。
    /// 返回 `(position_model, quaternion_xyzw, valid)`。
    pub fn get_head_camera_pose(&mut self) -> ([f32; 3], [f32; 4], bool) {
        if !self.head_detection_initialized {
            self.init_head_detection();
        }

        let rot = self.current_head_rotation();
        let has_head = self.head_bone_index.is_some();
        let pos = if self.eye_bone_pair.is_some() || self.eye_bone_index.is_some() {
            self.get_eye_bone_animated_position()
        } else if let Some(idx) = self.head_bone_index {
            let head_pos = self.bone_manager.get_global_transform(idx).w_axis.truncate();
            head_pos + rot * Vec3::new(0.0, 0.9, 0.9)
        } else {
            Vec3::ZERO
        };

        let valid =
            has_head && pos.is_finite() && rot.is_finite() && rot.length_squared() > 1e-6;
        ([pos.x, pos.y, pos.z], [rot.x, rot.y, rot.z, rot.w], valid)
    }

    /// 获取当前帧模型局部空间的坐姿臀部底面基准点（优先取左右大腿髋关节中点，再扣除按大腿长度比例计算的臀/腿底面厚度），
    /// 供 Java 侧按原版 `entity.getVehicleAttachmentPoint(vehicle).y` 动态对齐船/矿车/坐垫/骑乘最上层表面。
    pub fn get_seat_bone_position(&self) -> ([f32; 3], bool) {
        let pos = match (
            self.bone_manager.find_bone_by_name("左足"),
            self.bone_manager.find_bone_by_name("右足"),
        ) {
            (Some(left), Some(right)) => {
                let l = self.bone_manager.get_global_transform(left).w_axis.truncate();
                let r = self.bone_manager.get_global_transform(right).w_axis.truncate();
                let mut hip_mid = (l + r) * 0.5;
                // 左足/右足是髋关节中心，坐下时臀部/大腿/裙摆底面在关节下方约半个大腿长度处，
                // 按模型自身真实大腿骨长比例扣除，确保高矮模型与任意缩放都能坐在贴图最上方。
                let mut thigh_sum = 0.0_f32;
                let mut thigh_count = 0_u32;
                if let Some(left_knee) = self.bone_manager.find_bone_by_name("左ひざ") {
                    let lk = self.bone_manager.get_global_transform(left_knee).w_axis.truncate();
                    let len = (l - lk).length();
                    if len.is_finite() && len > 0.1 {
                        thigh_sum += len;
                        thigh_count += 1;
                    }
                }
                if let Some(right_knee) = self.bone_manager.find_bone_by_name("右ひざ") {
                    let rk = self.bone_manager.get_global_transform(right_knee).w_axis.truncate();
                    let len = (r - rk).length();
                    if len.is_finite() && len > 0.1 {
                        thigh_sum += len;
                        thigh_count += 1;
                    }
                }
                if thigh_count > 0 {
                    let avg_thigh_len = thigh_sum / thigh_count as f32;
                    hip_mid.y -= avg_thigh_len * 0.50;
                }
                Some(hip_mid)
            }
            _ => None,
        }
        .or_else(|| {
            const FALLBACK_BONES: &[&str] = &["下半身", "腰", "hips", "Hips", "センター", "center", "Center"];
            for name in FALLBACK_BONES {
                if let Some(idx) = self.bone_manager.find_bone_by_name(name) {
                    return Some(self.bone_manager.get_global_transform(idx).w_axis.truncate());
                }
            }
            None
        });

        match pos {
            Some(p) if p.is_finite() => ([p.x, p.y, p.z], true),
            _ => ([0.0, 0.0, 0.0], false),
        }
    }
}
