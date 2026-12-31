/* 文件职责：定义手持物（剑/弓/盾）逐模型左右手微调的数据模型、分类与归一化边界。 */
package com.shiroha.mmdskin.config;

import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

public final class HeldItemTweak {
    public static final float DEFAULT_OFFSET = 0.0f;
    public static final float MIN_OFFSET = -4.0f;
    public static final float MAX_OFFSET = 4.0f;

    public static final float DEFAULT_ROT = 0.0f;
    public static final float MIN_ROT = -180.0f;
    public static final float MAX_ROT = 180.0f;

    public static final float DEFAULT_SCALE = 1.0f;
    public static final float MIN_SCALE = 0.25f;
    public static final float MAX_SCALE = 2.0f;

    private static final float EPS = 1.0e-4f;

    private HeldItemTweak() {
    }

    public enum Hand {
        RIGHT("right"),
        LEFT("left");

        private final String id;

        Hand(String id) {
            this.id = id;
        }

        public String id() {
            return id;
        }
    }

    public enum Category {
        SWORD("sword"),
        BOW("bow"),
        SHIELD("shield");

        private final String id;

        Category(String id) {
            this.id = id;
        }

        public String id() {
            return id;
        }
    }

    public static String key(Hand hand, Category category) {
        return hand.id() + "_" + category.id();
    }

    public static boolean isValidKey(String rawKey) {
        if (rawKey == null || rawKey.isEmpty()) {
            return false;
        }
        String normalized = rawKey.toLowerCase(Locale.ROOT);
        for (Hand hand : Hand.values()) {
            for (Category category : Category.values()) {
                if (key(hand, category).equals(normalized)) {
                    return true;
                }
            }
        }
        return false;
    }

    /** 根据使用动画与是否近战武器标签归类为剑/弓/盾；普通方块或杂物返回 null。 */
    public static Category classify(boolean isBowOrCrossbow, boolean isBlockShield, boolean isMeleeWeapon) {
        if (isBowOrCrossbow) {
            return Category.BOW;
        }
        if (isBlockShield) {
            return Category.SHIELD;
        }
        if (isMeleeWeapon) {
            return Category.SWORD;
        }
        return null;
    }

    public static Map<String, Transform> copyMap(Map<String, Transform> source) {
        if (source == null || source.isEmpty()) {
            return new LinkedHashMap<>();
        }
        Map<String, Transform> out = new LinkedHashMap<>();
        source.forEach((rawKey, value) -> {
            if (isValidKey(rawKey) && value != null) {
                out.put(rawKey.toLowerCase(Locale.ROOT), value.copy());
            }
        });
        return out;
    }

    public static Map<String, Transform> normalizeMap(Map<String, Transform> source) {
        if (source == null || source.isEmpty()) {
            return new LinkedHashMap<>();
        }
        Map<String, Transform> out = new LinkedHashMap<>();
        source.forEach((rawKey, value) -> {
            if (!isValidKey(rawKey) || value == null) {
                return;
            }
            Transform normalized = value.normalizedCopy();
            if (!normalized.isIdentity()) {
                out.put(rawKey.toLowerCase(Locale.ROOT), normalized);
            }
        });
        return out;
    }

    public record Snapshot(
            float offsetX,
            float offsetY,
            float offsetZ,
            float rotX,
            float rotY,
            float rotZ,
            float scale,
            boolean identity) {
        public static final Snapshot IDENTITY = new Snapshot(
                DEFAULT_OFFSET, DEFAULT_OFFSET, DEFAULT_OFFSET,
                DEFAULT_ROT, DEFAULT_ROT, DEFAULT_ROT,
                DEFAULT_SCALE, true);

        public static Snapshot from(Transform transform) {
            if (transform == null) {
                return IDENTITY;
            }
            Transform normalized = transform.normalizedCopy();
            if (normalized.isIdentity()) {
                return IDENTITY;
            }
            return new Snapshot(
                    normalized.offsetX, normalized.offsetY, normalized.offsetZ,
                    normalized.rotX, normalized.rotY, normalized.rotZ,
                    normalized.scale, false);
        }

        public boolean hasRotation() {
            return rotX != 0.0f || rotY != 0.0f || rotZ != 0.0f;
        }
    }

    public static final class Transform {
        public float offsetX = DEFAULT_OFFSET;
        public float offsetY = DEFAULT_OFFSET;
        public float offsetZ = DEFAULT_OFFSET;
        public float rotX = DEFAULT_ROT;
        public float rotY = DEFAULT_ROT;
        public float rotZ = DEFAULT_ROT;
        public float scale = DEFAULT_SCALE;

        public Transform() {
        }

        public Transform copy() {
            Transform copy = new Transform();
            copy.offsetX = offsetX;
            copy.offsetY = offsetY;
            copy.offsetZ = offsetZ;
            copy.rotX = rotX;
            copy.rotY = rotY;
            copy.rotZ = rotZ;
            copy.scale = scale;
            return copy;
        }

        public Snapshot snapshot() {
            return Snapshot.from(this);
        }

        public Transform normalizedCopy() {
            return copy().normalizeInPlace();
        }

        public Transform normalizeInPlace() {
            offsetX = clampOrDefault(offsetX, MIN_OFFSET, MAX_OFFSET, DEFAULT_OFFSET);
            offsetY = clampOrDefault(offsetY, MIN_OFFSET, MAX_OFFSET, DEFAULT_OFFSET);
            offsetZ = clampOrDefault(offsetZ, MIN_OFFSET, MAX_OFFSET, DEFAULT_OFFSET);
            rotX = clampOrDefault(rotX, MIN_ROT, MAX_ROT, DEFAULT_ROT);
            rotY = clampOrDefault(rotY, MIN_ROT, MAX_ROT, DEFAULT_ROT);
            rotZ = clampOrDefault(rotZ, MIN_ROT, MAX_ROT, DEFAULT_ROT);
            scale = clampOrDefault(scale, MIN_SCALE, MAX_SCALE, DEFAULT_SCALE);
            return this;
        }

        public boolean isIdentity() {
            return Math.abs(offsetX - DEFAULT_OFFSET) < EPS
                    && Math.abs(offsetY - DEFAULT_OFFSET) < EPS
                    && Math.abs(offsetZ - DEFAULT_OFFSET) < EPS
                    && Math.abs(rotX - DEFAULT_ROT) < EPS
                    && Math.abs(rotY - DEFAULT_ROT) < EPS
                    && Math.abs(rotZ - DEFAULT_ROT) < EPS
                    && Math.abs(scale - DEFAULT_SCALE) < EPS;
        }

        public void reset() {
            offsetX = DEFAULT_OFFSET;
            offsetY = DEFAULT_OFFSET;
            offsetZ = DEFAULT_OFFSET;
            rotX = DEFAULT_ROT;
            rotY = DEFAULT_ROT;
            rotZ = DEFAULT_ROT;
            scale = DEFAULT_SCALE;
        }

        private static float clampOrDefault(float value, float min, float max, float fallback) {
            if (!Float.isFinite(value)) {
                return fallback;
            }
            return Math.max(min, Math.min(max, value));
        }
    }
}
