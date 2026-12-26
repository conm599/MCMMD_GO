/* 文件职责：验证 SettingsI18n 在无 MC 语言资源环境下安全回退并区分简易/严谨模式。 */
package com.shiroha.mmdskin.ui.settings;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class SettingsI18nTest {
    @Test
    void resolvesFallbacksSafelyWithoutMinecraftResources() {
        assertEquals("默认标题", SettingsI18n.resolve("mmdskin.settings.nonexistent.key", "默认标题"));
        assertEquals("简易说明", SettingsI18n.resolveMode(
                "mmdskin.settings.nonexistent.mode", true, "简易说明", "严谨说明"));
        assertEquals("严谨说明", SettingsI18n.resolveMode(
                "mmdskin.settings.nonexistent.mode", false, "简易说明", "严谨说明"));
        assertEquals("共 5 项", SettingsI18n.format(
                "mmdskin.settings.nonexistent.fmt", "共 %d 项", 5));
    }
}
