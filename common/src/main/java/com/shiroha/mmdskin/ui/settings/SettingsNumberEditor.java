/* 文件职责：封装设置界面数字输入框的编辑态、加减步进、输入校验与键盘/字符事件处理。 */
package com.shiroha.mmdskin.ui.settings;

import com.mojang.blaze3d.platform.InputConstants;
import com.shiroha.mmdskin.config.ConfigData;
import com.shiroha.mmdskin.ui.settings.MmdSettingsScreen.NumberParseResult;
import com.shiroha.mmdskin.ui.settings.SettingsSchema.SettingItem;
import net.minecraft.client.input.CharacterEvent;
import net.minecraft.client.input.KeyEvent;

import java.util.function.Consumer;

final class SettingsNumberEditor {
    private SettingItem editingItem = null;
    private String editingBuffer = "";
    private boolean keepEditAfterClick = false;

    boolean isEditing() {
        return editingItem != null;
    }

    boolean isEditing(SettingItem item) {
        return editingItem == item;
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
    }

    boolean handleCharTyped(CharacterEvent event) {
        if (editingItem == null) {
            return false;
        }
        int cp = event.codepoint();
        if (cp >= '0' && cp <= '9') {
            if (editingBuffer.length() < 16) {
                editingBuffer += (char) cp;
            }
            return true;
        }
        if (cp == '.' && editingItem.decimals > 0 && !editingBuffer.contains(".")) {
            if (editingBuffer.length() < 16) {
                editingBuffer += '.';
            }
            return true;
        }
        if (cp == '-' && editingBuffer.isEmpty() && editingItem.min < 0.0) {
            editingBuffer = "-";
            return true;
        }
        return true;
    }

    boolean handleKeyPressed(KeyEvent event, ConfigData workingData, Consumer<String> toast) {
        if (editingItem == null) {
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
            if (!editingBuffer.isEmpty()) {
                editingBuffer = editingBuffer.substring(0, editingBuffer.length() - 1);
            }
            return true;
        }
        return true;
    }
}
