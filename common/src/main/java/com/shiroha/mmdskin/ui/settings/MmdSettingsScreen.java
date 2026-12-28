/* 文件职责：自研纯原版 MC 设置界面（MMD GO），采用冷灰白毛玻璃视觉风格，支持普通/高级双模式、简易/严谨双文案、i18n、全局质量预设、实时搜索、侧视预览与生物替换。 */
package com.shiroha.mmdskin.ui.settings;

import com.mojang.blaze3d.platform.InputConstants;
import com.shiroha.mmdskin.asset.catalog.ModelInfo;
import com.shiroha.mmdskin.config.ConfigData;
import com.shiroha.mmdskin.config.UIConstants;
import com.shiroha.mmdskin.ui.chrome.TranslucentTrayChrome;
import com.shiroha.mmdskin.ui.selector.MobReplacementPickerScreen;
import com.shiroha.mmdskin.ui.settings.SettingsPresets.QualityPreset;
import com.shiroha.mmdskin.ui.settings.SettingsSchema.EnumOption;
import com.shiroha.mmdskin.ui.settings.SettingsSchema.ItemType;
import com.shiroha.mmdskin.ui.settings.SettingsSchema.SettingGroup;
import com.shiroha.mmdskin.ui.settings.SettingsSchema.SettingItem;
import com.shiroha.mmdskin.ui.settings.SettingsSchema.SettingTab;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.input.CharacterEvent;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.client.input.MouseButtonEvent;
import net.minecraft.network.chat.Component;
import net.minecraft.util.FormattedCharSequence;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Consumer;
import java.util.function.Supplier;

public final class MmdSettingsScreen extends Screen {
    // 冷灰白毛玻璃色板（向 TranslucentTrayChrome 靠拢；MC 26.3 必须带全 Alpha 前缀）
    private static final int COL_BACKDROP = 0x6E0A0F16;
    private static final int COL_SHELL_BG = 0xDC121821;
    private static final int COL_SHELL_INNER = 0x16DCE8F5;
    private static final int COL_SHELL_BAR = 0xCC0E131B;
    private static final int COL_TAB_BAR = 0xB8111720;
    private static final int COL_CARD_BG = 0x26FFFFFF;
    private static final int COL_LINE = 0x1EFFFFFF;
    private static final int COL_LINE_2 = 0x36DCE8F5;
    private static final int COL_RAISE = 0x28FFFFFF;
    private static final int COL_RAISE_HOVER = 0x42FFFFFF;
    private static final int COL_TEXT = TranslucentTrayChrome.TITLE_TEXT;
    private static final int COL_DIM = TranslucentTrayChrome.SUBTITLE_TEXT;
    private static final int COL_FAINT = TranslucentTrayChrome.MUTED_TEXT;
    private static final int COL_ACCENT = 0xFF7BB8E6;
    private static final int COL_ACCENT_HOVER = 0xFF96CBF2;
    private static final int COL_ACCENT_DIM = 0x2E60A0D0;
    private static final int COL_ACCENT_DIM_HOVER = 0x487BB8E6;
    private static final int COL_ACCENT_BORDER = 0x80A8D8FF;
    private static final int COL_ACCENT_INK = 0xFF0C1722;
    private static final int COL_WARN = 0xFFE8BA6A;
    private static final int COL_WARN_BG = 0x1BE8BA6A;
    private static final int COL_WARN_BG_HOT = 0x2EE8BA6A;
    private static final int COL_WARN_BORDER = 0x66E8BA6A;
    private static final int COL_DANGER = 0xFFE67373;
    private static final int COL_EXP = 0xFF9CD4F0;
    private static final int COL_EXP_BG = 0x209CD4F0;
    private static final int COL_TRACK_BG = 0x32DCE8F5;
    private static final int COL_SEG_OFF = 0x24DCE8F5;
    private static final int COL_TOP_HIGHLIGHT = 0x66A8D8FF;
    private static final int COL_PREVIEW_BG = 0xAA0C1118;
    private static final int COL_PREVIEW_BODY_FILL = 0x448ABBD9;
    private static final int COL_PREVIEW_BODY_EDGE = 0x88CBE6F7;
    private static final int COL_PREVIEW_RAY = 0x5CA8D8FF;
    private static final int COL_TOAST_BG = 0xE8161E28;
    private static final int COL_TOOLTIP_BG = 0xF2121821;

    private static final int TOP_H = 44;
    private static final int TAB_H = 26;
    private static final int BAR_H = 38;
    private static final int PREVIEW_W = 170;

    public record MobTarget(String entityTypeId, Component displayName) {
    }

    private final Screen parent;
    private final ConfigData liveData;
    private final ConfigData workingData;
    private final Consumer<ConfigData> onSave;
    private final Supplier<List<MobTarget>> mobTargetsSupplier;
    private final Supplier<List<String>> modelSelectionsSupplier;
    private final List<SettingTab> tabs;
    private final List<SettingItem> allItems;
    private final List<SettingItem> basicItems;

    private boolean advancedMode;
    private String activeTabId = "render";
    private boolean onlyModified = false;
    private boolean resetArmed = false;
    private double scrollY = 0.0;
    private double maxScrollY = 0.0;
    private double tabScrollX = 0.0;
    private double maxTabScrollX = 0.0;

    private String toastText = null;
    private long toastUntilMs = 0L;
    private String hoverTooltip = null;
    private SettingItem editingItem = null;
    private String editingBuffer = "";
    private boolean keepEditAfterClick = false;
    private boolean ignoreNextSlashChar = false;

    private EditBox searchBox;
    private String lastQuery = "";
    private Boolean lastSimpleHintMode = null;

    private int shellX, shellY, shellW, shellH;
    private int contentX, contentY, contentW, contentH;
    private int tabBarY;
    private int barY;

    private final List<ClickZone> clickZones = new ArrayList<>();
    private final List<SliderZone> sliderZones = new ArrayList<>();
    private SliderZone activeSlider = null;

    private record ClickZone(int x, int y, int w, int h, Runnable action) {
        boolean contains(double mx, double my) {
            return mx >= x && mx < x + w && my >= y && my < y + h;
        }
    }

    /** 命中判定严格受裁剪后的可视矩形限制；比例计算使用原始滑块轨道坐标。 */
    private record SliderZone(
            int hitX, int hitY, int hitW, int hitH,
            int trackX, int trackW,
            SettingItem item) {
        boolean contains(double mx, double my) {
            return mx >= hitX && mx < hitX + hitW && my >= hitY && my < hitY + hitH;
        }

        void apply(double mx, ConfigData data) {
            item.set(data, computeSliderValue(mx, trackX, trackW, item.min, item.max, item.step));
        }
    }

    static double computeSliderValue(double mx, int trackX, int trackW, double min, double max, double step) {
        double ratio = Math.clamp((mx - trackX) / Math.max(1.0, trackW), 0.0, 1.0);
        double raw = min + ratio * (max - min);
        double snapped = step > 0 ? Math.round(raw / step) * step : raw;
        return Math.clamp(snapped, min, max);
    }

    enum NumberParseStatus {
        OK,
        IGNORED,
        INVALID_NUMBER,
        INVALID_FORMAT
    }

    record NumberParseResult(NumberParseStatus status, double value, boolean clamped) {
    }

    static NumberParseResult parseNumberInput(String raw, double min, double max) {
        String trimmed = raw == null ? "" : raw.trim();
        if (trimmed.isEmpty() || "-".equals(trimmed) || ".".equals(trimmed) || "-.".equals(trimmed)) {
            return new NumberParseResult(NumberParseStatus.IGNORED, 0.0, false);
        }
        try {
            double parsed = Double.parseDouble(trimmed);
            if (!Double.isFinite(parsed)) {
                return new NumberParseResult(NumberParseStatus.INVALID_NUMBER, 0.0, false);
            }
            double clamped = Math.clamp(parsed, min, max);
            return new NumberParseResult(NumberParseStatus.OK, clamped, Math.abs(clamped - parsed) > 1e-6);
        } catch (NumberFormatException ignored) {
            return new NumberParseResult(NumberParseStatus.INVALID_FORMAT, 0.0, false);
        }
    }

    static int[] clipRect(int x, int y, int w, int h, int clipX, int clipY, int clipW, int clipH) {
        int ix0 = Math.max(x, clipX);
        int iy0 = Math.max(y, clipY);
        int ix1 = Math.min(x + w, clipX + clipW);
        int iy1 = Math.min(y + h, clipY + clipH);
        if (ix1 <= ix0 || iy1 <= iy0) {
            return null;
        }
        return new int[]{ix0, iy0, ix1 - ix0, iy1 - iy0};
    }

    public MmdSettingsScreen(
            Screen parent,
            ConfigData liveData,
            Consumer<ConfigData> onSave,
            Supplier<List<MobTarget>> mobTargetsSupplier,
            Supplier<List<String>> modelSelectionsSupplier) {
        super(Component.literal(SettingsI18n.resolve("mmdskin.settings.ui.screen_title", "MMD GO · 设置")));
        this.parent = parent;
        this.liveData = liveData;
        this.workingData = new ConfigData();
        if (liveData != null) {
            liveData.copyTo(this.workingData);
        }
        this.onSave = onSave;
        this.mobTargetsSupplier = mobTargetsSupplier != null ? mobTargetsSupplier : List::of;
        this.modelSelectionsSupplier = modelSelectionsSupplier != null ? modelSelectionsSupplier : List::of;
        this.tabs = SettingsSchema.buildTabs();
        this.allItems = SettingsSchema.allItems(this.tabs);
        this.basicItems = SettingsSchema.basicItems(this.tabs);
        this.advancedMode = this.workingData.settingsAdvancedMode;
    }

    private boolean isSimpleMode() {
        return workingData.simpleTextMode;
    }

    private String ui(String key, String fallback) {
        return SettingsI18n.resolve("mmdskin.settings.ui." + key, fallback);
    }

    private String uiMode(String key, String simpleFallback, String rigorousFallback) {
        return SettingsI18n.resolveMode("mmdskin.settings.ui." + key, isSimpleMode(), simpleFallback, rigorousFallback);
    }

    private String presetLabel(QualityPreset preset) {
        return SettingsI18n.resolveMode(
                "mmdskin.settings.preset.quality." + preset.id(),
                isSimpleMode(),
                preset.label(),
                preset.label());
    }

    @Override
    protected void init() {
        super.init();
        computeLayout();
        int searchW = Math.min(168, Math.max(92, shellW / 4));
        int searchX = shellX + shellW - 14 - searchW;
        int searchY = shellY + 12;
        this.searchBox = new EditBox(this.font, searchX, searchY, searchW, 20,
                Component.literal(ui("search_title", "搜索设置")));
        this.lastSimpleHintMode = null;
        refreshSearchBoxHint();
        this.searchBox.setMaxLength(64);
        this.searchBox.setValue(lastQuery);
        this.searchBox.setResponder(q -> {
            if (!q.equals(lastQuery)) {
                lastQuery = q;
                scrollY = 0.0;
            }
        });
        this.addRenderableWidget(this.searchBox);
        updateSearchBoxVisibility();
    }

    private void refreshSearchBoxHint() {
        if (searchBox == null) {
            return;
        }
        boolean simple = isSimpleMode();
        if (lastSimpleHintMode == null || lastSimpleHintMode != simple) {
            lastSimpleHintMode = simple;
            String hintText = uiMode("search_hint", "搜设置 (/)", "搜索全部设置 (/)");
            searchBox.setHint(Component.literal(hintText).withColor(COL_FAINT));
        }
    }

    private void updateSearchBoxVisibility() {
        if (searchBox != null) {
            boolean show = advancedMode;
            searchBox.visible = show;
            searchBox.active = show;
        }
    }

    private void computeLayout() {
        int margin = Math.max(8, Math.min(16, width / 50));
        shellW = Math.min(690, Math.max(320, width - margin * 2));
        shellH = Math.min(468, Math.max(220, height - margin * 2));
        shellX = (width - shellW) / 2;
        shellY = (height - shellH) / 2;

        tabBarY = shellY + TOP_H;
        barY = shellY + shellH - BAR_H;
        contentX = shellX + 12;
        contentW = shellW - 24;
        contentY = advancedMode ? (tabBarY + TAB_H + 4) : (shellY + TOP_H + 6);
        contentH = Math.max(60, barY - contentY - 6);

        if (searchBox != null) {
            int searchW = Math.min(168, Math.max(92, shellW / 4));
            searchBox.setX(shellX + shellW - 14 - searchW);
            searchBox.setY(shellY + 12);
            searchBox.setWidth(searchW);
        }
    }

    @Override
    public void extractRenderState(GuiGraphicsExtractor g, int mouseX, int mouseY, float partialTick) {
        computeLayout();
        updateSearchBoxVisibility();
        refreshSearchBoxHint();
        clickZones.clear();
        sliderZones.clear();
        hoverTooltip = null;

        // 柔和冷灰毛玻璃主面板（取消酸橙绿赛博角标）
        g.fill(0, 0, width, height, COL_BACKDROP);
        g.fill(shellX, shellY, shellX + shellW, shellY + shellH, COL_SHELL_BG);
        if (shellW > 2 && shellH > 2) {
            g.fill(shellX + 1, shellY + 1, shellX + shellW - 1, shellY + 2, COL_SHELL_INNER);
        }
        drawOutline(g, shellX, shellY, shellW, shellH, COL_LINE_2);
        g.fill(shellX + 1, shellY, shellX + shellW - 1, shellY + 1, COL_TOP_HIGHLIGHT);

        drawTopBar(g, mouseX, mouseY);
        if (advancedMode) {
            drawTabBar(g, mouseX, mouseY);
        }
        drawContent(g, mouseX, mouseY);
        drawBottomBar(g, mouseX, mouseY);

        super.extractRenderState(g, mouseX, mouseY, partialTick);

        if (toastText != null && System.currentTimeMillis() < toastUntilMs) {
            drawToast(g, toastText);
        }
        if (hoverTooltip != null && !hoverTooltip.isEmpty()) {
            drawHoverTooltip(g, hoverTooltip, mouseX, mouseY);
        }
    }

    private void drawTopBar(GuiGraphicsExtractor g, int mouseX, int mouseY) {
        // 品牌标志（冷天蓝 / 柔白 / 冷灰 三段）
        int mx = shellX + 14;
        int my = shellY + 12;
        g.fill(mx, my, mx + 20, my + 7, COL_ACCENT);
        g.fill(mx, my + 7, mx + 20, my + 13, COL_TEXT);
        g.fill(mx, my + 13, mx + 20, my + 20, 0xFF5A6B7D);

        String brand = ui("brand", "MMD GO");
        g.text(font, brand, mx + 27, shellY + 12, COL_TEXT, false);
        String subtitle = advancedMode
                ? uiMode("subtitle_adv", "设置 · 高级", "SETTINGS · 高级")
                : uiMode("subtitle_basic", "设置 · 常用", "SETTINGS · 普通");
        g.text(font, subtitle, mx + 27, shellY + 23, COL_FAINT, false);

        // 右侧按钮组：[文案: 简易/严谨] [高级选项/返回常用] [搜索框(仅高级)]
        String modeLabel = advancedMode
                ? uiMode("mode_to_basic", "返回常用", "返回普通界面")
                : uiMode("mode_to_adv", "高级选项", "高级选项");
        int modeW = font.width(modeLabel) + 16;
        int modeX = advancedMode && searchBox != null
                ? (searchBox.getX() - modeW - 6)
                : (shellX + shellW - 14 - modeW);
        int modeY = shellY + 12;
        boolean modeHover = inRect(mouseX, mouseY, modeX, modeY, modeW, 20);
        int modeBg = advancedMode
                ? (modeHover ? COL_RAISE_HOVER : COL_RAISE)
                : (modeHover ? COL_ACCENT_HOVER : COL_ACCENT);
        int modeInk = advancedMode ? COL_TEXT : COL_ACCENT_INK;
        g.fill(modeX, modeY, modeX + modeW, modeY + 20, modeBg);
        drawOutline(g, modeX, modeY, modeW, 20, advancedMode ? COL_LINE_2 : COL_ACCENT_BORDER);
        g.text(font, modeLabel, modeX + 8, modeY + 6, modeInk, false);
        addClick(modeX, modeY, modeW, 20, () -> {
            advancedMode = !advancedMode;
            workingData.settingsAdvancedMode = advancedMode;
            scrollY = 0.0;
            if (!advancedMode && searchBox != null) {
                searchBox.setValue("");
                lastQuery = "";
                onlyModified = false;
            }
            updateSearchBoxVisibility();
            showToast(advancedMode
                    ? uiMode("toast_adv", "已进入高级设置", "已切换到高级选项（全部 9 个页签）")
                    : uiMode("toast_basic", "已回到常用设置", "已返回普通界面"));
        });

        // 简易 / 严谨 文案风格切换按钮
        boolean simple = isSimpleMode();
        String simpleOpt = ui("text_simple", "简易");
        String rigorousOpt = ui("text_rigorous", "严谨");
        int sw1 = font.width(simpleOpt) + 10;
        int sw2 = font.width(rigorousOpt) + 10;
        int pillW = sw1 + sw2;
        int pillX = modeX - pillW - 6;
        if (pillX > mx + 115) {
            boolean hover1 = inRect(mouseX, mouseY, pillX, modeY, sw1, 20);
            boolean hover2 = inRect(mouseX, mouseY, pillX + sw1, modeY, sw2, 20);
            g.fill(pillX, modeY, pillX + sw1, modeY + 20, simple ? COL_ACCENT_DIM_HOVER : (hover1 ? COL_RAISE_HOVER : COL_RAISE));
            g.fill(pillX + sw1, modeY, pillX + pillW, modeY + 20, !simple ? COL_ACCENT_DIM_HOVER : (hover2 ? COL_RAISE_HOVER : COL_RAISE));
            drawOutline(g, pillX, modeY, pillW, 20, COL_LINE_2);
            g.text(font, simpleOpt, pillX + 5, modeY + 6, simple ? COL_TEXT : COL_FAINT, false);
            g.text(font, rigorousOpt, pillX + sw1 + 5, modeY + 6, !simple ? COL_TEXT : COL_FAINT, false);
            addClick(pillX, modeY, sw1, 20, () -> setSimpleTextMode(true));
            addClick(pillX + sw1, modeY, sw2, 20, () -> setSimpleTextMode(false));
        }

        g.fill(shellX, shellY + TOP_H - 1, shellX + shellW, shellY + TOP_H, COL_LINE);
    }

    private void setSimpleTextMode(boolean simple) {
        if (workingData.simpleTextMode == simple) {
            return;
        }
        workingData.simpleTextMode = simple;
        refreshSearchBoxHint();
        showToast(simple
                ? ui("toast_text_simple", "已切换到简易文案")
                : ui("toast_text_rigorous", "已切换到严谨文案"));
    }

    private void drawTabBar(GuiGraphicsExtractor g, int mouseX, int mouseY) {
        boolean simple = isSimpleMode();
        g.fill(shellX, tabBarY, shellX + shellW, tabBarY + TAB_H, COL_TAB_BAR);
        g.fill(shellX, tabBarY + TAB_H - 1, shellX + shellW, tabBarY + TAB_H, COL_LINE);

        int totalW = 0;
        for (SettingTab tab : tabs) {
            totalW += font.width(tab.displayName(simple)) + 22;
        }
        maxTabScrollX = Math.max(0.0, totalW - (shellW - 20));
        tabScrollX = Math.clamp(tabScrollX, 0.0, maxTabScrollX);

        g.enableScissor(shellX + 1, tabBarY, shellX + shellW - 1, tabBarY + TAB_H);
        int x = shellX + 10 - (int) tabScrollX;
        for (SettingTab tab : tabs) {
            String tabName = tab.displayName(simple);
            boolean isOn = tab.id().equals(activeTabId) && lastQuery.isBlank() && !onlyModified;
            boolean hasMod = tabHasModified(tab);
            int tw = font.width(tabName) + 22;
            boolean hover = inRect(mouseX, mouseY, x, tabBarY, tw, TAB_H)
                    && mouseX >= shellX + 1 && mouseX < shellX + shellW - 1;
            if (isOn) {
                g.fill(x, tabBarY, x + tw, tabBarY + TAB_H - 1, COL_ACCENT_DIM);
                g.fill(x, tabBarY + TAB_H - 2, x + tw, tabBarY + TAB_H, COL_ACCENT);
            } else if (hover) {
                g.fill(x, tabBarY, x + tw, tabBarY + TAB_H - 1, 0x16FFFFFF);
            }
            if (hasMod) {
                g.fill(x + 6, tabBarY + TAB_H / 2 - 2, x + 10, tabBarY + TAB_H / 2 + 2, COL_ACCENT);
            }
            g.text(font, tabName, x + (hasMod ? 13 : 9), tabBarY + 9, isOn ? COL_TEXT : (hover ? COL_TEXT : COL_DIM), false);
            String tid = tab.id();
            addClippedClick(x, tabBarY, tw, TAB_H, shellX + 1, tabBarY, shellW - 2, TAB_H, () -> {
                activeTabId = tid;
                lastQuery = "";
                if (searchBox != null) {
                    searchBox.setValue("");
                }
                onlyModified = false;
                scrollY = 0.0;
            });
            x += tw;
        }
        g.disableScissor();
    }

    private void drawContent(GuiGraphicsExtractor g, int mouseX, int mouseY) {
        boolean simple = isSimpleMode();
        boolean showPreview = advancedMode
                && lastQuery.isBlank()
                && !onlyModified
                && "render".equals(activeTabId)
                && contentW >= 430;
        int listW = showPreview ? (contentW - PREVIEW_W - 12) : contentW;

        g.enableScissor(contentX, contentY, contentX + contentW, contentY + contentH);
        int curY = contentY - (int) scrollY;

        if (!advancedMode) {
            curY = drawBasicView(g, contentX, curY, listW, mouseX, mouseY);
        } else if (!lastQuery.isBlank() || onlyModified) {
            curY = drawFilteredView(g, contentX, curY, listW, mouseX, mouseY);
        } else {
            SettingTab tab = findTab(activeTabId);
            String note = tab.specialMobList()
                    ? uiMode("mob_note", "给原版生物换成 MMD 模型（点「选择」挑选）。", "配置生物模型替换映射（点击选择打开选择器）。")
                    : uiMode("tab_note", "改过的选项左侧会有蓝色标记。", "未改动的项保持灰显，改动后左侧出现高亮标记。");
            curY = drawToolbar(g, contentX, curY, listW, mouseX, mouseY, note);
            if (tab.specialMobList()) {
                curY = drawMobReplacementList(g, contentX, curY, listW, mouseX, mouseY);
            } else {
                int idx = 1;
                for (SettingGroup group : tab.groups()) {
                    String countText = SettingsI18n.format("mmdskin.settings.ui.item_count", "%d 项", group.items().size());
                    curY = drawSectionHeader(g, contentX, curY, listW, idx++, group.displayName(simple), countText, null);
                    for (SettingItem item : group.items()) {
                        curY = drawSettingRow(g, contentX, curY, listW, item, mouseX, mouseY);
                    }
                }
            }
        }

        int totalContentH = (curY + (int) scrollY) - contentY + 12;
        maxScrollY = Math.max(0.0, totalContentH - contentH);
        scrollY = Math.clamp(scrollY, 0.0, maxScrollY);
        g.disableScissor();

        if (maxScrollY > 1.0) {
            int trackX = contentX + listW + (showPreview ? 2 : 0) - 3;
            int barH = Math.max(20, (int) (contentH * (contentH / (double) Math.max(1, totalContentH))));
            int barPos = contentY + (int) ((scrollY / maxScrollY) * (contentH - barH));
            g.fill(trackX, contentY, trackX + 2, contentY + contentH, TranslucentTrayChrome.SCROLL_TRACK);
            g.fill(trackX, barPos, trackX + 2, barPos + barH, TranslucentTrayChrome.SCROLL_THUMB);
        }

        if (showPreview) {
            drawPreviewPanel(g, contentX + listW + 12, contentY + 4, PREVIEW_W, Math.min(contentH - 8, 252));
        }
    }

    private int drawBasicView(GuiGraphicsExtractor g, int x, int y, int w, int mouseX, int mouseY) {
        y = drawSectionHeader(g, x, y + 2, w, 1,
                uiMode("basic_quality_section", "一键画质档位", "全局质量（性能权衡）"),
                ui("preset_badge", "一键预设"), null);

        QualityPreset detected = SettingsPresets.detectQualityPreset(workingData);
        QualityPreset[] presets = QualityPreset.selectable();
        boolean stackPresets = w < 440;
        int cardH;
        int btnW;
        int segW;
        int sx;
        int sy;
        int maxTextW;
        if (stackPresets) {
            cardH = 62;
            btnW = Math.max(28, (w - 20) / presets.length);
            segW = btnW * presets.length;
            sx = x + 10;
            sy = y + 36;
            maxTextW = Math.max(40, w - 20);
        } else {
            cardH = 44;
            btnW = w >= 520 ? 42 : 36;
            segW = btnW * presets.length;
            sx = x + w - 10 - segW;
            sy = y + 12;
            maxTextW = Math.max(40, sx - x - 18);
        }
        g.fill(x, y, x + w, y + cardH, COL_CARD_BG);
        drawOutline(g, x, y, w, cardH, COL_LINE_2);
        g.fill(x, y, x + 2, y + cardH, COL_ACCENT);
        g.text(font, trimToWidth(uiMode("quality_card_title", "流畅与画质平衡", "画质与性能档位"), maxTextW), x + 10, y + 9, COL_TEXT, false);
        String hint = detected == QualityPreset.CUSTOM
                ? uiMode("quality_card_custom", "已手动微调部分选项", "当前为自定义（已在高级选项微调）")
                : uiMode("quality_card_hint", "一键自动调整人数上限、省电距离与光影细节", "联动调整可见上限、LOD、物理距离与采样档位");
        g.text(font, trimToWidth(hint, maxTextW), x + 10, y + 23, detected == QualityPreset.CUSTOM ? COL_WARN : COL_FAINT, false);

        g.fill(sx, sy, sx + segW, sy + 20, 0x16FFFFFF);
        drawOutline(g, sx, sy, segW, 20, COL_LINE_2);
        for (int i = 0; i < presets.length; i++) {
            QualityPreset p = presets[i];
            String pLabel = presetLabel(p);
            String shownLabel = trimToWidth(pLabel, Math.max(16, btnW - 4));
            boolean on = p == detected;
            int bx = sx + i * btnW;
            boolean hover = inRect(mouseX, mouseY, bx, sy, btnW, 20) && inRect(mouseX, mouseY, contentX, contentY, contentW, contentH);
            if (on) {
                g.fill(bx, sy, bx + btnW, sy + 20, COL_ACCENT);
            } else if (hover) {
                g.fill(bx, sy, bx + btnW, sy + 20, 0x24FFFFFF);
            }
            int tw = font.width(shownLabel);
            g.text(font, shownLabel, bx + (btnW - tw) / 2, sy + 6, on ? COL_ACCENT_INK : COL_DIM, false);
            addContentClick(bx, sy, btnW, 20, () -> {
                cancelNumberEdit();
                SettingsPresets.applyQualityPreset(workingData, p);
                showToast(SettingsI18n.format("mmdskin.settings.ui.toast_quality", "已切换画质档位为「%s」", pLabel));
            });
        }
        y += cardH + 10;

        String countText = SettingsI18n.format("mmdskin.settings.ui.item_count", "%d 项", basicItems.size());
        y = drawSectionHeader(g, x, y, w, 2,
                uiMode("basic_common_section", "常用设置", "常用直白设置"),
                countText, null);
        for (SettingItem item : basicItems) {
            y = drawSettingRow(g, x, y, w, item, mouseX, mouseY);
        }
        y += 8;
        g.text(font, uiMode("basic_footer_hint",
                        "想微调物理参数、性能上限、生物换皮或光影联动？点击右上角「高级选项」。",
                        "需要调整滑块、物理细节、生物替换或实验功能？请点击右上角「高级选项」。"),
                x + 6, y, COL_FAINT, false);
        return y + 18;
    }

    private int drawFilteredView(GuiGraphicsExtractor g, int x, int y, int w, int mouseX, int mouseY) {
        boolean simple = isSimpleMode();
        String qLower = lastQuery.trim().toLowerCase(Locale.ROOT);
        Map<String, List<SettingItem>> grouped = new LinkedHashMap<>();
        int count = 0;
        for (SettingItem item : allItems) {
            if (!qLower.isEmpty() && !item.matchesSearch(qLower, simple)) {
                continue;
            }
            if (onlyModified && !item.isModified(workingData)) {
                continue;
            }
            grouped.computeIfAbsent(item.tab.id(), k -> new ArrayList<>()).add(item);
            count++;
        }
        String note = qLower.isEmpty()
                ? SettingsI18n.format("mmdskin.settings.ui.filter_modified_count", "共 %d 项已修改 · 跨全部页签", count)
                : SettingsI18n.format("mmdskin.settings.ui.filter_search_count", "“%s” 匹配 %d 项", lastQuery.trim(), count);
        y = drawToolbar(g, x, y, w, mouseX, mouseY, note);
        if (count == 0) {
            String emptyTitle = ui("filter_empty_title", "没有匹配的设置项");
            String emptyHint = ui("filter_empty_hint", "换个关键词，或取消「仅看已修改」。");
            g.text(font, emptyTitle, x + w / 2 - font.width(emptyTitle) / 2, y + 36, COL_DIM, false);
            g.text(font, emptyHint, x + w / 2 - font.width(emptyHint) / 2, y + 52, COL_FAINT, false);
            return y + 80;
        }
        int idx = 1;
        for (Map.Entry<String, List<SettingItem>> entry : grouped.entrySet()) {
            SettingTab tab = findTab(entry.getKey());
            String tid = tab.id();
            y = drawSectionHeader(g, x, y, w, idx++, tab.displayName(simple), ui("go_to_tab", "前往该页签 →"), () -> {
                activeTabId = tid;
                lastQuery = "";
                if (searchBox != null) {
                    searchBox.setValue("");
                }
                onlyModified = false;
                scrollY = 0.0;
            });
            for (SettingItem item : entry.getValue()) {
                y = drawSettingRow(g, x, y, w, item, mouseX, mouseY);
            }
        }
        return y;
    }

    private int drawToolbar(GuiGraphicsExtractor g, int x, int y, int w, int mouseX, int mouseY, String note) {
        String chipLabel = ui("only_modified", "仅看已修改");
        int chipW = font.width(chipLabel) + 14;
        int cy = y + 4;
        boolean hover = inRect(mouseX, mouseY, x, cy, chipW, 18) && mouseY >= contentY && mouseY < contentY + contentH;
        g.fill(x, cy, x + chipW, cy + 18, onlyModified ? COL_ACCENT : (hover ? 0x28FFFFFF : 0x12FFFFFF));
        drawOutline(g, x, cy, chipW, 18, onlyModified ? COL_ACCENT_BORDER : COL_LINE_2);
        g.text(font, chipLabel, x + 7, cy + 5, onlyModified ? COL_ACCENT_INK : COL_DIM, false);
        addContentClick(x, cy, chipW, 18, () -> {
            onlyModified = !onlyModified;
            scrollY = 0.0;
        });
        g.text(font, trimToWidth(note, w - chipW - 14), x + chipW + 10, cy + 5, COL_FAINT, false);
        return cy + 24;
    }

    private int drawSectionHeader(GuiGraphicsExtractor g, int x, int y, int w, int number,
                                  String title, String rightText, Runnable rightAction) {
        int hy = y + 6;
        String no = String.format(Locale.ROOT, "%02d", number);
        g.text(font, no, x, hy, COL_ACCENT, false);
        int tx = x + font.width(no) + 8;
        g.text(font, title, tx, hy, COL_DIM, false);
        int rx = x + w;
        if (rightText != null && !rightText.isEmpty()) {
            int rw = font.width(rightText);
            rx = x + w - rw;
            g.text(font, rightText, rx, hy, rightAction != null ? COL_ACCENT : COL_FAINT, false);
            if (rightAction != null) {
                addContentClick(rx - 2, hy - 2, rw + 4, 14, rightAction);
            }
            rx -= 8;
        }
        int lineStart = tx + font.width(title) + 8;
        if (rx > lineStart + 6) {
            g.fill(lineStart, hy + 4, rx, hy + 5, COL_LINE_2);
        }
        return hy + 16;
    }

    private int drawSettingRow(GuiGraphicsExtractor g, int x, int y, int w, SettingItem item, int mouseX, int mouseY) {
        boolean simple = isSimpleMode();
        String itemLabel = item.displayLabel(simple);
        String itemHint = item.displayHint(simple);
        String itemWarn = item.displayWarning(simple);
        String itemDepends = item.displayDependsHint(simple);

        boolean mod = item.isModified(workingData);
        boolean active = item.isActive(workingData);
        boolean hasHint = itemHint != null && !itemHint.isEmpty();
        boolean hasWarn = itemWarn != null && !itemWarn.isEmpty();
        int rowH = 30 + (hasHint ? 11 : 0) + (hasWarn ? 22 : 0);

        boolean visible = y + rowH >= contentY && y < contentY + contentH;
        if (!visible) {
            return y + rowH;
        }

        boolean hover = inRect(mouseX, mouseY, x, y, w, rowH) && mouseY >= contentY && mouseY < contentY + contentH;
        if (hover) {
            g.fill(x, y, x + w, y + rowH, 0x10FFFFFF);
        }
        if (mod) {
            g.fill(x, y + 4, x + 2, y + rowH - 4, COL_ACCENT);
        }
        g.fill(x, y + rowH - 1, x + w, y + rowH, COL_LINE);

        int lx = x + 9;
        int ly = y + 7;
        int labelCol = active ? COL_TEXT : COL_FAINT;
        g.text(font, itemLabel, lx, ly, labelCol, false);
        int bx = lx + font.width(itemLabel) + 6;
        if (item.experimental) {
            String tag = ui("badge_experimental", "实验");
            int tw = font.width(tag) + 6;
            g.fill(bx, ly - 1, bx + tw, ly + 9, COL_EXP_BG);
            g.text(font, tag, bx + 3, ly, COL_EXP, false);
            bx += tw + 4;
        }
        String defBadge = SettingsI18n.format("mmdskin.settings.ui.default_prefix", "默认 %s", item.formatValue(item.defaultValue, simple));
        if (bx + font.width(defBadge) + 8 < x + w - 190) {
            g.text(font, defBadge, bx, ly, mod ? COL_ACCENT : COL_FAINT, false);
            bx += font.width(defBadge) + 6;
        }
        if (!active && itemDepends != null && !itemDepends.isEmpty() && bx + 32 < x + w - 180) {
            g.text(font, "[" + itemDepends + "]", bx, ly, COL_FAINT, false);
        }

        int curTextY = ly + 11;
        if (hasHint) {
            int hintMaxW = Math.max(80, w - 210);
            g.text(font, trimToWidth(itemHint, hintMaxW), lx, curTextY, COL_FAINT, false);
            maybeRecordTooltip(itemHint, hintMaxW, lx, curTextY, 10, mouseX, mouseY, true);
            curTextY += 11;
        }
        if (hasWarn) {
            boolean hot = item.type == ItemType.BOOL && Boolean.TRUE.equals(item.get(workingData));
            int ww = Math.max(120, w - 190);
            String warnText = SettingsI18n.format("mmdskin.settings.ui.warn_prefix", "注意: %s", itemWarn);
            g.fill(lx, curTextY, lx + ww, curTextY + 18, hot ? COL_WARN_BG_HOT : COL_WARN_BG);
            drawOutline(g, lx, curTextY, ww, 18, hot ? COL_WARN : COL_WARN_BORDER);
            g.text(font, trimToWidth(warnText, ww - 10), lx + 5, curTextY + 5, hot ? COL_WARN : 0xFFD8C49E, false);
            maybeRecordTooltip(warnText, ww - 10, lx, curTextY, 18, mouseX, mouseY, true);
        }

        // 右侧控件区
        String resetLabel = ui("reset", "重置");
        int resetW = Math.max(34, font.width(resetLabel) + 12);
        int rx = x + w - 4 - resetW;
        int cy = y + 6;
        boolean resetHover = mod && inRect(mouseX, mouseY, rx, cy, resetW, 18) && mouseY >= contentY && mouseY < contentY + contentH;
        g.fill(rx, cy, rx + resetW, cy + 18, mod ? (resetHover ? COL_ACCENT_DIM_HOVER : COL_ACCENT_DIM) : 0x0CFFFFFF);
        drawOutline(g, rx, cy, resetW, 18, mod ? COL_ACCENT_BORDER : COL_LINE);
        g.text(font, resetLabel, rx + (resetW - font.width(resetLabel)) / 2, cy + 5, mod ? COL_ACCENT : COL_FAINT, false);
        if (mod) {
            addContentClick(rx, cy, resetW, 18, () -> {
                cancelNumberEdit();
                item.set(workingData, item.defaultValue);
                showToast(SettingsI18n.format("mmdskin.settings.ui.toast_item_reset", "「%s」已恢复默认值", itemLabel));
            });
        }

        int ctlRight = rx - 8;
        if (item.type == ItemType.BOOL) {
            boolean val = Boolean.TRUE.equals(item.get(workingData));
            String yesLabel = ui("yes", "是");
            String noLabel = ui("no", "否");
            int bw = Math.max(30, Math.max(font.width(yesLabel), font.width(noLabel)) + 12);
            int sx = ctlRight - bw * 2;
            drawOutline(g, sx, cy, bw * 2, 18, active ? COL_LINE_2 : COL_LINE);
            g.fill(sx, cy, sx + bw, cy + 18, val ? (active ? COL_ACCENT : COL_ACCENT_DIM) : 0x0CFFFFFF);
            g.fill(sx + bw, cy, sx + bw * 2, cy + 18, !val ? (active ? COL_SEG_OFF : 0x16FFFFFF) : 0x0CFFFFFF);
            g.text(font, yesLabel, sx + (bw - font.width(yesLabel)) / 2, cy + 5,
                    val ? (active ? COL_ACCENT_INK : COL_FAINT) : (active ? COL_DIM : COL_FAINT), false);
            g.text(font, noLabel, sx + bw + (bw - font.width(noLabel)) / 2, cy + 5,
                    !val ? (active ? COL_TEXT : COL_FAINT) : (active ? COL_DIM : COL_FAINT), false);
            if (active) {
                addContentClick(sx, cy, bw, 18, () -> item.set(workingData, Boolean.TRUE));
                addContentClick(sx + bw, cy, bw, 18, () -> item.set(workingData, Boolean.FALSE));
            }
        } else if (item.type == ItemType.ENUM) {
            List<EnumOption> opts = item.options;
            String cur = String.valueOf(item.get(workingData));
            boolean matchedAny = false;
            int totalSeg = 0;
            int[] widths = new int[opts.size()];
            String[] labels = new String[opts.size()];
            for (int i = 0; i < opts.size(); i++) {
                EnumOption opt = opts.get(i);
                if (opt.value().equals(cur)) {
                    matchedAny = true;
                }
                labels[i] = opt.displayLabel(item.key, simple);
                widths[i] = Math.max(28, font.width(labels[i]) + 10);
                totalSeg += widths[i];
            }
            int sx = ctlRight - totalSeg;
            drawOutline(g, sx, cy, totalSeg, 18, active ? COL_LINE_2 : COL_LINE);
            int ox = sx;
            for (int i = 0; i < opts.size(); i++) {
                EnumOption opt = opts.get(i);
                boolean on = opt.value().equals(cur);
                g.fill(ox, cy, ox + widths[i], cy + 18, on ? (active ? COL_ACCENT : COL_ACCENT_DIM) : 0x0CFFFFFF);
                g.text(font, labels[i], ox + (widths[i] - font.width(labels[i])) / 2, cy + 5,
                        on ? (active ? COL_ACCENT_INK : COL_FAINT) : (active ? COL_DIM : COL_FAINT), false);
                if (active) {
                    String nextVal = opt.value();
                    addContentClick(ox, cy, widths[i], 18, () -> {
                        if ("lodPreset".equals(item.key)) {
                            cancelNumberEdit();
                        }
                        item.set(workingData, nextVal);
                        if ("simpleTextMode".equals(item.key)) {
                            refreshSearchBoxHint();
                            showToast(workingData.simpleTextMode
                                    ? ui("toast_text_simple", "已切换到简易文案")
                                    : ui("toast_text_rigorous", "已切换到严谨文案"));
                        }
                    });
                }
                ox += widths[i];
            }
            if (!matchedAny) {
                String badge = ui("badge_custom", "自定义");
                int btw = font.width(badge) + 8;
                int btx = sx - btw - 6;
                if (btx > bx + 4) {
                    g.fill(btx, cy + 2, btx + btw, cy + 16, COL_WARN_BG_HOT);
                    drawOutline(g, btx, cy + 2, btw, 14, COL_WARN_BORDER);
                    g.text(font, badge, btx + 4, cy + 5, COL_WARN, false);
                }
            }
        } else {
            double val = ((Number) item.get(workingData)).doubleValue();
            boolean editing = (editingItem == item);
            String valStr = editing
                    ? (editingBuffer + (((System.currentTimeMillis() / 450L) % 2L == 0L) ? "|" : ""))
                    : item.formatNumberInput(val);
            int valW = Math.max(editing ? 42 : 36, font.width(valStr) + 8);
            int stepBtnW = 14;
            int fieldW = stepBtnW * 2 + valW;
            int fx = ctlRight - fieldW;
            g.fill(fx, cy, fx + fieldW, cy + 18, editing ? COL_ACCENT_DIM : 0x10FFFFFF);
            drawOutline(g, fx, cy, fieldW, 18, editing ? COL_ACCENT_BORDER : (active ? COL_LINE_2 : COL_LINE));
            g.text(font, "-", fx + 4, cy + 5, active ? COL_DIM : COL_FAINT, false);
            g.text(font, valStr, fx + stepBtnW + (valW - font.width(valStr)) / 2, cy + 5,
                    editing ? COL_ACCENT : (active ? COL_TEXT : COL_FAINT), false);
            g.text(font, "+", fx + stepBtnW + valW + 4, cy + 5, active ? COL_DIM : COL_FAINT, false);
            if (active) {
                addContentClick(fx, cy, stepBtnW, 18, () -> {
                    commitNumberEdit(false);
                    nudgeNumber(item, -1);
                });
                addContentClick(fx + stepBtnW, cy, valW, 18, () -> {
                    keepEditAfterClick = true;
                    if (editingItem != item) {
                        commitNumberEdit(false);
                        editingItem = item;
                        editingBuffer = item.formatNumberInput(val);
                    }
                });
                addContentClick(fx + stepBtnW + valW, cy, stepBtnW, 18, () -> {
                    commitNumberEdit(false);
                    nudgeNumber(item, 1);
                });
            }
            int trackW = 86;
            int tx = fx - 8 - trackW;
            if (tx > lx + 90) {
                double ratio = Math.clamp((val - item.min) / Math.max(1e-6, item.max - item.min), 0.0, 1.0);
                int fillW = (int) Math.round(trackW * ratio);
                g.fill(tx, cy + 8, tx + trackW, cy + 10, COL_TRACK_BG);
                g.fill(tx, cy + 8, tx + fillW, cy + 10, active ? COL_ACCENT : COL_FAINT);
                int thumbX = tx + fillW - 3;
                g.fill(thumbX, cy + 3, thumbX + 6, cy + 15, active ? COL_TEXT : COL_DIM);
                if (active) {
                    addContentSlider(tx - 4, cy, trackW + 8, 18, tx, trackW, item);
                }
            }
        }

        return y + rowH;
    }

    private int drawMobReplacementList(GuiGraphicsExtractor g, int x, int y, int w, int mouseX, int mouseY) {
        List<MobTarget> targets = mobTargetsSupplier.get();
        if (targets.isEmpty()) {
            g.text(font, ui("mob_empty", "暂无可替换生物列表（请在游戏环境打开）"), x + 10, y + 16, COL_FAINT, false);
            return y + 40;
        }
        String chooseLabel = ui("choose", "选择");
        String resetLabel = ui("reset", "重置");
        for (MobTarget target : targets) {
            int rowH = 26;
            if (y + rowH >= contentY && y < contentY + contentH) {
                String current = workingData.mobModelReplacements.getOrDefault(target.entityTypeId(), UIConstants.DEFAULT_MODEL_NAME);
                boolean mod = !UIConstants.DEFAULT_MODEL_NAME.equals(current);
                if (mod) {
                    g.fill(x, y + 3, x + 2, y + rowH - 3, COL_ACCENT);
                }
                g.fill(x, y + rowH - 1, x + w, y + rowH, COL_LINE);
                g.text(font, target.displayName().getString(), x + 9, y + 9, COL_TEXT, false);

                int resetW = Math.max(34, font.width(resetLabel) + 12);
                int chooseW = Math.max(46, font.width(chooseLabel) + 16);
                int rx = x + w - 4 - resetW;
                int cx = rx - 6 - chooseW;
                int cy = y + 4;
                int currentRoom = Math.max(0, cx - (x + 110));
                g.text(font, trimToWidth(current, Math.max(40, currentRoom)),
                        cx - Math.min(currentRoom, font.width(current) + 8), y + 9, mod ? COL_ACCENT : COL_FAINT, false);
                g.fill(cx, cy, cx + chooseW, cy + 18, COL_RAISE);
                drawOutline(g, cx, cy, chooseW, 18, COL_LINE_2);
                g.text(font, chooseLabel, cx + (chooseW - font.width(chooseLabel)) / 2, cy + 5, COL_TEXT, false);
                g.fill(rx, cy, rx + resetW, cy + 18, mod ? COL_ACCENT_DIM : 0x0CFFFFFF);
                drawOutline(g, rx, cy, resetW, 18, mod ? COL_ACCENT_BORDER : COL_LINE);
                g.text(font, resetLabel, rx + (resetW - font.width(resetLabel)) / 2, cy + 5, mod ? COL_ACCENT : COL_FAINT, false);
                addContentClick(cx, cy, chooseW, 18, () -> openMobPicker(target, current));
                if (mod) {
                    addContentClick(rx, cy, resetW, 18, () -> {
                        workingData.mobModelReplacements.remove(target.entityTypeId());
                        showToast(SettingsI18n.format("mmdskin.settings.ui.toast_mob_reset", "已重置「%s」", target.displayName().getString()));
                    });
                }
            }
            y += rowH;
        }
        return y;
    }

    private void openMobPicker(MobTarget target, String currentValue) {
        Minecraft.getInstance().gui.setScreen(new MobReplacementPickerScreen(
                this,
                target.displayName(),
                currentValue,
                modelSelectionsSupplier,
                selected -> {
                    if (selected == null || selected.isBlank() || UIConstants.DEFAULT_MODEL_NAME.equals(selected)) {
                        workingData.mobModelReplacements.remove(target.entityTypeId());
                    } else {
                        workingData.mobModelReplacements.put(target.entityTypeId(), selected);
                    }
                }
        ));
    }

    private void drawPreviewPanel(GuiGraphicsExtractor g, int x, int y, int w, int h) {
        g.fill(x, y, x + w, y + h, COL_CARD_BG);
        drawOutline(g, x, y, w, h, COL_LINE_2);
        g.fill(x, y, x + w, y + 1, COL_ACCENT);

        String badge = ui("preview_badge", "视角");
        int badgeW = font.width(badge) + 8;
        g.fill(x + 8, y + 7, x + 8 + badgeW, y + 18, COL_ACCENT);
        g.text(font, badge, x + 12, y + 9, COL_ACCENT_INK, false);
        g.text(font, ui("preview_title", "侧视预览"), x + 12 + badgeW, y + 9, COL_TEXT, false);
        g.text(font, "LIVE", x + w - 8 - font.width("LIVE"), y + 9, COL_ACCENT, false);

        int cx = x + 8;
        int cy = y + 24;
        int cw = Math.max(0, w - 16);
        int ch = Math.max(0, Math.min(138, h - 108));

        boolean fpModel = workingData.firstPersonModelEnabled;
        boolean headFollow = workingData.firstPersonHeadFollowEnabled;
        boolean cutOn = workingData.firstPersonNeckCutEnabled;
        float zOff = workingData.firstPersonCameraForwardOffset;
        float yOff = workingData.firstPersonCameraVerticalOffset;
        float cutOff = workingData.firstPersonNeckCutOffset;

        if (ch >= 36 && cw >= 40) {
            g.fill(cx, cy, cx + cw, cy + ch, COL_PREVIEW_BG);
            drawOutline(g, cx, cy, cw, ch, COL_LINE);

            for (int gx = cx + 18; gx < cx + cw; gx += 18) {
                g.fill(gx, cy + 1, gx + 1, cy + ch - 1, 0x0EFFFFFF);
            }
            for (int gy = cy + 18; gy < cy + ch; gy += 18) {
                g.fill(cx + 1, gy, cx + cw - 1, gy + 1, 0x0EFFFFFF);
            }
            g.fill(cx + 12, cy + ch - 14, cx + cw - 10, cy + ch - 13, 0x26FFFFFF);
            g.fill(cx + 14, cy + 10, cx + 15, cy + ch - 12, 0x20FFFFFF);

            int headCx = cx + cw / 2 - 10;
            int headCy = cy + ch / 2 - 22;
            int bodyTop = headCy + 16;
            int bodyBot = cy + ch - 14;
            int cutMinY = cy + 8;
            int cutMaxY = Math.max(cutMinY, bodyBot - 2);
            int cutLineY = Math.clamp(bodyTop + 2 - (int) (cutOff * 16.0f), cutMinY, cutMaxY);

            drawOutline(g, headCx - 13, headCy - 13, 26, 26, headFollow ? COL_WARN : 0x48FFFFFF);
            int visibleTop = fpModel ? (cutOn ? cutLineY : bodyTop) : bodyBot;
            if (visibleTop < bodyBot) {
                g.fill(headCx - 12, visibleTop, headCx + 12, bodyBot, COL_PREVIEW_BODY_FILL);
                drawOutline(g, headCx - 12, visibleTop, 24, bodyBot - visibleTop, COL_PREVIEW_BODY_EDGE);
            }
            if (cutOn) {
                for (int lx = cx + 18; lx < cx + cw - 18; lx += 8) {
                    g.fill(lx, cutLineY, Math.min(lx + 5, cx + cw - 18), cutLineY + 1, COL_ACCENT);
                }
                g.text(font, ui("preview_cut", "切割"), cx + 18, Math.max(cy + 3, cutLineY - 10), COL_ACCENT, false);
            }
            int camMinX = cx + 6;
            int camMaxX = Math.max(camMinX, cx + cw - 10);
            int camMinY = cy + 6;
            int camMaxY = Math.max(camMinY, cy + ch - 10);
            int camX = Math.clamp(headCx + 8 + (int) (zOff * 24.0f), camMinX, camMaxX);
            int camY = Math.clamp(headCy - (int) (yOff * 24.0f), camMinY, camMaxY);
            for (int step = 1; step <= 20; step++) {
                int px = camX + step * 2;
                if (px >= cx + cw - 2) {
                    break;
                }
                int spread = step;
                g.fill(px, Math.max(cy + 2, camY - spread), px + 2, Math.max(cy + 2, camY - spread) + 1, COL_PREVIEW_RAY);
                g.fill(px, Math.min(cy + ch - 2, camY + spread), px + 2, Math.min(cy + ch - 2, camY + spread) + 1, COL_PREVIEW_RAY);
            }
            g.fill(camX - 3, camY - 3, camX + 3, camY + 3, COL_ACCENT);
        }

        int my = ch >= 36 ? (cy + ch + 8) : cy;
        int halfW = (cw - 6) / 2;
        if (my + 28 <= y + h - 4 && halfW > 12) {
            drawMetricCell(g, cx, my, halfW, ui("preview_z", "前后 Z"), formatSigned(zOff), Math.abs(zOff) > 1e-4f);
            drawMetricCell(g, cx + halfW + 6, my, halfW, ui("preview_y", "上下 Y"), formatSigned(yOff), Math.abs(yOff) > 1e-4f);
        }

        int sy = my + 34;
        if (sy + 10 <= y + h - 4) {
            g.text(font, ui("preview_fp", "第一人称模型"), cx, sy, COL_DIM, false);
            String fpState = fpModel ? ui("preview_show", "显示") : ui("preview_hide", "隐藏");
            g.text(font, fpState, cx + cw - font.width(fpState), sy, fpModel ? COL_ACCENT : COL_FAINT, false);
        }
        sy += 13;
        if (sy + 10 <= y + h - 4) {
            g.text(font, ui("preview_head_follow", "头部跟随"), cx, sy, COL_DIM, false);
            String hfState = headFollow ? ui("preview_tilt_risk", "倾斜风险") : ui("preview_locked", "稳定锁定");
            g.text(font, hfState, cx + cw - font.width(hfState), sy, headFollow ? COL_WARN : COL_FAINT, false);
        }
        sy += 13;
        if (sy + 10 <= y + h - 4) {
            g.text(font, ui("preview_neck_cut", "颈部切割"), cx, sy, COL_DIM, false);
            String cutState = cutOn ? ui("preview_manual", "手动") : ui("preview_auto", "自动");
            g.text(font, cutState, cx + cw - font.width(cutState), sy, cutOn ? COL_ACCENT : COL_FAINT, false);
        }
    }

    private void drawMetricCell(GuiGraphicsExtractor g, int x, int y, int w, String key, String val, boolean mod) {
        g.fill(x, y, x + w, y + 28, mod ? COL_ACCENT_DIM : 0x10FFFFFF);
        drawOutline(g, x, y, w, 28, mod ? COL_ACCENT_BORDER : COL_LINE);
        g.text(font, key, x + 5, y + 4, COL_FAINT, false);
        g.text(font, val, x + 5, y + 15, COL_TEXT, false);
    }

    private void drawBottomBar(GuiGraphicsExtractor g, int mouseX, int mouseY) {
        g.fill(shellX, barY, shellX + shellW, barY + BAR_H, COL_SHELL_BAR);
        g.fill(shellX, barY, shellX + shellW, barY + 1, COL_LINE);

        int modCount = countModified();
        int sx = shellX + 14;
        int sy = barY + 14;
        String modPrefix = ui("modified_prefix", "已修改");
        String modSuffix = ui("modified_suffix", "项");
        g.text(font, modPrefix, sx, sy, COL_FAINT, false);
        String num = String.valueOf(modCount);
        g.text(font, num, sx + font.width(modPrefix) + 5, sy, COL_ACCENT, false);
        g.text(font, modSuffix, sx + font.width(modPrefix) + font.width(num) + 10, sy, COL_FAINT, false);

        if (modCount > 0) {
            String resetAll = resetArmed ? ui("reset_all_confirm", "确认重置全部？") : ui("reset_all", "全部重置");
            int rx = sx + font.width(modPrefix) + font.width(num) + font.width(modSuffix) + 22;
            int rw = font.width(resetAll);
            g.text(font, resetAll, rx, sy, resetArmed ? COL_DANGER : COL_DIM, false);
            addClick(rx - 2, sy - 3, rw + 4, 16, () -> {
                if (!resetArmed) {
                    resetArmed = true;
                    return;
                }
                resetArmed = false;
                cancelNumberEdit();
                for (SettingItem item : allItems) {
                    item.set(workingData, item.defaultValue);
                }
                workingData.mobModelReplacements.clear();
                workingData.globalQualityPreset = SettingsPresets.detectQualityPreset(workingData).id();
                workingData.lodPreset = SettingsPresets.detectLodPreset(workingData).id();
                refreshSearchBoxHint();
                showToast(ui("toast_all_reset", "已全部恢复默认值"));
            });
        } else {
            resetArmed = false;
        }

        String doneLabel = ui("save_and_close", "完成并退出");
        String cancelLabel = ui("cancel", "取消");
        int doneW = Math.max(78, font.width(doneLabel) + 20);
        int cancelW = Math.max(54, font.width(cancelLabel) + 18);
        int doneX = shellX + shellW - 14 - doneW;
        int cancelX = doneX - 8 - cancelW;
        int by = barY + 8;

        boolean cancelHover = inRect(mouseX, mouseY, cancelX, by, cancelW, 22);
        g.fill(cancelX, by, cancelX + cancelW, by + 22, cancelHover ? COL_RAISE_HOVER : COL_RAISE);
        drawOutline(g, cancelX, by, cancelW, 22, COL_LINE);
        g.text(font, cancelLabel, cancelX + (cancelW - font.width(cancelLabel)) / 2, by + 7, COL_TEXT, false);
        addClick(cancelX, by, cancelW, 22, this::onClose);

        boolean doneHover = inRect(mouseX, mouseY, doneX, by, doneW, 22);
        g.fill(doneX, by, doneX + doneW, by + 22, doneHover ? COL_ACCENT_HOVER : COL_ACCENT);
        g.text(font, doneLabel, doneX + (doneW - font.width(doneLabel)) / 2, by + 7, COL_ACCENT_INK, false);
        addClick(doneX, by, doneW, 22, this::saveAndClose);
    }

    private void drawToast(GuiGraphicsExtractor g, String text) {
        int tw = font.width(text) + 22;
        int tx = (width - tw) / 2;
        int ty = shellY + shellH - BAR_H - 28;
        g.fill(tx, ty, tx + tw, ty + 20, COL_TOAST_BG);
        drawOutline(g, tx, ty, tw, 20, COL_LINE_2);
        g.fill(tx + 6, ty + 8, tx + 10, ty + 12, COL_ACCENT);
        g.text(font, text, tx + 14, ty + 6, COL_TEXT, false);
    }

    private void saveAndClose() {
        commitNumberEdit(false);
        cleanupInvalidMobReplacements(workingData);
        workingData.normalize();
        workingData.lodPreset = SettingsPresets.detectLodPreset(workingData).id();
        workingData.globalQualityPreset = SettingsPresets.detectQualityPreset(workingData).id();
        if (liveData != null) {
            workingData.copyTo(liveData);
        }
        if (onSave != null) {
            onSave.accept(liveData != null ? liveData : workingData);
        }
        onClose();
    }

    private static void cleanupInvalidMobReplacements(ConfigData data) {
        data.mobModelReplacements.values().removeIf(name ->
                name == null || name.isBlank() || ModelInfo.findByFolderName(name) == null);
    }

    private void nudgeNumber(SettingItem item, int dir) {
        double cur = ((Number) item.get(workingData)).doubleValue();
        double next = Math.clamp(cur + dir * item.step, item.min, item.max);
        item.set(workingData, next);
    }

    private int countModified() {
        int n = 0;
        for (SettingItem item : allItems) {
            if (item.isModified(workingData)) {
                n++;
            }
        }
        return n + workingData.mobModelReplacements.size();
    }

    private boolean tabHasModified(SettingTab tab) {
        if (tab.specialMobList()) {
            return !workingData.mobModelReplacements.isEmpty();
        }
        for (SettingItem item : tab.allItems()) {
            if (item.isModified(workingData)) {
                return true;
            }
        }
        return false;
    }

    private SettingTab findTab(String id) {
        for (SettingTab tab : tabs) {
            if (tab.id().equals(id)) {
                return tab;
            }
        }
        return tabs.get(0);
    }

    private void addClick(int x, int y, int w, int h, Runnable action) {
        clickZones.add(new ClickZone(x, y, w, h, action));
    }

    private void addClippedClick(int x, int y, int w, int h,
                                 int clipX, int clipY, int clipW, int clipH,
                                 Runnable action) {
        int[] rect = clipRect(x, y, w, h, clipX, clipY, clipW, clipH);
        if (rect != null) {
            clickZones.add(new ClickZone(rect[0], rect[1], rect[2], rect[3], action));
        }
    }

    private void addContentClick(int x, int y, int w, int h, Runnable action) {
        addClippedClick(x, y, w, h, contentX, contentY, contentW, contentH, action);
    }

    private void addContentSlider(int hitX, int hitY, int hitW, int hitH, int trackX, int trackW, SettingItem item) {
        int[] rect = clipRect(hitX, hitY, hitW, hitH, contentX, contentY, contentW, contentH);
        if (rect != null) {
            sliderZones.add(new SliderZone(rect[0], rect[1], rect[2], rect[3], trackX, trackW, item));
        }
    }

    private void maybeRecordTooltip(String fullText, int maxW, int x, int y, int h,
                                    int mouseX, int mouseY, boolean insideContent) {
        if (hoverTooltip != null || fullText == null || fullText.isEmpty()) {
            return;
        }
        if (font.width(fullText) <= maxW) {
            return;
        }
        if (insideContent && (mouseY < contentY || mouseY >= contentY + contentH)) {
            return;
        }
        if (inRect(mouseX, mouseY, x, y, Math.max(1, maxW + 10), h)) {
            hoverTooltip = fullText;
        }
    }

    private void drawHoverTooltip(GuiGraphicsExtractor g, String text, int mouseX, int mouseY) {
        int maxLineW = Math.min(260, Math.max(120, width - 24));
        List<FormattedCharSequence> lines = font.split(Component.literal(text), maxLineW);
        if (lines.isEmpty()) {
            return;
        }
        int boxW = 0;
        for (FormattedCharSequence line : lines) {
            boxW = Math.max(boxW, font.width(line));
        }
        boxW += 12;
        int lineH = 10;
        int boxH = lines.size() * lineH + 8;
        int tx = mouseX + 10;
        int ty = mouseY + 12;
        if (tx + boxW > width - 6) {
            tx = Math.max(6, mouseX - boxW - 8);
        }
        if (ty + boxH > height - 6) {
            ty = Math.max(6, mouseY - boxH - 8);
        }
        g.fill(tx, ty, tx + boxW, ty + boxH, COL_TOOLTIP_BG);
        drawOutline(g, tx, ty, boxW, boxH, COL_ACCENT_BORDER);
        for (int i = 0; i < lines.size(); i++) {
            g.text(font, lines.get(i), tx + 6, ty + 4 + i * lineH, COL_TEXT, false);
        }
    }

    private void commitNumberEdit(boolean showFeedback) {
        if (editingItem == null) {
            return;
        }
        SettingItem item = editingItem;
        String raw = editingBuffer;
        editingItem = null;
        editingBuffer = "";
        NumberParseResult result = parseNumberInput(raw, item.min, item.max);
        switch (result.status()) {
            case IGNORED -> {
            }
            case INVALID_NUMBER -> {
                if (showFeedback) {
                    showToast(ui("toast_num_invalid", "数值无效，已取消"));
                }
            }
            case INVALID_FORMAT -> {
                if (showFeedback) {
                    showToast(ui("toast_num_format", "数值格式无效，已取消"));
                }
            }
            case OK -> {
                item.set(workingData, result.value());
                if (showFeedback && result.clamped()) {
                    showToast(SettingsI18n.format("mmdskin.settings.ui.toast_num_clamped",
                            "已钳制到范围 [%s, %s]", item.formatNumberInput(item.min), item.formatNumberInput(item.max)));
                }
            }
        }
    }

    private void cancelNumberEdit() {
        editingItem = null;
        editingBuffer = "";
    }

    private void showToast(String text) {
        toastText = text;
        toastUntilMs = System.currentTimeMillis() + 2000L;
    }

    private String trimToWidth(String text, int maxW) {
        if (text == null || maxW <= 0) {
            return "";
        }
        if (font.width(text) <= maxW) {
            return text;
        }
        String ell = "…";
        int target = Math.max(0, maxW - font.width(ell));
        return font.plainSubstrByWidth(text, target) + ell;
    }

    static String formatSigned(float v) {
        return (v >= 0.0f ? "+" : "−") + String.format(Locale.ROOT, "%.3f", Math.abs(v));
    }

    static boolean inRect(double mx, double my, int x, int y, int w, int h) {
        return mx >= x && mx < x + w && my >= y && my < y + h;
    }

    private static void drawOutline(GuiGraphicsExtractor g, int x, int y, int w, int h, int color) {
        g.fill(x, y, x + w, y + 1, color);
        g.fill(x, y + h - 1, x + w, y + h, color);
        g.fill(x, y, x + 1, y + h, color);
        g.fill(x + w - 1, y, x + w, y + h, color);
    }

    @Override
    public boolean mouseClicked(MouseButtonEvent event, boolean doubleClick) {
        if (searchBox != null && searchBox.visible && searchBox.mouseClicked(event, doubleClick)) {
            commitNumberEdit(false);
            setFocused(searchBox);
            return true;
        }
        if (searchBox != null && searchBox.isFocused()) {
            searchBox.setFocused(false);
            setFocused(null);
        }
        if (event.button() == InputConstants.MOUSE_BUTTON_LEFT) {
            double mx = event.x();
            double my = event.y();
            // P0 #1: 滑块命中必须同时处于内容可视裁剪区内，防止滚出视口的滑块抢点击
            if (inRect(mx, my, contentX, contentY, contentW, contentH)) {
                for (SliderZone sz : sliderZones) {
                    if (sz.contains(mx, my)) {
                        commitNumberEdit(false);
                        activeSlider = sz;
                        sz.apply(mx, workingData);
                        return true;
                    }
                }
            }
            for (int i = clickZones.size() - 1; i >= 0; i--) {
                ClickZone cz = clickZones.get(i);
                if (cz.contains(mx, my)) {
                    keepEditAfterClick = false;
                    cz.action().run();
                    if (!keepEditAfterClick && editingItem != null) {
                        commitNumberEdit(false);
                    }
                    return true;
                }
            }
            commitNumberEdit(false);
        }
        return super.mouseClicked(event, doubleClick);
    }

    @Override
    public boolean mouseDragged(MouseButtonEvent event, double dragX, double dragY) {
        if (activeSlider != null) {
            activeSlider.apply(event.x(), workingData);
            return true;
        }
        return super.mouseDragged(event, dragX, dragY);
    }

    @Override
    public boolean mouseReleased(MouseButtonEvent event) {
        if (activeSlider != null) {
            activeSlider = null;
            return true;
        }
        return super.mouseReleased(event);
    }

    @Override
    public boolean mouseScrolled(double mouseX, double mouseY, double scrollX, double scrollY) {
        if (advancedMode && mouseY >= tabBarY && mouseY < tabBarY + TAB_H) {
            tabScrollX = Math.clamp(tabScrollX - scrollY * 28.0, 0.0, maxTabScrollX);
            return true;
        }
        if (inRect(mouseX, mouseY, contentX, contentY, contentW, contentH)) {
            this.scrollY = Math.clamp(this.scrollY - scrollY * 24.0, 0.0, maxScrollY);
            return true;
        }
        return super.mouseScrolled(mouseX, mouseY, scrollX, scrollY);
    }

    @Override
    public boolean charTyped(CharacterEvent event) {
        if (ignoreNextSlashChar) {
            ignoreNextSlashChar = false;
            if (event.codepoint() == '/') {
                return true;
            }
        }
        if (editingItem != null) {
            int cp = event.codepoint();
            if (cp >= '0' && cp <= '9') {
                if (editingBuffer.length() < 16) {
                    editingBuffer += (char) cp;
                }
                return true;
            }
            if (cp == '.' && editingItem.decimals > 0 && !editingBuffer.contains(".")) {
                if (editingBuffer.length() < 16) {
                    editingBuffer += '.';
                }
                return true;
            }
            if (cp == '-' && editingBuffer.isEmpty() && editingItem.min < 0.0) {
                editingBuffer = "-";
                return true;
            }
            return true;
        }
        return super.charTyped(event);
    }

    @Override
    public boolean keyPressed(KeyEvent event) {
        if (editingItem != null) {
            if (event.isEscape()) {
                cancelNumberEdit();
                return true;
            }
            if (event.key() == InputConstants.KEY_RETURN || event.key() == InputConstants.KEY_NUMPADENTER) {
                commitNumberEdit(true);
                return true;
            }
            if (event.key() == InputConstants.KEY_BACKSPACE) {
                if (!editingBuffer.isEmpty()) {
                    editingBuffer = editingBuffer.substring(0, editingBuffer.length() - 1);
                }
                return true;
            }
            return true;
        }
        if (event.isEscape()) {
            if (searchBox != null && searchBox.isFocused() && !searchBox.getValue().isEmpty()) {
                searchBox.setValue("");
                lastQuery = "";
                return true;
            }
            onClose();
            return true;
        }
        if (advancedMode && event.key() == InputConstants.KEY_SLASH
                && (searchBox == null || !searchBox.isFocused())) {
            ignoreNextSlashChar = true;
            setFocused(searchBox);
            return true;
        }
        if ((event.key() == InputConstants.KEY_RETURN || event.key() == InputConstants.KEY_NUMPADENTER)
                && event.hasControlDown()) {
            saveAndClose();
            return true;
        }
        return super.keyPressed(event);
    }

    @Override
    public void onClose() {
        Minecraft mc = Minecraft.getInstance();
        if (mc.gui.screen() == this) {
            mc.gui.setScreen(parent);
            return;
        }
        super.onClose();
    }

    @Override
    public boolean isPauseScreen() {
        return false;
    }
}
