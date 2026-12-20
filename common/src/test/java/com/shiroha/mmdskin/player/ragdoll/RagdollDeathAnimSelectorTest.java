package com.shiroha.mmdskin.player.ragdoll;

import com.shiroha.mmdskin.client.animation.AnimationAssetCatalog;
import com.shiroha.mmdskin.config.anim.AnimationPackMode;
import com.shiroha.mmdskin.config.anim.AnimationSelectionConfig;
import com.shiroha.mmdskin.config.anim.SprintVariant;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Random;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RagdollDeathAnimSelectorTest {
    @TempDir
    Path tempDir;

    private AnimationAssetCatalog catalog;

    @BeforeEach
    void setUp() throws Exception {
        File newDir = tempDir.resolve("DefaultAnimNew").toFile();
        File oldDir = tempDir.resolve("DefaultAnim").toFile();
        File ragdollDir = tempDir.resolve("Ragdoll").toFile();
        File customDir = tempDir.resolve("CustomAnim").toFile();
        newDir.mkdirs();
        oldDir.mkdirs();
        ragdollDir.mkdirs();
        customDir.mkdirs();

        for (String name : AnimationSelectionConfig.DEFAULT_RAGDOLL_DEATH_FILES) {
            Files.writeString(ragdollDir.toPath().resolve(name), "vmd");
        }
        Files.writeString(oldDir.toPath().resolve("die.vmd"), "old");
        Files.writeString(customDir.toPath().resolve("custom_fall.vmd"), "custom");

        catalog = new AnimationAssetCatalog(newDir, oldDir, ragdollDir, customDir);
    }

    @Test
    void emptyPoolReturnsEmptyOptional() {
        AnimationSelectionConfig cfg = new AnimationSelectionConfig(
                AnimationPackMode.CUSTOM, SprintVariant.RUN, true, List.of(), Map.of());
        assertTrue(new RagdollDeathAnimSelector(new Random(1)).select(cfg, catalog).isEmpty());
    }

    @Test
    void builtinOldSelectsLegacyDieWithLeadInSkip() {
        AnimationSelectionConfig cfg = new AnimationSelectionConfig(
                AnimationPackMode.BUILTIN_OLD, SprintVariant.RUN, false, List.of(), Map.of());
        Optional<RagdollDeathAnimSelector.DeathAnimChoice> choice =
                new RagdollDeathAnimSelector(new Random(1)).select(cfg, catalog);

        assertTrue(choice.isPresent());
        assertEquals("old:die.vmd", choice.get().token());
        assertEquals(RagdollDeathAnimSelector.LEGACY_DIE_SKIP_FRAMES, choice.get().skipFrames());
        assertFalse(choice.get().directionalPreAnim());
    }

    @Test
    void mixedPoolSelectsNewOldAndCustomEntriesAndSkipsMissing() {
        List<String> pool = List.of(
                "ragdoll:death_01_supine_spread.vmd",
                "ragdoll:missing_file.vmd",
                "old:die.vmd",
                "custom:custom_fall.vmd"
        );
        AnimationSelectionConfig cfg = new AnimationSelectionConfig(
                AnimationPackMode.CUSTOM, SprintVariant.RUN, true, pool, Map.of());
        RagdollDeathAnimSelector selector = new RagdollDeathAnimSelector(new Random(42));

        Set<String> seen = new HashSet<>();
        for (int i = 0; i < 60; i++) {
            var picked = selector.select(cfg, catalog);
            assertTrue(picked.isPresent());
            seen.add(picked.get().token());
            if ("old:die.vmd".equals(picked.get().token())) {
                assertEquals(RagdollDeathAnimSelector.LEGACY_DIE_SKIP_FRAMES, picked.get().skipFrames());
            } else {
                assertEquals(0.0F, picked.get().skipFrames());
                assertEquals(RagdollDeathAnimSelector.NEW_DEATH_HANDOFF_FRAME, picked.get().handoffFrame());
                assertTrue(picked.get().directionalPreAnim());
            }
        }
        assertEquals(Set.of(
                "ragdoll:death_01_supine_spread.vmd",
                "old:die.vmd",
                "custom:custom_fall.vmd"
        ), seen);
    }
}
