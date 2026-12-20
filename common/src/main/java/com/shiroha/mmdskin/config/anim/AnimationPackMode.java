package com.shiroha.mmdskin.config.anim;

/**
 * 全局动作包模式。
 */
public enum AnimationPackMode {
    BUILTIN_NEW("builtin_new", "mmdskin.anim.mode.builtin_new"),
    BUILTIN_OLD("builtin_old", "mmdskin.anim.mode.builtin_old"),
    CUSTOM("custom", "mmdskin.anim.mode.custom");

    private final String id;
    private final String translationKey;

    AnimationPackMode(String id, String translationKey) {
        this.id = id;
        this.translationKey = translationKey;
    }

    public String id() {
        return id;
    }

    public String translationKey() {
        return translationKey;
    }

    public static AnimationPackMode fromId(String value) {
        if (value == null || value.isBlank()) {
            return BUILTIN_NEW;
        }
        for (AnimationPackMode mode : values()) {
            if (mode.id.equalsIgnoreCase(value) || mode.name().equalsIgnoreCase(value)) {
                return mode;
            }
        }
        return BUILTIN_NEW;
    }
}
