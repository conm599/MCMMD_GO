package com.shiroha.mmdskin.client.draw;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MmdRenderRouterMorphLodTest {

    @Test
    void shouldAlwaysEvaluateForInventoryAndLocalPlayer() {
        assertTrue(MmdRenderRouter.shouldEvaluateAnimationMorphs(true, false, true, 50, 8));
        assertTrue(MmdRenderRouter.shouldEvaluateAnimationMorphs(false, true, true, 50, 8));
    }

    @Test
    void shouldEvaluateWhenLimitDisabledOrNonPositiveOrRankUnknown() {
        assertTrue(MmdRenderRouter.shouldEvaluateAnimationMorphs(false, false, false, 50, 8));
        assertTrue(MmdRenderRouter.shouldEvaluateAnimationMorphs(false, false, true, 50, 0));
        assertTrue(MmdRenderRouter.shouldEvaluateAnimationMorphs(false, false, true, 50, -3));
        assertTrue(MmdRenderRouter.shouldEvaluateAnimationMorphs(false, false, true, -1, 8));
    }

    @Test
    void shouldGateCrowdModelsAtHighPrecisionLimitBoundary() {
        assertTrue(MmdRenderRouter.shouldEvaluateAnimationMorphs(false, false, true, 0, 8));
        assertTrue(MmdRenderRouter.shouldEvaluateAnimationMorphs(false, false, true, 7, 8));
        assertFalse(MmdRenderRouter.shouldEvaluateAnimationMorphs(false, false, true, 8, 8));
        assertFalse(MmdRenderRouter.shouldEvaluateAnimationMorphs(false, false, true, 25, 8));
    }
}
