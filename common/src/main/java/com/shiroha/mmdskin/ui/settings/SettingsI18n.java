/* 文件职责：安全解析设置界面的 i18n 键与简易/严谨双文案，在无 MC 资源环境下自动回退默认文本。 */
package com.shiroha.mmdskin.ui.settings;

import net.minecraft.locale.Language;

public final class SettingsI18n {
    private static final String MISSING_SENTINEL = "\u0000__MMDSKIN_MISSING__\u0000";

    private SettingsI18n() {
    }

    /** 安全读取单个语言键；不存在或无 MC 资源环境时返回 fallback。 */
    public static String resolve(String key, String fallback) {
        String value = lookup(key);
        return value != null ? value : fallback;
    }

    /** 按文案风格（简易 / 严谨）优先读取带后缀键，缺失时依次回退基础键与内置默认文案。 */
    public static String resolveMode(
            String baseKey,
            boolean simpleMode,
            String simpleFallback,
            String rigorousFallback) {
        String modeFallback = simpleMode ? simpleFallback : rigorousFallback;
        if (modeFallback == null) {
            modeFallback = simpleFallback != null ? simpleFallback : rigorousFallback;
        }
        if (baseKey == null || baseKey.isEmpty()) {
            return modeFallback;
        }
        String suffix = simpleMode ? ".simple" : ".rigorous";
        String modeValue = lookup(baseKey + suffix);
        if (modeValue != null) {
            return modeValue;
        }
        String baseValue = lookup(baseKey);
        if (baseValue != null) {
            return baseValue;
        }
        return modeFallback;
    }

    /** 带格式化参数的安全语言键解析（走 String.format，完整兼容 %d 与 %s 占位符）。 */
    public static String format(String key, String fallbackPattern, Object... args) {
        String pattern = resolve(key, fallbackPattern);
        if (pattern == null) {
            return "";
        }
        try {
            return String.format(pattern, args);
        } catch (RuntimeException ignored) {
            if (fallbackPattern == null) {
                return "";
            }
            try {
                return String.format(fallbackPattern, args);
            } catch (RuntimeException ignoredAgain) {
                return fallbackPattern;
            }
        }
    }

    private static String lookup(String key) {
        if (key == null || key.isEmpty()) {
            return null;
        }
        try {
            Language language = Language.getInstance();
            if (language == null || !language.has(key)) {
                return null;
            }
            String value = language.getOrDefault(key, MISSING_SENTINEL);
            if (value != null && !value.isEmpty() && !value.equals(MISSING_SENTINEL) && !value.equals(key)) {
                return value;
            }
        } catch (Throwable ignored) {
            // 纯 JVM 单元测试安全回退。
        }
        return null;
    }
}
