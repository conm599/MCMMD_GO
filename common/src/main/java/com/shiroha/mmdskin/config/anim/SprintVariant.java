package com.shiroha.mmdskin.config.anim;

/**
 * 内置新动作包下的奔跑动作变体选择（默认快跑 03）。
 */
public enum SprintVariant {
    RUN("run", "mmdskin.anim.sprint.run"),
    JOG("jog", "mmdskin.anim.sprint.jog"),
    RANDOM("random", "mmdskin.anim.sprint.random");

    private final String id;
    private final String translationKey;

    SprintVariant(String id, String translationKey) {
        this.id = id;
        this.translationKey = translationKey;
    }

    public String id() {
        return id;
    }

    public String translationKey() {
        return translationKey;
    }

    public static SprintVariant fromId(String value) {
        if (value == null || value.isBlank()) {
            return RUN;
        }
        for (SprintVariant variant : values()) {
            if (variant.id.equalsIgnoreCase(value) || variant.name().equalsIgnoreCase(value)) {
                return variant;
            }
        }
        return RUN;
    }
}
