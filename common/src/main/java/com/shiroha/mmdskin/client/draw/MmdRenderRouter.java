// 负责决定 MMD 接管或原版回退并把模型提交到 Frame Queue。
package com.shiroha.mmdskin.client.draw;

import com.mojang.blaze3d.vertex.PoseStack;
import com.shiroha.mmdskin.client.MmdClientRenderRuntime;
import com.shiroha.mmdskin.client.frame.MmdRenderSnapshot;
import com.shiroha.mmdskin.client.frame.ModelTransform;
import com.shiroha.mmdskin.client.gpu.MmdRenderPipelines;
import com.shiroha.mmdskin.client.model.MmdModelInstance;
import com.shiroha.mmdskin.client.model.ModelKey;
import com.shiroha.mmdskin.compat.iris.IrisCompatibility;
import com.shiroha.mmdskin.config.ConfigManager;
import com.shiroha.mmdskin.player.ragdoll.RagdollManager;
import com.shiroha.mmdskin.player.runtime.SleepPhysicsController;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.SubmitNodeCollector;
import net.minecraft.client.renderer.entity.state.AvatarRenderState;
import net.minecraft.world.entity.Pose;
import org.joml.Matrix4f;

public final class MmdRenderRouter {
    private MmdRenderRouter() {
    }

    public static Result route(MmdRenderSnapshot extractedSnapshot, PoseStack poseStack,
                               int packedLight, boolean compatibilityConflict) {
        return route(extractedSnapshot, poseStack, null, null, packedLight, compatibilityConflict);
    }

    public static Result routePlayer(MmdRenderSnapshot extractedSnapshot, AvatarRenderState playerState,
                                     PoseStack poseStack, SubmitNodeCollector buffers,
                                     int packedLight, boolean compatibilityConflict) {
        return route(extractedSnapshot, poseStack, playerState, buffers, packedLight, compatibilityConflict);
    }

    private static Result route(MmdRenderSnapshot extractedSnapshot, PoseStack poseStack,
                                AvatarRenderState playerState, SubmitNodeCollector buffers,
                                int packedLight, boolean compatibilityConflict) {
        if (IrisCompatibility.isShadowPass()) {
            return ConfigManager.isIrisSuppressVanillaShadow() ? Result.SUPPRESSED : Result.FALLTHROUGH;
        }
        if (extractedSnapshot == null || compatibilityConflict || !MmdRenderPipelines.isReady()) {
            return Result.FALLTHROUGH;
        }
        if (!extractedSnapshot.rendersBody() && !extractedSnapshot.glowing()) {
            return Result.FALLTHROUGH;
        }
        // 尸体模型就绪后，本体不再绘制——否则死亡瞬间会同时看到本体和尸体两重身影。
        // （1.20.1 是在 MobReplacementRenderer / PlayerMixinDelegate 里做同样的判定。）
        if (RagdollManager.getInstance().shouldSuppressEntityRender(extractedSnapshot.entityId())) {
            return Result.SUPPRESSED;
        }

        MmdClientRenderRuntime runtime = MmdClientRenderRuntime.currentIfInstalled().orElse(null);
        if (runtime == null) {
            return Result.FALLTHROUGH;
        }
        boolean isInventory = runtime.inventory().active()
                || extractedSnapshot.context() == MmdRenderSnapshot.Context.INVENTORY;
        // 物品栏预览直接复用 ENTITY 实例，避免额外加载一套 native 模型、Bullet3 物理世界与 GPU 缓冲，
        // 也消除首次打开背包时因异步加载导致的 Steve 闪烁。
        ModelKey targetKey = isInventory
                ? extractedSnapshot.modelKey().withUsage(ModelKey.Usage.ENTITY)
                : extractedSnapshot.modelKey();
        // 加载前距离闸门：太远、而且还没加载的模型直接不加载。
        // 不 acquire 就不会触发 PMX 解析 + 独立 Bullet 物理世界 + 4 个 GPU buffer——
        // "模型一多就严重卡顿"的根因就在这里（每个实体一份完整 native 模型）。
        // 只挡"还没加载"的：已经加载的继续正常渲染，走近时不会闪回原版皮肤。
        if (!isInventory
                && !runtime.models().isLoaded(targetKey)
                && exceedsModelLoadDistance(extractedSnapshot.cameraDistanceSquared())) {
            return Result.FALLTHROUGH;
        }
        var lease = runtime.acquire(targetKey).orElse(null);
        if (lease == null) {
            return Result.FALLTHROUGH;
        }
        if (!isInventory && runtime.firstPerson().defersWorldRoute(extractedSnapshot.entityId())) {
            lease.close();
            return Result.DEFERRED_LOCAL;
        }
        boolean queued = false;
        try {
            var model = lease.instance();
            Matrix4f modelMatrix = new Matrix4f(poseStack.last().pose())
                    .rotateY((float) Math.toRadians(-extractedSnapshot.pose().bodyYaw()));
            MmdRenderSnapshot snapshot = extractedSnapshot.withRenderTransform(
                    ModelTransform.from(modelMatrix), packedLight);
            if (isInventory && snapshot.context() != MmdRenderSnapshot.Context.INVENTORY) {
                snapshot = snapshot.withContext(MmdRenderSnapshot.Context.INVENTORY);
            }
            // 视锥体剔除（实验性开关）：豁免物品栏与本地活人玩家，跳过视野外远距模型的物理与蒙皮更新。
            boolean isLocalPlayer = false;
            if (!isInventory) {
                var mc = Minecraft.getInstance();
                var localPlayer = mc != null ? mc.player : null;
                isLocalPlayer = localPlayer != null && localPlayer.getUUID().equals(snapshot.entityId());
                if (!isLocalPlayer && ConfigManager.isFrustumCullingEnabled()
                        && !com.shiroha.mmdskin.compat.iris.IrisCompatibility.isShadowPass()
                        && mc != null && mc.gameRenderer != null) {
                    var camera = mc.gameRenderer.mainCamera();
                    if (camera != null && camera.isInitialized()) {
                        var look = net.minecraft.world.phys.Vec3.directionFromRotation(camera.xRot(), camera.yRot());
                        double cosHalfFov = computeCullingCosHalfFov(mc);
                        if (!isLikelyInView(modelMatrix.m30(), modelMatrix.m31(), modelMatrix.m32(),
                                look.x, look.y, look.z, snapshot.cameraDistanceSquared(), cosHalfFov)) {
                            model.setPhysicsEnabled(false);
                            runtime.frameUpdater().markCulled(model);
                            return Result.SUPPRESSED;
                        }
                    }
                }
                // 超出 maxVisibleModelsPerFrame 的模型统一按带迟滞带与稳定平局键的可见集合提前跳过，
                // 避免在 FrameRenderQueue 重复错帧截断或白算一轮 CPU/Rust 开销；
                // 使用 markSkipped 而不是 markCulled，防止边界闪烁击穿动画 LOD 降频。
                int maxVisible = ConfigManager.getMaxVisibleModelsPerFrame();
                if (!isLocalPlayer && maxVisible > 0
                        && !runtime.physicsBudget().isVisibleAllowed(model.modelInstanceId())) {
                    runtime.physicsBudget().record(model.modelInstanceId(), snapshot.cameraDistanceSquared(), false);
                    model.setPhysicsEnabled(false);
                    runtime.frameUpdater().markSkipped(model);
                    return Result.SUPPRESSED;
                }
            }
            // 物理 LOD + 每帧最大物理模型数预算（本地活人玩家始终优先获得配额）。
            if (!isInventory) {
                applyPhysicsLod(runtime, model, snapshot, isLocalPlayer);
            }
            // 动画 LOD 只在世界上下文开启：物品栏预览是近距离特写，
            // 按世界相机距离降频会让预览看起来一顿一顿的。
            boolean animationLod = !isInventory
                    && snapshot.context() == MmdRenderSnapshot.Context.WORLD;
            boolean isRiding = !isInventory && Float.isFinite(snapshot.ridingSeatAnchorY());
            model.setRidingMode(isRiding);
            boolean highPrecisionEnabled = ConfigManager.isHighPrecisionModelLimitEnabled();
            int highPrecisionLimit = highPrecisionEnabled ? ConfigManager.getHighPrecisionModelLimit() : 0;
            int budgetRank = (!isInventory && highPrecisionEnabled)
                    ? runtime.physicsBudget().rankOf(model.modelInstanceId())
                    : -1;
            boolean allowDynamicMorphs = shouldEvaluateAnimationMorphs(
                    isInventory, isLocalPlayer, highPrecisionEnabled, budgetRank, highPrecisionLimit);
            model.setAnimationMorphEvaluationEnabled(allowDynamicMorphs);
            int extraInterval = 1;
            if (animationLod && highPrecisionEnabled) {
                extraInterval = com.shiroha.mmdskin.client.frame.MmdFrameUpdater.computeEffectiveInterval(
                        1, budgetRank, true, highPrecisionLimit);
            }
            if (isInventory) {
                runtime.frameUpdater().updateOnce(
                        runtime.frameId(), model, snapshot, runtime.frameDeltaSeconds(), false, extraInterval);
            } else {
                // 世界实体走两段拆分：Phase 1 在主线程同步更新主骨骼（手持物/骑乘 0 延迟），
                // Phase 2（独立 Bullet3 物理 + 蒙皮）攒到 prepareWorldFrame 一次 JNI 并行推进。
                runtime.frameUpdater().updateOncePrePhysics(
                        runtime.frameId(), model, snapshot, runtime.frameDeltaSeconds(), animationLod, extraInterval);
            }
            // 骑乘/坐下时在骨骼更新完成后，根据本帧臀部骨骼高度动态对齐载具坐点（不写死偏移，兼容高矮模型与任意缩放）
            float seatOffsetY = 0.0F;
            if (isRiding) {
                seatOffsetY = model.computeRidingSeatOffsetY(snapshot.ridingSeatAnchorY());
                if (seatOffsetY != 0.0F) {
                    modelMatrix.translateLocal(0.0F, seatOffsetY, 0.0F);
                    snapshot = snapshot.withRenderTransform(ModelTransform.from(modelMatrix), packedLight);
                }
            }
            PipelineVariant pipeline = choosePipeline(snapshot);
            MmdDrawRequest request = new MmdDrawRequest(
                    model, snapshot, pipeline,
                    snapshot.visibility() == MmdRenderSnapshot.Visibility.TRANSLUCENT);
            if (runtime.inventory().active()) {
                // GUI 实体预览（背包里的玩家模型）走背包自己的队列。
                //
                // 这里必须看**当前**会话是否活跃，而不是快照里采集时记下的上下文：
                // 26.x 的背包预览是"先提取渲染状态、稍后在 GUI 阶段再提交"两段，
                // 提交时采集阶段的会话早就关了，按快照上下文走会直接抛
                // "inventory render session is not active" 把游戏带崩。
                runtime.inventory().enqueue(request, lease);
            } else {
                runtime.frameQueue().enqueue(request, lease);
            }
            queued = true;
            if (playerState != null && buffers != null) {
                if (seatOffsetY != 0.0F) {
                    poseStack.pushPose();
                    try {
                        poseStack.translate(0.0F, seatOffsetY, 0.0F);
                        MmdHeldItemRenderer.render(playerState, model, poseStack, buffers,
                                packedLight, snapshot.pose().bodyYaw(), isInventory);
                    } finally {
                        poseStack.popPose();
                    }
                } else {
                    MmdHeldItemRenderer.render(playerState, model, poseStack, buffers,
                            packedLight, snapshot.pose().bodyYaw(), isInventory);
                }
            }
            return Result.QUEUED;
        } finally {
            if (!queued) {
                lease.close();
            }
        }
    }

    /**
     * 加载距离闸门判定。
     *
     * <p>{@code modelLoadMaxDistance} &lt;= 0 表示不限制（闸门关闭，等价于旧行为）。
     */
    private static boolean exceedsModelLoadDistance(double cameraDistanceSquared) {
        float maxDistance = ConfigManager.getModelLoadMaxDistance();
        if (maxDistance <= 0.0F) {
            return false;
        }
        return cameraDistanceSquared > (double) maxDistance * maxDistance;
    }

    /**
     * 物理 LOD：超出 {@code physicsLodMaxDistance} 的模型关掉 MMD 物理，
     * 回到范围内再打开。
     *
     * <p>关掉的是发饰/裙摆这类次级运动的 Bullet 步进，主体骨骼动画不受影响。
     * 引擎侧已有 per-model 开关（SetPhysicsEnabled），不需要改 Rust。
     *
     * <p>只在实体路径调用：尸体路径有自己的冻结/启物理逻辑，两边同时写会打架。
     */
    private static final double DEFAULT_CULLING_COS_HALF_FOV = Math.cos(Math.toRadians(68.0D));

    /**
     * 安全圆锥视锥判定（含近距 3 格、横向 FOV + 20° 余量与 2.5 格投影边距，防止快速转头或大裙摆边缘误裁）。
     */
    public static boolean isLikelyInView(double relX, double relY, double relZ,
                                         double lookX, double lookY, double lookZ,
                                         double distanceSquared) {
        return isLikelyInView(relX, relY, relZ, lookX, lookY, lookZ,
                distanceSquared, DEFAULT_CULLING_COS_HALF_FOV);
    }

    public static boolean isLikelyInView(double relX, double relY, double relZ,
                                         double lookX, double lookY, double lookZ,
                                         double distanceSquared, double cosHalfFov) {
        if (!Double.isFinite(distanceSquared) || distanceSquared <= 9.0D) {
            return true;
        }
        double dist = Math.sqrt(distanceSquared);
        double dot = relX * lookX + relY * lookY + relZ * lookZ;
        if (dot < -2.5D) {
            return false;
        }
        double clampedCos = Double.isFinite(cosHalfFov) ? Math.clamp(cosHalfFov, -1.0D, 1.0D) : 0.0D;
        return dot >= clampedCos * dist - 2.5D;
    }

    private static double computeCullingCosHalfFov(Minecraft mc) {
        double vFovDeg = 70.0D;
        double aspect = 16.0D / 9.0D;
        if (mc != null && mc.options != null) {
            vFovDeg = Math.clamp(mc.options.fov().get(), 30, 110);
        }
        if (mc != null && mc.getWindow() != null) {
            int w = mc.getWindow().getWidth();
            int h = mc.getWindow().getHeight();
            if (w > 0 && h > 0) {
                aspect = Math.clamp((double) w / (double) h, 0.75D, 3.5D);
            }
        }
        double halfVFovRad = Math.toRadians(vFovDeg * 0.5D);
        double halfHFovRad = Math.atan(Math.tan(halfVFovRad) * aspect);
        double paddedRad = Math.min(Math.toRadians(88.0D), halfHFovRad + Math.toRadians(20.0D));
        return Math.cos(paddedRad);
    }

    private static void applyPhysicsLod(MmdClientRenderRuntime runtime,
                                        MmdModelInstance model,
                                        MmdRenderSnapshot snapshot,
                                        boolean isLocalPlayer) {
        float maxDistance = ConfigManager.getPhysicsLodMaxDistance();
        double distanceSquared = snapshot.cameraDistanceSquared();
        // maxDistance <= 0 = 不做 LOD：物理保持开启（也用于把之前被关掉的模型恢复回来）。
        boolean withinRange = maxDistance <= 0.0F
                || distanceSquared <= (double) maxDistance * maxDistance;
        // 无论是否超出物理距离，都记入排名表，避免远距模型 rankOf==-1 误绕过同屏高精度上限。
        runtime.physicsBudget().record(model.modelInstanceId(), distanceSquared, isLocalPlayer);
        boolean allowed = withinRange && (isLocalPlayer || runtime.physicsBudget().isAllowed(model.modelInstanceId()));
        boolean sleeping = snapshot.pose().pose() == Pose.SLEEPING;
        SleepPhysicsController.Decision sleepDecision = SleepPhysicsController.getInstance()
                .update(snapshot.entityId(), sleeping, System.nanoTime());
        if (sleepDecision == SleepPhysicsController.Decision.PAUSE_NOW
                || sleepDecision == SleepPhysicsController.Decision.SUPPRESS) {
            model.setPhysicsEnabled(false);
            return;
        }
        if (sleepDecision == SleepPhysicsController.Decision.RESUME_NOW && allowed) {
            model.resetPhysics();
        }
        model.setPhysicsEnabled(allowed);
    }

    static boolean shouldEvaluateAnimationMorphs(boolean isInventory, boolean isLocalPlayer,
                                                 boolean highPrecisionLimitEnabled,
                                                 int budgetRank, int highPrecisionLimit) {
        return isInventory || isLocalPlayer || !highPrecisionLimitEnabled
                || highPrecisionLimit <= 0 || budgetRank < 0 || budgetRank < highPrecisionLimit;
    }

    private static PipelineVariant choosePipeline(MmdRenderSnapshot snapshot) {
        if (snapshot.glowing() && !snapshot.rendersBody()) {
            return PipelineVariant.GLOWING;
        }
        if (ConfigManager.isToonRenderingEnabled()) {
            return PipelineVariant.TOON;
        }
        return snapshot.visibility() == MmdRenderSnapshot.Visibility.TRANSLUCENT
                ? PipelineVariant.TRANSLUCENT
                : PipelineVariant.OPAQUE;
    }

    public enum Result {
        /** 交回原版渲染。 */
        FALLTHROUGH,
        /** MMD 模型已入队，原版主体不再绘制。 */
        QUEUED,
        /** 本地第一人称推迟到专门的通道渲染。 */
        DEFERRED_LOCAL,
        /** 尸体已接管，本体整体不画（原版主体也不画）。 */
        SUPPRESSED
    }
}
