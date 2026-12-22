package com.shiroha.mmdskin.player.runtime;

import org.junit.jupiter.api.Test;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;

class SleepPhysicsControllerTest {
    @Test
    void pausesWhileSleepingAndResumesAfter80msDelay() {
        SleepPhysicsController controller = new SleepPhysicsController();
        UUID player = UUID.randomUUID();
        long t0 = 1_000_000_000L;

        // 清醒状态正常放行
        assertEquals(SleepPhysicsController.Decision.ALLOW, controller.update(player, false, t0));

        // 刚躺下：立即暂停；持续睡觉：保持抑制
        assertEquals(SleepPhysicsController.Decision.PAUSE_NOW, controller.update(player, true, t0 + 10_000_000L));
        assertEquals(SleepPhysicsController.Decision.SUPPRESS, controller.update(player, true, t0 + 50_000_000L));

        // 刚起床：开始 80ms 倒计时，保持关闭物理
        long wake = t0 + 100_000_000L;
        assertEquals(SleepPhysicsController.Decision.SUPPRESS, controller.update(player, false, wake));
        assertEquals(SleepPhysicsController.Decision.SUPPRESS, controller.update(player, false, wake + 79_999_999L));

        // 满 0.08s：触发重置并恢复，之后正常放行
        assertEquals(SleepPhysicsController.Decision.RESUME_NOW, controller.update(player, false, wake + 80_000_000L));
        assertEquals(SleepPhysicsController.Decision.ALLOW, controller.update(player, false, wake + 100_000_000L));
    }

    @Test
    void sleepingAgainDuringWakeDelayCancelsResume() {
        SleepPhysicsController controller = new SleepPhysicsController();
        UUID player = UUID.randomUUID();
        long t0 = 5_000_000_000L;

        assertEquals(SleepPhysicsController.Decision.PAUSE_NOW, controller.update(player, true, t0));
        assertEquals(SleepPhysicsController.Decision.SUPPRESS, controller.update(player, false, t0 + 10_000_000L));
        // 起床后 30ms 又重新睡觉，不能在 80ms 时误恢复
        assertEquals(SleepPhysicsController.Decision.PAUSE_NOW, controller.update(player, true, t0 + 40_000_000L));
        assertEquals(SleepPhysicsController.Decision.SUPPRESS, controller.update(player, true, t0 + 200_000_000L));
    }
}
