// 负责把帧绘制请求批量准备并提交到 Minecraft 26.3 RenderPass。
package com.shiroha.mmdskin.client.gpu;

import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.platform.NativeImage;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.api.commands.CommandEncoder;
import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.pipeline.CompiledRenderPipeline;
import com.mojang.renderpearl.api.pipeline.IndexType;
import com.mojang.renderpearl.api.textures.AddressMode;
import com.mojang.renderpearl.api.textures.FilterMode;
import com.mojang.renderpearl.api.textures.GpuSampler;
import com.mojang.renderpearl.api.textures.GpuTexture;
import com.mojang.renderpearl.api.textures.GpuTextureView;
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
import net.minecraft.client.renderer.RenderPassLayouts;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.joml.Matrix4f;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

public final class MmdGpuDrawDevice implements MmdDrawDevice, ModelGpuMetricsPort, AutoCloseable {
    private static final Logger LOGGER = LogManager.getLogger();
    private static final Deque<TargetOverride> TARGET_OVERRIDES = new ArrayDeque<>();
    static final Comparator<DrawOrderKey> DRAW_ORDER_COMPARATOR = (a, b) -> compareDrawOrder(
            a.transparent(), a.distanceSquared(), a.outline(), a.pipeline(), a.gpuSkinning(),
            a.vertexBufferKey(), a.textureViewKey(), a.sequence(),
            b.transparent(), b.distanceSquared(), b.outline(), b.pipeline(), b.gpuSkinning(),
            b.vertexBufferKey(), b.textureViewKey(), b.sequence());
    static final int UNIFORM_BLOCK_BYTES = MmdDrawUniformPacker.UNIFORM_BLOCK_BYTES;

    private final NativeRenderDataPort nativeData;
    private final TextureRepository textures;
    private final Map<Long, GpuMesh> meshes = new HashMap<>();
    private final Map<GpuTexture, GpuTextureView> textureViews = new IdentityHashMap<>();
    private final Map<GpuTextureView, Long> textureViewIds = new IdentityHashMap<>();
    private long nextMeshId = 1L;
    private long nextTextureViewId = 1L;
    private final MmdDrawUniformPacker uniformPacker = new MmdDrawUniformPacker();
    private final IrisCorpseBatchCoordinator irisCoordinator = new IrisCorpseBatchCoordinator();
    private final SubmitState submitState = new SubmitState();
    private GpuTexture whiteTexture;
    private GpuSampler sampler;
    private ByteBuffer sharedVertexUploadStaging;
    private GpuTexture preTranslucentDepth;
    private GpuTextureView preTranslucentDepthView;
    private GpuFormat preTranslucentDepthFormat;
    private int preTranslucentDepthWidth;
    private int preTranslucentDepthHeight;
    private boolean preTranslucentDepthValid;
    private long uploadedVertexBytes;
    private long uploadCount;
    private volatile int lastFrameGpuSkinningDraws;
    private volatile int lastFrameCpuSkinningDraws;
    private volatile int lastFrameIrisRustDraws;
    private volatile int lastFrameIrisJavaDraws;
    private boolean closed;
    private volatile PendingBatch pendingWorldBatch;
    private boolean warnedInvalidBoneSlot;

    public MmdGpuDrawDevice(NativeRenderDataPort nativeData, TextureRepository textures) {
        this.nativeData = java.util.Objects.requireNonNull(nativeData, "nativeData");
        this.textures = textures;
    }

    public static void pushTargetOverride(GpuTextureView color, GpuTextureView depth) {
        RenderSystem.assertOnRenderThread();
        TARGET_OVERRIDES.push(new TargetOverride(color, depth));
    }

    public static void popTargetOverride() {
        RenderSystem.assertOnRenderThread();
        if (!TARGET_OVERRIDES.isEmpty()) {
            TARGET_OVERRIDES.pop();
        }
    }

    @Override
    public void draw(List<MmdDrawRequest> orderedRequests) {
        RenderSystem.assertOnRenderThread();
        PendingBatch batch = prepareBatch(orderedRequests);
        if (batch == null) {
            return;
        }
        if (!batch.draws.isEmpty()) {
            renderBatchInOwnPass(batch.draws, batch.fallbackView, batch.sampler,
                    batch.color, batch.depth, batch.isTargetOverride, batch.irisMode);
        } else {
            closeTextureLeases(batch.draws);
        }
        if (!batch.bypassDraws.isEmpty()) {
            renderBatchInOwnPass(batch.bypassDraws, batch.fallbackView, batch.sampler,
                    batch.color, batch.depth, batch.isTargetOverride, false);
        } else {
            closeTextureLeases(batch.bypassDraws);
        }
        if (!batch.isTargetOverride) {
            preTranslucentDepthValid = false;
        }
    }

    /** 在主 RenderPass 打开前预上传本帧世界模型顶点、骨骼调色板与 uniform 缓冲。 */
    public void prepareWorldBatch(List<MmdDrawRequest> orderedRequests) {
        RenderSystem.assertOnRenderThread();
        clearPendingWorldBatch();
        pendingWorldBatch = prepareBatch(orderedRequests);
    }

    static final class SubmitState {
        CompiledRenderPipeline lastPipeline;
        GpuTextureView lastSampler0;
        GpuTextureView lastOverlay;
        GpuTextureView lastLightmap;
        GpuBuffer lastVertexBuffer;
        GpuBuffer lastIndexBuffer;
        IndexType lastIndexType;
        GpuBuffer lastBoneBuffer;
        int lastBoneSlot = -1;
        GpuBufferSlice lastTransform;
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

    /** 在实体与水体之间把已预准备的绘制命令录制进当前打开的主 RenderPass。 */
    public boolean recordPreparedWorldBatch(RenderPass pass) {
        RenderSystem.assertOnRenderThread();
        PendingBatch batch = pendingWorldBatch;
        if (closed || batch == null || batch.recorded || pass == null || batch.draws.isEmpty()) {
            return false;
        }
        submitState.reset();
        RenderSystem.bindDefaultUniforms(pass);
        for (int index = 0; index < batch.draws.size(); index++) {
            submit(pass, batch.draws.get(index), index, batch.fallbackView, batch.sampler, batch.irisMode);
        }
        batch.recorded = true;
        return true;
    }

    /** 主 RenderPass 结束后兜底提交（若未能提前录制进主 Pass）并提交绕过 Iris 的冻结尸体批次。 */
    public void finishPendingWorldBatch() {
        RenderSystem.assertOnRenderThread();
        PendingBatch batch = pendingWorldBatch;
        pendingWorldBatch = null;
        if (batch == null) {
            return;
        }
        if (!batch.recorded && !batch.draws.isEmpty() && !closed) {
            renderBatchInOwnPass(batch.draws, batch.fallbackView, batch.sampler,
                    batch.color, batch.depth, batch.isTargetOverride, batch.irisMode);
        } else {
            closeTextureLeases(batch.draws);
        }
        if (!batch.bypassDraws.isEmpty() && !closed) {
            renderBatchInOwnPass(batch.bypassDraws, batch.fallbackView, batch.sampler,
                    batch.color, batch.depth, batch.isTargetOverride, false);
        } else {
            closeTextureLeases(batch.bypassDraws);
        }
        if (!batch.isTargetOverride) {
            preTranslucentDepthValid = false;
        }
    }

    public synchronized void clearPendingWorldBatch() {
        PendingBatch stale = pendingWorldBatch;
        pendingWorldBatch = null;
        if (stale != null) {
            closeTextureLeases(stale.draws);
            closeTextureLeases(stale.bypassDraws);
        }
    }

    /**
     * 在 Iris 绘制半透明水体之前（{@code RenderTargets.copyPreTranslucentDepth} 入口），
     * 将主渲染目标的纯固体深度缓冲快照到独立纹理，供帧末 {@code render3dHud HEAD}
     * 绘制未走 Iris 管线的 MMD 模型与冻结尸体时使用，避免水面深度裁掉水下身体。
     */
    public void snapshotPreTranslucentDepth() {
        RenderSystem.assertOnRenderThread();
        if (closed || !IrisCompatibility.isShaderPackActive() || IrisCompatibility.isShadowPass()) {
            preTranslucentDepthValid = false;
            return;
        }
        Minecraft minecraft = Minecraft.getInstance();
        if (minecraft == null || minecraft.gameRenderer == null) {
            return;
        }
        RenderTarget target = minecraft.gameRenderer.mainRenderTarget();
        if (target == null || !target.hasDepth()) {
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

    private PendingBatch prepareBatch(List<MmdDrawRequest> orderedRequests) {
        if (closed || orderedRequests.isEmpty() || !MmdRenderPipelines.isReady()) {
            return null;
        }

        // 先校验渲染目标再录制任何 GPU 上传命令，避免目标无效时早退留下未提交的 encoder 命令或前进 GpuMesh revision。
        TargetOverride override = TARGET_OVERRIDES.peek();
        boolean isTargetOverride = override != null;
        GpuTextureView color;
        GpuTextureView depth;
        if (isTargetOverride) {
            color = override.color();
            depth = override.depth();
        } else {
            RenderTarget target = Minecraft.getInstance().gameRenderer.mainRenderTarget();
            color = target.getColorTextureView();
            depth = target.hasDepth() ? target.getDepthTextureView() : null;
        }
        if (color == null || color.isClosed() || depth == null || depth.isClosed()) {
            return null;
        }

        CommandEncoder encoder = RenderSystem.getDevice().createCommandEncoder();
        GpuTexture fallback = whiteTexture(encoder);
        GpuTextureView fallbackView = textureView(fallback);
        GpuSampler boundSampler = sampler();
        MmdDrawUniformPacker.FrameUniforms uniforms = MmdDrawUniformPacker.FrameUniforms.capture();
        purgeTextureViews();
        boolean irisMode = !isTargetOverride
                && IrisCompatibility.isShaderPackActive()
                && ConfigManager.isIrisShaderEntityCompatEnabled();
        List<MmdDrawUniformPacker.PreparedDraw> draws = List.of();
        List<MmdDrawUniformPacker.PreparedDraw> bypassDraws = List.of();
        boolean submitted = false;
        try {
            draws = prepare(orderedRequests, encoder, fallback, uniforms, isTargetOverride, irisMode);
            if (draws.isEmpty()) {
                submitted = true;
                encoder.submit();
                return null;
            }
            draws.sort(MmdDrawUniformPacker.DRAW_ORDER);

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
            List<MmdDrawUniformPacker.PreparedDraw> irisDraws = draws;
            if (irisMode) {
                IrisCorpseBatchCoordinator.Result result = irisCoordinator.prepareIrisBatch(
                        nativeData, encoder, draws, uniforms, viewMatrix);
                irisDraws = result.irisDraws();
                bypassDraws = result.bypassDraws();
                irisMode = result.irisMode();
                if (!bypassDraws.isEmpty()) {
                    for (int i = 0; i < bypassDraws.size(); i++) {
                        GpuMesh bypassMesh = bypassDraws.get(i).mesh();
                        if (!bypassMesh.gpuSkinning) {
                            bypassMesh.ensureCpuVerticesUploaded(nativeData, encoder);
                        }
                    }
                    uniformPacker.writeDrawUniforms(encoder, bypassDraws, uniforms, viewMatrix);
                }
                if (!irisMode) {
                    irisCoordinator.resetActiveCounters();
                    lastFrameIrisRustDraws = 0;
                    lastFrameIrisJavaDraws = 0;
                } else {
                    lastFrameIrisRustDraws = result.totalIrisRustDraws();
                    lastFrameIrisJavaDraws = result.totalIrisJavaDraws();
                }
            } else {
                if (!isTargetOverride) {
                    irisCoordinator.clearStaticIrisCorpses();
                }
                uniformPacker.writeDrawUniforms(encoder, draws, uniforms, viewMatrix);
                irisCoordinator.resetActiveCounters();
                lastFrameIrisRustDraws = 0;
                lastFrameIrisJavaDraws = 0;
            }
            submitted = true;
            encoder.submit();
            return new PendingBatch(irisDraws, bypassDraws, fallbackView, boundSampler, color, depth, isTargetOverride, irisMode);
        } catch (RuntimeException exception) {
            closeTextureLeases(draws);
            closeTextureLeases(bypassDraws);
            if (!submitted) {
                try {
                    encoder.submit();
                } catch (RuntimeException submitFailure) {
                    exception.addSuppressed(submitFailure);
                }
            }
            throw exception;
        }
    }

    private void renderBatchInOwnPass(List<MmdDrawUniformPacker.PreparedDraw> draws,
                                      GpuTextureView fallbackView, GpuSampler boundSampler,
                                      GpuTextureView color, GpuTextureView depth,
                                      boolean isTargetOverride, boolean irisMode) {
        if (color.isClosed() || depth.isClosed()) {
            closeTextureLeases(draws);
            return;
        }
        // 在 Iris 光影激活且推迟到 render3dHud HEAD 绘制时，优先使用画水前快照的纯固体深度缓冲，
        // 既保留固体方块遮挡，又避免水面深度把水下角色身体裁掉。
        GpuTextureView passDepth = resolveWorldPassDepth(depth, isTargetOverride);
        CommandEncoder encoder = RenderSystem.getDevice().createCommandEncoder();
        try (RenderPass pass = encoder.createRenderPass(
                () -> isTargetOverride ? "MMD inventory PiP pass" : "MMD entity pass",
                RenderPassLayouts.COLOR_DEPTH,
                color,
                java.util.Optional.empty(),
                passDepth,
                java.util.OptionalDouble.empty())) {
            submitState.reset();
            RenderSystem.bindDefaultUniforms(pass);
            for (int index = 0; index < draws.size(); index++) {
                submit(pass, draws.get(index), index, fallbackView, boundSampler, irisMode);
            }
        } finally {
            encoder.submit();
            closeTextureLeases(draws);
        }
    }

    private List<MmdDrawUniformPacker.PreparedDraw> prepare(List<MmdDrawRequest> requests, CommandEncoder encoder,
                                                            GpuTexture fallback, MmdDrawUniformPacker.FrameUniforms uniforms,
                                                            boolean isTargetOverride, boolean irisMode) {
        ArrayList<MmdDrawUniformPacker.PreparedDraw> draws = new ArrayList<>();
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
                GpuMesh mesh = meshes.computeIfAbsent(request.model().modelInstanceId(),
                        ignored -> new GpuMesh(nextMeshId++, this::acquireSharedVertexUploadStaging, this::recordVertexUpload));
                mesh.prepare(nativeData, textures, encoder, request, description, deferCpuVertices);
                Matrix4f modelMatrix = request.snapshot().transform().toMatrix()
                        .scale(request.model().renderScale());
                List<NativeDrawCommand> commands = mesh.commands;
                for (int commandIndex = 0; commandIndex < commands.size(); commandIndex++) {
                    NativeDrawCommand command = commands.get(commandIndex);
                    if (!command.visible() || command.indexCount() == 0) {
                        continue;
                    }
                    TextureLease textureLease = acquireTexture(request, mesh, commandIndex, command);
                    boolean leaseStored = false;
                    try {
                        GpuTexture texture = texture(textureLease, fallback);
                        GpuTextureView resolvedView = textureView(texture);
                        long resolvedViewKey = textureViewKey(resolvedView);
                        boolean transparent = requiresTransparentPipeline(request.transparent(), command);
                        double distanceSquared = commandDistanceSquared(modelMatrix, command);
                        // 开启光影并走 Iris 实体管线时自动停用卡通渲染与描边，避免与光影冲突
                        PipelineVariant effectivePipeline = resolveEffectivePipeline(request.pipeline(), irisMode, guiContext);
                        boolean toon = MmdDrawUniformPacker.isToon(effectivePipeline);
                        draws.add(new MmdDrawUniformPacker.PreparedDraw(request, modelMatrix, mesh, command, commandIndex,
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
                            draws.add(new MmdDrawUniformPacker.PreparedDraw(request, modelMatrix, mesh, command, commandIndex,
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

    private TextureLease acquireTexture(MmdDrawRequest request, GpuMesh mesh, int commandIndex,
                                        NativeDrawCommand command) {
        if (textures == null || command.textureIndex() < 0) {
            return null;
        }
        Optional<TextureKey> cachedKey = commandIndex < mesh.commandTextureKeys.size()
                ? mesh.commandTextureKeys.get(commandIndex)
                : Optional.empty();
        if (cachedKey != null && cachedKey.isPresent()) {
            return textures.acquire(cachedKey.get()).orElse(null);
        }
        if (cachedKey != null && !mesh.commandTextureKeys.isEmpty()) {
            return null;
        }
        return textures.acquire(request.model().nativeHandle(), command.textureIndex()).orElse(null);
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

    static int compareDrawOrder(
            boolean aTransparent, double aDistanceSquared, boolean aOutline,
            PipelineVariant aPipeline, boolean aGpuSkinning,
            long aVertexBufferKey, long aTextureViewKey, long aSequence,
            boolean bTransparent, double bDistanceSquared, boolean bOutline,
            PipelineVariant bPipeline, boolean bGpuSkinning,
            long bVertexBufferKey, long bTextureViewKey, long bSequence) {
        return MmdDrawUniformPacker.compareDrawOrder(
                aTransparent, aDistanceSquared, aOutline, aPipeline, aGpuSkinning,
                aVertexBufferKey, aTextureViewKey, aSequence,
                bTransparent, bDistanceSquared, bOutline, bPipeline, bGpuSkinning,
                bVertexBufferKey, bTextureViewKey, bSequence);
    }

    static long computeIrisBatchSignatureFromInputs(List<IrisSignatureInput> inputs, int lod, int emissionQuantized) {
        ArrayList<IrisCorpseBatchCoordinator.IrisSignatureInput> mapped = new ArrayList<>(inputs.size());
        for (int i = 0; i < inputs.size(); i++) {
            IrisSignatureInput in = inputs.get(i);
            mapped.add(new IrisCorpseBatchCoordinator.IrisSignatureInput(
                    in.modelInstanceId(),
                    in.firstIndex(),
                    in.indexCount(),
                    in.gpuSkinning(),
                    in.materialRevision(),
                    in.packedLight()));
        }
        return IrisCorpseBatchCoordinator.computeIrisBatchSignatureFromInputs(mapped, lod, emissionQuantized);
    }

    private void submit(RenderPass pass, MmdDrawUniformPacker.PreparedDraw draw, int slot,
                        GpuTextureView fallbackView, GpuSampler boundSampler, boolean irisMode) {
        NativeDrawCommand command = draw.command();
        GpuMesh mesh = draw.mesh();
        if (irisMode) {
            if (draw.irisQuadCount() <= 0) {
                return;
            }
            GpuTextureView view = draw.textureView() == null || draw.textureView().isClosed()
                    ? fallbackView : draw.textureView();
            irisCoordinator.submitDraw(pass, draw, slot, view, boundSampler, submitState);
            return;
        }
        CompiledRenderPipeline pipeline = MmdRenderPipelines.compiledPipeline(draw.pipeline(), mesh.gpuSkinning);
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
        pass.setUniform(MmdRenderPipelines.MMD_UNIFORMS_BLOCK, uniformPacker.uniformSlice(slot));
        if (mesh.gpuSkinning && mesh.boneBuffer != null) {
            int boneSlot = draw.commandIndex() < mesh.commandBoneSlots.length
                    ? mesh.commandBoneSlots[draw.commandIndex()] : -1;
            if (boneSlot < 0) {
                if (!warnedInvalidBoneSlot) {
                    warnedInvalidBoneSlot = true;
                    LOGGER.warn("跳过骨骼调色板槽位无效的 GPU 蒙皮绘制命令: commandIndex={}, slots={}",
                            draw.commandIndex(), mesh.commandBoneSlots.length);
                }
                return;
            }
            if (submitState.lastBoneBuffer != mesh.boneBuffer || submitState.lastBoneSlot != boneSlot) {
                pass.setUniform(MmdRenderPipelines.MMD_BONES_BLOCK,
                        mesh.boneBuffer.slice((long) boneSlot * GpuMesh.BONE_SLOT_BYTES, GpuMesh.BONE_SLOT_BYTES));
                submitState.lastBoneBuffer = mesh.boneBuffer;
                submitState.lastBoneSlot = boneSlot;
            }
        }
        GpuTextureView view = draw.textureView() == null || draw.textureView().isClosed()
                ? fallbackView : draw.textureView();
        if (view != null && !view.isClosed() && submitState.lastSampler0 != view) {
            pass.setUniform("Sampler0", view, boundSampler);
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

    static void computeWorldToonLightDir(long clockTime, float[] out) {
        MmdDrawUniformPacker.computeWorldToonLightDir(clockTime, out);
    }

    static float computeDayFactor(long clockTime) {
        return MmdDrawUniformPacker.computeDayFactor(clockTime);
    }

    static float computeSkyBrightness(long clockTime) {
        return MmdDrawUniformPacker.computeSkyBrightness(clockTime);
    }

    static float encodeToonStyleFlag(boolean anime, boolean face, float sunStrength) {
        return MmdDrawUniformPacker.encodeToonStyleFlag(anime, face, sunStrength);
    }

    static float computeToonReliefStrength(float sunStrength, float blockStrength) {
        return MmdDrawUniformPacker.computeToonReliefStrength(sunStrength, blockStrength);
    }

    static int boostPackedLight(int packedLight, float emission) {
        return MmdDrawUniformPacker.boostPackedLight(packedLight, emission);
    }

    static float lightFactor(int packedLight, float skyBrightness) {
        return MmdDrawUniformPacker.lightFactor(packedLight, skyBrightness);
    }

    private static double commandDistanceSquared(Matrix4f modelMatrix, NativeDrawCommand command) {
        float lx = command.centerX();
        float ly = command.centerY();
        float lz = command.centerZ();
        float cx = modelMatrix.m00() * lx + modelMatrix.m10() * ly + modelMatrix.m20() * lz + modelMatrix.m30();
        float cy = modelMatrix.m01() * lx + modelMatrix.m11() * ly + modelMatrix.m21() * lz + modelMatrix.m31();
        float cz = modelMatrix.m02() * lx + modelMatrix.m12() * ly + modelMatrix.m22() * lz + modelMatrix.m32();
        return (double) cx * cx + (double) cy * cy + (double) cz * cz;
    }

    static PipelineVariant resolveEffectivePipeline(PipelineVariant requested, boolean irisMode, boolean guiContext) {
        if (irisMode && !guiContext && MmdDrawUniformPacker.isToon(requested)) {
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
        if (MmdDrawUniformPacker.isToon(requested)) {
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
            image.writeToGpuTexture(encoder, whiteTexture);
        }
        return whiteTexture;
    }

    private GpuSampler sampler() {
        if (sampler == null || sampler.isClosed()) {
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

    private static void closeTextureLeases(List<MmdDrawUniformPacker.PreparedDraw> draws) {
        for (MmdDrawUniformPacker.PreparedDraw draw : draws) {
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
        irisCoordinator.releaseModel(modelInstanceId);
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
        clearPendingWorldBatch();
        releasePreTranslucentDepth();
        irisCoordinator.close();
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
        uniformPacker.close();
        sharedVertexUploadStaging = null;
    }

    static boolean commandsTopologyChanged(List<NativeDrawCommand> previous, List<NativeDrawCommand> current) {
        return GpuMesh.commandsTopologyChanged(previous, current);
    }

    static BoneSlotPlan buildBoneSlotPlan(List<NativeDrawCommand> commands, int paletteBytes, int boneSlotBytes) {
        GpuMesh.BoneSlotPlan plan = GpuMesh.buildBoneSlotPlan(commands, paletteBytes, boneSlotBytes);
        return plan == GpuMesh.BoneSlotPlan.EMPTY
                ? BoneSlotPlan.EMPTY
                : new BoneSlotPlan(plan.commandSlots(), plan.slotOffsets(), plan.slotCounts(), plan.uniqueSlotCount());
    }

    static BonePaletteBatchSpan packUniqueBonePalettes(ByteBuffer paletteStaging, int paletteBytes,
                                                       BoneSlotPlan plan, int boneSlotBytes,
                                                       ByteBuffer target) {
        GpuMesh.BoneSlotPlan inner = plan == null
                ? null
                : new GpuMesh.BoneSlotPlan(plan.commandSlots(), plan.slotOffsets(), plan.slotCounts(), plan.uniqueSlotCount());
        GpuMesh.BonePaletteBatchSpan span = GpuMesh.packUniqueBonePalettes(
                paletteStaging, paletteBytes, inner, boneSlotBytes, target);
        return span == GpuMesh.BonePaletteBatchSpan.EMPTY
                ? BonePaletteBatchSpan.EMPTY
                : new BonePaletteBatchSpan(span.firstSlot(), span.totalBytes(), span.packed());
    }

    static BonePaletteBatchSpan packBonePaletteBatch(ByteBuffer paletteStaging, int paletteBytes,
                                                     List<NativeDrawCommand> commands, int boneSlotBytes,
                                                     ByteBuffer target) {
        GpuMesh.BonePaletteBatchSpan span = GpuMesh.packBonePaletteBatch(
                paletteStaging, paletteBytes, commands, boneSlotBytes, target);
        return span == GpuMesh.BonePaletteBatchSpan.EMPTY
                ? BonePaletteBatchSpan.EMPTY
                : new BonePaletteBatchSpan(span.firstSlot(), span.totalBytes(), span.packed());
    }

    record BoneSlotPlan(int[] commandSlots, int[] slotOffsets, int[] slotCounts, int uniqueSlotCount) {
        static final BoneSlotPlan EMPTY = new BoneSlotPlan(new int[0], new int[0], new int[0], 0);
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

    private static final class PendingBatch {
        final List<MmdDrawUniformPacker.PreparedDraw> draws;
        final List<MmdDrawUniformPacker.PreparedDraw> bypassDraws;
        final GpuTextureView fallbackView;
        final GpuSampler sampler;
        final GpuTextureView color;
        final GpuTextureView depth;
        final boolean isTargetOverride;
        final boolean irisMode;
        boolean recorded;

        PendingBatch(List<MmdDrawUniformPacker.PreparedDraw> draws,
                     List<MmdDrawUniformPacker.PreparedDraw> bypassDraws,
                     GpuTextureView fallbackView, GpuSampler sampler,
                     GpuTextureView color, GpuTextureView depth, boolean isTargetOverride, boolean irisMode) {
            this.draws = draws;
            this.bypassDraws = bypassDraws;
            this.fallbackView = fallbackView;
            this.sampler = sampler;
            this.color = color;
            this.depth = depth;
            this.isTargetOverride = isTargetOverride;
            this.irisMode = irisMode;
        }
    }

    private record TargetOverride(GpuTextureView color, GpuTextureView depth) {
    }
}
