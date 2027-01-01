/* 文件职责：构建 NeoForge 侧模组配置界面并同步运行时配置。 */
package com.shiroha.mmdskin.neoforge.config;

import com.shiroha.mmdskin.asset.catalog.ModelInfo;
import com.shiroha.mmdskin.bridge.NativePortAdapters;
import com.shiroha.mmdskin.client.MmdClientRenderRuntime;
import com.shiroha.mmdskin.config.ConfigData;
import com.shiroha.mmdskin.config.UIConstants;
import com.shiroha.mmdskin.debug.client.RapidDeathTestController;
import com.shiroha.mmdskin.client.entity.MobReplacementTargets;
import com.shiroha.mmdskin.ui.settings.MmdSettingsScreen;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

public final class ModConfigScreen {
    private static final Logger LOGGER = LogManager.getLogger();

    private ModConfigScreen() {
    }

    public static Screen create(Screen parent) {
        ConfigData data = MmdSkinConfig.getData();
        return new MmdSettingsScreen(
            parent,
            data,
            ModConfigScreen::saveConfig,
            () -> MobReplacementTargets.all().stream()
                .map(t -> new MmdSettingsScreen.MobTarget(
                    t.entityTypeId().toString(), t.displayName(), t.categoryKey(), t.vanilla(), t.tagIds()))
                .toList(),
            ModConfigScreen::createModelSelections
        );
    }

    static void saveConfig(ConfigData data) {
        int rapidDeathCount = Math.max(0, data.debugRapidDeathCount);
        data.debugRapidDeathCount = 0;
        cleanupInvalidMobReplacements(data);
        MmdSkinConfig.save();
        applyPhysicsConfig(data);
        MmdClientRenderRuntime.currentIfInstalled().ifPresent(MmdClientRenderRuntime::reloadAllModels);
        if (rapidDeathCount > 0) {
            RapidDeathTestController.getInstance().start(rapidDeathCount);
        }
    }

    static List<String> createModelSelections() {
        List<String> selections = new ArrayList<>();
        selections.add(UIConstants.DEFAULT_MODEL_NAME);
        for (ModelInfo modelInfo : ModelInfo.scanModels()) {
            String folderName = modelInfo.getFolderName();
            if (!folderName.isBlank() && !selections.contains(folderName)) {
                selections.add(folderName);
            }
        }
        return selections;
    }

    static Component toModelSelectionComponent(String modelName) {
        if (modelName == null || modelName.isBlank() || UIConstants.DEFAULT_MODEL_NAME.equals(modelName)) {
            return Component.translatable("gui.mmdskin.mod_settings.mob_replacement.vanilla");
        }
        return Component.literal(modelName);
    }

    static void cleanupInvalidMobReplacements(ConfigData data) {
        Iterator<String> iterator = data.mobModelReplacements.values().iterator();
        while (iterator.hasNext()) {
            String modelName = iterator.next();
            if (modelName == null || modelName.isBlank() || ModelInfo.findByFolderName(modelName) == null) {
                iterator.remove();
            }
        }
    }

    private static void applyPhysicsConfig(ConfigData data) {
        try {
            NativePortAdapters.physics().configure(
                data.physicsEnabled,
                data.physicsGravityY,
                data.physicsFps,
                data.physicsMaxSubstepCount,
                data.physicsInertiaStrength,
                data.physicsMaxLinearVelocity,
                data.physicsMaxAngularVelocity,
                data.physicsJointsEnabled,
                data.physicsKinematicFilter,
                data.physicsDebugLog
            );
            NativePortAdapters.physics().setArmAvoidanceEnabled(data.physicsArmAvoidanceEnabled);
            NativePortAdapters.physics().setArmAvoidanceDistance(data.physicsArmAvoidanceDistance);
            NativePortAdapters.physics().setClothLegCollisionEnabled(data.physicsClothLegCollisionEnabled);
            NativePortAdapters.physics().setIdleStabilizeEnabled(data.physicsIdleStabilizeEnabled);
            NativePortAdapters.physics().setGlobalCollisionEnabled(data.physicsGlobalCollisionEnabled);
            NativePortAdapters.physics().setSoftSolverEnabled(data.physicsSoftSolverEnabled);
            NativePortAdapters.physics().setSpringBaselineOffset(data.physicsSpringBaselineOffset);
        } catch (UnsatisfiedLinkError error) {
            LOGGER.warn("Physics JNI is unavailable; skip runtime physics config sync.", error);
        }
    }
}
