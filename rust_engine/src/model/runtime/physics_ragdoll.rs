//! Bullet3 物理模拟与死亡布娃娃桥接。

use crate::physics::MMDPhysics;
use glam::{Mat4, Vec3};

use super::MmdModel;

impl MmdModel {
    /// 是否挂载了死亡布娃娃（用于禁止共享布娃娃进入外层 rayon 批处理）。
    #[inline]
    pub fn has_ragdoll(&self) -> bool {
        self.ragdoll.is_some()
    }

    pub fn init_physics(&mut self) -> bool {
        if self.rigid_bodies.is_empty() {
            log::debug!("模型没有刚体数据，跳过物理初始化");
            return false;
        }

        let mut physics = match MMDPhysics::new() {
            Some(p) => p,
            None => {
                log::error!("[Bullet3] 物理世界创建失败，跳过物理初始化");
                return false;
            }
        };

        // 收集骨骼变换（复用缓冲区）
        let bone_count = self.bone_manager.bone_count();
        self.physics_bone_transforms_buf
            .resize(bone_count, Mat4::IDENTITY);
        for i in 0..bone_count {
            self.physics_bone_transforms_buf[i] = self.bone_manager.get_global_transform(i);
        }

        physics.build_physics(
            &self.rigid_bodies,
            &self.joints,
            &self.physics_bone_transforms_buf,
        );
        physics.init_proxy_colliders(&self.bone_manager, &self.physics_bone_transforms_buf);
        physics.initialize(&self.physics_bone_transforms_buf);
        physics.set_riding_mode(self.riding_mode);
        physics.set_ragdoll_active(self.ragdoll.is_some());

        self.physics = Some(physics);
        self.physics_enabled = true;
        self.physics_init_failed = false;
        true
    }

    /// 重置物理系统
    pub fn reset_physics(&mut self) {
        if let Some(ref mut physics) = self.physics {
            physics.reset();
        }
    }

    /// 启用/禁用物理
    pub fn set_physics_enabled(&mut self, enabled: bool) {
        self.physics_enabled = enabled;
    }

    /// 同步当前实体是否处于骑乘态（仅骑乘且双腿坐平时启用 Bullet 原生腿部代理胶囊）
    pub fn set_riding_mode(&mut self, riding: bool) {
        self.riding_mode = riding;
        if let Some(ref mut physics) = self.physics {
            physics.set_riding_mode(riding);
        }
    }

    /// 获取物理是否启用
    pub fn is_physics_enabled(&self) -> bool {
        self.physics_enabled && self.physics.is_some()
    }

    /// 获取物理系统是否已初始化
    /// 启用死亡布娃娃（从当前骨骼姿势构建刚体）
    ///
    /// 调用时机：骨骼全局矩阵为死亡姿势时（Java 在实体死亡的下一帧 Update 之前）。
    /// v1 仅支持 PMX 模型（VRM 走独立 vrm_runtime 管线）。
    pub fn enable_ragdoll(&mut self, params: crate::ragdoll::RagdollParams) -> bool {
        if self.is_vrm {
            log::debug!("[Ragdoll] VRM 模型暂不支持布娃娃");
            return false;
        }
        if self.ragdoll.is_some() {
            return true;
        }
        match crate::ragdoll::MmdRagdoll::new(self, params) {
            Some(ragdoll) => {
                self.bone_manager
                    .set_ragdoll_bone_indices(ragdoll.ragdoll_bone_indices());
                self.ragdoll = Some(ragdoll);
                self.ragdoll_frozen = false;
                if let Some(ref mut physics) = self.physics {
                    physics.set_ragdoll_active(true);
                    physics.clear_dynamic_velocities();
                }
                true
            }
            None => false,
        }
    }

    /// 禁用并拆除布娃娃（骨骼恢复动画驱动）
    pub fn disable_ragdoll(&mut self) {
        if self.ragdoll.take().is_some() {
            self.bone_manager.clear_ragdoll_bone_indices();
        }
        self.ragdoll_frozen = false;
        if let Some(ref mut physics) = self.physics {
            physics.set_ragdoll_active(false);
        }
    }

    /// 布娃娃是否激活
    pub fn is_ragdoll_active(&self) -> bool {
        self.ragdoll.is_some()
    }

    /// 布娃娃是否已倒地完全静止（线速度与角速度均接近 0，可提前冻结物理省 CPU）
    pub fn is_ragdoll_settled(&self) -> bool {
        self.ragdoll.as_ref().is_some_and(|r| r.is_settled())
    }

    /// 设置布娃娃地面高度（模型局部单位）；若地板明显降低则自动唤醒冻结尸体
    pub fn ragdoll_set_ground_y(&mut self, ground_local_y: f32) {
        if let Some(ref mut ragdoll) = self.ragdoll {
            let lowered = ground_local_y.is_finite() && ground_local_y < ragdoll.ground_y() - 0.15;
            ragdoll.set_ground_y(ground_local_y);
            if lowered && self.ragdoll_frozen {
                self.ragdoll_frozen = false;
                ragdoll.set_frozen(false);
                ragdoll.set_shared_frozen(false);
            }
        }
    }

    /// 施加速度增量（世界 m/s + yaw，内部换算到模型局部 Bullet 空间）
    pub fn ragdoll_apply_world_velocity_delta(
        &mut self,
        vx: f32,
        vy: f32,
        vz: f32,
        yaw: f32,
        world_to_model_scale: f32,
        upper_body_only: bool,
    ) {
        let Some(ragdoll) = self.ragdoll.as_mut() else {
            return;
        };
        // 世界 → 模型局部（R^T·v，R 与 set_model_position_and_yaw 的旋转一致）
        if !vx.is_finite() || !vy.is_finite() || !vz.is_finite() || !yaw.is_finite() {
            return;
        }
        let cos_y = yaw.cos();
        let sin_y = yaw.sin();
        let lx = cos_y * vx + sin_y * vz;
        let lz = -sin_y * vx + cos_y * vz;
        let scale = if world_to_model_scale.is_finite() && world_to_model_scale > 1e-6 {
            world_to_model_scale
        } else {
            0.09
        };
        let delta = Vec3::new(lx / scale, vy / scale, -lz / scale);
        if self.ragdoll_frozen && delta.length_squared() > 1e-4 {
            self.ragdoll_frozen = false;
            ragdoll.set_frozen(false);
            ragdoll.set_shared_frozen(false);
        }
        ragdoll.apply_velocity_delta(delta, upper_body_only);
    }

    /// 布娃娃调试信息（JSON）
    /// 冻结/解冻布娃娃（冻结 = 姿势保持 + 跳过步进，性能保持期用）
    pub fn set_ragdoll_frozen(&mut self, frozen: bool) {
        self.ragdoll_frozen = frozen;
        if let Some(ref mut ragdoll) = self.ragdoll {
            ragdoll.set_frozen(frozen);
            ragdoll.set_shared_frozen(frozen);
        }
    }

    pub fn is_ragdoll_shared_woken(&self) -> bool {
        self.ragdoll.as_ref().is_some_and(|r| r.is_shared_woken())
    }

    pub fn ragdoll_probe_world_bodies(&self, out_flat: &mut [f32]) -> usize {
        self.ragdoll
            .as_ref()
            .map_or(0, |r| r.probe_world_bodies(out_flat))
    }

    pub fn ragdoll_apply_world_body_impulses(&mut self, impulses_flat: &[f32]) {
        if let Some(ref mut ragdoll) = self.ragdoll {
            if !impulses_flat.is_empty() && self.ragdoll_frozen {
                self.ragdoll_frozen = false;
                ragdoll.set_frozen(false);
                ragdoll.set_shared_frozen(false);
            }
            ragdoll.apply_world_body_impulses(impulses_flat);
        }
    }

    pub fn ragdoll_apply_world_explosion(
        &mut self,
        cx: f32,
        cy: f32,
        cz: f32,
        radius: f32,
        tier: i32,
    ) {
        if let Some(ref mut ragdoll) = self.ragdoll {
            if self.ragdoll_frozen {
                self.ragdoll_frozen = false;
                ragdoll.set_frozen(false);
                ragdoll.set_shared_frozen(false);
            }
            ragdoll.apply_world_explosion(cx, cy, cz, radius, tier);
        }
    }

    pub fn ragdoll_debug_info(&self) -> String {
        match &self.ragdoll {
            Some(r) => r.debug_info(),
            None => String::from("{\"active\": false}"),
        }
    }

    /// 获取布娃娃身体中心点（右手模型局部坐标）
    pub fn ragdoll_center_local_pos(&self) -> Option<Vec3> {
        self.ragdoll.as_ref().and_then(|r| r.center_local_pos())
    }

    pub fn has_physics(&self) -> bool {
        self.physics.is_some()
    }

    /// 更新物理模拟（Bullet3）
    ///
    /// 流程：sync_bodies → stepSimulation → sync_bones
    /// 所有中间数据复用预分配缓冲区，零堆分配。
    pub fn update_physics(&mut self, delta_time: f32) {
        let config = crate::physics::config::get_config();

        // 全局开关 + per-model 开关双重检查
        if !config.enabled || !self.physics_enabled || self.physics.is_none() {
            return;
        }

        // 若「启用关节约束」在运行时被切换，重建物理世界使约束状态立即生效
        if self
            .physics
            .as_ref()
            .is_some_and(|p| p.joints_enabled() != config.joints_enabled)
        {
            self.init_physics();
            if self.physics.is_none() {
                return;
            }
        }

        // 收集骨骼变换（复用缓冲区，resize + 索引赋值避免 push 分支开销）
        let bone_count = self.bone_manager.bone_count();
        self.physics_bone_transforms_buf
            .resize(bone_count, Mat4::IDENTITY);
        for i in 0..bone_count {
            self.physics_bone_transforms_buf[i] = self.bone_manager.get_global_transform(i);
        }

        let model_transform = self.model_transform;

        // 拆分借用：先取出 physics 避免同时借用 self
        let Some(mut physics) = self.physics.take() else {
            return;
        };

        // 1+2. 统一物理步进（子步插值跟骨 + Bullet 原生代理胶囊 + 6DOF 关节同轮次收敛）
        physics.step_physics_with_bones(
            &self.physics_bone_transforms_buf,
            &self.bone_manager,
            delta_time,
            model_transform,
            &config,
        );

        // 3. 按父子拓扑顺序同步物理结果回骨骼（复用内部缓冲区）
        let dynamic_bone_transforms = physics.get_dynamic_bone_transforms(
            &mut self.physics_bone_transforms_buf,
            &self.bone_manager,
            &config,
        );

        for &(bone_idx, transform) in dynamic_bone_transforms {
            self.bone_manager
                .set_global_transform_physics(bone_idx, transform);
        }

        let physics_bone_indices = physics.get_dynamic_bone_indices();
        self.bone_manager
            .set_physics_bone_indices(physics_bone_indices);
        self.bone_manager
            .update_non_physics_children(physics_bone_indices);

        // 归还所有权
        self.physics = Some(physics);
    }

    /// 结束物理更新，清除物理骨骼保护
    /// 在 tick_animation 结束时调用
    pub(super) fn end_physics_update(&mut self) {
        self.bone_manager.clear_physics_bone_indices();
    }

    /// 获取物理调试信息（JSON 格式）
    pub fn get_physics_debug_info(&self) -> String {
        use crate::physics::PhysicsMode;

        if let Some(ref physics) = self.physics {
            let mut info = String::from("{\n");

            // 刚体信息
            info.push_str("  \"rigid_bodies\": [\n");
            for (i, rb) in physics.rigid_bodies.iter().enumerate() {
                let type_str = match rb.physics_mode {
                    PhysicsMode::FollowBone => "FollowBone",
                    PhysicsMode::Physics => "Physics",
                    PhysicsMode::PhysicsWithBone => "PhysicsWithBone",
                };
                let escaped_name = rb.name.replace('\\', "\\\\").replace('"', "\\\"");
                info.push_str(&format!(
                    "    {{\"index\": {}, \"name\": \"{}\", \"type\": \"{}\", \"bone\": {}, \"mass\": {:.3}}}",
                    i, escaped_name, type_str, rb.bone_index, rb.mass
                ));
                if i < physics.rigid_bodies.len() - 1 {
                    info.push_str(",\n");
                } else {
                    info.push('\n');
                }
            }
            info.push_str("  ],\n");

            // 统计信息
            let kinematic_count = physics
                .rigid_bodies
                .iter()
                .filter(|rb| rb.physics_mode == PhysicsMode::FollowBone)
                .count();
            let dynamic_count = physics
                .rigid_bodies
                .iter()
                .filter(|rb| rb.physics_mode == PhysicsMode::Physics)
                .count();
            let dynamic_bone_count = physics
                .rigid_bodies
                .iter()
                .filter(|rb| rb.physics_mode == PhysicsMode::PhysicsWithBone)
                .count();

            info.push_str(&format!(
                "  \"stats\": {{\"total_rb\": {}, \"kinematic\": {}, \"dynamic\": {}, \"dynamic_bone\": {}, \"joints\": {}}}\n",
                physics.rigid_bodies.len(), kinematic_count, dynamic_count, dynamic_bone_count, physics.joint_count()
            ));

            info.push('}');
            info
        } else {
            String::from("{\"error\": \"no physics\"}")
        }
    }
}
