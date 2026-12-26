package com.shiroha.mmdskin.ui.wheel.service;

import com.shiroha.mmdskin.player.runtime.MmdSkinRendererPlayerHelper;
import com.shiroha.mmdskin.ui.config.ActionWheelConfig;
import com.shiroha.mmdskin.ui.network.ActionWheelNetworkHandler;
import net.minecraft.client.Minecraft;
import net.minecraft.network.chat.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.function.Supplier;

public class DefaultActionWheelService implements ActionWheelService {
    public static final String STOP_ACTION_ID = "__stop_action__";
    static final String STOP_ACTION_LANG_KEY = "gui.mmdskin.action_wheel.stop";
    static final String STOP_ACTION_FALLBACK = "停止动作";

    private final Supplier<List<ActionWheelConfig.ActionEntry>> actionEntriesSupplier;
    private final ActionRuntimePort runtimePort;
    private final ActionSyncPort syncPort;
    private final Supplier<String> stopLabelSupplier;

    public DefaultActionWheelService() {
        this(() -> ActionWheelConfig.getInstance().getDisplayedActions(), new MinecraftActionRuntimePort(),
                ActionWheelNetworkHandler.getInstance(), DefaultActionWheelService::defaultStopLabel);
    }

    DefaultActionWheelService(Supplier<List<ActionWheelConfig.ActionEntry>> actionEntriesSupplier,
                              ActionRuntimePort runtimePort,
                              ActionSyncPort syncPort) {
        this(actionEntriesSupplier, runtimePort, syncPort, DefaultActionWheelService::defaultStopLabel);
    }

    DefaultActionWheelService(Supplier<List<ActionWheelConfig.ActionEntry>> actionEntriesSupplier,
                              ActionRuntimePort runtimePort,
                              ActionSyncPort syncPort,
                              Supplier<String> stopLabelSupplier) {
        this.actionEntriesSupplier = Objects.requireNonNull(actionEntriesSupplier, "actionEntriesSupplier");
        this.runtimePort = Objects.requireNonNull(runtimePort, "runtimePort");
        this.syncPort = Objects.requireNonNull(syncPort, "syncPort");
        this.stopLabelSupplier = Objects.requireNonNull(stopLabelSupplier, "stopLabelSupplier");
    }

    @Override
    public List<ActionOption> loadActions() {
        List<ActionOption> options = new ArrayList<>();
        for (ActionWheelConfig.ActionEntry entry : actionEntriesSupplier.get()) {
            options.add(new ActionOption(entry.name, entry.animId));
        }
        options.add(new ActionOption(stopLabelSupplier.get(), STOP_ACTION_ID));
        return List.copyOf(options);
    }

    @Override
    public void selectAction(String animId) {
        if (animId == null || animId.isEmpty()) {
            return;
        }
        if (STOP_ACTION_ID.equals(animId)) {
            if (runtimePort.stopLocalAction()) {
                syncPort.syncAnimStop();
            }
            return;
        }
        if (runtimePort.playLocalAction(animId)) {
            syncPort.syncAction(animId);
        }
    }

    private static String defaultStopLabel() {
        return Component.translatableWithFallback(STOP_ACTION_LANG_KEY, STOP_ACTION_FALLBACK).getString();
    }

    interface ActionRuntimePort {
        boolean playLocalAction(String animId);

        boolean stopLocalAction();
    }

    private static final class MinecraftActionRuntimePort implements ActionRuntimePort {
        @Override
        public boolean playLocalAction(String animId) {
            Minecraft mc = Minecraft.getInstance();
            if (mc.player == null) {
                return false;
            }
            MmdSkinRendererPlayerHelper.CustomAnim(mc.player, animId);
            return true;
        }

        @Override
        public boolean stopLocalAction() {
            Minecraft mc = Minecraft.getInstance();
            if (mc.player == null) {
                return false;
            }
            MmdSkinRendererPlayerHelper.ResetPhysics(mc.player);
            return true;
        }
    }
}
