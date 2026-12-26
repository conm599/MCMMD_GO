// 负责保留旧实体目录注册行为并把通用实体提交到 Frame Queue。
package com.shiroha.mmdskin.client.entity;

import com.mojang.blaze3d.vertex.PoseStack;
import com.shiroha.mmdskin.client.draw.MmdRenderRouter;
import com.shiroha.mmdskin.client.animation.MmdAnimationIntent;
import com.shiroha.mmdskin.client.frame.MmdEntityPose;
import com.shiroha.mmdskin.client.frame.MmdModelMotion;
import com.shiroha.mmdskin.client.frame.MmdRenderSnapshot;
import com.shiroha.mmdskin.client.frame.MmdSnapshotFactory;
import com.shiroha.mmdskin.client.frame.ModelTransform;
import com.shiroha.mmdskin.client.model.ModelKey;
import java.io.File;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import net.minecraft.client.renderer.SubmitNodeCollector;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import net.minecraft.client.renderer.entity.EntityRenderer;
import net.minecraft.client.renderer.entity.EntityRendererProvider;
import net.minecraft.client.renderer.entity.state.EntityRenderState;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Pose;
import net.minecraft.world.entity.EntityType;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

public final class LegacyEntityMmdRenderer<T extends Entity>
        extends EntityRenderer<T, LegacyEntityMmdRenderer.State> {
    private static final Logger LOGGER = LogManager.getLogger();
    private static final Map<EntityType<?>, String> LEGACY_OVERRIDES = new ConcurrentHashMap<>();

    private final String modelName;

    public LegacyEntityMmdRenderer(EntityRendererProvider.Context context, String modelName) {
        super(context);
        this.modelName = modelName;
    }

    public static void scanLegacyOverrides(File gameDirectory) {
        LEGACY_OVERRIDES.clear();
        if (gameDirectory == null) {
            return;
        }
        File[] modelDirs = new File(gameDirectory, "3d-skin").listFiles();
        if (modelDirs == null) {
            return;
        }
        for (File modelDir : modelDirs) {
            String name = modelDir.getName();
            if (name.startsWith("EntityPlayer")
                    || name.equals("DefaultAnim")
                    || name.equals("CustomAnim")
                    || name.equals("StageAnim")
                    || name.equals("Shader")) {
                continue;
            }
            String entityTypeId = name.replace('.', ':');
            Identifier id = Identifier.tryParse(entityTypeId);
            if (id != null && BuiltInRegistries.ENTITY_TYPE.containsKey(id)) {
                LEGACY_OVERRIDES.put(BuiltInRegistries.ENTITY_TYPE.getValue(id), name);
            } else {
                LOGGER.warn("{} 实体不存在，跳过渲染注册", entityTypeId);
            }
        }
    }

    public static Map<EntityType<?>, EntityRenderer<?, ?>> mergeOverrides(
            EntityRendererProvider.Context context,
            Map<EntityType<?>, EntityRenderer<?, ?>> base) {
        if (LEGACY_OVERRIDES.isEmpty()) {
            return base;
        }
        Map<EntityType<?>, EntityRenderer<?, ?>> merged = new HashMap<>(base);
        LEGACY_OVERRIDES.forEach((entityType, modelName) ->
                merged.put(entityType, new LegacyEntityMmdRenderer<>(context, modelName)));
        return Map.copyOf(merged);
    }

    @Override
    public State createRenderState() {
        return new State();
    }

    @Override
    public void extractRenderState(T entity, State state, float partialTick) {
        super.extractRenderState(entity, state, partialTick);
        boolean moved = entity.getX() != entity.xo || entity.getZ() != entity.zo;
        float walkSpeed = moved ? 0.5F : 0.0F;
        boolean inWater = entity.isInWater();
        boolean sprinting = entity.isSprinting();
        boolean passenger = entity.isPassenger();
        float bodyYaw = entity.getYRot();
        float headYaw = 0.0F;
        float pitch = entity.getXRot();
        float ageInTicks = entity.tickCount + partialTick;
        float deathTime = 0.0F;
        int hurtTime = 0;
        Pose entityPose = entity.isShiftKeyDown() ? Pose.CROUCHING : Pose.STANDING;

        if (entity instanceof LivingEntity living) {
            bodyYaw = Mth.rotLerp(partialTick, living.yBodyRotO, living.yBodyRot);
            headYaw = Mth.wrapDegrees(living.yHeadRot - bodyYaw);
            boolean dead = living.getHealth() <= 0.0F;
            deathTime = dead ? 1.0F : 0.0F;
            hurtTime = dead ? 0 : Math.max(0, living.hurtTime);
            if (dead) {
                entityPose = Pose.DYING;
            } else if (living.isFallFlying()) {
                entityPose = Pose.FALL_FLYING;
            } else if (living.isSleeping()) {
                entityPose = Pose.SLEEPING;
            } else if (living.isSwimming()) {
                entityPose = Pose.SWIMMING;
            } else if (living.isShiftKeyDown()) {
                entityPose = Pose.CROUCHING;
            } else {
                entityPose = Pose.STANDING;
            }
        }

        MmdEntityPose pose = new MmdEntityPose(
                bodyYaw,
                headYaw,
                pitch,
                ageInTicks,
                0.0F,
                walkSpeed,
                deathTime,
                false,
                inWater,
                false,
                entityPose);
        MmdAnimationIntent intent = MmdSnapshotFactory.resolveEntityAnimationIntent(
                pose, sprinting, passenger, hurtTime);
        state.snapshot = new MmdRenderSnapshot(
                entity.getUUID(),
                new ModelKey(modelName, entity.getStringUUID(), ModelKey.Usage.ENTITY),
                pose,
                intent,
                new MmdModelMotion(
                        (float) state.x,
                        (float) state.y,
                        (float) state.z,
                        (float) Math.toRadians(bodyYaw),
                        true),
                ModelTransform.identity(),
                state.isInvisible ? MmdRenderSnapshot.Visibility.HIDDEN : MmdRenderSnapshot.Visibility.OPAQUE,
                false,
                0,
                Math.max(0.0D, state.distanceToCameraSq),
                MmdRenderSnapshot.Context.WORLD);
    }

    // 26.3 起实体渲染从"立即绘制"改成"提取状态 + 提交"：
    //   render(T, float, PoseStack, MultiBufferSource, int)
    // -> submit(S, PoseStack, SubmitNodeCollector, CameraRenderState)
    // 并且不再传 packedLight —— 光照等级改由 EntityRenderState.lightCoords 提供。
    @Override
    public void submit(State state, PoseStack poseStack, SubmitNodeCollector collector,
                       CameraRenderState camera) {
        int packedLight = state.lightCoords;
        MmdRenderRouter.Result result = MmdRenderRouter.route(state.snapshot, poseStack, packedLight, false);
        if (result == MmdRenderRouter.Result.SUPPRESSED) {
            // 尸体已接管：本体整体不画（原版主体也不画）。
            return;
        }
        super.submit(state, poseStack, collector, camera);
    }

    public static final class State extends EntityRenderState {
        private MmdRenderSnapshot snapshot;
    }
}
