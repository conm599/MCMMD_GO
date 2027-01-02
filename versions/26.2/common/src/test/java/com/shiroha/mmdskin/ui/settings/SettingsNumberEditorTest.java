/* 文件职责：验证 SettingsNumberEditor 物理数字键映射、charTyped 去重、小数/负号规则、退格、回车钳制与 Esc 取消逻辑。 */
package com.shiroha.mmdskin.ui.settings;

import com.mojang.blaze3d.platform.InputConstants;
import com.shiroha.mmdskin.config.ConfigData;
import com.shiroha.mmdskin.ui.settings.SettingsSchema.ItemType;
import com.shiroha.mmdskin.ui.settings.SettingsSchema.SettingItem;
import net.minecraft.client.input.CharacterEvent;
import net.minecraft.client.input.KeyEvent;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SettingsNumberEditorTest {
    private static SettingItem findNumericItem(boolean allowNegative, boolean allowDecimals) {
        return SettingsSchema.allItems(SettingsSchema.buildTabs()).stream()
                .filter(it -> it.type == ItemType.NUMBER)
                .filter(it -> allowNegative ? it.min < 0.0 : it.min >= 0.0)
                .filter(it -> allowDecimals ? it.decimals > 0 : it.decimals == 0)
                .findFirst()
                .orElseThrow();
    }

    private static void clearBuffer(SettingsNumberEditor editor, ConfigData data) {
        KeyEvent bs = new KeyEvent(InputConstants.KEY_BACKSPACE, 0, 0);
        List<String> toasts = new ArrayList<>();
        while (!editor.buffer().isEmpty()) {
            editor.handleKeyPressed(bs, data, toasts::add);
        }
    }

    @Test
    void typesDigitsNumpadDecimalAndMinusWithoutNeedingCharTyped() {
        ConfigData data = new ConfigData();
        SettingItem item = findNumericItem(true, true);
        SettingsNumberEditor editor = new SettingsNumberEditor();
        List<String> toasts = new ArrayList<>();

        editor.beginEdit(item, ((Number) item.get(data)).doubleValue(), data);
        clearBuffer(editor, data);

        assertTrue(editor.handleKeyPressed(new KeyEvent(InputConstants.KEY_MINUS, 0, 0), data, toasts::add));
        assertTrue(editor.handleKeyPressed(new KeyEvent(InputConstants.KEY_1, 0, 0), data, toasts::add));
        assertTrue(editor.handleKeyPressed(new KeyEvent(InputConstants.KEY_NUMPAD2, 0, 0), data, toasts::add));
        assertTrue(editor.handleKeyPressed(new KeyEvent(InputConstants.KEY_PERIOD, 0, 0), data, toasts::add));
        assertTrue(editor.handleKeyPressed(new KeyEvent(InputConstants.KEY_NUMPAD5, 0, 0), data, toasts::add));
        assertTrue(editor.handleKeyPressed(new KeyEvent(InputConstants.KEY_PERIOD, 0, 0), data, toasts::add));
        assertEquals("-12.5", editor.buffer());

        // Enter 提交并钳制
        assertTrue(editor.handleKeyPressed(new KeyEvent(InputConstants.KEY_RETURN, 0, 0), data, toasts::add));
        assertFalse(editor.isEditing());
        double expected = Math.clamp(-12.5, item.min, item.max);
        assertEquals(expected, ((Number) item.get(data)).doubleValue(), 1e-4);
    }

    @Test
    void deduplicatesCharTypedAfterKeyPressedAndAllowsStandaloneCharTyped() {
        ConfigData data = new ConfigData();
        SettingItem item = findNumericItem(false, true);
        SettingsNumberEditor editor = new SettingsNumberEditor();
        List<String> toasts = new ArrayList<>();

        editor.beginEdit(item, 0.0, data);
        clearBuffer(editor, data);

        // 模拟 GLFW / 输入法路径：keyPressed 与 charTyped 先后到达，绝不能输入两遍
        editor.handleKeyPressed(new KeyEvent(InputConstants.KEY_5, 0, 0), data, toasts::add);
        editor.handleCharTyped(new CharacterEvent('5'));
        assertEquals("5", editor.buffer());

        // 模拟仅 charTyped 到达（例如未映射的小键盘符号键）
        editor.handleCharTyped(new CharacterEvent('.'));
        editor.handleCharTyped(new CharacterEvent('2'));
        assertEquals("5.2", editor.buffer());

        // 非负整数测试：拒绝负号与小数点
        SettingItem intItem = findNumericItem(false, false);
        editor.beginEdit(intItem, 0.0, data);
        clearBuffer(editor, data);
        editor.handleKeyPressed(new KeyEvent(InputConstants.KEY_MINUS, 0, 0), data, toasts::add);
        editor.handleKeyPressed(new KeyEvent(InputConstants.KEY_PERIOD, 0, 0), data, toasts::add);
        editor.handleKeyPressed(new KeyEvent(InputConstants.KEY_7, 0, 0), data, toasts::add);
        assertEquals("7", editor.buffer());
    }

    @Test
    void escapeCancelsAndClampedCommitReportsToast() {
        ConfigData data = new ConfigData();
        SettingItem item = findNumericItem(false, false);
        double initial = ((Number) item.get(data)).doubleValue();
        SettingsNumberEditor editor = new SettingsNumberEditor();
        List<String> toasts = new ArrayList<>();

        editor.beginEdit(item, initial, data);
        clearBuffer(editor, data);
        editor.handleKeyPressed(new KeyEvent(InputConstants.KEY_9, 0, 0), data, toasts::add);
        editor.handleKeyPressed(new KeyEvent(InputConstants.KEY_ESCAPE, 0, 0), data, toasts::add);
        assertFalse(editor.isEditing());
        assertEquals(initial, ((Number) item.get(data)).doubleValue(), 1e-6);

        editor.beginEdit(item, initial, data);
        clearBuffer(editor, data);
        for (int i = 0; i < 6; i++) {
            editor.handleKeyPressed(new KeyEvent(InputConstants.KEY_9, 0, 0), data, toasts::add);
        }
        editor.handleKeyPressed(new KeyEvent(InputConstants.KEY_NUMPADENTER, 0, 0), data, toasts::add);
        assertEquals(item.max, ((Number) item.get(data)).doubleValue(), 1e-6);
        assertEquals(1, toasts.size());
    }
}
