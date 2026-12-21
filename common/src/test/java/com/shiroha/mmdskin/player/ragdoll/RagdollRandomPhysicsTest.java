package com.shiroha.mmdskin.player.ragdoll;

import org.junit.jupiter.api.Test;

import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RagdollRandomPhysicsTest {

    @Test
    void randomizesParametersWithinSafeRangesAndVariesAcrossDeaths() {
        Random rng = new Random(20261221L);
        float baseGravity = -9.81f / 0.09f;
        float baseStrength = 1.40f;

        float firstStrength = 0.0f;
        boolean sawDifferentStrength = false;

        for (int i = 0; i < 64; i++) {
            float[] params = new float[20];
            params[10] = baseGravity;
            params[11] = baseStrength;

            RagdollManager.applyRandomPhysicsParams(params, rng);

            assertTrue(params[6] >= 0.50f && params[6] <= 0.90f, "friction out of range: " + params[6]);
            assertTrue(params[7] >= 0.01f && params[7] <= 0.10f, "restitution out of range: " + params[7]);
            assertTrue(params[8] >= 0.12f && params[8] <= 0.34f, "linear damping out of range: " + params[8]);
            assertTrue(params[9] >= 0.38f && params[9] <= 0.72f, "angular damping out of range: " + params[9]);
            assertTrue(params[10] <= baseGravity * 0.90f + 1e-3f && params[10] >= baseGravity * 1.12f - 1e-3f,
                    "gravity out of range: " + params[10]);
            assertTrue(params[11] >= 1.40f * 0.75f - 1e-3f && params[11] <= 1.40f * 1.30f + 1e-3f,
                    "joint strength out of range: " + params[11]);

            if (i == 0) {
                firstStrength = params[11];
            } else if (Math.abs(params[11] - firstStrength) > 1e-4f) {
                sawDifferentStrength = true;
            }
        }

        assertTrue(sawDifferentStrength, "expected different joint strengths across randomized deaths");
    }

    @Test
    void clampsExtremeJointStrengthAndIgnoresInvalidArrays() {
        Random rng = new Random(42L);
        float[] low = new float[20];
        low[10] = -100.0f;
        low[11] = 0.30f;
        RagdollManager.applyRandomPhysicsParams(low, rng);
        assertTrue(low[11] >= 0.30f && low[11] <= 4.00f);

        float[] high = new float[20];
        high[10] = -100.0f;
        high[11] = 4.00f;
        RagdollManager.applyRandomPhysicsParams(high, rng);
        assertTrue(high[11] >= 0.30f && high[11] <= 4.00f);

        float[] shortArr = new float[5];
        shortArr[4] = 1.23f;
        RagdollManager.applyRandomPhysicsParams(shortArr, rng);
        assertEquals(1.23f, shortArr[4]);

        float[] zeroGrav = new float[20];
        zeroGrav[10] = 0.0f;
        zeroGrav[11] = Float.NaN;
        RagdollManager.applyRandomPhysicsParams(zeroGrav, rng);
        assertEquals(0.0f, zeroGrav[10]);
        assertNotEquals(Float.NaN, zeroGrav[11]);
        assertTrue(zeroGrav[11] >= 0.30f && zeroGrav[11] <= 4.00f);
    }
}
