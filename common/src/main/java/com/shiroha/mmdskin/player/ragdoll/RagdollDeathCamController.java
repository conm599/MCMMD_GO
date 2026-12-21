package com.shiroha.mmdskin.player.ragdoll;

import com.shiroha.mmdskin.client.deathscreen.DeathCamFlightController;
import com.shiroha.mmdskin.config.ConfigManager;
import net.minecraft.client.CameraType;
import net.minecraft.client.Minecraft;

/**
 * 负责死亡界面自动第三人称劫持与灵魂出窍自由相机的状态与输入转发。
 */
final class RagdollDeathCamController {
    private boolean cameraHijacked;
    private CameraType savedCameraType;
    private final DeathCamFlightController deathCamFlight = new DeathCamFlightController();

    boolean isHijackActive() {
        return ConfigManager.isHijackDeathScreen();
    }

    boolean isObserving() {
        return deathCamFlight.isActive();
    }

    double getSpeedMultiplier() {
        return deathCamFlight.getSpeedMultiplier();
    }

    void toggleObserve(double startX, double startY, double startZ, float startYaw) {
        if (deathCamFlight.isActive()) {
            exitObserve();
            return;
        }
        deathCamFlight.enter(startX, startY, startZ, startYaw, 18.0f);
    }

    void exitObserve() {
        deathCamFlight.exit();
    }

    void onMouseMove(double dx, double dy, Minecraft minecraft) {
        double sensitivity = minecraft != null && minecraft.options != null
                ? minecraft.options.sensitivity().get()
                : 0.5;
        deathCamFlight.onMouseMove(dx, dy, sensitivity);
    }

    void onScroll(double delta) {
        deathCamFlight.onScroll(delta);
    }

    void stepFlight(
            Minecraft minecraft,
            boolean forward, boolean back, boolean left, boolean right,
            boolean up, boolean down, boolean sprint, boolean escapeDown) {
        if (!deathCamFlight.isActive()) {
            return;
        }
        if (minecraft == null || minecraft.player == null || minecraft.level == null
                || !minecraft.player.isDeadOrDying()) {
            deathCamFlight.exit();
            return;
        }
        if (deathCamFlight.consumeEscapePress(escapeDown)) {
            deathCamFlight.exit();
            return;
        }
        deathCamFlight.step(
                forward, back, left, right, up, down, sprint,
                minecraft.level.getMinY(),
                minecraft.level.getMaxY(),
                minecraft.level::hasChunk,
                System.nanoTime());
    }

    double[] targetSnapshot(Minecraft minecraft) {
        if (!deathCamFlight.isActive()) {
            return null;
        }
        if (minecraft == null || minecraft.player == null || minecraft.level == null) {
            return null;
        }
        return deathCamFlight.targetSnapshot();
    }

    void tickCameraHijack(Minecraft minecraft) {
        boolean localDead = minecraft.player != null && minecraft.player.isDeadOrDying();
        if (localDead && !cameraHijacked && ConfigManager.isHijackDeathScreen()) {
            if (minecraft.options != null) {
                savedCameraType = minecraft.options.getCameraType();
                boolean keepFirstPerson = savedCameraType == CameraType.FIRST_PERSON
                        && ConfigManager.isFirstPersonModelEnabled()
                        && ConfigManager.isFirstPersonHeadFollowEnabled();
                if (!keepFirstPerson) {
                    minecraft.options.setCameraType(CameraType.THIRD_PERSON_BACK);
                }
                cameraHijacked = true;
            }
        } else if (!localDead && cameraHijacked) {
            restoreCamera(minecraft);
        }
    }

    void restoreCamera(Minecraft minecraft) {
        if (cameraHijacked && minecraft != null && minecraft.options != null && savedCameraType != null) {
            minecraft.options.setCameraType(savedCameraType);
        }
        cameraHijacked = false;
        // 退出死亡状态时必须把灵魂出窍关掉并把鼠标抓回，否则鼠标会一直飘在屏幕上。
        if (deathCamFlight.isActive()) {
            deathCamFlight.exit();
            if (minecraft != null && minecraft.mouseHandler != null && minecraft.gui.screen() == null) {
                minecraft.mouseHandler.grabMouse();
            }
        }
    }
}
