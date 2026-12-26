// 负责在原版状态提取完成后复制不可变的 MMD Render Snapshot。
package com.shiroha.mmdskin.client.frame;

import com.shiroha.mmdskin.client.animation.MmdAnimationIntent;
import com.shiroha.mmdskin.client.entity.EntityModelSelection;
import com.shiroha.mmdskin.client.firstperson.FirstPersonCamera;
import com.shiroha.mmdskin.client.model.ModelKey;
import com.shiroha.mmdskin.player.animation.PlayerAnimationIntentExtractor;
import com.shiroha.mmdskin.player.ragdoll.RagdollManager;
import com.shiroha.mmdskin.player.runtime.EntityAnimState;
import net.minecraft.client.player.AbstractClientPlayer;
import net.minecraft.client.renderer.entity.state.LivingEntityRenderState;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Pose;

public final class MmdSnapshotFactory {
    static final float ENTITY_WALK_SPEED_THRESHOLD = 0.05F;
    private static final String HURT_ANIMATION = "hurt";

    private MmdSnapshotFactory() {
    }

    public static MmdRenderSnapshot capture(LivingEntity entity, LivingEntityRenderState state) {
        return capture(entity, state, MmdRenderSnapshot.Context.WORLD);
    }

    public static MmdRenderSnapshot capture(LivingEntity entity, LivingEntityRenderState state,
                                            MmdRenderSnapshot.Context context) {
        String modelName = EntityModelSelection.resolveModelName(entity);
        if (modelName == null) {
            return null;
        }
        // 死亡布娃娃登记点：渲染层的死亡解析点（每帧可重复调用，内部幂等）
        RagdollManager.getInstance().tryEnterRagdoll(entity, modelName);
        MmdRenderSnapshot.Visibility visibility = resolveVisibility(state);
        ModelKey key = new ModelKey(modelName, entity.getStringUUID(), usageFor(context));
        boolean aimingRanged = FirstPersonCamera.isAimingRangedWeapon(entity);
        float effectiveBodyRot = aimingRanged ? state.bodyRot + state.yRot : state.bodyRot;
        float effectiveHeadRelYaw = aimingRanged ? 0.0F : state.yRot;
        MmdEntityPose pose = new MmdEntityPose(
                effectiveBodyRot,
                effectiveHeadRelYaw,
                state.xRot,
                state.ageInTicks,
                state.walkAnimationPos,
                state.walkAnimationSpeed,
                state.deathTime,
                state.isBaby,
                state.isInWater,
                state.isAutoSpinAttack,
                state.pose);
        MmdAnimationIntent animationIntent = entity instanceof AbstractClientPlayer player
                ? PlayerAnimationIntentExtractor.capture(player)
                : resolveEntityAnimationIntent(
                        pose,
                        entity.isSprinting(),
                        entity.isPassenger(),
                        entity.getHealth() > 0.0F ? Math.max(0, entity.hurtTime) : 0);
        MmdModelMotion motion = new MmdModelMotion(
                (float) state.x,
                (float) state.y,
                (float) state.z,
                (float) Math.toRadians(effectiveBodyRot),
                context == MmdRenderSnapshot.Context.WORLD);
        float ridingSeatAnchorY = Float.NaN;
        if (entity.isPassenger() && entity.getVehicle() != null) {
            double attachY = entity.getVehicleAttachmentPoint(entity.getVehicle()).y;
            if (Double.isFinite(attachY)) {
                ridingSeatAnchorY = (float) attachY;
            }
        }
        return new MmdRenderSnapshot(
                entity.getUUID(),
                key,
                pose,
                animationIntent,
                motion,
                ModelTransform.identity(),
                visibility,
                state.appearsGlowing(),
                0,
                Math.max(0.0D, state.distanceToCameraSq),
                context,
                ridingSeatAnchorY);
    }

    public static MmdAnimationIntent resolveEntityAnimationIntent(MmdEntityPose pose) {
        return resolveEntityAnimationIntent(pose, false, false, 0);
    }

    public static MmdAnimationIntent resolveEntityAnimationIntent(MmdEntityPose pose,
                                                                boolean sprinting,
                                                                boolean passenger,
                                                                int hurtTime) {
        if (pose == null) {
            return MmdAnimationIntent.none();
        }
        String base = resolveEntityBaseAnimation(pose, sprinting, passenger);
        String posture = pose.pose() == Pose.CROUCHING
                ? EntityAnimState.State.Sneak.propertyName
                : null;
        int effectiveHurtTime = EntityAnimState.State.Die.propertyName.equals(base)
                ? 0
                : Math.max(0, hurtTime);
        return new MmdAnimationIntent(
                base,
                MmdAnimationIntent.Action.clear(),
                posture,
                HURT_ANIMATION,
                false,
                effectiveHurtTime);
    }

    private static String resolveEntityBaseAnimation(MmdEntityPose pose, boolean sprinting, boolean passenger) {
        if (pose.deathTime() > 0.0F || pose.pose() == Pose.DYING) {
            return EntityAnimState.State.Die.propertyName;
        }
        if (pose.pose() == Pose.FALL_FLYING) {
            return EntityAnimState.State.ElytraFly.propertyName;
        }
        if (pose.pose() == Pose.SLEEPING) {
            return EntityAnimState.State.Sleep.propertyName;
        }
        if (passenger) {
            return EntityAnimState.State.Ride.propertyName;
        }
        if (pose.pose() == Pose.SWIMMING || (pose.inWater() && pose.walkSpeed() > ENTITY_WALK_SPEED_THRESHOLD)) {
            return EntityAnimState.State.Swim.propertyName;
        }
        if (pose.walkSpeed() > ENTITY_WALK_SPEED_THRESHOLD) {
            return sprinting && pose.pose() != Pose.CROUCHING
                    ? EntityAnimState.State.Sprint.propertyName
                    : EntityAnimState.State.Walk.propertyName;
        }
        return EntityAnimState.State.Idle.propertyName;
    }

    static ModelKey.Usage usageFor(MmdRenderSnapshot.Context context) {
        return switch (context) {
            case WORLD -> ModelKey.Usage.ENTITY;
            case FIRST_PERSON -> ModelKey.Usage.FIRST_PERSON;
            case INVENTORY -> ModelKey.Usage.INVENTORY;
            case SCENE -> ModelKey.Usage.SCENE;
        };
    }

    private static MmdRenderSnapshot.Visibility resolveVisibility(LivingEntityRenderState state) {
        if (!state.isInvisible) {
            return MmdRenderSnapshot.Visibility.OPAQUE;
        }
        return state.isInvisibleToPlayer
                ? MmdRenderSnapshot.Visibility.HIDDEN
                : MmdRenderSnapshot.Visibility.TRANSLUCENT;
    }
}
