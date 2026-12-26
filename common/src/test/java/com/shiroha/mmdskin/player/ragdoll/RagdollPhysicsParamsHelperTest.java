package com.shiroha.mmdskin.player.ragdoll;

import org.junit.jupiter.api.Test;

import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RagdollPhysicsParamsHelperTest {

    @Test
    void nextRandomSeedRespectsToggleAndStaysWithinExactFloatRange() {
        Random rng = new Random(123L);
        assertEquals(0.0f, RagdollPhysicsParamsHelper.nextRandomSeed(false, rng));
        assertEquals(0.0f, RagdollPhysicsParamsHelper.nextRandomSeed(true, null));

        for (int i = 0; i < 64; i++) {
            float seed = RagdollPhysicsParamsHelper.nextRandomSeed(true, rng);
            assertTrue(seed >= 1.0f && seed < 0x0080_0000, "seed out of exact 24-bit float range: " + seed);
        }
    }

    @Test
    void sanitizeHandoffVelocityHandlesNormalKnockbackStrongBlastFallingAndNonFinite() {
        // 非法值兜底为 0
        float[] nan = RagdollPhysicsParamsHelper.sanitizeHandoffVelocity(Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY);
        assertEquals(0.0f, nan[0]);
        assertEquals(0.0f, nan[1]);
        assertEquals(0.0f, nan[2]);

        // 低水平速度（2.0 <= 2.4）按 0.25 衰减；小上跳（2.0 <= 2.5）压至 0
        float[] gentle = RagdollPhysicsParamsHelper.sanitizeHandoffVelocity(2.0, 2.0, 0.0);
        assertEquals(0.5f, gentle[0], 1e-4f);
        assertEquals(0.0f, gentle[1], 1e-4f);

        // 中等击退（6.0 在 2.4..9.0 之间）线性柔和过渡
        float[] mid = RagdollPhysicsParamsHelper.sanitizeHandoffVelocity(6.0, 8.0, 0.0);
        assertEquals(1.68f, mid[0], 1e-3f);
        assertEquals(0.77f, mid[1], 1e-3f);

        // 强爆炸（50.0 m/s）放开到 18.0 水平 / 22.0 向上，避免视角飞天尸体却贴地
        float[] blast = RagdollPhysicsParamsHelper.sanitizeHandoffVelocity(50.0, 50.0, 0.0);
        assertEquals(18.0f, blast[0], 1e-3f);
        assertEquals(22.0f, blast[1], 1e-3f);

        // 高空下坠（-30.0 m/s）保留向下惯性但封顶 -14.0
        float[] fall = RagdollPhysicsParamsHelper.sanitizeHandoffVelocity(0.0, -30.0, 0.0);
        assertEquals(-14.0f, fall[1], 1e-3f);
    }

    @Test
    void mergeHandoffVelocityPreservesHorizontalBlastAndVerticalFall() {
        // TNT 爆炸死亡：快照里已有强水平+向上速度，但死亡后 MC 客户端把 EMA 水平速度清成 ~0
        float[] blastKept = RagdollPhysicsParamsHelper.mergeHandoffVelocity(
                10.5f, 14.0f, -6.0f,
                0.0, 1.0, 0.0);
        assertEquals(10.5f, blastKept[0], 1e-3f);
        assertEquals(14.0f, blastKept[1], 1e-3f);
        assertEquals(-6.0f, blastKept[2], 1e-3f);

        // 死亡后仍在高空加速下坠：应采用 EMA 中更快的向下速度与更大的水平速度
        float[] fallingFaster = RagdollPhysicsParamsHelper.mergeHandoffVelocity(
                0.2f, -2.0f, 0.0f,
                12.0, -12.0, 0.0);
        assertTrue(fallingFaster[0] > 4.0f);
        assertEquals(-10.2f, fallingFaster[1], 1e-3f);
    }

    @Test
    void applyPhysicsBaseParamsWritesClampedValuesAndHandlesInvalidInputs() {
        float[] params = new float[20];
        params[10] = -100.0f;
        RagdollPhysicsParamsHelper.applyPhysicsBaseParams(params, 1.35f, 0.45f, 0.60f, 0.80f, 2.0f);

        assertEquals(1.35f, params[6], 1e-4f);
        assertEquals(0.45f, params[7], 1e-4f);
        assertEquals(0.60f, params[8], 1e-4f);
        assertEquals(0.80f, params[9], 1e-4f);
        assertEquals(-200.0f, params[10], 1e-3f);

        // 越界与 NaN 安全回退/钳制
        float[] edge = new float[20];
        edge[10] = -100.0f;
        RagdollPhysicsParamsHelper.applyPhysicsBaseParams(edge, Float.NaN, 5.0f, 2.0f, -1.0f, 9.0f);
        assertEquals(0.70f, edge[6], 1e-4f);
        assertEquals(1.00f, edge[7], 1e-4f);
        assertEquals(0.99f, edge[8], 1e-4f);
        assertEquals(0.00f, edge[9], 1e-4f);
        assertEquals(-300.0f, edge[10], 1e-3f);

        // 短数组不崩溃
        float[] shortArr = new float[5];
        shortArr[4] = 0.5f;
        RagdollPhysicsParamsHelper.applyPhysicsBaseParams(shortArr, 1.0f, 0.5f, 0.5f, 0.5f, 1.5f);
        assertEquals(0.5f, shortArr[4], 1e-4f);
    }

    @Test
    void applyRandomPhysicsParamsRespectsCustomFiveBaseParamsAndBounds() {
        Random rng = new Random(999L);
        for (int i = 0; i < 64; i++) {
            float[] defaults = new float[20];
            defaults[10] = -100.0f;
            RagdollPhysicsParamsHelper.applyRandomPhysicsParams(
                    defaults, rng, 0.20f, 1.70f,
                    0.70f, 0.04f, 0.22f, 0.55f, 1.00f);
            assertTrue(defaults[6] >= 0.50f - 1e-4f && defaults[6] <= 0.90f + 1e-4f);
            assertTrue(defaults[7] >= 0.01f - 1e-4f && defaults[7] <= 0.10f + 1e-4f);
            assertTrue(defaults[8] >= 0.12f - 1e-4f && defaults[8] <= 0.34f + 1e-4f);
            assertTrue(defaults[9] >= 0.38f - 1e-4f && defaults[9] <= 0.72f + 1e-4f);
            assertTrue(defaults[10] <= -90.0f + 1e-3f && defaults[10] >= -112.0f - 1e-3f);

            float[] custom = new float[20];
            custom[10] = -100.0f;
            RagdollPhysicsParamsHelper.applyRandomPhysicsParams(
                    custom, rng, 0.50f, 1.50f,
                    1.50f, 0.80f, 0.95f, 0.05f, 2.00f);
            assertTrue(custom[6] >= 1.30f - 1e-4f && custom[6] <= 1.70f + 1e-4f);
            assertTrue(custom[7] >= 0.77f - 1e-4f && custom[7] <= 0.86f + 1e-4f);
            assertTrue(custom[8] >= 0.85f - 1e-4f && custom[8] <= 0.99f + 1e-4f);
            assertTrue(custom[9] >= 0.00f - 1e-4f && custom[9] <= 0.22f + 1e-4f);
            assertTrue(custom[10] <= -180.0f + 1e-3f && custom[10] >= -224.0f - 1e-3f);
            assertTrue(custom[11] >= 0.50f - 1e-4f && custom[11] <= 1.50f + 1e-4f);
        }
    }

    @Test
    void resetBaseGravityMakesRepeatedEnableIdempotentIncludingZeroMultiplier() {
        float[] params = new float[20];
        params[14] = 0.09f;

        // 首次启用：正常 2.0x 倍率
        RagdollPhysicsParamsHelper.resetBaseGravity(params, -9.81f, 0.09f);
        RagdollPhysicsParamsHelper.applyPhysicsBaseParams(params, 0.70f, 0.04f, 0.22f, 0.55f, 2.0f);
        assertEquals((-9.81f / 0.09f) * 2.0f, params[10], 1e-3f);

        // 二次启用（仍为 2.0x）：不得累乘成 4.0x
        RagdollPhysicsParamsHelper.resetBaseGravity(params, -9.81f, 0.09f);
        RagdollPhysicsParamsHelper.applyPhysicsBaseParams(params, 0.70f, 0.04f, 0.22f, 0.55f, 2.0f);
        assertEquals((-9.81f / 0.09f) * 2.0f, params[10], 1e-3f);

        // 设为 0x 后再切回 1.5x：不得永久锁死在 0
        RagdollPhysicsParamsHelper.resetBaseGravity(params, -9.81f, 0.09f);
        RagdollPhysicsParamsHelper.applyPhysicsBaseParams(params, 0.70f, 0.04f, 0.22f, 0.55f, 0.0f);
        assertEquals(0.0f, params[10], 1e-5f);

        RagdollPhysicsParamsHelper.resetBaseGravity(params, -9.81f, 0.09f);
        RagdollPhysicsParamsHelper.applyPhysicsBaseParams(params, 0.70f, 0.04f, 0.22f, 0.55f, 1.5f);
        assertEquals((-9.81f / 0.09f) * 1.5f, params[10], 1e-3f);
    }
}
