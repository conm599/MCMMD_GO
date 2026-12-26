/* 文件职责：验证 MobReplacementResolver 的精确匹配、大小写/命名空间敏感性、空值/默认值过滤与缺失模型回退逻辑。 */
package com.shiroha.mmdskin.client.entity;

import com.shiroha.mmdskin.config.AbstractMmdSkinConfig;
import com.shiroha.mmdskin.config.ConfigData;
import com.shiroha.mmdskin.config.ConfigManager;
import com.shiroha.mmdskin.config.UIConstants;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class MobReplacementResolverTest {

    @Test
    void matchesExactNamespacedEntityIdWhenModelExists() {
        Map<String, String> map = Map.of("minecraft:zombie", "miku_v2");
        Set<String> models = Set.of("miku_v2");

        String resolved = MobReplacementResolver.resolveModelName(
                "minecraft:zombie", false, map::get, models::contains);

        assertEquals("miku_v2", resolved);
    }

    @Test
    void isStrictAboutCaseAndNamespace() {
        Map<String, String> map = Map.of("minecraft:zombie", "miku_v2");
        Set<String> models = Set.of("miku_v2");

        assertNull(MobReplacementResolver.resolveModelName(
                "Minecraft:Zombie", false, map::get, models::contains));
        assertNull(MobReplacementResolver.resolveModelName(
                "zombie", false, map::get, models::contains));
        assertNull(MobReplacementResolver.resolveModelName(
                "other_mod:zombie", false, map::get, models::contains));
    }

    @Test
    void rejectsNullBlankDefaultAndPlayerTargets() {
        Map<String, String> map = Map.of(
                "minecraft:zombie", "",
                "minecraft:skeleton", "   ",
                "minecraft:creeper", UIConstants.DEFAULT_MODEL_NAME,
                "minecraft:player", "player_model",
                "minecraft:cow", "cow_model"
        );
        Set<String> models = Set.of("player_model", "cow_model", UIConstants.DEFAULT_MODEL_NAME);

        assertNull(MobReplacementResolver.resolveModelName(null, false, map::get, models::contains));
        assertNull(MobReplacementResolver.resolveModelName("   ", false, map::get, models::contains));
        assertNull(MobReplacementResolver.resolveModelName("minecraft:zombie", false, map::get, models::contains));
        assertNull(MobReplacementResolver.resolveModelName("minecraft:skeleton", false, map::get, models::contains));
        assertNull(MobReplacementResolver.resolveModelName("minecraft:creeper", false, map::get, models::contains));
        assertNull(MobReplacementResolver.resolveModelName("minecraft:player", true, map::get, models::contains));
        assertNull(MobReplacementResolver.resolveModelName("minecraft:pig", false, map::get, models::contains));
        assertNull(MobReplacementResolver.resolveModelName("minecraft:cow", true, map::get, models::contains));
    }

    @Test
    void fallsBackToNullWhenConfiguredModelDoesNotExistOrEntityIsNull() {
        Map<String, String> map = Map.of("minecraft:zombie", "missing_model");
        Set<String> models = Set.of("existing_model");

        assertNull(MobReplacementResolver.resolveModelName(
                "minecraft:zombie", false, map::get, models::contains));
        assertNull(MobReplacementResolver.getReplacementModelName(null));
    }

    @Test
    void configManagerLookupUsesExactKeyMatch() {
        ConfigData data = new ConfigData();
        data.mobModelReplacements.put("minecraft:enderman", "ender_girl");
        try {
            ConfigManager.init(new AbstractMmdSkinConfig(data) {});

            assertEquals("ender_girl", MobReplacementResolver.resolveModelName(
                    "minecraft:enderman",
                    false,
                    ConfigManager::getMobModelReplacement,
                    "ender_girl"::equals));
            assertNull(MobReplacementResolver.resolveModelName(
                    "minecraft:Enderman",
                    false,
                    ConfigManager::getMobModelReplacement,
                    "ender_girl"::equals));
            assertNull(MobReplacementResolver.resolveModelName(
                    "enderman",
                    false,
                    ConfigManager::getMobModelReplacement,
                    "ender_girl"::equals));
        } finally {
            ConfigManager.init(null);
        }
    }
}
