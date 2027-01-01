/* 文件职责：提供游戏内轻量说明书界面，支持分章阅读、实时关键词搜索与快捷打开模型/动作文件夹。 */
package com.shiroha.mmdskin.ui.guide;

import com.mojang.blaze3d.platform.InputConstants;
import com.shiroha.mmdskin.ui.chrome.TranslucentTrayChrome;
import com.shiroha.mmdskin.ui.settings.MmdSettingsScreen;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.input.CharacterEvent;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.client.input.MouseButtonEvent;
import net.minecraft.network.chat.Component;
import net.minecraft.util.FormattedCharSequence;

import java.util.List;

public class UserGuideScreen extends Screen {
    private static final int COL_BACKDROP = 0x7A0B1016;
    private static final int COL_SHELL_BG = 0xE6141A22;
    private static final int COL_SHELL_INNER = 0x26FFFFFF;
    private static final int COL_LINE = 0x24FFFFFF;
    private static final int COL_LINE_2 = 0x40DCE8F5;
    private static final int COL_TOP_HIGHLIGHT = 0x807BB8E6;
    private static final int COL_ACCENT = 0xFF7BB8E6;
    private static final int COL_ACCENT_DIM = 0x3360A0D0;
    private static final int COL_TEXT = TranslucentTrayChrome.TITLE_TEXT;
    private static final int COL_BODY = TranslucentTrayChrome.BODY_TEXT;
    private static final int COL_DIM = TranslucentTrayChrome.SUBTITLE_TEXT;
    private static final int COL_FAINT = TranslucentTrayChrome.MUTED_TEXT;
    private static final int COL_CARD = 0x1AFFFFFF;
    private static final int COL_HOVER = 0x28FFFFFF;

    private static final int TOP_H = 44;
    private static final int BAR_H = 34;
    private static final int NAV_W = 128;

    private final Screen parentScreen;
    private GuideContent.Section activeSection;
    private EditBox searchBox;
    private String query = "";
    private boolean ignoreNextSlashChar = false;
    private double scrollY = 0.0;
    private double maxScrollY = 0.0;

    private int shellX, shellY, shellW, shellH;
    private int navX, navY, navH;
    private int contentX, contentY, contentW, contentH;
    private String toastText = null;
    private long toastUntilMs = 0L;

    public UserGuideScreen(Screen parentScreen, String initialSectionId) {
        super(Component.translatable("gui.mmdskin.guide.title"));
        this.parentScreen = parentScreen;
        this.activeSection = GuideContent.findSection(initialSectionId);
    }

    @Override
    protected void init() {
        super.init();
        computeLayout();

        int searchW = Math.min(180, Math.max(100, shellW / 3));
        int searchX = shellX + shellW - 14 - searchW;
        int searchY = shellY + 12;
        searchBox = new EditBox(this.font, searchX, searchY, searchW, 20,
                Component.translatable("gui.mmdskin.guide.search"));
        searchBox.setHint(Component.translatable("gui.mmdskin.guide.search_hint").withColor(COL_FAINT));
        searchBox.setMaxLength(64);
        searchBox.setValue(query);
        searchBox.setResponder(q -> {
            if (!q.equals(query)) {
                query = q;
                scrollY = 0.0;
            }
        });
        this.addRenderableWidget(searchBox);

        int barBtnY = shellY + shellH - BAR_H + 7;
        int openModelW = Math.max(92, this.font.width(tr("gui.mmdskin.guide.open_models", "打开模型文件夹")) + 16);
        int openAnimW = Math.max(88, this.font.width(tr("gui.mmdskin.guide.open_anims", "打开动作文件夹")) + 16);
        int closeW = 54;
        int right = shellX + shellW - 12;

        this.addRenderableWidget(Button.builder(
                        Component.translatable("gui.mmdskin.guide.back"),
                        btn -> onClose())
                .bounds(right - closeW, barBtnY, closeW, 20).build());
        right -= closeW + 6;
        this.addRenderableWidget(Button.builder(
                        Component.translatable("gui.mmdskin.guide.open_anims"),
                        btn -> openDirWithToast(GuideDirectoryOpener.openAnimDir(),
                                tr("gui.mmdskin.guide.toast.opened_anims", "已打开动作目录"),
                                tr("gui.mmdskin.guide.toast.open_failed", "无法自动打开文件夹")))
                .bounds(right - openAnimW, barBtnY, openAnimW, 20).build());
        right -= openAnimW + 6;
        this.addRenderableWidget(Button.builder(
                        Component.translatable("gui.mmdskin.guide.open_models"),
                        btn -> openDirWithToast(GuideDirectoryOpener.openModelDir(),
                                tr("gui.mmdskin.guide.toast.opened_models", "已打开模型目录"),
                                tr("gui.mmdskin.guide.toast.open_failed", "无法自动打开文件夹")))
                .bounds(right - openModelW, barBtnY, openModelW, 20).build());
    }

    private void openDirWithToast(boolean ok, String okMsg, String failMsg) {
        toastText = ok ? okMsg : failMsg;
        toastUntilMs = System.currentTimeMillis() + 2600L;
    }

    private void computeLayout() {
        int margin = Math.max(8, Math.min(18, width / 45));
        shellW = Math.min(660, Math.max(320, width - margin * 2));
        shellH = Math.min(430, Math.max(220, height - margin * 2));
        shellX = (width - shellW) / 2;
        shellY = (height - shellH) / 2;

        navX = shellX + 10;
        navY = shellY + TOP_H + 6;
        navH = Math.max(60, shellH - TOP_H - BAR_H - 12);

        int actualNavW = Math.min(NAV_W, Math.max(90, shellW / 4));
        contentX = navX + actualNavW + 10;
        contentY = navY;
        contentW = Math.max(120, shellX + shellW - 12 - contentX);
        contentH = navH;
    }

    @Override
    public void extractRenderState(GuiGraphicsExtractor g, int mouseX, int mouseY, float partialTick) {
        computeLayout();
        int actualNavW = Math.min(NAV_W, Math.max(90, shellW / 4));

        g.fill(0, 0, width, height, COL_BACKDROP);
        g.fill(shellX, shellY, shellX + shellW, shellY + shellH, COL_SHELL_BG);
        g.fill(shellX + 1, shellY + 1, shellX + shellW - 1, shellY + 2, COL_SHELL_INNER);
        drawOutline(g, shellX, shellY, shellW, shellH, COL_LINE_2);
        g.fill(shellX + 1, shellY, shellX + shellW - 1, shellY + 1, COL_TOP_HIGHLIGHT);

        // 顶栏
        int mx = shellX + 14;
        g.fill(mx, shellY + 12, mx + 4, shellY + 32, COL_ACCENT);
        g.text(this.font, this.title, mx + 10, shellY + 13, COL_TEXT, false);
        g.text(this.font, Component.translatable("gui.mmdskin.guide.subtitle"),
                mx + 10, shellY + 24, COL_FAINT, false);
        g.fill(shellX + 10, shellY + TOP_H, shellX + shellW - 10, shellY + TOP_H + 1, COL_LINE);

        // 左侧章节导航
        drawNavigation(g, navX, navY, actualNavW, mouseX, mouseY);
        g.fill(navX + actualNavW + 4, navY, navX + actualNavW + 5, navY + navH, COL_LINE);

        // 右侧阅读区
        g.enableScissor(contentX, contentY, contentX + contentW, contentY + contentH);
        int drawnH = drawReadingArea(g, contentX, contentY - (int) Math.round(scrollY), contentW - 8);
        g.disableScissor();

        maxScrollY = Math.max(0.0, drawnH - contentH + 8);
        scrollY = Math.max(0.0, Math.min(maxScrollY, scrollY));
        if (maxScrollY > 0.5) {
            g.nextStratum();
            TranslucentTrayChrome.drawScrollbar(g, contentX + contentW - 4, contentY,
                    contentY + contentH, (int) Math.round(scrollY), (int) Math.round(maxScrollY));
        }

        // 底栏分隔线与路径提示
        int barY = shellY + shellH - BAR_H;
        g.fill(shellX + 10, barY, shellX + shellW - 10, barY + 1, COL_LINE);
        g.text(this.font, "3d-skin/EntityPlayer/", shellX + 14, barY + 13, COL_FAINT, false);

        super.extractRenderState(g, mouseX, mouseY, partialTick);

        if (toastText != null && System.currentTimeMillis() < toastUntilMs) {
            int tw = this.font.width(toastText) + 18;
            int tx = shellX + (shellW - tw) / 2;
            int ty = shellY + TOP_H + 10;
            g.nextStratum();
            g.fill(tx, ty, tx + tw, ty + 18, 0xEE182636);
            drawOutline(g, tx, ty, tw, 18, COL_ACCENT);
            g.text(this.font, toastText, tx + 9, ty + 5, COL_TEXT, false);
        }
    }

    @Override
    public void extractBackground(GuiGraphicsExtractor g, int mouseX, int mouseY, float partialTick) {
    }

    private void drawNavigation(GuiGraphicsExtractor g, int x, int y, int w, int mouseX, int mouseY) {
        boolean searching = !query.isBlank();
        List<GuideContent.Section> sections = GuideContent.sections();
        int step = navStep(sections.size());
        int itemH = Math.max(16, step - 3);
        int textYOffset = Math.max(4, (itemH - this.font.lineHeight) / 2 + 1);
        for (int i = 0; i < sections.size(); i++) {
            GuideContent.Section sec = sections.get(i);
            int sy = y + i * step;
            boolean active = !searching && sec.id().equals(activeSection.id());
            boolean hovered = inRect(mouseX, mouseY, x, sy, w, itemH);
            g.fill(x, sy, x + w, sy + itemH, active ? COL_ACCENT_DIM : (hovered ? COL_HOVER : 0x0AFFFFFF));
            if (active) {
                g.fill(x, sy, x + 2, sy + itemH, COL_ACCENT);
            }
            String label = tr(sec.titleKey(), sec.titleFallback());
            g.text(this.font, label, x + 8, sy + textYOffset, active ? COL_TEXT : COL_DIM, false);
        }
    }

    private int drawReadingArea(GuiGraphicsExtractor g, int x, int y, int w) {
        int curY = y + 2;
        if (!query.isBlank()) {
            List<GuideContent.SearchHit> hits = GuideContent.search(query, key -> tr(key, null));
            String head = tr("gui.mmdskin.guide.search_results", "搜索结果: %s 条").formatted(hits.size());
            g.text(this.font, head, x, curY, COL_ACCENT, false);
            curY += 16;
            if (hits.isEmpty()) {
                g.text(this.font, Component.translatable("gui.mmdskin.guide.search_empty"),
                        x, curY + 8, COL_DIM, false);
                return curY - y + 28;
            }
            for (GuideContent.SearchHit hit : hits) {
                curY += drawCard(g, x, curY, w, hit.sectionTitle(), hit.entryTitle(), hit.entryBody()) + 8;
            }
            return curY - y;
        }

        String secTitle = tr(activeSection.titleKey(), activeSection.titleFallback());
        String secSummary = tr(activeSection.summaryKey(), activeSection.summaryFallback());
        g.text(this.font, secTitle, x, curY, COL_TEXT, false);
        curY += 13;
        List<FormattedCharSequence> summaryLines = this.font.split(Component.literal(secSummary), Math.max(40, w));
        for (FormattedCharSequence line : summaryLines) {
            g.text(this.font, line, x, curY, COL_DIM, false);
            curY += 10;
        }
        curY += 6;

        for (GuideContent.Entry entry : activeSection.entries()) {
            String title = tr(entry.titleKey(), entry.titleFallback());
            String body = tr(entry.bodyKey(), entry.bodyFallback());
            curY += drawCard(g, x, curY, w, null, title, body) + 8;
        }
        return curY - y;
    }

    private int drawCard(GuiGraphicsExtractor g, int x, int y, int w,
                         String badge, String title, String body) {
        int innerW = Math.max(40, w - 18);
        List<FormattedCharSequence> lines = this.font.split(Component.literal(body), innerW);
        int cardH = 22 + lines.size() * 11 + 8;

        g.fill(x, y, x + w, y + cardH, COL_CARD);
        drawOutline(g, x, y, w, cardH, COL_LINE);
        g.fill(x, y, x + 2, y + cardH, COL_ACCENT);

        int tx = x + 9;
        if (badge != null && !badge.isBlank()) {
            int bw = this.font.width(badge) + 8;
            g.fill(tx, y + 6, tx + bw, y + 17, COL_ACCENT_DIM);
            g.text(this.font, badge, tx + 4, y + 8, COL_ACCENT, false);
            tx += bw + 6;
        }
        g.text(this.font, title, tx, y + 7, COL_TEXT, false);

        int ly = y + 22;
        for (FormattedCharSequence line : lines) {
            g.text(this.font, line, x + 9, ly, COL_BODY, false);
            ly += 11;
        }
        return cardH;
    }

    @Override
    public boolean mouseClicked(MouseButtonEvent event, boolean doubleClick) {
        if (event.button() == InputConstants.MOUSE_BUTTON_LEFT) {
            int actualNavW = Math.min(NAV_W, Math.max(90, shellW / 4));
            List<GuideContent.Section> sections = GuideContent.sections();
            int step = navStep(sections.size());
            int itemH = Math.max(16, step - 3);
            for (int i = 0; i < sections.size(); i++) {
                int sy = navY + i * step;
                if (inRect(event.x(), event.y(), navX, sy, actualNavW, itemH)) {
                    activeSection = sections.get(i);
                    query = "";
                    if (searchBox != null) {
                        searchBox.setValue("");
                    }
                    scrollY = 0.0;
                    return true;
                }
            }
        }
        return super.mouseClicked(event, doubleClick);
    }

    @Override
    public boolean mouseScrolled(double mouseX, double mouseY, double scrollX, double scrollY) {
        if (inRect(mouseX, mouseY, contentX, contentY, contentW, contentH) && maxScrollY > 0.0) {
            this.scrollY = Math.max(0.0, Math.min(maxScrollY, this.scrollY - scrollY * 24.0));
            return true;
        }
        return super.mouseScrolled(mouseX, mouseY, scrollX, scrollY);
    }

    @Override
    public boolean keyPressed(KeyEvent event) {
        if (event.isEscape()) {
            if (searchBox != null && searchBox.isFocused()) {
                searchBox.setFocused(false);
                return true;
            }
            if (!query.isEmpty()) {
                query = "";
                if (searchBox != null) {
                    searchBox.setValue("");
                }
                scrollY = 0.0;
                return true;
            }
            onClose();
            return true;
        }
        if (event.key() == InputConstants.KEY_SLASH && searchBox != null && !searchBox.isFocused()) {
            searchBox.setFocused(true);
            ignoreNextSlashChar = true;
            return true;
        }
        return super.keyPressed(event);
    }

    @Override
    public boolean charTyped(CharacterEvent event) {
        if (ignoreNextSlashChar && event.codepoint() == '/') {
            ignoreNextSlashChar = false;
            return true;
        }
        return super.charTyped(event);
    }

    @Override
    public void onClose() {
        Minecraft.getInstance().gui.setScreen(parentScreen);
    }

    @Override
    public boolean isPauseScreen() {
        return false;
    }

    private static String tr(String key, String fallback) {
        Component c = Component.translatable(key);
        String resolved = c.getString();
        if (resolved.equals(key)) {
            return fallback != null ? fallback : "";
        }
        return resolved;
    }

    private int navStep(int count) {
        if (count <= 0) {
            return 26;
        }
        return Math.min(26, Math.max(18, navH / count));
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
