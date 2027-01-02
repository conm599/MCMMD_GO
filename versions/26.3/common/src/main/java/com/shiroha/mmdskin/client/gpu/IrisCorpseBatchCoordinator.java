// 负责 Iris 光影模式下活动模型与静态冻结尸体的合批签名、分组上传与提交。
package com.shiroha.mmdskin.client.gpu;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.api.commands.CommandEncoder;
import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.textures.GpuSampler;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import com.shiroha.mmdskin.bridge.render.NativeDrawCommand;
import com.shiroha.mmdskin.bridge.render.NativeRenderDataPort;
import com.shiroha.mmdskin.compat.sr.SrMotionVectorBridge;
import com.shiroha.mmdskin.config.ConfigManager;
import org.joml.Matrix4f;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

final class IrisCorpseBatchCoordinator implements AutoCloseable {
    private final MmdIrisCompatBatch irisBatch = new MmdIrisCompatBatch();
    private final Map<Long, StaticIrisCorpse> staticIrisCorpses = new HashMap<>();
    private int lastActiveIrisRustDraws;
    private int lastActiveIrisJavaDraws;
    private ByteBuffer srVelocityStaging;
    private final Matrix4f srProjMatrix = new Matrix4f();
    private final Matrix4f srMvpScratch = new Matrix4f();

    Result prepareIrisBatch(NativeRenderDataPort nativeData,
                            CommandEncoder encoder,
                            List<MmdDrawUniformPacker.PreparedDraw> draws,
                            MmdDrawUniformPacker.FrameUniforms uniforms,
                            Matrix4f viewMatrix) {
        int staticIrisRustDraws = 0;
        int staticIrisJavaDraws = 0;
        int activeIrisRustDraws = 0;
        int activeIrisJavaDraws = 0;
        List<MmdDrawUniformPacker.PreparedDraw> irisDraws;
        List<MmdDrawUniformPacker.PreparedDraw> bypassDraws = List.of();

        int lod = ConfigManager.getIrisSamplingLod();
        boolean staticSkip = ConfigManager.isIrisStaticSkipEnabled();
        boolean motionVectorEnabled = ConfigManager.isIrisMotionVectorEnabled();
        irisBatch.setMotionVectorEnabled(motionVectorEnabled);
        if (motionVectorEnabled) {
            SrMotionVectorBridge.ensureInstalled();
        }
        int interval = lod <= 0 ? (staticSkip ? 2 : 1) : (lod + 1);
        // 不再做微面剔除（避免五官/薄饰品破洞），仅保留按 interval 的局部空间帧复用，
        // 且配合按模型批量 copyIrisQuadsBatch 实现零锁零破洞。
        float minAreaSq = 0.0F;
        // 物理已静止冻结的布娃娃尸体各自持有一份静态 56B Iris VBO（只在冻结/光照/LOD 变更时构建一次），
        // 之后每帧零 CPU 顶点转换/切线计算/上传，仍保留完整 3D 光影昼夜明暗与阴影。
        ArrayList<MmdDrawUniformPacker.PreparedDraw> activeIris = new ArrayList<>(draws.size());
        ArrayList<MmdDrawUniformPacker.PreparedDraw> frozenBypass = null;
        HashMap<Long, ArrayList<Integer>> staticGroups = null;
        for (int index = 0; index < draws.size(); index++) {
            MmdDrawUniformPacker.PreparedDraw draw = draws.get(index);
            long modelId = draw.request().model().modelInstanceId();
            if (draw.request().bypassIris()) {
                if (draw.guiContext() || draw.outline() || draw.mesh().gpuSkinning) {
                    if (frozenBypass == null) {
                        frozenBypass = new ArrayList<>();
                    }
                    frozenBypass.add(draw);
                } else {
                    if (staticGroups == null) {
                        staticGroups = new HashMap<>();
                    }
                    staticGroups.computeIfAbsent(modelId, ignored -> new ArrayList<>()).add(index);
                }
            } else {
                StaticIrisCorpse stale = staticIrisCorpses.remove(modelId);
                if (stale != null) {
                    stale.close();
                }
                activeIris.add(draw);
            }
        }
        ArrayList<MmdDrawUniformPacker.PreparedDraw> staticIrisDraws = null;
        if (staticGroups != null) {
            staticIrisDraws = new ArrayList<>();
            float[] matColor = new float[4];
            for (Map.Entry<Long, ArrayList<Integer>> group : staticGroups.entrySet()) {
                long modelId = group.getKey();
                ArrayList<Integer> indices = group.getValue();
                MmdDrawUniformPacker.PreparedDraw sample = draws.get(indices.get(0));
                GpuMesh mesh = sample.mesh();
                int packedLight = MmdDrawUniformPacker.boostPackedLight(
                        sample.request().snapshot().packedLight(), uniforms.modelEmission());
                StaticIrisCorpse entry = staticIrisCorpses.get(modelId);
                if (entry == null
                        || entry.vertexRevision != mesh.latestVertexRevision
                        || entry.commandRevision != mesh.commandRevision
                        || entry.indexCount != mesh.indexCount
                        || entry.lod != lod
                        || entry.packedLight != packedLight) {
                    if (entry == null) {
                        entry = new StaticIrisCorpse();
                        staticIrisCorpses.put(modelId, entry);
                    }
                    int maxCmdIndex = 0;
                    ArrayList<NativeDrawCommand> batchCmds = new ArrayList<>(indices.size());
                    for (int idx : indices) {
                        MmdDrawUniformPacker.PreparedDraw d = draws.get(idx);
                        maxCmdIndex = Math.max(maxCmdIndex, d.commandIndex());
                        batchCmds.add(d.command());
                    }
                    int[] starts = new int[maxCmdIndex + 1];
                    int[] counts = new int[maxCmdIndex + 1];
                    Arrays.fill(starts, -1);
                    int[] batchStarts = new int[batchCmds.size()];
                    int[] batchCounts = new int[batchCmds.size()];
                    entry.batch.setMotionVectorEnabled(motionVectorEnabled);
                    entry.batch.beginFrame(minAreaSq);
                    int batchStart = entry.batch.appendModelBatchNative(
                            nativeData, sample.request().model().nativeHandle(),
                            batchCmds, packedLight, batchStarts, batchCounts);
                    if (batchStart >= 0) {
                        for (int k = 0; k < indices.size(); k++) {
                            MmdDrawUniformPacker.PreparedDraw d = draws.get(indices.get(k));
                            if (batchStarts[k] >= 0 && batchCounts[k] > 0) {
                                starts[d.commandIndex()] = batchStarts[k];
                                counts[d.commandIndex()] = batchCounts[k];
                                staticIrisRustDraws++;
                            }
                        }
                    } else if (batchStart == -1) {
                        for (int idx : indices) {
                            MmdDrawUniformPacker.PreparedDraw d = draws.get(idx);
                            int startQuad = entry.batch.appendCommandNative(
                                    nativeData, d.request().model().nativeHandle(), d.command(), packedLight);
                            if (startQuad >= 0) {
                                staticIrisRustDraws++;
                            } else if (startQuad == -1 && d.mesh().indexStaging != null) {
                                d.mesh().ensureCpuVerticesUploaded(nativeData, encoder);
                                MmdDrawUniformPacker.materialColor(d.command().materialColor(), matColor);
                                startQuad = entry.batch.appendCommand(
                                        d.mesh().vertexStaging,
                                        d.mesh().indexStaging,
                                        d.mesh().nativeIndexType,
                                        d.command(),
                                        d.modelMatrix(),
                                        packedLight,
                                        matColor);
                                if (startQuad >= 0) {
                                    staticIrisJavaDraws++;
                                }
                            }
                            if (startQuad >= 0) {
                                starts[d.commandIndex()] = startQuad;
                                counts[d.commandIndex()] = entry.batch.writtenQuadCountFrom(startQuad);
                            }
                        }
                    }
                    if (entry.batch.hasQueuedQuads()) {
                        entry.batch.upload(encoder, viewMatrix);
                        entry.batch.storeCache(mesh.latestVertexRevision, starts, counts);
                        entry.batch.trimCpuCaches();
                        entry.vertexRevision = mesh.latestVertexRevision;
                        entry.commandRevision = mesh.commandRevision;
                        entry.indexCount = mesh.indexCount;
                        entry.lod = lod;
                        entry.packedLight = packedLight;
                    } else {
                        entry.close();
                        staticIrisCorpses.remove(modelId);
                        for (int idx : indices) {
                            closeTextureLease(draws.get(idx));
                        }
                        continue;
                    }
                }
                Matrix4f mv = new Matrix4f(viewMatrix).mul(sample.modelMatrix());
                GpuBufferSlice slice = RenderSystem.getDynamicUniforms().writeTransform(mv);
                entry.batch.setDrawTransforms(new GpuBufferSlice[]{slice});
                for (int idx : indices) {
                    MmdDrawUniformPacker.PreparedDraw d = draws.get(idx);
                    int start = entry.batch.cachedStartQuad(d.commandIndex());
                    int count = entry.batch.cachedQuadCount(d.commandIndex());
                    if (start >= 0 && count > 0) {
                        staticIrisDraws.add(d.withIrisRange(start, count));
                    } else {
                        closeTextureLease(d);
                    }
                }
            }
        }
        if (frozenBypass != null) {
            bypassDraws = frozenBypass;
        }
        if (!activeIris.isEmpty()) {
            long sig = computeIrisBatchSignature(activeIris, lod, Math.round(uniforms.modelEmission() * 1000.0F));
            if (irisBatch.shouldReuse(sig, interval)) {
                activeIrisRustDraws = lastActiveIrisRustDraws;
                activeIrisJavaDraws = lastActiveIrisJavaDraws;
                for (int index = 0; index < activeIris.size(); index++) {
                    int start = irisBatch.cachedStartQuad(index);
                    int count = irisBatch.cachedQuadCount(index);
                    if (start >= 0 && count > 0) {
                        activeIris.set(index, activeIris.get(index).withIrisRange(start, count));
                    }
                }
                irisBatch.setDrawTransforms(buildIrisDrawTransforms(activeIris, viewMatrix));
            } else {
                irisBatch.beginFrame(minAreaSq);
                int[] starts = new int[activeIris.size()];
                int[] counts = new int[activeIris.size()];
                Arrays.fill(starts, -1);
                float[] matColor = new float[4];
                HashMap<Long, ArrayList<Integer>> activeGroups = new HashMap<>();
                ArrayList<MmdDrawUniformPacker.PreparedDraw> ineligibleDraws = new ArrayList<>();
                ArrayList<MmdDrawUniformPacker.PreparedDraw> eligibleIris = new ArrayList<>(activeIris.size());
                for (int index = 0; index < activeIris.size(); index++) {
                    MmdDrawUniformPacker.PreparedDraw draw = activeIris.get(index);
                    if (draw.guiContext() || draw.outline() || draw.mesh().gpuSkinning) {
                        ineligibleDraws.add(draw);
                        continue;
                    }
                    int eligibleIndex = eligibleIris.size();
                    eligibleIris.add(draw);
                    long modelId = draw.request().model().modelInstanceId();
                    activeGroups.computeIfAbsent(modelId, ignored -> new ArrayList<>()).add(eligibleIndex);
                }
                if (!ineligibleDraws.isEmpty()) {
                    activeIris = eligibleIris;
                    ArrayList<MmdDrawUniformPacker.PreparedDraw> mergedBypass =
                            new ArrayList<>(bypassDraws.size() + ineligibleDraws.size());
                    mergedBypass.addAll(bypassDraws);
                    mergedBypass.addAll(ineligibleDraws);
                    bypassDraws = mergedBypass;
                }
                for (ArrayList<Integer> group : activeGroups.values()) {
                    MmdDrawUniformPacker.PreparedDraw sample = activeIris.get(group.get(0));
                    long nativeHandle = sample.request().model().nativeHandle();
                    int packedLight = MmdDrawUniformPacker.boostPackedLight(
                            sample.request().snapshot().packedLight(), uniforms.modelEmission());
                    ArrayList<NativeDrawCommand> batchCmds = new ArrayList<>(group.size());
                    for (int idx : group) {
                        batchCmds.add(activeIris.get(idx).command());
                    }
                    int[] batchStarts = new int[group.size()];
                    int[] batchCounts = new int[group.size()];
                    int batchStart = irisBatch.appendModelBatchNative(
                            nativeData, nativeHandle, batchCmds, packedLight, batchStarts, batchCounts);
                    if (batchStart >= 0) {
                        for (int k = 0; k < group.size(); k++) {
                            int idx = group.get(k);
                            if (batchStarts[k] >= 0 && batchCounts[k] > 0) {
                                starts[idx] = batchStarts[k];
                                counts[idx] = batchCounts[k];
                                activeIris.set(idx, activeIris.get(idx).withIrisRange(batchStarts[k], batchCounts[k]));
                                activeIrisRustDraws++;
                            }
                        }
                    } else if (batchStart == -1) {
                        for (int idx : group) {
                            MmdDrawUniformPacker.PreparedDraw draw = activeIris.get(idx);
                            int startQuad = irisBatch.appendCommandNative(
                                    nativeData,
                                    nativeHandle,
                                    draw.command(),
                                    packedLight);
                            if (startQuad >= 0) {
                                activeIrisRustDraws++;
                            } else if (startQuad == -1 && draw.mesh().indexStaging != null) {
                                draw.mesh().ensureCpuVerticesUploaded(nativeData, encoder);
                                MmdDrawUniformPacker.materialColor(draw.command().materialColor(), matColor);
                                startQuad = irisBatch.appendCommand(
                                        draw.mesh().vertexStaging,
                                        draw.mesh().indexStaging,
                                        draw.mesh().nativeIndexType,
                                        draw.command(),
                                        draw.modelMatrix(),
                                        packedLight,
                                        matColor);
                                if (startQuad >= 0) {
                                    activeIrisJavaDraws++;
                                }
                            }
                            if (startQuad >= 0) {
                                int count = irisBatch.writtenQuadCountFrom(startQuad);
                                starts[idx] = startQuad;
                                counts[idx] = count;
                                activeIris.set(idx, draw.withIrisRange(startQuad, count));
                            }
                        }
                    }
                }
                if (irisBatch.hasQueuedQuads()) {
                    irisBatch.upload(encoder, viewMatrix);
                    irisBatch.setDrawTransforms(buildIrisDrawTransforms(activeIris, viewMatrix));
                    irisBatch.storeCache(sig, starts, counts);
                } else {
                    activeIrisRustDraws = 0;
                    activeIrisJavaDraws = 0;
                    irisBatch.invalidateCache();
                    ArrayList<MmdDrawUniformPacker.PreparedDraw> merged =
                            new ArrayList<>(activeIris.size() + bypassDraws.size());
                    merged.addAll(activeIris);
                    merged.addAll(bypassDraws);
                    activeIris.clear();
                    bypassDraws = merged;
                }
                lastActiveIrisRustDraws = activeIrisRustDraws;
                lastActiveIrisJavaDraws = activeIrisJavaDraws;
            }
        } else {
            lastActiveIrisRustDraws = 0;
            lastActiveIrisJavaDraws = 0;
            irisBatch.invalidateCache();
        }
        if (staticIrisDraws != null && !staticIrisDraws.isEmpty()) {
            ArrayList<MmdDrawUniformPacker.PreparedDraw> combined =
                    new ArrayList<>(activeIris.size() + staticIrisDraws.size());
            // activeIris 必须保持在前段（0..activeIris.size()-1），与 irisBatch.drawTransforms 下标严格对应。
            combined.addAll(activeIris);
            combined.addAll(staticIrisDraws);
            irisDraws = combined;
        } else {
            irisDraws = activeIris;
        }
        boolean irisMode = !irisDraws.isEmpty();
        if (motionVectorEnabled && SrMotionVectorBridge.isRecentlyActive() && !activeIris.isEmpty()) {
            captureSrVelocitySnapshots(nativeData, activeIris, viewMatrix);
        }
        return new Result(
                irisDraws,
                bypassDraws,
                irisMode,
                activeIrisRustDraws + staticIrisRustDraws,
                activeIrisJavaDraws + staticIrisJavaDraws);
    }

    private void captureSrVelocitySnapshots(
            NativeRenderDataPort nativeData,
            List<MmdDrawUniformPacker.PreparedDraw> activeIris,
            Matrix4f viewMatrix) {
        if (!SrMotionVectorBridge.captureProjectionMatrix(srProjMatrix)) {
            return;
        }
        boolean reversedZ = SrVelocityOverlayRenderer.isReversedZProjection(srProjMatrix);
        SrVelocityFrameQueue queue = SrVelocityFrameQueue.shared();
        queue.beginFrame();
        java.util.HashSet<Long> seenModels = new java.util.HashSet<>(activeIris.size());
        for (int i = 0; i < activeIris.size(); i++) {
            MmdDrawUniformPacker.PreparedDraw draw = activeIris.get(i);
            long modelId = draw.request().model().modelInstanceId();
            if (!seenModels.add(modelId)) {
                continue;
            }
            GpuMesh mesh = draw.mesh();
            if (mesh == null || mesh.gpuSkinning || mesh.indexStaging == null || mesh.indexCount <= 0) {
                continue;
            }
            int vertBytes = mesh.latestVertexBytes;
            if (vertBytes < SrVelocityFrameQueue.CPU_VERTEX_STRIDE) {
                continue;
            }
            if (srVelocityStaging == null || srVelocityStaging.capacity() < vertBytes) {
                srVelocityStaging = ByteBuffer.allocateDirect(Math.max(vertBytes, 4096))
                        .order(ByteOrder.LITTLE_ENDIAN);
            }
            srVelocityStaging.clear().limit(vertBytes);
            int copied = nativeData.copyFrameVertices(draw.request().model().nativeHandle(), srVelocityStaging);
            if (copied != vertBytes) {
                continue;
            }
            srProjMatrix.mul(viewMatrix, srMvpScratch).mul(draw.modelMatrix());
            int vertexCount = vertBytes / SrVelocityFrameQueue.CPU_VERTEX_STRIDE;
            queue.submitModel(
                    modelId,
                    mesh.latestVertexRevision,
                    srMvpScratch,
                    srVelocityStaging,
                    vertexCount,
                    mesh.indexStaging,
                    mesh.indexCount,
                    mesh.nativeIndexType == NativeRenderDataPort.IndexType.SHORT,
                    reversedZ);
        }
    }

    void submitDraw(RenderPass pass,
                    MmdDrawUniformPacker.PreparedDraw draw,
                    int slot,
                    GpuTextureView view,
                    GpuSampler boundSampler,
                    MmdGpuDrawDevice.SubmitState submitState) {
        if (draw.request().bypassIris()) {
            StaticIrisCorpse entry = staticIrisCorpses.get(draw.request().model().modelInstanceId());
            if (entry != null) {
                entry.batch.submit(pass, draw.pipeline(), draw.transparent(),
                        0, draw.irisStartQuad(), draw.irisQuadCount(), view, boundSampler, submitState);
            }
            return;
        }
        irisBatch.submit(pass, draw.pipeline(), draw.transparent(),
                slot, draw.irisStartQuad(), draw.irisQuadCount(), view, boundSampler, submitState);
    }

    void releaseModel(long modelInstanceId) {
        StaticIrisCorpse stale = staticIrisCorpses.remove(modelInstanceId);
        if (stale != null) {
            stale.close();
        }
    }

    void clearStaticIrisCorpses() {
        if (staticIrisCorpses.isEmpty()) {
            return;
        }
        staticIrisCorpses.values().forEach(StaticIrisCorpse::close);
        staticIrisCorpses.clear();
    }

    void resetActiveCounters() {
        lastActiveIrisRustDraws = 0;
        lastActiveIrisJavaDraws = 0;
    }

    @Override
    public void close() {
        clearStaticIrisCorpses();
        irisBatch.close();
        srVelocityStaging = null;
    }

    private static GpuBufferSlice[] buildIrisDrawTransforms(
            List<MmdDrawUniformPacker.PreparedDraw> draws, Matrix4f viewMatrix) {
        int size = draws.size();
        GpuBufferSlice[] slices = new GpuBufferSlice[size];
        // 同一个模型实例的多个材质共用 1 个 DynamicTransforms 槽位
        HashMap<Long, GpuBufferSlice> byModel = new HashMap<>();
        Matrix4f mv;
        for (int i = 0; i < size; i++) {
            MmdDrawUniformPacker.PreparedDraw d = draws.get(i);
            if (d.irisQuadCount() <= 0) {
                continue;
            }
            long modelId = d.request().model().modelInstanceId();
            GpuBufferSlice slice = byModel.get(modelId);
            if (slice == null) {
                // 必须每个模型新建 Matrix4f：DynamicGpuDataStorageMapped 会缓存 lastData 引用并用 equals 去重，
                // 复用同一个可变 Matrix4f 会导致后续模型（如布娃娃尸体）误命中上一个模型（活体玩家）的矩阵槽位。
                mv = new Matrix4f(viewMatrix).mul(d.modelMatrix());
                slice = RenderSystem.getDynamicUniforms().writeTransform(mv);
                byModel.put(modelId, slice);
            }
            slices[i] = slice;
        }
        return slices;
    }

    static long computeIrisBatchSignatureFromInputs(List<IrisSignatureInput> inputs, int lod, int emissionQuantized) {
        long sig = mixIrisSignatureBase(lod, emissionQuantized, inputs.size());
        for (int i = 0; i < inputs.size(); i++) {
            IrisSignatureInput in = inputs.get(i);
            sig = mixIrisSignatureEntry(
                    sig,
                    in.modelInstanceId(),
                    in.firstIndex(),
                    in.indexCount(),
                    in.gpuSkinning(),
                    in.materialRevision(),
                    in.packedLight());
        }
        return sig;
    }

    private static long mixIrisSignatureBase(int lod, int emissionQuantized, int drawCount) {
        long sig = 1469598103934665603L ^ lod;
        sig = sig * 1099511628211L + emissionQuantized;
        sig = sig * 1099511628211L + drawCount;
        return sig;
    }

    private static long mixIrisSignatureEntry(long sig, long modelInstanceId, int firstIndex, int indexCount,
                                              boolean gpuSkinning, long materialRevision, int packedLight) {
        sig = sig * 1099511628211L + modelInstanceId;
        sig = sig * 1099511628211L + firstIndex;
        sig = sig * 1099511628211L + indexCount;
        sig = sig * 1099511628211L + (gpuSkinning ? 1 : 0);
        sig = sig * 1099511628211L + materialRevision;
        sig = sig * 1099511628211L + packedLight;
        return sig;
    }

    static long computeIrisBatchSignature(List<MmdDrawUniformPacker.PreparedDraw> draws,
                                          int lod, int emissionQuantized) {
        long sig = mixIrisSignatureBase(lod, emissionQuantized, draws.size());
        for (int i = 0; i < draws.size(); i++) {
            MmdDrawUniformPacker.PreparedDraw d = draws.get(i);
            // 注意：严禁加入 vertexRevision 或 poseRevision，否则会破坏隔帧复用 LOD。
            sig = mixIrisSignatureEntry(
                    sig,
                    d.request().model().modelInstanceId(),
                    d.command().firstIndex(),
                    d.command().indexCount(),
                    d.mesh().gpuSkinning,
                    d.mesh().commandRevision,
                    d.request().snapshot().packedLight());
        }
        return sig;
    }

    private static void closeTextureLease(MmdDrawUniformPacker.PreparedDraw draw) {
        if (draw != null && draw.textureLease() != null) {
            draw.textureLease().close();
        }
    }

    record Result(
            List<MmdDrawUniformPacker.PreparedDraw> irisDraws,
            List<MmdDrawUniformPacker.PreparedDraw> bypassDraws,
            boolean irisMode,
            int totalIrisRustDraws,
            int totalIrisJavaDraws) {
    }

    static final class StaticIrisCorpse implements AutoCloseable {
        final MmdIrisCompatBatch batch = new MmdIrisCompatBatch();
        long vertexRevision = Long.MIN_VALUE;
        long commandRevision = Long.MIN_VALUE;
        int indexCount = -1;
        int lod = -1;
        int packedLight = -1;

        @Override
        public void close() {
            batch.close();
        }
    }

    record IrisSignatureInput(
            long modelInstanceId,
            int firstIndex,
            int indexCount,
            boolean gpuSkinning,
            long materialRevision,
            int packedLight) {
    }
}
