/* 文件职责：适配 MC 26.4 的设置界面渲染入口、EditBox 可见性与输入捕获。 */
package com.shiroha.mmdskin.ui.settings;

import com.shiroha.mmdskin.config.ConfigData;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.screens.Screen;

import java.util.List;
import java.util.function.Consumer;
import java.util.function.Supplier;

public final class MmdSettingsScreen extends MmdSettingsScreenBase {
    public MmdSettingsScreen(
            Screen parent,
            ConfigData liveData,
            Consumer<ConfigData> onSave,
            Supplier<List<MobTarget>> mobTargetsSupplier,
            Supplier<List<String>> modelSelectionsSupplier) {
        super(parent, liveData, onSave, mobTargetsSupplier, modelSelectionsSupplier);
    }

    @Override
    public void extractRenderState(GuiGraphicsExtractor g) {
        renderSettingsScreen(g, g.mouseX(), g.mouseY(), 0.0f);
    }

    @Override
    protected void renderScreenSuper(GuiGraphicsExtractor g, int mouseX, int mouseY, float partialTick) {
        super.extractRenderState(g);
    }

    @Override
    protected void setSearchBoxVisible(EditBox box, boolean visible) {
        box.setVisible(visible);
    }

    @Override
    protected boolean isSearchBoxVisible(EditBox box) {
        return box.isVisible();
    }

    @Override
    public boolean isInputCaptured() {
        return numberEditor.isEditing() || super.isInputCaptured();
    }
}
