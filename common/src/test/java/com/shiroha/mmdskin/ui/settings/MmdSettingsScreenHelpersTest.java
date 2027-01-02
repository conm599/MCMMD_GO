/* 文件职责：验证 MmdSettingsScreen 纯静态矩形命中、裁剪交集、数值解析、滑块换算与符号格式化逻辑。 */
package com.shiroha.mmdskin.ui.settings;

import com.shiroha.mmdskin.ui.settings.MmdSettingsScreenBase.NumberParseResult;
import com.shiroha.mmdskin.ui.settings.MmdSettingsScreenBase.NumberParseStatus;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MmdSettingsScreenHelpersTest {

    @Test
    void inRectIsInclusiveOnStartAndExclusiveOnEnd() {
        assertTrue(MmdSettingsScreen.inRect(10.0, 20.0, 10, 20, 30, 40));
        assertTrue(MmdSettingsScreen.inRect(39.99, 59.99, 10, 20, 30, 40));
        assertFalse(MmdSettingsScreen.inRect(9.99, 20.0, 10, 20, 30, 40));
        assertFalse(MmdSettingsScreen.inRect(40.0, 20.0, 10, 20, 30, 40));
        assertFalse(MmdSettingsScreen.inRect(10.0, 60.0, 10, 20, 30, 40));
        assertFalse(MmdSettingsScreen.inRect(10.0, 20.0, 10, 20, 0, 40));
    }

    @Test
    void clipRectComputesExactIntersectionAndRejectsDisjointOrEmpty() {
        assertArrayEquals(new int[]{10, 20, 30, 40},
                MmdSettingsScreen.clipRect(10, 20, 30, 40, 0, 0, 100, 100));
        assertArrayEquals(new int[]{20, 25, 20, 15},
                MmdSettingsScreen.clipRect(10, 10, 30, 30, 20, 25, 50, 50));
        assertNull(MmdSettingsScreen.clipRect(0, 0, 10, 10, 10, 0, 10, 10));
        assertNull(MmdSettingsScreen.clipRect(0, 0, 10, 10, 0, 10, 10, 10));
        assertNull(MmdSettingsScreen.clipRect(0, 0, 0, 10, 0, 0, 100, 100));
    }

    @Test
    void parseNumberInputHandlesEmptyPartialNonFiniteInvalidAndClamping() {
        assertEquals(NumberParseStatus.IGNORED, MmdSettingsScreen.parseNumberInput(null, 0, 10).status());
        assertEquals(NumberParseStatus.IGNORED, MmdSettingsScreen.parseNumberInput("   ", 0, 10).status());
        assertEquals(NumberParseStatus.IGNORED, MmdSettingsScreen.parseNumberInput("-", -5, 5).status());
        assertEquals(NumberParseStatus.IGNORED, MmdSettingsScreen.parseNumberInput(".", 0, 1).status());
        assertEquals(NumberParseStatus.IGNORED, MmdSettingsScreen.parseNumberInput("-.", -1, 1).status());

        assertEquals(NumberParseStatus.INVALID_NUMBER, MmdSettingsScreen.parseNumberInput("NaN", 0, 10).status());
        assertEquals(NumberParseStatus.INVALID_NUMBER, MmdSettingsScreen.parseNumberInput("Infinity", 0, 10).status());
        assertEquals(NumberParseStatus.INVALID_NUMBER, MmdSettingsScreen.parseNumberInput("-Infinity", 0, 10).status());
        assertEquals(NumberParseStatus.INVALID_FORMAT, MmdSettingsScreen.parseNumberInput("abc", 0, 10).status());

        NumberParseResult ok = MmdSettingsScreen.parseNumberInput(" 3.5 ", 0, 10);
        assertEquals(NumberParseStatus.OK, ok.status());
        assertEquals(3.5, ok.value(), 1e-6);
        assertFalse(ok.clamped());

        NumberParseResult clampedHigh = MmdSettingsScreen.parseNumberInput("99", 0, 10);
        assertEquals(NumberParseStatus.OK, clampedHigh.status());
        assertEquals(10.0, clampedHigh.value(), 1e-6);
        assertTrue(clampedHigh.clamped());

        NumberParseResult clampedLow = MmdSettingsScreen.parseNumberInput("-4.2", -1, 1);
        assertEquals(NumberParseStatus.OK, clampedLow.status());
        assertEquals(-1.0, clampedLow.value(), 1e-6);
        assertTrue(clampedLow.clamped());
    }

    @Test
    void computeSliderValueClampsSnapsAndGuardsZeroTrackWidth() {
        assertEquals(0.0, MmdSettingsScreen.computeSliderValue(-50, 100, 200, 0.0, 10.0, 0.5), 1e-6);
        assertEquals(10.0, MmdSettingsScreen.computeSliderValue(999, 100, 200, 0.0, 10.0, 0.5), 1e-6);
        assertEquals(5.0, MmdSettingsScreen.computeSliderValue(200, 100, 200, 0.0, 10.0, 0.5), 1e-6);
        assertEquals(2.5, MmdSettingsScreen.computeSliderValue(152, 100, 200, 0.0, 10.0, 0.5), 1e-6);
        assertEquals(3.0, MmdSettingsScreen.computeSliderValue(160, 100, 200, 0.0, 10.0, 0.0), 1e-6);
        assertEquals(10.0, MmdSettingsScreen.computeSliderValue(150, 100, 0, 0.0, 10.0, 1.0), 1e-6);
    }

    @Test
    void formatSignedUsesUnicodeMinusForNegativeAndPlusForNonNegative() {
        assertEquals("+0.000", MmdSettingsScreen.formatSigned(0.0f));
        assertEquals("+1.250", MmdSettingsScreen.formatSigned(1.25f));
        assertEquals("−0.500", MmdSettingsScreen.formatSigned(-0.5f));
    }
}
