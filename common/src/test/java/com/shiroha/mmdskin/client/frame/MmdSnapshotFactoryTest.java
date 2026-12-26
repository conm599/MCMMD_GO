// 文件职责：验证各渲染上下文映射到隔离的模型仓库用途以及非玩家生物的基础动画意图。
package com.shiroha.mmdskin.client.frame;

import com.shiroha.mmdskin.client.animation.MmdAnimationIntent;
import com.shiroha.mmdskin.client.model.ModelKey;
import net.minecraft.world.entity.Pose;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MmdSnapshotFactoryTest {
    @Test
    void shouldMapEveryRenderContextToItsRepositoryUsage() {
        assertEquals(ModelKey.Usage.ENTITY,
                MmdSnapshotFactory.usageFor(MmdRenderSnapshot.Context.WORLD));
        assertEquals(ModelKey.Usage.FIRST_PERSON,
                MmdSnapshotFactory.usageFor(MmdRenderSnapshot.Context.FIRST_PERSON));
        assertEquals(ModelKey.Usage.INVENTORY,
                MmdSnapshotFactory.usageFor(MmdRenderSnapshot.Context.INVENTORY));
        assertEquals(ModelKey.Usage.SCENE,
                MmdSnapshotFactory.usageFor(MmdRenderSnapshot.Context.SCENE));
    }

    @Test
    void shouldResolveEntityIdleWalkAndSprintIntents() {
        MmdAnimationIntent idle = MmdSnapshotFactory.resolveEntityAnimationIntent(pose(0.0F, 0.0F, false, Pose.STANDING));
        assertTrue(idle.active());
        assertEquals("idle", idle.baseAnimation());
        assertNull(idle.postureAnimation());

        MmdAnimationIntent walk = MmdSnapshotFactory.resolveEntityAnimationIntent(pose(0.25F, 0.0F, false, Pose.STANDING));
        assertEquals("walk", walk.baseAnimation());

        MmdAnimationIntent sprint = MmdSnapshotFactory.resolveEntityAnimationIntent(
                pose(0.6F, 0.0F, false, Pose.STANDING), true, false, 0);
        assertEquals("sprint", sprint.baseAnimation());

        MmdAnimationIntent crouchingSprint = MmdSnapshotFactory.resolveEntityAnimationIntent(
                pose(0.6F, 0.0F, false, Pose.CROUCHING), true, false, 0);
        assertEquals("walk", crouchingSprint.baseAnimation());
        assertEquals("sneak", crouchingSprint.postureAnimation());
    }

    @Test
    void shouldResolveSwimRideSleepFallFlyingAndDieIntents() {
        assertEquals("swim", MmdSnapshotFactory.resolveEntityAnimationIntent(
                pose(0.0F, 0.0F, true, Pose.SWIMMING)).baseAnimation());
        assertEquals("swim", MmdSnapshotFactory.resolveEntityAnimationIntent(
                pose(0.2F, 0.0F, true, Pose.STANDING)).baseAnimation());
        assertEquals("idle", MmdSnapshotFactory.resolveEntityAnimationIntent(
                pose(0.0F, 0.0F, true, Pose.STANDING)).baseAnimation());
        assertEquals("ride", MmdSnapshotFactory.resolveEntityAnimationIntent(
                pose(0.3F, 0.0F, false, Pose.STANDING), false, true, 0).baseAnimation());
        assertEquals("sleep", MmdSnapshotFactory.resolveEntityAnimationIntent(
                pose(0.0F, 0.0F, false, Pose.SLEEPING)).baseAnimation());
        assertEquals("elytraFly", MmdSnapshotFactory.resolveEntityAnimationIntent(
                pose(0.0F, 0.0F, false, Pose.FALL_FLYING)).baseAnimation());

        MmdAnimationIntent dying = MmdSnapshotFactory.resolveEntityAnimationIntent(
                pose(0.4F, 1.0F, false, Pose.STANDING), false, false, 5);
        assertEquals("die", dying.baseAnimation());
        assertEquals(0, dying.hurtTime());
    }

    @Test
    void shouldPassHurtTimeForLivingEntity() {
        MmdAnimationIntent hurt = MmdSnapshotFactory.resolveEntityAnimationIntent(
                pose(0.0F, 0.0F, false, Pose.STANDING), false, false, 7);
        assertEquals("hurt", hurt.hurtAnimation());
        assertEquals(7, hurt.hurtTime());
    }

    private static MmdEntityPose pose(float walkSpeed, float deathTime, boolean inWater, Pose pose) {
        return new MmdEntityPose(0.0F, 0.0F, 0.0F, 0.0F, 0.0F, walkSpeed, deathTime, false, inWater, false, pose);
    }
}
