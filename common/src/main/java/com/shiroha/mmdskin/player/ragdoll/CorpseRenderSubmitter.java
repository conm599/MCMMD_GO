/* 文件职责：负责布娃娃尸体的帧渲染贡献、软物理预算/LOD 推进、光照采样、管线选择与第一人称尸体头部相机位姿解算。 */
package com.shiroha.mmdskin.player.ragdoll;

import com.shiroha.mmdskin.client.MmdClientRenderRuntime;
import com.shiroha.mmdskin.client.animation.MmdAnimationIntent;
import com.shiroha.mmdskin.client.draw.MmdDrawRequest;
import com.shiroha.mmdskin.client.draw.PipelineVariant;
import com.shiroha.mmdskin.client.firstperson.FirstPersonCamera;
import com.shiroha.mmdskin.client.frame.MmdEntityPose;
import com.shiroha.mmdskin.client.frame.MmdModelFramePreparation;
import com.shiroha.mmdskin.client.frame.MmdModelMotion;
import com.shiroha.mmdskin.client.frame.MmdRenderSnapshot;
import com.shiroha.mmdskin.client.frame.ModelTransform;
import com.shiroha.mmdskin.client.model.MmdModelInstance;
import com.shiroha.mmdskin.config.ConfigManager;
import net.minecraft.client.Camera;
import net.minecraft.client.CameraType;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.util.LightCoordsUtil;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.Vec3;
import org.joml.Matrix4f;
import org.joml.Quaternionf;

import java.util.Collection;
import java.util.Optional;
import java.util.function.BooleanSupplier;
import java.util.function.Function;

final class CorpseRenderSubmitter {
    private static final double RENDER_CULL_DISTANCE_SQ = 64.0 * 64.0;

    @FunctionalInterface
    interface SharedWorldStepper {
        void step(long frameId, float deltaSeconds);
    }

    private final float[] corpseHeadPoseBuf = new float[8];

    static boolean shouldEnableCorpseSoftPhysics(boolean frozen, boolean withinRange, boolean budgetAllowed) {
        return !frozen && withinRange && budgetAllowed;
    }

    void contribute(Collection<CorpseRecord> corpses,
                    double cameraX, double cameraY, double cameraZ,
                    long frameId, float deltaSeconds,
                    BooleanSupplier deathCamObserving,
                    SharedWorldStepper sharedWorldStepper) {
        if (corpses.isEmpty()) {
            return;
        }
        MmdClientRenderRuntime runtime = MmdClientRenderRuntime.currentIfInstalled().orElse(null);
        if (runtime == null) {
            return;
        }
        if (ConfigManager.isRagdollWorldInteractionEnabled()) {
            sharedWorldStepper.step(frameId, deltaSeconds);
        }
        Minecraft minecraft = Minecraft.getInstance();
        Camera camera = minecraft != null && minecraft.gameRenderer != null
                ? minecraft.gameRenderer.mainCamera()
                : null;
        Vec3 lookVector = camera != null && camera.isInitialized()
                ? Vec3.directionFromRotation(camera.xRot(), camera.yRot())
                : null;
        for (CorpseRecord corpse : corpses) {
            if (!corpse.renderReady || corpse.model == null) {
                continue;
            }
            MmdModelInstance instance = corpse.model;
            if (instance.handle() == 0L) {
                continue;
            }
            double dx = corpse.x - cameraX;
            double dy = corpse.y - cameraY;
            double dz = corpse.z - cameraZ;
            double cdx = corpse.centerX - cameraX;
            double cdy = corpse.centerY - cameraY;
            double cdz = corpse.centerZ - cameraZ;
            double distanceSquared = cdx * cdx + cdy * cdy + cdz * cdz;
            boolean visible = distanceSquared <= RENDER_CULL_DISTANCE_SQ;
            if (!visible && corpse.physicsFrozen) {
                continue;
            }

            Matrix4f transform = new Matrix4f()
                    .translation((float) dx, (float) dy, (float) dz)
                    .rotateY((float) Math.toRadians(-corpse.yawDegrees));
            MmdRenderSnapshot snapshot = buildCorpseSnapshot(corpse, transform, distanceSquared);
            corpse.model.setFirstPersonMode(isLocalCorpseFirstPersonHeadFollowActive(corpse, minecraft, deathCamObserving));
            if (corpse.physicsFrozen) {
                // 冻结尸体不再走 advanceCorpseSimulation，但仍需跟随光影开关同步蒙皮后端：
                // 否则关闭光影时冻结的 GPU 蒙皮尸体会滞留在 bypassDraws，被 Iris 重定向着色器导致顶点爆裂。
                instance.setGpuSkinningEnabled(MmdModelFramePreparation.shouldUseGpuSkinning());
            }
            // 无论是否进入视锥都要推进模型：26.3 的动画/物理推进发生在 UpdateModel 里，
            // 只在绘制时推进的话，远离视线的尸体骨骼会一直停在绑定姿势（T-pose），
            // 后面按"2 秒兜底"启物理就会按 T-pose 摊开。
            // 例外：冻结后的尸体不再推进（姿势已定型，继续推进没有收益）。
            advanceCorpseSimulation(corpse, runtime, frameId, deltaSeconds, snapshot, distanceSquared);
            if (!visible) {
                continue;
            }
            boolean inCameraView = !ConfigManager.isFrustumCullingEnabled()
                    || lookVector == null
                    || distanceSquared <= 9.0D
                    || (cdx * lookVector.x + cdy * lookVector.y + cdz * lookVector.z) >= -3.0D;
            runtime.frameQueue().enqueue(
                    new MmdDrawRequest(instance, snapshot, choosePipeline(), false, corpse.physicsFrozen),
                    null,
                    inCameraView);
        }
    }

    Optional<FirstPersonCamera.CameraPose> resolveFirstPersonCorpseCameraPose(
            Entity entity, long frameId, float deltaSeconds,
            BooleanSupplier deathCamObserving,
            Function<LivingEntity, CorpseRecord> corpseFinder,
            SharedWorldStepper sharedWorldStepper) {
        if (!(entity instanceof LivingEntity living) || !living.isDeadOrDying()) {
            return Optional.empty();
        }
        Minecraft minecraft = Minecraft.getInstance();
        if (minecraft == null || minecraft.player != entity
                || deathCamObserving.getAsBoolean()
                || minecraft.options == null
                || minecraft.options.getCameraType() != CameraType.FIRST_PERSON
                || !ConfigManager.isFirstPersonModelEnabled()
                || !ConfigManager.isFirstPersonHeadFollowEnabled()) {
            return Optional.empty();
        }
        CorpseRecord corpse = corpseFinder.apply(living);
        if (corpse == null || !corpse.renderReady || corpse.model == null || corpse.model.handle() == 0L) {
            return Optional.empty();
        }
        MmdClientRenderRuntime runtime = MmdClientRenderRuntime.currentIfInstalled().orElse(null);
        if (runtime == null) {
            return Optional.empty();
        }

        corpse.model.setFirstPersonMode(true);
        if (ConfigManager.isRagdollWorldInteractionEnabled()) {
            sharedWorldStepper.step(frameId, deltaSeconds);
        }
        MmdRenderSnapshot snapshot = buildCorpseSnapshot(corpse, new Matrix4f(), 0.0D);
        advanceCorpseSimulation(corpse, runtime, frameId, deltaSeconds, snapshot, 0.0D);

        if (!corpse.model.getHeadCameraPose(corpseHeadPoseBuf)) {
            return Optional.empty();
        }

        Vec3 localScaled = new Vec3(
                corpseHeadPoseBuf[0] * corpse.unitToMeter,
                corpseHeadPoseBuf[1] * corpse.unitToMeter,
                corpseHeadPoseBuf[2] * corpse.unitToMeter);
        Vec3 eyeWorld = FirstPersonCamera.rotateEyeOffset(
                new Vec3(corpse.x, corpse.y, corpse.z),
                corpse.yawDegrees,
                localScaled);
        Quaternionf localHeadRot = new Quaternionf(
                corpseHeadPoseBuf[3],
                corpseHeadPoseBuf[4],
                corpseHeadPoseBuf[5],
                corpseHeadPoseBuf[6]).normalize();
        Quaternionf worldOrientation = FirstPersonCamera.composeWorldHeadOrientation(
                corpse.yawDegrees, localHeadRot);
        Vec3 finalPos = FirstPersonCamera.applyViewOffsets(
                eyeWorld,
                worldOrientation,
                ConfigManager.getFirstPersonCameraForwardOffset(),
                ConfigManager.getFirstPersonCameraVerticalOffset());
        float[] angles = FirstPersonCamera.extractYawPitchDegrees(
                worldOrientation, corpse.yawDegrees, 0.0F);
        return Optional.of(new FirstPersonCamera.CameraPose(
                finalPos, angles[0], angles[1], true, worldOrientation));
    }

    /**
     * 刷新尸体所在方块的打包光照（tick 频率即可，光照变化很慢）。
     *
     * <p>26.3 已经没有 {@code LevelRenderer.getLightColor}，改用 {@link LightCoordsUtil}。
     */
    static void refreshPackedLight(Level level, CorpseRecord corpse) {
        if (level == null) {
            corpse.packedLight = LightCoordsUtil.FULL_BRIGHT;
            return;
        }
        try {
            corpse.packedLight = LightCoordsUtil.getLightCoords(level,
                    BlockPos.containing(corpse.centerX, corpse.centerY + 0.25, corpse.centerZ));
        } catch (RuntimeException exception) {
            corpse.packedLight = LightCoordsUtil.FULL_BRIGHT;
        }
    }

    private static MmdRenderSnapshot buildCorpseSnapshot(CorpseRecord corpse, Matrix4f transform, double distanceSquared) {
        return new MmdRenderSnapshot(
                corpse.renderId,
                corpse.corpseKey,
                MmdEntityPose.standing(),
                MmdAnimationIntent.none(),
                new MmdModelMotion(
                        (float) corpse.x,
                        (float) corpse.y,
                        (float) corpse.z,
                        corpse.yawDegrees * RagdollManager.DEGREES_TO_RADIANS,
                        true),
                ModelTransform.from(transform),
                MmdRenderSnapshot.Visibility.OPAQUE,
                false,
                corpse.packedLight,
                distanceSquared,
                MmdRenderSnapshot.Context.WORLD);
    }

    private static void advanceCorpseSimulation(CorpseRecord corpse, MmdClientRenderRuntime runtime,
                                                long frameId, float deltaSeconds,
                                                MmdRenderSnapshot snapshot, double distanceSquared) {
        if (!corpse.shouldAdvance() || corpse.lastAdvancedFrameId == frameId) {
            return;
        }
        corpse.lastAdvancedFrameId = frameId;
        MmdModelInstance instance = corpse.model;
        if (corpse.ragdollReady) {
            float maxPhysDist = ConfigManager.getPhysicsLodMaxDistance();
            boolean withinRange = maxPhysDist <= 0.0F
                    || distanceSquared <= (double) maxPhysDist * maxPhysDist;
            if (withinRange && !corpse.physicsFrozen) {
                runtime.physicsBudget().record(instance.modelInstanceId(), distanceSquared, false, true);
            }
            instance.setPhysicsEnabled(shouldEnableCorpseSoftPhysics(
                    corpse.physicsFrozen, withinRange, runtime.physicsBudget().isAllowed(instance.modelInstanceId())));
        }
        boolean allowLod = ConfigManager.isRagdollAutoFreezeAndLodEnabled()
                && corpse.ragdollReady
                && corpse.renderedFrames >= RagdollManager.MIN_RENDERED_FRAMES;
        runtime.frameUpdater().updateOnce(frameId, instance, snapshot, deltaSeconds, allowLod);
        corpse.mpPendingPoseFlush = false;
        corpse.renderedFrames++;
    }

    private static boolean isLocalCorpseFirstPersonHeadFollowActive(CorpseRecord corpse, Minecraft minecraft,
                                                                    BooleanSupplier deathCamObserving) {
        return minecraft != null
                && minecraft.player != null
                && corpse.sourceEntity == minecraft.player
                && !deathCamObserving.getAsBoolean()
                && minecraft.options != null
                && minecraft.options.getCameraType() == CameraType.FIRST_PERSON
                && ConfigManager.isFirstPersonModelEnabled()
                && ConfigManager.isFirstPersonHeadFollowEnabled();
    }

    /** 尸体与其它 MMD 模型保持一致的管线选择（透明/卡通跟随全局配置）。 */
    private static PipelineVariant choosePipeline() {
        if (ConfigManager.isToonRenderingEnabled()) {
            return PipelineVariant.TOON;
        }
        return PipelineVariant.OPAQUE;
    }
}
