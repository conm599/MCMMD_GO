/* 文件职责：验证 MobReplacementTargets 的零硬编码生物发现判定、分类归并及标签搜索匹配逻辑。 */
package com.shiroha.mmdskin.client.entity;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MobReplacementTargetsTest {
    @Test
    void supportsLivingMiscMobsAndExcludesPlayerAndNonLivingMisc() {
        assertFalse(MobReplacementTargets.isSupportedEntity(true, true, false));
        assertFalse(MobReplacementTargets.isSupportedEntity(true, true, true));

        // 村民、铁傀儡、雪傀儡、铜傀儡、盔甲架、人偶等在原版属 MISC 但拥有属性表
        assertTrue(MobReplacementTargets.isSupportedEntity(false, true, false));
        // 常规敌对/友好/水生生物
        assertTrue(MobReplacementTargets.isSupportedEntity(false, true, true));
        // 非 MISC 分类兜底
        assertTrue(MobReplacementTargets.isSupportedEntity(false, false, true));
        // 船、箭、矿车、展示实体等（MISC 且无属性表）
        assertFalse(MobReplacementTargets.isSupportedEntity(false, false, false));
    }

    @Test
    void normalizesVanillaMobCategoriesIntoStableGroups() {
        assertEquals(MobReplacementTargets.CATEGORY_MONSTER, MobReplacementTargets.normalizeCategoryKey("MONSTER"));
        assertEquals(MobReplacementTargets.CATEGORY_CREATURE, MobReplacementTargets.normalizeCategoryKey("CREATURE"));
        assertEquals(MobReplacementTargets.CATEGORY_AMBIENT, MobReplacementTargets.normalizeCategoryKey("AMBIENT"));
        assertEquals(MobReplacementTargets.CATEGORY_AQUATIC, MobReplacementTargets.normalizeCategoryKey("WATER_CREATURE"));
        assertEquals(MobReplacementTargets.CATEGORY_AQUATIC, MobReplacementTargets.normalizeCategoryKey("WATER_AMBIENT"));
        assertEquals(MobReplacementTargets.CATEGORY_AQUATIC, MobReplacementTargets.normalizeCategoryKey("UNDERGROUND_WATER_CREATURE"));
        assertEquals(MobReplacementTargets.CATEGORY_AQUATIC, MobReplacementTargets.normalizeCategoryKey("AXOLOTLS"));
        assertEquals(MobReplacementTargets.CATEGORY_MISC, MobReplacementTargets.normalizeCategoryKey("MISC"));
        assertEquals(MobReplacementTargets.CATEGORY_MISC, MobReplacementTargets.normalizeCategoryKey(null));
        assertEquals(MobReplacementTargets.CATEGORY_MISC, MobReplacementTargets.normalizeCategoryKey("CUSTOM_UNKNOWN"));
    }

    @Test
    void matchesSearchByDisplayNameIdModelAndBoundTags() {
        List<String> tags = List.of("minecraft:undead", "minecraft:zombies", "minecraft:burn_in_daylight");
        assertTrue(MobReplacementTargets.matchesSearch("", "minecraft:zombie", "僵尸", "", tags));
        assertTrue(MobReplacementTargets.matchesSearch("僵尸", "minecraft:zombie", "僵尸", "", tags));
        assertTrue(MobReplacementTargets.matchesSearch("ZOMBIE", "minecraft:zombie", "僵尸", "", tags));
        assertTrue(MobReplacementTargets.matchesSearch("nahida", "minecraft:zombie", "僵尸", "Nahida_v2", tags));
        assertTrue(MobReplacementTargets.matchesSearch("#undead", "minecraft:zombie", "僵尸", "", tags));
        assertTrue(MobReplacementTargets.matchesSearch("burn_in_daylight", "minecraft:zombie", "僵尸", "", tags));
        assertFalse(MobReplacementTargets.matchesSearch("#aquatic", "minecraft:zombie", "僵尸", "", tags));
        assertFalse(MobReplacementTargets.matchesSearch("#zombie", "minecraft:zombie", "僵尸", "", List.of()));

        assertEquals("minecraft:undead", MobReplacementTargets.findMatchedTag("#undead", tags));
        assertEquals("minecraft:zombies", MobReplacementTargets.findMatchedTag("zomb", tags));
        assertNull(MobReplacementTargets.findMatchedTag("creeper", tags));
    }
}
