// 负责按模型维护上一帧 MVP 与局部空间顶点位置，向 SrVelocityOverlayRenderer 提供
// 包含「相机 + 实体 + 骨骼 + 物理」的完整帧间运动快照。零 OpenGL / MC 依赖，便于单测。
package com.shiroha.mmdskin.client.gpu;

import org.joml.Matrix4f;
import org.joml.Matrix4fc;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;

public final class SrVelocityFrameQueue {
    public static final int CPU_VERTEX_STRIDE = 28;
    public static final int DEFAULT_MAX_FRAME_GAP = 3;
    public static final int DEFAULT_MAX_IDLE_FRAMES = 60;
    private static final int INDEX_COPY_MIN_BYTES = 16;

    public static final class ModelSnapshot {
        public final long modelId;
        public final Matrix4f currMvp = new Matrix4f();
        public final Matrix4f prevMvp = new Matrix4f();
        public final int vertexCount;
        public final int indexCount;
        public final boolean shortIndices;
        public final boolean reversedZ;
        /** 交错缓冲：[currX, currY, currZ, prevX, prevY, prevZ] * vertexCount。 */
        public ByteBuffer interleavedPositions;
        public ByteBuffer indexData;

        ModelSnapshot(long modelId, int vertexCount, int indexCount, boolean shortIndices, boolean reversedZ) {
            this.modelId = modelId;
            this.vertexCount = vertexCount;
            this.indexCount = indexCount;
            this.shortIndices = shortIndices;
            this.reversedZ = reversedZ;
        }
    }

    private static final class HistoryEntry {
        final Matrix4f prevMvp = new Matrix4f();
        float[] prevPositions = new float[0];
        ByteBuffer interleavedStaging;
        ByteBuffer indexStaging;
        long lastFrameId;
        long lastPoseRevision = Long.MIN_VALUE;
        boolean valid;
        int cachedVertexCount;
    }

    private static final SrVelocityFrameQueue SHARED = new SrVelocityFrameQueue();

    private final Map<Long, HistoryEntry> history = new HashMap<>();
    private final List<ModelSnapshot> queued = new ArrayList<>();
    private long frameId;

    public static SrVelocityFrameQueue shared() {
        return SHARED;
    }

    public synchronized void beginFrame() {
        frameId++;
        queued.clear();
        if ((frameId & 63L) == 0L) {
            pruneStale(DEFAULT_MAX_IDLE_FRAMES);
        }
    }

    public synchronized long frameId() {
        return frameId;
    }

    public synchronized int trackedCount() {
        return history.size();
    }

    /**
     * 提交一个活动 MMD 模型在当前帧的局部空间顶点（28B 交错格式）与索引。
     * 首次出现、断帧（>3）、顶点数变化或矩阵非有限时仅建立基线，不加入覆盖队列。
     *
     * @return {@code true} 表示已生成有效快照并加入本帧队列
     */
    public synchronized boolean submitModel(
            long modelId,
            long poseRevision,
            Matrix4fc currMvp,
            ByteBuffer cpuVertices28B,
            int vertexCount,
            ByteBuffer indices,
            int indexCount,
            boolean shortIndices,
            boolean reversedZ) {
        if (currMvp == null || !currMvp.isFinite()
                || cpuVertices28B == null || indices == null
                || vertexCount <= 0 || indexCount <= 0) {
            return false;
        }
        int requiredVertBytes = vertexCount * CPU_VERTEX_STRIDE;
        int indexWidth = shortIndices ? 2 : 4;
        int requiredIndexBytes = Math.max(INDEX_COPY_MIN_BYTES, indexCount * indexWidth);
        if (cpuVertices28B.capacity() < requiredVertBytes
                || indices.capacity() < indexCount * indexWidth) {
            return false;
        }

        HistoryEntry entry = history.get(modelId);
        if (entry == null) {
            entry = new HistoryEntry();
            history.put(modelId, entry);
        }

        boolean baselineOnly = !entry.valid
                || entry.cachedVertexCount != vertexCount
                || entry.lastFrameId == 0L
                || frameId - entry.lastFrameId > DEFAULT_MAX_FRAME_GAP
                || frameId < entry.lastFrameId;

        int posFloatCount = vertexCount * 3;
        if (entry.prevPositions.length < posFloatCount) {
            entry.prevPositions = new float[posFloatCount];
            baselineOnly = true;
        }

        if (baselineOnly) {
            readCurrPositions(cpuVertices28B, vertexCount, entry.prevPositions);
            entry.prevMvp.set(currMvp);
            entry.cachedVertexCount = vertexCount;
            entry.lastFrameId = frameId;
            entry.lastPoseRevision = poseRevision;
            entry.valid = true;
            return false;
        }

        // 同帧内避免重复覆盖（防止同一模型多 Pass 重复提交导致速度归零）
        if (entry.lastFrameId == frameId) {
            return false;
        }

        int interleavedBytes = vertexCount * 6 * Float.BYTES;
        if (entry.interleavedStaging == null || entry.interleavedStaging.capacity() < interleavedBytes) {
            entry.interleavedStaging = ByteBuffer.allocateDirect(interleavedBytes).order(ByteOrder.LITTLE_ENDIAN);
        }
        if (entry.indexStaging == null || entry.indexStaging.capacity() < requiredIndexBytes) {
            entry.indexStaging = ByteBuffer.allocateDirect(requiredIndexBytes).order(ByteOrder.LITTLE_ENDIAN);
        }

        ByteBuffer interleaved = entry.interleavedStaging;
        interleaved.clear();
        for (int i = 0; i < vertexCount; i++) {
            int src = i * CPU_VERTEX_STRIDE;
            int pi = i * 3;
            float cx = cpuVertices28B.getFloat(src);
            float cy = cpuVertices28B.getFloat(src + 4);
            float cz = cpuVertices28B.getFloat(src + 8);
            float px = entry.prevPositions[pi];
            float py = entry.prevPositions[pi + 1];
            float pz = entry.prevPositions[pi + 2];
            int dst = i * 24;
            interleaved.putFloat(dst, cx);
            interleaved.putFloat(dst + 4, cy);
            interleaved.putFloat(dst + 8, cz);
            interleaved.putFloat(dst + 12, px);
            interleaved.putFloat(dst + 16, py);
            interleaved.putFloat(dst + 20, pz);
            // 更新下一帧基线
            entry.prevPositions[pi] = cx;
            entry.prevPositions[pi + 1] = cy;
            entry.prevPositions[pi + 2] = cz;
        }
        interleaved.position(0).limit(interleavedBytes);

        ByteBuffer indexCopy = entry.indexStaging;
        indexCopy.clear();
        int copyBytes = indexCount * indexWidth;
        ByteBuffer srcIdx = indices.duplicate();
        srcIdx.position(0).limit(copyBytes);
        indexCopy.put(srcIdx);
        indexCopy.position(0).limit(copyBytes);

        ModelSnapshot snap = new ModelSnapshot(modelId, vertexCount, indexCount, shortIndices, reversedZ);
        snap.currMvp.set(currMvp);
        snap.prevMvp.set(entry.prevMvp);
        snap.interleavedPositions = interleaved;
        snap.indexData = indexCopy;
        queued.add(snap);

        entry.prevMvp.set(currMvp);
        entry.lastFrameId = frameId;
        entry.lastPoseRevision = poseRevision;
        return true;
    }

    public synchronized List<ModelSnapshot> drainFrame() {
        if (queued.isEmpty()) {
            return List.of();
        }
        List<ModelSnapshot> copy = new ArrayList<>(queued);
        queued.clear();
        return copy;
    }

    public synchronized boolean hasQueued() {
        return !queued.isEmpty();
    }

    public synchronized void pruneStale(int maxIdleFrames) {
        int threshold = Math.max(0, maxIdleFrames);
        Iterator<Map.Entry<Long, HistoryEntry>> it = history.entrySet().iterator();
        while (it.hasNext()) {
            HistoryEntry e = it.next().getValue();
            if (frameId - e.lastFrameId > threshold) {
                it.remove();
            }
        }
    }

    public synchronized void clear() {
        queued.clear();
        history.clear();
    }

    private static void readCurrPositions(ByteBuffer cpuVertices28B, int vertexCount, float[] out) {
        for (int i = 0; i < vertexCount; i++) {
            int src = i * CPU_VERTEX_STRIDE;
            int pi = i * 3;
            out[pi] = cpuVertices28B.getFloat(src);
            out[pi + 1] = cpuVertices28B.getFloat(src + 4);
            out[pi + 2] = cpuVertices28B.getFloat(src + 8);
        }
    }
}
