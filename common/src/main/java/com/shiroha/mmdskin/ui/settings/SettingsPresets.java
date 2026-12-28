/* 文件职责：定义全局质量预设与远距 LOD 预设，提供配置应用与检测纯函数。 */
package com.shiroha.mmdskin.ui.settings;

import com.shiroha.mmdskin.config.ConfigData;

import java.util.Locale;

public final class SettingsPresets {
    private SettingsPresets() {
    }

    public enum QualityPreset {
        ULTRA_LOW("ULTRA_LOW", "极低"),
        LOW("LOW", "低"),
        MEDIUM("MEDIUM", "中"),
        HIGH("HIGH", "高"),
        ULTRA("ULTRA", "最高"),
        MAX("MAX", "MAX"),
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
                case "ULTRA_LOW" -> ULTRA_LOW;
                case "LOW" -> LOW;
                case "HIGH" -> HIGH;
                case "ULTRA" -> ULTRA;
                case "MAX" -> MAX;
                case "CUSTOM" -> CUSTOM;
                default -> MEDIUM;
            };
        }

        public static QualityPreset[] selectable() {
            return new QualityPreset[]{ULTRA_LOW, LOW, MEDIUM, HIGH, ULTRA, MAX};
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
            case ULTRA_LOW -> {
                data.gpuSkinningEnabled = true;
                data.maxVisibleModelsPerFrame = 4;
                data.maxPhysicsModelsPerFrame = 1;
                data.physicsLodMaxDistance = 6.0f;
                data.modelLoadMaxDistance = 20.0f;
                data.animationLodMediumDistance = 6.0f;
                data.animationLodFarDistance = 12.0f;
                data.animationLodMediumUpdateInterval = 4;
                data.animationLodFarUpdateInterval = 12;
                data.ragdollAutoFreezeAndLodEnabled = true;
                data.ragdollWorldInteractionTier = "LOW";
                data.irisSamplingLod = 3;
                data.highPrecisionModelLimitEnabled = true;
                data.highPrecisionModelLimit = 1;
                data.frustumCullingEnabled = true;
                data.lodPreset = LodPreset.CUSTOM.id();
            }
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
                data.highPrecisionModelLimitEnabled = true;
                data.highPrecisionModelLimit = 8;
                data.frustumCullingEnabled = true;
                applyLodPreset(data, LodPreset.AGGRESSIVE);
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
                data.highPrecisionModelLimitEnabled = true;
                data.highPrecisionModelLimit = 16;
                data.frustumCullingEnabled = true;
                applyLodPreset(data, LodPreset.BALANCED);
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
                data.highPrecisionModelLimitEnabled = true;
                data.highPrecisionModelLimit = 24;
                data.frustumCullingEnabled = true;
                data.lodPreset = LodPreset.CUSTOM.id();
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
                data.highPrecisionModelLimitEnabled = false;
                data.highPrecisionModelLimit = 64;
                data.frustumCullingEnabled = true;
                applyLodPreset(data, LodPreset.OFF);
            }
            case MAX -> {
                data.gpuSkinningEnabled = true;
                data.maxVisibleModelsPerFrame = 128;
                data.maxPhysicsModelsPerFrame = 64;
                data.physicsLodMaxDistance = 128.0f;
                data.modelLoadMaxDistance = 256.0f;
                data.animationLodMediumDistance = 128.0f;
                data.animationLodFarDistance = 192.0f;
                data.animationLodMediumUpdateInterval = 1;
                data.animationLodFarUpdateInterval = 1;
                data.ragdollAutoFreezeAndLodEnabled = false;
                data.ragdollWorldInteractionTier = "HIGH";
                data.irisSamplingLod = 0;
                data.highPrecisionModelLimitEnabled = false;
                data.highPrecisionModelLimit = 64;
                data.frustumCullingEnabled = true;
                data.lodPreset = LodPreset.CUSTOM.id();
            }
            case CUSTOM -> {
            }
        }
    }

    private static final java.util.EnumMap<QualityPreset, ConfigData> QUALITY_PROBES = buildQualityProbes();
    private static final java.util.EnumMap<LodPreset, ConfigData> LOD_PROBES = buildLodProbes();

    private static java.util.EnumMap<QualityPreset, ConfigData> buildQualityProbes() {
        var map = new java.util.EnumMap<QualityPreset, ConfigData>(QualityPreset.class);
        for (QualityPreset preset : QualityPreset.selectable()) {
            ConfigData probe = new ConfigData();
            applyQualityPreset(probe, preset);
            map.put(preset, probe);
        }
        return map;
    }

    private static java.util.EnumMap<LodPreset, ConfigData> buildLodProbes() {
        var map = new java.util.EnumMap<LodPreset, ConfigData>(LodPreset.class);
        for (LodPreset preset : LodPreset.selectable()) {
            ConfigData probe = new ConfigData();
            applyLodPreset(probe, preset);
            map.put(preset, probe);
        }
        return map;
    }

    /** 检查当前配置是否仍精确匹配某个全局质量预设，否则返回 CUSTOM。 */
    public static QualityPreset detectQualityPreset(ConfigData data) {
        if (data == null) {
            return QualityPreset.MEDIUM;
        }
        for (QualityPreset preset : QualityPreset.selectable()) {
            if (matchesQualityFields(data, QUALITY_PROBES.get(preset))) {
                return preset;
            }
        }
        return QualityPreset.CUSTOM;
    }

    /** 应用远距 LOD 预设，联动更新动画降频、物理距离与加载距离闸门。 */
    public static void applyLodPreset(ConfigData data, LodPreset preset) {
        if (data == null || preset == null || preset == LodPreset.CUSTOM) {
            return;
        }
        data.lodPreset = preset.id();
        switch (preset) {
            case OFF -> {
                data.animationLodMediumDistance = 64.0f;
                data.animationLodFarDistance = 128.0f;
                data.animationLodMediumUpdateInterval = 1;
                data.animationLodFarUpdateInterval = 1;
                data.physicsLodMaxDistance = 64.0f;
                data.modelLoadMaxDistance = 128.0f;
            }
            case BALANCED -> {
                data.animationLodMediumDistance = 24.0f;
                data.animationLodFarDistance = 48.0f;
                data.animationLodMediumUpdateInterval = 2;
                data.animationLodFarUpdateInterval = 4;
                data.physicsLodMaxDistance = 24.0f;
                data.modelLoadMaxDistance = 64.0f;
            }
            case AGGRESSIVE -> {
                data.animationLodMediumDistance = 12.0f;
                data.animationLodFarDistance = 24.0f;
                data.animationLodMediumUpdateInterval = 2;
                data.animationLodFarUpdateInterval = 6;
                data.physicsLodMaxDistance = 12.0f;
                data.modelLoadMaxDistance = 36.0f;
            }
            case CUSTOM -> {
            }
        }
    }

    /** 检查当前 LOD 参数是否仍精确匹配某个预设，否则返回 CUSTOM。 */
    public static LodPreset detectLodPreset(ConfigData data) {
        if (data == null) {
            return LodPreset.BALANCED;
        }
        for (LodPreset preset : LodPreset.selectable()) {
            if (matchesLodFields(data, LOD_PROBES.get(preset))) {
                return preset;
            }
        }
        return LodPreset.CUSTOM;
    }

    private static boolean matchesLodFields(ConfigData a, ConfigData b) {
        return nearlyEqual(a.animationLodMediumDistance, b.animationLodMediumDistance)
                && nearlyEqual(a.animationLodFarDistance, b.animationLodFarDistance)
                && a.animationLodMediumUpdateInterval == b.animationLodMediumUpdateInterval
                && a.animationLodFarUpdateInterval == b.animationLodFarUpdateInterval
                && nearlyEqual(a.physicsLodMaxDistance, b.physicsLodMaxDistance)
                && nearlyEqual(a.modelLoadMaxDistance, b.modelLoadMaxDistance);
    }

    private static boolean matchesQualityFields(ConfigData a, ConfigData b) {
        return a.gpuSkinningEnabled == b.gpuSkinningEnabled
                && a.maxVisibleModelsPerFrame == b.maxVisibleModelsPerFrame
                && a.maxPhysicsModelsPerFrame == b.maxPhysicsModelsPerFrame
                && a.highPrecisionModelLimitEnabled == b.highPrecisionModelLimitEnabled
                && a.highPrecisionModelLimit == b.highPrecisionModelLimit
                && a.frustumCullingEnabled == b.frustumCullingEnabled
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
