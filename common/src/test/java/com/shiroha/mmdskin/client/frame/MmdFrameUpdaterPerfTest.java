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

        // 正常 LOD 累积帧（4 帧 * 0.05s = 0.20s）不应被钳到 0.10s
        deltas.clear();
        for (long f = 2L; f <= 5L; f++) {
            updater.updateOnce(f, target, snap, 0.05F, true, 4);
        }
        assertEquals(1, deltas.size());
        assertEquals(0.20F, deltas.get(0), 1e-5F, "正常 LOD 累积帧应保留真实 delta 避免慢动作");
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
    void likelyInViewKeepsNearbyAndFrontAndCullsFarBehind() {
        assertTrue(com.shiroha.mmdskin.client.draw.MmdRenderRouter.isLikelyInView(0, 0, -2, 0, 0, 1, 4.0));
        assertTrue(com.shiroha.mmdskin.client.draw.MmdRenderRouter.isLikelyInView(0, 0, 10, 0, 0, 1, 100.0));
        assertTrue(com.shiroha.mmdskin.client.draw.MmdRenderRouter.isLikelyInView(0, 0, -2.0, 0, 0, 1, 100.0));
        assertFalse(com.shiroha.mmdskin.client.draw.MmdRenderRouter.isLikelyInView(0, 0, -10, 0, 0, 1, 100.0));
    }
}
