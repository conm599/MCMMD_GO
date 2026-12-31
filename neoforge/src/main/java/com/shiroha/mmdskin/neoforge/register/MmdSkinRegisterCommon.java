// 负责 NeoForge 侧网络 Payload 注册与玩家退出清理。
package com.shiroha.mmdskin.neoforge.register;

import com.shiroha.mmdskin.MmdSkin;
import com.shiroha.mmdskin.config.PathConstants;
import com.shiroha.mmdskin.neoforge.network.MmdSkinPayload;
import com.shiroha.mmdskin.neoforge.stage.NeoForgeStageSessionRegistry;
import com.shiroha.mmdskin.ui.network.NetworkOpCode;
import com.shiroha.mmdskin.ui.network.ServerModelRegistry;

import java.util.UUID;

import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.event.entity.player.PlayerEvent;
import net.neoforged.neoforge.network.PacketDistributor;
import net.neoforged.neoforge.network.event.RegisterPayloadHandlersEvent;
import net.neoforged.neoforge.network.handling.IPayloadContext;
import net.neoforged.neoforge.network.registration.PayloadRegistrar;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

/**
 * NeoForge 网络注册
 *
 * <p>26.3 适配：NeoForge 1.21.4 起使用新的 Payload 系统；
 * 26.3 里 {@code EventBusSubscriber} 不再区分 MOD / GAME 两条总线
 * （事件自己实现 {@code IModBusEvent} 就走 mod 总线），
 * 所以这里统一用 {@code NeoForge.EVENT_BUS.addListener} 显式注册游戏侧事件。
 */
public class MmdSkinRegisterCommon {
    private static final Logger logger = LogManager.getLogger();

    public static void register() {
        // 玩家退出：清理模型登记表与舞台会话
        NeoForge.EVENT_BUS.addListener(MmdSkinRegisterCommon::onPlayerLoggedOut);
    }

    public static void onRegisterPayloadHandlers(RegisterPayloadHandlersEvent event) {
        PayloadRegistrar registrar = event.registrar(MmdSkin.MOD_ID);
        registrar.playBidirectional(
            MmdSkinPayload.TYPE,
            MmdSkinPayload.CODEC,
            MmdSkinRegisterCommon::handleServerPayload,
            MmdSkinRegisterCommon::handleClientPayload
        );
    }

    /**
     * 服务端收包：处理模型选择 / 全量模型请求 / 舞台消息，
     * 其余操作码广播给其他玩家。
     */
    private static void handleServerPayload(MmdSkinPayload payload, IPayloadContext context) {
        if (!(context.player() instanceof ServerPlayer player)) {
            return;
        }
        UUID realUUID = player.getUUID();
        if (!realUUID.equals(payload.playerUUID())) {
            logger.warn("UUID 不匹配，丢弃数据包: claimed={}, real={}", payload.playerUUID(), realUUID);
            return;
        }

        int opCode = payload.opCode();

        if (opCode == NetworkOpCode.MODEL_SELECT) {
            String modelName = payload.stringArg();
            if (modelName != null && !modelName.isEmpty()
                    && (modelName.length() > 256 || !PathConstants.isSafeModelPath(modelName))) {
                logger.warn("拒绝非法模型路径同步: player={}, model={}", realUUID, modelName);
                return;
            }
            context.enqueueWork(() -> {
                if (!player.hasDisconnected()) {
                    ServerModelRegistry.updateModel(realUUID, modelName);
                }
            });
        }

        if (opCode == NetworkOpCode.REQUEST_ALL_MODELS) {
            context.enqueueWork(() -> ServerModelRegistry.sendAllTo((modelOwnerUUID, modelName) -> {
                MmdSkinPayload reply = MmdSkinPayload.createString(NetworkOpCode.MODEL_SELECT, modelOwnerUUID, modelName);
                PacketDistributor.sendToPlayer(player, reply);
            }));
            return;
        }

        if (opCode == NetworkOpCode.STAGE_MULTI) {
            String stagePayload = payload.stringArg();
            if (stagePayload != null && !stagePayload.isEmpty()) {
                context.enqueueWork(() ->
                        NeoForgeStageSessionRegistry.getInstance().handlePacket(player.level().getServer(), player, stagePayload));
            }
            return;
        }

        // 当前所有中继操作码均不使用 binaryData，广播时强制清空以防止流量放大。
        MmdSkinPayload corrected = new MmdSkinPayload(
                opCode, realUUID, payload.intArg(), payload.entityId(), payload.stringArg(), new byte[0]);

        context.enqueueWork(() -> {
            MinecraftServer server = player.level().getServer();
            if (server == null) {
                return;
            }
            for (ServerPlayer serverPlayer : server.getPlayerList().getPlayers()) {
                if (!serverPlayer.equals(player) && !serverPlayer.hasDisconnected()) {
                    PacketDistributor.sendToPlayer(serverPlayer, corrected);
                }
            }
        });
    }

    private static void handleClientPayload(MmdSkinPayload payload, IPayloadContext context) {
        context.enqueueWork(() -> com.shiroha.mmdskin.neoforge.network.MmdSkinNetworkPack.handlePayload(payload));
    }

    private static void onPlayerLoggedOut(PlayerEvent.PlayerLoggedOutEvent event) {
        if (event.getEntity() instanceof ServerPlayer player && player.level().getServer() != null) {
            ServerModelRegistry.onPlayerLeave(player.getUUID());
            NeoForgeStageSessionRegistry.getInstance().onPlayerDisconnect(player.level().getServer(), player);
        }
    }
}
