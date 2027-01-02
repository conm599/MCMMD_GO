// 负责在 Iris 光影激活时将 CPU 蒙皮后的 MMD 网格转为原版 ENTITY 格式并用 ENTITY_CUTOUT/TRANSLUCENT 管线绘制，避免被 Iris 跳过。
package com.shiroha.mmdskin.client.gpu;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.api.commands.CommandEncoder;
import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.pipeline.CompiledRenderPipeline;
import com.mojang.renderpearl.api.pipeline.PrimitiveTopology;
import com.mojang.renderpearl.api.pipeline.RenderPipeline;
import com.mojang.renderpearl.api.textures.GpuSampler;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import com.shiroha.mmdskin.bridge.render.NativeDrawCommand;
import com.shiroha.mmdskin.bridge.render.NativeRenderDataPort;
import com.shiroha.mmdskin.client.draw.PipelineVariant;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.RenderPipelines;
import net.minecraft.client.renderer.texture.OverlayTexture;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.joml.Matrix4f;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.List;

final class MmdIrisCompatBatch implements AutoCloseable {
    private static final Logger LOGGER = LogManager.getLogger();
    static final int IRIS_ENTITY_VERTEX_BYTES = IrisVertexLayout.DEFAULT_ENTITY_STRIDE;
    private static final int CPU_VERTEX_BYTES = NativeRenderDataPort.INTERLEAVED_VERTEX_STRIDE; // 28

    private final IrisVertexLayout vertexLayout;
    private final int vertexStride;
    private boolean motionVectorEnabled = true;
    private GpuBuffer vertexBuffer;
    private ByteBuffer staging;
    private int totalQuads;
    private GpuBufferSlice frameTransform;
    private boolean warnedPipeline;
    private long frameCounter;
    private long lastBatchSignature = Long.MIN_VALUE;
    private int[] cachedStartQuads = new int[0];
    private int[] cachedQuadCounts = new int[0];
    private float minTriangleAreaSq;
    private GpuBufferSlice[] drawTransforms = new GpuBufferSlice[0];
    private ByteBuffer cmdMetaStaging;

    // 局部空间顶点缓存（不再烘焙 modelMatrix，位置/旋转交给每帧实时 DynamicTransforms，
    // 抽样复用帧里模型永远和手持物严丝合缝贴合，不会飘移或陷地）
    private float[] xCache = new float[0];
    private float[] yCache = new float[0];
    private float[] zCache = new float[0];
    private float[] uCache = new float[0];
    private float[] vCache = new float[0];
    private byte[] nxCache = new byte[0];
    private byte[] nyCache = new byte[0];
    private byte[] nzCache = new byte[0];
    private byte[] rCache = new byte[0];
    private byte[] gCache = new byte[0];
    private byte[] bCache = new byte[0];
    private byte[] aCache = new byte[0];
    private ByteBuffer lastTransformedBuffer;
    private int lastTransformedLight = -1;
    private int lastTransformedColorPacked = 0;
    private float lastTransformedAlpha = -1.0F;

    MmdIrisCompatBatch() {
        this.vertexLayout = IrisVertexLayout.resolve();
        this.vertexStride = vertexLayout.vertexStride();
    }

    IrisVertexLayout vertexLayout() {
        return vertexLayout;
    }

    void setMotionVectorEnabled(boolean enabled) {
        if (this.motionVectorEnabled != enabled) {
            this.motionVectorEnabled = enabled;
            invalidateCache();
        }
    }

    boolean isMotionVectorEnabled() {
        return motionVectorEnabled;
    }

    void zeroVelocityRegion(int startQuad, int quadCount) {
        if (staging == null || quadCount <= 0 || !vertexLayout.hasVelocity()) {
            return;
        }
        int velOffset = vertexLayout.velocityOffset();
        int quadBytes = 4 * vertexStride;
        int limit = staging.capacity();
        for (int q = 0; q < quadCount; q++) {
            int quadBase = (startQuad + q) * quadBytes;
            for (int v = 0; v < 4; v++) {
                int off = quadBase + v * vertexStride + velOffset;
                if (off + IrisVertexLayout.VELOCITY_BYTES <= limit) {
                    staging.putFloat(off, 0.0F);
                    staging.putFloat(off + 4, 0.0F);
                    staging.putFloat(off + 8, 0.0F);
                }
            }
        }
    }

    void resetFrame() {
        totalQuads = 0;
        frameTransform = null;
        lastTransformedBuffer = null;
        if (staging != null) {
            staging.clear();
        }
    }

    void beginFrame(float minTriangleAreaSq) {
        this.minTriangleAreaSq = minTriangleAreaSq;
        resetFrame();
    }

    boolean shouldReuse(long signature, int interval) {
        this.frameCounter++;
        return shouldReuseAtFrame(frameCounter, signature, lastBatchSignature, interval,
                vertexBuffer != null && !vertexBuffer.isClosed() && cachedStartQuads.length > 0);
    }

    static boolean shouldReuseAtFrame(long frame, long signature, long lastSignature,
                                      int interval, boolean hasCache) {
        return interval > 1
                && (frame % interval != 0)
                && signature == lastSignature
                && hasCache;
    }

    void setDrawTransforms(GpuBufferSlice[] transforms) {
        this.drawTransforms = transforms;
        this.frameTransform = transforms != null && transforms.length > 0 ? transforms[0] : null;
    }

    void updateTransformOnly(Matrix4f viewMatrix) {
        frameTransform = RenderSystem.getDynamicUniforms().writeTransform(viewMatrix);
    }

    int cachedStartQuad(int index) {
        return index >= 0 && index < cachedStartQuads.length ? cachedStartQuads[index] : -1;
    }

    int cachedQuadCount(int index) {
        return index >= 0 && index < cachedQuadCounts.length ? cachedQuadCounts[index] : 0;
    }

    void storeCache(long signature, int[] startQuads, int[] quadCounts) {
        this.lastBatchSignature = signature;
        this.cachedStartQuads = startQuads;
        this.cachedQuadCounts = quadCounts;
    }

    void invalidateCache() {
        this.lastBatchSignature = Long.MIN_VALUE;
        this.cachedStartQuads = new int[0];
        this.cachedQuadCounts = new int[0];
    }

    /** 原生路径成功执行但微面剔除后无剩余三角形，调用方无需再回退 Java 重算。 */
    static final int NATIVE_RESULT_EMPTY = -2;
    private static final int IRIS_BATCH_CMD_STRIDE = 16;

    /**
     * 按模型批量展开多个可见材质的 Iris 退化四边形（1 次 JNI / 1 次锁 / 1 次 rayon 调度）。
     * 调用方保证 {@code minTriangleAreaSq <= 0}（不做微面剔除，输出偏移完全确定）。
     * 返回写入的起始四边形索引（>= 0）；-1 表示后端暂不支持或异常需回退；-2 表示全部命令均无三角形。
     */
    int appendModelBatchNative(
            NativeRenderDataPort nativeData,
            long modelHandle,
            List<NativeDrawCommand> commands,
            int packedLight,
            int[] outStarts,
            int[] outCounts) {
        if (nativeData == null || modelHandle <= 0L || commands == null || commands.isEmpty()) {
            return -1;
        }
        int cmdCount = commands.size();
        int totalTris = 0;
        for (int i = 0; i < cmdCount; i++) {
            totalTris += commands.get(i).indexCount() / 3;
        }
        if (totalTris <= 0) {
            return NATIVE_RESULT_EMPTY;
        }
        int metaBytes = Math.multiplyExact(cmdCount, IRIS_BATCH_CMD_STRIDE);
        if (cmdMetaStaging == null || cmdMetaStaging.capacity() < metaBytes) {
            int newCap = Math.max(metaBytes, cmdMetaStaging == null ? 512 : cmdMetaStaging.capacity() * 2);
            cmdMetaStaging = ByteBuffer.allocateDirect(newCap).order(ByteOrder.LITTLE_ENDIAN);
        }
        cmdMetaStaging.clear();
        for (int i = 0; i < cmdCount; i++) {
            NativeDrawCommand cmd = commands.get(i);
            int base = i * IRIS_BATCH_CMD_STRIDE;
            cmdMetaStaging.putInt(base, cmd.firstIndex());
            cmdMetaStaging.putInt(base + 4, cmd.indexCount());
            cmdMetaStaging.putInt(base + 8, cmd.materialColor());
            cmdMetaStaging.putFloat(base + 12, cmd.alpha());
        }
        cmdMetaStaging.position(0).limit(metaBytes);

        int startQuad = totalQuads;
        int nextTotalQuads = Math.addExact(totalQuads, totalTris);
        int neededBytes = Math.multiplyExact(nextTotalQuads, Math.multiplyExact(4, vertexStride));
        ensureStaging(neededBytes);
        staging.clear();
        int writtenQuads = nativeData.copyIrisQuadsBatch(
                modelHandle,
                cmdMetaStaging,
                cmdCount,
                packedLight,
                OverlayTexture.NO_OVERLAY,
                vertexStride,
                startQuad,
                staging);
        if (writtenQuads != totalTris) {
            return -1;
        }
        int cursor = startQuad;
        for (int i = 0; i < cmdCount; i++) {
            int tris = commands.get(i).indexCount() / 3;
            outStarts[i] = tris > 0 ? cursor : -1;
            outCounts[i] = tris;
            cursor += tris;
        }
        if (!motionVectorEnabled && vertexLayout.hasVelocity()) {
            zeroVelocityRegion(startQuad, writtenQuads);
        }
        totalQuads += writtenQuads;
        return startQuad;
    }

    /**
     * 优先使用 Rust rayon 并行展开 56B 退化四边形顶点直写 staging DirectByteBuffer；
     * 若当前原生库暂未支持或返回错误，则返回 -1 由调用方回退 Java 路径；
     * 若成功执行但所有三角形均被剔除，则返回 {@link #NATIVE_RESULT_EMPTY}（-2）。
     */
    int appendCommandNative(
            NativeRenderDataPort nativeData,
            long modelHandle,
            NativeDrawCommand command,
            int packedLight) {
        if (nativeData == null || modelHandle <= 0L || command == null) {
            return -1;
        }
        int triCount = command.indexCount() / 3;
        if (triCount <= 0) {
            return NATIVE_RESULT_EMPTY;
        }
        int startQuad = totalQuads;
        int nextTotalQuads = Math.addExact(totalQuads, triCount);
        int neededBytes = Math.multiplyExact(nextTotalQuads, Math.multiplyExact(4, vertexStride));
        ensureStaging(neededBytes);
        staging.clear();
        int writtenQuads = nativeData.copyIrisQuads(
                modelHandle,
                command.firstIndex(),
                command.indexCount(),
                packedLight,
                OverlayTexture.NO_OVERLAY,
                command.materialColor(),
                command.alpha(),
                minTriangleAreaSq,
                vertexStride,
                startQuad,
                staging);
        if (writtenQuads < 0) {
            return -1;
        }
        if (!motionVectorEnabled && vertexLayout.hasVelocity() && writtenQuads > 0) {
            zeroVelocityRegion(startQuad, writtenQuads);
        }
        totalQuads += writtenQuads;
        return writtenQuads > 0 ? startQuad : NATIVE_RESULT_EMPTY;
    }

    /**
     * 将一个 CPU 蒙皮的绘制命令展开为退化四边形并追加到本帧缓冲。
     *
     * @return 成功写入的起始四边形索引；若数据不兼容或无三角形则返回 -1。
     */
    int appendCommand(
            ByteBuffer cpuVertices,
            ByteBuffer indexData,
            NativeRenderDataPort.IndexType indexType,
            NativeDrawCommand command,
            Matrix4f modelMatrix,
            int packedLight,
            float[] materialColor) {
        if (cpuVertices == null || indexData == null || command == null || modelMatrix == null) {
            return -1;
        }
        int triCount = command.indexCount() / 3;
        if (triCount <= 0) {
            return -1;
        }
        int firstIndex = command.firstIndex();
        int indexWidth = indexType.bytes();
        if (firstIndex < 0 || ((long) firstIndex + (long) triCount * 3L) * indexWidth > indexData.capacity()) {
            return -1;
        }

        int startQuad = totalQuads;
        int nextTotalQuads = Math.addExact(totalQuads, triCount);
        int neededBytes = Math.multiplyExact(nextTotalQuads, Math.multiplyExact(4, vertexStride));
        ensureStaging(neededBytes);

        float matR = materialColor != null ? materialColor[0] : 1.0F;
        float matG = materialColor != null ? materialColor[1] : 1.0F;
        float matB = materialColor != null ? materialColor[2] : 1.0F;
        float matA = command.alpha();
        int overlay = OverlayTexture.NO_OVERLAY;
        short blockLight = (short) (packedLight & 0xFFFF);
        short skyLight = (short) ((packedLight >>> 16) & 0xFFFF);
        int maxVertexIndex = cpuVertices.capacity() / CPU_VERTEX_BYTES;
        ensureVertexCache(maxVertexIndex);

        int packedMatColor = command.materialColor();
        boolean cacheHit = lastTransformedBuffer == cpuVertices
                && lastTransformedColorPacked == packedMatColor
                && Float.compare(lastTransformedAlpha, matA) == 0
                && lastTransformedLight == packedLight;

        if (!cacheHit) {
            // 仅存纯模型局部空间坐标与法线，位置/旋转交由每帧实时 DynamicTransforms 处理，
            // 避免抽样复用帧里模型随相机/位移飘移或与手持物分离。
            for (int v = 0; v < maxVertexIndex; v++) {
                int srcOff = v * CPU_VERTEX_BYTES;
                xCache[v] = cpuVertices.getFloat(srcOff);
                yCache[v] = cpuVertices.getFloat(srcOff + 4);
                zCache[v] = cpuVertices.getFloat(srcOff + 8);
                uCache[v] = cpuVertices.getFloat(srcOff + 12);
                vCache[v] = cpuVertices.getFloat(srcOff + 16);
                int vr = cpuVertices.get(srcOff + 20) & 0xFF;
                int vg = cpuVertices.get(srcOff + 21) & 0xFF;
                int vb = cpuVertices.get(srcOff + 22) & 0xFF;
                int va = cpuVertices.get(srcOff + 23) & 0xFF;
                rCache[v] = (byte) clampByte((vr / 255.0F) * matR);
                gCache[v] = (byte) clampByte((vg / 255.0F) * matG);
                bCache[v] = (byte) clampByte((vb / 255.0F) * matB);
                aCache[v] = (byte) clampByte((va / 255.0F) * matA);
                nxCache[v] = cpuVertices.get(srcOff + 24);
                nyCache[v] = cpuVertices.get(srcOff + 25);
                nzCache[v] = cpuVertices.get(srcOff + 26);
            }
            lastTransformedBuffer = cpuVertices;
            lastTransformedLight = packedLight;
            lastTransformedColorPacked = packedMatColor;
            lastTransformedAlpha = matA;
        }

        boolean writeIrisExt = vertexStride >= IRIS_ENTITY_VERTEX_BYTES;
        int outOffset = startQuad * 4 * vertexStride;
        for (int t = 0; t < triCount; t++) {
            int base = (firstIndex + t * 3) * indexWidth;
            int i0 = readIndex(indexData, base, indexType);
            int i1 = readIndex(indexData, base + indexWidth, indexType);
            int i2 = readIndex(indexData, base + indexWidth * 2, indexType);
            if (i0 < 0 || i1 < 0 || i2 < 0
                    || i0 >= maxVertexIndex || i1 >= maxVertexIndex || i2 >= maxVertexIndex) {
                continue;
            }
            if (minTriangleAreaSq > 0.0F) {
                float e1x = xCache[i1] - xCache[i0];
                float e1y = yCache[i1] - yCache[i0];
                float e1z = zCache[i1] - zCache[i0];
                float e2x = xCache[i2] - xCache[i0];
                float e2y = yCache[i2] - yCache[i0];
                float e2z = zCache[i2] - zCache[i0];
                float cx = e1y * e2z - e1z * e2y;
                float cy = e1z * e2x - e1x * e2z;
                float cz = e1x * e2y - e1y * e2x;
                if (cx * cx + cy * cy + cz * cz < minTriangleAreaSq) {
                    continue;
                }
            }
            float midU = 0.0F;
            float midV = 0.0F;
            byte tanX = 127, tanY = 0, tanZ = 0;
            if (writeIrisExt) {
                float u0 = uCache[i0], u1 = uCache[i1], u2 = uCache[i2];
                float v0 = vCache[i0], v1 = vCache[i1], v2 = vCache[i2];
                midU = (u0 + u1 + u2) * (1.0F / 3.0F);
                midV = (v0 + v1 + v2) * (1.0F / 3.0F);
                // 基于三角形真实 UV 梯度计算切线，避免伪切线在曲面引发 TBN 颗粒噪点
                float e1x = xCache[i1] - xCache[i0];
                float e1y = yCache[i1] - yCache[i0];
                float e1z = zCache[i1] - zCache[i0];
                float e2x = xCache[i2] - xCache[i0];
                float e2y = yCache[i2] - yCache[i0];
                float e2z = zCache[i2] - zCache[i0];
                float du1 = u1 - u0, dv1 = v1 - v0;
                float du2 = u2 - u0, dv2 = v2 - v0;
                float det = du1 * dv2 - du2 * dv1;
                if (Math.abs(det) > 1e-8F) {
                    float invDet = 1.0F / det;
                    float tx = (dv2 * e1x - dv1 * e2x) * invDet;
                    float ty = (dv2 * e1y - dv1 * e2y) * invDet;
                    float tz = (dv2 * e1z - dv1 * e2z) * invDet;
                    float tLenSq = tx * tx + ty * ty + tz * tz;
                    if (tLenSq > 1e-12F) {
                        float invLen = (float) (1.0 / Math.sqrt(tLenSq));
                        tanX = (byte) Math.round(Math.clamp(tx * invLen, -1.0F, 1.0F) * 127.0F);
                        tanY = (byte) Math.round(Math.clamp(ty * invLen, -1.0F, 1.0F) * 127.0F);
                        tanZ = (byte) Math.round(Math.clamp(tz * invLen, -1.0F, 1.0F) * 127.0F);
                    }
                } else {
                    float tnx = nxCache[i0] / 127.0F;
                    float tny = nyCache[i0] / 127.0F;
                    float tnz = nzCache[i0] / 127.0F;
                    float ax = Math.abs(tnx) < 0.9F ? 1.0F : 0.0F;
                    float ay = Math.abs(tnx) < 0.9F ? 0.0F : 1.0F;
                    float tx = ay * tnz;
                    float ty = -ax * tnz;
                    float tz = ax * tny - ay * tnx;
                    float tLenSq = tx * tx + ty * ty + tz * tz;
                    if (tLenSq > 1e-12F) {
                        float invLen = (float) (1.0 / Math.sqrt(tLenSq));
                        tanX = (byte) Math.round(Math.clamp(tx * invLen, -1.0F, 1.0F) * 127.0F);
                        tanY = (byte) Math.round(Math.clamp(ty * invLen, -1.0F, 1.0F) * 127.0F);
                        tanZ = (byte) Math.round(Math.clamp(tz * invLen, -1.0F, 1.0F) * 127.0F);
                    }
                }
            }
            writeCachedVertex(i0, outOffset, overlay, blockLight, skyLight, writeIrisExt, midU, midV, tanX, tanY, tanZ);
            outOffset += vertexStride;
            writeCachedVertex(i1, outOffset, overlay, blockLight, skyLight, writeIrisExt, midU, midV, tanX, tanY, tanZ);
            outOffset += vertexStride;
            writeCachedVertex(i2, outOffset, overlay, blockLight, skyLight, writeIrisExt, midU, midV, tanX, tanY, tanZ);
            outOffset += vertexStride;
            // 退化第 4 顶点 = 第 3 顶点，适配 MC 26.3 原版实体管线的 QUADS 拓扑
            writeCachedVertex(i2, outOffset, overlay, blockLight, skyLight, writeIrisExt, midU, midV, tanX, tanY, tanZ);
            outOffset += vertexStride;
            totalQuads++;
        }
        return totalQuads > startQuad ? startQuad : -1;
    }

    int writtenQuadCountFrom(int startQuad) {
        return totalQuads - startQuad;
    }

    void upload(CommandEncoder encoder, Matrix4f viewMatrix) {
        if (totalQuads <= 0) {
            return;
        }
        int payloadBytes = Math.multiplyExact(totalQuads, Math.multiplyExact(4, vertexStride));
        if (vertexBuffer == null || vertexBuffer.isClosed() || vertexBuffer.size() < payloadBytes) {
            long previous = vertexBuffer == null || vertexBuffer.isClosed() ? 0L : vertexBuffer.size();
            if (vertexBuffer != null) {
                vertexBuffer.close();
            }
            long capacity = Math.max(payloadBytes, previous * 2L);
            vertexBuffer = RenderSystem.getDevice().createBuffer(
                    () -> "MMD Iris compat entity vertices",
                    GpuBuffer.USAGE_VERTEX | GpuBuffer.USAGE_COPY_DST,
                    capacity);
        }
        staging.position(0);
        staging.limit(payloadBytes);
        encoder.writeToBuffer(vertexBuffer.slice(0L, payloadBytes), staging);
    }

    boolean hasQueuedQuads() {
        return totalQuads > 0;
    }

    boolean hasGeometry() {
        return (totalQuads > 0 || cachedStartQuads.length > 0)
                && vertexBuffer != null && !vertexBuffer.isClosed() && frameTransform != null;
    }

    void submit(RenderPass pass, PipelineVariant variant, boolean transparent,
                int drawIndex, int startQuad, int quadCount,
                GpuTextureView albedoView, GpuSampler sampler,
                MmdGpuDrawDevice.SubmitState state) {
        if (quadCount <= 0 || !hasGeometry()) {
            return;
        }
        GpuBufferSlice transform = (drawTransforms != null && drawIndex >= 0
                && drawIndex < drawTransforms.length && drawTransforms[drawIndex] != null)
                ? drawTransforms[drawIndex]
                : frameTransform;
        if (transform == null) {
            return;
        }
        RenderPipeline targetPipeline = chooseVanillaPipeline(variant, transparent);
        CompiledRenderPipeline compiled = RenderSystem.getCompiledPipelineNullable(targetPipeline);
        if (compiled == null) {
            if (!warnedPipeline) {
                warnedPipeline = true;
                LOGGER.warn("Iris 兼容管线尚未就绪: {}", targetPipeline.getLocation());
            }
            return;
        }
        GpuTextureView overlayView = state != null ? state.cachedOverlayView : null;
        GpuTextureView lightmapView = state != null ? state.cachedLightmapView : null;
        if (overlayView == null || overlayView.isClosed() || lightmapView == null || lightmapView.isClosed()) {
            Minecraft mc = Minecraft.getInstance();
            overlayView = mc.gameRenderer.overlayTexture().getTextureView();
            lightmapView = mc.gameRenderer.lightmap();
            if (state != null) {
                state.cachedOverlayView = overlayView;
                state.cachedLightmapView = lightmapView;
            }
        }
        if (overlayView == null || overlayView.isClosed() || lightmapView == null || lightmapView.isClosed()) {
            return;
        }
        RenderSystem.AutoStorageIndexBuffer quadIndices =
                RenderSystem.getSequentialBuffer(PrimitiveTopology.QUADS);
        int indexCount = quadCount * 6;
        GpuBuffer indexBuf = quadIndices.getBuffer(Math.max((startQuad + quadCount) * 6, 6));

        if (state == null || state.lastPipeline != compiled) {
            pass.setPipeline(compiled);
            if (state != null) {
                state.lastPipeline = compiled;
                state.lastTransform = null;
                state.lastSampler0 = null;
                state.lastOverlay = null;
                state.lastLightmap = null;
            }
        }
        if (state == null || state.lastTransform != transform) {
            pass.setUniform("DynamicTransforms", transform);
            if (state != null) {
                state.lastTransform = transform;
            }
        }
        if (albedoView != null && !albedoView.isClosed() && (state == null || state.lastSampler0 != albedoView)) {
            pass.setUniform("Sampler0", albedoView, sampler);
            if (state != null) {
                state.lastSampler0 = albedoView;
            }
        }
        if (state == null || state.lastOverlay != overlayView) {
            pass.setUniform("Sampler1", overlayView,
                    RenderSystem.getSamplerCache().getSampler(
                            com.mojang.renderpearl.api.textures.AddressMode.CLAMP_TO_EDGE,
                            com.mojang.renderpearl.api.textures.AddressMode.CLAMP_TO_EDGE,
                            com.mojang.renderpearl.api.textures.FilterMode.LINEAR,
                            com.mojang.renderpearl.api.textures.FilterMode.LINEAR, false));
            if (state != null) {
                state.lastOverlay = overlayView;
            }
        }
        if (state == null || state.lastLightmap != lightmapView) {
            pass.setUniform("Sampler2", lightmapView,
                    RenderSystem.getSamplerCache().getSampler(
                            com.mojang.renderpearl.api.textures.AddressMode.CLAMP_TO_EDGE,
                            com.mojang.renderpearl.api.textures.AddressMode.CLAMP_TO_EDGE,
                            com.mojang.renderpearl.api.textures.FilterMode.LINEAR,
                            com.mojang.renderpearl.api.textures.FilterMode.LINEAR, false));
            if (state != null) {
                state.lastLightmap = lightmapView;
            }
        }
        if (state == null || state.lastVertexBuffer != vertexBuffer) {
            pass.setVertexBuffer(0, vertexBuffer.slice());
            if (state != null) {
                state.lastVertexBuffer = vertexBuffer;
            }
        }
        com.mojang.renderpearl.api.pipeline.IndexType indexType = quadIndices.type();
        if (state == null || state.lastIndexBuffer != indexBuf || state.lastIndexType != indexType) {
            pass.setIndexBuffer(indexBuf, indexType);
            if (state != null) {
                state.lastIndexBuffer = indexBuf;
                state.lastIndexType = indexType;
            }
        }
        pass.drawIndexed(indexCount, 1, startQuad * 6, 0, 0);
    }

    private static RenderPipeline chooseVanillaPipeline(PipelineVariant variant, boolean transparent) {
        if (variant == PipelineVariant.GLOWING) {
            return RenderPipelines.ENTITY_TRANSLUCENT_EMISSIVE;
        }
        boolean doubleSided = variant == PipelineVariant.OPAQUE_DOUBLE_SIDED
                || variant == PipelineVariant.TRANSLUCENT_DOUBLE_SIDED
                || variant == PipelineVariant.TOON_DOUBLE_SIDED
                || variant == PipelineVariant.TOON_TRANSLUCENT_DOUBLE_SIDED;
        if (transparent) {
            return doubleSided ? RenderPipelines.ENTITY_TRANSLUCENT : RenderPipelines.ENTITY_TRANSLUCENT_CULL;
        }
        return doubleSided ? RenderPipelines.ENTITY_CUTOUT : RenderPipelines.ENTITY_CUTOUT_CULL;
    }

    private static int readIndex(ByteBuffer indexData, int offset, NativeRenderDataPort.IndexType indexType) {
        return indexType == NativeRenderDataPort.IndexType.SHORT
                ? (indexData.getShort(offset) & 0xFFFF)
                : indexData.getInt(offset);
    }

    private void ensureVertexCache(int vertexCount) {
        if (xCache.length < vertexCount) {
            int cap = Math.max(vertexCount, Math.max(xCache.length * 2, 1024));
            xCache = new float[cap];
            yCache = new float[cap];
            zCache = new float[cap];
            uCache = new float[cap];
            vCache = new float[cap];
            nxCache = new byte[cap];
            nyCache = new byte[cap];
            nzCache = new byte[cap];
            rCache = new byte[cap];
            gCache = new byte[cap];
            bCache = new byte[cap];
            aCache = new byte[cap];
        }
    }

    private void writeCachedVertex(
            int v, int dstOff, int overlay, short blockLight, short skyLight,
            boolean writeIrisExt, float midU, float midV, byte tanX, byte tanY, byte tanZ) {
        staging.putFloat(dstOff, xCache[v]);
        staging.putFloat(dstOff + 4, yCache[v]);
        staging.putFloat(dstOff + 8, zCache[v]);
        staging.put(dstOff + 12, rCache[v]);
        staging.put(dstOff + 13, gCache[v]);
        staging.put(dstOff + 14, bCache[v]);
        staging.put(dstOff + 15, aCache[v]);
        staging.putFloat(dstOff + 16, uCache[v]);
        staging.putFloat(dstOff + 20, vCache[v]);
        staging.putInt(dstOff + 24, overlay);
        staging.putShort(dstOff + 28, blockLight);
        staging.putShort(dstOff + 30, skyLight);
        staging.put(dstOff + 32, nxCache[v]);
        staging.put(dstOff + 33, nyCache[v]);
        staging.put(dstOff + 34, nzCache[v]);
        staging.put(dstOff + 35, (byte) 0);
        int writtenEnd = 36;
        if (writeIrisExt) {
            staging.putLong(dstOff + 36, 0L);
            staging.putFloat(dstOff + 44, midU);
            staging.putFloat(dstOff + 48, midV);
            staging.put(dstOff + 52, tanX);
            staging.put(dstOff + 53, tanY);
            staging.put(dstOff + 54, tanZ);
            staging.put(dstOff + 55, (byte) 127);
            writtenEnd = IRIS_ENTITY_VERTEX_BYTES;
        }
        if (vertexLayout.hasVelocity()) {
            int velOff = dstOff + vertexLayout.velocityOffset();
            staging.putFloat(velOff, 0.0F);
            staging.putFloat(velOff + 4, 0.0F);
            staging.putFloat(velOff + 8, 0.0F);
            writtenEnd = Math.max(writtenEnd, vertexLayout.velocityOffset() + IrisVertexLayout.VELOCITY_BYTES);
        }
        for (int b = writtenEnd; b < vertexStride; b++) {
            staging.put(dstOff + b, (byte) 0);
        }
    }

    private static int clampByte(float v) {
        return Math.clamp(Math.round(v * 255.0F), 0, 255);
    }

    private void ensureStaging(int neededBytes) {
        if (staging == null || staging.capacity() < neededBytes) {
            int previous = staging == null ? 0 : staging.capacity();
            int capacity = Math.max(neededBytes, Math.max(previous * 2, 1024 * vertexStride));
            ByteBuffer grown = ByteBuffer.allocateDirect(capacity).order(ByteOrder.LITTLE_ENDIAN);
            if (staging != null && totalQuads > 0) {
                int used = totalQuads * 4 * vertexStride;
                staging.position(0).limit(used);
                grown.put(staging);
            }
            staging = grown;
        }
    }

    /** 上传完成后释放 CPU 侧临时缓冲与缓存数组，供冻结尸体常驻显存 VBO 使用。 */
    void trimCpuCaches() {
        staging = null;
        cmdMetaStaging = null;
        xCache = new float[0];
        yCache = new float[0];
        zCache = new float[0];
        uCache = new float[0];
        vCache = new float[0];
        nxCache = new byte[0];
        nyCache = new byte[0];
        nzCache = new byte[0];
        rCache = new byte[0];
        gCache = new byte[0];
        bCache = new byte[0];
        aCache = new byte[0];
        lastTransformedBuffer = null;
    }

    @Override
    public void close() {
        if (vertexBuffer != null) {
            vertexBuffer.close();
            vertexBuffer = null;
        }
        staging = null;
        cmdMetaStaging = null;
        totalQuads = 0;
        frameTransform = null;
        invalidateCache();
    }
}
