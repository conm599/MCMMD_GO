/* 文件职责：提供手持物（剑/弓/盾）逐模型左右手微调与实时 3D 预览界面。 */
package com.shiroha.mmdskin.ui.selector;

import com.mojang.blaze3d.platform.InputConstants;
import com.shiroha.mmdskin.client.draw.MmdHeldItemRenderer;
import com.shiroha.mmdskin.config.HeldItemTweak;
import com.shiroha.mmdskin.config.ModelConfigData;
import com.shiroha.mmdskin.ui.guide.UserGuideScreen;
import com.shiroha.mmdskin.ui.network.PlayerModelSyncManager;
import com.shiroha.mmdskin.ui.selector.application.ModelSettingsApplicationService;
import java.util.Map;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.inventory.InventoryScreen;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.client.input.MouseButtonEvent;
import net.minecraft.network.chat.Component;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;

public class HeldItemTweakScreen extends Screen {
    private static final int COLOR_BG = 0xAA0C1118;
    private static final int COLOR_PANEL_BG = 0xE6101418;
    private static final int COLOR_BORDER = 0xFF2A3A4A;
    private static final int COLOR_ACCENT = 0xFF60A0D0;
    private static final int COLOR_TEXT = 0xFFDDDDDD;
    private static final int COLOR_TEXT_DIM = 0xFF8899AA;
    private static final int COLOR_SLIDER_BG = 0x40FFFFFF;
    private static final int COLOR_SLIDER_FILL = 0xFF60A0D0;
    private static final int COLOR_HOVER = 0x28FFFFFF;
    private static final int COLOR_TAB_ACTIVE = 0xFF3A78A8;
    private static final int COLOR_TAB_IDLE = 0xFF202A34;

    private static final int PANEL_WIDTH = 200;
    private static final int MARGIN = 12;
    private static final int SLIDER_ROW_HEIGHT = 24;
    private static final int SLIDER_HEIGHT = 6;
    private static final int PARAM_COUNT = 7;

    private static final int PARAM_OFFSET_X = 0;
    private static final int PARAM_OFFSET_Y = 1;
    private static final int PARAM_OFFSET_Z = 2;
    private static final int PARAM_ROT_X = 3;
    private static final int PARAM_ROT_Y = 4;
    private static final int PARAM_ROT_Z = 5;
    private static final int PARAM_SCALE = 6;

    private static final ModelSettingsApplicationService SERVICE = ModelSelectorServices.modelSettings();

    private final String modelName;
    private final ModelConfigData parentConfig;
    private final ModelConfigData workingConfig;
    private final Screen parentScreen;

    private HeldItemTweak.Hand selectedHand = HeldItemTweak.Hand.RIGHT;
    private HeldItemTweak.Category selectedCategory = HeldItemTweak.Category.SWORD;

    private int previewX, previewY, previewW, previewH;
    private int panelX, panelY, panelH;
    private int handTabY, catTabY, slidersTopY;
    private int draggingParam = -1;

    private ItemStack cachedSword;
    private ItemStack cachedBow;
    private ItemStack cachedShield;

    public HeldItemTweakScreen(String modelName, ModelConfigData config, Screen parentScreen) {
        super(Component.translatable("gui.mmdskin.held_item_tweak.title"));
        this.modelName = modelName;
        this.parentConfig = config;
        this.workingConfig = config != null ? config.copy() : new ModelConfigData();
        this.parentScreen = parentScreen;
    }

    @Override
    protected void init() {
        super.init();

        int availableW = this.width - MARGIN * 3;
        int actualPanelW = Math.min(PANEL_WIDTH, Math.max(150, availableW / 2));
        panelX = this.width - actualPanelW - MARGIN;
        panelY = MARGIN;
        panelH = this.height - MARGIN * 2;

        previewX = MARGIN;
        previewY = MARGIN;
        previewW = Math.max(80, panelX - MARGIN * 2);
        previewH = panelH;

        handTabY = panelY + 26;
        catTabY = handTabY + 20;
        slidersTopY = catTabY + 26;

        int footerY = panelY + panelH - 24;
        int btnGap = 4;
        int btnW = (actualPanelW - 12 - btnGap * 2) / 3;

        this.addRenderableWidget(Button.builder(
                        Component.translatable("gui.mmdskin.held_item_tweak.reset_current"),
                        btn -> resetCurrent())
                .bounds(panelX + 6, footerY, btnW, 18).build());
        this.addRenderableWidget(Button.builder(
                        Component.translatable("gui.mmdskin.model_settings.save"),
                        btn -> saveAndClose())
                .bounds(panelX + 6 + btnW + btnGap, footerY, btnW, 18).build());
        this.addRenderableWidget(Button.builder(
                        Component.translatable("gui.mmdskin.held_item_tweak.done"),
                        btn -> onClose())
                .bounds(panelX + 6 + (btnW + btnGap) * 2, footerY, btnW, 18).build());

        this.addRenderableWidget(Button.builder(
                        Component.literal("?"),
                        btn -> Minecraft.getInstance().gui.setScreen(new UserGuideScreen(this, "held_item")))
                .bounds(panelX + actualPanelW - 19, panelY + 5, 14, 14).build());

        syncPreviewOverride();
    }

    private HeldItemTweak.Transform currentEditableTransform() {
        String key = HeldItemTweak.key(selectedHand, selectedCategory);
        HeldItemTweak.Transform found = workingConfig.heldItemTweaks.get(key);
        if (found == null) {
            found = new HeldItemTweak.Transform();
            workingConfig.heldItemTweaks.put(key, found);
        }
        return found;
    }

    private ItemStack previewStackFor(HeldItemTweak.Category category) {
        return switch (category) {
            case SWORD -> cachedSword != null ? cachedSword : (cachedSword = new ItemStack(Items.IRON_SWORD));
            case BOW -> cachedBow != null ? cachedBow : (cachedBow = new ItemStack(Items.BOW));
            case SHIELD -> cachedShield != null ? cachedShield : (cachedShield = new ItemStack(Items.SHIELD));
        };
    }

    private void syncPreviewOverride() {
        MmdHeldItemRenderer.setPreviewOverride(new MmdHeldItemRenderer.PreviewOverride(
                modelName,
                selectedHand,
                selectedCategory,
                previewStackFor(selectedCategory),
                currentEditableTransform().snapshot()));
    }

    private void resetCurrent() {
        currentEditableTransform().reset();
        syncPreviewOverride();
    }

    private void saveAndClose() {
        workingConfig.normalizeInPlace();
        Map<String, HeldItemTweak.Transform> savedTweaks = HeldItemTweak.copyMap(workingConfig.heldItemTweaks);
        if (parentConfig != null) {
            parentConfig.heldItemTweaks = HeldItemTweak.copyMap(savedTweaks);
        }
        // 仅合并并保存手持物微调，避免把父界面尚未点击保存的其他草稿一并落盘。
        ModelConfigData persisted = SERVICE.loadEditableConfig(modelName);
        persisted.heldItemTweaks = savedTweaks;
        SERVICE.save(modelName, persisted);
        onClose();
    }

    private boolean isEditingEquippedModel(Minecraft mc) {
        if (mc == null || mc.player == null || modelName == null) {
            return false;
        }
        String equipped = PlayerModelSyncManager.getPlayerModel(
                mc.player.getUUID(), mc.player.getName().getString(), true);
        return modelName.equals(equipped);
    }

    @Override
    public void extractRenderState(GuiGraphicsExtractor guiGraphics, int mouseX, int mouseY, float partialTick) {
        guiGraphics.fill(0, 0, this.width, this.height, COLOR_BG);

        // 左侧实时 3D 预览区
        guiGraphics.fill(previewX, previewY, previewX + previewW, previewY + previewH, COLOR_PANEL_BG);
        drawOutline(guiGraphics, previewX, previewY, previewW, previewH, COLOR_BORDER);
        guiGraphics.text(this.font, Component.translatable("gui.mmdskin.held_item_tweak.preview"),
                previewX + 8, previewY + 7, COLOR_ACCENT, false);

        Minecraft mc = Minecraft.getInstance();
        boolean equipped = isEditingEquippedModel(mc);
        LivingEntity player = mc.player;
        if (player != null && previewW > 40 && previewH > 80) {
            int entityScale = Math.max(24, Math.min(previewW, previewH) / 3);
            InventoryScreen.extractEntityInInventoryFollowsMouse(
                    guiGraphics,
                    previewX + 4,
                    previewY + 20,
                    previewX + previewW - 4,
                    previewY + previewH - 20,
                    entityScale,
                    0.0625F,
                    mouseX,
                    mouseY,
                    player);
        }
        guiGraphics.nextStratum();
        if (!equipped) {
            Component warning = Component.translatable("gui.mmdskin.held_item_tweak.preview_not_equipped");
            guiGraphics.fill(previewX + 8, previewY + 22, previewX + previewW - 8, previewY + 38, 0xCC3A2810);
            guiGraphics.centeredText(this.font, warning, previewX + previewW / 2, previewY + 26, 0xFFFFCC66);
        }
        guiGraphics.text(this.font, Component.translatable("gui.mmdskin.held_item_tweak.preview_hint"),
                previewX + 8, previewY + previewH - 14, COLOR_TEXT_DIM, false);

        // 右侧控制面板
        int actualPanelW = this.width - panelX - MARGIN;
        guiGraphics.fill(panelX, panelY, panelX + actualPanelW, panelY + panelH, COLOR_PANEL_BG);
        drawOutline(guiGraphics, panelX, panelY, actualPanelW, panelH, COLOR_BORDER);

        guiGraphics.centeredText(this.font, this.title, panelX + actualPanelW / 2, panelY + 8, COLOR_ACCENT);

        renderHandTabs(guiGraphics, panelX + 6, handTabY, actualPanelW - 12, mouseX, mouseY);
        renderCategoryTabs(guiGraphics, panelX + 6, catTabY, actualPanelW - 12, mouseX, mouseY);

        HeldItemTweak.Transform t = currentEditableTransform();
        int itemX = panelX + 6;
        int itemW = actualPanelW - 12;
        for (int i = 0; i < PARAM_COUNT; i++) {
            int y = slidersTopY + i * SLIDER_ROW_HEIGHT;
            if (y + SLIDER_ROW_HEIGHT > panelY + panelH - 28) {
                break;
            }
            renderParamSlider(guiGraphics, i, t, itemX, y, itemW, mouseX, mouseY);
        }

        super.extractRenderState(guiGraphics, mouseX, mouseY, partialTick);
    }

    @Override
    public void extractBackground(GuiGraphicsExtractor guiGraphics, int mouseX, int mouseY, float partialTick) {
    }

    private void renderHandTabs(GuiGraphicsExtractor g, int x, int y, int w, int mouseX, int mouseY) {
        int tabW = (w - 4) / 2;
        HeldItemTweak.Hand[] hands = HeldItemTweak.Hand.values();
        for (int i = 0; i < hands.length; i++) {
            int tx = x + i * (tabW + 4);
            boolean active = hands[i] == selectedHand;
            boolean hovered = inRect(mouseX, mouseY, tx, y, tabW, 16);
            g.fill(tx, y, tx + tabW, y + 16, active ? COLOR_TAB_ACTIVE : (hovered ? COLOR_HOVER : COLOR_TAB_IDLE));
            Component label = Component.translatable(hands[i] == HeldItemTweak.Hand.RIGHT
                    ? "gui.mmdskin.held_item_tweak.hand_right"
                    : "gui.mmdskin.held_item_tweak.hand_left");
            g.centeredText(this.font, label, tx + tabW / 2, y + 4, active ? 0xFFFFFFFF : COLOR_TEXT);
        }
    }

    private void renderCategoryTabs(GuiGraphicsExtractor g, int x, int y, int w, int mouseX, int mouseY) {
        HeldItemTweak.Category[] cats = HeldItemTweak.Category.values();
        int tabW = (w - 8) / 3;
        for (int i = 0; i < cats.length; i++) {
            int tx = x + i * (tabW + 4);
            boolean active = cats[i] == selectedCategory;
            boolean hovered = inRect(mouseX, mouseY, tx, y, tabW, 16);
            g.fill(tx, y, tx + tabW, y + 16, active ? COLOR_TAB_ACTIVE : (hovered ? COLOR_HOVER : COLOR_TAB_IDLE));
            Component label = Component.translatable("gui.mmdskin.held_item_tweak.cat_" + cats[i].id());
            g.centeredText(this.font, label, tx + tabW / 2, y + 4, active ? 0xFFFFFFFF : COLOR_TEXT);
        }
    }

    private void renderParamSlider(GuiGraphicsExtractor g, int param, HeldItemTweak.Transform t,
                                   int x, int y, int w, int mouseX, int mouseY) {
        if (inRect(mouseX, mouseY, x, y, w, SLIDER_ROW_HEIGHT)) {
            g.fill(x, y, x + w, y + SLIDER_ROW_HEIGHT, COLOR_HOVER);
        }
        String label = paramLabel(param);
        float value = paramValue(t, param);
        float min = paramMin(param);
        float max = paramMax(param);
        String valText = isRotationParam(param)
                ? String.format("%.0f°", value)
                : String.format("%.2f", value);

        g.text(this.font, label, x + 4, y + 2, COLOR_TEXT, false);
        g.text(this.font, valText, x + w - 4 - this.font.width(valText), y + 2, COLOR_ACCENT, false);

        int sx = x + 4;
        int sy = y + 14;
        int sw = w - 8;
        g.fill(sx, sy, sx + sw, sy + SLIDER_HEIGHT, COLOR_SLIDER_BG);

        float ratio = Math.max(0.0f, Math.min(1.0f, (value - min) / (max - min)));
        int fillW = (int) (sw * ratio);
        g.fill(sx, sy, sx + fillW, sy + SLIDER_HEIGHT, COLOR_SLIDER_FILL);
        g.fill(sx + fillW - 2, sy - 1, sx + fillW + 2, sy + SLIDER_HEIGHT + 1, 0xFFFFFFFF);
    }

    @Override
    public boolean mouseClicked(MouseButtonEvent event, boolean doubleClick) {
        if (event.button() == InputConstants.MOUSE_BUTTON_LEFT) {
            double mx = event.x();
            double my = event.y();
            int actualPanelW = this.width - panelX - MARGIN;
            int itemX = panelX + 6;
            int itemW = actualPanelW - 12;

            // 左右手切换
            int handTabW = (itemW - 4) / 2;
            HeldItemTweak.Hand[] hands = HeldItemTweak.Hand.values();
            for (int i = 0; i < hands.length; i++) {
                if (inRect(mx, my, itemX + i * (handTabW + 4), handTabY, handTabW, 16)) {
                    selectedHand = hands[i];
                    syncPreviewOverride();
                    return true;
                }
            }

            // 剑/弓/盾切换
            int catTabW = (itemW - 8) / 3;
            HeldItemTweak.Category[] cats = HeldItemTweak.Category.values();
            for (int i = 0; i < cats.length; i++) {
                if (inRect(mx, my, itemX + i * (catTabW + 4), catTabY, catTabW, 16)) {
                    selectedCategory = cats[i];
                    syncPreviewOverride();
                    return true;
                }
            }

            // 滑块点击
            for (int i = 0; i < PARAM_COUNT; i++) {
                int y = slidersTopY + i * SLIDER_ROW_HEIGHT;
                if (y + SLIDER_ROW_HEIGHT > panelY + panelH - 28) {
                    break;
                }
                if (inRect(mx, my, itemX, y, itemW, SLIDER_ROW_HEIGHT)) {
                    draggingParam = i;
                    updateParamFromMouse(mx, itemX, itemW, i);
                    return true;
                }
            }
        }
        return super.mouseClicked(event, doubleClick);
    }

    @Override
    public boolean mouseDragged(MouseButtonEvent event, double dragX, double dragY) {
        if (event.button() == InputConstants.MOUSE_BUTTON_LEFT && draggingParam >= 0) {
            int actualPanelW = this.width - panelX - MARGIN;
            updateParamFromMouse(event.x(), panelX + 6, actualPanelW - 12, draggingParam);
            return true;
        }
        return super.mouseDragged(event, dragX, dragY);
    }

    @Override
    public boolean mouseReleased(MouseButtonEvent event) {
        if (event.button() == InputConstants.MOUSE_BUTTON_LEFT && draggingParam >= 0) {
            draggingParam = -1;
            return true;
        }
        return super.mouseReleased(event);
    }

    private void updateParamFromMouse(double mouseX, int itemX, int itemW, int param) {
        int sx = itemX + 4;
        int sw = Math.max(1, itemW - 8);
        float ratio = Math.max(0.0f, Math.min(1.0f, (float) (mouseX - sx) / sw));
        float min = paramMin(param);
        float max = paramMax(param);
        float raw = min + ratio * (max - min);
        float value = isRotationParam(param)
                ? Math.round(raw)
                : Math.round(raw * 100.0f) / 100.0f;
        setParamValue(currentEditableTransform(), param, value);
        syncPreviewOverride();
    }

    private String paramLabel(int param) {
        return switch (param) {
            case PARAM_OFFSET_X -> Component.translatable("gui.mmdskin.held_item_tweak.offset_x").getString();
            case PARAM_OFFSET_Y -> Component.translatable("gui.mmdskin.held_item_tweak.offset_y").getString();
            case PARAM_OFFSET_Z -> Component.translatable("gui.mmdskin.held_item_tweak.offset_z").getString();
            case PARAM_ROT_X -> Component.translatable("gui.mmdskin.held_item_tweak.rot_x").getString();
            case PARAM_ROT_Y -> Component.translatable("gui.mmdskin.held_item_tweak.rot_y").getString();
            case PARAM_ROT_Z -> Component.translatable("gui.mmdskin.held_item_tweak.rot_z").getString();
            default -> Component.translatable("gui.mmdskin.held_item_tweak.scale").getString();
        };
    }

    private static float paramValue(HeldItemTweak.Transform t, int param) {
        return switch (param) {
            case PARAM_OFFSET_X -> t.offsetX;
            case PARAM_OFFSET_Y -> t.offsetY;
            case PARAM_OFFSET_Z -> t.offsetZ;
            case PARAM_ROT_X -> t.rotX;
            case PARAM_ROT_Y -> t.rotY;
            case PARAM_ROT_Z -> t.rotZ;
            default -> t.scale;
        };
    }

    private static void setParamValue(HeldItemTweak.Transform t, int param, float value) {
        switch (param) {
            case PARAM_OFFSET_X -> t.offsetX = value;
            case PARAM_OFFSET_Y -> t.offsetY = value;
            case PARAM_OFFSET_Z -> t.offsetZ = value;
            case PARAM_ROT_X -> t.rotX = value;
            case PARAM_ROT_Y -> t.rotY = value;
            case PARAM_ROT_Z -> t.rotZ = value;
            default -> t.scale = value;
        }
    }

    private static boolean isRotationParam(int param) {
        return param >= PARAM_ROT_X && param <= PARAM_ROT_Z;
    }

    private static float paramMin(int param) {
        if (isRotationParam(param)) {
            return HeldItemTweak.MIN_ROT;
        }
        return param == PARAM_SCALE ? HeldItemTweak.MIN_SCALE : HeldItemTweak.MIN_OFFSET;
    }

    private static float paramMax(int param) {
        if (isRotationParam(param)) {
            return HeldItemTweak.MAX_ROT;
        }
        return param == PARAM_SCALE ? HeldItemTweak.MAX_SCALE : HeldItemTweak.MAX_OFFSET;
    }

    @Override
    public boolean keyPressed(KeyEvent event) {
        if (event.isEscape()) {
            onClose();
            return true;
        }
        return super.keyPressed(event);
    }

    @Override
    public void removed() {
        MmdHeldItemRenderer.clearPreviewOverride();
        super.removed();
    }

    @Override
    public void onClose() {
        MmdHeldItemRenderer.clearPreviewOverride();
        Minecraft.getInstance().gui.setScreen(parentScreen);
    }

    @Override
    public boolean isPauseScreen() {
        return false;
    }

    private static boolean inRect(double mx, double my, int x, int y, int w, int h) {
        return mx >= x && mx < x + w && my >= y && my < y + h;
    }

    private static void drawOutline(GuiGraphicsExtractor g, int x, int y, int w, int h, int color) {
        g.fill(x, y, x + w, y + 1, color);
        g.fill(x, y + h - 1, x + w, y + h, color);
        g.fill(x, y, x + 1, y + h, color);
        g.fill(x + w - 1, y, x + w, y + h, color);
    }
}
