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
}
