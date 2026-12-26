// 文件职责：分发动作轮盘、表情轮盘与停止当前动作三个独立快捷键的触发事件。
package com.shiroha.mmdskin.ui.wheel;

import com.shiroha.mmdskin.ui.wheel.service.DefaultActionWheelService;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;

import java.util.Objects;
import java.util.function.BooleanSupplier;

public final class WheelHotkeyDispatcher {
    private final BooleanSupplier canTrigger;
    private final Runnable openActionWheel;
    private final Runnable openMorphWheel;
    private final Runnable stopCurrentAction;

    public WheelHotkeyDispatcher(BooleanSupplier canTrigger,
                                 Runnable openActionWheel,
                                 Runnable openMorphWheel,
                                 Runnable stopCurrentAction) {
        this.canTrigger = Objects.requireNonNull(canTrigger, "canTrigger");
        this.openActionWheel = Objects.requireNonNull(openActionWheel, "openActionWheel");
        this.openMorphWheel = Objects.requireNonNull(openMorphWheel, "openMorphWheel");
        this.stopCurrentAction = Objects.requireNonNull(stopCurrentAction, "stopCurrentAction");
    }

    public static WheelHotkeyDispatcher createDefault() {
        return new WheelHotkeyDispatcher(
                () -> {
                    Minecraft mc = Minecraft.getInstance();
                    return mc != null && mc.player != null && mc.gui != null && mc.gui.screen() == null;
                },
                () -> {
                    Minecraft mc = Minecraft.getInstance();
                    if (mc != null && mc.gui != null) {
                        mc.gui.setScreen(new ActionWheelScreen());
                    }
                },
                () -> {
                    Minecraft mc = Minecraft.getInstance();
                    if (mc != null && mc.gui != null) {
                        mc.gui.setScreen(new MorphWheelScreen(null));
                    }
                },
                () -> new DefaultActionWheelService().selectAction(DefaultActionWheelService.STOP_ACTION_ID)
        );
    }

    public boolean tick(KeyMapping actionWheelKey, KeyMapping morphWheelKey, KeyMapping stopActionKey) {
        boolean actionPressed = drainClicks(actionWheelKey);
        boolean morphPressed = drainClicks(morphWheelKey);
        boolean stopPressed = drainClicks(stopActionKey);
        return dispatch(actionPressed, morphPressed, stopPressed);
    }

    public boolean dispatch(boolean actionPressed, boolean morphPressed, boolean stopPressed) {
        if (!canTrigger.getAsBoolean()) {
            return false;
        }
        if (actionPressed) {
            openActionWheel.run();
            return true;
        }
        if (morphPressed) {
            openMorphWheel.run();
            return true;
        }
        if (stopPressed) {
            stopCurrentAction.run();
            return true;
        }
        return false;
    }

    static boolean shouldConsume(boolean unbound) {
        return !unbound;
    }

    private static boolean drainClicks(KeyMapping keyMapping) {
        if (keyMapping == null || !shouldConsume(keyMapping.isUnbound())) {
            return false;
        }
        boolean pressed = false;
        while (keyMapping.consumeClick()) {
            pressed = true;
        }
        return pressed;
    }
}
