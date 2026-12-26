// 文件职责：验证轮盘外圈悬停判定半径按比例缩放并保留最小安全余量。
package com.shiroha.mmdskin.ui.wheel;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class AbstractWheelScreenTest {
    @Test
    void shouldKeepMinimumPaddingForSmallOuterRadius() {
        assertEquals(96.0, AbstractWheelScreen.resolveOuterHoverRadius(60), 1e-6);
        assertEquals(116.0, AbstractWheelScreen.resolveOuterHoverRadius(80), 1e-6);
    }

    @Test
    void shouldScaleOuterHoverRadiusProportionallyForLargeScreens() {
        assertEquals(208.8, AbstractWheelScreen.resolveOuterHoverRadius(144), 1e-4);
        assertEquals(313.2, AbstractWheelScreen.resolveOuterHoverRadius(216), 1e-4);
        assertEquals(626.4, AbstractWheelScreen.resolveOuterHoverRadius(432), 1e-4);
    }
}
