/* 文件职责：验证全局质量预设联动、手动微调检测与双模式 Schema 覆盖。 */
package com.shiroha.mmdskin.ui.settings;

import com.shiroha.mmdskin.config.ConfigData;
import com.shiroha.mmdskin.ui.settings.SettingsPresets.QualityPreset;
import com.shiroha.mmdskin.ui.settings.SettingsSchema.SettingItem;
import com.shiroha.mmdskin.ui.settings.SettingsSchema.SettingTab;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SettingsPresetsTest {
    @Test
    void qualityPresetsApplyAndDetectRoundTrip() {
        for (QualityPreset preset : QualityPreset.selectable()) {
            ConfigData data = new ConfigData();
            data.lightingEnabled = false;
            SettingsPresets.applyQualityPreset(data, preset);
            assertEquals(preset.id(), data.globalQualityPreset);
            assertEquals(preset, SettingsPresets.detectQualityPreset(data));
            assertFalse(data.lightingEnabled, "质量预设不应覆盖个人偏好项 lightingEnabled");
        }
    }

    @Test
    void manualTweakReportsCustomPreset() {
        ConfigData data = new ConfigData();
        SettingsPresets.applyQualityPreset(data, QualityPreset.MEDIUM);
        assertEquals(QualityPreset.MEDIUM, SettingsPresets.detectQualityPreset(data));

        data.maxVisibleModelsPerFrame = 25;
        assertEquals(QualityPreset.CUSTOM, SettingsPresets.detectQualityPreset(data));
    }

    @Test
    void schemaBasicSubsetIsStrictlySmallerThanFull() {
        List<SettingTab> tabs = SettingsSchema.buildTabs();
        assertEquals(9, tabs.size());

        List<SettingItem> basic = SettingsSchema.basicItems(tabs);
        List<SettingItem> all = SettingsSchema.allItems(tabs);

        assertFalse(basic.isEmpty());
        assertTrue(basic.size() < all.size(), "普通界面选项应为高级全量选项的子集");
        assertTrue(all.size() >= 45, "高级选项应覆盖全量配置项");

        ConfigData defaults = new ConfigData();
        for (SettingItem item : all) {
            assertFalse(item.isModified(defaults), "默认值下不应标记为已修改: " + item.key);
            assertNotEquals(null, item.label);
        }
    }

    @Test
    void lodPresetsApplyAndPreserveManualTweaks() {
        ConfigData data = new ConfigData();
        assertEquals(SettingsPresets.LodPreset.BALANCED, SettingsPresets.detectLodPreset(data));

        SettingsPresets.applyLodPreset(data, SettingsPresets.LodPreset.AGGRESSIVE);
        assertEquals(SettingsPresets.LodPreset.AGGRESSIVE, SettingsPresets.detectLodPreset(data));

        SettingsPresets.applyLodPreset(data, SettingsPresets.LodPreset.OFF);
        assertEquals(1, data.animationLodFarUpdateInterval);
        assertEquals(SettingsPresets.LodPreset.OFF, SettingsPresets.detectLodPreset(data));

        data.animationLodFarUpdateInterval = 5;
        assertEquals(SettingsPresets.LodPreset.CUSTOM, SettingsPresets.detectLodPreset(data));
    }

    @Test
    void newPerfOptionsAreMarkedExperimental() {
        List<SettingItem> all = SettingsSchema.allItems(SettingsSchema.buildTabs());
        for (String key : List.of("highPrecisionModelLimitEnabled", "highPrecisionModelLimit", "lodPreset", "frustumCullingEnabled")) {
            SettingItem found = all.stream().filter(i -> i.key.equals(key)).findFirst().orElseThrow();
            assertTrue(found.experimental, key + " 必须标注为实验");
        }
    }

    @Test
    void ultraPresetKeepsFrustumCullingEnabled() {
        ConfigData data = new ConfigData();
        SettingsPresets.applyQualityPreset(data, QualityPreset.ULTRA);
        assertTrue(data.frustumCullingEnabled, "ULTRA 预设应保持视锥体剔除开启");
        assertEquals(QualityPreset.ULTRA, SettingsPresets.detectQualityPreset(data));
    }

    @Test
    void informationArchitectureAndRagdollFiveParamsAndSimpleRigorousCopy() {
        List<SettingItem> all = SettingsSchema.allItems(SettingsSchema.buildTabs());

        // 普通模式应包含玩家最关心的视觉/好玩开关与文案风格开关
        for (String key : List.of(
                "simpleTextMode",
                "toonOutlineEnabled",
                "toonOutlineWidth",
                "corpseKeepMode",
                "ragdollRandomPoseEnabled",
                "ragdollCloseEyesOnDeath")) {
            SettingItem item = all.stream().filter(i -> i.key.equals(key)).findFirst().orElseThrow();
            assertTrue(item.basic, key + " 应属于普通模式");
        }

        // 高级模式应容纳工程术语项与新增的 5 个布娃娃物理参数
        for (String key : List.of(
                "gpuSkinningEnabled",
                "highPrecisionModelLimitEnabled",
                "frustumCullingEnabled",
                "lodPreset",
                "irisShaderEntityCompatEnabled",
                "ragdollFriction",
                "ragdollRestitution",
                "ragdollLinearDamping",
                "ragdollAngularDamping",
                "ragdollGravityMultiplier")) {
            SettingItem item = all.stream().filter(i -> i.key.equals(key)).findFirst().orElseThrow();
            assertFalse(item.basic, key + " 应属于高级模式");
        }

        // 临时压测字段应已隐藏
        assertTrue(all.stream().noneMatch(i -> "debugRapidDeathCount".equals(i.key)),
                "debugRapidDeathCount 不应再暴露在设置界面");

        // 简易与严谨双文案回退均非空且能区分
        SettingItem gpu = all.stream().filter(i -> "gpuSkinningEnabled".equals(i.key)).findFirst().orElseThrow();
        assertNotEquals(gpu.displayLabel(true), gpu.displayLabel(false));
        assertFalse(gpu.displayHint(true).isEmpty());
        assertFalse(gpu.displayHint(false).isEmpty());
    }
}
