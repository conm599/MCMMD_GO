/* 文件职责：验证全局客户端配置的归一化、复制与 UTF-8 持久化行为。 */
package com.shiroha.mmdskin.config;

import java.io.IOException;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.LinkedHashMap;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ConfigDataTest {
    @Test
    void shouldClampPerformancePhysicsAndVrFields() throws Exception {
        ConfigData data = new ConfigData();
        data.performanceLogIntervalSeconds = 0;
        data.maxVisibleModelsPerFrame = 0;
        data.modelLoadMaxDistance = -3.0f;
        data.animationLodMediumDistance = -1.0f;
        data.animationLodFarDistance = 2.0f;
        data.animationLodMediumUpdateInterval = 0;
        data.animationLodFarUpdateInterval = 0;
        data.maxPhysicsModelsPerFrame = 0;
        data.physicsLodMaxDistance = -5.0f;
        data.vrArmIKStrength = 9.0f;

        invokeNormalize(data);

        assertEquals(1, data.performanceLogIntervalSeconds);
        assertEquals(1, data.maxVisibleModelsPerFrame);
        assertEquals(0.0f, data.modelLoadMaxDistance);
        assertEquals(0.0f, data.animationLodMediumDistance);
        assertEquals(2.0f, data.animationLodFarDistance);
        assertEquals(1, data.animationLodMediumUpdateInterval);
        assertEquals(1, data.animationLodFarUpdateInterval);
        assertEquals(1, data.maxPhysicsModelsPerFrame);
        assertEquals(0.0f, data.physicsLodMaxDistance);
        assertEquals(1.0f, data.vrArmIKStrength);
    }

    @Test
    void shouldFallbackVrStrengthAndKeepMobReplacementMapInitialized() throws Exception {
        ConfigData data = new ConfigData();
        data.vrArmIKStrength = Float.NaN;
        data.modelLoadMaxDistance = Float.NaN;
        data.mobModelReplacements = null;

        invokeNormalize(data);

        assertEquals(1.0f, data.vrArmIKStrength);
        // NaN 必须回退到默认闸门距离，否则距离比较恒不成立（等于永不加载模型）。
        assertEquals(64.0f, data.modelLoadMaxDistance);
        assertNotNull(data.mobModelReplacements);
    }

    @Test
    void shouldPreserveReplacementMappingsWhenCopying() {
        ConfigData source = new ConfigData();
        source.mobModelReplacements = new LinkedHashMap<>();
        source.mobModelReplacements.put("minecraft:zombie", "mmd/zombie");

        ConfigData target = new ConfigData();
        source.copyTo(target);

        assertEquals("mmd/zombie", target.mobModelReplacements.get("minecraft:zombie"));
        assertEquals(1, target.mobModelReplacements.size());
    }

    @Test
    void shouldCopyIntoProvidedTargetInstance() {
        ConfigData source = new ConfigData();
        source.mobModelReplacements.put("minecraft:skeleton", "mmd/skeleton");
        ConfigData target = new ConfigData();

        source.copyTo(target);

        assertNotSame(source.mobModelReplacements, target.mobModelReplacements);
        assertEquals(source.textureCacheBudgetMB, target.textureCacheBudgetMB);
        assertEquals("mmd/skeleton", target.mobModelReplacements.get("minecraft:skeleton"));
    }

    @Test
    void shouldPersistUtf8ConfigAndReloadNormalizedValues(@TempDir Path tempDir) {
        ConfigData source = new ConfigData();
        source.mobModelReplacements.put("minecraft:苦力怕", "模型-测试");
        source.vrArmIKStrength = 3.0f;
        source.performanceLogIntervalSeconds = 0;

        source.save(tempDir);
        ConfigData loaded = ConfigData.load(tempDir);

        assertEquals("模型-测试", loaded.mobModelReplacements.get("minecraft:苦力怕"));
        assertEquals(1.0f, loaded.vrArmIKStrength);
        assertEquals(1, loaded.performanceLogIntervalSeconds);
    }

    @Test
    void shouldDefaultAndClampFirstPersonNeckCut(@TempDir Path tempDir) {
        ConfigData defaults = new ConfigData();
        assertFalse(defaults.firstPersonNeckCutEnabled);
        assertEquals(0.0f, defaults.firstPersonNeckCutOffset);

        defaults.firstPersonNeckCutEnabled = true;
        defaults.firstPersonNeckCutOffset = 9.5f;
        defaults.save(tempDir);
        ConfigData loaded = ConfigData.load(tempDir);
        assertTrue(loaded.firstPersonNeckCutEnabled);
        assertEquals(4.0f, loaded.firstPersonNeckCutOffset);

        loaded.firstPersonNeckCutOffset = -9.5f;
        loaded.save(tempDir);
        assertEquals(-4.0f, ConfigData.load(tempDir).firstPersonNeckCutOffset);
    }

    @Test
    void shouldDefaultNormalizeAndPersistToonStyleAndModelEmission(@TempDir Path tempDir) throws Exception {
        ConfigData defaults = new ConfigData();
        assertEquals(0, defaults.toonStyle);
        assertEquals(0.0f, defaults.modelEmission);

        defaults.toonStyle = 7;
        defaults.modelEmission = 2.5f;
        invokeNormalize(defaults);
        assertEquals(0, defaults.toonStyle);
        assertEquals(1.0f, defaults.modelEmission);

        defaults.toonStyle = 1;
        defaults.modelEmission = -0.3f;
        invokeNormalize(defaults);
        assertEquals(1, defaults.toonStyle);
        assertEquals(0.0f, defaults.modelEmission);

        defaults.modelEmission = Float.NaN;
        invokeNormalize(defaults);
        assertEquals(0.0f, defaults.modelEmission);

        defaults.toonStyle = 1;
        defaults.modelEmission = 0.35f;
        defaults.save(tempDir);
        ConfigData loaded = ConfigData.load(tempDir);
        assertEquals(1, loaded.toonStyle);
        assertEquals(0.35f, loaded.modelEmission, 1e-5f);
    }

    @Test
    void shouldDefaultAndNormalizeRagdollJointStrengthAndNewToggles(@TempDir Path tempDir) throws Exception {
        ConfigData defaults = new ConfigData();
        assertEquals(1.20f, defaults.ragdollJointStrength);
        assertFalse(defaults.ragdollRandomPoseEnabled);
        assertTrue(defaults.ragdollRandomPhysicsEnabled);
        assertEquals(0.20f, defaults.ragdollRandomPhysicsMin);
        assertEquals(1.70f, defaults.ragdollRandomPhysicsMax);
        assertFalse(defaults.ragdollCloseEyesOnDeath);

        defaults.ragdollJointStrength = Float.NaN;
        defaults.ragdollRandomPhysicsMin = Float.NaN;
        defaults.ragdollRandomPhysicsMax = 9.0f;
        invokeNormalize(defaults);
        assertEquals(1.20f, defaults.ragdollJointStrength);
        assertEquals(0.20f, defaults.ragdollRandomPhysicsMin);
        assertEquals(5.0f, defaults.ragdollRandomPhysicsMax);

        defaults.ragdollRandomPhysicsMin = 4.2f;
        defaults.ragdollRandomPhysicsMax = 0.8f;
        invokeNormalize(defaults);
        assertEquals(0.8f, defaults.ragdollRandomPhysicsMin);
        assertEquals(4.2f, defaults.ragdollRandomPhysicsMax);

        defaults.ragdollJointStrength = 99.0f;
        invokeNormalize(defaults);
        assertEquals(4.0f, defaults.ragdollJointStrength);

        defaults.ragdollJointStrength = 0.05f;
        invokeNormalize(defaults);
        assertEquals(0.3f, defaults.ragdollJointStrength);

        defaults.ragdollJointStrength = 1.65f;
        defaults.ragdollRandomPhysicsEnabled = true;
        defaults.ragdollRandomPhysicsMin = 0.5f;
        defaults.ragdollRandomPhysicsMax = 4.5f;
        defaults.ragdollCloseEyesOnDeath = true;
        defaults.save(tempDir);

        ConfigData loaded = ConfigData.load(tempDir);
        assertEquals(1.65f, loaded.ragdollJointStrength);
        assertTrue(loaded.ragdollRandomPhysicsEnabled);
        assertEquals(0.5f, loaded.ragdollRandomPhysicsMin);
        assertEquals(4.5f, loaded.ragdollRandomPhysicsMax);
        assertTrue(loaded.ragdollCloseEyesOnDeath);
    }

    @Test
    void shouldRemoveTemporaryFileAfterAtomicSave(@TempDir Path tempDir) throws IOException {
        new ConfigData().save(tempDir);

        try (var files = Files.list(tempDir)) {
            assertFalse(files.anyMatch(path -> path.getFileName().toString().endsWith(".tmp")));
        }
    }

    @Test
    void shouldStripLegacyAutoDownloadKeysOnConfigLoad(@TempDir Path tempDir) throws IOException {
        Files.writeString(tempDir.resolve("config.json"),
                "{\n  \"schemaVersion\": 3,\n  \"autoDownloadNearbyModels\": true,\n  \"autoDownloadRadius\": 64\n}",
                StandardCharsets.UTF_8);

        ConfigData.load(tempDir);

        String written = Files.readString(tempDir.resolve("config.json"), StandardCharsets.UTF_8);
        assertFalse(written.contains("autoDownloadNearbyModels"));
        assertFalse(written.contains("autoDownloadRadius"));
    }

    @Test
    void shouldDefaultModelHeightArmReachToFalseAndToggleThroughConfigManager() {
        ConfigData data = new ConfigData();
        assertFalse(data.modelHeightArmReachEnabled);

        try {
            ConfigManager.init(new AbstractMmdSkinConfig(data) {
            });
            assertFalse(ConfigManager.isModelHeightArmReachEnabled());

            ConfigManager.setModelHeightArmReachEnabled(true);
            assertTrue(data.modelHeightArmReachEnabled);
            assertTrue(ConfigManager.isModelHeightArmReachEnabled());

            ConfigManager.setModelHeightArmReachEnabled(false);
            assertFalse(data.modelHeightArmReachEnabled);
            assertFalse(ConfigManager.isModelHeightArmReachEnabled());
        } finally {
            ConfigManager.init(null);
        }
    }

    @Test
    void shouldDefaultRagdollAutoFreezeOffAndClampPhysicsKeepToAtLeastFiveSeconds() throws Exception {
        ConfigData data = new ConfigData();
        assertFalse(data.ragdollAutoFreezeAndLodEnabled);
        assertFalse(data.ragdollForceCreateOnDeath);
        assertEquals(5, data.ragdollPhysicsKeepSeconds);

        try {
            ConfigManager.init(new AbstractMmdSkinConfig(data) {});
            assertFalse(ConfigManager.isRagdollForceCreateOnDeath());
            data.ragdollForceCreateOnDeath = true;
            assertTrue(ConfigManager.isRagdollForceCreateOnDeath());
        } finally {
            ConfigManager.init(null);
        }

        data.ragdollPhysicsKeepSeconds = 1;
        invokeNormalize(data);
        assertEquals(5, data.ragdollPhysicsKeepSeconds);
    }

    @Test
    void shouldMigrateLegacyDefaultSixtySecondRagdollPhysicsToFiveSeconds(@TempDir Path tempDir) throws IOException {
        Files.writeString(tempDir.resolve("config.json"),
                "{\n  \"schemaVersion\": 3,\n  \"ragdollPhysicsKeepSeconds\": 60\n}",
                StandardCharsets.UTF_8);

        ConfigData loaded = ConfigData.load(tempDir);

        assertFalse(loaded.ragdollAutoFreezeAndLodEnabled);
        assertEquals(5, loaded.ragdollPhysicsKeepSeconds);
    }

    @Test
    void shouldClampHighRiskPerformanceFieldsAndPreserveLegacyDebugField(@TempDir Path tempDir) throws Exception {
        ConfigData data = new ConfigData();
        data.modelPoolMaxCount = 9999;
        data.maxVisibleModelsPerFrame = 9999;
        data.maxPhysicsModelsPerFrame = 9999;
        data.modelLoadMaxDistance = 9999.0f;
        data.animationLodMediumDistance = 9999.0f;
        data.animationLodFarDistance = 9999.0f;
        data.animationLodMediumUpdateInterval = 99;
        data.animationLodFarUpdateInterval = 99;
        data.performanceLogIntervalSeconds = 999;
        data.physicsMaxSubstepCount = 999;
        data.physicsLodMaxDistance = 999.0f;
        data.textureCacheBudgetMB = 99999;
        data.debugRapidDeathCount = 999;

        invokeNormalize(data);

        assertEquals(128, data.modelPoolMaxCount);
        assertEquals(128, data.maxVisibleModelsPerFrame);
        assertEquals(64, data.maxPhysicsModelsPerFrame);
        assertEquals(512.0f, data.modelLoadMaxDistance);
        assertEquals(256.0f, data.animationLodMediumDistance);
        assertEquals(512.0f, data.animationLodFarDistance);
        assertEquals(16, data.animationLodMediumUpdateInterval);
        assertEquals(32, data.animationLodFarUpdateInterval);
        assertEquals(60, data.performanceLogIntervalSeconds);
        assertEquals(15, data.physicsMaxSubstepCount);
        assertEquals(256.0f, data.physicsLodMaxDistance);
        assertEquals(2048, data.textureCacheBudgetMB);
        assertEquals(50, data.debugRapidDeathCount);

        data.textureCacheBudgetMB = 1;
        data.debugRapidDeathCount = -5;
        invokeNormalize(data);
        assertEquals(64, data.textureCacheBudgetMB);
        assertEquals(0, data.debugRapidDeathCount);

        // 老 JSON 仅带 debugRapidDeathCount 且缺少 simpleTextMode / 布娃娃 5 参数时必须正常反序列化与迁移
        Files.writeString(tempDir.resolve("config.json"),
                "{\n  \"schemaVersion\": 3,\n  \"debugRapidDeathCount\": 3\n}",
                StandardCharsets.UTF_8);
        ConfigData loaded = ConfigData.load(tempDir);
        assertEquals(3, loaded.debugRapidDeathCount);
        assertTrue(loaded.simpleTextMode);
        assertEquals(0.70f, loaded.ragdollFriction, 1e-5f);
        assertEquals(0.04f, loaded.ragdollRestitution, 1e-5f);
        assertEquals(0.22f, loaded.ragdollLinearDamping, 1e-5f);
        assertEquals(0.55f, loaded.ragdollAngularDamping, 1e-5f);
        assertEquals(1.00f, loaded.ragdollGravityMultiplier, 1e-5f);
    }

    @Test
    void shouldDefaultClampAndExposeRagdollFivePhysicsParamsAndSimpleTextMode() throws Exception {
        ConfigData data = new ConfigData();
        assertTrue(data.simpleTextMode);
        assertEquals(0.70f, data.ragdollFriction, 1e-5f);
        assertEquals(0.04f, data.ragdollRestitution, 1e-5f);
        assertEquals(0.22f, data.ragdollLinearDamping, 1e-5f);
        assertEquals(0.55f, data.ragdollAngularDamping, 1e-5f);
        assertEquals(1.00f, data.ragdollGravityMultiplier, 1e-5f);

        data.ragdollFriction = Float.NaN;
        data.ragdollRestitution = 5.0f;
        data.ragdollLinearDamping = 1.5f;
        data.ragdollAngularDamping = -1.0f;
        data.ragdollGravityMultiplier = 9.0f;
        invokeNormalize(data);

        assertEquals(0.70f, data.ragdollFriction, 1e-5f);
        assertEquals(1.00f, data.ragdollRestitution, 1e-5f);
        assertEquals(0.99f, data.ragdollLinearDamping, 1e-5f);
        assertEquals(0.00f, data.ragdollAngularDamping, 1e-5f);
        assertEquals(3.00f, data.ragdollGravityMultiplier, 1e-5f);

        data.simpleTextMode = false;
        data.ragdollFriction = 1.25f;
        data.ragdollGravityMultiplier = 0.50f;
        try {
            ConfigManager.init(new AbstractMmdSkinConfig(data) {});
            assertFalse(ConfigManager.isSimpleTextMode());
            assertEquals(1.25f, ConfigManager.getRagdollFriction(), 1e-5f);
            assertEquals(1.00f, ConfigManager.getRagdollRestitution(), 1e-5f);
            assertEquals(0.99f, ConfigManager.getRagdollLinearDamping(), 1e-5f);
            assertEquals(0.00f, ConfigManager.getRagdollAngularDamping(), 1e-5f);
            assertEquals(0.50f, ConfigManager.getRagdollGravityMultiplier(), 1e-5f);
        } finally {
            ConfigManager.init(null);
        }
    }

    @Test
    void shouldHandleNonFiniteFloatsAndUnknownEnumStringsInNormalize() throws Exception {
        ConfigData data = new ConfigData();
        data.animationLodMediumDistance = Float.POSITIVE_INFINITY;
        data.animationLodFarDistance = Float.NEGATIVE_INFINITY;
        data.physicsLodMaxDistance = Float.NaN;
        data.physicsSpringBaselineOffset = Float.POSITIVE_INFINITY;
        data.corpseKeepRadius = Double.NaN;
        data.ragdollDeathAnimSeconds = Float.NaN;
        data.toonRimPower = Float.NaN;
        data.toonRimIntensity = Float.POSITIVE_INFINITY;
        data.toonShadowR = Float.NaN;
        data.toonShadowG = Float.NEGATIVE_INFINITY;
        data.toonShadowB = Float.NaN;
        data.toonSpecularPower = Float.NaN;
        data.toonSpecularIntensity = Float.NaN;
        data.toonOutlineWidth = Float.NaN;
        data.toonOutlineR = Float.NaN;
        data.toonOutlineG = Float.NaN;
        data.toonOutlineB = Float.NaN;
        data.corpseKeepMode = "   invalid_mode ";
        data.ragdollWorldInteractionTier = "ultra_high";
        data.lodPreset = "mystery";
        data.globalQualityPreset = "unknown_preset";

        invokeNormalize(data);

        assertEquals(24.0f, data.animationLodMediumDistance, 1e-5f);
        assertEquals(48.0f, data.animationLodFarDistance, 1e-5f);
        assertEquals(24.0f, data.physicsLodMaxDistance, 1e-5f);
        assertEquals(0.0f, data.physicsSpringBaselineOffset, 1e-5f);
        assertEquals(48.0, data.corpseKeepRadius, 1e-5);
        assertEquals(0.0f, data.ragdollDeathAnimSeconds, 1e-5f);
        assertEquals(5.6f, data.toonRimPower, 1e-5f);
        assertEquals(0.02f, data.toonRimIntensity, 1e-5f);
        assertEquals(0.78f, data.toonShadowR, 1e-5f);
        assertEquals(0.84f, data.toonShadowG, 1e-5f);
        assertEquals(0.94f, data.toonShadowB, 1e-5f);
        assertEquals(96.0f, data.toonSpecularPower, 1e-5f);
        assertEquals(0.015f, data.toonSpecularIntensity, 1e-5f);
        assertEquals(0.0022f, data.toonOutlineWidth, 1e-5f);
        assertEquals(0.06f, data.toonOutlineR, 1e-5f);
        assertEquals(0.08f, data.toonOutlineG, 1e-5f);
        assertEquals(0.12f, data.toonOutlineB, 1e-5f);
        assertEquals("NEARBY", data.corpseKeepMode);
        assertEquals("MEDIUM", data.ragdollWorldInteractionTier);
        assertEquals("BALANCED", data.lodPreset);
        assertEquals("MEDIUM", data.globalQualityPreset);
    }

    @Test
    void shouldFallbackToDefaultsWhenJsonIsCorruptedOrMissingFields(@TempDir Path tempDir) throws IOException {
        Path configFile = tempDir.resolve("config.json");
        Files.writeString(configFile, "{ this is not valid json", StandardCharsets.UTF_8);

        ConfigData fromCorrupted = ConfigData.load(tempDir);
        assertNotNull(fromCorrupted);
        assertEquals(ConfigData.CURRENT_SCHEMA_VERSION, fromCorrupted.schemaVersion);
        assertTrue(fromCorrupted.lightingEnabled);
        assertNotNull(fromCorrupted.mobModelReplacements);

        Files.writeString(configFile, "{\"schemaVersion\": 1}", StandardCharsets.UTF_8);
        ConfigData fromMinimal = ConfigData.load(tempDir);
        assertEquals(ConfigData.CURRENT_SCHEMA_VERSION, fromMinimal.schemaVersion);
        assertTrue(fromMinimal.simpleTextMode);
        assertEquals(24.0f, fromMinimal.animationLodMediumDistance, 1e-5f);
        assertEquals(48.0f, fromMinimal.animationLodFarDistance, 1e-5f);
        assertEquals("NEARBY", fromMinimal.corpseKeepMode);
    }

    @Test
    void shouldPreserveOtherFieldsWhenMigrationIntFieldsAreMalformed(@TempDir Path tempDir) throws IOException {
        Path configFile = tempDir.resolve("config.json");
        Files.writeString(configFile,
                "{\"schemaVersion\":\"oops\",\"ragdollPhysicsKeepSeconds\":\"bad\",\"maxCorpses\":22,\"lightingEnabled\":false}",
                StandardCharsets.UTF_8);

        ConfigData loaded = ConfigData.load(tempDir);
        assertEquals(ConfigData.CURRENT_SCHEMA_VERSION, loaded.schemaVersion);
        assertEquals(5, loaded.ragdollPhysicsKeepSeconds);
        assertEquals(22, loaded.maxCorpses);
        assertFalse(loaded.lightingEnabled);
    }

    @Test
    void shouldClampPhysicsCameraAndCorpseSecondsAndHandleNonFinite() throws Exception {
        ConfigData data = new ConfigData();
        data.physicsGravityY = Float.NaN;
        data.physicsFps = 0.0f;
        data.physicsInertiaStrength = Float.POSITIVE_INFINITY;
        data.physicsMaxLinearVelocity = -5.0f;
        data.physicsMaxAngularVelocity = 999.0f;
        data.physicsArmAvoidanceDistance = Float.NEGATIVE_INFINITY;
        data.firstPersonCameraForwardOffset = 10.0f;
        data.firstPersonCameraVerticalOffset = -10.0f;
        data.corpseKeepSeconds = Long.MAX_VALUE;

        invokeNormalize(data);

        assertEquals(-98.0f, data.physicsGravityY);
        assertEquals(30.0f, data.physicsFps);
        assertEquals(0.5f, data.physicsInertiaStrength);
        assertEquals(1.0f, data.physicsMaxLinearVelocity);
        assertEquals(100.0f, data.physicsMaxAngularVelocity);
        assertEquals(0.0f, data.physicsArmAvoidanceDistance);
        assertEquals(0.0f, new ConfigData().physicsArmAvoidanceDistance);
        assertEquals(0.0f, ConfigManager.getPhysicsArmAvoidanceDistance());
        assertEquals(0.0f, new IPhysicsConfig() {}.getPhysicsArmAvoidanceDistance());
        assertEquals(2.0f, data.firstPersonCameraForwardOffset);
        assertEquals(-2.0f, data.firstPersonCameraVerticalOffset);
        assertEquals(3600L, data.corpseKeepSeconds);
    }

    @Test
    void shouldBackupCorruptConfigAndAlignRagdollJointDefault(@TempDir Path tempDir) throws IOException {
        Path configFile = tempDir.resolve("config.json");
        Files.writeString(configFile, "{broken", StandardCharsets.UTF_8);

        ConfigData.load(tempDir);
        try (var stream = Files.list(tempDir)) {
            assertTrue(stream.anyMatch(p -> p.getFileName().toString().startsWith("config.json.corrupt.")));
        }

        ConfigData source = new ConfigData();
        source.physicsFps = Float.NaN;
        source.copyTo(null);
        ConfigData target = new ConfigData();
        source.copyTo(target);
        assertEquals(60.0f, target.physicsFps);

        assertEquals(1.20f, new ConfigData().ragdollJointStrength);
        assertEquals(1.20f, ConfigManager.getRagdollJointStrength());
        assertEquals(1.20f, new IRagdollConfig() {}.getRagdollJointStrength());
    }

    @Test
    void shouldDefaultAndMigrateMpSyncRagdollToDisabled(@TempDir Path tempDir) throws IOException {
        assertFalse(new ConfigData().mpSyncRagdoll);
        assertFalse(new IMultiplayerConfig() {}.isMpSyncRagdoll());

        Path configFile = tempDir.resolve("config.json");
        Files.writeString(configFile,
                "{\"schemaVersion\": 6, \"mpSyncEnabled\": true, \"mpSyncRagdoll\": true}",
                StandardCharsets.UTF_8);

        ConfigData migrated = ConfigData.load(tempDir);
        assertEquals(ConfigData.CURRENT_SCHEMA_VERSION, migrated.schemaVersion);
        assertTrue(migrated.mpSyncEnabled);
        assertFalse(migrated.mpSyncRagdoll);

        // 迁移到 v7 之后若用户手动重新开启，下次读取应保留用户选择
        migrated.mpSyncRagdoll = true;
        migrated.save(tempDir);
        assertTrue(ConfigData.load(tempDir).mpSyncRagdoll);
    }

    private static void invokeNormalize(ConfigData data) throws Exception {
        Method method = ConfigData.class.getDeclaredMethod("normalize");
        method.setAccessible(true);
        method.invoke(data);
    }
}
