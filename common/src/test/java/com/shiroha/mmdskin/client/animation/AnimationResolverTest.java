package com.shiroha.mmdskin.client.animation;

import com.shiroha.mmdskin.config.anim.AnimationPackMode;
import com.shiroha.mmdskin.config.anim.AnimationSelectionConfig;
import com.shiroha.mmdskin.config.anim.AnimationSlotRule;
import com.shiroha.mmdskin.config.anim.AnimationSlotSource;
import com.shiroha.mmdskin.config.anim.SprintVariant;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AnimationResolverTest {
    @TempDir
    Path tempDir;

    private File newDir;
    private File oldDir;
    private File ragdollDir;
    private File customDir;
    private AnimationAssetCatalog catalog;

    @BeforeEach
    void setUp() throws Exception {
        newDir = tempDir.resolve("DefaultAnimNew").toFile();
        oldDir = tempDir.resolve("DefaultAnim").toFile();
        ragdollDir = tempDir.resolve("Ragdoll").toFile();
        customDir = tempDir.resolve("CustomAnim").toFile();
        newDir.mkdirs();
        oldDir.mkdirs();
        ragdollDir.mkdirs();
        customDir.mkdirs();

        touch(newDir, "walk.vmd");
        touch(newDir, "run.vmd");
        touch(newDir, "jog.vmd");
        touch(newDir, "jump.vmd");
        touch(newDir, "mine.vmd");
        touch(newDir, "place.vmd");
        touch(newDir, "hurt.vmd");
        touch(newDir, "sit_down.vmd");
        touch(newDir, "stand_up.vmd");

        touch(oldDir, "walk.vmd");
        touch(oldDir, "sprint.vmd");
        touch(oldDir, "idle.vmd");
        touch(oldDir, "die.vmd");
        touch(oldDir, "swingRight.vmd");

        touch(ragdollDir, "death_01_supine_spread.vmd");
        touch(customDir, "my_custom_walk.vmd");

        catalog = new AnimationAssetCatalog(newDir, oldDir, ragdollDir, customDir);
    }

    @Test
    void builtinNewPrefersNewAndFallsBackToOldAndKeepsSitStandDisabled() {
        AnimationResolver resolver = new AnimationResolver(new Random(42));
        AnimationSelectionConfig cfg = AnimationSelectionConfig.defaults();

        assertEquals(new File(newDir, "walk.vmd"), resolver.resolveGlobal("walk", cfg, catalog));
        assertEquals(new File(newDir, "run.vmd"), resolver.resolveGlobal("sprint", cfg, catalog));
        assertNull(resolver.resolveGlobal("air", cfg, catalog));
        assertTrue(AnimationResolver.isSlotExplicitlyDisabled("air", cfg));
        assertEquals(new File(newDir, "mine.vmd"), resolver.resolveGlobal("mine", cfg, catalog));
        assertEquals(new File(newDir, "hurt.vmd"), resolver.resolveGlobal("hurt", cfg, catalog));
        assertEquals(new File(oldDir, "idle.vmd"), resolver.resolveGlobal("idle", cfg, catalog));
        assertEquals(new File(newDir, "sit_down.vmd"), resolver.resolveGlobal("sitDown", cfg, catalog));
        assertEquals(new File(newDir, "stand_up.vmd"), resolver.resolveGlobal("standUp", cfg, catalog));
        assertEquals(AnimationSlotSource.NEW, cfg.ruleFor("mine").source());
        assertEquals(AnimationSlotSource.NEW, cfg.ruleFor("place").source());
        assertEquals(AnimationSlotSource.NEW, cfg.ruleFor("swingLeft").source());
        assertEquals(AnimationSlotSource.NEW, cfg.ruleFor("swim").source());
        assertEquals(AnimationSlotSource.NEW, cfg.ruleFor("sitDown").source());
        assertEquals(AnimationSlotSource.NEW, cfg.ruleFor("standUp").source());
        assertEquals(AnimationSlotSource.OLD, cfg.ruleFor("air").source());
    }

    @Test
    void builtinNewSupportsJogAndRandomSprintVariants() {
        AnimationResolver resolver = new AnimationResolver(new Random(1));
        AnimationSelectionConfig jogCfg = new AnimationSelectionConfig(
                AnimationPackMode.BUILTIN_NEW, SprintVariant.JOG, true, List.of(), Map.of());
        assertEquals(new File(newDir, "jog.vmd"), resolver.resolveGlobal("sprint", jogCfg, catalog));

        AnimationSelectionConfig rndCfg = new AnimationSelectionConfig(
                AnimationPackMode.BUILTIN_NEW, SprintVariant.RANDOM, true, List.of(), Map.of());
        boolean sawRun = false;
        boolean sawJog = false;
        for (int i = 0; i < 40; i++) {
            File picked = resolver.resolveGlobal("sprint", rndCfg, catalog);
            assertNotNull(picked);
            if ("run.vmd".equals(picked.getName())) sawRun = true;
            if ("jog.vmd".equals(picked.getName())) sawJog = true;
        }
        assertTrue(sawRun && sawJog, "Random sprint variant should pick both run.vmd and jog.vmd");
    }

    @Test
    void builtinOldDisablesHurtAndUsesOldFiles() {
        AnimationResolver resolver = new AnimationResolver();
        AnimationSelectionConfig oldCfg = new AnimationSelectionConfig(
                AnimationPackMode.BUILTIN_OLD, SprintVariant.RUN, true, List.of(), Map.of());

        assertEquals(new File(oldDir, "walk.vmd"), resolver.resolveGlobal("walk", oldCfg, catalog));
        assertEquals(new File(oldDir, "sprint.vmd"), resolver.resolveGlobal("sprint", oldCfg, catalog));
        assertNull(resolver.resolveGlobal("hurt", oldCfg, catalog));
        assertNull(resolver.resolveGlobal("air", oldCfg, catalog));
        assertTrue(AnimationResolver.isSlotExplicitlyDisabled("hurt", oldCfg));
    }

    @Test
    void customModeAllowsMixingNewOldCustomAndManualSitMount() {
        Map<String, AnimationSlotRule> rules = new LinkedHashMap<>();
        rules.put("walk", AnimationSlotRule.custom("custom:my_custom_walk.vmd"));
        rules.put("sprint", AnimationSlotRule.of(AnimationSlotSource.OLD));
        rules.put("hurt", AnimationSlotRule.of(AnimationSlotSource.DISABLED));
        rules.put("sitDown", new AnimationSlotRule(AnimationSlotSource.NEW, "new:sit_down.vmd", List.of(), false));

        AnimationSelectionConfig cfg = new AnimationSelectionConfig(
                AnimationPackMode.CUSTOM, SprintVariant.RUN, true, List.of(), rules);
        AnimationResolver resolver = new AnimationResolver();

        assertEquals(new File(customDir, "my_custom_walk.vmd"), resolver.resolveGlobal("walk", cfg, catalog));
        assertEquals(new File(oldDir, "sprint.vmd"), resolver.resolveGlobal("sprint", cfg, catalog));
        assertNull(resolver.resolveGlobal("hurt", cfg, catalog));
        assertEquals(new File(newDir, "sit_down.vmd"), resolver.resolveGlobal("sitDown", cfg, catalog));
    }

    @Test
    void customModeIgnoresMismatchedSourcePrefixAndHandlesMissingCustomFile() {
        Map<String, AnimationSlotRule> rules = new LinkedHashMap<>();
        // source 是 NEW 但残留 customFile 为 old:walk.vmd，必须忽略旧前缀并正确解析到 new/walk.vmd
        rules.put("walk", new AnimationSlotRule(AnimationSlotSource.NEW, "old:walk.vmd", List.of(), false));
        // source 是 OLD 但残留 customFile 为 new:walk.vmd，必须忽略新前缀并正确解析到 old/sprint.vmd
        rules.put("sprint", new AnimationSlotRule(AnimationSlotSource.OLD, "new:run.vmd", List.of(), false));
        // 自定义文件不存在时安全返回 null 而不抛异常
        rules.put("mine", AnimationSlotRule.custom("custom:does_not_exist.vmd"));

        AnimationSelectionConfig cfg = new AnimationSelectionConfig(
                AnimationPackMode.CUSTOM, SprintVariant.RUN, true, List.of(), rules);
        AnimationResolver resolver = new AnimationResolver();

        assertEquals(new File(newDir, "walk.vmd"), resolver.resolveGlobal("walk", cfg, catalog));
        assertEquals(new File(oldDir, "sprint.vmd"), resolver.resolveGlobal("sprint", cfg, catalog));
        assertNull(resolver.resolveGlobal("mine", cfg, catalog));
    }

    @Test
    void builtinNewRespectsHurtToggleDisableFlag() {
        AnimationSelectionConfig hurtOffCfg = new AnimationSelectionConfig(
                AnimationPackMode.BUILTIN_NEW, SprintVariant.RUN, false, List.of(), Map.of());
        AnimationResolver resolver = new AnimationResolver();

        assertNull(resolver.resolveGlobal("hurt", hurtOffCfg, catalog));
        assertTrue(AnimationResolver.isSlotExplicitlyDisabled("hurt", hurtOffCfg));
    }

    @Test
    void airDefaultsToOldAndSupportsSwitchingToNewInCustomMode() {
        AnimationResolver resolver = new AnimationResolver();
        AnimationSelectionConfig defaults = AnimationSelectionConfig.defaults();
        assertEquals(AnimationSlotSource.OLD, defaults.ruleFor("air").source());
        assertNull(resolver.resolveGlobal("air", defaults, catalog));

        Map<String, AnimationSlotRule> rules = new LinkedHashMap<>(AnimationSelectionConfig.defaultSlotRules());
        rules.put("air", AnimationSlotRule.of(AnimationSlotSource.NEW));
        AnimationSelectionConfig customNew = new AnimationSelectionConfig(
                AnimationPackMode.CUSTOM, SprintVariant.RUN, true, List.of(), rules);
        assertEquals(new File(newDir, "jump.vmd"), resolver.resolveGlobal("air", customNew, catalog));

        rules.put("air", AnimationSlotRule.of(AnimationSlotSource.OLD));
        AnimationSelectionConfig customOld = new AnimationSelectionConfig(
                AnimationPackMode.CUSTOM, SprintVariant.RUN, true, List.of(), rules);
        assertNull(resolver.resolveGlobal("air", customOld, catalog));
    }

    private static void touch(File dir, String name) throws Exception {
        Files.writeString(dir.toPath().resolve(name), "vmd");
    }
}
