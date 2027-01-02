package com.shiroha.mmdskin.client.gpu;

import org.joml.Matrix4f;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class IrisVelocityTrackerTest {

    @Test
    void firstFrameShouldReturnFalseAndZeroDelta() {
        IrisVelocityTracker tracker = new IrisVelocityTracker();
        tracker.beginFrame();
        Matrix4f out = new Matrix4f().identity();

        boolean valid = tracker.resolveDeltaMatrix(
                1L,
                new Matrix4f().translation(1.0F, 2.0F, 3.0F),
                new Matrix4f().identity(),
                out);

        assertFalse(valid);
        assertEquals(0.0F, out.m00(), 1e-6F);
        assertEquals(0.0F, out.m30(), 1e-6F);
    }

    @Test
    void steadyTranslationShouldProduceExactDeltaAndStayIdempotentInSameFrame() {
        IrisVelocityTracker tracker = new IrisVelocityTracker();
        Matrix4f pose = new Matrix4f().identity();
        Matrix4f out = new Matrix4f();

        tracker.beginFrame();
        assertFalse(tracker.resolveDeltaMatrix(42L, new Matrix4f().translation(1.0F, 0.0F, 0.0F), pose, out));

        tracker.beginFrame();
        assertTrue(tracker.resolveDeltaMatrix(42L, new Matrix4f().translation(1.5F, -0.25F, 0.5F), pose, out));

        float[] vel = new float[3];
        IrisVelocityTracker.transformDeltaVector(out, 2.0F, 3.0F, 4.0F, vel);
        assertEquals(0.5F, vel[0], 1e-6F);
        assertEquals(-0.25F, vel[1], 1e-6F);
        assertEquals(0.5F, vel[2], 1e-6F);

        // 同帧重复查询必须幂等
        Matrix4f outRepeat = new Matrix4f();
        assertTrue(tracker.resolveDeltaMatrix(42L, new Matrix4f().translation(9.0F, 0.0F, 0.0F), pose, outRepeat));
        assertEquals(0.5F, outRepeat.m30(), 1e-6F);
    }

    @Test
    void gapGreaterThanThresholdShouldResetBaseline() {
        IrisVelocityTracker tracker = new IrisVelocityTracker(3, 16.0F);
        Matrix4f pose = new Matrix4f().identity();
        Matrix4f out = new Matrix4f();

        tracker.beginFrame(); // frame 1
        tracker.resolveDeltaMatrix(7L, new Matrix4f().identity(), pose, out);

        tracker.beginFrame(); // 2
        tracker.beginFrame(); // 3
        tracker.beginFrame(); // 4 -> gap = 3 (still valid)
        assertTrue(tracker.resolveDeltaMatrix(7L, new Matrix4f().translation(0.2F, 0.0F, 0.0F), pose, out));

        tracker.beginFrame(); // 5
        tracker.beginFrame(); // 6
        tracker.beginFrame(); // 7
        tracker.beginFrame(); // 8 -> gap = 4 (reset)
        assertFalse(tracker.resolveDeltaMatrix(7L, new Matrix4f().translation(0.5F, 0.0F, 0.0F), pose, out));
        assertEquals(0.0F, out.m30(), 1e-6F);
    }

    @Test
    void singularPoseOrTeleportShouldResetToZero() {
        IrisVelocityTracker tracker = new IrisVelocityTracker(3, 16.0F);
        Matrix4f out = new Matrix4f();

        tracker.beginFrame();
        tracker.resolveDeltaMatrix(9L, new Matrix4f().identity(), new Matrix4f().identity(), out);

        // 奇异矩阵
        tracker.beginFrame();
        Matrix4f singular = new Matrix4f().zero();
        assertFalse(tracker.resolveDeltaMatrix(9L, new Matrix4f().translation(0.5F, 0.0F, 0.0F), singular, out));
        assertEquals(0.0F, out.m30(), 1e-6F);

        // 瞬移超过 sqrt(16) = 4 格
        tracker.beginFrame();
        assertFalse(tracker.resolveDeltaMatrix(9L, new Matrix4f().translation(10.0F, 0.0F, 0.0F), new Matrix4f().identity(), out));
        assertEquals(0.0F, out.m30(), 1e-6F);
    }

    @Test
    void pruneStaleShouldRemoveIdleEntries() {
        IrisVelocityTracker tracker = new IrisVelocityTracker();
        Matrix4f pose = new Matrix4f().identity();
        Matrix4f out = new Matrix4f();

        tracker.beginFrame(); // frame 1
        tracker.resolveDeltaMatrix(1L, new Matrix4f().identity(), pose, out);

        tracker.beginFrame(); // frame 2
        tracker.resolveDeltaMatrix(2L, new Matrix4f().identity(), pose, out);

        tracker.beginFrame(); // frame 3
        tracker.beginFrame(); // frame 4
        tracker.pruneStale(2);

        assertEquals(1, tracker.trackedCount());
    }
}
