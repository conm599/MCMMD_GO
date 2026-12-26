package com.shiroha.mmdskin.ui.selector.anim;

import com.mojang.blaze3d.platform.InputConstants;
import com.shiroha.mmdskin.client.MmdClientRenderRuntime;
import com.shiroha.mmdskin.client.animation.AnimationAssetCatalog;
import com.shiroha.mmdskin.config.PathConstants;
import com.shiroha.mmdskin.config.anim.AnimationPackMode;
import com.shiroha.mmdskin.config.anim.AnimationSelectionConfig;
import com.shiroha.mmdskin.config.anim.AnimationSlotRule;
import com.shiroha.mmdskin.config.anim.AnimationSlotSource;
import com.shiroha.mmdskin.config.anim.SprintVariant;
import com.shiroha.mmdskin.ui.chrome.TranslucentTrayChrome;
import com.shiroha.mmdskin.ui.settings.SettingsI18n;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.client.input.MouseButtonEvent;
import net.minecraft.network.chat.Component;

import java.util.ArrayList;
import java.util.List;

/**
 * 专门的动作包与动作选择界面：顶部三模式切换（内置新动作 / 内置旧动作 / 自定义），
 * 左侧分类导航，右侧卡片式单选/四态按钮/死亡布娃娃随机池勾选（彻底弃用滑块和循环点击）。
 */
public final class AnimationSelectionScreen extends Screen {
    private static final int OUTER_MARGIN = 14;
    private static final int SIDEBAR_WIDTH = 104;
    private static final int HEADER_HEIGHT = 48;
    private static final int FOOTER_HEIGHT = 32;
    private static final int ROW_HEIGHT = 28;
    private static final int SUB_ROW_HEIGHT = 18;
    private static final int ROW_GAP = 4;

    private static final int COLOR_ACCENT = 0xFF40C080;
    private static final int COLOR_DISABLED_ACTIVE = 0xFFB84444;
    private static final int COLOR_WARN = 0xFFE6A23C;
    private static final int COLOR_MUTED = 0xFF6B7280;
    private static final int COLOR_SELECTED_BG = 0xCC245243;

    private final Screen parentScreen;
    private final AnimationSelectionState state;
    private final AnimationAssetCatalog catalog;
    private boolean dirty;
    private Button saveButton;

    private int panelX;
    private int panelY;
    private int panelW;
    private int panelH;
    private int contentX;
    private int contentY;
    private int contentW;
    private int contentBottom;
    private int scrollOffset;
    private int maxScroll;

    public AnimationSelectionScreen(Screen parentScreen) {
        super(Component.translatable("mmdskin.anim.screen.title"));
        this.parentScreen = parentScreen;
        this.state = new AnimationSelectionState(AnimationSelectionConfig.current());
        this.catalog = resolveCatalog();
    }

    private static AnimationAssetCatalog resolveCatalog() {
        var runtime = MmdClientRenderRuntime.currentIfInstalled().orElse(null);
        if (runtime != null) {
            return runtime.animations().catalog();
        }
        return new AnimationAssetCatalog(
                PathConstants.getDefaultAnimNewDir(),
                PathConstants.getDefaultAnimDir(),
                PathConstants.getRagdollAnimDir(),
                PathConstants.getCustomAnimDir());
    }

    @Override
    protected void init() {
        super.init();
        this.clearWidgets();

        panelW = Math.min(this.width - OUTER_MARGIN * 2, 620);
        panelH = Math.min(this.height - OUTER_MARGIN * 2, 360);
        panelX = (this.width - panelW) / 2;
        panelY = (this.height - panelH) / 2;

        contentX = panelX + SIDEBAR_WIDTH + 10;
        contentY = panelY + HEADER_HEIGHT + 4;
        contentW = panelW - SIDEBAR_WIDTH - 22;
        contentBottom = panelY + panelH - FOOTER_HEIGHT - 4;

        buildModeTabs();
        buildCategoryButtons();
        buildFooterButtons();
        updateMaxScroll();
    }

    private void buildModeTabs() {
        int tabY = panelY + 22;
        int tabGap = 6;
        int totalTabW = panelW - 24;
        int tabW = (totalTabW - tabGap * 2) / 3;
        AnimationPackMode[] modes = AnimationPackMode.values();
        for (int i = 0; i < modes.length; i++) {
            AnimationPackMode tabMode = modes[i];
            boolean active = state.mode() == tabMode;
            Component label = Component.literal(active ? "● " : "")
                    .append(Component.translatable(tabMode.translationKey()));
            this.addRenderableWidget(Button.builder(label, btn -> {
                        state.setMode(tabMode);
                        markDirty();
                        scrollOffset = 0;
                        init();
                    })
                    .bounds(panelX + 12 + i * (tabW + tabGap), tabY, tabW, 20)
                    .build());
        }
    }

    private void buildCategoryButtons() {
        AnimationSelectionState.Category[] categories = AnimationSelectionState.Category.values();
        int catY = contentY;
        for (AnimationSelectionState.Category cat : categories) {
            boolean active = state.selectedCategory() == cat;
            Component label = Component.literal(active ? "▸ " : "")
                    .append(Component.translatable(cat.translationKey()));
            this.addRenderableWidget(Button.builder(label, btn -> {
                        state.selectCategory(cat);
                        scrollOffset = 0;
                        init();
                    })
                    .bounds(panelX + 8, catY, SIDEBAR_WIDTH - 8, 22)
                    .build());
            catY += 26;
        }
    }

    private void buildFooterButtons() {
        int footerY = panelY + panelH - FOOTER_HEIGHT + 6;
        int btnH = 20;
        int gap = 5;
        int btnW = (panelW - 24 - gap * 4) / 5;
        int x = panelX + 12;

        this.addRenderableWidget(Button.builder(
                        Component.translatable("mmdskin.anim.btn.open_dir"),
                        btn -> AnimationDirectoryActions.openForCategory(state.selectedCategory()))
                .bounds(x, footerY, btnW, btnH).build());
        x += btnW + gap;

        this.addRenderableWidget(Button.builder(
                        Component.translatable("mmdskin.anim.btn.rescan"),
                        btn -> {
                            catalog.rescan();
                            updateMaxScroll();
                        })
                .bounds(x, footerY, btnW, btnH).build());
        x += btnW + gap;

        this.addRenderableWidget(Button.builder(
                        Component.translatable("mmdskin.anim.btn.reset"),
                        btn -> {
                            state.resetDefaults();
                            markDirty();
                            scrollOffset = 0;
                            init();
                        })
                .bounds(x, footerY, btnW, btnH).build());
        x += btnW + gap;

        saveButton = this.addRenderableWidget(Button.builder(
                        saveButtonLabel(),
                        btn -> saveAndReload())
                .bounds(x, footerY, btnW, btnH).build());
        x += btnW + gap;

        this.addRenderableWidget(Button.builder(
                        Component.translatable("gui.cancel"),
                        btn -> onClose())
                .bounds(x, footerY, btnW, btnH).build());
    }

    private void saveAndReload() {
        AnimationSelectionConfig.save(state.toConfig());
        dirty = false;
        updateSaveButtonLabel();
        var runtime = MmdClientRenderRuntime.currentIfInstalled().orElse(null);
        if (runtime != null) {
            runtime.animations().reloadAll();
        }
        onClose();
    }

    private void markDirty() {
        dirty = true;
        updateSaveButtonLabel();
    }

    private void updateSaveButtonLabel() {
        if (saveButton != null) {
            saveButton.setMessage(saveButtonLabel());
        }
    }

    private Component saveButtonLabel() {
        Component base = Component.translatable("mmdskin.anim.btn.save");
        return dirty ? Component.literal("* ").append(base) : base;
    }

    private List<RowLayout> buildVisibleRows() {
        List<RowLayout> rows = new ArrayList<>();
        int y = 0;
        AnimationSelectionState.Category cat = state.selectedCategory();

        if (cat == AnimationSelectionState.Category.RAGDOLL) {
            if (state.mode() == AnimationPackMode.BUILTIN_OLD) {
                rows.add(RowLayout.notice(y, 38, "mmdskin.anim.ragdoll.old_notice"));
                return rows;
            }
            rows.add(RowLayout.poolToolbar(y, 24));
            y += 28;
            List<String> candidates = catalog.listDeathPoolCandidates();
            if (candidates.isEmpty()) {
                rows.add(RowLayout.notice(y, 32, "mmdskin.anim.ragdoll.empty_notice"));
                return rows;
            }
            for (String token : candidates) {
                rows.add(RowLayout.poolCheckbox(y, SUB_ROW_HEIGHT + 4, token));
                y += SUB_ROW_HEIGHT + 7;
            }
            return rows;
        }

        if (state.mode() == AnimationPackMode.BUILTIN_NEW) {
            if (cat == AnimationSelectionState.Category.MOVEMENT) {
                rows.add(RowLayout.sprintCard(y, 34));
                y += 38;
                rows.add(RowLayout.notice(y, 28, "mmdskin.anim.new.movement_notice"));
                return rows;
            }
            if (cat == AnimationSelectionState.Category.HURT) {
                rows.add(RowLayout.hurtToggleCard(y, 34));
                y += 38;
                rows.add(RowLayout.notice(y, 28, "mmdskin.anim.new.hurt_notice"));
                return rows;
            }
            if (cat == AnimationSelectionState.Category.OTHER) {
                rows.add(RowLayout.notice(y, 40, "mmdskin.anim.new.sit_stand_notice"));
                return rows;
            }
            rows.add(RowLayout.notice(y, 34, "mmdskin.anim.new.combat_notice"));
            return rows;
        }

        if (state.mode() == AnimationPackMode.BUILTIN_OLD) {
            rows.add(RowLayout.notice(y, 44, "mmdskin.anim.old.mode_notice"));
            return rows;
        }

        // CUSTOM 模式：每个槽位一张卡片（新 / 旧 / 自定义 / 禁用 四态按钮 + 可展开文件列表）
        List<String> allTokens = catalog.listAllCandidateTokens();
        for (AnimationSelectionState.SlotDescriptor slot : state.slotsFor(cat)) {
            rows.add(RowLayout.slotCard(y, ROW_HEIGHT, slot));
            y += ROW_HEIGHT + ROW_GAP;
            if (slot.slotKey().equals(state.expandedSlotKey())) {
                for (String token : allTokens) {
                    rows.add(RowLayout.fileOption(y, SUB_ROW_HEIGHT, slot.slotKey(), token));
                    y += SUB_ROW_HEIGHT + 2;
                }
                y += 4;
            }
        }
        return rows;
    }

    private void updateMaxScroll() {
        List<RowLayout> rows = buildVisibleRows();
        int totalH = rows.isEmpty() ? 0 : rows.get(rows.size() - 1).y + rows.get(rows.size() - 1).height;
        int viewH = Math.max(1, contentBottom - contentY);
        maxScroll = Math.max(0, totalH - viewH);
        scrollOffset = Math.max(0, Math.min(scrollOffset, maxScroll));
    }

    @Override
    public void extractBackground(GuiGraphicsExtractor guiGraphics, int mouseX, int mouseY, float partialTick) {
    }

    @Override
    public void extractRenderState(GuiGraphicsExtractor guiGraphics, int mouseX, int mouseY, float partialTick) {
        TranslucentTrayChrome.drawOverlay(guiGraphics, this.width, this.height);
        TranslucentTrayChrome.drawPanel(guiGraphics, panelX, panelY, panelW, panelH);

        guiGraphics.centeredText(this.font, this.title, panelX + panelW / 2, panelY + 8, TranslucentTrayChrome.TITLE_TEXT);
        TranslucentTrayChrome.drawSeparator(guiGraphics, panelX + 8, contentY - 4, panelW - 16);

        // 左侧与右侧分割线
        guiGraphics.fill(panelX + SIDEBAR_WIDTH + 4, contentY, panelX + SIDEBAR_WIDTH + 5, contentBottom, 0x44FFFFFF);

        List<RowLayout> rows = buildVisibleRows();
        guiGraphics.enableScissor(contentX, contentY, contentX + contentW, contentBottom);
        for (RowLayout row : rows) {
            int drawY = contentY + row.y - scrollOffset;
            if (drawY + row.height < contentY || drawY > contentBottom) {
                continue;
            }
            renderRow(guiGraphics, row, contentX, drawY, contentW - 8, mouseX, mouseY);
        }
        guiGraphics.disableScissor();

        if (maxScroll > 0) {
            guiGraphics.nextStratum();
            TranslucentTrayChrome.drawScrollbar(guiGraphics, contentX + contentW - 4, contentY, contentBottom, scrollOffset, maxScroll);
        }

        super.extractRenderState(guiGraphics, mouseX, mouseY, partialTick);
    }

    private void renderRow(GuiGraphicsExtractor g, RowLayout row, int x, int y, int w, int mouseX, int mouseY) {
        switch (row.kind) {
            case NOTICE -> {
                g.fill(x, y, x + w, y + row.height, 0x441B2028);
                g.fill(x, y, x + 2, y + row.height, COLOR_WARN);
                String text = Component.translatable(row.textKey).getString();
                g.text(this.font, trimToWidth(text, w - 14), x + 8, y + (row.height - 8) / 2, TranslucentTrayChrome.BODY_TEXT);
            }
            case SPRINT_CARD -> {
                g.fill(x, y, x + w, y + row.height, TranslucentTrayChrome.CARD_BACKGROUND);
                g.text(this.font, Component.translatable("mmdskin.anim.sprint.label"), x + 8, y + 13, TranslucentTrayChrome.BODY_TEXT);
                SprintVariant[] variants = SprintVariant.values();
                int bx = x + w - 216;
                for (SprintVariant v : variants) {
                    boolean active = state.sprintVariant() == v;
                    drawMiniPill(g, bx, y + 8, 68, 18, Component.translatable(v.translationKey()).getString(), active,
                            isHovered(mouseX, mouseY, bx, y + 8, 68, 18));
                    bx += 72;
                }
            }
            case HURT_TOGGLE_CARD -> {
                g.fill(x, y, x + w, y + row.height, TranslucentTrayChrome.CARD_BACKGROUND);
                g.text(this.font, Component.translatable("mmdskin.anim.hurt.label"), x + 8, y + 13, TranslucentTrayChrome.BODY_TEXT);
                int onX = x + w - 150;
                drawMiniPill(g, onX, y + 8, 70, 18,
                        Component.translatable("mmdskin.anim.common.enable").getString(),
                        state.hurtEnabledInNewMode(),
                        isHovered(mouseX, mouseY, onX, y + 8, 70, 18));
                int offX = x + w - 74;
                drawMiniPill(g, offX, y + 8, 70, 18,
                        Component.translatable("mmdskin.anim.source.disabled").getString(),
                        !state.hurtEnabledInNewMode(),
                        isHovered(mouseX, mouseY, offX, y + 8, 70, 18),
                        true);
            }
            case POOL_TOOLBAR -> {
                String countText = Component.translatable("mmdskin.anim.ragdoll.pool_count",
                        state.ragdollDeathPool().size()).getString();
                g.text(this.font, countText, x + 4, y + 8, TranslucentTrayChrome.TITLE_TEXT);
                drawMiniPill(g, x + w - 116, y + 2, 54, 18,
                        Component.translatable("mmdskin.anim.btn.select_all").getString(), false,
                        isHovered(mouseX, mouseY, x + w - 116, y + 2, 54, 18));
                drawMiniPill(g, x + w - 58, y + 2, 54, 18,
                        Component.translatable("mmdskin.anim.btn.clear_all").getString(), false,
                        isHovered(mouseX, mouseY, x + w - 58, y + 2, 54, 18));
            }
            case POOL_CHECKBOX -> {
                boolean checked = state.isInDeathPool(row.token);
                boolean hover = isHovered(mouseX, mouseY, x, y, w, row.height);
                g.fill(x, y, x + w, y + row.height, checked ? COLOR_SELECTED_BG : TranslucentTrayChrome.cardBackground(false, hover));
                String box = checked ? "[✓] " : "[ ] ";
                g.text(this.font, box + formatTokenDisplay(row.token), x + 8, y + 7,
                        checked ? COLOR_ACCENT : TranslucentTrayChrome.BODY_TEXT);
            }
            case SLOT_CARD -> {
                AnimationSlotRule rule = state.ruleFor(row.slot.slotKey());
                g.fill(x, y, x + w, y + row.height, TranslucentTrayChrome.CARD_BACKGROUND);
                int accent = rule.source() == AnimationSlotSource.DISABLED ? COLOR_MUTED : COLOR_ACCENT;
                g.fill(x, y + 2, x + 2, y + row.height - 2, accent);
                String label = Component.translatable(row.slot.labelKey()).getString();
                g.text(this.font, label, x + 8, y + 5, TranslucentTrayChrome.TITLE_TEXT);
                String currentInfo = (rule.source() == AnimationSlotSource.CUSTOM && rule.customFile() != null)
                        ? formatTokenDisplay(rule.customFile())
                        : Component.translatable(rule.source().translationKey()).getString();
                g.text(this.font, trimToWidth(currentInfo, Math.max(60, w - 220)), x + 8, y + 16,
                        rule.source() == AnimationSlotSource.DISABLED ? 0xFFD98A8A : TranslucentTrayChrome.SUBTITLE_TEXT);

                // 右侧状态按钮：仅对存在内置新动作的槽位显示「新」，其余槽位左侧留空以保持列对齐
                AnimationSlotSource[] sources = AnimationSlotSource.values();
                int bx = x + w - 188;
                for (AnimationSlotSource src : sources) {
                    int bw = src == AnimationSlotSource.CUSTOM ? 50 : 42;
                    if (src == AnimationSlotSource.NEW && !row.slot.hasBuiltinNew()) {
                        bx += bw + 4;
                        continue;
                    }
                    boolean active = rule.source() == src;
                    drawMiniPill(g, bx, y + 5, bw, 18,
                            Component.translatable(src.translationKey()).getString(),
                            active, isHovered(mouseX, mouseY, bx, y + 5, bw, 18),
                            src == AnimationSlotSource.DISABLED);
                    bx += bw + 4;
                }
            }
            case FILE_OPTION -> {
                AnimationSlotRule rule = state.ruleFor(row.slotKey);
                boolean selected = row.token.equals(rule.customFile());
                boolean hover = isHovered(mouseX, mouseY, x + 16, y, w - 16, row.height);
                g.fill(x + 16, y, x + w, y + row.height,
                        selected ? COLOR_SELECTED_BG : TranslucentTrayChrome.cardBackground(false, hover));
                g.text(this.font, (selected ? "● " : "○ ") + formatTokenDisplay(row.token),
                        x + 24, y + 5, selected ? COLOR_ACCENT : TranslucentTrayChrome.BODY_TEXT);
            }
        }
    }

    private void drawMiniPill(GuiGraphicsExtractor g, int x, int y, int w, int h,
                              String text, boolean active, boolean hover) {
        drawMiniPill(g, x, y, w, h, text, active, hover, false);
    }

    private void drawMiniPill(GuiGraphicsExtractor g, int x, int y, int w, int h,
                              String text, boolean active, boolean hover, boolean danger) {
        int bg = active
                ? (danger ? COLOR_DISABLED_ACTIVE : COLOR_ACCENT)
                : (hover ? 0xCC4A5568 : 0xAA2D3748);
        int fg = active
                ? (danger ? 0xFFFFFFFF : 0xFF0E1713)
                : TranslucentTrayChrome.BODY_TEXT;
        g.fill(x, y, x + w, y + h, bg);
        g.centeredText(this.font, trimToWidth(text, w - 4), x + w / 2, y + (h - 8) / 2, fg);
    }

    @Override
    public boolean mouseClicked(MouseButtonEvent event, boolean doubleClick) {
        if (event.button() == InputConstants.MOUSE_BUTTON_LEFT) {
            double mx = event.x();
            double my = event.y();
            if (mx >= contentX && mx <= contentX + contentW && my >= contentY && my <= contentBottom) {
                if (handleContentClick((int) mx, (int) my)) {
                    markDirty();
                    updateMaxScroll();
                    return true;
                }
            }
        }
        return super.mouseClicked(event, doubleClick);
    }

    private boolean handleContentClick(int mx, int my) {
        int x = contentX;
        int w = contentW - 8;
        for (RowLayout row : buildVisibleRows()) {
            int y = contentY + row.y - scrollOffset;
            if (my < y || my >= y + row.height) {
                continue;
            }
            switch (row.kind) {
                case SPRINT_CARD -> {
                    SprintVariant[] variants = SprintVariant.values();
                    int bx = x + w - 216;
                    for (SprintVariant v : variants) {
                        if (isHovered(mx, my, bx, y + 8, 68, 18)) {
                            state.setSprintVariant(v);
                            return true;
                        }
                        bx += 72;
                    }
                }
                case HURT_TOGGLE_CARD -> {
                    if (isHovered(mx, my, x + w - 150, y + 8, 70, 18)) {
                        state.setHurtEnabledInNewMode(true);
                        return true;
                    }
                    if (isHovered(mx, my, x + w - 74, y + 8, 70, 18)) {
                        state.setHurtEnabledInNewMode(false);
                        return true;
                    }
                }
                case POOL_TOOLBAR -> {
                    if (isHovered(mx, my, x + w - 116, y + 2, 54, 18)) {
                        state.selectAllDeathPool(catalog.listDeathPoolCandidates());
                        return true;
                    }
                    if (isHovered(mx, my, x + w - 58, y + 2, 54, 18)) {
                        state.clearDeathPool();
                        return true;
                    }
                }
                case POOL_CHECKBOX -> {
                    state.toggleDeathPoolEntry(row.token);
                    return true;
                }
                case SLOT_CARD -> {
                    AnimationSlotSource[] sources = AnimationSlotSource.values();
                    int bx = x + w - 188;
                    for (AnimationSlotSource src : sources) {
                        int bw = src == AnimationSlotSource.CUSTOM ? 50 : 42;
                        if (src == AnimationSlotSource.NEW && !row.slot.hasBuiltinNew()) {
                            bx += bw + 4;
                            continue;
                        }
                        if (isHovered(mx, my, bx, y + 5, bw, 18)) {
                            AnimationSlotSource previousSource = state.ruleFor(row.slot.slotKey()).source();
                            state.setSlotSource(row.slot.slotKey(), src);
                            if (src == AnimationSlotSource.CUSTOM) {
                                // 从其他来源首次切到“自定义”时一定展开文件列表；已在“自定义”时再点则切换展开/收起
                                if (previousSource != AnimationSlotSource.CUSTOM
                                        && !row.slot.slotKey().equals(state.expandedSlotKey())) {
                                    state.toggleExpandedSlot(row.slot.slotKey());
                                } else if (previousSource == AnimationSlotSource.CUSTOM) {
                                    state.toggleExpandedSlot(row.slot.slotKey());
                                }
                            }
                            return true;
                        }
                        bx += bw + 4;
                    }
                    state.toggleExpandedSlot(row.slot.slotKey());
                    return true;
                }
                case FILE_OPTION -> {
                    if (mx >= x + 16) {
                        state.setSlotCustomFile(row.slotKey, row.token);
                        state.toggleExpandedSlot(row.slotKey);
                        return true;
                    }
                }
                default -> {
                    return false;
                }
            }
        }
        return false;
    }

    @Override
    public boolean mouseScrolled(double mouseX, double mouseY, double scrollX, double scrollY) {
        if (mouseX >= contentX && mouseX <= contentX + contentW && maxScroll > 0) {
            scrollOffset = Math.max(0, Math.min(maxScroll, scrollOffset - (int) (scrollY * 24)));
            return true;
        }
        return super.mouseScrolled(mouseX, mouseY, scrollX, scrollY);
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
    public void onClose() {
        Minecraft.getInstance().gui.setScreen(parentScreen);
    }

    @Override
    public boolean isPauseScreen() {
        return false;
    }

    private String trimToWidth(String text, int maxW) {
        if (this.font.width(text) <= maxW) {
            return text;
        }
        return this.font.plainSubstrByWidth(text, Math.max(0, maxW - 8)) + "..";
    }

    private static boolean isHovered(int mx, int my, int x, int y, int w, int h) {
        return mx >= x && mx < x + w && my >= y && my < y + h;
    }

    private static String formatTokenDisplay(String token) {
        if (token == null) {
            return "";
        }
        if (token.startsWith("ragdoll:")) {
            return "[Ragdoll] " + token.substring("ragdoll:".length());
        }
        if (token.startsWith("new:")) {
            return SettingsI18n.resolve("gui.mmdskin.anim_select.prefix.new", "[新] ") + token.substring("new:".length());
        }
        if (token.startsWith("old:")) {
            return SettingsI18n.resolve("gui.mmdskin.anim_select.prefix.old", "[旧] ") + token.substring("old:".length());
        }
        if (token.startsWith("custom:")) {
            return SettingsI18n.resolve("gui.mmdskin.anim_select.prefix.custom", "[自定义] ") + token.substring("custom:".length());
        }
        return token;
    }

    private enum RowKind {
        NOTICE, SPRINT_CARD, HURT_TOGGLE_CARD, POOL_TOOLBAR, POOL_CHECKBOX, SLOT_CARD, FILE_OPTION
    }

    private record RowLayout(
            RowKind kind,
            int y,
            int height,
            String textKey,
            String slotKey,
            String token,
            AnimationSelectionState.SlotDescriptor slot) {
        static RowLayout notice(int y, int h, String key) {
            return new RowLayout(RowKind.NOTICE, y, h, key, null, null, null);
        }

        static RowLayout sprintCard(int y, int h) {
            return new RowLayout(RowKind.SPRINT_CARD, y, h, null, null, null, null);
        }

        static RowLayout hurtToggleCard(int y, int h) {
            return new RowLayout(RowKind.HURT_TOGGLE_CARD, y, h, null, null, null, null);
        }

        static RowLayout poolToolbar(int y, int h) {
            return new RowLayout(RowKind.POOL_TOOLBAR, y, h, null, null, null, null);
        }

        static RowLayout poolCheckbox(int y, int h, String token) {
            return new RowLayout(RowKind.POOL_CHECKBOX, y, h, null, null, token, null);
        }

        static RowLayout slotCard(int y, int h, AnimationSelectionState.SlotDescriptor slot) {
            return new RowLayout(RowKind.SLOT_CARD, y, h, null, slot.slotKey(), null, slot);
        }

        static RowLayout fileOption(int y, int h, String slotKey, String token) {
            return new RowLayout(RowKind.FILE_OPTION, y, h, null, slotKey, token, null);
        }
    }
}
