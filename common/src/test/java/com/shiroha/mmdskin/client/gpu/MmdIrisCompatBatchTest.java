package com.shiroha.mmdskin.client.gpu;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MmdIrisCompatBatchTest {
    @Test
    void reuseScheduleAdvancesAndNeverFreezes() {
        long sig = 42L;
        // interval = 1: never reuse
        for (long f = 1; f <= 8; f++) {
            assertFalse(MmdIrisCompatBatch.shouldReuseAtFrame(f, sig, sig, 1, true));
        }

        // interval = 2: reuse odd frames, rebuild even frames
        int rebuilds2 = 0;
        for (long f = 1; f <= 8; f++) {
            if (!MmdIrisCompatBatch.shouldReuseAtFrame(f, sig, sig, 2, true)) {
                rebuilds2++;
            }
        }
        assertEquals(4, rebuilds2);

        // interval = 4: rebuild 2 times in 8 frames
        int rebuilds4 = 0;
        for (long f = 1; f <= 8; f++) {
            if (!MmdIrisCompatBatch.shouldReuseAtFrame(f, sig, sig, 4, true)) {
                rebuilds4++;
            }
        }
        assertEquals(2, rebuilds4);

        // mismatched signature or missing cache forces rebuild
        assertFalse(MmdIrisCompatBatch.shouldReuseAtFrame(1, 99L, sig, 4, true));
        assertFalse(MmdIrisCompatBatch.shouldReuseAtFrame(1, sig, sig, 4, false));
        assertTrue(MmdIrisCompatBatch.shouldReuseAtFrame(1, sig, sig, 4, true));
    }
}
