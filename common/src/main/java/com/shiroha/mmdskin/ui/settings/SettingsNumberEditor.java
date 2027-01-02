/* 文件职责：封装设置界面数字输入框的编辑态、加减步进、输入校验与键盘/字符事件处理。 */
package com.shiroha.mmdskin.ui.settings;

import com.mojang.blaze3d.platform.InputConstants;
import com.shiroha.mmdskin.config.ConfigData;
import com.shiroha.mmdskin.ui.settings.MmdSettingsScreenBase.NumberParseResult;
import com.shiroha.mmdskin.ui.settings.SettingsSchema.SettingItem;
import net.minecraft.client.input.CharacterEvent;
import net.minecraft.client.input.KeyEvent;

import java.util.function.Consumer;

final class SettingsNumberEditor {
    private static final int MAX_BUFFER_LEN = 16;

    private SettingItem editingItem = null;
    private String editingBuffer = "";
    private boolean keepEditAfterClick = false;
    private char pendingSuppressChar = 0;

    boolean isEditing() {
        return editingItem != null;
    }

    boolean isEditing(SettingItem item) {
        return editingItem == item;
    }

    String buffer() {
        return editingBuffer;
    }

    String displayBufferWithCaret() {
        return editingBuffer + (((System.currentTimeMillis() / 450L) % 2L == 0L) ? "|" : "");
    }

    void beginEdit(SettingItem item, double currentValue, ConfigData workingData) {
        keepEditAfterClick = true;
        if (editingItem != item) {
            commit(workingData, false, ignored -> {
            });
            editingItem = item;
            editingBuffer = item.formatNumberInput(currentValue);
            pendingSuppressChar = 0;
        }
    }

    void resetClickKeepFlag() {
        keepEditAfterClick = false;
    }

    boolean shouldKeepAfterClick() {
        return keepEditAfterClick;
    }

    void nudge(ConfigData workingData, SettingItem item, int dir) {
        double cur = ((Number) item.get(workingData)).doubleValue();
        double next = Math.clamp(cur + dir * item.step, item.min, item.max);
        item.set(workingData, next);
    }

    void commit(ConfigData workingData, boolean showFeedback, Consumer<String> toast) {
        if (editingItem == null) {
            return;
        }
        SettingItem item = editingItem;
        String raw = editingBuffer;
        editingItem = null;
        editingBuffer = "";
        pendingSuppressChar = 0;
        NumberParseResult result = MmdSettingsScreen.parseNumberInput(raw, item.min, item.max);
        switch (result.status()) {
            case IGNORED -> {
            }
            case INVALID_NUMBER -> {
                if (showFeedback) {
                    toast.accept(SettingsI18n.resolve("mmdskin.settings.ui.toast_num_invalid", "数值无效，已取消"));
                }
            }
            case INVALID_FORMAT -> {
                if (showFeedback) {
                    toast.accept(SettingsI18n.resolve("mmdskin.settings.ui.toast_num_format", "数值格式无效，已取消"));
                }
            }
            case OK -> {
                item.set(workingData, result.value());
                if (showFeedback && result.clamped()) {
                    toast.accept(SettingsI18n.format("mmdskin.settings.ui.toast_num_clamped",
                            "已钳制到范围 [%s, %s]", item.formatNumberInput(item.min), item.formatNumberInput(item.max)));
                }
            }
        }
    }

    void cancel() {
        editingItem = null;
        editingBuffer = "";
        pendingSuppressChar = 0;
    }

    boolean handleCharTyped(CharacterEvent event) {
        return handleCharCodepoint(event.codepoint());
    }

    boolean handleCharCodepoint(int cp) {
        if (editingItem == null) {
            pendingSuppressChar = 0;
            return false;
        }
        if (pendingSuppressChar != 0) {
            char expected = pendingSuppressChar;
            pendingSuppressChar = 0;
            if (cp == expected) {
                return true;
            }
        }
        appendChar(cp);
        return true;
    }

    boolean handleKeyPressed(KeyEvent event, ConfigData workingData, Consumer<String> toast) {
        if (editingItem == null) {
            pendingSuppressChar = 0;
            return false;
        }
        if (event.isEscape()) {
            cancel();
            return true;
        }
        if (event.key() == InputConstants.KEY_RETURN || event.key() == InputConstants.KEY_NUMPADENTER) {
            commit(workingData, true, toast);
            return true;
        }
        if (event.key() == InputConstants.KEY_BACKSPACE) {
            pendingSuppressChar = 0;
            if (!editingBuffer.isEmpty()) {
                editingBuffer = editingBuffer.substring(0, editingBuffer.length() - 1);
            }
            return true;
        }
        // 允许 Ctrl+V 粘贴数字文本（逐字符过滤，遵守小数点与负号规则）
        if (event.hasControlDown() && !event.hasAltDown() && event.key() == InputConstants.KEY_V) {
            pendingSuppressChar = 0;
            net.minecraft.client.Minecraft mc = net.minecraft.client.Minecraft.getInstance();
            if (mc != null && mc.keyboardHandler != null) {
                String clip = mc.keyboardHandler.getClipboard();
                if (clip != null) {
                    String trimmed = clip.trim();
                    for (int i = 0; i < trimmed.length(); i++) {
                        appendChar(trimmed.charAt(i));
                    }
                }
            }
            return true;
        }
        // MC 26.3/26.4 基于 SDL3 TextInputManager：非 EditBox 自绘输入框默认不触发 charTyped，
        // 这里直接按 InputConstants 映射物理数字键（26.3/26.4 scancode 不连续，必须显式 switch）。
        // 同步记录 pendingSuppressChar，避免 GLFW 或输入法激活时随后触发的 charTyped 重复输入。
        boolean plain = !event.hasControlDown() && !event.hasAltDown() && !event.hasShiftDown();
        if (plain) {
            char mapped = mapNumericKey(event.key());
            if (mapped != 0) {
                appendChar(mapped);
                pendingSuppressChar = mapped;
                return true;
            }
        }
        pendingSuppressChar = 0;
        return true;
    }

    void appendChar(int cp) {
        if (editingItem == null) {
            return;
        }
        if (cp >= '0' && cp <= '9') {
            if (editingBuffer.length() < MAX_BUFFER_LEN) {
                editingBuffer += (char) cp;
            }
            return;
        }
        if (cp == '.' && editingItem.decimals > 0 && !editingBuffer.contains(".")) {
            if (editingBuffer.length() < MAX_BUFFER_LEN) {
                editingBuffer += '.';
            }
            return;
        }
        if (cp == '-' && editingBuffer.isEmpty() && editingItem.min < 0.0) {
            editingBuffer = "-";
        }
    }

    static char mapNumericKey(int key) {
        return switch (key) {
            case InputConstants.KEY_0, InputConstants.KEY_NUMPAD0 -> '0';
            case InputConstants.KEY_1, InputConstants.KEY_NUMPAD1 -> '1';
            case InputConstants.KEY_2, InputConstants.KEY_NUMPAD2 -> '2';
            case InputConstants.KEY_3, InputConstants.KEY_NUMPAD3 -> '3';
            case InputConstants.KEY_4, InputConstants.KEY_NUMPAD4 -> '4';
            case InputConstants.KEY_5, InputConstants.KEY_NUMPAD5 -> '5';
            case InputConstants.KEY_6, InputConstants.KEY_NUMPAD6 -> '6';
            case InputConstants.KEY_7, InputConstants.KEY_NUMPAD7 -> '7';
            case InputConstants.KEY_8, InputConstants.KEY_NUMPAD8 -> '8';
            case InputConstants.KEY_9, InputConstants.KEY_NUMPAD9 -> '9';
            case InputConstants.KEY_PERIOD -> '.';
            case InputConstants.KEY_MINUS -> '-';
            default -> 0;
        };
    }
}
