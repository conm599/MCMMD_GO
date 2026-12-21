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
}
