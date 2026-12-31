/* 文件职责：进游戏时向聊天框发送可点击的说明书链接，并拦截客户端 /mmdguide 指令。 */
package com.shiroha.mmdskin.ui.guide;

import net.minecraft.ChatFormatting;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.network.chat.ClickEvent;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.HoverEvent;
import net.minecraft.network.chat.MutableComponent;

public final class GuideChatWelcome {
    private GuideChatWelcome() {
    }

    public static void sendWelcome(LocalPlayer player) {
        if (player == null) {
            return;
        }
        MutableComponent link = Component.translatable("gui.mmdskin.guide.chat.link")
                .withStyle(style -> style
                        .withColor(ChatFormatting.AQUA)
                        .withUnderlined(true)
                        .withClickEvent(new ClickEvent.RunCommand("/mmdguide"))
                        .withHoverEvent(new HoverEvent.ShowText(
                                Component.translatable("gui.mmdskin.guide.chat.hover"))));

        MutableComponent message = Component.empty()
                .append(Component.literal("[MMD GO] ").withStyle(ChatFormatting.AQUA))
                .append(Component.translatable("gui.mmdskin.guide.chat.prefix").withStyle(ChatFormatting.GRAY))
                .append(link)
                .append(Component.translatable("gui.mmdskin.guide.chat.suffix").withStyle(ChatFormatting.DARK_GRAY));

        player.sendSystemMessage(message);
    }

    /** 在客户端拦截 /mmdguide 指令直接打开说明书，不向服务器发送任何数据包。 */
    public static boolean tryHandleClientCommand(String rawCommand) {
        String sectionId = GuideContent.parseGuideCommand(rawCommand);
        if (sectionId == null) {
            return false;
        }
        Minecraft mc = Minecraft.getInstance();
        if (mc != null) {
            mc.execute(() -> mc.gui.setScreen(new UserGuideScreen(mc.gui.screen(), sectionId)));
        }
        return true;
    }
}
