/* 文件职责：验证 MmdIrisCompatBatch 抽样复用调度与原生并行展开返回值语义（含空剔除 -2 与不支持 -1 回退）。 */
package com.shiroha.mmdskin.client.gpu;

import com.shiroha.mmdskin.bridge.render.NativeDrawCommand;
import com.shiroha.mmdskin.bridge.render.NativeRenderDataPort;
import org.junit.jupiter.api.Test;

import java.nio.ByteBuffer;
import java.util.List;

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

    @Test
    void appendModelBatchNativePacksMetaAndPrefixSums() {
        NativeDrawCommand c1 = new NativeDrawCommand(
                0, 0, 6, 1.0F, 0, NativeDrawCommand.FLAG_VISIBLE, 0, 0, 0, 0xFF112233);
        NativeDrawCommand c2 = new NativeDrawCommand(
                1, 6, 9, 0.5F, 0, NativeDrawCommand.FLAG_VISIBLE, 0, 0, 0, 0);
        List<NativeDrawCommand> cmds = List.of(c1, c2);
        int[] starts = new int[2];
        int[] counts = new int[2];

        NativeRenderDataPort batchOk = new StubPort(5) {
            @Override
            public int copyIrisQuadsBatch(long h, ByteBuffer cmdMeta, int cmdCount, int light, int ov, int stride, int dst, ByteBuffer target) {
                assertEquals(2, cmdCount);
                assertEquals(0, cmdMeta.getInt(0));
                assertEquals(6, cmdMeta.getInt(4));
                assertEquals(0xFF112233, cmdMeta.getInt(8));
                assertEquals(1.0F, cmdMeta.getFloat(12));
                assertEquals(6, cmdMeta.getInt(16));
                assertEquals(9, cmdMeta.getInt(20));
                assertEquals(0, cmdMeta.getInt(24));
                assertEquals(0.5F, cmdMeta.getFloat(28));
                return 5;
            }
        };
        NativeRenderDataPort batchUnsupported = new StubPort(-1);
        NativeRenderDataPort batchMismatch = new StubPort(4);

        try (MmdIrisCompatBatch batch = new MmdIrisCompatBatch()) {
            batch.beginFrame(0.0F);
            assertEquals(-1, batch.appendModelBatchNative(batchUnsupported, 10L, cmds, 0xF000F0, starts, counts));
            assertEquals(-1, batch.appendModelBatchNative(batchMismatch, 10L, cmds, 0xF000F0, starts, counts));
            assertFalse(batch.hasQueuedQuads());

            int start = batch.appendModelBatchNative(batchOk, 10L, cmds, 0xF000F0, starts, counts);
            assertEquals(0, start);
            assertEquals(0, starts[0]);
            assertEquals(2, counts[0]);
            assertEquals(2, starts[1]);
            assertEquals(3, counts[1]);
            assertEquals(5, batch.writtenQuadCountFrom(start));
            assertTrue(batch.hasQueuedQuads());
        }
    }

    @Test
    void appendCommandRejectsIntegerOverflowIndexRange() {
        ByteBuffer verts = ByteBuffer.allocateDirect(28 * 3).order(java.nio.ByteOrder.LITTLE_ENDIAN);
        ByteBuffer indices = ByteBuffer.allocateDirect(12).order(java.nio.ByteOrder.LITTLE_ENDIAN);
        NativeDrawCommand overflowCmd = new NativeDrawCommand(
                Integer.MAX_VALUE - 1, 6, 0, 1.0F, 0, NativeDrawCommand.FLAG_VISIBLE,
                0.0F, 0.0F, 0.0F, 0xFFFFFFFF);
        try (MmdIrisCompatBatch batch = new MmdIrisCompatBatch()) {
            batch.beginFrame(0.0F);
            assertTrue(batch.isMotionVectorEnabled());
            batch.setMotionVectorEnabled(false);
            assertFalse(batch.isMotionVectorEnabled());
            batch.zeroVelocityRegion(0, 2);
            assertEquals(-1, batch.appendCommand(
                    verts, indices, NativeRenderDataPort.IndexType.INT,
                    overflowCmd, new org.joml.Matrix4f(), 0xF000F0, new float[]{1.0F, 1.0F, 1.0F}));
        }
    }

    private static class StubPort implements NativeRenderDataPort {
        private final int result;
        StubPort(int result) { this.result = result; }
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

        @Override
        public int copyIrisQuadsBatch(long h, ByteBuffer cmdMeta, int cmdCount, int light, int ov, int stride, int dst, ByteBuffer target) {
            return result;
        }
    }
}
