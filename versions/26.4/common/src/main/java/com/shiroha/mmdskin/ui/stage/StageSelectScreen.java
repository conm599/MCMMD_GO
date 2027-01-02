/* 文件职责：适配 MC 26.4 的舞台选择界面渲染入口签名。 */
package com.shiroha.mmdskin.ui.stage;

import net.minecraft.client.gui.GuiGraphicsExtractor;

public class StageSelectScreen extends StageSelectScreenBase {
    public StageSelectScreen() {
        super();
    }

    StageSelectScreen(StageWorkbenchFacade facade) {
        super(facade);
    }

    @Override
    public void extractRenderState(GuiGraphicsExtractor graphics) {
        renderStageSelect(graphics, graphics.mouseX(), graphics.mouseY(), 0.0f);
    }

    @Override
    public void extractBackground(GuiGraphicsExtractor guiGraphics) {
    }
}
