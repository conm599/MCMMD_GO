/* 文件职责：验证同屏高精度上限降频间隔与视锥体回视野 delta 钳制。 */
package com.shiroha.mmdskin.client.frame;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class MmdFrameUpdaterPerfTest {
    @Test
    void computeEffectiveIntervalRespectsLimitAndOverflow() {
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
}
