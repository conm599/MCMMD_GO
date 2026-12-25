/* 文件职责：基于 HTML 设计稿风格的自研纯原版 MC 设置界面，支持普通/高级双模式、全局质量预设、实时搜索、侧视预览与生物替换。 */
package com.shiroha.mmdskin.ui.settings;

import com.mojang.blaze3d.platform.InputConstants;
import com.shiroha.mmdskin.asset.catalog.ModelInfo;
import com.shiroha.mmdskin.config.ConfigData;
import com.shiroha.mmdskin.config.UIConstants;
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
    // 主题色板（MC 26.3 必须带全 0xFF Alpha 前缀，否则 text() 会静默跳过）
    private static final int COL_BACKDROP = 0xAA07090C;
    private static final int COL_SHELL_BG = 0xEB0E1218;
    private static final int COL_SHELL_BAR = 0xE6080A0D;
    private static final int COL_TAB_BAR = 0xFF10141A;
    private static final int COL_LINE = 0x17FFFFFF;
    private static final int COL_LINE_2 = 0x26FFFFFF;
    private static final int COL_RAISE = 0xFF1A2029;
    private static final int COL_RAISE_HOVER = 0xFF252D39;
    private static final int COL_TEXT = 0xFFE9EDF0;
    private static final int COL_DIM = 0xFF9099A3;
    private static final int COL_FAINT = 0xFF5D6670;
    private static final int COL_ACCENT = 0xFFB6F24A;
    private static final int COL_ACCENT_DIM = 0x22B6F24A;
    private static final int COL_ACCENT_BORDER = 0x77B6F24A;
    private static final int COL_ACCENT_INK = 0xFF0A0F03;
    private static final int COL_WARN = 0xFFFFB638;
    private static final int COL_WARN_BG = 0x18FFB638;
    private static final int COL_WARN_BG_HOT = 0x28FFB638;
    private static final int COL_WARN_BORDER = 0x66FFB638;
    private static final int COL_DANGER = 0xFFFF5D52;
    private static final int COL_EXP = 0xFF7AD7F0;
    private static final int COL_EXP_BG = 0x1A7AD7F0;
    private static final int COL_TRACK_BG = 0xFF2A313B;
    private static final int COL_SEG_OFF = 0xFF2B323C;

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

    private EditBox searchBox;
    private String lastQuery = "";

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

    private record SliderZone(int x, int y, int w, int h, SettingItem item) {
        boolean contains(double mx, double my) {
            return mx >= x && mx < x + w && my >= y && my < y + h;
        }

        void apply(double mx, ConfigData data) {
            double ratio = Math.clamp((mx - x) / Math.max(1.0, w), 0.0, 1.0);
            double raw = item.min + ratio * (item.max - item.min);
            double snapped = item.step > 0 ? Math.round(raw / item.step) * item.step : raw;
            double clamped = Math.clamp(snapped, item.min, item.max);
            item.set(data, clamped);
        }
    }

    public MmdSettingsScreen(
            Screen parent,
            ConfigData liveData,
            Consumer<ConfigData> onSave,
            Supplier<List<MobTarget>> mobTargetsSupplier,
            Supplier<List<String>> modelSelectionsSupplier) {
        super(Component.literal("MMD皮肤 · 设置"));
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

    @Override
    protected void init() {
        super.init();
        computeLayout();
        int searchW = Math.min(180, Math.max(100, shellW / 4));
        int searchX = shellX + shellW - 14 - searchW;
        int searchY = shellY + 11;
        this.searchBox = new EditBox(this.font, searchX, searchY, searchW, 20, Component.literal("搜索设置"));
        this.searchBox.setHint(Component.literal("搜索全部设置 (/)" ).withColor(COL_FAINT));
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

    private void updateSearchBoxVisibility() {
        if (searchBox != null) {
            boolean show = advancedMode;
            searchBox.visible = show;
            searchBox.active = show;
        }
    }

    private void computeLayout() {
        int margin = Math.max(8, Math.min(16, width / 50));
        shellW = Math.min(680, Math.max(320, width - margin * 2));
        shellH = Math.min(460, Math.max(220, height - margin * 2));
        shellX = (width - shellW) / 2;
        shellY = (height - shellH) / 2;

        tabBarY = shellY + TOP_H;
        barY = shellY + shellH - BAR_H;
        contentX = shellX + 12;
        contentW = shellW - 24;
        contentY = advancedMode ? (tabBarY + TAB_H + 4) : (shellY + TOP_H + 6);
        contentH = Math.max(60, barY - contentY - 6);

        if (searchBox != null) {
            int searchW = Math.min(180, Math.max(100, shellW / 4));
            searchBox.setX(shellX + shellW - 14 - searchW);
            searchBox.setY(shellY + 12);
            searchBox.setWidth(searchW);
        }
    }

    @Override
    public void extractRenderState(GuiGraphicsExtractor g, int mouseX, int mouseY, float partialTick) {
        computeLayout();
        updateSearchBoxVisibility();
        clickZones.clear();
        sliderZones.clear();
        hoverTooltip = null;

        // 暗色背景遮罩 + 主面板外壳
        g.fill(0, 0, width, height, COL_BACKDROP);
        g.fill(shellX, shellY, shellX + shellW, shellY + shellH, COL_SHELL_BG);
        drawOutline(g, shellX, shellY, shellW, shellH, COL_LINE_2);
        drawCornerBrackets(g, shellX, shellY, shellW, shellH, 10, COL_ACCENT);

        drawTopBar(g, mouseX, mouseY);
        if (advancedMode) {
            drawTabBar(g, mouseX, mouseY);
        }
        drawContent(g, mouseX, mouseY);
        drawBottomBar(g, mouseX, mouseY);

        // 搜索框由原版 EditBox 绘制（放在最上层避免被面板覆盖）
        super.extractRenderState(g, mouseX, mouseY, partialTick);

        if (toastText != null && System.currentTimeMillis() < toastUntilMs) {
            drawToast(g, toastText);
        }
        if (hoverTooltip != null && !hoverTooltip.isEmpty()) {
            drawHoverTooltip(g, hoverTooltip, mouseX, mouseY);
        }
    }

    private void drawTopBar(GuiGraphicsExtractor g, int mouseX, int mouseY) {
        // 品牌标志（酸橙绿 / 白 / 灰 三色块）
        int mx = shellX + 14;
        int my = shellY + 12;
        g.fill(mx, my, mx + 20, my + 7, COL_ACCENT);
        g.fill(mx, my + 7, mx + 20, my + 13, COL_TEXT);
        g.fill(mx, my + 13, mx + 20, my + 20, 0xFF4A5563);

        g.text(font, "MMD皮肤", mx + 27, shellY + 12, COL_TEXT, false);
        g.text(font, advancedMode ? "SETTINGS · 高级" : "SETTINGS · 普通", mx + 27, shellY + 23, COL_FAINT, false);

        // 模式切换按钮（普通界面 ↔ 高级选项）
        String modeLabel = advancedMode ? "返回普通界面" : "高级选项";
        int modeW = font.width(modeLabel) + 18;
        int modeX = advancedMode && searchBox != null
                ? (searchBox.getX() - modeW - 8)
                : (shellX + shellW - 14 - modeW);
        int modeY = shellY + 12;
        boolean modeHover = inRect(mouseX, mouseY, modeX, modeY, modeW, 20);
        int modeBg = advancedMode
                ? (modeHover ? 0xFF2C3440 : COL_RAISE)
                : (modeHover ? 0xFFC5FF5E : COL_ACCENT);
        int modeInk = advancedMode ? COL_TEXT : COL_ACCENT_INK;
        g.fill(modeX, modeY, modeX + modeW, modeY + 20, modeBg);
        drawOutline(g, modeX, modeY, modeW, 20, advancedMode ? COL_LINE_2 : COL_ACCENT);
        g.text(font, modeLabel, modeX + 9, modeY + 6, modeInk, false);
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
            showToast(advancedMode ? "已切换到高级选项（全部 9 个页签）" : "已返回普通界面");
        });

        g.fill(shellX, shellY + TOP_H - 1, shellX + shellW, shellY + TOP_H, COL_LINE);
    }

    private void drawTabBar(GuiGraphicsExtractor g, int mouseX, int mouseY) {
        g.fill(shellX, tabBarY, shellX + shellW, tabBarY + TAB_H, COL_TAB_BAR);
        g.fill(shellX, tabBarY + TAB_H - 1, shellX + shellW, tabBarY + TAB_H, COL_LINE);

        int totalW = 0;
        for (SettingTab tab : tabs) {
            totalW += font.width(tab.name()) + 22;
        }
        maxTabScrollX = Math.max(0.0, totalW - (shellW - 20));
        tabScrollX = Math.clamp(tabScrollX, 0.0, maxTabScrollX);

        g.enableScissor(shellX + 1, tabBarY, shellX + shellW - 1, tabBarY + TAB_H);
        int x = shellX + 10 - (int) tabScrollX;
        for (SettingTab tab : tabs) {
            boolean isOn = tab.id().equals(activeTabId) && lastQuery.isBlank() && !onlyModified;
            boolean hasMod = tabHasModified(tab);
            int tw = font.width(tab.name()) + 22;
            boolean hover = inRect(mouseX, mouseY, x, tabBarY, tw, TAB_H)
                    && mouseX >= shellX + 1 && mouseX < shellX + shellW - 1;
            if (isOn) {
                g.fill(x, tabBarY, x + tw, tabBarY + TAB_H - 1, COL_ACCENT_DIM);
                g.fill(x, tabBarY + TAB_H - 2, x + tw, tabBarY + TAB_H, COL_ACCENT);
            } else if (hover) {
                g.fill(x, tabBarY, x + tw, tabBarY + TAB_H - 1, 0x0AFFFFFF);
            }
            if (hasMod) {
                g.fill(x + 6, tabBarY + TAB_H / 2 - 2, x + 10, tabBarY + TAB_H / 2 + 2, COL_ACCENT);
            }
            g.text(font, tab.name(), x + (hasMod ? 13 : 9), tabBarY + 9, isOn ? COL_TEXT : (hover ? COL_TEXT : COL_DIM), false);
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
            // 工具栏：仅看已修改 chip
            curY = drawToolbar(g, contentX, curY, listW, mouseX, mouseY,
                    tab.specialMobList() ? "配置生物模型替换映射（点击选择打开选择器）。" : "未改动的项保持灰显，改动后左侧出现高亮标记。");
            if (tab.specialMobList()) {
                curY = drawMobReplacementList(g, contentX, curY, listW, mouseX, mouseY);
            } else {
                int idx = 1;
                for (SettingGroup group : tab.groups()) {
                    curY = drawSectionHeader(g, contentX, curY, listW, idx++, group.name(), group.items().size() + " 项", null);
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

        // 简易滚动条
        if (maxScrollY > 1.0) {
            int trackX = contentX + listW + (showPreview ? 2 : 0) - 3;
            int barH = Math.max(20, (int) (contentH * (contentH / (double) Math.max(1, totalContentH))));
            int barPos = contentY + (int) ((scrollY / maxScrollY) * (contentH - barH));
            g.fill(trackX, contentY, trackX + 2, contentY + contentH, 0x16FFFFFF);
            g.fill(trackX, barPos, trackX + 2, barPos + barH, 0x66FFFFFF);
        }

        if (showPreview) {
            drawPreviewPanel(g, contentX + listW + 12, contentY + 4, PREVIEW_W, Math.min(contentH - 8, 252));
        }
    }

    private int drawBasicView(GuiGraphicsExtractor g, int x, int y, int w, int mouseX, int mouseY) {
        y = drawSectionHeader(g, x, y + 2, w, 1, "全局质量（性能权衡）", "一键预设", null);

        // 置顶预设卡
        QualityPreset detected = SettingsPresets.detectQualityPreset(workingData);
        int cardH = 44;
        g.fill(x, y, x + w, y + cardH, 0xFF12161C);
        drawOutline(g, x, y, w, cardH, COL_LINE_2);
        g.fill(x, y, x + 2, y + cardH, COL_ACCENT);
        QualityPreset[] presets = QualityPreset.selectable();
        int segW = presets.length * 44;
        int sx = x + w - 10 - segW;
        int sy = y + 12;
        int maxTextW = Math.max(40, sx - x - 18);
        g.text(font, trimToWidth("画质与性能档位", maxTextW), x + 10, y + 9, COL_TEXT, false);
        String hint = detected == QualityPreset.CUSTOM
                ? "当前为自定义（已在高级选项微调）"
                : "联动调整可见上限、LOD、物理距离与采样档位";
        g.text(font, trimToWidth(hint, maxTextW), x + 10, y + 23, detected == QualityPreset.CUSTOM ? COL_WARN : COL_FAINT, false);

        g.fill(sx, sy, sx + segW, sy + 20, 0x0AFFFFFF);
        drawOutline(g, sx, sy, segW, 20, COL_LINE_2);
        for (int i = 0; i < presets.length; i++) {
            QualityPreset p = presets[i];
            boolean on = p == detected;
            int bx = sx + i * 44;
            boolean hover = inRect(mouseX, mouseY, bx, sy, 44, 20) && inRect(mouseX, mouseY, contentX, contentY, contentW, contentH);
            if (on) {
                g.fill(bx, sy, bx + 44, sy + 20, COL_ACCENT);
            } else if (hover) {
                g.fill(bx, sy, bx + 44, sy + 20, 0x16FFFFFF);
            }
            int tw = font.width(p.label());
            g.text(font, p.label(), bx + (44 - tw) / 2, sy + 6, on ? COL_ACCENT_INK : COL_DIM, false);
            addContentClick(bx, sy, 44, 20, () -> {
                cancelNumberEdit();
                SettingsPresets.applyQualityPreset(workingData, p);
                showToast("已切换全局质量为「" + p.label() + "」");
            });
        }
        y += cardH + 10;

        y = drawSectionHeader(g, x, y, w, 2, "常用直白设置", basicItems.size() + " 项", null);
        for (SettingItem item : basicItems) {
            y = drawSettingRow(g, x, y, w, item, mouseX, mouseY);
        }
        y += 8;
        g.text(font, "需要调整滑块、物理细节、生物替换或实验功能？请点击右上角「高级选项」。", x + 6, y, COL_FAINT, false);
        return y + 18;
    }

    private int drawFilteredView(GuiGraphicsExtractor g, int x, int y, int w, int mouseX, int mouseY) {
        String qLower = lastQuery.trim().toLowerCase(Locale.ROOT);
        Map<String, List<SettingItem>> grouped = new LinkedHashMap<>();
        int count = 0;
        for (SettingItem item : allItems) {
            if (!qLower.isEmpty() && !item.matchesSearch(qLower)) {
                continue;
            }
            if (onlyModified && !item.isModified(workingData)) {
                continue;
            }
            grouped.computeIfAbsent(item.tab.id(), k -> new ArrayList<>()).add(item);
            count++;
        }
        String note = qLower.isEmpty()
                ? "共 " + count + " 项已修改 · 跨全部页签"
                : "“" + lastQuery.trim() + "” 匹配 " + count + " 项";
        y = drawToolbar(g, x, y, w, mouseX, mouseY, note);
        if (count == 0) {
            g.text(font, "没有匹配的设置项", x + w / 2 - font.width("没有匹配的设置项") / 2, y + 36, COL_DIM, false);
            g.text(font, "换个关键词，或取消「仅看已修改」。", x + w / 2 - font.width("换个关键词，或取消「仅看已修改」。") / 2, y + 52, COL_FAINT, false);
            return y + 80;
        }
        int idx = 1;
        for (Map.Entry<String, List<SettingItem>> entry : grouped.entrySet()) {
            SettingTab tab = findTab(entry.getKey());
            String tid = tab.id();
            y = drawSectionHeader(g, x, y, w, idx++, tab.name(), "前往该页签 →", () -> {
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
        String chipLabel = "仅看已修改";
        int chipW = font.width(chipLabel) + 14;
        int cy = y + 4;
        boolean hover = inRect(mouseX, mouseY, x, cy, chipW, 18) && mouseY >= contentY && mouseY < contentY + contentH;
        g.fill(x, cy, x + chipW, cy + 18, onlyModified ? COL_ACCENT : (hover ? 0x18FFFFFF : 0x08FFFFFF));
        drawOutline(g, x, cy, chipW, 18, onlyModified ? COL_ACCENT : COL_LINE_2);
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
        boolean mod = item.isModified(workingData);
        boolean active = item.isActive(workingData);
        boolean hasHint = item.hint != null && !item.hint.isEmpty();
        boolean hasWarn = item.warning != null && !item.warning.isEmpty();
        int rowH = 30 + (hasHint ? 11 : 0) + (hasWarn ? 22 : 0);

        boolean visible = y + rowH >= contentY && y < contentY + contentH;
        if (!visible) {
            return y + rowH;
        }

        boolean hover = inRect(mouseX, mouseY, x, y, w, rowH) && mouseY >= contentY && mouseY < contentY + contentH;
        if (hover) {
            g.fill(x, y, x + w, y + rowH, 0x07FFFFFF);
        }
        if (mod) {
            g.fill(x, y + 4, x + 2, y + rowH - 4, COL_ACCENT);
        }
        g.fill(x, y + rowH - 1, x + w, y + rowH, COL_LINE);

        int lx = x + 9;
        int ly = y + 7;
        int labelCol = active ? COL_TEXT : COL_FAINT;
        g.text(font, item.label, lx, ly, labelCol, false);
        int bx = lx + font.width(item.label) + 6;
        if (item.experimental) {
            String tag = "实验";
            int tw = font.width(tag) + 6;
            g.fill(bx, ly - 1, bx + tw, ly + 9, COL_EXP_BG);
            g.text(font, tag, bx + 3, ly, COL_EXP, false);
            bx += tw + 4;
        }
        String defBadge = "默认 " + item.formatValue(item.defaultValue);
        if (bx + font.width(defBadge) + 8 < x + w - 190) {
            g.text(font, defBadge, bx, ly, mod ? COL_ACCENT : COL_FAINT, false);
            bx += font.width(defBadge) + 6;
        }
        if (!active && item.dependsHint != null && bx + 32 < x + w - 180) {
            g.text(font, "[" + item.dependsHint + "]", bx, ly, COL_FAINT, false);
        }

        int curTextY = ly + 11;
        if (hasHint) {
            int hintMaxW = Math.max(80, w - 210);
            g.text(font, trimToWidth(item.hint, hintMaxW), lx, curTextY, COL_FAINT, false);
            maybeRecordTooltip(item.hint, hintMaxW, lx, curTextY, 10, mouseX, mouseY, true);
            curTextY += 11;
        }
        if (hasWarn) {
            boolean hot = item.type == ItemType.BOOL && Boolean.TRUE.equals(item.get(workingData));
            int ww = Math.max(120, w - 190);
            String warnText = "注意: " + item.warning;
            g.fill(lx, curTextY, lx + ww, curTextY + 18, hot ? COL_WARN_BG_HOT : COL_WARN_BG);
            drawOutline(g, lx, curTextY, ww, 18, hot ? COL_WARN : COL_WARN_BORDER);
            g.text(font, trimToWidth(warnText, ww - 10), lx + 5, curTextY + 5, hot ? COL_WARN : 0xFFC9B48A, false);
            maybeRecordTooltip(warnText, ww - 10, lx, curTextY, 18, mouseX, mouseY, true);
        }

        // 右侧控件区
        int resetW = 34;
        int rx = x + w - 4 - resetW;
        int cy = y + 6;
        boolean resetHover = mod && inRect(mouseX, mouseY, rx, cy, resetW, 18) && mouseY >= contentY && mouseY < contentY + contentH;
        g.fill(rx, cy, rx + resetW, cy + 18, mod ? (resetHover ? 0x33B6F24A : COL_ACCENT_DIM) : 0x06FFFFFF);
        drawOutline(g, rx, cy, resetW, 18, mod ? COL_ACCENT_BORDER : COL_LINE);
        g.text(font, "重置", rx + (resetW - font.width("重置")) / 2, cy + 5, mod ? COL_ACCENT : COL_FAINT, false);
        if (mod) {
            addContentClick(rx, cy, resetW, 18, () -> {
                cancelNumberEdit();
                item.set(workingData, item.defaultValue);
                showToast("「" + item.label + "」已恢复默认值");
            });
        }

        int ctlRight = rx - 8;
        if (item.type == ItemType.BOOL) {
            boolean val = Boolean.TRUE.equals(item.get(workingData));
            int bw = 30;
            int sx = ctlRight - bw * 2;
            drawOutline(g, sx, cy, bw * 2, 18, active ? COL_LINE_2 : COL_LINE);
            g.fill(sx, cy, sx + bw, cy + 18, val ? (active ? COL_ACCENT : 0x33B6F24A) : 0x06FFFFFF);
            g.fill(sx + bw, cy, sx + bw * 2, cy + 18, !val ? (active ? COL_SEG_OFF : 0x18FFFFFF) : 0x06FFFFFF);
            g.text(font, "是", sx + (bw - font.width("是")) / 2, cy + 5, val ? (active ? COL_ACCENT_INK : COL_FAINT) : (active ? COL_DIM : COL_FAINT), false);
            g.text(font, "否", sx + bw + (bw - font.width("否")) / 2, cy + 5, !val ? (active ? COL_TEXT : COL_FAINT) : (active ? COL_DIM : COL_FAINT), false);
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
            for (int i = 0; i < opts.size(); i++) {
                if (opts.get(i).value().equals(cur)) {
                    matchedAny = true;
                }
                widths[i] = Math.max(28, font.width(opts.get(i).label()) + 10);
                totalSeg += widths[i];
            }
            int sx = ctlRight - totalSeg;
            drawOutline(g, sx, cy, totalSeg, 18, active ? COL_LINE_2 : COL_LINE);
            int ox = sx;
            for (int i = 0; i < opts.size(); i++) {
                EnumOption opt = opts.get(i);
                boolean on = opt.value().equals(cur);
                g.fill(ox, cy, ox + widths[i], cy + 18, on ? (active ? COL_ACCENT : 0x33B6F24A) : 0x06FFFFFF);
                g.text(font, opt.label(), ox + (widths[i] - font.width(opt.label())) / 2, cy + 5,
                        on ? (active ? COL_ACCENT_INK : COL_FAINT) : (active ? COL_DIM : COL_FAINT), false);
                if (active) {
                    String nextVal = opt.value();
                    addContentClick(ox, cy, widths[i], 18, () -> {
                        if ("lodPreset".equals(item.key)) {
                            cancelNumberEdit();
                        }
                        item.set(workingData, nextVal);
                    });
                }
                ox += widths[i];
            }
            if (!matchedAny) {
                String badge = "自定义";
                int btw = font.width(badge) + 8;
                int btx = sx - btw - 6;
                if (btx > bx + 4) {
                    g.fill(btx, cy + 2, btx + btw, cy + 16, COL_WARN_BG_HOT);
                    drawOutline(g, btx, cy + 2, btw, 14, COL_WARN_BORDER);
                    g.text(font, badge, btx + 4, cy + 5, COL_WARN, false);
                }
            }
        } else {
            // 数值：滑块 + [ - | value(可点击键盘输入) | + ]
            double val = ((Number) item.get(workingData)).doubleValue();
            boolean editing = (editingItem == item);
            String valStr = editing
                    ? (editingBuffer + (((System.currentTimeMillis() / 450L) % 2L == 0L) ? "|" : ""))
                    : item.formatNumberInput(val);
            int valW = Math.max(editing ? 42 : 36, font.width(valStr) + 8);
            int stepBtnW = 14;
            int fieldW = stepBtnW * 2 + valW;
            int fx = ctlRight - fieldW;
            g.fill(fx, cy, fx + fieldW, cy + 18, editing ? 0x18B6F24A : 0x08FFFFFF);
            drawOutline(g, fx, cy, fieldW, 18, editing ? COL_ACCENT : (active ? COL_LINE_2 : COL_LINE));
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
                    addContentSlider(tx - 4, cy, trackW + 8, 18, item);
                }
            }
        }

        return y + rowH;
    }

    private int drawMobReplacementList(GuiGraphicsExtractor g, int x, int y, int w, int mouseX, int mouseY) {
        List<MobTarget> targets = mobTargetsSupplier.get();
        if (targets.isEmpty()) {
            g.text(font, "暂无可替换生物列表（请在游戏环境打开）", x + 10, y + 16, COL_FAINT, false);
            return y + 40;
        }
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

                int resetW = 34;
                int chooseW = 46;
                int rx = x + w - 4 - resetW;
                int cx = rx - 6 - chooseW;
                int cy = y + 4;
                g.text(font, trimToWidth(current, Math.max(40, cx - (x + 110))), cx - Math.min(cx - (x + 110), font.width(current) + 8), y + 9, mod ? COL_ACCENT : COL_FAINT, false);
                g.fill(cx, cy, cx + chooseW, cy + 18, COL_RAISE);
                drawOutline(g, cx, cy, chooseW, 18, COL_LINE_2);
                g.text(font, "选择", cx + (chooseW - font.width("选择")) / 2, cy + 5, COL_TEXT, false);
                g.fill(rx, cy, rx + resetW, cy + 18, mod ? COL_ACCENT_DIM : 0x06FFFFFF);
                drawOutline(g, rx, cy, resetW, 18, mod ? COL_ACCENT_BORDER : COL_LINE);
                g.text(font, "重置", rx + (resetW - font.width("重置")) / 2, cy + 5, mod ? COL_ACCENT : COL_FAINT, false);
                addContentClick(cx, cy, chooseW, 18, () -> openMobPicker(target, current));
                if (mod) {
                    addContentClick(rx, cy, resetW, 18, () -> {
                        workingData.mobModelReplacements.remove(target.entityTypeId());
                        showToast("已重置「" + target.displayName().getString() + "」");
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
        g.fill(x, y, x + w, y + h, 0xFF10151C);
        drawOutline(g, x, y, w, h, COL_LINE_2);
        g.fill(x, y, x + w, y + 1, COL_ACCENT);

        g.fill(x + 8, y + 7, x + 36, y + 18, COL_ACCENT);
        g.text(font, "视角", x + 11, y + 9, COL_ACCENT_INK, false);
        g.text(font, "侧视预览", x + 40, y + 9, COL_TEXT, false);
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
            g.fill(cx, cy, cx + cw, cy + ch, 0xFF0A0F14);
            drawOutline(g, cx, cy, cw, ch, COL_LINE);

            // 网格
            for (int gx = cx + 18; gx < cx + cw; gx += 18) {
                g.fill(gx, cy + 1, gx + 1, cy + ch - 1, 0x0CFFFFFF);
            }
            for (int gy = cy + 18; gy < cy + ch; gy += 18) {
                g.fill(cx + 1, gy, cx + cw - 1, gy + 1, 0x0CFFFFFF);
            }
            // 坐标轴
            g.fill(cx + 12, cy + ch - 14, cx + cw - 10, cy + ch - 13, 0x26FFFFFF);
            g.fill(cx + 14, cy + 10, cx + 15, cy + ch - 12, 0x20FFFFFF);

            int headCx = cx + cw / 2 - 10;
            int headCy = cy + ch / 2 - 22;
            int bodyTop = headCy + 16;
            int bodyBot = cy + ch - 14;
            int cutMinY = cy + 8;
            int cutMaxY = Math.max(cutMinY, bodyBot - 2);
            int cutLineY = Math.clamp(bodyTop + 2 - (int) (cutOff * 16.0f), cutMinY, cutMaxY);

            // 头部框
            drawOutline(g, headCx - 13, headCy - 13, 26, 26, headFollow ? COL_WARN : 0x44FFFFFF);
            // 身体示意
            int visibleTop = fpModel ? (cutOn ? cutLineY : bodyTop) : bodyBot;
            if (visibleTop < bodyBot) {
                g.fill(headCx - 12, visibleTop, headCx + 12, bodyBot, 0x5582AFA5);
                drawOutline(g, headCx - 12, visibleTop, 24, bodyBot - visibleTop, 0x88D2EBE1);
            }
            // 颈部切割线
            if (cutOn) {
                for (int lx = cx + 18; lx < cx + cw - 18; lx += 8) {
                    g.fill(lx, cutLineY, Math.min(lx + 5, cx + cw - 18), cutLineY + 1, COL_ACCENT);
                }
                g.text(font, "切割", cx + 18, Math.max(cy + 3, cutLineY - 10), COL_ACCENT, false);
            }
            // 相机点与视锥体扇形线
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
                g.fill(px, Math.max(cy + 2, camY - spread), px + 2, Math.max(cy + 2, camY - spread) + 1, 0x66B6F24A);
                g.fill(px, Math.min(cy + ch - 2, camY + spread), px + 2, Math.min(cy + ch - 2, camY + spread) + 1, 0x66B6F24A);
            }
            g.fill(camX - 3, camY - 3, camX + 3, camY + 3, COL_ACCENT);
        }

        // 指标卡片
        int my = ch >= 36 ? (cy + ch + 8) : cy;
        int halfW = (cw - 6) / 2;
        if (my + 28 <= y + h - 4 && halfW > 12) {
            drawMetricCell(g, cx, my, halfW, "前后 Z", formatSigned(zOff), Math.abs(zOff) > 1e-4f);
            drawMetricCell(g, cx + halfW + 6, my, halfW, "上下 Y", formatSigned(yOff), Math.abs(yOff) > 1e-4f);
        }

        int sy = my + 34;
        if (sy + 10 <= y + h - 4) {
            g.text(font, "第一人称模型", cx, sy, COL_DIM, false);
            String fpState = fpModel ? "显示" : "隐藏";
            g.text(font, fpState, cx + cw - font.width(fpState), sy, fpModel ? COL_ACCENT : COL_FAINT, false);
        }
        sy += 13;
        if (sy + 10 <= y + h - 4) {
            g.text(font, "头部跟随", cx, sy, COL_DIM, false);
            String hfState = headFollow ? "倾斜风险" : "稳定锁定";
            g.text(font, hfState, cx + cw - font.width(hfState), sy, headFollow ? COL_WARN : COL_FAINT, false);
        }
        sy += 13;
        if (sy + 10 <= y + h - 4) {
            g.text(font, "颈部切割", cx, sy, COL_DIM, false);
            String cutState = cutOn ? "手动" : "自动";
            g.text(font, cutState, cx + cw - font.width(cutState), sy, cutOn ? COL_ACCENT : COL_FAINT, false);
        }
    }

    private void drawMetricCell(GuiGraphicsExtractor g, int x, int y, int w, String key, String val, boolean mod) {
        g.fill(x, y, x + w, y + 28, mod ? COL_ACCENT_DIM : 0x08FFFFFF);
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
        g.text(font, "已修改", sx, sy, COL_FAINT, false);
        String num = String.valueOf(modCount);
        g.text(font, num, sx + font.width("已修改") + 5, sy, COL_ACCENT, false);
        g.text(font, "项", sx + font.width("已修改") + font.width(num) + 10, sy, COL_FAINT, false);

        if (modCount > 0) {
            String resetAll = resetArmed ? "确认重置全部？" : "全部重置";
            int rx = sx + font.width("已修改") + font.width(num) + 32;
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
                showToast("已全部恢复默认值");
            });
        } else {
            resetArmed = false;
        }

        int doneW = 78;
        int cancelW = 54;
        int doneX = shellX + shellW - 14 - doneW;
        int cancelX = doneX - 8 - cancelW;
        int by = barY + 8;

        boolean cancelHover = inRect(mouseX, mouseY, cancelX, by, cancelW, 22);
        g.fill(cancelX, by, cancelX + cancelW, by + 22, cancelHover ? COL_RAISE_HOVER : COL_RAISE);
        g.text(font, "取消", cancelX + (cancelW - font.width("取消")) / 2, by + 7, COL_TEXT, false);
        addClick(cancelX, by, cancelW, 22, this::onClose);

        boolean doneHover = inRect(mouseX, mouseY, doneX, by, doneW, 22);
        g.fill(doneX, by, doneX + doneW, by + 22, doneHover ? 0xFFC5FF5E : COL_ACCENT);
        g.text(font, "完成并退出", doneX + (doneW - font.width("完成并退出")) / 2, by + 7, COL_ACCENT_INK, false);
        addClick(doneX, by, doneW, 22, this::saveAndClose);
    }

    private void drawToast(GuiGraphicsExtractor g, String text) {
        int tw = font.width(text) + 22;
        int tx = (width - tw) / 2;
        int ty = shellY + shellH - BAR_H - 28;
        g.fill(tx, ty, tx + tw, ty + 20, 0xF01B2129);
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
        int ix0 = Math.max(x, clipX);
        int iy0 = Math.max(y, clipY);
        int ix1 = Math.min(x + w, clipX + clipW);
        int iy1 = Math.min(y + h, clipY + clipH);
        if (ix1 > ix0 && iy1 > iy0) {
            clickZones.add(new ClickZone(ix0, iy0, ix1 - ix0, iy1 - iy0, action));
        }
    }

    private void addContentClick(int x, int y, int w, int h, Runnable action) {
        addClippedClick(x, y, w, h, contentX, contentY, contentW, contentH, action);
    }

    private void addContentSlider(int x, int y, int w, int h, SettingItem item) {
        int ix0 = Math.max(x, contentX);
        int iy0 = Math.max(y, contentY);
        int ix1 = Math.min(x + w, contentX + contentW);
        int iy1 = Math.min(y + h, contentY + contentH);
        if (ix1 > ix0 && iy1 > iy0) {
            sliderZones.add(new SliderZone(x, iy0, w, iy1 - iy0, item));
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
        g.fill(tx, ty, tx + boxW, ty + boxH, 0xF510151C);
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
        String raw = editingBuffer.trim();
        editingItem = null;
        editingBuffer = "";
        if (raw.isEmpty() || "-".equals(raw) || ".".equals(raw) || "-.".equals(raw)) {
            return;
        }
        try {
            double parsed = Double.parseDouble(raw);
            if (!Double.isFinite(parsed)) {
                if (showFeedback) {
                    showToast("数值无效，已取消");
                }
                return;
            }
            double clamped = Math.clamp(parsed, item.min, item.max);
            item.set(workingData, clamped);
            if (showFeedback && Math.abs(clamped - parsed) > 1e-6) {
                showToast("已钳制到范围 [" + item.formatNumberInput(item.min) + ", " + item.formatNumberInput(item.max) + "]");
            }
        } catch (NumberFormatException ignored) {
            if (showFeedback) {
                showToast("数值格式无效，已取消");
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

    private static String formatSigned(float v) {
        return (v >= 0.0f ? "+" : "−") + String.format(Locale.ROOT, "%.3f", Math.abs(v));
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

    private static void drawCornerBrackets(GuiGraphicsExtractor g, int x, int y, int w, int h, int len, int color) {
        g.fill(x - 1, y - 1, x - 1 + len, y, color);
        g.fill(x - 1, y - 1, x, y - 1 + len, color);
        g.fill(x + w - len + 1, y - 1, x + w + 1, y, color);
        g.fill(x + w, y - 1, x + w + 1, y - 1 + len, color);
        g.fill(x - 1, y + h, x - 1 + len, y + h + 1, color);
        g.fill(x - 1, y + h - len + 1, x, y + h + 1, color);
        g.fill(x + w - len + 1, y + h, x + w + 1, y + h + 1, color);
        g.fill(x + w, y + h - len + 1, x + w + 1, y + h + 1, color);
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
            for (SliderZone sz : sliderZones) {
                if (sz.contains(mx, my)) {
                    commitNumberEdit(false);
                    activeSlider = sz;
                    sz.apply(mx, workingData);
                    return true;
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
