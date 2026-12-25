/* 文件职责：验证 MmdIrisCompatBatch 抽样复用调度与原生并行展开返回值语义（含空剔除 -2 与不支持 -1 回退）。 */
package com.shiroha.mmdskin.client.gpu;

import com.shiroha.mmdskin.bridge.render.NativeDrawCommand;
import com.shiroha.mmdskin.bridge.render.NativeRenderDataPort;
import org.junit.jupiter.api.Test;

import java.nio.ByteBuffer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MmdIrisCompatBatchTest {
    @Test
    void reuseScheduleAdvancesAndNeverFreezes() {
        long sig = 42L;
        for (long f = 1; f <= 8; f++) {
            assertFalse(MmdIrisCompatBatch.shouldReuseAtFrame(f, sig, sig, 1, true));
        }

        int rebuilds2 = 0;
        for (long f = 1; f <= 8; f++) {
            if (!MmdIrisCompatBatch.shouldReuseAtFrame(f, sig, sig, 2, true)) {
                rebuilds2++;
            }
        }
        assertEquals(4, rebuilds2);

        int rebuilds4 = 0;
        for (long f = 1; f <= 8; f++) {
            if (!MmdIrisCompatBatch.shouldReuseAtFrame(f, sig, sig, 4, true)) {
                rebuilds4++;
            }
        }
        assertEquals(2, rebuilds4);

        assertFalse(MmdIrisCompatBatch.shouldReuseAtFrame(1, 99L, sig, 4, true));
        assertFalse(MmdIrisCompatBatch.shouldReuseAtFrame(1, sig, sig, 4, false));
        assertTrue(MmdIrisCompatBatch.shouldReuseAtFrame(1, sig, sig, 4, true));
    }

    @Test
    void appendCommandNativeDistinguishesUnsupportedFromAllCulled() {
        NativeDrawCommand cmd = new NativeDrawCommand(
                0, 0, 9, 1.0F, 0, NativeDrawCommand.FLAG_VISIBLE, 0, 0, 0, 0xFFFFFFFF);
        NativeRenderDataPort unsupported = new StubPort(-1);
        NativeRenderDataPort allCulled = new StubPort(0);
        NativeRenderDataPort nativeOk = new StubPort(2);

        try (MmdIrisCompatBatch batch = new MmdIrisCompatBatch()) {
            batch.beginFrame(1e-6F);
            assertEquals(-1, batch.appendCommandNative(unsupported, 10L, cmd, 0xF000F0));
            assertEquals(MmdIrisCompatBatch.NATIVE_RESULT_EMPTY,
                    batch.appendCommandNative(allCulled, 10L, cmd, 0xF000F0));
            assertFalse(batch.hasQueuedQuads());

            int start = batch.appendCommandNative(nativeOk, 10L, cmd, 0xF000F0);
            assertEquals(0, start);
            assertEquals(2, batch.writtenQuadCountFrom(start));
            assertTrue(batch.hasQueuedQuads());
        }
    }

    private record StubPort(int result) implements NativeRenderDataPort {
        @Override public MeshDescription describeMesh(long h) { throw new UnsupportedOperationException(); }
        @Override public int copyIndices(long h, ByteBuffer t) { throw new UnsupportedOperationException(); }
        @Override public int copyFrameVertices(long h, ByteBuffer t) { throw new UnsupportedOperationException(); }
        @Override public int copyDrawCommands(long h, ByteBuffer t) { throw new UnsupportedOperationException(); }
        @Override public TextureDescription decodeTexture(String p) { throw new UnsupportedOperationException(); }
        @Override public int copyTexturePixels(long h, ByteBuffer t) { throw new UnsupportedOperationException(); }
        @Override public void releaseTexture(long h) { throw new UnsupportedOperationException(); }

        @Override
        public int copyIrisQuads(long h, int fi, int ic, int light, int ov, int col, float a, float minArea, int stride, int dst, ByteBuffer target) {
            return result;
        }
    }
}
