//! 负责多层动画的播放、混合与过渡。

use std::collections::{HashMap, HashSet};
use std::sync::{Arc, Mutex};

use glam::{Quat, Vec3};

use crate::morph::MorphManager;
use crate::skeleton::BoneManager;

use super::{VmdAnimation, VmdTrackBinding};

/// 单个骨骼的姿态数据
#[derive(Clone, Debug)]
pub struct BonePose {
    pub translation: Vec3,
    pub rotation: Quat,
}

impl Default for BonePose {
    fn default() -> Self {
        Self {
            translation: Vec3::ZERO,
            rotation: Quat::IDENTITY,
        }
    }
}

/// 姿态快照 - 存储切换动画时的骨骼和 Morph 状态
#[derive(Clone, Debug, Default)]
pub struct PoseSnapshot {
    /// 骨骼姿态（索引 -> 姿态）
    pub bone_poses: HashMap<usize, BonePose>,
    /// Morph 权重（索引 -> 权重）
    pub morph_weights: HashMap<usize, f32>,
}

impl PoseSnapshot {
    pub fn capture(bone_manager: &BoneManager, morph_manager: &MorphManager) -> Self {
        let mut bone_poses = HashMap::new();
        let mut morph_weights = HashMap::new();

        for i in 0..bone_manager.bone_count() {
            if let Some(bone) = bone_manager.get_bone(i) {
                bone_poses.insert(
                    i,
                    BonePose {
                        translation: bone.animation_translate,
                        rotation: bone.animation_rotate,
                    },
                );
            }
        }

        for i in 0..morph_manager.morph_count() {
            let weight = morph_manager.get_morph_weight(i);
            if weight.abs() > 0.001 {
                morph_weights.insert(i, weight);
            }
        }

        Self {
            bone_poses,
            morph_weights,
        }
    }

    pub fn is_empty(&self) -> bool {
        self.bone_poses.is_empty() && self.morph_weights.is_empty()
    }
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub enum AnimationLayerState {
    Stopped,
    Playing,
    /// 暂停
    Paused,
    FadingIn,
    FadingOut,
    Transitioning,
}

#[derive(Clone, Debug)]
pub struct AnimationLayerConfig {
    pub weight: f32,
    pub speed: f32,
    pub loop_playback: bool,
    pub fade_in_time: f32,
    pub fade_out_time: f32,
}

impl Default for AnimationLayerConfig {
    fn default() -> Self {
        Self {
            weight: 1.0,
            speed: 1.0,
            loop_playback: true,
            fade_in_time: 0.0,
            fade_out_time: 0.0,
        }
    }
}

#[derive(Clone, Debug)]
struct CachedTrackBinding {
    bone_mgr_id: u64,
    morph_mgr_id: u64,
    bone_count: usize,
    morph_count: usize,
    ik_solver_count: usize,
    binding: Arc<VmdTrackBinding>,
}

pub struct AnimationLayer {
    pub id: usize,
    pub name: String,
    animation: Option<Arc<VmdAnimation>>,
    cached_binding: Mutex<Option<CachedTrackBinding>>,
    current_frame: f32,
    state: AnimationLayerState,
    config: AnimationLayerConfig,
    effective_weight: f32,
    fade_progress: f32,
    /// 是否启用
    enabled: bool,

    transition_snapshot: Option<PoseSnapshot>,
    transition_duration: f32,
    transition_progress: f32,
    bone_mask: Option<HashSet<usize>>,
    bone_exclude: Option<HashSet<usize>>,
}

impl AnimationLayer {
    /// 创建新层
    pub fn new(id: usize, name: impl Into<String>) -> Self {
        Self {
            id,
            name: name.into(),
            animation: None,
            cached_binding: Mutex::new(None),
            current_frame: 0.0,
            state: AnimationLayerState::Stopped,
            config: AnimationLayerConfig::default(),
            effective_weight: 0.0,
            fade_progress: 0.0,
            enabled: true,
            transition_snapshot: None,
            transition_duration: 0.0,
            transition_progress: 0.0,
            bone_mask: None,
            bone_exclude: None,
        }
    }

    /// 设置动画（无过渡，直接替换）
    pub fn set_animation(&mut self, animation: Option<Arc<VmdAnimation>>) {
        self.animation = animation;
        *self.cached_binding.lock().unwrap_or_else(|p| p.into_inner()) = None;
        self.current_frame = 0.0;
        self.state = AnimationLayerState::Stopped;
        self.effective_weight = 0.0;
        self.fade_progress = 0.0;
        self.transition_snapshot = None;
        self.transition_progress = 0.0;
    }

    /// 带过渡地切换动画（姿态缓存过渡）
    pub fn transition_to(
        &mut self,
        animation: Option<Arc<VmdAnimation>>,
        transition_time: f32,
        bone_manager: &BoneManager,
        morph_manager: &MorphManager,
    ) {
        // 捕获当前姿态
        let snapshot = PoseSnapshot::capture(bone_manager, morph_manager);

        // 设置新动画
        self.animation = animation;
        *self.cached_binding.lock().unwrap_or_else(|p| p.into_inner()) = None;
        self.current_frame = 0.0;

        if transition_time > 0.0 && !snapshot.is_empty() {
            // 开始过渡
            self.transition_snapshot = Some(snapshot);
            self.transition_duration = transition_time;
            self.transition_progress = 0.0;
            self.state = AnimationLayerState::Transitioning;
            self.effective_weight = self.config.weight;
        } else {
            // 无过渡，直接播放
            self.transition_snapshot = None;
            self.state = AnimationLayerState::Playing;
            self.effective_weight = self.config.weight;
        }
    }

    /// 播放动画
    pub fn play(&mut self) {
        if self.animation.is_some() {
            if self.config.fade_in_time > 0.0 {
                self.state = AnimationLayerState::FadingIn;
                self.fade_progress = 0.0;
            } else {
                self.state = AnimationLayerState::Playing;
                self.effective_weight = self.config.weight;
            }
        }
    }

    /// 暂停动画
    pub fn pause(&mut self) {
        if self.state == AnimationLayerState::Playing || self.state == AnimationLayerState::FadingIn
        {
            self.state = AnimationLayerState::Paused;
        }
    }

    /// 恢复播放
    pub fn resume(&mut self) {
        if self.state == AnimationLayerState::Paused {
            self.state = AnimationLayerState::Playing;
        }
    }

    /// 停止动画
    pub fn stop(&mut self) {
        if self.config.fade_out_time > 0.0 && self.effective_weight > 0.0 {
            self.state = AnimationLayerState::FadingOut;
            self.fade_progress = 1.0;
        } else {
            self.state = AnimationLayerState::Stopped;
            self.effective_weight = 0.0;
            self.current_frame = 0.0;
        }
    }

    /// 立即重置
    pub fn reset(&mut self) {
        self.current_frame = 0.0;
        self.state = AnimationLayerState::Stopped;
        self.effective_weight = 0.0;
        self.fade_progress = 0.0;
        self.transition_snapshot = None;
        self.transition_progress = 0.0;
    }

    /// 跳转到指定帧
    pub fn seek_to(&mut self, frame: f32) {
        self.current_frame = frame.max(0.0);
    }

    /// 设置权重
    pub fn set_weight(&mut self, weight: f32) {
        self.config.weight = weight.clamp(0.0, 1.0);
        if self.state != AnimationLayerState::FadingIn
            && self.state != AnimationLayerState::FadingOut
        {
            self.effective_weight = self.config.weight;
        }
    }

    /// 设置播放速度
    pub fn set_speed(&mut self, speed: f32) {
        self.config.speed = speed.max(0.0);
    }

    /// 设置是否循环播放
    pub fn set_loop_playback(&mut self, loop_play: bool) {
        self.config.loop_playback = loop_play;
    }

    /// 更新层状态
    pub fn update(&mut self, delta_time: f32) -> bool {
        if !self.enabled || self.animation.is_none() || !delta_time.is_finite() || delta_time < 0.0 {
            return self.enabled && self.animation.is_some();
        }

        let dt = delta_time * self.config.speed;

        match self.state {
            AnimationLayerState::Playing => {
                self.update_frame(dt);
                true
            }
            AnimationLayerState::FadingIn => {
                self.update_fade_in(delta_time); // 使用原始 delta_time，避免 speed=0 定格时淡入卡死
                self.update_frame(dt);
                true
            }
            AnimationLayerState::FadingOut => {
                self.update_fade_out(delta_time); // 使用原始 delta_time，避免 speed=0 定格时淡出卡死
                self.update_frame(dt);
                true
            }
            AnimationLayerState::Transitioning => {
                self.update_transition(delta_time); // 使用原始 delta_time，不受速度影响
                self.update_frame(dt);
                true
            }
            AnimationLayerState::Paused => true,
            AnimationLayerState::Stopped => false,
        }
    }

    /// 更新帧位置
    fn update_frame(&mut self, dt: f32) {
        if let Some(ref anim) = self.animation {
            let max_frame = anim.max_frame() as f32;

            if max_frame > 0.0 {
                self.current_frame += dt * 30.0; // 30 FPS

                if self.current_frame > max_frame {
                    if self.config.loop_playback {
                        self.current_frame %= max_frame;
                    } else {
                        self.current_frame = max_frame;
                        self.state = AnimationLayerState::Stopped;
                    }
                }
            } else if !self.config.loop_playback {
                self.current_frame = 0.0;
                self.state = AnimationLayerState::Stopped;
            }
        }
    }

    /// 更新淡入
    fn update_fade_in(&mut self, dt: f32) {
        if self.config.fade_in_time > 0.0 {
            self.fade_progress += dt / self.config.fade_in_time;
            if self.fade_progress >= 1.0 {
                self.fade_progress = 1.0;
                self.state = AnimationLayerState::Playing;
            }
        } else {
            self.fade_progress = 1.0;
            self.state = AnimationLayerState::Playing;
        }
        self.effective_weight = self.config.weight * self.fade_progress;
    }

    /// 更新淡出
    fn update_fade_out(&mut self, dt: f32) {
        if self.config.fade_out_time > 0.0 {
            self.fade_progress -= dt / self.config.fade_out_time;
            if self.fade_progress <= 0.0 {
                self.fade_progress = 0.0;
                self.state = AnimationLayerState::Stopped;
                self.current_frame = 0.0;
            }
        } else {
            self.fade_progress = 0.0;
            self.state = AnimationLayerState::Stopped;
            self.current_frame = 0.0;
        }
        self.effective_weight = self.config.weight * self.fade_progress;
    }

    /// 更新过渡状态
    fn update_transition(&mut self, dt: f32) {
        if self.transition_duration > 0.0 {
            self.transition_progress += dt / self.transition_duration;
            if self.transition_progress >= 1.0 {
                self.transition_progress = 1.0;
                self.state = AnimationLayerState::Playing;
                self.transition_snapshot = None; // 过渡完成，清除快照
            }
        } else {
            self.transition_progress = 1.0;
            self.state = AnimationLayerState::Playing;
            self.transition_snapshot = None;
        }
    }

    fn get_or_compile_binding(
        &self,
        animation: &VmdAnimation,
        bone_manager: &BoneManager,
        morph_manager: &MorphManager,
    ) -> Arc<VmdTrackBinding> {
        let key = (
            bone_manager.instance_id(),
            morph_manager.instance_id(),
            bone_manager.bone_count(),
            morph_manager.morph_count(),
            bone_manager.ik_solver_count(),
        );
        let mut guard = self.cached_binding.lock().unwrap_or_else(|p| p.into_inner());
        if let Some(ref cached) = *guard {
            if (
                cached.bone_mgr_id,
                cached.morph_mgr_id,
                cached.bone_count,
                cached.morph_count,
                cached.ik_solver_count,
            ) == key
            {
                return Arc::clone(&cached.binding);
            }
        }
        let binding = Arc::new(animation.compile_binding(bone_manager, morph_manager));
        *guard = Some(CachedTrackBinding {
            bone_mgr_id: key.0,
            morph_mgr_id: key.1,
            bone_count: key.2,
            morph_count: key.3,
            ik_solver_count: key.4,
            binding: Arc::clone(&binding),
        });
        binding
    }

    /// 评估动画并应用到骨骼管理器
    pub fn evaluate(&self, bone_manager: &mut BoneManager, morph_manager: &mut MorphManager) {
        self.evaluate_internal(bone_manager, Some(morph_manager));
    }

    /// 评估动画并仅应用到骨骼管理器（不读取写入 Morph 权重）
    pub fn evaluate_bones_only(
        &self,
        bone_manager: &mut BoneManager,
        morph_manager: &MorphManager,
    ) {
        if !self.enabled {
            return;
        }
        let saved = self.capture_masked_bones(bone_manager);
        if self.state == AnimationLayerState::Transitioning {
            self.evaluate_transition_bones_only(bone_manager, morph_manager);
        } else if let Some(ref animation) = self.animation {
            if self.effective_weight > 0.001 {
                let binding = self.get_or_compile_binding(animation, bone_manager, morph_manager);
                animation.evaluate_bones_and_ik_with_binding(
                    self.current_frame,
                    self.effective_weight,
                    &binding,
                    bone_manager,
                );
            }
        }
        Self::restore_masked_bones(bone_manager, saved);
    }

    fn capture_masked_bones(&self, bone_manager: &BoneManager) -> Option<Vec<(usize, Vec3, Quat)>> {
        if self.bone_mask.is_none() && self.bone_exclude.is_none() {
            return None;
        }
        let need_save = |i: &usize| -> bool {
            if let Some(ref mask) = self.bone_mask {
                if !mask.contains(i) {
                    return true;
                }
            }
            if let Some(ref excl) = self.bone_exclude {
                if excl.contains(i) {
                    return true;
                }
            }
            false
        };
        Some(
            (0..bone_manager.bone_count())
                .filter(|i| need_save(i))
                .filter_map(|i| {
                    bone_manager
                        .get_bone(i)
                        .map(|b| (i, b.animation_translate, b.animation_rotate))
                })
                .collect::<Vec<_>>(),
        )
    }

    fn restore_masked_bones(bone_manager: &mut BoneManager, saved: Option<Vec<(usize, Vec3, Quat)>>) {
        if let Some(saved_bones) = saved {
            for (idx, trans, rot) in saved_bones {
                bone_manager.set_bone_translation(idx, trans);
                bone_manager.set_bone_rotation(idx, rot);
            }
        }
    }

    fn evaluate_internal(
        &self,
        bone_manager: &mut BoneManager,
        morph_manager: Option<&mut MorphManager>,
    ) {
        if !self.enabled {
            return;
        }

        // 有骨骼遮罩/排除时，保存需保护的骨骼姿态
        let saved = self.capture_masked_bones(bone_manager);

        if self.state == AnimationLayerState::Transitioning {
            if let Some(mm) = morph_manager {
                self.evaluate_transition(bone_manager, mm);
            }
        } else if let Some(ref animation) = self.animation {
            if self.effective_weight > 0.001 {
                if let Some(mm) = morph_manager {
                    let binding = self.get_or_compile_binding(animation, bone_manager, mm);
                    animation.evaluate_with_binding(
                        self.current_frame,
                        self.effective_weight,
                        &binding,
                        bone_manager,
                        mm,
                    );
                }
            }
        }

        // 恢复非遮罩骨骼
        Self::restore_masked_bones(bone_manager, saved);
    }

    fn blend_transition_bones(&self, bone_manager: &mut BoneManager) {
        if let Some(ref snapshot) = self.transition_snapshot {
            let t = self.transition_progress;
            let smooth_t = t * t * (3.0 - 2.0 * t);
            let snapshot_weight = 1.0 - smooth_t;

            for (&bone_idx, pose) in &snapshot.bone_poses {
                if let Some(bone) = bone_manager.get_bone(bone_idx) {
                    // 混合：当前骨骼动画值（新动画）与快照值
                    let blended_translation = bone
                        .animation_translate
                        .lerp(pose.translation, snapshot_weight);
                    let blended_rotation =
                        bone.animation_rotate.slerp(pose.rotation, snapshot_weight);
                    bone_manager.set_bone_translation(bone_idx, blended_translation);
                    bone_manager.set_bone_rotation(bone_idx, blended_rotation);
                }
            }
        }
    }

    /// 评估过渡动画（混合缓存姿态和新动画）
    fn evaluate_transition(
        &self,
        bone_manager: &mut BoneManager,
        morph_manager: &mut MorphManager,
    ) {
        let t = self.transition_progress;

        // 平滑过渡曲线（smoothstep）
        let smooth_t = t * t * (3.0 - 2.0 * t);

        // 先应用新动画（权重 = 1.0，获取完整的新动画姿态）
        if let Some(ref animation) = self.animation {
            let binding = self.get_or_compile_binding(animation, bone_manager, morph_manager);
            animation.evaluate_with_binding(
                self.current_frame,
                self.effective_weight,
                &binding,
                bone_manager,
                morph_manager,
            );
        }

        // 然后混合快照姿态（快照权重 = 1 - smooth_t）
        self.blend_transition_bones(bone_manager);
        if let Some(ref snapshot) = self.transition_snapshot {
            let snapshot_weight = 1.0 - smooth_t;
            for (&morph_idx, &snapshot_morph_weight) in &snapshot.morph_weights {
                let new_anim_weight = morph_manager.get_morph_weight(morph_idx);
                // 手动线性插值: new_anim_weight * (1 - snapshot_weight) + snapshot_morph_weight * snapshot_weight
                let blended =
                    new_anim_weight + (snapshot_morph_weight - new_anim_weight) * snapshot_weight;
                morph_manager.set_morph_weight(morph_idx, blended);
            }
        }
    }

    /// 评估过渡动画（仅混合骨骼姿态，跳过 Morph 写入）
    fn evaluate_transition_bones_only(
        &self,
        bone_manager: &mut BoneManager,
        morph_manager: &MorphManager,
    ) {
        if let Some(ref animation) = self.animation {
            let binding = self.get_or_compile_binding(animation, bone_manager, morph_manager);
            animation.evaluate_bones_and_ik_with_binding(
                self.current_frame,
                self.effective_weight,
                &binding,
                bone_manager,
            );
        }
        self.blend_transition_bones(bone_manager);
    }

    /// 设置骨骼遮罩
    pub fn set_bone_mask(&mut self, mask: Option<HashSet<usize>>) {
        self.bone_mask = mask;
    }

    /// 设置骨骼排除集
    pub fn set_bone_exclude(&mut self, exclude: Option<HashSet<usize>>) {
        self.bone_exclude = exclude;
    }

    /// 获取当前状态
    pub fn state(&self) -> AnimationLayerState {
        self.state.clone()
    }

    /// 获取当前帧
    pub fn current_frame(&self) -> f32 {
        self.current_frame
    }

    /// 获取有效权重
    pub fn effective_weight(&self) -> f32 {
        self.effective_weight
    }

    /// 获取配置权重
    pub fn weight(&self) -> f32 {
        self.config.weight
    }

    /// 是否启用
    pub fn is_enabled(&self) -> bool {
        self.enabled
    }

    /// 设置启用状态
    pub fn set_enabled(&mut self, enabled: bool) {
        self.enabled = enabled;
    }

    /// 获取动画最大帧数
    pub fn max_frame(&self) -> u32 {
        self.animation.as_ref().map(|a| a.max_frame()).unwrap_or(0)
    }

    /// 是否正在播放
    pub fn is_playing(&self) -> bool {
        matches!(
            self.state,
            AnimationLayerState::Playing | AnimationLayerState::FadingIn
        )
    }
}

/// 动画层管理器
pub struct AnimationLayerManager {
    /// 所有层
    layers: Vec<AnimationLayer>,
}

impl AnimationLayerManager {
    /// 创建层管理器
    pub fn new(max_layers: usize) -> Self {
        let mut layers = Vec::with_capacity(max_layers);
        for i in 0..max_layers {
            layers.push(AnimationLayer::new(i, format!("Layer_{}", i)));
        }

        Self { layers }
    }

    /// 获取层（可变）
    pub fn get_layer_mut(&mut self, layer_id: usize) -> Option<&mut AnimationLayer> {
        self.layers.get_mut(layer_id)
    }

    /// 获取层（只读）
    pub fn get_layer(&self, layer_id: usize) -> Option<&AnimationLayer> {
        self.layers.get(layer_id)
    }

    /// 设置层的动画
    pub fn set_layer_animation(&mut self, layer_id: usize, animation: Option<Arc<VmdAnimation>>) {
        if let Some(layer) = self.layers.get_mut(layer_id) {
            layer.set_animation(animation);
        }
    }

    /// 播放指定层
    pub fn play_layer(&mut self, layer_id: usize) {
        if let Some(layer) = self.layers.get_mut(layer_id) {
            layer.play();
        }
    }

    /// 停止指定层
    pub fn stop_layer(&mut self, layer_id: usize) {
        if let Some(layer) = self.layers.get_mut(layer_id) {
            layer.stop();
        }
    }

    /// 暂停指定层
    pub fn pause_layer(&mut self, layer_id: usize) {
        if let Some(layer) = self.layers.get_mut(layer_id) {
            layer.pause();
        }
    }

    /// 恢复指定层
    pub fn resume_layer(&mut self, layer_id: usize) {
        if let Some(layer) = self.layers.get_mut(layer_id) {
            layer.resume();
        }
    }

    /// 设置层权重
    pub fn set_layer_weight(&mut self, layer_id: usize, weight: f32) {
        if let Some(layer) = self.layers.get_mut(layer_id) {
            layer.set_weight(weight);
        }
    }

    /// 设置层播放速度
    pub fn set_layer_speed(&mut self, layer_id: usize, speed: f32) {
        if let Some(layer) = self.layers.get_mut(layer_id) {
            layer.set_speed(speed);
        }
    }

    /// 设置层是否循环播放
    pub fn set_layer_loop(&mut self, layer_id: usize, loop_play: bool) {
        if let Some(layer) = self.layers.get_mut(layer_id) {
            layer.set_loop_playback(loop_play);
        }
    }

    /// 跳转到指定帧
    pub fn seek_layer(&mut self, layer_id: usize, frame: f32) {
        if let Some(layer) = self.layers.get_mut(layer_id) {
            layer.seek_to(frame);
        }
    }

    /// 设置层淡入淡出时间
    pub fn set_layer_fade_times(&mut self, layer_id: usize, fade_in: f32, fade_out: f32) {
        if let Some(layer) = self.layers.get_mut(layer_id) {
            layer.config.fade_in_time = fade_in.max(0.0);
            layer.config.fade_out_time = fade_out.max(0.0);
        }
    }

    /// 带过渡地切换层动画（姿态缓存过渡）
    ///
    /// # 参数
    /// - `layer_id`: 层 ID
    /// - `animation`: 新动画
    /// - `transition_time`: 过渡时间（秒）
    /// - `bone_manager`: 当前骨骼管理器（用于捕获姿态）
    /// - `morph_manager`: 当前 Morph 管理器
    pub fn transition_layer_to(
        &mut self,
        layer_id: usize,
        animation: Option<Arc<VmdAnimation>>,
        transition_time: f32,
        bone_manager: &BoneManager,
        morph_manager: &MorphManager,
    ) {
        if let Some(layer) = self.layers.get_mut(layer_id) {
            layer.transition_to(animation, transition_time, bone_manager, morph_manager);
        }
    }

    /// 更新所有层
    pub fn update(&mut self, delta_time: f32) {
        for layer in &mut self.layers {
            layer.update(delta_time);
        }
    }

    /// 评估所有层（带权重归一化）
    pub fn evaluate_normalized(
        &self,
        bone_manager: &mut BoneManager,
        morph_manager: &mut MorphManager,
    ) {
        // 直接遍历活跃层（包括过渡中的层），避免每帧分配 Vec<usize>
        for layer in &self.layers {
            if layer.is_enabled()
                && layer.animation.is_some()
                && (layer.effective_weight() > 0.001
                    || layer.state() == AnimationLayerState::Transitioning)
            {
                layer.evaluate(bone_manager, morph_manager);
            }
        }
    }

    /// 评估所有层但仅写入骨骼与 IK（跳过 VMD Morph 轨道写入）
    pub fn evaluate_normalized_bones_only(
        &self,
        bone_manager: &mut BoneManager,
        morph_manager: &MorphManager,
    ) {
        for layer in &self.layers {
            if layer.is_enabled()
                && layer.animation.is_some()
                && (layer.effective_weight() > 0.001
                    || layer.state() == AnimationLayerState::Transitioning)
            {
                layer.evaluate_bones_only(bone_manager, morph_manager);
            }
        }
    }

    /// 获取层数量
    pub fn layer_count(&self) -> usize {
        self.layers.len()
    }

    /// 停止所有层
    pub fn stop_all(&mut self) {
        for layer in &mut self.layers {
            layer.stop();
        }
    }

    /// 重置所有层
    pub fn reset_all(&mut self) {
        for layer in &mut self.layers {
            layer.reset();
        }
    }

    /// 检测层动画是否播完（非循环动画到达末帧后 Stopped）
    pub fn is_layer_finished(&self, layer_id: usize) -> bool {
        match self.layers.get(layer_id) {
            Some(layer) => {
                if layer.animation.is_none() {
                    return true;
                }
                // 非循环 + 已停止 = 播放完毕
                !layer.config.loop_playback
                    && layer.state == AnimationLayerState::Stopped
                    && layer.current_frame > 0.0
            }
            None => true,
        }
    }

    /// 获取活跃层数量
    pub fn active_layer_count(&self) -> usize {
        self.layers
            .iter()
            .filter(|l| l.is_enabled() && l.is_playing())
            .count()
    }
}

impl Default for AnimationLayerManager {
    fn default() -> Self {
        Self::new(4)
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::animation::VmdFile;
    use crate::skeleton::BoneLink;
    use std::path::PathBuf;

    fn resource_dir(sub: &str) -> PathBuf {
        PathBuf::from(env!("CARGO_MANIFEST_DIR"))
            .join("../common/src/main/resources/assets/mmdskin")
            .join(sub)
    }

    fn build_test_skeleton() -> BoneManager {
        let mut bm = BoneManager::new();
        let center = BoneLink::new("センター".to_string());
        let left_leg = BoneLink::new("左足ＩＫ".to_string());
        let mut right_shoulder = BoneLink::new("右肩".to_string());
        right_shoulder.parent_index = 0;
        let mut right_arm = BoneLink::new("右腕".to_string());
        right_arm.parent_index = 2;
        bm.add_bone(center);
        bm.add_bone(left_leg);
        bm.add_bone(right_shoulder);
        bm.add_bone(right_arm);
        bm
    }

    #[test]
    fn all_new_action_vmds_load_with_expected_frame_counts() {
        let expected = [
            ("walk.vmd", 40),
            ("jog.vmd", 24),
            ("run.vmd", 20),
            ("jump.vmd", 30),
            ("mine.vmd", 30),
            ("place.vmd", 24),
            ("hurt.vmd", 30),
            ("sit_down.vmd", 30),
            ("stand_up.vmd", 30),
            ("swingLeft.vmd", 24),
            ("Drink.vmd", 48),
            ("itemActive_minecraft.bow_Left_using.vmd", 9000),
            ("itemActive_minecraft.crossbow_Left_using.vmd", 9000),
            ("itemActive_minecraft.crossbow_Right_using.vmd", 9000),
            ("itemActive_minecraft.iron_sword_Right_swinging.vmd", 16),
            ("swim.vmd", 40),
        ];
        let dir = resource_dir("default_anim_new");
        for (name, max_frame) in expected {
            let vmd = VmdFile::load(dir.join(name))
                .unwrap_or_else(|e| panic!("Failed to load {}: {}", name, e));
            assert_eq!(
                vmd.max_frame(),
                max_frame,
                "Unexpected frame count for {}",
                name
            );
            assert!(
                !vmd.motion.bone_tracks.is_empty(),
                "{} should contain bone tracks",
                name
            );
        }
    }

    #[test]
    fn all_eight_ragdoll_death_vmds_load_and_hold_after_frame_22() {
        let files = [
            "death_01_supine_spread.vmd",
            "death_02_prone.vmd",
            "death_03_left_curl.vmd",
            "death_04_right_spread.vmd",
            "death_05_kneel_prone.vmd",
            "death_06_supine_tuck.vmd",
            "death_07_prone_reach.vmd",
            "death_08_supine_twist.vmd",
        ];
        let dir = resource_dir("default_ragdoll");
        for name in files {
            let vmd = VmdFile::load(dir.join(name))
                .unwrap_or_else(|e| panic!("Failed to load {}: {}", name, e));
            assert_eq!(vmd.max_frame(), 36, "Expected 36 frames for {}", name);
            for bone_name in vmd.motion.bone_track_names() {
                let f22 = vmd.motion.find_bone_transform(bone_name, 22, 0.0);
                let f36 = vmd.motion.find_bone_transform(bone_name, 36, 0.0);
                assert!(
                    (f22.translation - f36.translation).length() < 1e-3,
                    "{} bone {} moved after frame 22: {:?} vs {:?}",
                    name,
                    bone_name,
                    f22.translation,
                    f36.translation
                );
                assert!(
                    f22.orientation.dot(f36.orientation).abs() > 0.999,
                    "{} bone {} rotated after frame 22",
                    name,
                    bone_name
                );
            }
        }
    }

    #[test]
    fn all_17_new_vmds_exclude_physics_bones_and_unknown_morphs() {
        let forbidden_substrings = ["髪", "スカート", "マント", "耳", "リボン", "hair", "skirt"];
        let allowed_morphs = ["まばたき", "にこり", "あ"];

        let mut paths = Vec::new();
        for sub in ["default_anim_new", "default_ragdoll"] {
            let dir = resource_dir(sub);
            for entry in std::fs::read_dir(&dir).expect("read dir") {
                let path = entry.expect("entry").path();
                if path.extension().and_then(|e| e.to_str()) == Some("vmd") {
                    paths.push(path);
                }
            }
        }
        assert_eq!(paths.len(), 24, "Expected 24 new VMD files (16 actions + 8 ragdoll)");

        for path in paths {
            let vmd = VmdFile::load(&path).expect("load vmd");
            for bone_name in vmd.motion.bone_tracks.keys() {
                for bad in forbidden_substrings {
                    assert!(
                        !bone_name.contains(bad),
                        "{:?} should not drive physics bone {}",
                        path.file_name(),
                        bone_name
                    );
                }
            }
            for morph_name in vmd.motion.morph_tracks.keys() {
                assert!(
                    allowed_morphs.contains(&morph_name.as_str()),
                    "{:?} uses unexpected morph {}",
                    path.file_name(),
                    morph_name
                );
            }
        }
    }

    #[test]
    fn right_arm_bone_mask_preserves_leg_motion_from_base_layer() {
        let walk_vmd = VmdFile::load(resource_dir("default_anim_new").join("walk.vmd")).unwrap();
        let mine_vmd = VmdFile::load(resource_dir("default_anim_new").join("mine.vmd")).unwrap();
        let walk = Arc::new(VmdAnimation::from_vmd_file(walk_vmd));
        let mine = Arc::new(VmdAnimation::from_vmd_file(mine_vmd));

        let mut bm_walk_only = build_test_skeleton();
        let mut mm_walk_only = MorphManager::new();
        let mut walk_layer = AnimationLayer::new(0, "Base");
        walk_layer.set_animation(Some(Arc::clone(&walk)));
        walk_layer.play();
        walk_layer.seek_to(10.0);
        walk_layer.evaluate(&mut bm_walk_only, &mut mm_walk_only);
        let expected_leg_pos = bm_walk_only.get_bone(1).unwrap().animation_translate;
        let expected_leg_rot = bm_walk_only.get_bone(1).unwrap().animation_rotate;

        let mut bm_mine_only = build_test_skeleton();
        let mut mm_mine_only = MorphManager::new();
        let mut mine_only = AnimationLayer::new(1, "Action");
        mine_only.set_animation(Some(Arc::clone(&mine)));
        mine_only.play();
        mine_only.seek_to(10.0);
        mine_only.evaluate(&mut bm_mine_only, &mut mm_mine_only);
        let expected_arm_rot = bm_mine_only.get_bone(3).unwrap().animation_rotate;

        let mut bm_masked = build_test_skeleton();
        let mut mm_masked = MorphManager::new();
        let mut mgr = AnimationLayerManager::new(4);
        mgr.set_layer_animation(0, Some(walk));
        mgr.play_layer(0);
        mgr.seek_layer(0, 10.0);

        mgr.set_layer_animation(1, Some(mine));
        mgr.play_layer(1);
        mgr.seek_layer(1, 10.0);
        let mask: HashSet<usize> = [2usize, 3usize].into_iter().collect();
        mgr.get_layer_mut(1).unwrap().set_bone_mask(Some(mask));

        mgr.evaluate_normalized(&mut bm_masked, &mut mm_masked);

        let leg = bm_masked.get_bone(1).unwrap();
        assert!((leg.animation_translate - expected_leg_pos).length() < 1e-4);
        assert!(leg.animation_rotate.dot(expected_leg_rot).abs() > 0.9999);

        let arm = bm_masked.get_bone(3).unwrap();
        assert!(arm.animation_rotate.dot(expected_arm_rot).abs() > 0.9999);
    }

    #[test]
    fn layer_3_hurt_one_shot_finishes_and_clears_without_nans() {
        let hurt_vmd = VmdFile::load(resource_dir("default_anim_new").join("hurt.vmd")).unwrap();
        let hurt = Arc::new(VmdAnimation::from_vmd_file(hurt_vmd));

        let mut bm = build_test_skeleton();
        let mut mm = MorphManager::new();
        let mut mgr = AnimationLayerManager::new(4);
        mgr.set_layer_loop(3, false);
        mgr.transition_layer_to(3, Some(hurt), 0.04, &bm, &mm);

        assert!(!mgr.is_layer_finished(3));

        // 模拟 35 帧 @ 30fps（> 30 帧）
        for _ in 0..35 {
            mgr.update(1.0 / 30.0);
            mgr.evaluate_normalized(&mut bm, &mut mm);
            for i in 0..bm.bone_count() {
                let bone = bm.get_bone(i).unwrap();
                assert!(bone.animation_translate.is_finite());
                assert!(bone.animation_rotate.is_finite());
            }
        }

        assert!(mgr.is_layer_finished(3), "Non-looping hurt layer must report finished");
        mgr.transition_layer_to(3, None, 0.18, &bm, &mm);
        assert!(mgr.is_layer_finished(3));
        assert_eq!(mgr.active_layer_count(), 0);
    }

    #[test]
    fn updated_run_and_hand_vmds_use_tilted_apose_elbow_axis() {
        let files = [
            "jog.vmd",
            "run.vmd",
            "swingLeft.vmd",
            "Drink.vmd",
            "itemActive_minecraft.bow_Left_using.vmd",
            "itemActive_minecraft.iron_sword_Right_swinging.vmd",
            "swim.vmd",
        ];
        let dir = resource_dir("default_anim_new");
        for name in files {
            let vmd = VmdFile::load(dir.join(name)).expect("load vmd");
            let max_y = ["右ひじ", "左ひじ"]
                .iter()
                .filter_map(|bone| vmd.motion.bone_tracks.get(*bone))
                .flat_map(|track| track.keyframes.values())
                .map(|kf| kf.orientation.y.abs())
                .fold(0.0f32, f32::max);
            assert!(
                max_y > 0.05,
                "{} elbows should use tilted A-pose (x, ±y) axis, got max |y|={}",
                name,
                max_y
            );
        }
    }

    #[test]
    fn mine_and_place_preserve_lower_body_bones_in_vmd() {
        let dir = resource_dir("default_anim_new");
        for name in ["mine.vmd", "place.vmd"] {
            let vmd = VmdFile::load(dir.join(name)).unwrap();
            if vmd.motion.bone_tracks.contains_key("左足ＩＫ") {
                let f0 = vmd.motion.find_bone_transform("左足ＩＫ", 0, 0.0);
                for f in [5u32, 10, 15, 20] {
                    let fx = vmd.motion.find_bone_transform("左足ＩＫ", f, 0.0);
                    assert!(
                        (f0.translation - fx.translation).length() < 1e-3,
                        "{} should keep left leg IK stationary",
                        name
                    );
                }
            }
        }
    }

    #[test]
    fn cached_binding_key_distinguishes_distinct_managers_with_same_counts() {
        let mut bone_a = BoneManager::new();
        let mut bone_b = BoneManager::new();
        let mut morph_a = MorphManager::new();
        let mut morph_b = MorphManager::new();
        assert_ne!(bone_a.instance_id(), bone_b.instance_id());
        assert_ne!(morph_a.instance_id(), morph_b.instance_id());

        let bone_first = crate::skeleton::BoneLink::new("A".to_string());
        let bone_second = crate::skeleton::BoneLink::new("B".to_string());
        bone_a.add_bone(bone_first.clone());
        bone_a.add_bone(bone_second.clone());
        bone_b.add_bone(bone_second);
        bone_b.add_bone(bone_first);
        assert_eq!(bone_a.bone_count(), bone_b.bone_count());

        let mut motion = crate::animation::Motion::new();
        let mut track = crate::animation::BoneMotionTrack::new();
        track.insert_keyframe(crate::animation::BoneKeyframe::with_transform(
            0,
            glam::Vec3::new(1.0, 2.0, 3.0),
            glam::Quat::IDENTITY,
        ));
        motion.bone_tracks.insert("A".to_string(), track);
        let anim = VmdAnimation::from_motion(motion);
        let layer = AnimationLayer::new(0, "test");
        let binding_a = layer.get_or_compile_binding(&anim, &bone_a, &morph_a);
        let binding_b = layer.get_or_compile_binding(&anim, &bone_b, &morph_b);
        assert!(!Arc::ptr_eq(&binding_a, &binding_b));

        // 确认两套绑定各自驱动正确的骨骼下标（A 在 bone_a[0]，在 bone_b[1]）
        anim.evaluate_with_binding(0.0, 1.0, &binding_a, &mut bone_a, &mut morph_a);
        anim.evaluate_with_binding(0.0, 1.0, &binding_b, &mut bone_b, &mut morph_b);
        assert!((bone_a.get_bone(0).unwrap().animation_translate - glam::Vec3::new(1.0, 2.0, 3.0)).length() < 1e-4);
        assert!(bone_a.get_bone(1).unwrap().animation_translate.length() < 1e-4);
        assert!(bone_b.get_bone(0).unwrap().animation_translate.length() < 1e-4);
        assert!((bone_b.get_bone(1).unwrap().animation_translate - glam::Vec3::new(1.0, 2.0, 3.0)).length() < 1e-4);
    }
}
