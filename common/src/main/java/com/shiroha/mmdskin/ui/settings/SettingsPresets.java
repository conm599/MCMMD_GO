/* 文件职责：定义全局质量预设与远距 LOD 预设，提供配置应用与检测纯函数。 */
package com.shiroha.mmdskin.ui.settings;

import com.shiroha.mmdskin.config.ConfigData;

import java.util.Locale;

public final class SettingsPresets {
    private SettingsPresets() {
    }

    public enum QualityPreset {
        LOW("LOW", "低"),
        MEDIUM("MEDIUM", "中"),
        HIGH("HIGH", "高"),
        ULTRA("ULTRA", "最高"),
        CUSTOM("CUSTOM", "自定义");

        private final String id;
        private final String label;

        QualityPreset(String id, String label) {
            this.id = id;
            this.label = label;
        }

        public String id() {
            return id;
        }

        public String label() {
            return label;
        }

        public static QualityPreset fromId(String raw) {
            if (raw == null) {
                return MEDIUM;
            }
            return switch (raw.trim().toUpperCase(Locale.ROOT)) {
                case "LOW" -> LOW;
                case "HIGH" -> HIGH;
                case "ULTRA" -> ULTRA;
                case "CUSTOM" -> CUSTOM;
                default -> MEDIUM;
            };
        }

        public static QualityPreset[] selectable() {
            return new QualityPreset[]{LOW, MEDIUM, HIGH, ULTRA};
        }
    }

    public enum LodPreset {
        OFF("OFF", "关闭"),
        BALANCED("BALANCED", "均衡"),
        AGGRESSIVE("AGGRESSIVE", "激进"),
        CUSTOM("CUSTOM", "自定义");

        private final String id;
        private final String label;

        LodPreset(String id, String label) {
            this.id = id;
            this.label = label;
        }

        public String id() {
            return id;
        }

        public String label() {
            return label;
        }

        public static LodPreset fromId(String raw) {
            if (raw == null) {
                return BALANCED;
            }
            return switch (raw.trim().toUpperCase(Locale.ROOT)) {
                case "OFF" -> OFF;
                case "AGGRESSIVE" -> AGGRESSIVE;
                case "CUSTOM" -> CUSTOM;
                default -> BALANCED;
            };
        }

        public static LodPreset[] selectable() {
            return new LodPreset[]{OFF, BALANCED, AGGRESSIVE};
        }
    }

    /** 应用全局质量（性能权衡）预设；不会触碰光照、第一人称等个人偏好项。 */
    public static void applyQualityPreset(ConfigData data, QualityPreset preset) {
        if (data == null || preset == null || preset == QualityPreset.CUSTOM) {
            return;
        }
        data.globalQualityPreset = preset.id();
        switch (preset) {
            case LOW -> {
                data.gpuSkinningEnabled = true;
                data.maxVisibleModelsPerFrame = 10;
                data.maxPhysicsModelsPerFrame = 4;
                data.physicsLodMaxDistance = 12.0f;
                data.modelLoadMaxDistance = 36.0f;
                data.animationLodMediumDistance = 12.0f;
                data.animationLodFarDistance = 24.0f;
                data.animationLodMediumUpdateInterval = 2;
                data.animationLodFarUpdateInterval = 6;
                data.ragdollAutoFreezeAndLodEnabled = true;
                data.ragdollWorldInteractionTier = "LOW";
                data.irisSamplingLod = 3;
            }
            case MEDIUM -> {
                data.gpuSkinningEnabled = true;
                data.maxVisibleModelsPerFrame = 20;
                data.maxPhysicsModelsPerFrame = 10;
                data.physicsLodMaxDistance = 24.0f;
                data.modelLoadMaxDistance = 64.0f;
                data.animationLodMediumDistance = 24.0f;
                data.animationLodFarDistance = 48.0f;
                data.animationLodMediumUpdateInterval = 2;
                data.animationLodFarUpdateInterval = 4;
                data.ragdollAutoFreezeAndLodEnabled = false;
                data.ragdollWorldInteractionTier = "MEDIUM";
                data.irisSamplingLod = 2;
            }
            case HIGH -> {
                data.gpuSkinningEnabled = true;
                data.maxVisibleModelsPerFrame = 32;
                data.maxPhysicsModelsPerFrame = 16;
                data.physicsLodMaxDistance = 40.0f;
                data.modelLoadMaxDistance = 96.0f;
                data.animationLodMediumDistance = 36.0f;
                data.animationLodFarDistance = 72.0f;
                data.animationLodMediumUpdateInterval = 2;
                data.animationLodFarUpdateInterval = 3;
                data.ragdollAutoFreezeAndLodEnabled = false;
                data.ragdollWorldInteractionTier = "MEDIUM";
                data.irisSamplingLod = 1;
            }
            case ULTRA -> {
                data.gpuSkinningEnabled = true;
                data.maxVisibleModelsPerFrame = 64;
                data.maxPhysicsModelsPerFrame = 32;
                data.physicsLodMaxDistance = 64.0f;
                data.modelLoadMaxDistance = 128.0f;
                data.animationLodMediumDistance = 64.0f;
                data.animationLodFarDistance = 128.0f;
                data.animationLodMediumUpdateInterval = 1;
                data.animationLodFarUpdateInterval = 1;
                data.ragdollAutoFreezeAndLodEnabled = false;
                data.ragdollWorldInteractionTier = "HIGH";
                data.irisSamplingLod = 0;
            }
            case CUSTOM -> {
            }
        }
    }

    /** 检查当前配置是否仍精确匹配某个全局质量预设，否则返回 CUSTOM。 */
    public static QualityPreset detectQualityPreset(ConfigData data) {
        if (data == null) {
            return QualityPreset.MEDIUM;
        }
        for (QualityPreset preset : QualityPreset.selectable()) {
            ConfigData probe = new ConfigData();
            applyQualityPreset(probe, preset);
            if (matchesQualityFields(data, probe)) {
                return preset;
            }
        }
        return QualityPreset.CUSTOM;
    }

    private static boolean matchesQualityFields(ConfigData a, ConfigData b) {
        return a.gpuSkinningEnabled == b.gpuSkinningEnabled
                && a.maxVisibleModelsPerFrame == b.maxVisibleModelsPerFrame
                && a.maxPhysicsModelsPerFrame == b.maxPhysicsModelsPerFrame
                && nearlyEqual(a.physicsLodMaxDistance, b.physicsLodMaxDistance)
                && nearlyEqual(a.modelLoadMaxDistance, b.modelLoadMaxDistance)
                && nearlyEqual(a.animationLodMediumDistance, b.animationLodMediumDistance)
                && nearlyEqual(a.animationLodFarDistance, b.animationLodFarDistance)
                && a.animationLodMediumUpdateInterval == b.animationLodMediumUpdateInterval
                && a.animationLodFarUpdateInterval == b.animationLodFarUpdateInterval
                && a.ragdollAutoFreezeAndLodEnabled == b.ragdollAutoFreezeAndLodEnabled
                && ConfigData.normalizeRagdollWorldInteractionTier(a.ragdollWorldInteractionTier)
                        .equals(ConfigData.normalizeRagdollWorldInteractionTier(b.ragdollWorldInteractionTier))
                && a.irisSamplingLod == b.irisSamplingLod;
    }

    private static boolean nearlyEqual(float a, float b) {
        return Math.abs(a - b) < 1e-3f;
    }
}
