package com.shiroha.mmdskin.config.anim;

/**
 * 单个动作槽位在自定义模式下的来源。
 */
public enum AnimationSlotSource {
    NEW("new", "mmdskin.anim.source.new"),
    OLD("old", "mmdskin.anim.source.old"),
    CUSTOM("custom", "mmdskin.anim.source.custom"),
    DISABLED("disabled", "mmdskin.anim.source.disabled");

    private final String id;
    private final String translationKey;

    AnimationSlotSource(String id, String translationKey) {
        this.id = id;
        this.translationKey = translationKey;
    }

    public String id() {
        return id;
    }

    public String translationKey() {
        return translationKey;
    }

    public static AnimationSlotSource fromId(String value, AnimationSlotSource fallback) {
        if (value == null || value.isBlank()) {
            return fallback;
        }
        for (AnimationSlotSource source : values()) {
            if (source.id.equalsIgnoreCase(value) || source.name().equalsIgnoreCase(value)) {
                return source;
            }
        }
        return fallback;
    }
}
