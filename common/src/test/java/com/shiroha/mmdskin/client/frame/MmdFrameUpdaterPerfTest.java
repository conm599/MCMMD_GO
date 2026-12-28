/* 文件职责：验证同屏高精度上限降频间隔与视锥体回视野 delta 钳制。 */
package com.shiroha.mmdskin.client.frame;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MmdFrameUpdaterPerfTest {
    @Test
    void computeEffectiveIntervalRespectsLimitAndOverflow() {
        assertEquals(1, MmdFrameUpdater.computeEffectiveInterval(1, -1, true, 16));
        assertEquals(1, MmdFrameUpdater.computeEffectiveInterval(1, 0, true, 16));
        assertEquals(1, MmdFrameUpdater.computeEffectiveInterval(1, 15, true, 16));
        assertEquals(2, MmdFrameUpdater.computeEffectiveInterval(1, 16, true, 16));
        assertEquals(3, MmdFrameUpdater.computeEffectiveInterval(1, 24, true, 16));
        assertEquals(4, MmdFrameUpdater.computeEffectiveInterval(1, 32, true, 16));
        assertEquals(1, MmdFrameUpdater.computeEffectiveInterval(1, 40, false, 16));
        assertEquals(4, MmdFrameUpdater.computeEffectiveInterval(4, 16, true, 16));
    }

    @Test
    void clampResumedDeltaCapsLargeSpikes() {
        assertEquals(0.0F, MmdFrameUpdater.clampResumedDelta(-1.0F));
        assertEquals(0.0F, MmdFrameUpdater.clampResumedDelta(Float.NaN));
        assertEquals(0.05F, MmdFrameUpdater.clampResumedDelta(0.05F), 1e-6F);
        assertEquals(0.10F, MmdFrameUpdater.clampResumedDelta(0.75F), 1e-6F);
    }

    @Test
    void resumeFromCullClampsDeltaOnceAndDoesNotSlowNormalLod() {
        java.util.List<Float> deltas = new java.util.ArrayList<>();
        FrameUpdateTarget target = (snapshot, delta) -> deltas.add(delta);
        MmdFrameUpdater updater = new MmdFrameUpdater();
        var snap = new com.shiroha.mmdskin.client.frame.MmdRenderSnapshot(
                java.util.UUID.randomUUID(),
                new com.shiroha.mmdskin.client.model.ModelKey("m", "e", com.shiroha.mmdskin.client.model.ModelKey.Usage.ENTITY),
                com.shiroha.mmdskin.client.frame.MmdEntityPose.standing(),
                com.shiroha.mmdskin.client.animation.MmdAnimationIntent.none(),
                new com.shiroha.mmdskin.client.frame.MmdModelMotion(0, 0, 0, 0, true),
                com.shiroha.mmdskin.client.frame.ModelTransform.identity(),
                com.shiroha.mmdskin.client.frame.MmdRenderSnapshot.Visibility.OPAQUE,
                false,
                0xF000F0,
                10000.0D,
                com.shiroha.mmdskin.client.frame.MmdRenderSnapshot.Context.WORLD);

        updater.markCulled(target);
        assertTrue(updater.updateOnce(1L, target, snap, 0.50F, true, 1));
        assertEquals(0.10F, deltas.get(0), 1e-6F, "恢复视野首帧应钳制 delta");

        // 正常 LOD 累积帧（4 帧 * 0.05s = 0.20s）不应被钳到 0.10s；
        // 先跑完可能的首次错峰周期，再校验完整 4 帧周期。
        long frame = 2L;
        for (int i = 0; i < 4; i++, frame++) {
            updater.updateOnce(frame, target, snap, 0.05F, true, 4);
        }
        deltas.clear();
        for (int i = 0; i < 4; i++, frame++) {
            updater.updateOnce(frame, target, snap, 0.05F, true, 4);
        }
        assertEquals(1, deltas.size());
        assertEquals(0.20F, deltas.get(0), 1e-5F, "正常 LOD 累积帧应保留真实 delta 避免慢动作");
    }

    @Test
    void lodStaggeringSpreadsInitialBatchAcrossFramesWithoutSkippingFrameOne() {
        MmdFrameUpdater updater = new MmdFrameUpdater();
        var snap = new com.shiroha.mmdskin.client.frame.MmdRenderSnapshot(
                java.util.UUID.randomUUID(),
                new com.shiroha.mmdskin.client.model.ModelKey("m", "stagger", com.shiroha.mmdskin.client.model.ModelKey.Usage.ENTITY),
                com.shiroha.mmdskin.client.frame.MmdEntityPose.standing(),
                com.shiroha.mmdskin.client.animation.MmdAnimationIntent.none(),
                new com.shiroha.mmdskin.client.frame.MmdModelMotion(0, 0, 0, 0, true),
                com.shiroha.mmdskin.client.frame.ModelTransform.identity(),
                com.shiroha.mmdskin.client.frame.MmdRenderSnapshot.Visibility.OPAQUE,
                false,
                0xF000F0,
                10000.0D,
                com.shiroha.mmdskin.client.frame.MmdRenderSnapshot.Context.WORLD);

        FrameUpdateTarget[] targets = new FrameUpdateTarget[4];
        for (int i = 0; i < 4; i++) {
            final long seed = i;
            targets[i] = new FrameUpdateTarget() {
                @Override
                public void update(MmdRenderSnapshot snapshot, float deltaSeconds) {
                }

                @Override
                public long lodStaggerSeed() {
                    return seed;
                }
            };
        }

        // 第 1 帧所有实体都必须立即初始化更新（防止刚刷出 T-pose）
        for (FrameUpdateTarget t : targets) {
            assertTrue(updater.updateOnce(1L, t, snap, 0.05F, true, 4));
        }
        // 第 2~5 帧每个帧槽恰好只有 1 个实体触发更新，完全错峰
        for (long f = 2L; f <= 5L; f++) {
            int updatedThisFrame = 0;
            for (FrameUpdateTarget t : targets) {
                if (updater.updateOnce(f, t, snap, 0.05F, true, 4)) {
                    updatedThisFrame++;
                }
            }
            assertEquals(1, updatedThisFrame, "第 " + f + " 帧应恰好有 1 个错峰实体更新");
        }
    }

    @Test
    void twoPhasePrePhysicsTracksAndResetsPendingAcrossCancelledFrames() {
        MmdFrameUpdater updater = new MmdFrameUpdater();
        var snap = new com.shiroha.mmdskin.client.frame.MmdRenderSnapshot(
                java.util.UUID.randomUUID(),
                new com.shiroha.mmdskin.client.model.ModelKey("m", "phase", com.shiroha.mmdskin.client.model.ModelKey.Usage.ENTITY),
                com.shiroha.mmdskin.client.frame.MmdEntityPose.standing(),
                com.shiroha.mmdskin.client.animation.MmdAnimationIntent.none(),
                new com.shiroha.mmdskin.client.frame.MmdModelMotion(0, 0, 0, 0, true),
                com.shiroha.mmdskin.client.frame.ModelTransform.identity(),
                com.shiroha.mmdskin.client.frame.MmdRenderSnapshot.Visibility.OPAQUE,
                false,
                0xF000F0,
                4.0D,
                com.shiroha.mmdskin.client.frame.MmdRenderSnapshot.Context.WORLD);
        FrameUpdateTarget t1 = (s, d) -> {};
        assertEquals(0.05F, updater.updateOncePrePhysics(1L, t1, snap, 0.05F, false, 1), 1e-6F);
        // 同一帧重复提交必须去重跳过
        assertEquals(-1.0F, updater.updateOncePrePhysics(1L, t1, snap, 0.05F, false, 1), 1e-6F);
        var drained = updater.drainPendingPostPhysics();
        assertEquals(1, drained.size());
        assertEquals(0.05F, drained.get(0).deltaSeconds(), 1e-6F);
        assertTrue(updater.drainPendingPostPhysics().isEmpty());

        // 模拟帧取消：第 2 帧登记了但没 drain，直接进入第 3 帧应自动清空旧列表
        assertEquals(0.04F, updater.updateOncePrePhysics(2L, t1, snap, 0.04F, false, 1), 1e-6F);
        assertEquals(0.03F, updater.updateOncePrePhysics(3L, t1, snap, 0.03F, false, 1), 1e-6F);
        var afterCancel = updater.drainPendingPostPhysics();
        assertEquals(1, afterCancel.size());
        assertEquals(0.03F, afterCancel.get(0).deltaSeconds(), 1e-6F);
    }

    @Test
    void markSkippedAndPostInitCullDoNotBypassLodIntervalAndClampDeltaOnce() {
        java.util.List<Float> deltas = new java.util.ArrayList<>();
        FrameUpdateTarget target = (snapshot, delta) -> deltas.add(delta);
        MmdFrameUpdater updater = new MmdFrameUpdater();
        var snap = new com.shiroha.mmdskin.client.frame.MmdRenderSnapshot(
                java.util.UUID.randomUUID(),
                new com.shiroha.mmdskin.client.model.ModelKey("m", "e2", com.shiroha.mmdskin.client.model.ModelKey.Usage.ENTITY),
                com.shiroha.mmdskin.client.frame.MmdEntityPose.standing(),
                com.shiroha.mmdskin.client.animation.MmdAnimationIntent.none(),
                new com.shiroha.mmdskin.client.frame.MmdModelMotion(0, 0, 0, 0, true),
                com.shiroha.mmdskin.client.frame.ModelTransform.identity(),
                com.shiroha.mmdskin.client.frame.MmdRenderSnapshot.Visibility.OPAQUE,
                false,
                0xF000F0,
                10000.0D,
                com.shiroha.mmdskin.client.frame.MmdRenderSnapshot.Context.WORLD);

        // 先完成一次更新（已初始化）
        assertTrue(updater.updateOnce(1L, target, snap, 0.05F, false, 1));
        deltas.clear();

        // 预算超限跳过后再回来：在 interval=4 下不能首帧击穿 LOD，必须等攒满 4 帧，且恢复当次钳制 delta
        updater.markSkipped(target);
        assertFalse(updater.updateOnce(2L, target, snap, 0.05F, true, 4));
        assertFalse(updater.updateOnce(3L, target, snap, 0.05F, true, 4));
        assertFalse(updater.updateOnce(4L, target, snap, 0.05F, true, 4));
        assertTrue(updater.updateOnce(5L, target, snap, 0.05F, true, 4));
        assertEquals(1, deltas.size());
        assertEquals(0.10F, deltas.get(0), 1e-6F, "恢复后首更新应钳制 delta 防弹飞");

        // 视锥剔除恢复（已初始化过）也不击穿 LOD
        deltas.clear();
        updater.markCulled(target);
        assertFalse(updater.updateOnce(6L, target, snap, 0.05F, true, 4));
        assertFalse(updater.updateOnce(7L, target, snap, 0.05F, true, 4));
        assertFalse(updater.updateOnce(8L, target, snap, 0.05F, true, 4));
        assertTrue(updater.updateOnce(9L, target, snap, 0.05F, true, 4));
        assertEquals(1, deltas.size());
        assertEquals(0.10F, deltas.get(0), 1e-6F);
    }

    @Test
    void budgetCoordinatorComputesPriorityFirstRanks() {
        PhysicsBudgetCoordinator coord = new PhysicsBudgetCoordinator();
        coord.beginFrame(2);
        coord.record(10L, 100.0, false);
        coord.record(20L, 4.0, false);
        coord.record(30L, 900.0, true);
        coord.finishFrame();

        assertEquals(0, coord.rankOf(30L));
        assertEquals(1, coord.rankOf(20L));
        assertEquals(2, coord.rankOf(10L));
        assertEquals(-1, coord.rankOf(99L));
    }

    @Test
    void likelyInViewKeepsNearbyAndFrontAndCullsFarBehindAndOutsideCone() {
        assertTrue(com.shiroha.mmdskin.client.draw.MmdRenderRouter.isLikelyInView(0, 0, -2, 0, 0, 1, 4.0));
        assertTrue(com.shiroha.mmdskin.client.draw.MmdRenderRouter.isLikelyInView(0, 0, 10, 0, 0, 1, 100.0));
        // 身后 2 格、距离 10 格（侧面 > 90°）旧半球逻辑会漏网，新圆锥 FOV 剔除应正确裁掉
        assertFalse(com.shiroha.mmdskin.client.draw.MmdRenderRouter.isLikelyInView(0, 0, -2.0, 0, 0, 1, 100.0));
        assertFalse(com.shiroha.mmdskin.client.draw.MmdRenderRouter.isLikelyInView(0, 0, -10, 0, 0, 1, 100.0));
        // 正侧方 90° 远处生物（dot=0）在圆锥余弦剔除下应被裁掉，而在窄视角 45° 内仍可见
        assertFalse(com.shiroha.mmdskin.client.draw.MmdRenderRouter.isLikelyInView(20, 0, 0, 0, 0, 1, 400.0));
        assertTrue(com.shiroha.mmdskin.client.draw.MmdRenderRouter.isLikelyInView(10, 0, 10, 0, 0, 1, 200.0));
    }
}
