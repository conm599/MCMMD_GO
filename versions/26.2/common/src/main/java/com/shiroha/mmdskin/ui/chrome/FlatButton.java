/* 文件职责：提供与深色半透明面板一致的扁平化 Button 实现，替代原版石质按钮渲染。 */
package com.shiroha.mmdskin.ui.chrome;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Button;
import net.minecraft.network.chat.Component;

public class FlatButton extends Button {
    public enum Style {
        DEFAULT,
        PRIMARY,
        TAB,
        NAV_TAB
    }

    private final Style style;
    private final boolean selected;

    public FlatButton(int x, int y, int width, int height, Component message, OnPress onPress,
                      Style style, boolean selected) {
        super(x, y, width, height, message, onPress, DEFAULT_NARRATION);
        this.style = style;
        this.selected = selected;
    }

    public static FlatButton of(int x, int y, int width, int height, Component message, OnPress onPress) {
        return new FlatButton(x, y, width, height, message, onPress, Style.DEFAULT, false);
    }

    public static FlatButton primary(int x, int y, int width, int height, Component message, OnPress onPress) {
        return new FlatButton(x, y, width, height, message, onPress, Style.PRIMARY, false);
    }

    public static FlatButton tab(int x, int y, int width, int height, Component message,
                                 boolean selected, OnPress onPress) {
        return new FlatButton(x, y, width, height, message, onPress, Style.TAB, selected);
    }

    public static FlatButton navTab(int x, int y, int width, int height, Component message,
                                    boolean selected, OnPress onPress) {
        return new FlatButton(x, y, width, height, message, onPress, Style.NAV_TAB, selected);
    }

    @Override
    protected void extractContents(GuiGraphicsExtractor g, int mouseX, int mouseY, float partialTick) {
        int x = this.getX();
        int y = this.getY();
        int w = this.getWidth();
        int h = this.getHeight();
        boolean hovered = this.active && this.isHoveredOrFocused();

        int bg;
        int textColor;

        if (!this.active) {
            bg = 0x55182029;
            textColor = TranslucentTrayChrome.MUTED_TEXT;
        } else if (style == Style.PRIMARY) {
            bg = hovered ? 0xEE4A96CF : 0xCC377CB2;
            textColor = 0xFFFFFFFF;
        } else if (style == Style.TAB || style == Style.NAV_TAB) {
            if (selected) {
                bg = hovered ? 0xCC3B6C94 : 0xB32F5A7D;
                textColor = 0xFFFFFFFF;
            } else {
                bg = hovered ? 0xB8323F4E : 0x99232C37;
                textColor = hovered ? TranslucentTrayChrome.TITLE_TEXT : TranslucentTrayChrome.SUBTITLE_TEXT;
            }
        } else {
            bg = hovered ? 0xCC364556 : 0xAA26303C;
            textColor = TranslucentTrayChrome.TITLE_TEXT;
        }

        g.fill(x, y, x + w, y + h, bg);

        if (this.active && selected) {
            if (style == Style.TAB) {
                g.fill(x, y + h - 2, x + w, y + h, 0xFF7BB8E6);
            } else if (style == Style.NAV_TAB) {
                g.fill(x, y, x + 2, y + h, 0xFF7BB8E6);
            }
        }

        Font font = Minecraft.getInstance().font;
        String raw = this.getMessage().getString();
        int maxTextW = Math.max(8, w - 8);
        String label = font.width(raw) > maxTextW ? font.plainSubstrByWidth(raw, Math.max(0, maxTextW - 6)) + "…" : raw;
        int ty = y + (h - font.lineHeight) / 2 + 1;
        if (style == Style.NAV_TAB) {
            g.text(font, label, x + 7, ty, textColor, false);
        } else {
            g.centeredText(font, label, x + w / 2, ty, textColor);
        }
    }
}
