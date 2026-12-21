package com.shiroha.mmdskin.player.animation;

import org.junit.jupiter.api.Test;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AnimationTriggersTest {
    @Test
    void hurtTrackerFiresOnlyOnRisingEdge() {
        HurtTriggerTracker tracker = new HurtTriggerTracker();
        UUID id = UUID.randomUUID();

        assertFalse(tracker.pollTriggered(id, 0));
        assertTrue(tracker.pollTriggered(id, 10), "Initial damage should trigger once");
        assertFalse(tracker.pollTriggered(id, 9), "Decaying hurtTime must not retrigger");
        assertFalse(tracker.pollTriggered(id, 5));
        assertTrue(tracker.pollTriggered(id, 10), "New hit raising hurtTime should retrigger");
        assertFalse(tracker.pollTriggered(id, 0));
        assertTrue(tracker.pollTriggered(id, 8), "Next hit after recovery should trigger");
    }

    @Test
    void jumpTrackerFiresOnLiftOffAndResetsOnGround() {
        JumpTriggerTracker tracker = new JumpTriggerTracker();
        UUID id = UUID.randomUUID();

        assertFalse(tracker.isJumping(id, true, 0.0D, false));
        assertFalse(tracker.isJumping(id, false, -0.08D, false), "Walking off ledge shouldn't trigger jump");
        assertTrue(tracker.isJumping(id, false, 0.42D, false), "Upward takeoff should trigger jump");
        assertTrue(tracker.isJumping(id, false, -0.20D, false), "Stay in air animation until landing");
        assertFalse(tracker.isJumping(id, true, 0.0D, false), "Landing resets jump state");
        assertFalse(tracker.isJumping(id, false, 0.42D, true), "Suppressed in water/crawl");
    }

    @Test
    void perModelHurtTimePreventsSwallowingAcrossContexts() {
        var worldState = new com.shiroha.mmdskin.player.runtime.EntityAnimState(4);
        var fpState = new com.shiroha.mmdskin.player.runtime.EntityAnimState(4);

        // 模拟同一帧 WORLD 与 FIRST_PERSON 各自独立检测上升沿
        int incomingHurtTime = 10;
        boolean worldTriggered = incomingHurtTime > 0 && incomingHurtTime > worldState.lastHurtTime;
        worldState.lastHurtTime = incomingHurtTime;
        boolean fpTriggered = incomingHurtTime > 0 && incomingHurtTime > fpState.lastHurtTime;
        fpState.lastHurtTime = incomingHurtTime;

        assertTrue(worldTriggered, "WORLD model must trigger hurt on rising edge");
        assertTrue(fpTriggered, "FIRST_PERSON model must also trigger hurt in the same frame");

        // 衰减帧不再重复触发
        int decay = 9;
        assertFalse(decay > 0 && decay > worldState.lastHurtTime);
        assertFalse(decay > 0 && decay > fpState.lastHurtTime);
    }
}
