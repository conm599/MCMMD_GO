/* 文件职责：验证三种多人联机场景（双人+Mod服务端、双人局域网、单人Mod+原版服）的模型注册、操作码白名单、视点同步、轮盘同步与无通道安全回退逻辑。 */
package com.shiroha.mmdskin.ui.network;

import com.shiroha.mmdskin.config.GameDirectoryProvider;
import com.shiroha.mmdskin.player.sync.PlayerModelOverrideRegistry;
import com.shiroha.mmdskin.player.sync.ViewpointSyncState;
import com.shiroha.mmdskin.stage.protocol.StagePacket;
import com.shiroha.mmdskin.stage.protocol.StagePacketCodec;
import com.shiroha.mmdskin.stage.protocol.StagePacketType;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MultiplayerSyncScenariosTest {
    private static final UUID HOST_UUID = UUID.fromString("11111111-1111-1111-1111-111111111111");
    private static final UUID GUEST_UUID = UUID.fromString("22222222-2222-2222-2222-222222222222");

    @TempDir
    Path tempDir;

    @BeforeEach
    void setUp() {
        GameDirectoryProvider.setProvider(() -> tempDir.toFile());
        PlayerModelOverrideRegistry.removeOverride("VanillaFriend", GUEST_UUID);
        resetSharedState();
    }

    @AfterEach
    void tearDown() {
        resetSharedState();
        PlayerModelOverrideRegistry.removeOverride("VanillaFriend", GUEST_UUID);
        GameDirectoryProvider.setProvider(null);
    }

    private static void resetSharedState() {
        ServerModelRegistry.clear();
        PlayerModelSyncManager.setNetworkBroadcaster(null);
        PlayerModelSyncManager.onDisconnect();
        ActionWheelNetworkHandler.getInstance().setNetworkSender(null);
        ActionWheelNetworkHandler.getInstance().setAnimStopSender(null);
        ModelSelectorNetworkHandler.getInstance().setNetworkSender(null);
        ViewpointSyncState.clearServerViewpointHeight(HOST_UUID);
        ViewpointSyncState.clearServerViewpointHeight(GUEST_UUID);
    }

    // ==================== 场景 1：2 人装 MOD + 独立服务器也装了 MOD ====================

    @Test
    void dedicatedServerWithModSyncsModelsBetweenTwoModdedPlayersAndCleansUpOnLeave() {
        // 玩家 A 先入服并上报模型
        ServerModelRegistry.updateModel(HOST_UUID, "Nahida");
        // 玩家 B 后入服，请求全量模型（REQUEST_ALL_MODELS）
        Map<UUID, String> clientBReceived = new HashMap<>();
        ServerModelRegistry.sendAllTo(clientBReceived::put);
        clientBReceived.forEach(PlayerModelSyncManager::onRemotePlayerModelReceived);

        assertEquals("Nahida", PlayerModelSyncManager.getPlayerModel(HOST_UUID, "PlayerA", false));

        // 玩家 B 切换模型，服务端登记并广播给其他玩家
        ServerModelRegistry.updateModel(GUEST_UUID, "Miku");
        PlayerModelSyncManager.onRemotePlayerModelReceived(GUEST_UUID, "Miku");
        assertEquals("Miku", PlayerModelSyncManager.getPlayerModel(GUEST_UUID, "PlayerB", false));

        // 玩家 A 切回默认（空字符串）应从服务端登记表和客户端缓存移除
        ServerModelRegistry.updateModel(HOST_UUID, "");
        PlayerModelSyncManager.onRemotePlayerModelReceived(HOST_UUID, "");
        Map<UUID, String> afterClear = new HashMap<>();
        ServerModelRegistry.sendAllTo(afterClear::put);
        assertFalse(afterClear.containsKey(HOST_UUID));
        assertTrue(afterClear.containsKey(GUEST_UUID));
        assertFalse(PlayerModelSyncManager.getAllRemotePlayerModels().containsKey(HOST_UUID));

        // 玩家 B 离线后，服务端和客户端都清理 B 的缓存
        ServerModelRegistry.onPlayerLeave(GUEST_UUID);
        PlayerModelSyncManager.onPlayerLeave(GUEST_UUID);
        Map<UUID, String> afterLeave = new HashMap<>();
        ServerModelRegistry.sendAllTo(afterLeave::put);
        assertTrue(afterLeave.isEmpty());
        assertTrue(PlayerModelSyncManager.getAllRemotePlayerModels().isEmpty());
    }

    @Test
    void relayBroadcastWhitelistAllowsOnlySafePlayerStatePackets() {
        // 允许原样中继广播给其他玩家的操作码
        assertTrue(NetworkOpCode.isRelayBroadcastAllowed(NetworkOpCode.CUSTOM_ANIM));
        assertTrue(NetworkOpCode.isRelayBroadcastAllowed(NetworkOpCode.RESET_PHYSICS));
        assertTrue(NetworkOpCode.isRelayBroadcastAllowed(NetworkOpCode.MODEL_SELECT));
        assertTrue(NetworkOpCode.isRelayBroadcastAllowed(NetworkOpCode.MORPH_SYNC));

        // 禁止原样中继的操作码（由服务端独立处理或已废弃）
        assertFalse(NetworkOpCode.isRelayBroadcastAllowed(NetworkOpCode.REQUEST_ALL_MODELS));
        assertFalse(NetworkOpCode.isRelayBroadcastAllowed(NetworkOpCode.STAGE_MULTI));
        assertFalse(NetworkOpCode.isRelayBroadcastAllowed(NetworkOpCode.VIEWPOINT_SYNC));
        assertFalse(NetworkOpCode.isRelayBroadcastAllowed(NetworkOpCode.DEBUG_SELF_KILL));
        assertFalse(NetworkOpCode.isRelayBroadcastAllowed(NetworkOpCode.BONE_SYNC));

        // 字符串负载判定契约
        assertTrue(NetworkOpCode.isStringPayload(NetworkOpCode.CUSTOM_ANIM));
        assertTrue(NetworkOpCode.isStringPayload(NetworkOpCode.MODEL_SELECT));
        assertTrue(NetworkOpCode.isStringPayload(NetworkOpCode.MORPH_SYNC));
        assertTrue(NetworkOpCode.isStringPayload(NetworkOpCode.REQUEST_ALL_MODELS));
        assertTrue(NetworkOpCode.isStringPayload(NetworkOpCode.STAGE_MULTI));
        assertTrue(NetworkOpCode.isStringPayload(NetworkOpCode.VIEWPOINT_SYNC));
        assertFalse(NetworkOpCode.isStringPayload(NetworkOpCode.RESET_PHYSICS));
        assertFalse(NetworkOpCode.isStringPayload(NetworkOpCode.DEBUG_SELF_KILL));
    }

    // ==================== 场景 2：2 人局域网联机，两人都装了 MOD ====================

    @Test
    void lanBothModdedSupportsModelActionStopViewpointAndStagePacketRoundTrip() {
        // 局域网房主（内置服务端）先注册自己模型
        ServerModelRegistry.updateModel(HOST_UUID, "Furina");

        // 来宾加入后收到全量模型表
        Map<UUID, String> guestSeen = new HashMap<>();
        ServerModelRegistry.sendAllTo(guestSeen::put);
        assertEquals("Furina", guestSeen.get(HOST_UUID));

        // 动作轮盘与停止动作分别经由网络发送器发往集成服务端
        List<String> sentActions = new ArrayList<>();
        AtomicInteger stopCount = new AtomicInteger();
        ActionWheelNetworkHandler.getInstance().setNetworkSender(sentActions::add);
        ActionWheelNetworkHandler.getInstance().setAnimStopSender(stopCount::incrementAndGet);
        ActionWheelNetworkHandler.getInstance().syncAction("wave");
        ActionWheelNetworkHandler.getInstance().syncAnimStop();
        assertEquals(List.of("wave"), sentActions);
        assertEquals(1, stopCount.get());

        // 视点高度与臂长同步编解码与 reset 往返
        String encoded = ViewpointSyncState.encodeSyncPayload(1.32f, 0.85f);
        ViewpointSyncState.SyncSpec parsed = ViewpointSyncState.parseSyncPayload(encoded);
        assertNotNull(parsed);
        assertFalse(parsed.reset());
        assertEquals(1.32f, parsed.viewpointHeight(), 1e-4f);
        assertEquals(0.85f, parsed.reachMultiplier(), 1e-4f);

        ViewpointSyncState.SyncSpec resetSpec = ViewpointSyncState.parseSyncPayload(ViewpointSyncState.RESET_PAYLOAD);
        assertNotNull(resetSpec);
        assertTrue(resetSpec.reset());

        // 多人舞台数据包编解码往返（房主 <-> 来宾）
        StagePacket invite = new StagePacket(StagePacketType.INVITE_REQUEST);
        invite.sessionId = "room-1";
        invite.targetPlayerId = GUEST_UUID.toString();
        invite.motionPackName = "pack_a";
        StagePacket decoded = StagePacketCodec.decode(StagePacketCodec.encode(invite));
        assertNotNull(decoded);
        assertEquals(StagePacketType.INVITE_REQUEST, decoded.type);
        assertEquals("room-1", decoded.sessionId);
        assertEquals(GUEST_UUID.toString(), decoded.targetPlayerId);
        assertEquals("pack_a", decoded.motionPackName);

        // 来宾断开只清理来宾，保留房主模型
        ServerModelRegistry.updateModel(GUEST_UUID, "HuTao");
        ServerModelRegistry.onPlayerLeave(GUEST_UUID);
        Map<UUID, String> remaining = new HashMap<>();
        ServerModelRegistry.sendAllTo(remaining::put);
        assertEquals("Furina", remaining.get(HOST_UUID));
        assertNull(remaining.get(GUEST_UUID));
    }

    // ==================== 场景 3：1 人装 MOD + 1 人没装 + 服务器没装 MOD ====================

    @Test
    void moddedClientOnVanillaServerFailsSafeWithoutNetworkSendersAndSupportsLocalOverride() {
        // 原版服无通道时，客户端侧尚未绑定/置空 sender，触发模型选择/动作/停止都应安全无异常
        assertDoesNotThrow(() -> PlayerModelSyncManager.broadcastLocalModelSelection(HOST_UUID, "Nahida"));
        assertDoesNotThrow(() -> ModelSelectorNetworkHandler.getInstance().syncModelSelection("Nahida"));
        assertDoesNotThrow(() -> ActionWheelNetworkHandler.getInstance().syncAction("dance"));
        assertDoesNotThrow(() -> ActionWheelNetworkHandler.getInstance().syncAnimStop());

        // 对没装 MOD 的玩家，装 MOD 的客户端仍可通过本地覆写只在本机屏幕替换对方模型
        PlayerModelOverrideRegistry.setOverride("VanillaFriend", GUEST_UUID, "Keqing");
        assertEquals("Keqing", PlayerModelSyncManager.getPlayerModel(GUEST_UUID, "VanillaFriend", false));

        // 即使远端缓存有其他名字，本地覆写依然优先级最高
        PlayerModelSyncManager.onRemotePlayerModelReceived(GUEST_UUID, "OtherModel");
        assertEquals("Keqing", PlayerModelSyncManager.getPlayerModel(GUEST_UUID, "VanillaFriend", false));

        // 退服断线后远端缓存清空，本地覆写不受影响
        PlayerModelSyncManager.onDisconnect();
        assertTrue(PlayerModelSyncManager.getAllRemotePlayerModels().isEmpty());
        assertEquals("Keqing", PlayerModelSyncManager.getPlayerModel(GUEST_UUID, "VanillaFriend", false));
    }
}
