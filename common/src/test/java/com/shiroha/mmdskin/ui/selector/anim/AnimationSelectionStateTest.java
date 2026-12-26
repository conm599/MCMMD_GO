package com.shiroha.mmdskin.ui.selector.anim;

import com.shiroha.mmdskin.config.anim.AnimationPackMode;
import com.shiroha.mmdskin.config.anim.AnimationSelectionConfig;
import com.shiroha.mmdskin.config.anim.AnimationSlotSource;
import com.shiroha.mmdskin.config.anim.SprintVariant;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AnimationSelectionStateTest {
    @Test
    void switchingModeTabsPreservesCustomDraft() {
        AnimationSelectionState state = new AnimationSelectionState(AnimationSelectionConfig.defaults());
        state.setMode(AnimationPackMode.CUSTOM);
        state.setSlotCustomFile("walk", "custom:my_walk.vmd");
        state.setSlotSource("hurt", AnimationSlotSource.DISABLED);

        state.setMode(AnimationPackMode.BUILTIN_OLD);
        state.setMode(AnimationPackMode.BUILTIN_NEW);
        state.setMode(AnimationPackMode.CUSTOM);

        assertEquals("custom:my_walk.vmd", state.ruleFor("walk").customFile());
        assertEquals(AnimationSlotSource.DISABLED, state.ruleFor("hurt").source());
    }

    @Test
    void hurtToggleAndSprintVariantPersistInConfig() {
        AnimationSelectionState state = new AnimationSelectionState(AnimationSelectionConfig.defaults());
        state.setSprintVariant(SprintVariant.JOG);
        state.setHurtEnabledInNewMode(false);

        AnimationSelectionConfig cfg = state.toConfig();
        assertEquals(SprintVariant.JOG, cfg.sprintVariant());
        assertFalse(cfg.hurtEnabledInNewMode());
    }

    @Test
    void deathPoolToggleSelectAllAndClearWork() {
        AnimationSelectionState state = new AnimationSelectionState(AnimationSelectionConfig.defaults());
        assertEquals(8, state.ragdollDeathPool().size());

        state.clearDeathPool();
        assertTrue(state.ragdollDeathPool().isEmpty());

        state.toggleDeathPoolEntry("old:die.vmd");
        assertTrue(state.isInDeathPool("old:die.vmd"));

        state.toggleDeathPoolEntry("old:die.vmd");
        assertFalse(state.isInDeathPool("old:die.vmd"));

        state.selectAllDeathPool(List.of("ragdoll:death_01_supine_spread.vmd", "custom:bad/../evil.vmd", "old:die.vmd"));
        assertEquals(2, state.ragdollDeathPool().size());
        assertTrue(state.isInDeathPool("ragdoll:death_01_supine_spread.vmd"));
        assertTrue(state.isInDeathPool("old:die.vmd"));
    }

    @Test
    void searchFilterAndResetDefaults() {
        AnimationSelectionState state = new AnimationSelectionState(AnimationSelectionConfig.defaults());
        state.setSearchQuery("spr");
        var matched = state.slotsFor(AnimationSelectionState.Category.MOVEMENT);
        assertEquals(1, matched.size());
        assertEquals("sprint", matched.get(0).slotKey());

        state.setMode(AnimationPackMode.BUILTIN_OLD);
        state.resetDefaults();
        assertEquals(AnimationPackMode.BUILTIN_NEW, state.mode());
        assertEquals(SprintVariant.RUN, state.sprintVariant());
        assertEquals(8, state.ragdollDeathPool().size());
    }

    @Test
    void switchingSourceClearsStaleCustomFileAndCustomSelectionKeepsCustomSource() {
        AnimationSelectionState state = new AnimationSelectionState(AnimationSelectionConfig.defaults());
        state.setMode(AnimationPackMode.CUSTOM);

        state.setSlotCustomFile("walk", "new:walk.vmd");
        assertEquals(AnimationSlotSource.CUSTOM, state.ruleFor("walk").source());
        assertEquals("new:walk.vmd", state.ruleFor("walk").customFile());

        state.toggleExpandedSlot("walk");
        state.setSlotSource("walk", AnimationSlotSource.OLD);
        assertEquals(AnimationSlotSource.OLD, state.ruleFor("walk").source());
        assertNull(state.ruleFor("walk").customFile());
        assertNull(state.expandedSlotKey());

        state.setSlotCustomFile("walk", "custom:my_walk.vmd");
        state.setSlotSource("walk", AnimationSlotSource.DISABLED);
        assertEquals(AnimationSlotSource.DISABLED, state.ruleFor("walk").source());
        assertNull(state.ruleFor("walk").customFile());
    }

    @Test
    void switchingBetweenNewOldCustomAndDisabledTracksDirtyAndExpandState() {
        AnimationSelectionState state = new AnimationSelectionState(AnimationSelectionConfig.defaults());
        state.setMode(AnimationPackMode.CUSTOM);

        // 展开/收起切换
        state.toggleExpandedSlot("walk");
        assertEquals("walk", state.expandedSlotKey());
        state.toggleExpandedSlot("walk");
        assertNull(state.expandedSlotKey());

        // 选择自定义文件后切到 NEW 必须清除 customFile 并收起展开项
        state.setSlotCustomFile("walk", "custom:my_walk.vmd");
        state.toggleExpandedSlot("walk");
        state.setSlotSource("walk", AnimationSlotSource.NEW);
        assertEquals(AnimationSlotSource.NEW, state.ruleFor("walk").source());
        assertNull(state.ruleFor("walk").customFile());
        assertNull(state.expandedSlotKey());

        // 搜索过滤支持按关键字缩小，清空后恢复
        state.setSearchQuery("walk");
        assertEquals(1, state.slotsFor(AnimationSelectionState.Category.MOVEMENT).size());
        state.setSearchQuery("");
        assertTrue(state.slotsFor(AnimationSelectionState.Category.MOVEMENT).size() > 1);
    }

    @Test
    void slotsWithoutBuiltinNewNormalizeLegacyNewToOldAndIgnoreNewSelection() {
        var legacyRules = new java.util.LinkedHashMap<>(AnimationSelectionConfig.defaultSlotRules());
        legacyRules.put("idle", com.shiroha.mmdskin.config.anim.AnimationSlotRule.of(AnimationSlotSource.NEW));
        AnimationSelectionConfig cfg = new AnimationSelectionConfig(
                AnimationPackMode.CUSTOM, SprintVariant.RUN, true, List.of(), legacyRules);
        AnimationSelectionState state = new AnimationSelectionState(cfg);

        assertEquals(AnimationSlotSource.OLD, state.ruleFor("idle").source());
        assertFalse(AnimationSelectionState.slotHasBuiltinNew("idle"));
        assertTrue(AnimationSelectionState.slotHasBuiltinNew("walk"));

        state.setSlotSource("idle", AnimationSlotSource.NEW);
        assertEquals(AnimationSlotSource.OLD, state.ruleFor("idle").source());

        state.setSlotSource("sneak", AnimationSlotSource.NEW);
        assertEquals(AnimationSlotSource.OLD, state.ruleFor("sneak").source());

        state.setSlotSource("walk", AnimationSlotSource.NEW);
        assertEquals(AnimationSlotSource.NEW, state.ruleFor("walk").source());
    }

    @Test
    void itemAndDrinkSlotsExposeBuiltinNewInSelectionUi() {
        AnimationSelectionState state = new AnimationSelectionState(AnimationSelectionConfig.defaults());
        var combatKeys = state.slotsFor(AnimationSelectionState.Category.COMBAT).stream()
                .map(AnimationSelectionState.SlotDescriptor::slotKey)
                .toList();
        var otherKeys = state.slotsFor(AnimationSelectionState.Category.OTHER).stream()
                .map(AnimationSelectionState.SlotDescriptor::slotKey)
                .toList();

        assertTrue(combatKeys.contains("itemActive_minecraft.iron_sword_Right_swinging"));
        assertTrue(combatKeys.contains("itemActive_minecraft.bow_Left_using"));
        assertTrue(otherKeys.contains("Drink"));
        assertTrue(AnimationSelectionState.slotHasBuiltinNew("itemActive_minecraft.iron_sword_Right_swinging"));
        assertTrue(AnimationSelectionState.slotHasBuiltinNew("itemActive_minecraft.bow_Left_using"));
        assertTrue(AnimationSelectionState.slotHasBuiltinNew("Drink"));
        assertEquals(AnimationSlotSource.NEW, state.ruleFor("itemActive_minecraft.iron_sword_Right_swinging").source());
        assertEquals(AnimationSlotSource.NEW, state.ruleFor("itemActive_minecraft.bow_Left_using").source());
        assertEquals(AnimationSlotSource.NEW, state.ruleFor("Drink").source());
    }
}
