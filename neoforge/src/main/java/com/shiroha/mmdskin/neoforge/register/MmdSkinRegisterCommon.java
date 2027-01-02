// 负责 NeoForge 侧网络 Payload 注册与玩家退出清理。
package com.shiroha.mmdskin.neoforge.register;

import com.shiroha.mmdskin.MmdSkin;
import com.shiroha.mmdskin.config.PathConstants;
import com.shiroha.mmdskin.neoforge.network.MmdMpSyncPayload;
import com.shiroha.mmdskin.neoforge.network.MmdSkinPayload;
import com.shiroha.mmdskin.neoforge.stage.NeoForgeStageSessionRegistry;
import com.shiroha.mmdskin.player.sync.ViewpointSyncState;
import com.shiroha.mmdskin.player.sync.mp.MpStunResponder;
import com.shiroha.mmdskin.player.sync.mp.MpSyncClientManager;
import com.shiroha.mmdskin.player.sync.mp.MpSyncServerRegistry;
import com.shiroha.mmdskin.ui.network.NetworkOpCode;
import com.shiroha.mmdskin.ui.network.ServerModelRegistry;

import java.util.UUID;

import net.minecraft.core.Holder;
import net.minecraft.resources.Identifier;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.ai.attributes.Attribute;
import net.minecraft.world.entity.ai.attributes.AttributeInstance;
import net.minecraft.world.entity.ai.attributes.AttributeModifier;
import net.minecraft.world.entity.ai.attributes.Attributes;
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
    private static final MpSyncServerRegistry MP_SYNC_REGISTRY = new MpSyncServerRegistry();
    private static final MpStunResponder DEDICATED_STUN_RESPONDER = new MpStunResponder();
    private static final Identifier BLOCK_REACH_MODIFIER_ID =
            Identifier.fromNamespaceAndPath("mmdskin", "model_arm_block_reach");
    private static final Identifier ENTITY_REACH_MODIFIER_ID =
            Identifier.fromNamespaceAndPath("mmdskin", "model_arm_entity_reach");

    public static void register() {
        // 玩家退出：清理模型登记表与舞台会话
        NeoForge.EVENT_BUS.addListener(MmdSkinRegisterCommon::onPlayerLoggedOut);
        NeoForge.EVENT_BUS.addListener(
                (net.neoforged.neoforge.event.server.ServerStartedEvent e) -> {
                    if (e.getServer().isDedicatedServer()) {
                        int port = e.getServer().getPort();
                        if (port > 0 && DEDICATED_STUN_RESPONDER.start(port)) {
                            MP_SYNC_REGISTRY.setServerStunPort(DEDICATED_STUN_RESPONDER.boundPort());
                        } else {
                            MP_SYNC_REGISTRY.setServerStunPort(0);
                        }
                    }
                });
        NeoForge.EVENT_BUS.addListener(
                (net.neoforged.neoforge.event.server.ServerStoppingEvent e) -> {
                    DEDICATED_STUN_RESPONDER.close();
                    MP_SYNC_REGISTRY.clear();
                    ServerModelRegistry.clear();
                    com.shiroha.mmdskin.stage.server.application.StageServerSessionService.getInstance().clear();
                });
    }

    public static void onRegisterPayloadHandlers(RegisterPayloadHandlersEvent event) {
        PayloadRegistrar registrar = event.registrar(MmdSkin.MOD_ID).optional();
        registrar.playBidirectional(
            MmdSkinPayload.TYPE,
            MmdSkinPayload.CODEC,
            MmdSkinRegisterCommon::handleServerPayload,
            MmdSkinRegisterCommon::handleClientPayload
        );
        registrar.playBidirectional(
            MmdMpSyncPayload.TYPE,
            MmdMpSyncPayload.CODEC,
            MmdSkinRegisterCommon::handleServerMpSyncPayload,
            MmdSkinRegisterCommon::handleClientMpSyncPayload
        );
    }

    private static void handleServerMpSyncPayload(MmdMpSyncPayload payload, IPayloadContext context) {
        if (!(context.player() instanceof ServerPlayer sender)) {
            return;
        }
        UUID realUUID = sender.getUUID();
        byte[] data = payload.data();
        if (!realUUID.equals(payload.senderUUID()) || data == null || data.length == 0) {
            return;
        }
        context.enqueueWork(() -> {
            MinecraftServer server = sender.level().getServer();
            if (server == null || sender.hasDisconnected()) {
                return;
            }
            MP_SYNC_REGISTRY.handlePacket(
                    realUUID,
                    data,
                    System.currentTimeMillis(),
                    (a, b) -> {
                        ServerPlayer pa = server.getPlayerList().getPlayer(a);
                        ServerPlayer pb = server.getPlayerList().getPlayer(b);
                        double maxBlocks = Math.clamp(server.getPlayerList().getViewDistance(), 2, 32) * 16.0;
                        return pa != null && pb != null
                                && pa.level() == pb.level()
                                && pa.distanceToSqr(pb) <= maxBlocks * maxBlocks;
                    },
                    (targetId, fromId, bytes) -> {
                        ServerPlayer target = server.getPlayerList().getPlayer(targetId);
                        if (target != null && !target.hasDisconnected()) {
                            PacketDistributor.sendToPlayer(target, new MmdMpSyncPayload(fromId, bytes));
                        }
                    });
        });
    }

    private static void handleClientMpSyncPayload(MmdMpSyncPayload payload, IPayloadContext context) {
        context.enqueueWork(() -> MpSyncClientManager.getInstance()
                .handleIncoming(payload.senderUUID(), payload.data()));
    }

    /**
     * 服务端收包：处理模型选择 / 全量模型请求 / 视点同步 / 舞台消息，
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

        if (opCode == NetworkOpCode.VIEWPOINT_SYNC) {
            ViewpointSyncState.SyncSpec spec =
                    ViewpointSyncState.parseSyncPayload(payload.stringArg());
            if (spec != null) {
                context.enqueueWork(() -> {
                    if (player.hasDisconnected()) {
                        return;
                    }
                    MinecraftServer server = player.level().getServer();
                    boolean allowReachScaling = (server != null && server.isSingleplayer()) || player.canUseGameMasterBlocks();
                    ViewpointSyncState.SyncSpec appliedSpec = allowReachScaling || spec.reset()
                            ? spec
                            : new ViewpointSyncState.SyncSpec(false, spec.viewpointHeight(), 1.0F);
                    applyPlayerViewpointSync(player, appliedSpec);
                    String ackPayload = appliedSpec.reset()
                            ? ViewpointSyncState.RESET_PAYLOAD
                            : ViewpointSyncState.encodeSyncPayload(
                                    appliedSpec.viewpointHeight(), appliedSpec.reachMultiplier());
                    PacketDistributor.sendToPlayer(player,
                            MmdSkinPayload.createString(NetworkOpCode.VIEWPOINT_SYNC, realUUID, ackPayload));
                });
            }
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

        if (opCode == NetworkOpCode.DEBUG_SELF_KILL) {
            MinecraftServer server = player.level().getServer();
            if (server != null) {
                context.enqueueWork(() -> {
                    if (player.hasDisconnected() || !player.isAlive()) {
                        return;
                    }
                    if (!server.isSingleplayer() && !player.canUseGameMasterBlocks()) {
                        return;
                    }
                    if (player.level() instanceof ServerLevel serverLevel) {
                        player.kill(serverLevel);
                    }
                });
            }
            return;
        }

        if (!NetworkOpCode.isRelayBroadcastAllowed(opCode)) {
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
            MinecraftServer server = player.level().getServer();
            UUID playerId = player.getUUID();
            resetPlayerViewpointAttributes(player);
            ServerModelRegistry.onPlayerLeave(playerId);
            MP_SYNC_REGISTRY.onPlayerLeave(
                    playerId,
                    (targetId, fromId, bytes) -> {
                        ServerPlayer target = server.getPlayerList().getPlayer(targetId);
                        if (target != null && !target.hasDisconnected()) {
                            PacketDistributor.sendToPlayer(target, new MmdMpSyncPayload(fromId, bytes));
                        }
                    });
            NeoForgeStageSessionRegistry.getInstance().onPlayerDisconnect(server, player);
        }
    }

    private static void applyPlayerViewpointSync(ServerPlayer player, ViewpointSyncState.SyncSpec spec) {
        if (player == null || spec == null) {
            return;
        }
        if (spec.reset()) {
            resetPlayerViewpointAttributes(player);
            return;
        }
        ViewpointSyncState.setServerViewpointHeight(player.getUUID(), spec.viewpointHeight());
        player.refreshDimensions();

        double reachAmount = spec.reachMultiplier() - 1.0D;
        updateTransientMultiplier(player, Attributes.BLOCK_INTERACTION_RANGE, BLOCK_REACH_MODIFIER_ID, reachAmount);
        updateTransientMultiplier(player, Attributes.ENTITY_INTERACTION_RANGE, ENTITY_REACH_MODIFIER_ID, reachAmount);
    }

    private static void resetPlayerViewpointAttributes(ServerPlayer player) {
        if (player == null) {
            return;
        }
        ViewpointSyncState.clearServerViewpointHeight(player.getUUID());
        player.refreshDimensions();
        removeModifier(player, Attributes.BLOCK_INTERACTION_RANGE, BLOCK_REACH_MODIFIER_ID);
        removeModifier(player, Attributes.ENTITY_INTERACTION_RANGE, ENTITY_REACH_MODIFIER_ID);
    }

    private static void updateTransientMultiplier(ServerPlayer player, Holder<Attribute> attribute,
                                                  Identifier modifierId, double multipliedBaseAmount) {
        AttributeInstance instance = player.getAttribute(attribute);
        if (instance == null) {
            return;
        }
        if (!Double.isFinite(multipliedBaseAmount) || Math.abs(multipliedBaseAmount) < 1.0E-4D) {
            instance.removeModifier(modifierId);
            return;
        }
        instance.addOrUpdateTransientModifier(new AttributeModifier(
                modifierId, multipliedBaseAmount, AttributeModifier.Operation.ADD_MULTIPLIED_BASE));
    }

    private static void removeModifier(ServerPlayer player, Holder<Attribute> attribute, Identifier modifierId) {
        AttributeInstance instance = player.getAttribute(attribute);
        if (instance != null) {
            instance.removeModifier(modifierId);
        }
    }
}
