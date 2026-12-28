// 负责 MmdUniforms UBO 打包、绘制顺序比较、光照方向与材质色彩计算。
package com.shiroha.mmdskin.client.gpu;

import com.mojang.blaze3d.buffers.Std140Builder;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.api.commands.CommandEncoder;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import com.shiroha.mmdskin.bridge.render.NativeDrawCommand;
import com.shiroha.mmdskin.client.draw.MmdDrawRequest;
import com.shiroha.mmdskin.client.draw.PipelineVariant;
import com.shiroha.mmdskin.client.texture.TextureLease;
import com.shiroha.mmdskin.config.ConfigManager;
import net.minecraft.client.Minecraft;
import net.minecraft.util.Mth;
import org.joml.Matrix4f;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Comparator;
import java.util.List;

final class MmdDrawUniformPacker implements AutoCloseable {
    private static final Matrix4f IDENTITY_MATRIX = new Matrix4f();
    private static final float LOCAL_BLOCK_LIGHT_DIR_X = 0.36F / 1.00F;
    private static final float LOCAL_BLOCK_LIGHT_DIR_Y = 0.84F / 1.00F;
    private static final float LOCAL_BLOCK_LIGHT_DIR_Z = 0.40F / 1.00F;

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

    static final Comparator<PreparedDraw> DRAW_ORDER = (a, b) -> compareDrawOrder(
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
     * UBO 槽位的**步长**（不是内容大小）。内容固定 240 字节，但槽位偏移必须按设备的
     * {@code minUniformBufferOffsetAlignment} 对齐——vanilla 的
     * {@code DynamicGpuDataStorageMapped} 就是这么取整的（内容 240、步长 256）。
     * 步长不对齐时第 2 个 draw 之后的偏移不是对齐倍数，同帧多个模型的材质参数会串台。
     */
    private int uniformStride;
    private GpuBuffer uniformBuffer;
    private ByteBuffer uniformStaging;

    /**
     * 把整帧所有 draw 的 MmdUniforms uniform block 连续打包进 staging buffer，
     * 整帧仅提交 1 次 {@code encoder.writeToBuffer(...)}（避免逐 draw 细碎提交）。
     */
    void writeDrawUniforms(CommandEncoder encoder, List<PreparedDraw> draws,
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
    int uniformStride() {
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

    GpuBufferSlice uniformSlice(int slot) {
        int stride = uniformStride();
        return uniformBuffer.slice((long) slot * stride, stride);
    }

    @Override
    public void close() {
        if (uniformBuffer != null) {
            uniformBuffer.close();
            uniformBuffer = null;
        }
        uniformStaging = null;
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

    static void materialColor(int packed, float[] out) {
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

    static boolean isToon(PipelineVariant variant) {
        return variant == PipelineVariant.TOON
                || variant == PipelineVariant.TOON_DOUBLE_SIDED
                || variant == PipelineVariant.TOON_TRANSLUCENT
                || variant == PipelineVariant.TOON_TRANSLUCENT_DOUBLE_SIDED;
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

    record PreparedDraw(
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

    record FrameUniforms(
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

        static FrameUniforms capture() {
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
