package com.shiroha.mmdskin.client.gpu;

import org.joml.Matrix4f;
import org.junit.jupiter.api.Test;
import org.lwjgl.opengl.GL11;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SrVelocityFrameQueueTest {

    private static ByteBuffer makeVerts28(float[]... xyzs) {
        ByteBuffer buf = ByteBuffer.allocateDirect(xyzs.length * 28).order(ByteOrder.LITTLE_ENDIAN);
        for (int i = 0; i < xyzs.length; i++) {
            int off = i * 28;
            buf.putFloat(off, xyzs[i][0]);
            buf.putFloat(off + 4, xyzs[i][1]);
            buf.putFloat(off + 8, xyzs[i][2]);
        }
        return buf;
    }

    private static ByteBuffer makeShortIndices(short... idx) {
        ByteBuffer buf = ByteBuffer.allocateDirect(idx.length * 2).order(ByteOrder.LITTLE_ENDIAN);
        for (int i = 0; i < idx.length; i++) {
            buf.putShort(i * 2, idx[i]);
        }
        return buf;
    }

    @Test
    void firstFrameEstablishesBaselineAndSecondFrameEmitsCurrAndPrev() {
        SrVelocityFrameQueue queue = new SrVelocityFrameQueue();
        ByteBuffer indices = makeShortIndices((short) 0, (short) 1, (short) 2);

        queue.beginFrame();
        boolean f1 = queue.submitModel(
                7L, 1L, new Matrix4f().translation(1.0F, 0.0F, 0.0F),
                makeVerts28(new float[]{0, 0, 0}, new float[]{1, 0, 0}, new float[]{0, 1, 0}),
                3, indices, 3, true, true);
        assertFalse(f1);
        assertTrue(queue.drainFrame().isEmpty());

        queue.beginFrame();
        boolean f2 = queue.submitModel(
                7L, 2L, new Matrix4f().translation(1.5F, 0.0F, 0.0F),
                makeVerts28(new float[]{0.25F, 0, 0}, new float[]{1, 0.5F, 0}, new float[]{0, 1, 0}),
                3, indices, 3, true, true);
        assertTrue(f2);

        List<SrVelocityFrameQueue.ModelSnapshot> snaps = queue.drainFrame();
        assertEquals(1, snaps.size());
        SrVelocityFrameQueue.ModelSnapshot s = snaps.get(0);
        assertTrue(s.reversedZ);
        assertEquals(1.5F, s.currMvp.m30(), 1e-6F);
        assertEquals(1.0F, s.prevMvp.m30(), 1e-6F);
        // Vertex 0: curr=(0.25,0,0), prev=(0,0,0)
        assertEquals(0.25F, s.interleavedPositions.getFloat(0), 1e-6F);
        assertEquals(0.0F, s.interleavedPositions.getFloat(12), 1e-6F);
        // Vertex 1: curr=(1,0.5,0), prev=(1,0,0)
        assertEquals(0.5F, s.interleavedPositions.getFloat(24 + 4), 1e-6F);
        assertEquals(0.0F, s.interleavedPositions.getFloat(24 + 16), 1e-6F);
    }

    @Test
    void sameFrameDuplicateOrGapResetShouldSkipQueue() {
        SrVelocityFrameQueue queue = new SrVelocityFrameQueue();
        ByteBuffer verts = makeVerts28(new float[]{0, 0, 0});
        ByteBuffer indices = makeShortIndices((short) 0, (short) 0, (short) 0);
        Matrix4f id = new Matrix4f().identity();

        queue.beginFrame(); // 1
        assertFalse(queue.submitModel(1L, 1L, id, verts, 1, indices, 3, true, false));
        queue.beginFrame(); // 2
        assertTrue(queue.submitModel(1L, 2L, id, verts, 1, indices, 3, true, false));
        // Duplicate submit in same frame must be rejected
        assertFalse(queue.submitModel(1L, 2L, id, verts, 1, indices, 3, true, false));
        List<SrVelocityFrameQueue.ModelSnapshot> drained = queue.drainFrame();
        assertEquals(1, drained.size());
        assertFalse(drained.get(0).reversedZ);

        // Gap > 3 frames resets baseline
        queue.beginFrame(); // 3
        queue.beginFrame(); // 4
        queue.beginFrame(); // 5
        queue.beginFrame(); // 6 (gap = 4)
        assertFalse(queue.submitModel(1L, 3L, id, verts, 1, indices, 3, true, false));
        assertTrue(queue.drainFrame().isEmpty());
    }

    @Test
    void detectsReversedZFromPureProjectionMatrixOnly() {
        float fov = (float) Math.toRadians(70.0);
        float aspect = 16.0F / 9.0F;
        float near = 0.05F;
        float far = 1000.0F;

        Matrix4f stdGlProj = new Matrix4f().perspective(fov, aspect, near, far);
        assertFalse(SrVelocityOverlayRenderer.isReversedZProjection(stdGlProj));
        assertEquals(GL11.GL_LEQUAL, SrVelocityOverlayRenderer.depthFuncFor(false));

        // 证明合并 MV 后 m32 会被相机前方平移量（z=-5）翻正，不能用于反推深度约定
        Matrix4f stdMvp = new Matrix4f(stdGlProj).mul(new Matrix4f().translation(0.0F, 0.0F, -5.0F));
        assertTrue(stdMvp.m32() > 0.0F);
        assertFalse(SrVelocityOverlayRenderer.isReversedZProjection(stdGlProj));

        Matrix4f stdZeroToOneProj = new Matrix4f().perspective(fov, aspect, near, far, true);
        assertFalse(SrVelocityOverlayRenderer.isReversedZProjection(stdZeroToOneProj));

        Matrix4f reversedFiniteProj = new Matrix4f().perspective(fov, aspect, far, near, true);
        assertTrue(SrVelocityOverlayRenderer.isReversedZProjection(reversedFiniteProj));
        assertEquals(GL11.GL_GEQUAL, SrVelocityOverlayRenderer.depthFuncFor(true));

        // 无限远平面 Reversed-Z: m22 = 0, m23 = -1, m32 = near > 0
        Matrix4f reversedInfiniteProj = new Matrix4f()
                .m00(1.0F).m11(1.0F).m22(0.0F).m23(-1.0F).m32(near).m33(0.0F);
        assertTrue(SrVelocityOverlayRenderer.isReversedZProjection(reversedInfiniteProj));
    }
}
