// 负责按模型维护上一帧 model-to-view 变换矩阵，对齐 Super Resolution VelocityCalc 语义：
// delta = currModelToView - prevModelToView * inv(currPose)。
// 当首帧、帧间隔超过阈值、矩阵非有限/奇异或发生瞬移时自动归零，避免速度拖影尖刺。
package com.shiroha.mmdskin.client.gpu;

import org.joml.Matrix4f;
import org.joml.Matrix4fc;

import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;

final class IrisVelocityTracker {
    static final int DEFAULT_MAX_FRAME_GAP = 3;
    static final float DEFAULT_MAX_DISPLACEMENT_SQ = 16.0F;
    private static final float MIN_DETERMINANT_ABS = 1e-8F;

    private final int maxFrameGap;
    private final float maxDisplacementSq;
    private final Map<Long, Entry> entries = new HashMap<>();
    private final Matrix4f scratchInvPose = new Matrix4f();
    private final Matrix4f scratchPrevFromCurr = new Matrix4f();
    private long frameId;

    IrisVelocityTracker() {
        this(DEFAULT_MAX_FRAME_GAP, DEFAULT_MAX_DISPLACEMENT_SQ);
    }

    IrisVelocityTracker(int maxFrameGap, float maxDisplacementSq) {
        this.maxFrameGap = Math.max(1, maxFrameGap);
        this.maxDisplacementSq = maxDisplacementSq > 0.0F && Float.isFinite(maxDisplacementSq)
                ? maxDisplacementSq
                : DEFAULT_MAX_DISPLACEMENT_SQ;
    }

    long beginFrame() {
        frameId++;
        return frameId;
    }

    long frameId() {
        return frameId;
    }

    int trackedCount() {
        return entries.size();
    }

    /**
     * 计算指定模型在当前帧的视图空间运动增量矩阵并写入 {@code outDelta}。
     *
     * @return {@code true} 表示输出为有效增量矩阵；{@code false} 表示因首帧/断帧/奇异/瞬移被重置为零矩阵。
     */
    boolean resolveDeltaMatrix(
            long modelKey,
            Matrix4fc currModelToView,
            Matrix4fc currPose,
            Matrix4f outDelta) {
        if (outDelta == null) {
            return false;
        }
        if (currModelToView == null || currPose == null
                || !currModelToView.isFinite() || !currPose.isFinite()) {
            outDelta.zero();
            entries.remove(modelKey);
            return false;
        }

        Entry entry = entries.get(modelKey);
        if (entry == null) {
            Entry created = new Entry();
            created.resetBaseline(currModelToView, frameId);
            entries.put(modelKey, created);
            outDelta.zero();
            return false;
        }

        if (entry.valid && entry.lastFrameId == frameId) {
            outDelta.set(entry.lastDelta);
            return entry.lastValidDelta;
        }

        long gap = frameId - entry.lastFrameId;
        if (!entry.valid || gap <= 0 || gap > maxFrameGap) {
            entry.resetBaseline(currModelToView, frameId);
            outDelta.zero();
            return false;
        }

        float det = currPose.determinant();
        if (!Float.isFinite(det) || Math.abs(det) < MIN_DETERMINANT_ABS) {
            entry.resetBaseline(currModelToView, frameId);
            outDelta.zero();
            return false;
        }

        currPose.invert(scratchInvPose);
        if (!scratchInvPose.isFinite()) {
            entry.resetBaseline(currModelToView, frameId);
            outDelta.zero();
            return false;
        }

        entry.prevModelToView.mul(scratchInvPose, scratchPrevFromCurr);
        subtractMatrices(currModelToView, scratchPrevFromCurr, outDelta);

        float tx = outDelta.m30();
        float ty = outDelta.m31();
        float tz = outDelta.m32();
        float dispSq = tx * tx + ty * ty + tz * tz;
        if (!outDelta.isFinite() || !Float.isFinite(dispSq) || dispSq > maxDisplacementSq) {
            entry.resetBaseline(currModelToView, frameId);
            outDelta.zero();
            return false;
        }

        entry.prevModelToView.set(currModelToView);
        entry.lastDelta.set(outDelta);
        entry.lastFrameId = frameId;
        entry.lastValidDelta = true;
        entry.valid = true;
        return true;
    }

    /** 将增量矩阵作用于当前姿势空间点 {@code (x, y, z, 1)}，输出帧间视图空间位移。 */
    static void transformDeltaVector(Matrix4fc deltaMatrix, float x, float y, float z, float[] out3) {
        if (deltaMatrix == null || out3 == null || out3.length < 3) {
            return;
        }
        float vx = deltaMatrix.m00() * x + deltaMatrix.m10() * y + deltaMatrix.m20() * z + deltaMatrix.m30();
        float vy = deltaMatrix.m01() * x + deltaMatrix.m11() * y + deltaMatrix.m21() * z + deltaMatrix.m31();
        float vz = deltaMatrix.m02() * x + deltaMatrix.m12() * y + deltaMatrix.m22() * z + deltaMatrix.m32();
        if (Float.isFinite(vx) && Float.isFinite(vy) && Float.isFinite(vz)) {
            out3[0] = vx;
            out3[1] = vy;
            out3[2] = vz;
        } else {
            out3[0] = 0.0F;
            out3[1] = 0.0F;
            out3[2] = 0.0F;
        }
    }

    void pruneStale(int maxIdleFrames) {
        int threshold = Math.max(0, maxIdleFrames);
        Iterator<Map.Entry<Long, Entry>> it = entries.entrySet().iterator();
        while (it.hasNext()) {
            Entry entry = it.next().getValue();
            if (frameId - entry.lastFrameId > threshold) {
                it.remove();
            }
        }
    }

    void clear() {
        entries.clear();
    }

    private static void subtractMatrices(Matrix4fc a, Matrix4fc b, Matrix4f out) {
        out.m00(a.m00() - b.m00());
        out.m01(a.m01() - b.m01());
        out.m02(a.m02() - b.m02());
        out.m03(a.m03() - b.m03());
        out.m10(a.m10() - b.m10());
        out.m11(a.m11() - b.m11());
        out.m12(a.m12() - b.m12());
        out.m13(a.m13() - b.m13());
        out.m20(a.m20() - b.m20());
        out.m21(a.m21() - b.m21());
        out.m22(a.m22() - b.m22());
        out.m23(a.m23() - b.m23());
        out.m30(a.m30() - b.m30());
        out.m31(a.m31() - b.m31());
        out.m32(a.m32() - b.m32());
        out.m33(a.m33() - b.m33());
    }

    private static final class Entry {
        final Matrix4f prevModelToView = new Matrix4f();
        final Matrix4f lastDelta = new Matrix4f();
        long lastFrameId;
        boolean valid;
        boolean lastValidDelta;

        void resetBaseline(Matrix4fc currModelToView, long frameId) {
            this.prevModelToView.set(currModelToView);
            this.lastDelta.zero();
            this.lastFrameId = frameId;
            this.valid = true;
            this.lastValidDelta = false;
        }
    }
}
