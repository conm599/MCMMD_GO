/* 文件职责：绘制设置界面内容区的工具栏、分组标题、配置项行与生物替换列表，并通过小接口回调注册交互区。 */
package com.shiroha.mmdskin.ui.settings;

import com.shiroha.mmdskin.client.entity.MobReplacementTargets;
import com.shiroha.mmdskin.config.ConfigData;
import com.shiroha.mmdskin.config.UIConstants;
import com.shiroha.mmdskin.ui.chrome.TranslucentTrayChrome;
import com.shiroha.mmdskin.ui.settings.MmdSettingsScreenBase.MobTarget;
import com.shiroha.mmdskin.ui.settings.SettingsSchema.EnumOption;
import com.shiroha.mmdskin.ui.settings.SettingsSchema.ItemType;
import com.shiroha.mmdskin.ui.settings.SettingsSchema.SettingItem;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphicsExtractor;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

final class SettingsRowRenderer {
    private static final int COL_LINE = 0x1EFFFFFF;
    private static final int COL_LINE_2 = 0x36DCE8F5;
    private static final int COL_RAISE = 0x28FFFFFF;
    private static final int COL_TEXT = TranslucentTrayChrome.TITLE_TEXT;
    private static final int COL_DIM = TranslucentTrayChrome.SUBTITLE_TEXT;
    private static final int COL_FAINT = TranslucentTrayChrome.MUTED_TEXT;
    private static final int COL_ACCENT = 0xFF7BB8E6;
    private static final int COL_ACCENT_DIM = 0x2E60A0D0;
    private static final int COL_ACCENT_DIM_HOVER = 0x487BB8E6;
    private static final int COL_ACCENT_BORDER = 0x80A8D8FF;
    private static final int COL_ACCENT_INK = 0xFF0C1722;
    private static final int COL_WARN = 0xFFE8BA6A;
    private static final int COL_WARN_BG = 0x1BE8BA6A;
    private static final int COL_WARN_BG_HOT = 0x2EE8BA6A;
    private static final int COL_WARN_BORDER = 0x66E8BA6A;
    private static final int COL_EXP = 0xFF9CD4F0;
    private static final int COL_EXP_BG = 0x209CD4F0;
    private static final int COL_TRACK_BG = 0x32DCE8F5;
    private static final int COL_SEG_OFF = 0x24DCE8F5;

    interface Host {
        void addContentClick(int x, int y, int w, int h, Runnable action);

        void addContentSlider(int hitX, int hitY, int hitW, int hitH, int trackX, int trackW, SettingItem item);

        void maybeRecordTooltip(String fullText, int maxW, int x, int y, int h,
                                int mouseX, int mouseY, boolean insideContent);

        void showToast(String text);

        void toggleOnlyModified();

        void refreshSearchBoxHint();

        void openMobPicker(MobTarget target, String currentValue);

        void selectMobCategory(String categoryKey);

        void toggleShowModdedMobs();
    }

    private SettingsRowRenderer() {
    }

    static int drawToolbar(GuiGraphicsExtractor g, Font font, Host host,
                           int x, int y, int w, int contentY, int contentH,
                           int mouseX, int mouseY, boolean onlyModified, String note) {
        String chipLabel = ui("only_modified", "仅看已修改");
        int chipW = font.width(chipLabel) + 14;
        int cy = y + 4;
        boolean hover = inRect(mouseX, mouseY, x, cy, chipW, 18) && mouseY >= contentY && mouseY < contentY + contentH;
        g.fill(x, cy, x + chipW, cy + 18, onlyModified ? COL_ACCENT : (hover ? 0x28FFFFFF : 0x12FFFFFF));
        drawOutline(g, x, cy, chipW, 18, onlyModified ? COL_ACCENT_BORDER : COL_LINE_2);
        g.text(font, chipLabel, x + 7, cy + 5, onlyModified ? COL_ACCENT_INK : COL_DIM, false);
        host.addContentClick(x, cy, chipW, 18, host::toggleOnlyModified);
        g.text(font, trimToWidth(font, note, w - chipW - 14), x + chipW + 10, cy + 5, COL_FAINT, false);
        return cy + 24;
    }

    static int drawSectionHeader(GuiGraphicsExtractor g, Font font, Host host,
                                 int x, int y, int w, int number,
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
                host.addContentClick(rx - 2, hy - 2, rw + 4, 14, rightAction);
            }
            rx -= 8;
        }
        int lineStart = tx + font.width(title) + 8;
        if (rx > lineStart + 6) {
            g.fill(lineStart, hy + 4, rx, hy + 5, COL_LINE_2);
        }
        return hy + 16;
    }

    static int drawSettingRow(GuiGraphicsExtractor g, Font font, Host host,
                              ConfigData workingData, SettingsNumberEditor numberEditor,
                              int x, int y, int w, int contentY, int contentH,
                              SettingItem item, int mouseX, int mouseY, boolean simple) {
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
            g.text(font, trimToWidth(font, itemHint, hintMaxW), lx, curTextY, COL_FAINT, false);
            host.maybeRecordTooltip(itemHint, hintMaxW, lx, curTextY, 10, mouseX, mouseY, true);
            curTextY += 11;
        }
        if (hasWarn) {
            boolean hot = item.type == ItemType.BOOL && Boolean.TRUE.equals(item.get(workingData));
            int ww = Math.max(120, w - 190);
            String warnText = SettingsI18n.format("mmdskin.settings.ui.warn_prefix", "注意: %s", itemWarn);
            g.fill(lx, curTextY, lx + ww, curTextY + 18, hot ? COL_WARN_BG_HOT : COL_WARN_BG);
            drawOutline(g, lx, curTextY, ww, 18, hot ? COL_WARN : COL_WARN_BORDER);
            g.text(font, trimToWidth(font, warnText, ww - 10), lx + 5, curTextY + 5, hot ? COL_WARN : 0xFFD8C49E, false);
            host.maybeRecordTooltip(warnText, ww - 10, lx, curTextY, 18, mouseX, mouseY, true);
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
            host.addContentClick(rx, cy, resetW, 18, () -> {
                numberEditor.cancel();
                item.set(workingData, item.defaultValue);
                host.showToast(SettingsI18n.format("mmdskin.settings.ui.toast_item_reset", "「%s」已恢复默认值", itemLabel));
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
                host.addContentClick(sx, cy, bw, 18, () -> item.set(workingData, Boolean.TRUE));
                host.addContentClick(sx + bw, cy, bw, 18, () -> item.set(workingData, Boolean.FALSE));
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
                    host.addContentClick(ox, cy, widths[i], 18, () -> {
                        if ("lodPreset".equals(item.key)) {
                            numberEditor.cancel();
                        }
                        item.set(workingData, nextVal);
                        if ("simpleTextMode".equals(item.key)) {
                            host.refreshSearchBoxHint();
                            host.showToast(workingData.simpleTextMode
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
            boolean editing = numberEditor.isEditing(item);
            String valStr = editing ? numberEditor.displayBufferWithCaret() : item.formatNumberInput(val);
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
                host.addContentClick(fx, cy, stepBtnW, 18, () -> {
                    numberEditor.commit(workingData, false, host::showToast);
                    numberEditor.nudge(workingData, item, -1);
                });
                host.addContentClick(fx + stepBtnW, cy, valW, 18, () -> numberEditor.beginEdit(item, val, workingData));
                host.addContentClick(fx + stepBtnW + valW, cy, stepBtnW, 18, () -> {
                    numberEditor.commit(workingData, false, host::showToast);
                    numberEditor.nudge(workingData, item, 1);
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
                    host.addContentSlider(tx - 4, cy, trackW + 8, 18, tx, trackW, item);
                }
            }
        }

        return y + rowH;
    }

    static int drawMobReplacementList(GuiGraphicsExtractor g, Font font, Host host,
                                      ConfigData workingData, List<MobTarget> targets,
                                      String query, boolean onlyModified,
                                      String activeCategory, boolean showModdedMobs,
                                      int x, int y, int w, int contentY, int contentH,
                                      int mouseX, int mouseY) {
        if (targets.isEmpty()) {
            g.text(font, ui("mob_empty", "暂无可替换生物列表（请在游戏环境打开）"), x + 10, y + 16, COL_FAINT, false);
            return y + 40;
        }
        int moddedCount = 0;
        Set<String> presentCategories = new LinkedHashSet<>();
        for (MobTarget target : targets) {
            if (!target.vanilla()) {
                moddedCount++;
            }
            if (target.vanilla() || showModdedMobs || isMobModified(workingData, target)) {
                presentCategories.add(target.categoryKey());
            }
        }
        // 分类筛选胶囊栏（动态根据实际存在的分类生成，零硬编码）
        y = drawMobFilterChips(g, font, host, presentCategories, moddedCount,
                activeCategory, showModdedMobs, x, y, w, contentY, contentH, mouseX, mouseY);

        String qLower = query == null ? "" : query.trim().toLowerCase(Locale.ROOT);
        List<MobTarget> pinned = new ArrayList<>();
        Map<String, List<MobTarget>> grouped = new LinkedHashMap<>();
        for (String cat : MobReplacementTargets.CATEGORY_ORDER) {
            grouped.put(cat, new ArrayList<>());
        }
        int visibleCount = 0;
        for (MobTarget target : targets) {
            boolean modified = isMobModified(workingData, target);
            if (!target.vanilla() && !showModdedMobs && !modified) {
                continue;
            }
            if (onlyModified && !modified) {
                continue;
            }
            if (!MobReplacementTargets.CATEGORY_ALL.equals(activeCategory)
                    && !target.categoryKey().equals(activeCategory)) {
                continue;
            }
            String current = workingData.mobModelReplacements.getOrDefault(target.entityTypeId(), UIConstants.DEFAULT_MODEL_NAME);
            if (!qLower.isEmpty() && !MobReplacementTargets.matchesSearch(
                    qLower, target.entityTypeId(), target.displayName().getString(),
                    modified ? current : "", target.tagIds())) {
                continue;
            }
            visibleCount++;
            if (modified) {
                pinned.add(target);
            } else {
                grouped.computeIfAbsent(target.categoryKey(), k -> new ArrayList<>()).add(target);
            }
        }
        if (visibleCount == 0) {
            String emptyTitle = ui("mob_filter_empty", "没有匹配的生物");
            String emptyHint = ui("mob_filter_empty_hint", "换个关键词、切换分类，或打开「含模组」。");
            g.text(font, emptyTitle, x + (w - font.width(emptyTitle)) / 2, y + 28, COL_DIM, false);
            g.text(font, emptyHint, x + (w - font.width(emptyHint)) / 2, y + 44, COL_FAINT, false);
            return y + 72;
        }
        int sectionNo = 1;
        if (!pinned.isEmpty()) {
            String countText = SettingsI18n.format("mmdskin.settings.ui.item_count", "%d 项", pinned.size());
            y = drawSectionHeader(g, font, host, x, y, w, sectionNo++,
                    ui("mob_group_replaced", "已替换"), countText, null);
            y = drawMobRowsOnly(g, font, host, workingData, pinned, qLower, x, y, w, contentY, contentH);
        }
        for (Map.Entry<String, List<MobTarget>> entry : grouped.entrySet()) {
            List<MobTarget> groupTargets = entry.getValue();
            if (groupTargets.isEmpty()) {
                continue;
            }
            String countText = SettingsI18n.format("mmdskin.settings.ui.item_count", "%d 项", groupTargets.size());
            y = drawSectionHeader(g, font, host, x, y, w, sectionNo++,
                    mobCategoryLabel(entry.getKey()), countText, null);
            y = drawMobRowsOnly(g, font, host, workingData, groupTargets, qLower, x, y, w, contentY, contentH);
        }
        return y;
    }

    static int drawMobRowsOnly(GuiGraphicsExtractor g, Font font, Host host,
                               ConfigData workingData, List<MobTarget> targets,
                               String queryLower, int x, int y, int w, int contentY, int contentH) {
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

                int resetW = Math.max(34, font.width(resetLabel) + 12);
                int chooseW = Math.max(46, font.width(chooseLabel) + 16);
                int rx = x + w - 4 - resetW;
                int cx = rx - 6 - chooseW;
                int cy = y + 4;

                String nameStr = target.displayName().getString();
                String matchedTag = MobReplacementTargets.findMatchedTag(queryLower, target.tagIds());
                String secondary = matchedTag != null
                        ? "#" + matchedTag
                        : (!target.vanilla() ? target.entityTypeId() : "");
                int currentMaxW = mod ? Math.min(110, Math.max(48, (cx - x) / 3)) : 60;
                String shownCurrent = trimToWidth(font, current, currentMaxW);
                int currentX = cx - font.width(shownCurrent) - 8;
                int nameMaxW = Math.max(48, currentX - (x + 12));
                String shownName = trimToWidth(font, nameStr, nameMaxW);
                g.text(font, shownName, x + 9, y + 9, COL_TEXT, false);
                if (!secondary.isEmpty()) {
                    int secX = x + 9 + font.width(shownName) + 6;
                    int secRoom = currentX - secX - 6;
                    if (secRoom >= 36) {
                        g.text(font, trimToWidth(font, secondary, secRoom), secX, y + 9,
                                matchedTag != null ? COL_ACCENT : COL_FAINT, false);
                    }
                }
                g.text(font, shownCurrent, currentX, y + 9, mod ? COL_ACCENT : COL_FAINT, false);

                g.fill(cx, cy, cx + chooseW, cy + 18, COL_RAISE);
                drawOutline(g, cx, cy, chooseW, 18, COL_LINE_2);
                g.text(font, chooseLabel, cx + (chooseW - font.width(chooseLabel)) / 2, cy + 5, COL_TEXT, false);
                g.fill(rx, cy, rx + resetW, cy + 18, mod ? COL_ACCENT_DIM : 0x0CFFFFFF);
                drawOutline(g, rx, cy, resetW, 18, mod ? COL_ACCENT_BORDER : COL_LINE);
                g.text(font, resetLabel, rx + (resetW - font.width(resetLabel)) / 2, cy + 5, mod ? COL_ACCENT : COL_FAINT, false);
                host.addContentClick(cx, cy, chooseW, 18, () -> host.openMobPicker(target, current));
                if (mod) {
                    host.addContentClick(rx, cy, resetW, 18, () -> {
                        workingData.mobModelReplacements.remove(target.entityTypeId());
                        host.showToast(SettingsI18n.format("mmdskin.settings.ui.toast_mob_reset", "已重置「%s」", nameStr));
                    });
                }
            }
            y += rowH;
        }
        return y;
    }

    private static int drawMobFilterChips(GuiGraphicsExtractor g, Font font, Host host,
                                          Set<String> presentCategories, int moddedCount,
                                          String activeCategory, boolean showModdedMobs,
                                          int x, int y, int w, int contentY, int contentH,
                                          int mouseX, int mouseY) {
        int chipX = x;
        int chipY = y;
        int rowH = 20;
        List<String> keys = new ArrayList<>();
        keys.add(MobReplacementTargets.CATEGORY_ALL);
        for (String cat : MobReplacementTargets.CATEGORY_ORDER) {
            if (presentCategories.contains(cat)) {
                keys.add(cat);
            }
        }
        for (String key : keys) {
            String label = mobCategoryLabel(key);
            int cw = font.width(label) + 12;
            if (chipX > x && chipX + cw > x + w) {
                chipX = x;
                chipY += rowH;
            }
            boolean on = key.equals(activeCategory);
            boolean hover = inRect(mouseX, mouseY, chipX, chipY, cw, 16) && mouseY >= contentY && mouseY < contentH + contentY;
            g.fill(chipX, chipY, chipX + cw, chipY + 16, on ? COL_ACCENT : (hover ? 0x28FFFFFF : 0x12FFFFFF));
            drawOutline(g, chipX, chipY, cw, 16, on ? COL_ACCENT_BORDER : COL_LINE);
            g.text(font, label, chipX + 6, chipY + 4, on ? COL_ACCENT_INK : COL_DIM, false);
            String chosen = key;
            host.addContentClick(chipX, chipY, cw, 16, () -> host.selectMobCategory(chosen));
            chipX += cw + 4;
        }
        if (moddedCount > 0) {
            String modLabel = SettingsI18n.format("mmdskin.settings.ui.mob_toggle_modded", "含模组 (%d)", moddedCount);
            int cw = font.width(modLabel) + 12;
            if (chipX > x && chipX + cw > x + w) {
                chipX = x;
                chipY += rowH;
            }
            boolean hover = inRect(mouseX, mouseY, chipX, chipY, cw, 16) && mouseY >= contentY && mouseY < contentH + contentY;
            g.fill(chipX, chipY, chipX + cw, chipY + 16, showModdedMobs ? COL_ACCENT_DIM_HOVER : (hover ? 0x28FFFFFF : 0x12FFFFFF));
            drawOutline(g, chipX, chipY, cw, 16, showModdedMobs ? COL_ACCENT_BORDER : COL_LINE);
            g.text(font, modLabel, chipX + 6, chipY + 4, showModdedMobs ? COL_ACCENT : COL_FAINT, false);
            host.addContentClick(chipX, chipY, cw, 16, host::toggleShowModdedMobs);
        }
        return chipY + rowH + 2;
    }

    private static boolean isMobModified(ConfigData data, MobTarget target) {
        String current = data.mobModelReplacements.getOrDefault(target.entityTypeId(), UIConstants.DEFAULT_MODEL_NAME);
        return !UIConstants.DEFAULT_MODEL_NAME.equals(current);
    }

    private static String mobCategoryLabel(String categoryKey) {
        return switch (MobReplacementTargets.normalizeCategoryKey(categoryKey)) {
            case MobReplacementTargets.CATEGORY_MONSTER -> ui("mob_cat_monster", "敌对");
            case MobReplacementTargets.CATEGORY_CREATURE -> ui("mob_cat_creature", "友好");
            case MobReplacementTargets.CATEGORY_AQUATIC -> ui("mob_cat_aquatic", "水生");
            case MobReplacementTargets.CATEGORY_AMBIENT -> ui("mob_cat_ambient", "环境");
            case MobReplacementTargets.CATEGORY_MISC -> ui("mob_cat_misc", "功能/傀儡");
            default -> ui("mob_cat_all", "全部");
        };
    }

    private static String ui(String key, String fallback) {
        return SettingsI18n.resolve("mmdskin.settings.ui." + key, fallback);
    }

    private static String trimToWidth(Font font, String text, int maxW) {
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
