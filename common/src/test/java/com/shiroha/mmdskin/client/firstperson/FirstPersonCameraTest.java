// 负责验证第一人称相机的纯坐标变换与视线计算。
package com.shiroha.mmdskin.client.firstperson;

import net.minecraft.world.phys.Vec3;
import org.joml.Quaternionf;
import org.joml.Vector3f;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class FirstPersonCameraTest {
    @Test
    void rotatesModelEyeOffsetAroundBodyYaw() {
        Vec3 actual = FirstPersonCamera.rotateEyeOffset(
                new Vec3(10.0D, 20.0D, 30.0D),
                90.0F,
                new Vec3(0.09D, 0.18D, 0.27D));

        assertVector(new Vec3(9.73D, 20.18D, 30.09D), actual);
    }

    @Test
    void appliesForwardAndVerticalOffsetsInViewSpace() {
        Vec3 actual = FirstPersonCamera.applyViewOffsets(
                new Vec3(1.0D, 2.0D, 3.0D),
                90.0F,
                0.0F,
                0.5D,
                0.25D);

        assertVector(new Vec3(0.5D, 2.25D, 3.0D), actual);
    }

    @Test
    void derivesViewVectorFromCameraRotation() {
        Vec3 actual = FirstPersonCamera.viewVector(90.0F, 0.0F);

        assertVector(new Vec3(-1.0D, 0.0D, 0.0D), actual);
    }

    @Test
    void worldHeadOrientationTracksModelYawAndTiltsWithHeadRoll() {
        // 面朝西 (+90°) 且头部向右倾斜 30°（模型空间 +Z 轴顺时针旋转 +30°）
        Quaternionf headLocal = new Quaternionf().rotationZ((float) Math.toRadians(30.0));
        Quaternionf worldCam = FirstPersonCamera.composeWorldHeadOrientation(90.0F, headLocal);

        Vector3f forward = new Vector3f(0.0F, 0.0F, -1.0F).rotate(worldCam);
        Vector3f right = new Vector3f(1.0F, 0.0F, 0.0F).rotate(worldCam);
        assertEquals(-1.0F, forward.x, 1.0E-4F);
        assertEquals(0.0F, forward.y, 1.0E-4F);
        assertEquals(0.0F, forward.z, 1.0E-4F);
        // 向右滚时相机右向量 y 分量向下（< 0），滚角约 30°
        assertTrue(right.y < -0.45F, "Right roll should tilt camera right axis down, got y=" + right.y);
        assertEquals(30.0F, FirstPersonCamera.rollDegrees(worldCam), 0.1F);
    }

    @Test
    void aliveHeadOrientationPreservesAimAndAppliesOffsetAlongHeadAxes() {
        Quaternionf nodDown = new Quaternionf().rotationX((float) Math.toRadians(45.0));
        Quaternionf camRot = FirstPersonCamera.composeAliveHeadOrientation(0.0F, 0.0F, nodDown);

        Vector3f forward = new Vector3f(0.0F, 0.0F, -1.0F).rotate(camRot);
        assertTrue(forward.y < -0.6F && forward.z > 0.6F,
                "Nodding head down when facing south should look down & south, got " + forward);

        Vec3 offsetPos = FirstPersonCamera.applyViewOffsets(Vec3.ZERO, camRot, 1.0D, 0.0D);
        assertEquals(forward.x, offsetPos.x, 1.0E-4);
        assertEquals(forward.y, offsetPos.y, 1.0E-4);
        assertEquals(forward.z, offsetPos.z, 1.0E-4);
    }

    @Test
    void poseViewVectorMatchesCameraForwardDuringHeadBobSprint() {
        float baseYaw = 132.5F;
        float basePitch = -14.2F;
        Quaternionf sprintHeadBob = new Quaternionf()
                .rotationYXZ(
                        (float) Math.toRadians(7.5),
                        (float) Math.toRadians(-11.0),
                        (float) Math.toRadians(4.5));
        Quaternionf orientation = FirstPersonCamera.composeAliveHeadOrientation(baseYaw, basePitch, sprintHeadBob);
        float[] angles = FirstPersonCamera.extractYawPitchDegrees(orientation, baseYaw, basePitch);
        Vec3 pos = FirstPersonCamera.applyViewOffsets(new Vec3(1.0D, 2.0D, 3.0D), orientation, 0.12D, -0.04D);
        FirstPersonCamera.CameraPose pose = new FirstPersonCamera.CameraPose(pos, angles[0], angles[1], true, orientation);

        Vec3 rayDir = FirstPersonCamera.resolvePoseViewVector(pose);
        Vector3f camForward = new Vector3f(0.0F, 0.0F, -1.0F).rotate(orientation);
        assertEquals(camForward.x, rayDir.x, 1.0E-5D);
        assertEquals(camForward.y, rayDir.y, 1.0E-5D);
        assertEquals(camForward.z, rayDir.z, 1.0E-5D);
        assertEquals(1.0D, rayDir.length(), 1.0E-5D);

        // 与未叠加头骨旋转的原版朝向必须存在明显差异，确保不是静默退回原版向量
        Vec3 vanillaDir = FirstPersonCamera.viewVector(baseYaw, basePitch);
        assertTrue(rayDir.distanceTo(vanillaDir) > 0.1D,
                "Head-follow raycast must diverge from unmodified vanilla direction during bobbing");
    }

    @Test
    void identityHeadRotationMatchesVanillaViewVectorExactly() {
        float[][] angles = {{0.0F, 0.0F}, {90.0F, 20.0F}, {-45.0F, -35.0F}, {179.0F, 60.0F}};
        Quaternionf identity = new Quaternionf();
        for (float[] pair : angles) {
            Quaternionf orientation = FirstPersonCamera.composeAliveHeadOrientation(pair[0], pair[1], identity);
            Vec3 fromQuat = FirstPersonCamera.viewVector(orientation);
            Vec3 vanilla = FirstPersonCamera.viewVector(pair[0], pair[1]);
            assertEquals(vanilla.x, fromQuat.x, 1.0E-5D);
            assertEquals(vanilla.y, fromQuat.y, 1.0E-5D);
            assertEquals(vanilla.z, fromQuat.z, 1.0E-5D);
        }
    }

    @Test
    void viewOffsetsNeverAlterPoseViewDirection() {
        Quaternionf headRot = new Quaternionf().rotationYXZ(0.18F, 0.12F, -0.09F);
        Quaternionf orientation = FirstPersonCamera.composeAliveHeadOrientation(-25.0F, 8.0F, headRot);
        float[] angles = FirstPersonCamera.extractYawPitchDegrees(orientation, -25.0F, 8.0F);
        Vec3 posA = FirstPersonCamera.applyViewOffsets(Vec3.ZERO, orientation, 0.0D, 0.0D);
        Vec3 posB = FirstPersonCamera.applyViewOffsets(Vec3.ZERO, orientation, 0.6D, -0.3D);

        Vec3 dirA = FirstPersonCamera.resolvePoseViewVector(
                new FirstPersonCamera.CameraPose(posA, angles[0], angles[1], true, orientation));
        Vec3 dirB = FirstPersonCamera.resolvePoseViewVector(
                new FirstPersonCamera.CameraPose(posB, angles[0], angles[1], true, orientation));
        assertVector(dirA, dirB);
    }

    @Test
    void poseWithoutOrientationFallsBackToYawAndPitch() {
        FirstPersonCamera.CameraPose pose = new FirstPersonCamera.CameraPose(Vec3.ZERO, 90.0F, -30.0F, true);
        Vec3 actual = FirstPersonCamera.resolvePoseViewVector(pose);
        Vec3 expected = FirstPersonCamera.viewVector(90.0F, -30.0F);
        assertVector(expected, actual);
    }

    @Test
    void recognizesRangedAimingAnimationsToSuppressHeadFollowDrift() {
        assertTrue(FirstPersonCamera.isAimingUseAnimation(net.minecraft.world.item.ItemUseAnimation.BOW));
        assertTrue(FirstPersonCamera.isAimingUseAnimation(net.minecraft.world.item.ItemUseAnimation.CROSSBOW));
        assertTrue(FirstPersonCamera.isAimingUseAnimation(net.minecraft.world.item.ItemUseAnimation.TRIDENT));
        assertTrue(FirstPersonCamera.isAimingUseAnimation(net.minecraft.world.item.ItemUseAnimation.SPYGLASS));
        org.junit.jupiter.api.Assertions.assertFalse(
                FirstPersonCamera.isAimingUseAnimation(net.minecraft.world.item.ItemUseAnimation.EAT));
        org.junit.jupiter.api.Assertions.assertFalse(
                FirstPersonCamera.isAimingUseAnimation(net.minecraft.world.item.ItemUseAnimation.DRINK));
        org.junit.jupiter.api.Assertions.assertFalse(
                FirstPersonCamera.isAimingUseAnimation(net.minecraft.world.item.ItemUseAnimation.NONE));
    }

    @Test
    void fallsBackSafelyOnNonFiniteQuaternionAndGimbalLock() {
        Quaternionf nanQuat = new Quaternionf(Float.NaN, 0.0F, 0.0F, 1.0F);
        assertVector(new Vec3(0.0D, 0.0D, 1.0D), FirstPersonCamera.viewVector(nanQuat));

        Quaternionf infQuat = new Quaternionf(0.0F, Float.POSITIVE_INFINITY, 0.0F, 1.0F);
        assertVector(new Vec3(0.0D, 0.0D, 1.0D), FirstPersonCamera.viewVector(infQuat));

        Quaternionf lookStraightUp = new Quaternionf().rotationX((float) Math.toRadians(90.0));
        float[] upAngles = FirstPersonCamera.extractYawPitchDegrees(lookStraightUp, 42.5F, 12.0F);
        assertEquals(42.5F, upAngles[0], 1.0E-4F);
        assertEquals(-90.0F, upAngles[1], 1.0E-3F);

        Quaternionf lookStraightDown = new Quaternionf().rotationX((float) Math.toRadians(-90.0));
        float[] downAngles = FirstPersonCamera.extractYawPitchDegrees(lookStraightDown, -15.0F, 0.0F);
        assertEquals(-15.0F, downAngles[0], 1.0E-4F);
        assertEquals(90.0F, downAngles[1], 1.0E-3F);
    }

    @Test
    void computesRollAndFullRotationEquivalence() {
        assertEquals(0.0F, FirstPersonCamera.rollDegrees(new Quaternionf()), 1.0E-4F);
        assertEquals(90.0F, FirstPersonCamera.rollDegrees(
                new Quaternionf().rotationZ((float) Math.toRadians(90.0))), 0.1F);
        assertEquals(45.0F, FirstPersonCamera.rollDegrees(
                new Quaternionf().rotationZ((float) Math.toRadians(-45.0))), 0.1F);

        Vec3 origin = new Vec3(2.0D, 3.0D, 4.0D);
        Vec3 offset = new Vec3(0.3D, 0.5D, -0.7D);
        assertVector(
                FirstPersonCamera.rotateEyeOffset(origin, 0.0F, offset),
                FirstPersonCamera.rotateEyeOffset(origin, 360.0F, offset));
        assertVector(
                origin.add(-offset.x, offset.y, -offset.z),
                FirstPersonCamera.rotateEyeOffset(origin, 180.0F, offset));
    }

    @Test
    void cameraPoseRejectsNullPositionAndDefensivelyCopiesOrientation() {
        org.junit.jupiter.api.Assertions.assertThrows(NullPointerException.class,
                () -> new FirstPersonCamera.CameraPose(null, 0.0F, 0.0F, true));

        Quaternionf source = new Quaternionf().rotationY(0.5F);
        FirstPersonCamera.CameraPose pose = new FirstPersonCamera.CameraPose(Vec3.ZERO, 0.0F, 0.0F, true, source);
        float expectedX = source.y;
        source.identity();
        assertEquals(expectedX, pose.orientation().y, 1.0E-6F);
    }

    private static void assertVector(Vec3 expected, Vec3 actual) {
        assertEquals(expected.x, actual.x, 1.0E-6D);
        assertEquals(expected.y, actual.y, 1.0E-6D);
        assertEquals(expected.z, actual.z, 1.0E-6D);
    }
}
