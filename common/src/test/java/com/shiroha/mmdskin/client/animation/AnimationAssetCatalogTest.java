package com.shiroha.mmdskin.client.animation;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AnimationAssetCatalogTest {
    @Test
    void scansValidFilesIgnoresUnsupportedAndBlocksTraversal(@TempDir Path tempDir) throws Exception {
        File newDir = tempDir.resolve("DefaultAnimNew").toFile();
        File oldDir = tempDir.resolve("DefaultAnim").toFile();
        File ragdollDir = tempDir.resolve("Ragdoll").toFile();
        File customDir = tempDir.resolve("CustomAnim").toFile();
        newDir.mkdirs();
        oldDir.mkdirs();
        ragdollDir.mkdirs();
        customDir.mkdirs();

        Files.writeString(newDir.toPath().resolve("run.vmd"), "ok");
        Files.writeString(newDir.toPath().resolve("readme.txt"), "skip");
        Files.writeString(oldDir.toPath().resolve("die.vmd"), "ok");
        Files.writeString(ragdollDir.toPath().resolve("death_01.vmd"), "ok");
        Files.writeString(customDir.toPath().resolve("extra.fbx"), "ok");
        Files.writeString(tempDir.resolve("outside.vmd"), "secret");

        AnimationAssetCatalog catalog = new AnimationAssetCatalog(newDir, oldDir, ragdollDir, customDir);

        assertEquals(List.of("run.vmd"), catalog.newFiles());
        assertEquals(List.of("die.vmd"), catalog.oldFiles());
        assertEquals(List.of("death_01.vmd"), catalog.ragdollFiles());
        assertEquals(List.of("extra.fbx"), catalog.customFiles());

        List<String> deathCandidates = catalog.listDeathPoolCandidates();
        assertTrue(deathCandidates.contains("ragdoll:death_01.vmd"));
        assertTrue(deathCandidates.contains("old:die.vmd"));
        assertTrue(deathCandidates.contains("custom:extra.fbx"));

        assertEquals(new File(ragdollDir, "death_01.vmd"), catalog.resolveToken("ragdoll:death_01.vmd"));
        assertNull(catalog.resolveToken("custom:../outside.vmd"));
        assertNull(catalog.resolveToken("custom:readme.txt"));
    }
}
