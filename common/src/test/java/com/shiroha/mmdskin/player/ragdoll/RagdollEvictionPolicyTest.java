package com.shiroha.mmdskin.player.ragdoll;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RagdollEvictionPolicyTest {

    @Test
    void secondsModeEvictsOnlyAfterDurationExpires() {
        assertEquals(RagdollEvictionPolicy.Reason.KEEP,
                RagdollEvictionPolicy.evaluateEviction("SECONDS", 1_000L, 61_000L, 60L,
                        true, 0, 0, 0, 0, 0, 0, 48.0));
        assertEquals(RagdollEvictionPolicy.Reason.EXPIRED,
                RagdollEvictionPolicy.evaluateEviction("SECONDS", 1_000L, 61_001L, 60L,
                        true, 0, 0, 0, 0, 0, 0, 48.0));
    }

    @Test
    void foreverModeNeverEvictsByTimeOrDistance() {
        assertEquals(RagdollEvictionPolicy.Reason.KEEP,
                RagdollEvictionPolicy.evaluateEviction("FOREVER", 0L, Long.MAX_VALUE / 2, 1L,
                        true, 10_000, 0, 0, 0, 0, 0, 1.0));
    }

    @Test
    void nearbyModeEvictsBeyondRadiusAndKeepsWithoutPlayerOrNaNRadius() {
        assertEquals(RagdollEvictionPolicy.Reason.KEEP,
                RagdollEvictionPolicy.evaluateEviction("NEARBY", 0L, 0L, 60L,
                        true, 48.0, 0.0, 0.0, 0.0, 0.0, 0.0, 48.0));
        assertEquals(RagdollEvictionPolicy.Reason.OUT_OF_RANGE,
                RagdollEvictionPolicy.evaluateEviction("NEARBY", 0L, 0L, 60L,
                        true, 48.1, 0.0, 0.0, 0.0, 0.0, 0.0, 48.0));
        assertEquals(RagdollEvictionPolicy.Reason.KEEP,
                RagdollEvictionPolicy.evaluateEviction("NEARBY", 0L, 0L, 60L,
                        false, 500.0, 0.0, 0.0, 0.0, 0.0, 0.0, 48.0));
        assertEquals(RagdollEvictionPolicy.Reason.KEEP,
                RagdollEvictionPolicy.evaluateEviction("NEARBY", 0L, 0L, 60L,
                        true, 500.0, 0.0, 0.0, 0.0, 0.0, 0.0, Double.NaN));
    }

    @Test
    void exceedsDistanceRespectsDisabledAndInvalidLimits() {
        assertFalse(RagdollEvictionPolicy.exceedsDistance(0.0f, true, 999, 0, 0, 0, 0, 0));
        assertFalse(RagdollEvictionPolicy.exceedsDistance(-5.0f, true, 999, 0, 0, 0, 0, 0));
        assertFalse(RagdollEvictionPolicy.exceedsDistance(Float.NaN, true, 999, 0, 0, 0, 0, 0));
        assertFalse(RagdollEvictionPolicy.exceedsDistance(64.0f, false, 999, 0, 0, 0, 0, 0));
        assertFalse(RagdollEvictionPolicy.exceedsDistance(64.0f, true, 64, 0, 0, 0, 0, 0));
        assertTrue(RagdollEvictionPolicy.exceedsDistance(64.0f, true, 64.1, 0, 0, 0, 0, 0));
    }
}
