// 文件职责：验证独立轮盘快捷键分发、禁用守卫与同帧互斥行为。
package com.shiroha.mmdskin.ui.wheel;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class WheelHotkeyDispatcherTest {
    @Test
    void dispatchesEachHotkeyIndependently() {
        List<String> calls = new ArrayList<>();
        WheelHotkeyDispatcher dispatcher = new WheelHotkeyDispatcher(
                () -> true,
                () -> calls.add("action"),
                () -> calls.add("morph"),
                () -> calls.add("stop")
        );

        assertFalse(dispatcher.dispatch(false, false, false));
        assertTrue(dispatcher.dispatch(true, false, false));
        assertTrue(dispatcher.dispatch(false, true, false));
        assertTrue(dispatcher.dispatch(false, false, true));

        assertEquals(List.of("action", "morph", "stop"), calls);
    }

    @Test
    void suppressesAllActionsWhenCannotTrigger() {
        AtomicBoolean canTrigger = new AtomicBoolean(false);
        List<String> calls = new ArrayList<>();
        WheelHotkeyDispatcher dispatcher = new WheelHotkeyDispatcher(
                canTrigger::get,
                () -> calls.add("action"),
                () -> calls.add("morph"),
                () -> calls.add("stop")
        );

        assertFalse(dispatcher.dispatch(true, true, true));
        assertTrue(calls.isEmpty());

        canTrigger.set(true);
        assertTrue(dispatcher.dispatch(false, false, true));
        assertEquals(List.of("stop"), calls);
    }

    @Test
    void dispatchesAtMostOneHotkeyPerTickInDeterministicOrder() {
        List<String> calls = new ArrayList<>();
        WheelHotkeyDispatcher dispatcher = new WheelHotkeyDispatcher(
                () -> true,
                () -> calls.add("action"),
                () -> calls.add("morph"),
                () -> calls.add("stop")
        );

        assertTrue(dispatcher.dispatch(true, true, true));
        assertTrue(dispatcher.dispatch(false, true, true));
        assertEquals(List.of("action", "morph"), calls);
    }

    @Test
    void ignoresUnboundKeyMappings() {
        assertFalse(WheelHotkeyDispatcher.shouldConsume(true));
        assertTrue(WheelHotkeyDispatcher.shouldConsume(false));
    }
}
