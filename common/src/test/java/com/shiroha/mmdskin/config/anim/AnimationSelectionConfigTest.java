package com.shiroha.mmdskin.config.anim;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AnimationSelectionConfigTest {
    @Test
    void defaultsMatchProductRequirements() {
        AnimationSelectionConfig cfg = AnimationSelectionConfig.defaults();
        assertEquals(AnimationPackMode.BUILTIN_NEW, cfg.mode());
        assertEquals(SprintVariant.RUN, cfg.sprintVariant());
        assertTrue(cfg.hurtEnabledInNewMode());
        assertEquals(8, cfg.ragdollDeathPool().size());
        assertEquals(AnimationSlotSource.NEW, cfg.ruleFor("sitDown").source());
        assertEquals(AnimationSlotSource.NEW, cfg.ruleFor("standUp").source());
        assertEquals(AnimationSlotSource.NEW, cfg.ruleFor("walk").source());
        assertEquals(AnimationSlotSource.NEW, cfg.ruleFor("sprint").source());
        assertEquals(AnimationSlotSource.NEW, cfg.ruleFor("mine").source());
        assertEquals(AnimationSlotSource.NEW, cfg.ruleFor("place").source());
        assertEquals(AnimationSlotSource.NEW, cfg.ruleFor("swingLeft").source());
        assertEquals(AnimationSlotSource.NEW, cfg.ruleFor("swim").source());
        assertEquals(AnimationSlotSource.NEW, cfg.ruleFor("hurt").source());
        assertEquals(AnimationSlotSource.OLD, cfg.ruleFor("air").source());
        assertEquals(AnimationSlotSource.OLD, cfg.ruleFor("idle").source());
        assertEquals(AnimationSlotSource.OLD, cfg.ruleFor("sneak").source());
        assertEquals(AnimationSlotSource.OLD, cfg.ruleFor("crawl").source());
        assertEquals(AnimationSlotSource.OLD, cfg.ruleFor("lieDown").source());
        assertEquals(AnimationSlotSource.OLD, cfg.ruleFor("sleep").source());
        assertEquals(AnimationSlotSource.OLD, cfg.ruleFor("onClimbable").source());
        assertEquals(AnimationSlotSource.OLD, cfg.ruleFor("swingRight").source());
    }

    @Test
    void roundTripsThroughJsonFile(@TempDir Path tempDir) {
        Path file = tempDir.resolve("animation_selection.json");
        Map<String, AnimationSlotRule> rules = new java.util.LinkedHashMap<>(AnimationSelectionConfig.defaultSlotRules());
        rules.put("hurt", AnimationSlotRule.of(AnimationSlotSource.DISABLED));
        rules.put("walk", AnimationSlotRule.custom("custom:my_walk.vmd"));
        rules.put("sitDown", new AnimationSlotRule(AnimationSlotSource.NEW, "new:sit_down.vmd", List.of(), false));

        AnimationSelectionConfig original = new AnimationSelectionConfig(
                AnimationPackMode.CUSTOM,
                SprintVariant.JOG,
                false,
                List.of("ragdoll:death_01_supine_spread.vmd", "old:die.vmd"),
                rules);

        AnimationSelectionConfig.saveTo(file, original);
        AnimationSelectionConfig loaded = AnimationSelectionConfig.loadFrom(file);

        assertEquals(AnimationPackMode.CUSTOM, loaded.mode());
        assertEquals(SprintVariant.JOG, loaded.sprintVariant());
        assertFalse(loaded.hurtEnabledInNewMode());
        assertEquals(List.of("ragdoll:death_01_supine_spread.vmd", "old:die.vmd"), loaded.ragdollDeathPool());
        assertEquals(AnimationSlotSource.DISABLED, loaded.ruleFor("hurt").source());
        assertEquals("custom:my_walk.vmd", loaded.ruleFor("walk").customFile());
        assertEquals(AnimationSlotSource.NEW, loaded.ruleFor("sitDown").source());
    }

    @Test
    void corruptOrEmptyJsonFallsBackToDefaults(@TempDir Path tempDir) throws Exception {
        Path file = tempDir.resolve("broken.json");
        Files.writeString(file, "{not valid json");
        AnimationSelectionConfig loaded = AnimationSelectionConfig.loadFrom(file);
        assertEquals(AnimationPackMode.BUILTIN_NEW, loaded.mode());
        assertEquals(SprintVariant.RUN, loaded.sprintVariant());
    }

    @Test
    void rejectsPathTraversalAndBadExtensions() {
        assertFalse(AnimationSlotRule.isSafeRelativeFileName("../evil.vmd"));
        assertFalse(AnimationSlotRule.isSafeRelativeFileName("sub/dir.vmd"));
        assertFalse(AnimationSlotRule.isSafeRelativeFileName("a\\b.vmd"));
        assertFalse(AnimationSlotRule.isSafeRelativeFileName("C:evil.vmd"));
        assertFalse(AnimationSlotRule.isSafeRelativeFileName("script.exe"));
        assertTrue(AnimationSlotRule.isSafeRelativeFileName("my_anim.vmd"));
        assertTrue(AnimationSlotRule.isSafeRelativeFileName("dance.FBX"));

        assertFalse(AnimationSlotRule.isSafeEntryToken("unknown:foo.vmd"));
        assertFalse(AnimationSlotRule.isSafeEntryToken("custom:../secret.vmd"));
        assertTrue(AnimationSlotRule.isSafeEntryToken("ragdoll:death_01_supine_spread.vmd"));

        AnimationSlotRule sanitized = AnimationSlotRule.custom("custom:../../etc/passwd.vmd");
        assertNull(sanitized.customFile());
    }
}
