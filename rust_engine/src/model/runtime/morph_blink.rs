//! 材质可见性、自动眨眼、眼球追踪/头部旋转、死亡闭眼与材质 Morph 展平缓存。

use std::time::{SystemTime, UNIX_EPOCH};

use super::MmdModel;

thread_local! {
    /// 线程局部 PRNG 状态（xorshift32），避免多线程竞态
    static PRNG_STATE: std::cell::Cell<u32> = const { std::cell::Cell::new(0) };
}

/// 线程安全的伪随机数生成（0.0 - 1.0），使用 xorshift32
fn rand_float() -> f32 {
    PRNG_STATE.with(|cell| {
        let mut s = cell.get();
        if s == 0 {
            s = SystemTime::now()
                .duration_since(UNIX_EPOCH)
                .unwrap_or_default()
                .subsec_nanos()
                | 1;
        }
        s ^= s << 13;
        s ^= s >> 17;
        s ^= s << 5;
        cell.set(s);
        (s as f32) / (u32::MAX as f32)
    })
}

fn normalized_material_visibility(source: &[bool], material_count: usize) -> Vec<bool> {
    if source.len() == material_count {
        return source.to_vec();
    }

    let mut visible = vec![true; material_count];
    for (index, value) in source.iter().copied().enumerate().take(material_count) {
        visible[index] = value;
    }
    visible
}

impl MmdModel {
    pub(crate) fn replace_material_visibility(&mut self, visible: Vec<bool>) {
        if self.material_visible != visible {
            self.material_visible = visible;
            self.material_revision = self.material_revision.wrapping_add(1);
            // 材质显隐变化时作废 GPU 蒙皮拓扑缓存，避免被隐藏部件与相邻材质绑在同一条合批 DrawCall 中。
            *self.gpu_skinning_topology_cache() = None;
        }
    }


    pub(crate) fn user_material_visibility_snapshot(&self) -> Vec<bool> {
        normalized_material_visibility(&self.user_material_visible, self.material_count())
    }


    pub(super) fn refresh_effective_material_visibility(&mut self) {
        let user_visible = self.user_material_visibility_snapshot();
        self.replace_material_visibility(user_visible);

        if self.first_person_enabled && !self.first_person_neck_cut_enabled {
            self.apply_first_person_material_mask();
        }
        if self.vr_hand_mode != 0 {
            self.apply_vr_hand_material_mask();
        }
    }

    fn set_user_material_visibility(&mut self, visible: Vec<bool>) {
        self.user_material_visible =
            normalized_material_visibility(&visible, self.material_count());
        self.refresh_effective_material_visibility();
    }

    // ========== 材质可见性控制 ==========

    /// 初始化材质可见性（默认全部可见）
    pub fn init_material_visibility(&mut self) {
        let visible = vec![true; self.materials.len()];
        self.user_material_visible = visible.clone();
        self.material_visible = visible;
    }

    /// 获取材质是否可见
    pub fn is_material_visible(&self, index: usize) -> bool {
        self.material_visible.get(index).copied().unwrap_or(true)
    }

    /// 设置材质可见性
    pub fn set_material_visible(&mut self, index: usize, visible: bool) {
        self.user_material_visible =
            normalized_material_visibility(&self.user_material_visible, self.material_count());
        if index < self.user_material_visible.len() {
            self.user_material_visible[index] = visible;
            self.refresh_effective_material_visibility();
        }
    }

    /// 根据材质名称设置可见性（支持部分匹配）
    pub fn set_material_visible_by_name(&mut self, name: &str, visible: bool) -> usize {
        let mut count = 0;
        self.user_material_visible =
            normalized_material_visibility(&self.user_material_visible, self.material_count());
        for (i, mat) in self.materials.iter().enumerate() {
            if mat.name.contains(name) && i < self.user_material_visible.len() {
                self.user_material_visible[i] = visible;
                count += 1;
            }
        }
        if count > 0 {
            self.refresh_effective_material_visibility();
        }
        count
    }

    /// 设置所有材质可见性
    pub fn set_all_materials_visible(&mut self, visible: bool) {
        self.set_user_material_visibility(vec![visible; self.material_count()]);
    }

    /// 获取材质名称
    pub fn get_material_name(&self, index: usize) -> Option<&str> {
        self.materials.get(index).map(|m| m.name.as_str())
    }

    /// 获取所有材质名称列表
    pub fn get_material_names(&self) -> Vec<String> {
        self.materials.iter().map(|m| m.name.clone()).collect()
    }

    pub(super) fn apply_death_eye_morph(&mut self, weight: f32) {
        const BLINK_NAMES: &[&str] = &["まばたき", "眨眼", "闭眼", "blink", "Blink"];
        for name in BLINK_NAMES {
            if let Some(idx) = self.morph_manager.find_morph_by_name(name) {
                self.morph_manager.set_morph_weight(idx, weight);
            }
        }
    }

    /// 设置头部角度
    pub fn set_head_angle(&mut self, x: f32, y: f32, z: f32) {
        if !x.is_finite() || !y.is_finite() || !z.is_finite() {
            return;
        }
        self.head_angle_x = x;
        self.head_angle_y = y;
        self.head_angle_z = z;
    }

    /// 应用头部旋转到骨骼
    pub(super) fn apply_head_rotation(&mut self) {
        // 延迟搜索 + 缓存头部骨骼索引（只搜索一次）
        if !self.head_bone_searched {
            self.head_bone_searched = true;
            let head_names = ["頭", "head", "Head", "あたま"];
            for name in &head_names {
                if let Some(idx) = self.bone_manager.find_bone_by_name(name) {
                    self.head_bone_cached = Some(idx);
                    break;
                }
            }
        }

        if let Some(bone_idx) = self.head_bone_cached {
            let rotation = glam::Quat::from_euler(
                glam::EulerRot::XYZ,
                self.head_angle_x,
                self.head_angle_y,
                self.head_angle_z,
            );
            self.bone_manager.add_bone_rotation(bone_idx, rotation);
        }

        // 第一人称下让上身与左右大臂跟随玩家视角俯仰（限幅 ±60°），避免抬头/低头时手臂僵在水平高度
        if self.first_person_enabled && !self.vr_enabled && self.head_angle_x.is_finite() {
            const MAX_PITCH_RAD: f32 = 60.0 * std::f32::consts::PI / 180.0;
            let pitch = self.head_angle_x.clamp(-MAX_PITCH_RAD, MAX_PITCH_RAD);
            if pitch.abs() > 1e-4 {
                let torso_rot = glam::Quat::from_rotation_x(pitch * 0.30);
                let arm_rot = glam::Quat::from_rotation_x(pitch * 0.65);
                if let Some(torso_idx) = self
                    .bone_manager
                    .find_bone_by_name("上半身2")
                    .or_else(|| self.bone_manager.find_bone_by_name("上半身"))
                {
                    self.bone_manager.add_bone_rotation(torso_idx, torso_rot);
                }
                for arm_name in ["右腕", "左腕"] {
                    if let Some(arm_idx) = self.bone_manager.find_bone_by_name(arm_name) {
                        self.bone_manager.add_bone_rotation(arm_idx, arm_rot);
                    }
                }
            }
        }

        // 应用眼球追踪
        self.apply_eye_rotation();
    }

    /// 设置眼球追踪角度（会自动限制在最大角度内）
    pub fn set_eye_angle(&mut self, x: f32, y: f32) {
        if !x.is_finite() || !y.is_finite() {
            return;
        }
        // 限制在最大角度范围内
        self.eye_angle_x = x.clamp(-self.eye_max_angle, self.eye_max_angle);
        self.eye_angle_y = y.clamp(-self.eye_max_angle, self.eye_max_angle);
    }

    /// 设置眼球最大转动角度（弧度）
    pub fn set_eye_max_angle(&mut self, max_angle: f32) {
        if !max_angle.is_finite() {
            return;
        }
        self.eye_max_angle = max_angle.clamp(0.1, 1.0); // 约 5.7° - 57°
    }

    /// 启用/禁用眼球追踪
    pub fn set_eye_tracking_enabled(&mut self, enabled: bool) {
        self.eye_tracking_enabled = enabled;
        if enabled && self.eye_bone_left.is_none() {
            // 首次启用时查找眼睛骨骼
            self.find_eye_bones();
        }
    }

    /// 获取眼球追踪是否启用
    pub fn is_eye_tracking_enabled(&self) -> bool {
        self.eye_tracking_enabled
    }

    /// 查找眼睛骨骼并缓存索引
    fn find_eye_bones(&mut self) {
        // 扩展的眼睛骨骼名称列表
        let left_eye_names = [
            "左目", "eye_L", "Eye_L", "LeftEye", "left_eye", "Left_Eye", "eyeL", "EyeL", "左眼",
            "L_Eye", "eye.L", "Eye.L",
        ];
        let right_eye_names = [
            "右目",
            "eye_R",
            "Eye_R",
            "RightEye",
            "right_eye",
            "Right_Eye",
            "eyeR",
            "EyeR",
            "右眼",
            "R_Eye",
            "eye.R",
            "Eye.R",
        ];

        // 查找左眼
        self.eye_bone_left = None;
        for name in &left_eye_names {
            if let Some(idx) = self.bone_manager.find_bone_by_name(name) {
                self.eye_bone_left = Some(idx);
                break;
            }
        }

        // 查找右眼
        self.eye_bone_right = None;
        for name in &right_eye_names {
            if let Some(idx) = self.bone_manager.find_bone_by_name(name) {
                self.eye_bone_right = Some(idx);
                break;
            }
        }
    }

    /// 应用眼球旋转到骨骼（左目、右目）
    fn apply_eye_rotation(&mut self) {
        if !self.eye_tracking_enabled {
            return;
        }

        // 使用缓存的骨骼索引
        let left_idx = self.eye_bone_left;
        let right_idx = self.eye_bone_right;

        if left_idx.is_none() && right_idx.is_none() {
            return;
        }

        // 眼球旋转（上下左右看）
        // 直接使用眼球追踪角度覆盖动画旋转，确保实时响应
        let rotation =
            glam::Quat::from_euler(glam::EulerRot::XYZ, self.eye_angle_x, self.eye_angle_y, 0.0);

        // 在动画旋转基础上叠加眼球追踪旋转
        if let Some(idx) = left_idx {
            self.bone_manager.add_bone_rotation(idx, rotation);
        }

        // 应用到右眼
        if let Some(idx) = right_idx {
            self.bone_manager.add_bone_rotation(idx, rotation);
        }
    }

    // ========== 自动眨眼 ==========

    /// 启用/禁用自动眨眼
    pub fn set_auto_blink_enabled(&mut self, enabled: bool) {
        self.auto_blink_enabled = enabled;
        if enabled {
            // 初始化眨眼 Morph 索引缓存
            self.find_blink_morph();
            // 随机初始计时器，避免所有模型同时眨眼
            self.blink_timer = rand_float() * self.blink_interval;
        }
    }

    /// 获取自动眨眼是否启用
    pub fn is_auto_blink_enabled(&self) -> bool {
        self.auto_blink_enabled
    }

    /// 启用/禁用动画层 VMD Morph 轨道评估
    pub fn set_animation_morph_evaluation_enabled(&mut self, enabled: bool) {
        self.animation_morph_evaluation_enabled = enabled;
    }

    /// 获取动画层 VMD Morph 轨道评估是否启用
    pub fn animation_morph_evaluation_enabled(&self) -> bool {
        self.animation_morph_evaluation_enabled
    }

    /// 设置眨眼参数
    pub fn set_blink_params(&mut self, interval: f32, duration: f32) {
        self.blink_interval = interval.max(0.5); // 最小 0.5 秒间隔
        self.blink_duration = duration.clamp(0.05, 0.5); // 0.05-0.5 秒
    }

    /// 查找眨眼 Morph 索引
    fn find_blink_morph(&mut self) {
        // 常见眨眼 Morph 名称
        let blink_names = [
            "まばたき",
            "眨眼",
            "blink",
            "Blink",
            "まばたき両目",
            "ウィンク",
            "wink",
        ];

        for name in &blink_names {
            if let Some(idx) = self.morph_manager.find_morph_by_name(name) {
                self.blink_morph_index = Some(idx);
                return;
            }
        }
        self.blink_morph_index = None;
    }

    /// 更新自动眨眼（每帧调用）
    /// 返回本帧是否修改了眨眼 Morph 权重
    pub(super) fn update_auto_blink(&mut self, delta_time: f32) -> bool {
        if !self.auto_blink_enabled {
            return false;
        }

        let morph_idx = match self.blink_morph_index {
            Some(idx) => idx,
            None => return false,
        };

        let mut needs_sync = false;

        if self.is_blinking {
            // 正在眨眼，更新进度
            self.blink_phase += delta_time / self.blink_duration;

            if self.blink_phase >= 1.0 {
                // 眨眼结束
                self.is_blinking = false;
                self.blink_phase = 0.0;
                self.morph_manager.set_morph_weight(morph_idx, 0.0);
                // 添加随机变化到下次眨眼间隔
                self.blink_timer = self.blink_interval * (0.7 + rand_float() * 0.6);
                needs_sync = true;
            } else {
                // 计算眨眼权重：0 -> 1 -> 0 (使用 sin 曲线)
                let weight = (self.blink_phase * std::f32::consts::PI).sin();
                self.morph_manager.set_morph_weight(morph_idx, weight);
                needs_sync = true;
            }
        } else {
            // 等待下次眨眼
            self.blink_timer -= delta_time;

            if self.blink_timer <= 0.0 {
                // 开始眨眼
                self.is_blinking = true;
                self.blink_phase = 0.0;
            }
        }

        needs_sync
    }

    // ========== 材质 Morph 结果访问 ==========

    /// 获取材质 Morph 结果数量
    pub fn get_material_morph_result_count(&self) -> usize {
        self.morph_manager.get_material_morph_results().len()
    }

    /// 获取材质 Morph 结果展平数据（每材质 56 个 float）
    /// 布局：mul[diffuse(4) + specular(3) + specular_strength(1) +
    ///        ambient(3) + edge_color(4) + edge_size(1) + texture_tint(4) +
    ///        environment_tint(4) + toon_tint(4)] = 28 floats
    ///     + add[同上布局] = 28 floats
    /// 渲染时：final = base * mul + add
    pub fn get_material_morph_results_flat(&mut self) -> &[f32] {
        let results = self.morph_manager.get_material_morph_results();
        if self.material_morph_flat_revision == self.material_revision
            && self.material_morph_flat_count == results.len()
        {
            return &self.material_morph_results_flat_cache;
        }
        self.material_morph_flat_revision = self.material_revision;
        self.material_morph_flat_count = results.len();
        let expected_len = results.len() * 56;
        self.material_morph_results_flat_cache.clear();
        self.material_morph_results_flat_cache.reserve(expected_len);
        for r in results {
            // 乘算部分 (28 floats)
            self.material_morph_results_flat_cache.extend_from_slice(&[
                r.mul.diffuse.x,
                r.mul.diffuse.y,
                r.mul.diffuse.z,
                r.mul.diffuse.w,
            ]);
            self.material_morph_results_flat_cache.extend_from_slice(&[
                r.mul.specular.x,
                r.mul.specular.y,
                r.mul.specular.z,
            ]);
            self.material_morph_results_flat_cache
                .push(r.mul.specular_strength);
            self.material_morph_results_flat_cache.extend_from_slice(&[
                r.mul.ambient.x,
                r.mul.ambient.y,
                r.mul.ambient.z,
            ]);
            self.material_morph_results_flat_cache.extend_from_slice(&[
                r.mul.edge_color.x,
                r.mul.edge_color.y,
                r.mul.edge_color.z,
                r.mul.edge_color.w,
            ]);
            self.material_morph_results_flat_cache.push(r.mul.edge_size);
            self.material_morph_results_flat_cache.extend_from_slice(&[
                r.mul.texture_tint.x,
                r.mul.texture_tint.y,
                r.mul.texture_tint.z,
                r.mul.texture_tint.w,
            ]);
            self.material_morph_results_flat_cache.extend_from_slice(&[
                r.mul.environment_tint.x,
                r.mul.environment_tint.y,
                r.mul.environment_tint.z,
                r.mul.environment_tint.w,
            ]);
            self.material_morph_results_flat_cache.extend_from_slice(&[
                r.mul.toon_tint.x,
                r.mul.toon_tint.y,
                r.mul.toon_tint.z,
                r.mul.toon_tint.w,
            ]);
            // 加算部分 (28 floats)
            self.material_morph_results_flat_cache.extend_from_slice(&[
                r.add.diffuse.x,
                r.add.diffuse.y,
                r.add.diffuse.z,
                r.add.diffuse.w,
            ]);
            self.material_morph_results_flat_cache.extend_from_slice(&[
                r.add.specular.x,
                r.add.specular.y,
                r.add.specular.z,
            ]);
            self.material_morph_results_flat_cache
                .push(r.add.specular_strength);
            self.material_morph_results_flat_cache.extend_from_slice(&[
                r.add.ambient.x,
                r.add.ambient.y,
                r.add.ambient.z,
            ]);
            self.material_morph_results_flat_cache.extend_from_slice(&[
                r.add.edge_color.x,
                r.add.edge_color.y,
                r.add.edge_color.z,
                r.add.edge_color.w,
            ]);
            self.material_morph_results_flat_cache.push(r.add.edge_size);
            self.material_morph_results_flat_cache.extend_from_slice(&[
                r.add.texture_tint.x,
                r.add.texture_tint.y,
                r.add.texture_tint.z,
                r.add.texture_tint.w,
            ]);
            self.material_morph_results_flat_cache.extend_from_slice(&[
                r.add.environment_tint.x,
                r.add.environment_tint.y,
                r.add.environment_tint.z,
                r.add.environment_tint.w,
            ]);
            self.material_morph_results_flat_cache.extend_from_slice(&[
                r.add.toon_tint.x,
                r.add.toon_tint.y,
                r.add.toon_tint.z,
                r.add.toon_tint.w,
            ]);
        }
        &self.material_morph_results_flat_cache
    }
}
