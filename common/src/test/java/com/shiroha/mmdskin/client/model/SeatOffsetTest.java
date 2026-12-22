package com.shiroha.mmdskin.client.model;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class SeatOffsetTest {
    @Test
    void alignsDifferentModelHeightsAndScalesToSameSeatSurface() {
        float seatAnchorY = 0.6F;
        // 矮模（如 Nahida，原版坐姿未改 VMD 臀部约 2.7 单位）：需要向上抬起约 +0.357 格
        assertEquals(0.357F, MmdModelInstance.computeSeatOffsetY(seatAnchorY, 2.7F, 0.09F), 1e-4F);
        // 高模（如成男模型，臀部约 6.7 单位）：几乎无需额外抬升
        assertEquals(-0.003F, MmdModelInstance.computeSeatOffsetY(seatAnchorY, 6.7F, 0.09F), 1e-4F);
        // 缩放 0.5x：自动多抬起以贴合坐垫
        assertEquals(0.4785F, MmdModelInstance.computeSeatOffsetY(seatAnchorY, 2.7F, 0.045F), 1e-4F);
        // 缩放 2.0x：自动下压防止悬空
        assertEquals(0.114F, MmdModelInstance.computeSeatOffsetY(seatAnchorY, 2.7F, 0.18F), 1e-4F);
    }

    @Test
    void handlesInvalidValuesAndClampsExtremes() {
        assertEquals(0.0F, MmdModelInstance.computeSeatOffsetY(Float.NaN, 2.7F, 0.09F));
        assertEquals(0.0F, MmdModelInstance.computeSeatOffsetY(0.6F, Float.NaN, 0.09F));
        assertEquals(0.0F, MmdModelInstance.computeSeatOffsetY(0.6F, 2.7F, 0.0F));
        assertEquals(1.5F, MmdModelInstance.computeSeatOffsetY(0.6F, -50.0F, 0.09F));
        assertEquals(-1.5F, MmdModelInstance.computeSeatOffsetY(0.6F, 50.0F, 0.09F));
    }
}
