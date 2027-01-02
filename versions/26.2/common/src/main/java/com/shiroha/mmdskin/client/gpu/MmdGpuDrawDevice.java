// 负责把帧绘制请求批量准备并提交到 Minecraft 26.2 RenderPass。
package com.shiroha.mmdskin.client.gpu;

import com.mojang.blaze3d.GpuFormat;
import com.mojang.blaze3d.IndexType;
import com.mojang.blaze3d.buffers.GpuBuffer;
import com.mojang.blaze3d.buffers.GpuBufferSlice;
import com.mojang.blaze3d.pipeline.RenderPipeline;
import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.platform.NativeImage;
import com.mojang.blaze3d.systems.CommandEncoder;
import com.mojang.blaze3d.systems.RenderPass;
import com.mojang.blaze3d.systems.RenderSystem;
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
    private volatile boolean lastWorldFrameHadBypassDraws;
    private long uploadedVertexBytes;
    private long uploadCount;
    private volatile int lastFrameGpuSkinningDraws;
    private volatile int lastFrameCpuSkinningDraws;
    private volatile int lastFrameIrisRustDraws;
    private volatile int lastFrameIrisJavaDraws;
    private boolean warnedInvalidBoneSlot;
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
        MmdDrawUniformPacker.FrameUniforms uniforms = MmdDrawUniformPacker.FrameUniforms.capture();
        boolean irisMode = !isTargetOverride
                && IrisCompatibility.isShaderPackActive()
                && ConfigManager.isIrisShaderEntityCompatEnabled();
        List<MmdDrawUniformPacker.PreparedDraw> draws = prepare(
                orderedRequests, encoder, fallback, uniforms, isTargetOverride, irisMode);
        if (draws.isEmpty()) {
            encoder.submit();
            return;
        }
        draws.sort(MmdDrawUniformPacker.DRAW_ORDER);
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
        List<MmdDrawUniformPacker.PreparedDraw> irisDraws;
        List<MmdDrawUniformPacker.PreparedDraw> bypassDraws;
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
            irisDraws = List.of();
            bypassDraws = draws;
            irisCoordinator.resetActiveCounters();
            lastFrameIrisRustDraws = 0;
            lastFrameIrisJavaDraws = 0;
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
}
