package com.shiroha.mmdskin.client.frame;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PhysicsBudgetCoordinatorTest {
    @Test
    void allowsNearestModelsAndAlwaysPrioritizesLocalPlayer() {
        PhysicsBudgetCoordinator budget = new PhysicsBudgetCoordinator();
        // 首帧预热默认放行
        budget.beginFrame(2);
        assertTrue(budget.isAllowed(10L));

        budget.record(1L, 100.0D, false);
        budget.record(2L, 4.0D, false);
        budget.record(99L, 900.0D, true);
        budget.finishFrame();

        // 下一帧配额为 2：高优先本地玩家(99) + 最近的非本地(2) 允许物理，远处的(1)被限制
        budget.beginFrame(2);
        assertTrue(budget.isAllowed(99L));
        assertTrue(budget.isAllowed(2L));
        assertFalse(budget.isAllowed(1L));
    }

    @Test
    void visibleBudgetUsesTieBreakerAndHysteresisToPreventBoundaryFlicker() {
        PhysicsBudgetCoordinator budget = new PhysicsBudgetCoordinator();
        // 第一帧：1 与 2 距离相同（平局按 modelInstanceId 排序，1 胜出）；3 排在边界外
        budget.beginFrame(2, 2);
        budget.record(20L, 100.0D, false);
        budget.record(10L, 100.0D, false);
        budget.record(30L, 100.0D, false);
        budget.finishFrame();

        budget.beginFrame(2, 2);
        assertTrue(budget.isVisibleAllowed(10L));
        assertTrue(budget.isVisibleAllowed(20L));
        assertFalse(budget.isVisibleAllowed(30L));
        // 新出现的模型（不在上一帧 ranks 里）在名额已满时等待下一帧参与排序，不挤掉边界
        assertFalse(budget.isVisibleAllowed(40L));

        // 边界微动：30 挤近到 90（> 100 * 0.80 = 80），上一帧可见的 10 和 20 仍凭借迟滞带稳住
        budget.record(10L, 100.0D, false);
        budget.record(20L, 100.0D, false);
        budget.record(30L, 90.0D, false);
        budget.finishFrame();

        budget.beginFrame(2, 2);
        assertTrue(budget.isVisibleAllowed(10L));
        assertTrue(budget.isVisibleAllowed(20L));
        assertFalse(budget.isVisibleAllowed(30L));

        // 明显靠近：30 走到 70（< 100 * 0.80 = 80），才真正取代 20（同距离下 10 的 ID 更小留着）
        budget.record(10L, 100.0D, false);
        budget.record(20L, 100.0D, false);
        budget.record(30L, 70.0D, false);
        budget.finishFrame();

        budget.beginFrame(2, 2);
        assertTrue(budget.isVisibleAllowed(10L));
        assertTrue(budget.isVisibleAllowed(30L));
        assertFalse(budget.isVisibleAllowed(20L));
    }

    @Test
    void visibleBudgetAllowsNewModelFirstFrameWhenSlotsAreNotFull() {
        PhysicsBudgetCoordinator budget = new PhysicsBudgetCoordinator();
        budget.beginFrame(2, 5);
        budget.record(1L, 4.0D, false);
        budget.record(2L, 9.0D, false);
        budget.finishFrame();

        budget.beginFrame(2, 5);
        assertTrue(budget.isVisibleAllowed(1L));
        assertTrue(budget.isVisibleAllowed(999L));
    }

    @Test
    void visibleBudgetPrioritizesLivingEntitiesOverCloserCorpsesWhilePhysicsRemainsDistanceBased() {
        PhysicsBudgetCoordinator budget = new PhysicsBudgetCoordinator();
        budget.beginFrame(2, 2);
        // 两具贴身尸体（距离 1）+ 两个稍远活体（距离 25、36）
        budget.record(101L, 1.0D, false, true);
        budget.record(102L, 1.0D, false, true);
        budget.record(201L, 25.0D, false, false);
        budget.record(202L, 36.0D, false, false);
        budget.finishFrame();

        budget.beginFrame(2, 2);
        // 可见名额：活体永远优先于尸体（与 FrameRenderQueue.TRUNCATE_ORDER 一致）
        assertTrue(budget.isVisibleAllowed(201L));
        assertTrue(budget.isVisibleAllowed(202L));
        assertFalse(budget.isVisibleAllowed(101L));
        assertFalse(budget.isVisibleAllowed(102L));
        // 物理配额：仍按距离让贴身尸体竞争（避免倒地瞬间失去物理）
        assertTrue(budget.isAllowed(101L));
        assertTrue(budget.isAllowed(102L));
        assertFalse(budget.isAllowed(201L));
    }
}
