/* 文件职责：验证 RagdollDeathCamController 的灵魂出窍开关、滚轮调速、空环境退出与劫持配置读取分支。 */
package com.shiroha.mmdskin.player.ragdoll;

import com.shiroha.mmdskin.config.AbstractMmdSkinConfig;
import com.shiroha.mmdskin.config.ConfigData;
import com.shiroha.mmdskin.config.ConfigManager;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RagdollDeathCamControllerTest {

    @Test
    void togglesObserveModeAndHandlesScrollAndNullMinecraftSafely() {
        RagdollDeathCamController controller = new RagdollDeathCamController();
        assertFalse(controller.isObserving());
        assertNull(controller.targetSnapshot(null));

        controller.toggleObserve(1.0, 64.0, -2.0, 90.0f);
        assertTrue(controller.isObserving());
        assertNull(controller.targetSnapshot(null));

        double initialSpeed = controller.getSpeedMultiplier();
        controller.onScroll(2.0);
        assertTrue(controller.getSpeedMultiplier() > initialSpeed);
        controller.onMouseMove(10.0, -5.0, null);

        // null Minecraft 时 stepFlight 必须自动退出观察模式，避免相机卡死
        controller.stepFlight(null, false, false, false, false, false, false, false, false);
        assertFalse(controller.isObserving());

        controller.toggleObserve(0.0, 70.0, 0.0, 0.0f);
        assertTrue(controller.isObserving());
        controller.toggleObserve(0.0, 70.0, 0.0, 0.0f);
        assertFalse(controller.isObserving());

        controller.toggleObserve(0.0, 70.0, 0.0, 0.0f);
        controller.restoreCamera(null);
        assertFalse(controller.isObserving());
    }

    @Test
    void readsHijackActiveStateFromConfigManager() {
        RagdollDeathCamController controller = new RagdollDeathCamController();
        ConfigData data = new ConfigData();
        data.hijackDeathScreen = false;
        try {
            ConfigManager.init(new AbstractMmdSkinConfig(data) {});
            assertFalse(controller.isHijackActive());

            data.hijackDeathScreen = true;
            assertTrue(controller.isHijackActive());
        } finally {
            ConfigManager.init(null);
        }
    }
}
