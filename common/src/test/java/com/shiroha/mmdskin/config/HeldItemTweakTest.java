/* 文件职责：验证手持物逐模型微调分类、键名归一化、边界钳制与 JSON 往返兼容。 */
package com.shiroha.mmdskin.config;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class HeldItemTweakTest {
    @TempDir
    Path tempDir;

    @Test
    void classifiesSwordBowShieldAndIgnoresOther() {
        assertEquals(HeldItemTweak.Category.BOW, HeldItemTweak.classify(true, false, false));
        assertEquals(HeldItemTweak.Category.SHIELD, HeldItemTweak.classify(false, true, false));
        assertEquals(HeldItemTweak.Category.SWORD, HeldItemTweak.classify(false, false, true));
        assertNull(HeldItemTweak.classify(false, false, false));
    }

    @Test
    void buildsAndValidatesHandCategoryKeys() {
        assertEquals("right_sword", HeldItemTweak.key(HeldItemTweak.Hand.RIGHT, HeldItemTweak.Category.SWORD));
        assertEquals("left_shield", HeldItemTweak.key(HeldItemTweak.Hand.LEFT, HeldItemTweak.Category.SHIELD));
        assertTrue(HeldItemTweak.isValidKey("right_bow"));
        assertTrue(HeldItemTweak.isValidKey("LEFT_SWORD"));
        assertFalse(HeldItemTweak.isValidKey("right_pickaxe"));
        assertFalse(HeldItemTweak.isValidKey(""));
        assertFalse(HeldItemTweak.isValidKey(null));
    }

    @Test
    void clampsOutOfRangeAndNonFiniteTransformValues() {
        HeldItemTweak.Transform t = new HeldItemTweak.Transform();
        t.offsetX = 99.0f;
        t.offsetY = Float.NaN;
        t.offsetZ = -99.0f;
        t.rotX = 500.0f;
        t.rotY = Float.POSITIVE_INFINITY;
        t.rotZ = -400.0f;
        t.scale = 0.01f;

        HeldItemTweak.Transform normalized = t.normalizedCopy();

        assertEquals(HeldItemTweak.MAX_OFFSET, normalized.offsetX);
        assertEquals(HeldItemTweak.DEFAULT_OFFSET, normalized.offsetY);
        assertEquals(HeldItemTweak.MIN_OFFSET, normalized.offsetZ);
        assertEquals(HeldItemTweak.MAX_ROT, normalized.rotX);
        assertEquals(HeldItemTweak.DEFAULT_ROT, normalized.rotY);
        assertEquals(HeldItemTweak.MIN_ROT, normalized.rotZ);
        assertEquals(HeldItemTweak.MIN_SCALE, normalized.scale);
    }

    @Test
    void omitsIdentityTweaksAndRoundTripsViaJson() {
        ModelConfigData config = new ModelConfigData();
        HeldItemTweak.Transform swordTweak = new HeldItemTweak.Transform();
        swordTweak.offsetX = 0.35f;
        swordTweak.offsetY = -0.2f;
        swordTweak.rotZ = 18.0f;
        swordTweak.scale = 1.15f;
        config.setHeldItemTweak(HeldItemTweak.Hand.RIGHT, HeldItemTweak.Category.SWORD, swordTweak);
        config.setHeldItemTweak(HeldItemTweak.Hand.LEFT, HeldItemTweak.Category.SHIELD, new HeldItemTweak.Transform());

        assertEquals(1, config.heldItemTweaks.size());

        Path file = tempDir.resolve("model-tweak.json");
        config.save(file.toFile());
        ModelConfigData loaded = ModelConfigData.load(file.toFile());

        HeldItemTweak.Transform restored = loaded.getHeldItemTweak(HeldItemTweak.Hand.RIGHT, HeldItemTweak.Category.SWORD);
        assertEquals(0.35f, restored.offsetX, 1e-4f);
        assertEquals(-0.2f, restored.offsetY, 1e-4f);
        assertEquals(18.0f, restored.rotZ, 1e-4f);
        assertEquals(1.15f, restored.scale, 1e-4f);
        assertTrue(loaded.getHeldItemTweak(HeldItemTweak.Hand.LEFT, HeldItemTweak.Category.SHIELD).isIdentity());
    }

    @Test
    void returnsDefensiveCopyAndImmutableSnapshot() {
        ModelConfigData config = new ModelConfigData();
        HeldItemTweak.Transform missing = config.getHeldItemTweak(HeldItemTweak.Hand.RIGHT, HeldItemTweak.Category.SWORD);
        missing.offsetX = 3.0f;
        missing.scale = 1.9f;

        HeldItemTweak.Transform fresh = config.getHeldItemTweak(HeldItemTweak.Hand.RIGHT, HeldItemTweak.Category.SWORD);
        assertTrue(fresh.isIdentity());

        HeldItemTweak.Transform editable = new HeldItemTweak.Transform();
        editable.offsetY = 0.5f;
        editable.rotX = 25.0f;
        HeldItemTweak.Snapshot snap = editable.snapshot();
        editable.offsetY = -1.0f;
        editable.rotX = 0.0f;
        assertEquals(0.5f, snap.offsetY(), 1e-4f);
        assertEquals(25.0f, snap.rotX(), 1e-4f);
        assertTrue(snap.hasRotation());
        assertFalse(snap.identity());
    }
}
