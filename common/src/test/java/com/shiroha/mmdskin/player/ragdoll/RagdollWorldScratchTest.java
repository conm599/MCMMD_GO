/* 文件职责：验证 RagdollWorldInteraction.WorldScratch 实心块缓存、世代重置与扩容 rehash 正确性。 */
package com.shiroha.mmdskin.player.ragdoll;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class RagdollWorldScratchTest {
    @Test
    void solidBlockCacheSupportsLookupResetAndRehash() {
        RagdollWorldInteraction.WorldScratch scratch = new RagdollWorldInteraction.WorldScratch();
        assertEquals(-1, scratch.getCachedFullBlock(123L));

        scratch.putCachedFullBlock(123L, true);
        scratch.putCachedFullBlock(456L, false);
        assertEquals(1, scratch.getCachedFullBlock(123L));
        assertEquals(0, scratch.getCachedFullBlock(456L));

        // 触发扩容 rehash
        for (long i = 0; i < 3000; i++) {
            scratch.putCachedFullBlock(10_000L + i, (i & 1L) == 0L);
        }
        assertEquals(1, scratch.getCachedFullBlock(123L));
        assertEquals(0, scratch.getCachedFullBlock(456L));
        assertEquals(1, scratch.getCachedFullBlock(10_000L));
        assertEquals(0, scratch.getCachedFullBlock(10_001L));

        // 世代号重置后所有旧条目失效
        scratch.resetVisited();
        assertEquals(-1, scratch.getCachedFullBlock(123L));
        assertEquals(-1, scratch.getCachedFullBlock(10_000L));
    }
}
