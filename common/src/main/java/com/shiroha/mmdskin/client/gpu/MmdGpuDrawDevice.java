// 负责把帧绘制请求批量准备并提交到 Minecraft 26.3 RenderPass。
package com.shiroha.mmdskin.client.gpu;

import com.mojang.blaze3d.buffers.Std140Builder;
import com.mojang.blaze3d.pipeline.RenderPipeline;
import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.platform.NativeImage;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.GpuFormat;
import com.mojang.blaze3d.buffers.GpuBuffer;
import com.mojang.blaze3d.systems.CommandEncoder;
import com.mojang.blaze3d.systems.RenderPass;
import com.mojang.blaze3d.systems.RenderPassDescriptor;
import com.mojang.blaze3d.pipeline.CompiledRenderPipeline;
import com.mojang.blaze3d.IndexType;
import com.mojang.blaze3d.textures.AddressMode;
import com.mojang.blaze3d.textures.FilterMode;
import com.mojang.blaze3d.textures.GpuSampler;
import com.mojang.blaze3d.textures.GpuTexture;
import com.mojang.blaze3d.textures.GpuTextureView;
import com.shiroha.mmdskin.bridge.render.NativeDrawCommand;
import com.shiroha.mmdskin.bridge.render.NativeRenderDataPort;
import com.shiroha.mmdskin.client.draw.MmdDrawDevice;
import com.shiroha.mmdskin.client.draw.MmdDrawRequest;
import com.shiroha.mmdskin.client.draw.PipelineVariant;
import com.shiroha.mmdskin.client.frame.MmdRenderSnapshot;
import com.shiroha.mmdskin.client.metrics.ModelGpuMetricsPort;
import com.shiroha.mmdskin.client.model.MmdModelInstance;
import com.shiroha.mmdskin.client.texture.MinecraftTextureResource;
import com.shiroha.mmdskin.client.texture.TextureKey;
import com.shiroha.mmdskin.client.texture.TextureLease;
import com.shiroha.mmdskin.client.texture.TextureRepository;
import com.shiroha.mmdskin.compat.iris.IrisCompatibility;
import com.shiroha.mmdskin.config.ConfigManager;
import net.minecraft.client.Minecraft;
import net.minecraft.util.Mth;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.joml.Matrix4f;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

public final class MmdGpuDrawDevice implements MmdDrawDevice, ModelGpuMetricsPort, AutoCloseable {
    private static final Logger LOGGER = LogManager.getLogger();
    private static final Matrix4f IDENTITY_MATRIX = new Matrix4f();
    private static final Comparator<PreparedDraw> DRAW_ORDER = (a, b) -> compareDrawOrder(
            a.transparent(), a.distanceSquared(), a.outline(), a.pipeline(), a.mesh().gpuSkinning,
            a.mesh().meshId, a.textureViewKey(), a.sequence(),
            b.transparent(), b.distanceSquared(), b.outline(), b.pipeline(), b.mesh().gpuSkinning,
            b.mesh().meshId, b.textureViewKey(), b.sequence());
    static final Comparator<DrawOrderKey> DRAW_ORDER_COMPARATOR = (a, b) -> compareDrawOrder(
            a.transparent(), a.distanceSquared(), a.outline(), a.pipeline(), a.gpuSkinning(),
            a.vertexBufferKey(), a.textureViewKey(), a.sequence(),
            b.transparent(), b.distanceSquared(), b.outline(), b.pipeline(), b.gpuSkinning(),
            b.vertexBufferKey(), b.textureViewKey(), b.sequence());
    /**
     * MMD 自有 uniform 块（std140）字节数。成员顺序必须与 MmdUniforms uniform block 一致：
     * mat4 MmdModelMat / mat4 MmdViewMat / vec4 MmdMaterialColor / vec4 MmdColorModulator /
     * float MmdAlpha / float MmdLightFactor / float MmdOutlineWidth / float MmdEmission /
     * int MmdToonLevels / float MmdRimPower / float MmdRimIntensity /
     * float MmdSpecularPower / float MmdSpecularIntensity /
     * float MmdFogFactor / float MmdMinAlpha /
     * vec3 MmdOutlineColor / vec3 MmdToonShadowColor / vec4 MmdToonLightDir。
     *
     * <p>std140 自然对齐后的成员偏移为 0/64/128/144/160/164/168/172/176/180/184/188/192/196/200/208/224/240，
     * 块大小为 256 字节（恰好落在单次 256B UBO 对齐槽内，零额外显存开销）。
     */
    static final int UNIFORM_BLOCK_BYTES = 256;
    /** 单个 draw command 的骨骼调色板槽位大小：48 个 mat4。 */
    private static final int BONE_SLOT_BYTES = MmdRenderPipelines.MAX_PALETTE_BONES * 16 * Float.BYTES;

    /**
     * UBO 槽位的**步长**（不是内容大小）。内容固定 240 字节，但槽位偏移必须按设备的
     * {@code minUniformBufferOffsetAlignment} 对齐——vanilla 的
     * {@code DynamicGpuDataStorageMapped} 就是这么取整的（内容 240、步长 256）。
     * 步长不对齐时第 2 个 draw 之后的偏移不是对齐倍数，同帧多个模型的材质参数会串台。
     */
    private int uniformStride;

    private final NativeRenderDataPort nativeData;
    private final TextureRepository textures;
    private final Map<Long, GpuMesh> meshes = new HashMap<>();
    private final Map<GpuTexture, GpuTextureView> textureViews = new IdentityHashMap<>();
    private final Map<GpuTextureView, Long> textureViewIds = new IdentityHashMap<>();
    private long nextMeshId = 1L;
    private long nextTextureViewId = 1L;
    private final MmdIrisCompatBatch irisBatch = new MmdIrisCompatBatch();
    private final Map<Long, StaticIrisCorpse> staticIrisCorpses = new HashMap<>();
    private final SubmitState submitState = new SubmitState();
    private GpuTexture whiteTexture;
    private GpuSampler sampler;
    private GpuBuffer uniformBuffer;
    private ByteBuffer uniformStaging;
    private ByteBuffer sharedVertexUploadStaging;
    private GpuTexture preTranslucentDepth;
    private GpuTextureView preTranslucentDepthView;
    private GpuFormat preTranslucentDepthFormat;
    private int preTranslucentDepthWidth;
    private int preTranslucentDepthHeight;
    private boolean preTranslucentDepthValid;
    private volatile boolean lastWorldFrameHadBypassDraws;
    private long uploadedVertexBytes;
    private long uploadCount;
    private volatile int lastFrameGpuSkinningDraws;
    private volatile int lastFrameCpuSkinningDraws;
    private int lastActiveIrisRustDraws;
    private int lastActiveIrisJavaDraws;
    private volatile int lastFrameIrisRustDraws;
    private volatile int lastFrameIrisJavaDraws;
    private boolean closed;

    public MmdGpuDrawDevice(NativeRenderDataPort nativeData, TextureRepository textures) {
        this.nativeData = java.util.Objects.requireNonNull(nativeData, "nativeData");
        this.textures = textures;
    }

    @Override
    public void draw(List<MmdDrawRequest> orderedRequests) {
        RenderSystem.assertOnRenderThread();
        if (closed || orderedRequests.isEmpty() || !MmdRenderPipelines.isReady()) {
            return;
        }

        // 先校验渲染目标再录制任何 GPU 上传命令，避免目标无效时早退留下未提交的 encoder 命令或前进 GpuMesh revision。
        // 26.2 在 PictureInPictureRenderer.prepare 期间通过 outputColorTextureOverride / outputDepthTextureOverride 绑定离屏 PiP 目标。
        GpuTextureView color = RenderSystem.outputColorTextureOverride;
        boolean isTargetOverride = color != null;
        GpuTextureView depth;
        if (isTargetOverride) {
            depth = RenderSystem.outputDepthTextureOverride;
        } else {
            RenderTarget target = Minecraft.getInstance().gameRenderer.mainRenderTarget();
            color = target.getColorTextureView();
            depth = target.useDepth ? target.getDepthTextureView() : null;
        }
        if (color == null || color.isClosed() || depth == null || depth.isClosed()) {
            return;
        }

        CommandEncoder encoder = RenderSystem.getDevice().createCommandEncoder();
        GpuTexture fallback = whiteTexture(encoder);
        FrameUniforms uniforms = FrameUniforms.capture();
        boolean irisMode = !isTargetOverride
                && IrisCompatibility.isShaderPackActive()
                && ConfigManager.isIrisShaderEntityCompatEnabled();
        List<PreparedDraw> draws = prepare(orderedRequests, encoder, fallback, uniforms, isTargetOverride, irisMode);
        if (draws.isEmpty()) {
            encoder.submit();
            return;
        }
        draws.sort(DRAW_ORDER);
        purgeTextureViews();

        // 26.3 的 uniform 全部通过 uniform buffer 绑定，必须在打开 Render Pass 之前写完。
        //
        // 全局视图矩阵（原 vanilla DynamicTransforms 块里的 ModelViewMat）直接写进我们自己的
        // MmdUniforms 块，不再走 RenderSystem.getDynamicUniforms().writeTransform(...)：
        // vanilla 的动态变换槽位是"每帧预算"，我们每帧多占一个槽位就会把 DynamicGpuData
        // 的 per-frame 容量打爆，vanilla 会在帧内重建 transform UBO 的 ring buffer，
        // 被换下来的旧 ring buffer 会在下一次 endFrame() 时被无 fence 等待地 close()，
        // 而引用它的 GPU 命令还在飞行中 —— 于是 Vulkan 层 use-after-free，进程原生崩溃
        // （没有 Java 崩溃报告）。
        Matrix4f viewMatrix = RenderSystem.getModelViewMatrixCopy();
        int gpuDraws = 0;
        int cpuDraws = 0;
        for (int i = 0; i < draws.size(); i++) {
            if (draws.get(i).mesh().gpuSkinning) {
                gpuDraws++;
            } else {
                cpuDraws++;
            }
        }
        lastFrameGpuSkinningDraws = gpuDraws;
        lastFrameCpuSkinningDraws = cpuDraws;
        int staticIrisRustDraws = 0;
        int staticIrisJavaDraws = 0;
        int activeIrisRustDraws = 0;
        int activeIrisJavaDraws = 0;
        List<PreparedDraw> irisDraws = draws;
        List<PreparedDraw> bypassDraws = List.of();
        if (irisMode) {
            int lod = ConfigManager.getIrisSamplingLod();
            boolean staticSkip = ConfigManager.isIrisStaticSkipEnabled();
            int interval = lod <= 0 ? (staticSkip ? 2 : 1) : (lod + 1);
            float minAreaSq = 0.0F;
            // 物理已静止冻结的布娃娃尸体各自持有一份静态 56B Iris VBO，之后每帧零 CPU 转换与上传。
            ArrayList<PreparedDraw> activeIris = new ArrayList<>(draws.size());
            ArrayList<PreparedDraw> frozenBypass = null;
            HashMap<Long, ArrayList<Integer>> staticGroups = null;
            for (int index = 0; index < draws.size(); index++) {
                PreparedDraw draw = draws.get(index);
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
            ArrayList<PreparedDraw> staticIrisDraws = null;
            if (staticGroups != null) {
                staticIrisDraws = new ArrayList<>();
                float[] matColor = new float[4];
                for (Map.Entry<Long, ArrayList<Integer>> group : staticGroups.entrySet()) {
                    long modelId = group.getKey();
                    ArrayList<Integer> indices = group.getValue();
                    PreparedDraw sample = draws.get(indices.get(0));
                    GpuMesh mesh = sample.mesh();
                    int packedLight = boostPackedLight(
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
                            PreparedDraw d = draws.get(idx);
                            maxCmdIndex = Math.max(maxCmdIndex, d.commandIndex());
                            batchCmds.add(d.command());
                        }
                        int[] starts = new int[maxCmdIndex + 1];
                        int[] counts = new int[maxCmdIndex + 1];
                        java.util.Arrays.fill(starts, -1);
                        int[] batchStarts = new int[batchCmds.size()];
                        int[] batchCounts = new int[batchCmds.size()];
                        entry.batch.beginFrame(minAreaSq);
                        int batchStart = entry.batch.appendModelBatchNative(
                                nativeData, sample.request().model().nativeHandle(),
                                batchCmds, packedLight, batchStarts, batchCounts);
                        if (batchStart >= 0) {
                            for (int k = 0; k < indices.size(); k++) {
                                PreparedDraw d = draws.get(indices.get(k));
                                if (batchStarts[k] >= 0 && batchCounts[k] > 0) {
                                    starts[d.commandIndex()] = batchStarts[k];
                                    counts[d.commandIndex()] = batchCounts[k];
                                    staticIrisRustDraws++;
                                }
                            }
                        } else if (batchStart == -1) {
                            for (int idx : indices) {
                                PreparedDraw d = draws.get(idx);
                                int startQuad = entry.batch.appendCommandNative(
                                        nativeData, d.request().model().nativeHandle(), d.command(), packedLight);
                                if (startQuad >= 0) {
                                    staticIrisRustDraws++;
                                } else if (startQuad == -1 && d.mesh().indexStaging != null) {
                                    d.mesh().ensureCpuVerticesUploaded(nativeData, encoder);
                                    materialColor(d.command().materialColor(), matColor);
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
                    com.mojang.blaze3d.buffers.GpuBufferSlice slice =
                            RenderSystem.getDynamicUniforms().writeTransform(mv);
                    entry.batch.setDrawTransforms(new com.mojang.blaze3d.buffers.GpuBufferSlice[]{slice});
                    for (int idx : indices) {
                        PreparedDraw d = draws.get(idx);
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
                    java.util.Arrays.fill(starts, -1);
                    float[] matColor = new float[4];
                    HashMap<Long, ArrayList<Integer>> activeGroups = new HashMap<>();
                    for (int index = 0; index < activeIris.size(); index++) {
                        PreparedDraw draw = activeIris.get(index);
                        if (draw.guiContext() || draw.outline() || draw.mesh().gpuSkinning) {
                            continue;
                        }
                        long modelId = draw.request().model().modelInstanceId();
                        activeGroups.computeIfAbsent(modelId, ignored -> new ArrayList<>()).add(index);
                    }
                    for (ArrayList<Integer> group : activeGroups.values()) {
                        PreparedDraw sample = activeIris.get(group.get(0));
                        long nativeHandle = sample.request().model().nativeHandle();
                        int packedLight = boostPackedLight(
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
                                PreparedDraw draw = activeIris.get(idx);
                                int startQuad = irisBatch.appendCommandNative(
                                        nativeData,
                                        nativeHandle,
                                        draw.command(),
                                        packedLight);
                                if (startQuad >= 0) {
                                    activeIrisRustDraws++;
                                } else if (startQuad == -1 && draw.mesh().indexStaging != null) {
                                    draw.mesh().ensureCpuVerticesUploaded(nativeData, encoder);
                                    materialColor(draw.command().materialColor(), matColor);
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
                        ArrayList<PreparedDraw> merged = new ArrayList<>(activeIris.size() + bypassDraws.size());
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
                ArrayList<PreparedDraw> combined = new ArrayList<>(activeIris.size() + staticIrisDraws.size());
                combined.addAll(activeIris);
                combined.addAll(staticIrisDraws);
                irisDraws = combined;
            } else {
                irisDraws = activeIris;
            }
            if (irisDraws.isEmpty()) {
                irisMode = false;
            }
            if (!bypassDraws.isEmpty()) {
                for (int i = 0; i < bypassDraws.size(); i++) {
                    GpuMesh bypassMesh = bypassDraws.get(i).mesh();
                    if (!bypassMesh.gpuSkinning) {
                        bypassMesh.ensureCpuVerticesUploaded(nativeData, encoder);
                    }
                }
                writeDrawUniforms(encoder, bypassDraws, uniforms, viewMatrix);
            }
        } else {
            clearStaticIrisCorpses();
            writeDrawUniforms(encoder, draws, uniforms, viewMatrix);
            irisDraws = List.of();
            bypassDraws = draws;
        }
        if (!irisMode) {
            lastActiveIrisRustDraws = 0;
            lastActiveIrisJavaDraws = 0;
            lastFrameIrisRustDraws = 0;
            lastFrameIrisJavaDraws = 0;
        } else {
            lastFrameIrisRustDraws = activeIrisRustDraws + staticIrisRustDraws;
            lastFrameIrisJavaDraws = activeIrisJavaDraws + staticIrisJavaDraws;
        }
        if (!isTargetOverride) {
            lastWorldFrameHadBypassDraws = !bypassDraws.isEmpty();
        }

        // 与 vanilla 主 pass 完全一致地用 6 参重载建 pass：
        //   createRenderPass(label, colorView, Optional.empty(), depthView, OptionalDouble.empty())
        // 原版主 pass（LevelRenderer.lambda$addMainPass$0）就是这么建的，
        // 走 RenderPassDescriptor 构建器会与原版在深度附件的处理上产生差异，
        // 表现为 MMD 模型无视地形遮挡、直接盖在方块上。
        // 在 Iris 光影激活且推迟到 renderLevel RETURN 绘制时，优先使用画水前快照的纯固体深度缓冲，
        // 既保留固体方块遮挡，又避免水面深度把水下角色身体裁掉。
        GpuTextureView passDepth = resolveWorldPassDepth(depth, isTargetOverride);
        GpuTextureView fallbackView = textureView(fallback);
        GpuSampler boundSampler = sampler();
        try (RenderPass pass = encoder.createRenderPass(
                () -> isTargetOverride ? "MMD inventory PiP pass" : "MMD entity pass",
                color,
                java.util.Optional.empty(),
                passDepth,
                java.util.OptionalDouble.empty())) {
            submitState.reset();
            RenderSystem.bindDefaultUniforms(pass);
            if (irisMode) {
                for (int index = 0; index < irisDraws.size(); index++) {
                    submit(pass, irisDraws.get(index), index, fallbackView, boundSampler, true);
                }
            }
            for (int index = 0; index < bypassDraws.size(); index++) {
                submit(pass, bypassDraws.get(index), index, fallbackView, boundSampler, false);
            }
        } finally {
            // 26.3 的 CommandEncoder 是"记录式"的：不调用 submit()，这一帧录进去的
            // 顶点/骨骼/uniform 上传和整个 RenderPass 都不会真正下发到 GPU。
            // 26.3 移植时漏了这一句 → MMD 模型完全不渲染。
            encoder.submit();
            closeTextureLeases(draws);
            if (!isTargetOverride) {
                preTranslucentDepthValid = false;
            }
        }
    }

    /**
     * 在 Iris 绘制半透明水体之前（{@code RenderTargets.copyPreTranslucentDepth} 入口），
     * 将主渲染目标的纯固体深度缓冲快照到独立纹理，供帧末绘制未走 Iris 管线的 MMD 模型使用，
     * 避免水面深度把水下角色身体裁掉。
     */
    public void snapshotPreTranslucentDepth() {
        RenderSystem.assertOnRenderThread();
        if (closed || !IrisCompatibility.isShaderPackActive() || IrisCompatibility.isShadowPass()) {
            preTranslucentDepthValid = false;
            return;
        }
        // 开启 Iris 实体兼容且上一世界帧不存在绕过绘制时，模型在画水前已直接提交进主缓冲，
        // 无需每帧额外执行一次全屏深度拷贝与独立 CommandEncoder.submit()。
        if (ConfigManager.isIrisShaderEntityCompatEnabled() && !lastWorldFrameHadBypassDraws) {
            preTranslucentDepthValid = false;
            return;
        }
        Minecraft minecraft = Minecraft.getInstance();
        if (minecraft == null || minecraft.gameRenderer == null) {
            return;
        }
        RenderTarget target = minecraft.gameRenderer.mainRenderTarget();
        if (target == null || !target.useDepth) {
            return;
        }
        GpuTexture src = target.getDepthTexture();
        if (src == null || src.isClosed()
                || (src.usage() & GpuTexture.USAGE_COPY_SRC) == 0
                || !src.getFormat().hasDepthAspect()) {
            return;
        }
        int width = src.getWidth(0);
        int height = src.getHeight(0);
        GpuFormat format = src.getFormat();
        if (width <= 0 || height <= 0) {
            return;
        }
        ensurePreTranslucentDepth(width, height, format);
        if (preTranslucentDepth == null || preTranslucentDepth.isClosed()) {
            return;
        }
        CommandEncoder encoder = RenderSystem.getDevice().createCommandEncoder();
        try {
            encoder.copyTextureToTexture(src, preTranslucentDepth, 0, 0, 0, 0, 0, width, height);
            preTranslucentDepthValid = true;
        } finally {
            encoder.submit();
        }
    }

    private void ensurePreTranslucentDepth(int width, int height, GpuFormat format) {
        if (preTranslucentDepth != null && !preTranslucentDepth.isClosed()
                && preTranslucentDepthView != null && !preTranslucentDepthView.isClosed()
                && preTranslucentDepthWidth == width
                && preTranslucentDepthHeight == height
                && preTranslucentDepthFormat == format) {
            return;
        }
        releasePreTranslucentDepth();
        preTranslucentDepth = RenderSystem.getDevice().createTexture(
                () -> "MMD pre-translucent depth",
                GpuTexture.USAGE_COPY_DST | GpuTexture.USAGE_RENDER_ATTACHMENT,
                format, width, height, 1, 1);
        preTranslucentDepthView = RenderSystem.getDevice().createTextureView(preTranslucentDepth);
        preTranslucentDepthWidth = width;
        preTranslucentDepthHeight = height;
        preTranslucentDepthFormat = format;
    }

    private void releasePreTranslucentDepth() {
        preTranslucentDepthValid = false;
        if (preTranslucentDepthView != null) {
            preTranslucentDepthView.close();
            preTranslucentDepthView = null;
        }
        if (preTranslucentDepth != null) {
            preTranslucentDepth.close();
            preTranslucentDepth = null;
        }
        preTranslucentDepthFormat = null;
        preTranslucentDepthWidth = 0;
        preTranslucentDepthHeight = 0;
    }

    private GpuTextureView resolveWorldPassDepth(GpuTextureView fallbackDepth, boolean isTargetOverride) {
        if (isTargetOverride) {
            return fallbackDepth;
        }
        if (!IrisCompatibility.isShaderPackActive()) {
            if (preTranslucentDepth != null) {
                releasePreTranslucentDepth();
            }
            return fallbackDepth;
        }
        if (preTranslucentDepthValid
                && preTranslucentDepth != null && !preTranslucentDepth.isClosed()
                && preTranslucentDepthView != null && !preTranslucentDepthView.isClosed()
                && fallbackDepth != null && !fallbackDepth.isClosed()) {
            GpuTexture mainDepth = fallbackDepth.texture();
            if (mainDepth != null
                    && mainDepth.getWidth(0) == preTranslucentDepthWidth
                    && mainDepth.getHeight(0) == preTranslucentDepthHeight
                    && mainDepth.getFormat() == preTranslucentDepthFormat) {
                return preTranslucentDepthView;
            }
        }
        return fallbackDepth;
    }

    private List<PreparedDraw> prepare(List<MmdDrawRequest> requests, CommandEncoder encoder,
                                       GpuTexture fallback, FrameUniforms uniforms,
                                       boolean isTargetOverride, boolean irisMode) {
        ArrayList<PreparedDraw> draws = new ArrayList<>();
        long sequence = 0L;
        for (MmdDrawRequest request : requests) {
            try {
                NativeRenderDataPort.MeshDescription description =
                        nativeData.describeMesh(request.model().nativeHandle());
                if (description.indexCount() == 0 || description.vertexCount() == 0) {
                    continue;
                }
                boolean guiContext = isTargetOverride
                        || request.snapshot().context() == MmdRenderSnapshot.Context.INVENTORY;
                boolean animationMorphEnabled = !(request.model() instanceof MmdModelInstance modelInstance)
                        || modelInstance.isAnimationMorphEvaluationEnabled();
                boolean deferCpuVertices = irisMode && !guiContext && !description.gpuSkinningActive();
                GpuMesh mesh = meshes.computeIfAbsent(request.model().modelInstanceId(), ignored -> new GpuMesh(nextMeshId++));
                mesh.prepare(nativeData, encoder, request, description, deferCpuVertices);
                Matrix4f modelMatrix = request.snapshot().transform().toMatrix()
                        .scale(request.model().renderScale());
                List<NativeDrawCommand> commands = mesh.commands;
                for (int commandIndex = 0; commandIndex < commands.size(); commandIndex++) {
                    NativeDrawCommand command = commands.get(commandIndex);
                    if (!command.visible() || command.indexCount() == 0) {
                        continue;
                    }
                    TextureLease textureLease = acquireTexture(mesh, commandIndex, command);
                    boolean leaseStored = false;
                    try {
                        GpuTexture texture = texture(textureLease, fallback);
                        GpuTextureView resolvedView = textureView(texture);
                        long resolvedViewKey = textureViewKey(resolvedView);
                        boolean transparent = requiresTransparentPipeline(request.transparent(), command);
                        double distanceSquared = commandDistanceSquared(modelMatrix, command);
                        // 开启光影并走 Iris 实体管线时自动停用卡通渲染与描边，避免与光影冲突
                        PipelineVariant effectivePipeline = resolveEffectivePipeline(request.pipeline(), irisMode, guiContext);
                        boolean toon = isToon(effectivePipeline);
                        draws.add(new PreparedDraw(request, modelMatrix, mesh, command, commandIndex,
                                selectMainPipeline(effectivePipeline, command, transparent),
                                resolvedView, resolvedViewKey, textureLease, transparent, distanceSquared,
                                sequence++, false, guiContext, -1, 0));
                        leaseStored = true;
                        if (shouldEmitToonOutline(
                                guiContext,
                                toon,
                                uniforms.outlineEnabled(),
                                (command.flags() & NativeDrawCommand.FLAG_OUTLINE) != 0,
                                animationMorphEnabled)
                                && mesh.ensureOutlineIndexBuffer(request.model().nativeHandle()) != null) {
                            draws.add(new PreparedDraw(request, modelMatrix, mesh, command, commandIndex,
                                    PipelineVariant.TOON_OUTLINE,
                                    resolvedView, resolvedViewKey, null, transparent, distanceSquared,
                                    sequence++, true, false, -1, 0));
                        }
                    } finally {
                        if (!leaseStored && textureLease != null) {
                            textureLease.close();
                        }
                    }
                }
            } catch (RuntimeException exception) {
                LOGGER.error("MMD GPU 资源准备失败，模型回退将在下一帧生效: {}",
                        request.snapshot().modelKey(), exception);
            }
        }
        return draws;
    }

    private TextureLease acquireTexture(GpuMesh mesh, int commandIndex, NativeDrawCommand command) {
        if (textures == null || command.textureIndex() < 0) {
            return null;
        }
        Optional<TextureKey> key = commandIndex >= 0 && commandIndex < mesh.commandTextureKeys.size()
                ? mesh.commandTextureKeys.get(commandIndex)
                : Optional.empty();
        return key.flatMap(textures::acquire).orElse(null);
    }

    private static GpuTexture texture(TextureLease lease, GpuTexture fallback) {
        if (lease == null || !(lease.resource() instanceof MinecraftTextureResource resource)) {
            return fallback;
        }
        return resource.gpuTexture();
    }

    static boolean requiresTransparentPipeline(boolean requestTransparent, NativeDrawCommand command) {
        return requestTransparent || (command.flags() & NativeDrawCommand.FLAG_TRANSPARENT) != 0;
    }

    /**
     * 把每个 draw 的 MmdUniforms uniform block 写进本帧共享的 uniform buffer。
     * 26.3 不再支持逐值的 uniform 写入，只能整块上传。
     */
    private void writeDrawUniforms(CommandEncoder encoder, List<PreparedDraw> draws,
                                    FrameUniforms uniforms, Matrix4f viewMatrix) {
        if (draws.isEmpty()) {
            return;
        }
        int stride = uniformStride();
        int count = draws.size();
        int totalBytes = Math.multiplyExact(count, stride);
        GpuBuffer buffer = ensureUniformBuffer(count);
        if (uniformStaging == null || uniformStaging.capacity() < totalBytes) {
            int previous = uniformStaging == null ? 0 : uniformStaging.capacity();
            uniformStaging = ByteBuffer.allocateDirect(Math.max(totalBytes, previous * 2))
                    .order(ByteOrder.LITTLE_ENDIAN);
        }
        float[] materialColor = new float[4];
        for (int index = 0; index < count; index++) {
            PreparedDraw draw = draws.get(index);
            NativeDrawCommand command = draw.command();
            materialColor(command.materialColor(), materialColor);
            int baseOffset = index * stride;
            uniformStaging.limit(baseOffset + UNIFORM_BLOCK_BYTES);
            uniformStaging.position(baseOffset);
            Std140Builder builder = Std140Builder.intoBuffer(uniformStaging);
            boolean guiContext = draw.guiContext();
            builder.putMat4f(draw.modelMatrix())
                    .putMat4f(guiContext ? IDENTITY_MATRIX : viewMatrix)
                    .putVec4(materialColor[0], materialColor[1], materialColor[2], materialColor[3])
                    .putVec4(1.0F, 1.0F, 1.0F, 1.0F)
                    .putFloat(command.alpha())
                    .putFloat(uniforms.lightingEnabled()
                            ? (guiContext ? 1.0F : lightFactor(draw.request().snapshot().packedLight(), uniforms.skyBrightness()))
                            : 1.0F)
                    .putFloat(draw.outline() ? uniforms.outlineWidth() : 0.0F)
                    .putFloat(Math.max(draw.pipeline() == PipelineVariant.GLOWING ? 1.0F : 0.0F,
                            uniforms.modelEmission()))
                    .putInt(uniforms.toonLevels())
                    .putFloat(uniforms.rimPower())
                    .putFloat(uniforms.rimIntensity())
                    .putFloat(uniforms.specularPower())
                    .putFloat(uniforms.specularIntensity())
                    .putFloat(guiContext ? 0.0F : 1.0F)
                    .putFloat(guiContext && !draw.transparent() ? 1.0F : 0.0F)
                    .putVec3(uniforms.outlineR(), uniforms.outlineG(), uniforms.outlineB())
                    .putVec3(uniforms.shadowR(), uniforms.shadowG(), uniforms.shadowB());
            int packedLight = draw.request().snapshot().packedLight();
            float sunStrength = guiContext
                    ? 1.0F
                    : uniforms.dayFactor() * Math.clamp(((packedLight >>> 16) & 0xFFFF) / 240.0F, 0.0F, 1.0F);
            float blockStrength = guiContext
                    ? 0.0F
                    : Math.clamp((packedLight & 0xFFFF) / 240.0F, 0.0F, 1.0F);
            float reliefStrength = computeToonReliefStrength(sunStrength, blockStrength);
            boolean useLocalBlockDir = !guiContext && sunStrength < blockStrength * 0.5F && blockStrength > 0.05F;
            float dirX = useLocalBlockDir ? LOCAL_BLOCK_LIGHT_DIR_X : uniforms.sunDirX();
            float dirY = useLocalBlockDir ? LOCAL_BLOCK_LIGHT_DIR_Y : uniforms.sunDirY();
            float dirZ = useLocalBlockDir ? LOCAL_BLOCK_LIGHT_DIR_Z : uniforms.sunDirZ();
            builder.putVec4(dirX, dirY, dirZ,
                    computeToonStyleFlag(draw, uniforms.toonStyle(), reliefStrength));
        }
        uniformStaging.position(0);
        uniformStaging.limit(totalBytes);
        encoder.writeToBuffer(buffer.slice(0L, totalBytes), uniformStaging);
    }

    /**
     * UBO 槽位步长：内容 256 字节，偏移按设备对齐值向上取整。
     */
    private int uniformStride() {
        int stride = uniformStride;
        if (stride == 0) {
            int alignment = RenderSystem.getDevice().getDeviceInfo().limits().minUniformOffsetAlignment();
            if (alignment <= 0) {
                alignment = 256;
            }
            stride = Math.max(UNIFORM_BLOCK_BYTES, Mth.roundToward(UNIFORM_BLOCK_BYTES, alignment));
            uniformStride = stride;
        }
        return stride;
    }

    private GpuBuffer ensureUniformBuffer(int slots) {
        int stride = uniformStride();
        long required = Math.multiplyExact((long) Math.max(slots, 1), stride);
        if (uniformBuffer == null || uniformBuffer.isClosed() || uniformBuffer.size() < required) {
            long previous = uniformBuffer == null || uniformBuffer.isClosed() ? 0L : uniformBuffer.size();
            if (uniformBuffer != null) {
                uniformBuffer.close();
            }
            long capacity = Math.max(required, previous * 2L);
            uniformBuffer = RenderSystem.getDevice().createBuffer(
                    () -> "MMD uniform blocks",
                    GpuBuffer.USAGE_UNIFORM | GpuBuffer.USAGE_COPY_DST,
                    capacity);
        }
        if (uniformStaging == null || uniformStaging.capacity() < stride) {
            uniformStaging = ByteBuffer.allocateDirect(stride).order(ByteOrder.LITTLE_ENDIAN);
        }
        return uniformBuffer;
    }

    static ByteBuffer growDirectBuffer(ByteBuffer current, int requiredBytes) {
        if (requiredBytes < 0) {
            throw new IllegalArgumentException("requiredBytes must be non-negative: " + requiredBytes);
        }
        if (current != null && current.capacity() >= requiredBytes) {
            return current;
        }
        int previous = current == null ? 0 : current.capacity();
        int doubled = previous > Integer.MAX_VALUE / 2 ? Integer.MAX_VALUE : previous * 2;
        return ByteBuffer.allocateDirect(Math.max(requiredBytes, doubled))
                .order(ByteOrder.LITTLE_ENDIAN);
    }

    private ByteBuffer acquireSharedVertexUploadStaging(int bytes) {
        sharedVertexUploadStaging = growDirectBuffer(sharedVertexUploadStaging, bytes);
        return sharedVertexUploadStaging;
    }

    private static com.mojang.blaze3d.buffers.GpuBufferSlice[] buildIrisDrawTransforms(
            List<PreparedDraw> draws, Matrix4f viewMatrix) {
        int size = draws.size();
        com.mojang.blaze3d.buffers.GpuBufferSlice[] slices =
                new com.mojang.blaze3d.buffers.GpuBufferSlice[size];
        java.util.HashMap<Long, com.mojang.blaze3d.buffers.GpuBufferSlice> byModel =
                new java.util.HashMap<>();
        Matrix4f mv;
        for (int i = 0; i < size; i++) {
            PreparedDraw d = draws.get(i);
            if (d.irisQuadCount() <= 0) {
                continue;
            }
            long modelId = d.request().model().modelInstanceId();
            com.mojang.blaze3d.buffers.GpuBufferSlice slice = byModel.get(modelId);
            if (slice == null) {
                // 必须每个模型新建 Matrix4f：DynamicUniforms 会缓存 lastData 引用并用 equals 去重，
                // 复用同一个可变 Matrix4f 会导致后续模型（如布娃娃尸体）误命中上一个模型（活体玩家）的矩阵槽位。
                mv = new Matrix4f(viewMatrix).mul(d.modelMatrix());
                slice = RenderSystem.getDynamicUniforms().writeTransform(mv);
                byModel.put(modelId, slice);
            }
            slices[i] = slice;
        }
        return slices;
    }

    static int compareDrawOrder(
            boolean aTransparent, double aDistanceSquared, boolean aOutline,
            PipelineVariant aPipeline, boolean aGpuSkinning,
            long aVertexBufferKey, long aTextureViewKey, long aSequence,
            boolean bTransparent, double bDistanceSquared, boolean bOutline,
            PipelineVariant bPipeline, boolean bGpuSkinning,
            long bVertexBufferKey, long bTextureViewKey, long bSequence) {
        int byTransparent = Boolean.compare(aTransparent, bTransparent);
        if (byTransparent != 0) {
            return byTransparent;
        }
        if (aTransparent) {
            int byDistance = Double.compare(-aDistanceSquared, -bDistanceSquared);
            if (byDistance != 0) {
                return byDistance;
            }
            return Long.compare(aSequence, bSequence);
        }
        int byOutline = Boolean.compare(aOutline, bOutline);
        if (byOutline != 0) {
            return byOutline;
        }
        int byPipeline = Integer.compare(
                aPipeline == null ? -1 : aPipeline.ordinal(),
                bPipeline == null ? -1 : bPipeline.ordinal());
        if (byPipeline != 0) {
            return byPipeline;
        }
        int bySkinning = Boolean.compare(aGpuSkinning, bGpuSkinning);
        if (bySkinning != 0) {
            return bySkinning;
        }
        int byVertexBuffer = Long.compare(aVertexBufferKey, bVertexBufferKey);
        if (byVertexBuffer != 0) {
            return byVertexBuffer;
        }
        int byTextureView = Long.compare(aTextureViewKey, bTextureViewKey);
        if (byTextureView != 0) {
            return byTextureView;
        }
        return Long.compare(aSequence, bSequence);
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

    private static long computeIrisBatchSignature(List<PreparedDraw> draws, int lod, int emissionQuantized) {
        long sig = mixIrisSignatureBase(lod, emissionQuantized, draws.size());
        for (int i = 0; i < draws.size(); i++) {
            PreparedDraw d = draws.get(i);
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

    static final class SubmitState {
        RenderPipeline lastPipeline;
        GpuTextureView lastSampler0;
        GpuTextureView lastOverlay;
        GpuTextureView lastLightmap;
        GpuBuffer lastVertexBuffer;
        GpuBuffer lastIndexBuffer;
        IndexType lastIndexType;
        GpuBuffer lastBoneBuffer;
        int lastBoneSlot = -1;
        com.mojang.blaze3d.buffers.GpuBufferSlice lastTransform;
        GpuTextureView cachedOverlayView;
        GpuTextureView cachedLightmapView;

        void reset() {
            lastPipeline = null;
            lastSampler0 = null;
            lastOverlay = null;
            lastLightmap = null;
            lastVertexBuffer = null;
            lastIndexBuffer = null;
            lastIndexType = null;
            lastBoneBuffer = null;
            lastBoneSlot = -1;
            lastTransform = null;
            Minecraft mc = Minecraft.getInstance();
            if (mc != null && mc.gameRenderer != null) {
                cachedOverlayView = mc.gameRenderer.overlayTexture().getTextureView();
                cachedLightmapView = mc.gameRenderer.lightmap();
            } else {
                cachedOverlayView = null;
                cachedLightmapView = null;
            }
        }
    }

    private void submit(RenderPass pass, PreparedDraw draw, int slot,
                        GpuTextureView fallbackView, GpuSampler boundSampler, boolean irisMode) {
        NativeDrawCommand command = draw.command();
        GpuMesh mesh = draw.mesh();
        if (irisMode) {
            if (draw.irisQuadCount() <= 0) {
                return;
            }
            GpuTextureView view = draw.textureView() == null || draw.textureView().isClosed()
                    ? fallbackView : draw.textureView();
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
            return;
        }
        RenderPipeline pipeline = MmdRenderPipelines.compiledPipeline(draw.pipeline(), mesh.gpuSkinning);
        if (pipeline == null) {
            // 管线没编译成功时静默跳过 = "MMD 模型偶尔/完全不出现且没有任何报错"。
            MmdRenderPipelines.logMissingPipeline(draw.pipeline(), mesh.gpuSkinning);
            return;
        }
        if (submitState.lastPipeline != pipeline) {
            pass.setPipeline(pipeline);
            submitState.lastPipeline = pipeline;
            submitState.lastTransform = null;
            submitState.lastSampler0 = null;
            submitState.lastOverlay = null;
            submitState.lastLightmap = null;
            submitState.lastBoneBuffer = null;
            submitState.lastBoneSlot = -1;
        }
        int stride = uniformStride();
        pass.setUniform(MmdRenderPipelines.MMD_UNIFORMS_BLOCK,
                uniformBuffer.slice((long) slot * stride, stride));
        if (mesh.gpuSkinning && mesh.boneBuffer != null) {
            int boneSlot = draw.commandIndex() < mesh.commandBoneSlots.length
                    ? mesh.commandBoneSlots[draw.commandIndex()] : draw.commandIndex();
            if (boneSlot >= 0 && (submitState.lastBoneBuffer != mesh.boneBuffer || submitState.lastBoneSlot != boneSlot)) {
                pass.setUniform(MmdRenderPipelines.MMD_BONES_BLOCK,
                        mesh.boneBuffer.slice((long) boneSlot * BONE_SLOT_BYTES, BONE_SLOT_BYTES));
                submitState.lastBoneBuffer = mesh.boneBuffer;
                submitState.lastBoneSlot = boneSlot;
            }
        }
        GpuTextureView view = draw.textureView() == null || draw.textureView().isClosed()
                ? fallbackView : draw.textureView();
        if (view != null && !view.isClosed() && submitState.lastSampler0 != view) {
            pass.bindTexture("Sampler0", view, boundSampler);
            submitState.lastSampler0 = view;
        }
        if (submitState.lastVertexBuffer != mesh.vertexBuffer) {
            pass.setVertexBuffer(0, mesh.vertexBuffer.slice());
            submitState.lastVertexBuffer = mesh.vertexBuffer;
        }
        GpuBuffer targetIdx = draw.outline() ? mesh.outlineIndexBuffer : mesh.indexBuffer;
        if (submitState.lastIndexBuffer != targetIdx || submitState.lastIndexType != mesh.indexType) {
            pass.setIndexBuffer(targetIdx, mesh.indexType);
            submitState.lastIndexBuffer = targetIdx;
            submitState.lastIndexType = mesh.indexType;
        }
        pass.drawIndexed(command.indexCount(), 1, command.firstIndex(), 0, 0);
    }

    private static void materialColor(int packed, float[] out) {
        if (packed == 0) {
            out[0] = 1.0F;
            out[1] = 1.0F;
            out[2] = 1.0F;
            out[3] = 1.0F;
            return;
        }
        out[0] = (packed & 0xFF) / 255.0F;
        out[1] = (packed >>> 8 & 0xFF) / 255.0F;
        out[2] = (packed >>> 16 & 0xFF) / 255.0F;
        out[3] = (packed >>> 24 & 0xFF) / 255.0F;
    }

    /**
     * 计算世界真实太阳/月亮方向（供二次元 3渲2 使用）：
     * 夜间自动切换为月亮反向方向，并将 Y 分量钳制在 [0.25, 0.85] 防止脚底逆光把脸照黑。
     */
    static void computeWorldToonLightDir(long clockTime, float[] out) {
        long dayTicks = ((clockTime % 24000L) + 24000L) % 24000L;
        double angle = ((dayTicks / 24000.0) - 0.25) * (Math.PI * 2.0);
        float x = (float) -Math.sin(angle);
        float y = (float) Math.cos(angle);
        float z = 0.28F;
        if (y < 0.0F) {
            x = -x;
            y = -y;
        }
        y = Math.clamp(y, 0.25F, 0.85F);
        float invLen = 1.0F / (float) Math.sqrt(x * x + y * y + z * z);
        out[0] = x * invLen;
        out[1] = y * invLen;
        out[2] = z * invLen;
    }

    /**
     * 按世界时钟计算白天直射光系数（白天 1.0，黄昏/黎明平滑过渡，深夜 0.0）。
     */
    static float computeDayFactor(long clockTime) {
        long dayTicks = ((clockTime % 24000L) + 24000L) % 24000L;
        double angle = ((dayTicks / 24000.0) - 0.25) * (Math.PI * 2.0);
        float rawSunY = (float) Math.cos(angle);
        float t = Math.clamp((rawSunY + 0.20F) / 0.40F, 0.0F, 1.0F);
        return t * t * (3.0F - 2.0F * t);
    }

    /**
     * 昼夜天空亮度系数：白天 1.0，深夜约 0.22（仅乘在 skyLight 上，不影响火把等 blockLight）。
     */
    static float computeSkyBrightness(long clockTime) {
        return 0.22F + 0.78F * computeDayFactor(clockTime);
    }

    /**
     * 编码 MmdToonLightDir.w（零新增 UBO 字节）：
     * 0 = 经典；1..2 = 二次元普通（小数部分 = sunStrength）；3..4 = 二次元脸部（小数部分 = sunStrength）。
     */
    static float encodeToonStyleFlag(boolean anime, boolean face, float sunStrength) {
        if (!anime) {
            return 0.0F;
        }
        float clamped = Math.clamp(Float.isFinite(sunStrength) ? sunStrength : 1.0F, 0.0F, 1.0F);
        return (face ? 3.0F : 1.0F) + clamped;
    }

    private static final float LOCAL_BLOCK_LIGHT_DIR_X = 0.36F / 1.00F;
    private static final float LOCAL_BLOCK_LIGHT_DIR_Y = 0.84F / 1.00F;
    private static final float LOCAL_BLOCK_LIGHT_DIR_Z = 0.40F / 1.00F;

    /**
     * 计算二次元 3渲2 的有效立体明暗强度：
     * - 晒不到太阳且无火把（sun=0, block=0）：返回 0.0（完全沉暗、对太阳零反应）；
     * - 室内/矿洞/夜晚有火把等方块光源（block>0）：保留柔和立体感（最高 0.65），不发平；
     * - 白天露天：完整 1.0 赛璐珞对比。
     */
    static float computeToonReliefStrength(float sunStrength, float blockStrength) {
        float sun = Math.clamp(Float.isFinite(sunStrength) ? sunStrength : 0.0F, 0.0F, 1.0F);
        float block = Math.clamp(Float.isFinite(blockStrength) ? blockStrength : 0.0F, 0.0F, 1.0F);
        return Math.max(sun, block * 0.65F);
    }

    private static float computeToonStyleFlag(PreparedDraw draw, int toonStyle, float reliefStrength) {
        if (toonStyle != 1 || (!isToon(draw.pipeline()) && !draw.outline())) {
            return 0.0F;
        }
        boolean face = (draw.command().flags() & NativeDrawCommand.FLAG_FACE) != 0;
        return encodeToonStyleFlag(true, face, reliefStrength);
    }

    static int boostPackedLight(int packedLight, float emission) {
        if (!Float.isFinite(emission) || emission <= 0.0F) {
            return packedLight;
        }
        int block = packedLight & 0xFFFF;
        int sky = (packedLight >>> 16) & 0xFFFF;
        int boostedBlock = Math.max(block, Math.round(240.0F * Math.min(emission, 1.0F)));
        return (sky << 16) | (boostedBlock & 0xFFFF);
    }

    static float lightFactor(int packedLight, float skyBrightness) {
        int block = packedLight & 0xFFFF;
        int sky = packedLight >>> 16 & 0xFFFF;
        float effectiveSky = sky * Math.clamp(Float.isFinite(skyBrightness) ? skyBrightness : 1.0F, 0.0F, 1.0F);
        float maxLight = Math.max(block, effectiveSky);
        return Math.clamp(0.06F + maxLight / 240.0F * 0.94F, 0.06F, 1.0F);
    }

    private static double commandDistanceSquared(Matrix4f modelMatrix, NativeDrawCommand command) {
        float x = command.centerX();
        float y = command.centerY();
        float z = command.centerZ();
        double tx = (double) modelMatrix.m00() * x + (double) modelMatrix.m10() * y
                + (double) modelMatrix.m20() * z + modelMatrix.m30();
        double ty = (double) modelMatrix.m01() * x + (double) modelMatrix.m11() * y
                + (double) modelMatrix.m21() * z + modelMatrix.m31();
        double tz = (double) modelMatrix.m02() * x + (double) modelMatrix.m12() * y
                + (double) modelMatrix.m22() * z + modelMatrix.m32();
        return tx * tx + ty * ty + tz * tz;
    }

    static PipelineVariant resolveEffectivePipeline(PipelineVariant requested, boolean irisMode, boolean guiContext) {
        if (irisMode && !guiContext && isToon(requested)) {
            return PipelineVariant.OPAQUE;
        }
        return requested;
    }

    static PipelineVariant selectMainPipeline(PipelineVariant requested,
                                              NativeDrawCommand command,
                                              boolean transparent) {
        if (requested == PipelineVariant.GLOWING) {
            return PipelineVariant.GLOWING;
        }
        // PictureInPictureRenderer 的 scale(s, s, -s) 与 setupOrtho(..., orthoInvertY = true)
        // 联用 rotateZ(PI) 后在裁剪空间仍保持正面绕序一致；必须严格尊重材质本身的 FLAG_DOUBLE_SIDED，
        // 否则单面朝内的衬裙层（如"裙2"）在物品栏关闭剔除后会直接翻面盖住外裙。
        boolean doubleSided = (command.flags() & NativeDrawCommand.FLAG_DOUBLE_SIDED) != 0;
        if (isToon(requested)) {
            if (transparent) {
                return doubleSided ? PipelineVariant.TOON_TRANSLUCENT_DOUBLE_SIDED
                        : PipelineVariant.TOON_TRANSLUCENT;
            }
            return doubleSided ? PipelineVariant.TOON_DOUBLE_SIDED : PipelineVariant.TOON;
        }
        if (transparent) {
            return doubleSided ? PipelineVariant.TRANSLUCENT_DOUBLE_SIDED : PipelineVariant.TRANSLUCENT;
        }
        return doubleSided ? PipelineVariant.OPAQUE_DOUBLE_SIDED : PipelineVariant.OPAQUE;
    }

    static boolean shouldEmitToonOutline(boolean guiContext, boolean toon, boolean outlineEnabled,
                                         boolean hasOutlineFlag, boolean animationMorphEnabled) {
        return !guiContext && toon && outlineEnabled && hasOutlineFlag && animationMorphEnabled;
    }

    private static boolean isToon(PipelineVariant variant) {
        return variant == PipelineVariant.TOON
                || variant == PipelineVariant.TOON_DOUBLE_SIDED
                || variant == PipelineVariant.TOON_TRANSLUCENT
                || variant == PipelineVariant.TOON_TRANSLUCENT_DOUBLE_SIDED;
    }

    private GpuTexture whiteTexture(CommandEncoder encoder) {
        if (whiteTexture != null && !whiteTexture.isClosed()) {
            return whiteTexture;
        }
        whiteTexture = RenderSystem.getDevice().createTexture(
                () -> "MMD fallback white texture",
                GpuTexture.USAGE_COPY_DST | GpuTexture.USAGE_TEXTURE_BINDING,
                GpuFormat.RGBA8_UNORM, 1, 1, 1, 1);
        try (NativeImage image = new NativeImage(1, 1, false)) {
            image.setPixel(0, 0, 0xFFFFFFFF);
            encoder.writeToTexture(whiteTexture, image);
        }
        return whiteTexture;
    }

    private GpuSampler sampler() {
        // 26.2 的 GpuSampler 没有 isClosed()，取的是 SamplerCache 里的共享实例，
        // 缓存不会在我们用完时把它关掉，这里只在没拿到过时重建。
        if (sampler == null) {
            sampler = RenderSystem.getSamplerCache().getSampler(
                    AddressMode.REPEAT, AddressMode.REPEAT, FilterMode.LINEAR, FilterMode.LINEAR, false);
        }
        return sampler;
    }

    /**
     * 26.3 的采样需要 GpuTextureView，纹理本身不再携带过滤设置，这里按纹理缓存视图。
     */
    private GpuTextureView textureView(GpuTexture texture) {
        if (texture == null || texture.isClosed()) {
            return null;
        }
        GpuTextureView view = textureViews.get(texture);
        if (view == null || view.isClosed()) {
            view = RenderSystem.getDevice().createTextureView(texture);
            textureViews.put(texture, view);
        }
        return view;
    }

    private long textureViewKey(GpuTextureView view) {
        if (view == null) {
            return 0L;
        }
        Long existing = textureViewIds.get(view);
        if (existing != null) {
            return existing;
        }
        long id = nextTextureViewId++;
        textureViewIds.put(view, id);
        return id;
    }

    private void purgeTextureViews() {
        textureViews.entrySet().removeIf(entry -> {
            if (entry.getKey().isClosed()) {
                GpuTextureView view = entry.getValue();
                textureViewIds.remove(view);
                view.close();
                return true;
            }
            return false;
        });
        textureViewIds.keySet().removeIf(GpuTextureView::isClosed);
    }

    private static void closeTextureLease(PreparedDraw draw) {
        if (draw != null && draw.textureLease() != null) {
            draw.textureLease().close();
        }
    }

    private static void closeTextureLeases(List<PreparedDraw> draws) {
        for (PreparedDraw draw : draws) {
            if (draw.textureLease() != null) {
                draw.textureLease().close();
            }
        }
    }

    public void releaseModel(long modelInstanceId) {
        RenderSystem.assertOnRenderThread();
        GpuMesh mesh = meshes.remove(modelInstanceId);
        if (mesh != null) {
            mesh.close();
        }
        StaticIrisCorpse stale = staticIrisCorpses.remove(modelInstanceId);
        if (stale != null) {
            stale.close();
        }
    }

    private void clearStaticIrisCorpses() {
        if (staticIrisCorpses.isEmpty()) {
            return;
        }
        staticIrisCorpses.values().forEach(StaticIrisCorpse::close);
        staticIrisCorpses.clear();
    }

    @Override
    public long estimatedModelGpuBytes() {
        long bytes = 0L;
        for (GpuMesh mesh : meshes.values()) {
            bytes = Math.addExact(bytes, mesh.estimatedGpuBytes());
        }
        return bytes;
    }

    @Override
    public long uploadedVertexBytes() {
        return uploadedVertexBytes;
    }

    @Override
    public long uploadCount() {
        return uploadCount;
    }

    @Override
    public int lastFrameGpuSkinningDraws() {
        return lastFrameGpuSkinningDraws;
    }

    @Override
    public int lastFrameCpuSkinningDraws() {
        return lastFrameCpuSkinningDraws;
    }

    @Override
    public int lastFrameIrisRustDraws() {
        return lastFrameIrisRustDraws;
    }

    @Override
    public int lastFrameIrisJavaDraws() {
        return lastFrameIrisJavaDraws;
    }

    private void recordVertexUpload(long bytes) {
        uploadedVertexBytes = Math.addExact(uploadedVertexBytes, bytes);
        uploadCount = Math.addExact(uploadCount, 1L);
    }

    @Override
    public void close() {
        RenderSystem.assertOnRenderThread();
        if (closed) {
            return;
        }
        closed = true;
        releasePreTranslucentDepth();
        clearStaticIrisCorpses();
        irisBatch.close();
        meshes.values().forEach(GpuMesh::close);
        meshes.clear();
        for (GpuTextureView view : textureViews.values()) {
            view.close();
        }
        textureViews.clear();
        textureViewIds.clear();
        if (whiteTexture != null) {
            whiteTexture.close();
            whiteTexture = null;
        }
        if (uniformBuffer != null) {
            uniformBuffer.close();
            uniformBuffer = null;
        }
        uniformStaging = null;
        sharedVertexUploadStaging = null;
    }

    static boolean commandsTopologyChanged(List<NativeDrawCommand> previous, List<NativeDrawCommand> current) {
        if (previous.size() != current.size()) {
            return true;
        }
        for (int i = 0; i < current.size(); i++) {
            NativeDrawCommand a = previous.get(i);
            NativeDrawCommand b = current.get(i);
            if (a.materialId() != b.materialId()
                    || a.firstIndex() != b.firstIndex()
                    || a.indexCount() != b.indexCount()
                    || a.paletteOffset() != b.paletteOffset()
                    || a.paletteCount() != b.paletteCount()) {
                return true;
            }
        }
        return false;
    }

    static BoneSlotPlan buildBoneSlotPlan(List<NativeDrawCommand> commands, int paletteBytes, int boneSlotBytes) {
        if (commands == null || commands.isEmpty() || paletteBytes <= 0 || boneSlotBytes <= 0) {
            return BoneSlotPlan.EMPTY;
        }
        int matrixBytes = 16 * Float.BYTES;
        int[] commandSlots = new int[commands.size()];
        java.util.Arrays.fill(commandSlots, -1);
        HashMap<Long, Integer> uniqueSlotByRange = new HashMap<>();
        int[] slotOffsets = new int[commands.size()];
        int[] slotCounts = new int[commands.size()];
        int uniqueCount = 0;
        for (int index = 0; index < commands.size(); index++) {
            NativeDrawCommand command = commands.get(index);
            int offset = command.paletteOffset();
            int count = command.paletteCount();
            if (count <= 0 || offset < 0) {
                continue;
            }
            long srcOffsetLong = (long) offset * matrixBytes;
            long payloadBytesLong = (long) count * matrixBytes;
            if (payloadBytesLong > boneSlotBytes || srcOffsetLong + payloadBytesLong > paletteBytes) {
                continue;
            }
            long rangeKey = ((long) offset << 32) | (count & 0xFFFFFFFFL);
            Integer existing = uniqueSlotByRange.get(rangeKey);
            if (existing != null) {
                commandSlots[index] = existing;
            } else {
                int slot = uniqueCount++;
                uniqueSlotByRange.put(rangeKey, slot);
                slotOffsets[slot] = offset;
                slotCounts[slot] = count;
                commandSlots[index] = slot;
            }
        }
        if (uniqueCount == 0) {
            return BoneSlotPlan.EMPTY;
        }
        return new BoneSlotPlan(
                commandSlots,
                java.util.Arrays.copyOf(slotOffsets, uniqueCount),
                java.util.Arrays.copyOf(slotCounts, uniqueCount),
                uniqueCount);
    }

    static BonePaletteBatchSpan packUniqueBonePalettes(ByteBuffer paletteStaging, int paletteBytes,
                                                       BoneSlotPlan plan, int boneSlotBytes,
                                                       ByteBuffer target) {
        if (paletteStaging == null || plan == null || plan.uniqueSlotCount() <= 0 || boneSlotBytes <= 0 || paletteBytes <= 0) {
            return BonePaletteBatchSpan.EMPTY;
        }
        int matrixBytes = 16 * Float.BYTES;
        int totalBytes = Math.multiplyExact(plan.uniqueSlotCount(), boneSlotBytes);
        if (target == null || target.capacity() < totalBytes) {
            return new BonePaletteBatchSpan(0, totalBytes, false);
        }
        ByteBuffer src = paletteStaging.duplicate().order(ByteOrder.LITTLE_ENDIAN);
        target.clear();
        target.limit(totalBytes);
        for (int slot = 0; slot < plan.uniqueSlotCount(); slot++) {
            int srcOffset = plan.slotOffsets()[slot] * matrixBytes;
            int payloadBytes = plan.slotCounts()[slot] * matrixBytes;
            int dstOffset = slot * boneSlotBytes;
            src.clear();
            src.position(srcOffset);
            src.limit(srcOffset + payloadBytes);
            target.position(dstOffset);
            target.put(src);
        }
        target.position(0);
        target.limit(totalBytes);
        return new BonePaletteBatchSpan(0, totalBytes, true);
    }

    record BoneSlotPlan(int[] commandSlots, int[] slotOffsets, int[] slotCounts, int uniqueSlotCount) {
        static final BoneSlotPlan EMPTY = new BoneSlotPlan(new int[0], new int[0], new int[0], 0);
    }

    static BonePaletteBatchSpan packBonePaletteBatch(ByteBuffer paletteStaging, int paletteBytes,
                                                     List<NativeDrawCommand> commands, int boneSlotBytes,
                                                     ByteBuffer target) {
        if (paletteStaging == null || commands.isEmpty() || boneSlotBytes <= 0 || paletteBytes <= 0) {
            return BonePaletteBatchSpan.EMPTY;
        }
        int matrixBytes = 16 * Float.BYTES;
        int firstSlot = -1;
        int lastSlot = -1;
        for (int index = 0; index < commands.size(); index++) {
            NativeDrawCommand command = commands.get(index);
            int offset = command.paletteOffset();
            int count = command.paletteCount();
            if (count <= 0 || offset < 0) {
                continue;
            }
            long srcOffsetLong = (long) offset * matrixBytes;
            long payloadBytesLong = (long) count * matrixBytes;
            if (payloadBytesLong > boneSlotBytes || srcOffsetLong + payloadBytesLong > paletteBytes) {
                continue;
            }
            if (firstSlot < 0) {
                firstSlot = index;
            }
            lastSlot = index;
        }
        if (firstSlot < 0) {
            return BonePaletteBatchSpan.EMPTY;
        }
        int spanSlots = lastSlot - firstSlot + 1;
        int totalBytes = Math.multiplyExact(spanSlots, boneSlotBytes);
        if (target == null || target.capacity() < totalBytes) {
            return new BonePaletteBatchSpan(firstSlot, totalBytes, false);
        }
        ByteBuffer src = paletteStaging.duplicate().order(ByteOrder.LITTLE_ENDIAN);
        target.clear();
        target.limit(totalBytes);
        for (int index = firstSlot; index <= lastSlot; index++) {
            NativeDrawCommand command = commands.get(index);
            int offset = command.paletteOffset();
            int count = command.paletteCount();
            if (count <= 0 || offset < 0) {
                continue;
            }
            long srcOffsetLong = (long) offset * matrixBytes;
            long payloadBytesLong = (long) count * matrixBytes;
            if (payloadBytesLong > boneSlotBytes || srcOffsetLong + payloadBytesLong > paletteBytes) {
                continue;
            }
            int srcOffset = (int) srcOffsetLong;
            int payloadBytes = (int) payloadBytesLong;
            int dstOffset = (index - firstSlot) * boneSlotBytes;
            src.clear();
            src.position(srcOffset);
            src.limit(srcOffset + payloadBytes);
            target.position(dstOffset);
            target.put(src);
        }
        target.position(0);
        target.limit(totalBytes);
        return new BonePaletteBatchSpan(firstSlot, totalBytes, true);
    }

    record BonePaletteBatchSpan(int firstSlot, int totalBytes, boolean packed) {
        static final BonePaletteBatchSpan EMPTY = new BonePaletteBatchSpan(0, 0, false);
    }

    record DrawOrderKey(
            boolean transparent,
            double distanceSquared,
            boolean outline,
            PipelineVariant pipeline,
            boolean gpuSkinning,
            long vertexBufferKey,
            long textureViewKey,
            long sequence) {
    }

    record IrisSignatureInput(
            long modelInstanceId,
            int firstIndex,
            int indexCount,
            boolean gpuSkinning,
            long materialRevision,
            int packedLight) {
    }

    private final class GpuMesh implements AutoCloseable {
        private final long meshId;
        private final OutlineIndexBuilder.Lazy lazyOutlineIndices = new OutlineIndexBuilder.Lazy();
        private GpuBuffer vertexBuffer;
        private GpuBuffer indexBuffer;
        private GpuBuffer outlineIndexBuffer;
        private GpuBuffer boneBuffer;
        private IndexType indexType;
        private NativeRenderDataPort.IndexType nativeIndexType;
        private ByteBuffer indexStaging;
        private ByteBuffer vertexStaging;
        private ByteBuffer commandStaging;
        private ByteBuffer paletteStaging;
        private ByteBuffer boneUploadStaging;
        private List<NativeDrawCommand> commands = List.of();
        private List<Optional<TextureKey>> commandTextureKeys = List.of();
        private BoneSlotPlan boneSlotPlan = BoneSlotPlan.EMPTY;
        private int[] commandBoneSlots = new int[0];
        private int boneBufferSlots;
        private int vertexBytes;
        private int indexBytes;
        private int indexCount;
        private int drawCount;
        private long uploadedRevision = -1L;
        private long latestVertexRevision = -1L;
        private int latestVertexBytes = 0;
        private long latestModelHandle = -1L;
        private long commandRevision = -1L;
        private long paletteRevision = -1L;
        private boolean gpuSkinning;
        private int vertexStride;
        private int paletteEntryCount;

        private GpuMesh(long meshId) {
            this.meshId = meshId;
        }

        private void prepare(NativeRenderDataPort nativeData, CommandEncoder encoder,
                             MmdDrawRequest request, NativeRenderDataPort.MeshDescription description,
                             boolean deferCpuVertices) {
            if (!matches(description)) {
                rebuildTopology(nativeData, encoder, request.model().nativeHandle(), description);
            }
            latestVertexRevision = description.vertexRevision();
            latestVertexBytes = description.vertexBufferBytes();
            latestModelHandle = request.model().nativeHandle();
            if (!deferCpuVertices) {
                ensureCpuVerticesUploaded(nativeData, encoder);
            }
            if (commandRevision != description.materialRevision()
                    || commands.size() != description.drawCommandCount()) {
                int commandBytes = Math.multiplyExact(description.drawCommandCount(), NativeDrawCommand.BYTES);
                commandStaging.clear().limit(commandBytes);
                requireWritten("copyDrawCommands",
                        nativeData.copyDrawCommands(request.model().nativeHandle(), commandStaging), commandBytes);
                ArrayList<NativeDrawCommand> decoded = new ArrayList<>(description.drawCommandCount());
                ArrayList<Optional<TextureKey>> resolvedKeys = new ArrayList<>(description.drawCommandCount());
                long handle = request.model().nativeHandle();
                for (int index = 0; index < description.drawCommandCount(); index++) {
                    NativeDrawCommand cmd = NativeDrawCommand.read(commandStaging, index);
                    decoded.add(cmd);
                    if (textures != null && cmd.textureIndex() >= 0) {
                        resolvedKeys.add(textures.resolveKey(handle, cmd.textureIndex()));
                    } else {
                        resolvedKeys.add(Optional.empty());
                    }
                }
                List<NativeDrawCommand> previousCommands = commands;
                // 动态切换材质显隐可能让合批组重排但保持缓冲总尺寸不变，此时必须比对 draw 布局强制重建 GPU 拓扑。
                if (description.gpuSkinningActive()
                        && commandRevision != -1L
                        && commandsTopologyChanged(previousCommands, decoded)) {
                    rebuildTopology(nativeData, encoder, handle, description);
                    latestVertexRevision = description.vertexRevision();
                    latestVertexBytes = description.vertexBufferBytes();
                    latestModelHandle = handle;
                    if (!deferCpuVertices) {
                        ensureCpuVerticesUploaded(nativeData, encoder);
                    }
                }
                commands = List.copyOf(decoded);
                commandTextureKeys = List.copyOf(resolvedKeys);
                if (description.gpuSkinningActive()) {
                    boneSlotPlan = buildBoneSlotPlan(commands, description.paletteBufferBytes(), BONE_SLOT_BYTES);
                    commandBoneSlots = boneSlotPlan.commandSlots();
                    ensureBoneBufferCapacity(handle, Math.max(boneSlotPlan.uniqueSlotCount(), 1));
                } else {
                    boneSlotPlan = BoneSlotPlan.EMPTY;
                    commandBoneSlots = new int[0];
                }
                commandRevision = description.materialRevision();
                // draw command 的 palette 区间可能随材质变化，必须重新写骨骼槽位。
                paletteRevision = -1L;
            }
            if (description.gpuSkinningActive() && paletteRevision != description.poseRevision()) {
                int paletteBytes = description.paletteBufferBytes();
                paletteStaging.clear().limit(paletteBytes);
                requireWritten("copyBonePaletteMatrices",
                        nativeData.copyBonePaletteMatrices(request.model().nativeHandle(), paletteStaging),
                        paletteBytes);
                paletteRevision = description.poseRevision();
                uploadBonePalette(encoder, paletteBytes);
            }
        }

        private void ensureBoneBufferCapacity(long modelHandle, int requiredSlots) {
            if (boneBuffer != null && !boneBuffer.isClosed() && boneBufferSlots >= requiredSlots) {
                return;
            }
            if (boneBuffer != null) {
                boneBuffer.close();
            }
            boneBufferSlots = requiredSlots;
            boneBuffer = RenderSystem.getDevice().createBuffer(
                    () -> "MMD bone palette " + modelHandle,
                    GpuBuffer.USAGE_UNIFORM | GpuBuffer.USAGE_COPY_DST,
                    Math.multiplyExact((long) requiredSlots, BONE_SLOT_BYTES));
        }

        /**
         * 26.2 的骨骼调色板必须放进 uniform buffer，且着色器侧的 MmdBones 块固定 48 个 mat4，
         * 因此每个 draw command 独占一个 48 槽位的区间。
         */
        private void ensureCpuVerticesUploaded(NativeRenderDataPort nativeData, CommandEncoder encoder) {
            if (latestModelHandle <= 0L || uploadedRevision == latestVertexRevision) {
                return;
            }
            int bytes = latestVertexBytes;
            ByteBuffer staging;
            if (gpuSkinning) {
                staging = acquireSharedVertexUploadStaging(bytes);
            } else {
                if (vertexStaging == null || vertexStaging.capacity() < bytes) {
                    vertexStaging = direct(bytes);
                }
                staging = vertexStaging;
            }
            staging.clear().limit(bytes);
            requireWritten("copyFrameVertices",
                    nativeData.copyFrameVertices(latestModelHandle, staging),
                    bytes);
            staging.position(0);
            staging.limit(bytes);
            encoder.writeToBuffer(vertexBuffer.slice(), staging);
            recordVertexUpload(bytes);
            uploadedRevision = latestVertexRevision;
        }

        private void uploadBonePalette(CommandEncoder encoder, int paletteBytes) {
            if (boneBuffer == null || commands.isEmpty() || paletteStaging == null || boneSlotPlan.uniqueSlotCount() <= 0) {
                return;
            }
            BonePaletteBatchSpan span = packUniqueBonePalettes(
                    paletteStaging, paletteBytes, boneSlotPlan, BONE_SLOT_BYTES, boneUploadStaging);
            if (span.totalBytes() <= 0) {
                return;
            }
            if (!span.packed()) {
                int previous = boneUploadStaging == null ? 0 : boneUploadStaging.capacity();
                boneUploadStaging = direct(Math.max(span.totalBytes(), previous * 2));
                span = packUniqueBonePalettes(
                        paletteStaging, paletteBytes, boneSlotPlan, BONE_SLOT_BYTES, boneUploadStaging);
                if (!span.packed()) {
                    return;
                }
            }
            encoder.writeToBuffer(
                    boneBuffer.slice((long) span.firstSlot() * BONE_SLOT_BYTES, span.totalBytes()),
                    boneUploadStaging);
        }

        private GpuBuffer ensureOutlineIndexBuffer(long modelHandle) {
            if (outlineIndexBuffer != null && !outlineIndexBuffer.isClosed()) {
                return outlineIndexBuffer;
            }
            ByteBuffer outlineIndices = lazyOutlineIndices.take();
            if (outlineIndices == null) {
                return null;
            }
            outlineIndexBuffer = RenderSystem.getDevice().createBuffer(
                    () -> "MMD outline indices " + modelHandle,
                    GpuBuffer.USAGE_INDEX | GpuBuffer.USAGE_COPY_DST, outlineIndices);
            // GPU 蒙皮不走 Iris Java 回退，描边索引上传完成后立即释放源索引引用。
            if (gpuSkinning) {
                lazyOutlineIndices.clear();
            }
            return outlineIndexBuffer;
        }

        private boolean matches(NativeRenderDataPort.MeshDescription description) {
            return vertexBuffer != null && indexBuffer != null
                    && vertexBytes == description.vertexBufferBytes()
                    && indexBytes == description.indexBufferBytes()
                    && indexCount == description.indexCount()
                    && drawCount == description.drawCommandCount()
                    && gpuSkinning == description.gpuSkinningActive()
                    && vertexStride == description.vertexStride()
                    && paletteEntryCount == description.paletteEntryCount()
                    && indexType == toGpuIndexType(description.indexType());
        }

        private void rebuildTopology(NativeRenderDataPort nativeData, CommandEncoder encoder,
                                     long modelHandle, NativeRenderDataPort.MeshDescription description) {
            closeBuffers();
            vertexBytes = description.vertexBufferBytes();
            indexBytes = description.indexBufferBytes();
            indexCount = description.indexCount();
            drawCount = description.drawCommandCount();
            gpuSkinning = description.gpuSkinningActive();
            vertexStride = description.vertexStride();
            paletteEntryCount = description.paletteEntryCount();
            indexType = toGpuIndexType(description.indexType());
            nativeIndexType = description.indexType();
            ByteBuffer indices = direct(description.indexBufferBytes());
            requireWritten("copyIndices", nativeData.copyIndices(modelHandle, indices),
                    description.indexBufferBytes());
            indices.clear().limit(description.indexBufferBytes());
            indexBuffer = RenderSystem.getDevice().createBuffer(
                    () -> "MMD static indices " + modelHandle,
                    GpuBuffer.USAGE_INDEX | GpuBuffer.USAGE_COPY_DST, indices);
            lazyOutlineIndices.reset(indices, description.indexCount(), description.indexType());
            // GPU 蒙皮不走 Iris Java 回退，无需在 GpuMesh 上重复保留 indexStaging。
            indexStaging = gpuSkinning ? null : indices;
            vertexBuffer = RenderSystem.getDevice().createBuffer(
                    () -> "MMD dynamic vertices " + modelHandle,
                    GpuBuffer.USAGE_VERTEX | GpuBuffer.USAGE_COPY_DST, description.vertexBufferBytes());
            // GPU 蒙皮路径不上传 CPU 顶点，避免常驻持有大块堆外 DirectByteBuffer；回退时按需分配。
            vertexStaging = gpuSkinning ? null : direct(description.vertexBufferBytes());
            commandStaging = direct(Math.multiplyExact(description.drawCommandCount(), NativeDrawCommand.BYTES));
            paletteStaging = direct(description.paletteBufferBytes());
            boneSlotPlan = BoneSlotPlan.EMPTY;
            commandBoneSlots = new int[0];
            boneBufferSlots = 0;
            uploadedRevision = -1L;
            latestVertexRevision = -1L;
            commandRevision = -1L;
            paletteRevision = -1L;
            commands = List.of();
            commandTextureKeys = List.of();
        }

        private static ByteBuffer direct(int bytes) {
            return ByteBuffer.allocateDirect(bytes).order(ByteOrder.LITTLE_ENDIAN);
        }

        private static IndexType toGpuIndexType(NativeRenderDataPort.IndexType type) {
            return type == NativeRenderDataPort.IndexType.SHORT
                    ? IndexType.SHORT : IndexType.INT;
        }

        private static void requireWritten(String operation, int actual, int expected) {
            if (actual != expected) {
                throw new IllegalStateException(operation + " wrote " + actual + " bytes, expected " + expected);
            }
        }

        private void closeBuffers() {
            lazyOutlineIndices.clear();
            if (vertexBuffer != null) {
                vertexBuffer.close();
                vertexBuffer = null;
            }
            if (indexBuffer != null) {
                indexBuffer.close();
                indexBuffer = null;
            }
            if (outlineIndexBuffer != null) {
                outlineIndexBuffer.close();
                outlineIndexBuffer = null;
            }
            if (boneBuffer != null) {
                boneBuffer.close();
                boneBuffer = null;
            }
            vertexStaging = null;
            indexStaging = null;
        }

        private long estimatedGpuBytes() {
            long bytes = vertexBuffer == null ? 0L : vertexBytes;
            if (indexBuffer != null) {
                bytes = Math.addExact(bytes, indexBytes);
            }
            if (outlineIndexBuffer != null) {
                bytes = Math.addExact(bytes, indexBytes);
            }
            if (boneBuffer != null) {
                bytes = Math.addExact(bytes, Math.multiplyExact((long) boneBufferSlots, BONE_SLOT_BYTES));
            }
            return bytes;
        }

        @Override
        public void close() {
            closeBuffers();
            vertexStaging = null;
            indexStaging = null;
            nativeIndexType = null;
            commandStaging = null;
            paletteStaging = null;
            boneUploadStaging = null;
            boneSlotPlan = BoneSlotPlan.EMPTY;
            commandBoneSlots = new int[0];
            boneBufferSlots = 0;
            commands = List.of();
            commandTextureKeys = List.of();
        }
    }

    private record PreparedDraw(
            MmdDrawRequest request,
            Matrix4f modelMatrix,
            GpuMesh mesh,
            NativeDrawCommand command,
            int commandIndex,
            PipelineVariant pipeline,
            GpuTextureView textureView,
            long textureViewKey,
            TextureLease textureLease,
            boolean transparent,
            double distanceSquared,
            long sequence,
            boolean outline,
            boolean guiContext,
            int irisStartQuad,
            int irisQuadCount) {
        PreparedDraw withIrisRange(int startQuad, int quadCount) {
            return new PreparedDraw(request, modelMatrix, mesh, command, commandIndex,
                    pipeline, textureView, textureViewKey, textureLease, transparent, distanceSquared,
                    sequence, outline, guiContext, startQuad, quadCount);
        }
    }

    private static final class StaticIrisCorpse implements AutoCloseable {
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

    private record FrameUniforms(
            boolean lightingEnabled,
            boolean outlineEnabled,
            int toonLevels,
            float outlineWidth,
            float outlineR,
            float outlineG,
            float outlineB,
            float shadowR,
            float shadowG,
            float shadowB,
            float rimPower,
            float rimIntensity,
            float specularPower,
            float specularIntensity,
            float modelEmission,
            int toonStyle,
            float sunDirX,
            float sunDirY,
            float sunDirZ,
            float dayFactor,
            float skyBrightness) {

        private static FrameUniforms capture() {
            float[] sunDir = new float[]{0.48F, 0.80F, 0.36F};
            float invFallback = 1.0F / (float) Math.sqrt(
                    sunDir[0] * sunDir[0] + sunDir[1] * sunDir[1] + sunDir[2] * sunDir[2]);
            sunDir[0] *= invFallback;
            sunDir[1] *= invFallback;
            sunDir[2] *= invFallback;
            float dayFactor = 1.0F;
            float skyBrightness = 1.0F;
            Minecraft mc = Minecraft.getInstance();
            if (mc != null && mc.level != null) {
                long clockTime = mc.level.getDefaultClockTime();
                computeWorldToonLightDir(clockTime, sunDir);
                dayFactor = computeDayFactor(clockTime);
                skyBrightness = 0.22F + 0.78F * dayFactor;
            }
            return new FrameUniforms(
                    ConfigManager.isLightingEnabled(),
                    ConfigManager.isToonOutlineEnabled(),
                    ConfigManager.getToonLevels(),
                    ConfigManager.getToonOutlineWidth(),
                    ConfigManager.getToonOutlineR(),
                    ConfigManager.getToonOutlineG(),
                    ConfigManager.getToonOutlineB(),
                    ConfigManager.getToonShadowR(),
                    ConfigManager.getToonShadowG(),
                    ConfigManager.getToonShadowB(),
                    ConfigManager.getToonRimPower(),
                    ConfigManager.getToonRimIntensity(),
                    ConfigManager.getToonSpecularPower(),
                    ConfigManager.getToonSpecularIntensity(),
                    ConfigManager.getModelEmission(),
                    ConfigManager.getToonStyle(),
                    sunDir[0],
                    sunDir[1],
                    sunDir[2],
                    dayFactor,
                    skyBrightness);
        }
    }
}
