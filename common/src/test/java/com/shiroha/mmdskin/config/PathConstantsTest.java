/* 文件职责：验证 PathConstants 的安全文件名与路径穿越拦截逻辑。 */
package com.shiroha.mmdskin.config;

import java.io.File;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PathConstantsTest {
    @Test
    void shouldAcceptSafeEntryAndModelNames() {
        assertTrue(PathConstants.isSafeEntryName("Nahida"));
        assertTrue(PathConstants.isSafeEntryName("草神 纳西妲"));
        assertTrue(PathConstants.isSafeEntryName("smile_01.vpd"));
        assertTrue(PathConstants.isSafeModelPath("Nahida"));
        assertTrue(PathConstants.isSafeModelPath("mmd/remote"));
    }

    @Test
    void shouldRejectTraversalAndControlCharacters(@TempDir Path tempDir) {
        File base = tempDir.toFile();
        String[] badEntries = {"", " ", ".", "..", "../secret", "a/b", "a\\b", "C:evil", "bad\0name", "bad\nname"};
        for (String bad : badEntries) {
            assertFalse(PathConstants.isSafeEntryName(bad), "Expected rejected entry: " + bad);
            assertNull(PathConstants.resolveChildSafe(base, bad), "Expected null resolved path for: " + bad);
        }

        assertFalse(PathConstants.isSafeModelPath("../evil"));
        assertFalse(PathConstants.isSafeModelPath("a/../b"));
        assertFalse(PathConstants.isSafeModelPath("/abs"));
        assertFalse(PathConstants.isSafeModelPath("a\\b"));
        assertFalse(PathConstants.isSafeModelPath("C:/evil"));
        assertFalse(PathConstants.isSafeModelPath("bad\0model"));
    }

    @Test
    void shouldResolveValidChildInsideBaseDir(@TempDir Path tempDir) {
        File base = tempDir.toFile();
        File resolved = PathConstants.resolveChildSafe(base, "smile.vpd");
        assertNotNull(resolved);
        assertEquals(tempDir.resolve("smile.vpd").toAbsolutePath().normalize(), resolved.toPath());
    }
}
