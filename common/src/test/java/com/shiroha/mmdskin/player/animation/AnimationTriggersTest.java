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
}
