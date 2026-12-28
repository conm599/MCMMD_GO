/* 文件职责：绘制设置界面右侧的第一人称侧视预览面板与关键数值指标格。 */
package com.shiroha.mmdskin.ui.settings;

import com.shiroha.mmdskin.config.ConfigData;
import com.shiroha.mmdskin.ui.chrome.TranslucentTrayChrome;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphicsExtractor;

final class SettingsPreviewPanel {
    private static final int COL_CARD_BG = 0x26FFFFFF;
    private static final int COL_LINE = 0x1EFFFFFF;
    private static final int COL_LINE_2 = 0x36DCE8F5;
    private static final int COL_TEXT = TranslucentTrayChrome.TITLE_TEXT;
    private static final int COL_DIM = TranslucentTrayChrome.SUBTITLE_TEXT;
    private static final int COL_FAINT = TranslucentTrayChrome.MUTED_TEXT;
    private static final int COL_ACCENT = 0xFF7BB8E6;
    private static final int COL_ACCENT_DIM = 0x2E60A0D0;
    private static final int COL_ACCENT_BORDER = 0x80A8D8FF;
    private static final int COL_ACCENT_INK = 0xFF0C1722;
    private static final int COL_WARN = 0xFFE8BA6A;
    private static final int COL_PREVIEW_BG = 0xAA0C1118;
    private static final int COL_PREVIEW_BODY_FILL = 0x448ABBD9;
    private static final int COL_PREVIEW_BODY_EDGE = 0x88CBE6F7;
    private static final int COL_PREVIEW_RAY = 0x5CA8D8FF;

    private SettingsPreviewPanel() {
    }

    static void draw(GuiGraphicsExtractor g, Font font, ConfigData workingData,
                     int x, int y, int w, int h) {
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
            drawMetricCell(g, font, cx, my, halfW, ui("preview_z", "前后 Z"),
                    MmdSettingsScreen.formatSigned(zOff), Math.abs(zOff) > 1e-4f);
            drawMetricCell(g, font, cx + halfW + 6, my, halfW, ui("preview_y", "上下 Y"),
                    MmdSettingsScreen.formatSigned(yOff), Math.abs(yOff) > 1e-4f);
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

    private static void drawMetricCell(GuiGraphicsExtractor g, Font font,
                                       int x, int y, int w, String key, String val, boolean mod) {
        g.fill(x, y, x + w, y + 28, mod ? COL_ACCENT_DIM : 0x10FFFFFF);
        drawOutline(g, x, y, w, 28, mod ? COL_ACCENT_BORDER : COL_LINE);
        g.text(font, key, x + 5, y + 4, COL_FAINT, false);
        g.text(font, val, x + 5, y + 15, COL_TEXT, false);
    }

    private static String ui(String key, String fallback) {
        return SettingsI18n.resolve("mmdskin.settings.ui." + key, fallback);
    }

    private static void drawOutline(GuiGraphicsExtractor g, int x, int y, int w, int h, int color) {
        g.fill(x, y, x + w, y + 1, color);
        g.fill(x, y + h - 1, x + w, y + h, color);
        g.fill(x, y, x + 1, y + h, color);
        g.fill(x + w - 1, y, x + w, y + h, color);
    }
}
