package com.shiroha.mmdskin.player.ragdoll;

import org.junit.jupiter.api.Test;

import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RagdollRandomPhysicsTest {

    @Test
    void randomizesParametersWithinDefaultRangeAndVariesAcrossDeaths() {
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
            assertTrue(params[11] >= 1.30f - 1e-4f && params[11] <= 2.20f + 1e-4f,
                    "joint strength out of default [1.30, 2.20]: " + params[11]);

            if (i == 0) {
                firstStrength = params[11];
            } else if (Math.abs(params[11] - firstStrength) > 1e-4f) {
                sawDifferentStrength = true;
            }
        }

        assertTrue(sawDifferentStrength, "expected different joint strengths across randomized deaths");
    }

    @Test
    void respectsCustomRangeSwappedBoundsEqualBoundsAndClampsToZeroFive() {
        Random rng = new Random(42L);

        // 自定义全范围 [0, 5]（实际下限保底 0.05 避免原生侧忽略 0）
        for (int i = 0; i < 64; i++) {
            float[] params = new float[20];
            params[10] = -100.0f;
            RagdollManager.applyRandomPhysicsParams(params, rng, -2.0f, 9.0f);
            assertTrue(params[11] >= 0.05f && params[11] <= 5.00f, "full range out of bounds: " + params[11]);
        }

        // 反序自动交换 [4.0, 1.0] -> [1.0, 4.0]
        for (int i = 0; i < 32; i++) {
            float[] swapped = new float[20];
            swapped[10] = -100.0f;
            RagdollManager.applyRandomPhysicsParams(swapped, rng, 4.0f, 1.0f);
            assertTrue(swapped[11] >= 1.0f - 1e-4f && swapped[11] <= 4.0f + 1e-4f,
                    "swapped range out of bounds: " + swapped[11]);
        }

        // 相等区间 [2.25, 2.25] 确定返回 2.25
        float[] equal = new float[20];
        equal[10] = -100.0f;
        RagdollManager.applyRandomPhysicsParams(equal, rng, 2.25f, 2.25f);
        assertEquals(2.25f, equal[11], 1e-4f);

        // min=max=0 时保底 0.05，避免原生层将其视作“未指定”回退到 1.40
        float[] zero = new float[20];
        zero[10] = -100.0f;
        RagdollManager.applyRandomPhysicsParams(zero, rng, 0.0f, 0.0f);
        assertEquals(0.05f, zero[11], 1e-4f);

        float[] shortArr = new float[5];
        shortArr[4] = 1.23f;
        RagdollManager.applyRandomPhysicsParams(shortArr, rng, 1.3f, 2.20f);
        assertEquals(1.23f, shortArr[4]);

        float[] invalid = new float[20];
        invalid[10] = 0.0f;
        RagdollManager.applyRandomPhysicsParams(invalid, rng, Float.NaN, Float.POSITIVE_INFINITY);
        assertEquals(0.0f, invalid[10]);
        assertNotEquals(Float.NaN, invalid[11]);
        assertTrue(invalid[11] >= 1.30f - 1e-4f && invalid[11] <= 2.20f + 1e-4f);
    }
}
