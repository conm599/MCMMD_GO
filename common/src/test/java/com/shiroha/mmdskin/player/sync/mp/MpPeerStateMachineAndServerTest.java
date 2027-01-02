/* 文件职责：验证 P2P 先中转后直连、Mesh 5~50 上限、30~1200s 离场防抖冗余以及服务端双向互开与限速拦截。 */
package com.shiroha.mmdskin.player.sync.mp;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MpPeerStateMachineAndServerTest {
    private static final UUID PLAYER_A = UUID.fromString("aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa");
    private static final UUID PLAYER_B = UUID.fromString("bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb");

    @Test
    void stateMachineStartsOnRelayUpgradesToP2pAndHonorsGraceHysteresis() {
        MpPeerStateMachine sm = new MpPeerStateMachine();
        long t = 1_000L;

        // 1. 进范围先走中转（0 等待开播）
        assertEquals(MpPeerStateMachine.Action.NONE, sm.update(t, true, true, true, 0, 12, 120));
        assertEquals(MpPeerStateMachine.State.RELAY_ACTIVE, sm.state());
        assertTrue(sm.shouldSendPoseTraffic());
        assertFalse(sm.shouldUseDirectP2pForData());

        // 2. 下一拍触发后台 P2P 探测（期间继续发数据）
        t += 50L;
        assertEquals(MpPeerStateMachine.Action.START_P2P_PROBE, sm.update(t, true, true, true, 0, 12, 120));
        assertEquals(MpPeerStateMachine.State.P2P_PROBING, sm.state());
        assertTrue(sm.shouldSendPoseTraffic());

        // 3. 探测成功切直连
        sm.onProbeSucceeded(t + 200L);
        assertEquals(MpPeerStateMachine.State.P2P_DIRECT, sm.state());
        assertTrue(sm.shouldUseDirectP2pForData());

        // 4. 离开加载范围 → 进入 120s 防抖冗余期（立刻停发姿态包，但不拆洞）
        t += 1_000L;
        assertEquals(MpPeerStateMachine.Action.NONE, sm.update(t, true, true, false, 1, 12, 120));
        assertEquals(MpPeerStateMachine.State.P2P_GRACE, sm.state());
        assertFalse(sm.shouldSendPoseTraffic());
        assertTrue(sm.occupiesP2pSlot());

        // 5. 16 秒后触发保活心跳
        assertEquals(MpPeerStateMachine.Action.SEND_KEEPALIVE, sm.update(t + 16_000L, true, true, false, 1, 12, 120));
        assertEquals(MpPeerStateMachine.State.P2P_GRACE, sm.state());

        // 6. 50 秒时玩家走回范围 → 0 毫秒瞬回直连（不重新探测）
        assertEquals(MpPeerStateMachine.Action.NONE, sm.update(t + 50_000L, true, true, true, 1, 12, 120));
        assertEquals(MpPeerStateMachine.State.P2P_DIRECT, sm.state());

        // 7. 再次离开并熬满 120 秒 → 干净拆除回到 IDLE
        t += 60_000L;
        sm.update(t, true, true, false, 1, 12, 120);
        assertEquals(MpPeerStateMachine.State.P2P_GRACE, sm.state());
        assertEquals(MpPeerStateMachine.Action.TEARDOWN_P2P, sm.update(t + 120_001L, true, true, false, 1, 12, 120));
        assertEquals(MpPeerStateMachine.State.IDLE, sm.state());
        assertFalse(sm.occupiesP2pSlot());
    }

    @Test
    void meshCapDisconnectBypassGraceAndProbeTimeoutFallbackWork() {
        MpPeerStateMachine sm = new MpPeerStateMachine();
        long t = 0L;

        // 满员（activeP2pSlots >= clampedMax=5）时停在中转不发起探测
        sm.update(t, true, true, true, 5, 5, 120);
        assertEquals(MpPeerStateMachine.Action.NONE, sm.update(t + 50L, true, true, true, 5, 5, 120));
        assertEquals(MpPeerStateMachine.State.RELAY_ACTIVE, sm.state());

        // 有空位后发起探测，超时 4.5s 自动快速降级到中转
        assertEquals(MpPeerStateMachine.Action.START_P2P_PROBE, sm.update(t + 100L, true, true, true, 4, 5, 120));
        assertEquals(MpPeerStateMachine.Action.TEARDOWN_P2P, sm.update(t + 4_700L, true, true, true, 5, 5, 120));
        assertEquals(MpPeerStateMachine.State.RELAY_ONLY, sm.state());

        // 退避期结束并重连直连后，关闭总开关立刻跳过 120s 冗余拆除
        long afterBackoff = t + 70_000L;
        assertEquals(MpPeerStateMachine.Action.START_P2P_PROBE, sm.update(afterBackoff, true, true, true, 0, 50, 1200));
        sm.onProbeSucceeded(afterBackoff + 100L);
        assertEquals(MpPeerStateMachine.Action.TEARDOWN_P2P, sm.update(afterBackoff + 200L, false, true, true, 1, 50, 1200));
        assertEquals(MpPeerStateMachine.State.IDLE, sm.state());

        // 再次重连后模拟对端发来 SUB_TEARDOWN（触发 onProbeFailed），必须立刻降级回 RELAY_ONLY，不能死锁在 P2P_DIRECT
        long thirdTry = afterBackoff + 70_000L;
        assertEquals(MpPeerStateMachine.Action.NONE, sm.update(thirdTry, true, true, true, 0, 50, 1200));
        assertEquals(MpPeerStateMachine.State.RELAY_ACTIVE, sm.state());
        assertEquals(MpPeerStateMachine.Action.START_P2P_PROBE, sm.update(thirdTry + 50L, true, true, true, 0, 50, 1200));
        sm.onProbeSucceeded(thirdTry + 150L);
        assertEquals(MpPeerStateMachine.State.P2P_DIRECT, sm.state());
        sm.onProbeFailed(thirdTry + 500L);
        assertEquals(MpPeerStateMachine.State.RELAY_ONLY, sm.state());
        assertFalse(sm.shouldUseDirectP2pForData());
    }

    @Test
    void serverRegistryEnforcesMutualOptInAndDictionaryReplayAndReset() {
        MpSyncServerRegistry registry = new MpSyncServerRegistry();
        record Sent(UUID to, UUID from, byte type) {}
        List<Sent> sent = new ArrayList<>();
        MpSyncServerRegistry.PacketSender sink = (to, from, data) -> sent.add(new Sent(to, from, MpSyncProtocol.peekType(data)));

        MpSyncProtocol.Capabilities allOn = new MpSyncProtocol.Capabilities(
                MpSyncProtocol.PROTOCOL_VERSION,
                MpSyncProtocol.buildFlags(true, true, true, true, true),
                17.5f, 15, 12);
        MpSyncProtocol.Capabilities bonesOff = new MpSyncProtocol.Capabilities(
                MpSyncProtocol.PROTOCOL_VERSION,
                MpSyncProtocol.buildFlags(true, false, true, false, true),
                17.5f, 15, 12);

        byte[] dict = MpSyncCodec.encodeBoneDict(List.of("センター", "頭"));
        byte[] pose = MpSyncCodec.encodePoseFrame(new MpSyncCodec.PoseFrame(1, true, 123, 17.5f, List.of()));
        byte[] ragRemove = MpSyncCodec.encodeRagdollRemove(1);

        // A 开启，B 未开启骨骼 → 不转发骨骼/姿态，但双方都开了布娃娃可转发布娃娃
        registry.handlePacket(PLAYER_A, MpSyncCodec.encodeHello(allOn), 1000L, (a, b) -> true, sink);
        registry.handlePacket(PLAYER_B, MpSyncCodec.encodeHello(bonesOff), 1000L, (a, b) -> true, sink);
        sent.clear();

        registry.handlePacket(PLAYER_A, dict, 1000L, (a, b) -> true, sink);
        registry.handlePacket(PLAYER_A, pose, 1000L, (a, b) -> true, sink);
        assertTrue(sent.isEmpty(), "Should NOT relay bones when B disabled custom bones");

        registry.handlePacket(PLAYER_A, ragRemove, 1000L, (a, b) -> true, sink);
        assertEquals(1, sent.size());
        assertEquals(MpSyncProtocol.TYPE_RAGDOLL_REMOVE, sent.get(0).type());

        // B 开启骨骼后，服务端自动补推 A 缓存的骨名字典，之后姿态包正常中转
        sent.clear();
        registry.handlePacket(PLAYER_B, MpSyncCodec.encodeHello(allOn), 1100L, (a, b) -> true, sink);
        assertTrue(sent.stream().anyMatch(s -> s.to.equals(PLAYER_B) && s.type == MpSyncProtocol.TYPE_BONE_DICT));

        sent.clear();
        registry.handlePacket(PLAYER_A, pose, 1200L, (a, b) -> true, sink);
        assertEquals(1, sent.size());
        assertEquals(PLAYER_B, sent.get(0).to);

        // 超出距离裁剪 → 不转发高频姿态包
        sent.clear();
        registry.handlePacket(PLAYER_A, pose, 1300L, (a, b) -> false, sink);
        assertTrue(sent.isEmpty());

        // A 关闭总开关 → 服务端立即广播 PEER_RESET
        sent.clear();
        registry.handlePacket(PLAYER_A, MpSyncCodec.encodeHello(MpSyncProtocol.Capabilities.DISABLED), 1400L, (a, b) -> true, sink);
        assertTrue(sent.stream().anyMatch(s -> s.to.equals(PLAYER_B) && s.type == MpSyncProtocol.TYPE_PEER_RESET));
    }

    @Test
    void probeSucceededAcceptsAnswererEarlyVerificationWithoutBreakingGraceTimer() {
        // IDLE → 提前验证成功直接进 P2P_DIRECT
        MpPeerStateMachine smIdle = new MpPeerStateMachine();
        smIdle.onProbeSucceeded(1_000L);
        assertEquals(MpPeerStateMachine.State.P2P_DIRECT, smIdle.state());
        assertTrue(smIdle.shouldUseDirectP2pForData());

        // RELAY_ACTIVE → 提前验证成功直接进 P2P_DIRECT
        MpPeerStateMachine smRelay = new MpPeerStateMachine();
        smRelay.update(1_000L, true, true, true, 0, 12, 120);
        assertEquals(MpPeerStateMachine.State.RELAY_ACTIVE, smRelay.state());
        smRelay.onProbeSucceeded(1_050L);
        assertEquals(MpPeerStateMachine.State.P2P_DIRECT, smRelay.state());

        // RELAY_ONLY（如应答端先前等待 OFFER 超时退避）→ 收到验证成功也恢复直连并清零退避
        MpPeerStateMachine smBackoff = new MpPeerStateMachine();
        smBackoff.update(1_000L, true, true, true, 0, 12, 120);
        smBackoff.update(1_050L, true, true, true, 0, 12, 120);
        smBackoff.update(6_000L, true, true, true, 0, 12, 120);
        assertEquals(MpPeerStateMachine.State.RELAY_ONLY, smBackoff.state());
        smBackoff.onProbeSucceeded(6_500L);
        assertEquals(MpPeerStateMachine.State.P2P_DIRECT, smBackoff.state());

        // 离开范围进入 P2P_GRACE 后，迟到的 onProbeSucceeded 不应重置宽限期计时
        smBackoff.update(10_000L, true, true, false, 1, 12, 120);
        assertEquals(MpPeerStateMachine.State.P2P_GRACE, smBackoff.state());
        smBackoff.onProbeSucceeded(50_000L);
        assertEquals(MpPeerStateMachine.State.P2P_GRACE, smBackoff.state());
        assertEquals(MpPeerStateMachine.Action.TEARDOWN_P2P,
                smBackoff.update(130_001L, true, true, false, 1, 12, 120));
    }

    @Test
    void serverRegistryBroadcastsPeerResetOnLeaveAndFirstHelloRejoin() {
        MpSyncServerRegistry registry = new MpSyncServerRegistry();
        record Sent(UUID to, UUID from, byte type) {}
        List<Sent> sent = new ArrayList<>();
        MpSyncServerRegistry.PacketSender sink =
                (to, from, data) -> sent.add(new Sent(to, from, MpSyncProtocol.peekType(data)));

        MpSyncProtocol.Capabilities allOn = new MpSyncProtocol.Capabilities(
                MpSyncProtocol.PROTOCOL_VERSION,
                MpSyncProtocol.buildFlags(true, true, true, true, true),
                17.5f, 15, 12);

        registry.handlePacket(PLAYER_A, MpSyncCodec.encodeHello(allOn), 1000L, (a, b) -> true, sink);
        registry.handlePacket(PLAYER_B, MpSyncCodec.encodeHello(allOn), 1000L, (a, b) -> true, sink);

        // B 首次登记时必须先向 A 发 PEER_RESET 再发 HELLO，防止异常掉线残留旧序号
        int bResetIdx = -1;
        int bHelloIdx = -1;
        for (int i = 0; i < sent.size(); i++) {
            Sent s = sent.get(i);
            if (s.to.equals(PLAYER_A) && s.from.equals(PLAYER_B)) {
                if (s.type == MpSyncProtocol.TYPE_PEER_RESET && bResetIdx < 0) bResetIdx = i;
                if (s.type == MpSyncProtocol.TYPE_HELLO && bHelloIdx < 0) bHelloIdx = i;
            }
        }
        assertTrue(bResetIdx >= 0 && bHelloIdx > bResetIdx,
                "Rejoining/new peer HELLO must be preceded by PEER_RESET");

        // B 断线离开 → 立即向 A 广播 PEER_RESET
        sent.clear();
        registry.onPlayerLeave(PLAYER_B, sink);
        assertEquals(1, sent.size());
        assertEquals(PLAYER_A, sent.get(0).to);
        assertEquals(PLAYER_B, sent.get(0).from);
        assertEquals(MpSyncProtocol.TYPE_PEER_RESET, sent.get(0).type);
    }

    @Test
    void serverMetaPortAnnouncedOnlyByServerAndHostClassificationWorks() {
        assertFalse(MpSyncProtocol.isRelayableType(MpSyncProtocol.TYPE_SERVER_META));
        byte[] meta = MpSyncCodec.encodeServerMeta(25567);
        assertEquals(3, meta.length);
        assertEquals(25567, MpSyncCodec.decodeServerMeta(meta));
        assertEquals(0, MpSyncCodec.decodeServerMeta(MpSyncCodec.encodeServerMeta(-5)));
        assertEquals(65535, MpSyncCodec.decodeServerMeta(MpSyncCodec.encodeServerMeta(99999)));

        // 空关键帧往返（第一人称未开第一人称模型时用于立即通知接收端清覆盖）
        byte[] clearFrame = MpSyncCodec.encodePoseFrame(
                new MpSyncCodec.PoseFrame(42, true, 0x12345678, 17.5f, List.of()));
        assertEquals(11, clearFrame.length);
        MpSyncCodec.PoseFrame decodedClear = MpSyncCodec.decodePoseFrame(clearFrame);
        assertTrue(decodedClear != null && decodedClear.keyframe() && decodedClear.bones().isEmpty());
        assertEquals(42, decodedClear.seq());

        // 服务端在玩家首次 HELLO 时下发同端口 STUN，且丢弃客户端伪造的 TYPE_SERVER_META
        MpSyncServerRegistry registry = new MpSyncServerRegistry();
        registry.setServerStunPort(25567);
        record RawSent(UUID to, UUID from, byte[] data) {}
        List<RawSent> sent = new ArrayList<>();
        MpSyncServerRegistry.PacketSender sink = (to, from, data) -> sent.add(new RawSent(to, from, data));
        MpSyncProtocol.Capabilities allOn = new MpSyncProtocol.Capabilities(
                MpSyncProtocol.PROTOCOL_VERSION,
                MpSyncProtocol.buildFlags(true, true, true, true, true),
                17.5f, 15, 12);

        registry.handlePacket(PLAYER_A, MpSyncCodec.encodeHello(allOn), 1000L, (a, b) -> true, sink);
        assertTrue(sent.stream().anyMatch(s ->
                s.to.equals(PLAYER_A)
                        && s.from.equals(MpSyncProtocol.SERVER_SENDER_UUID)
                        && MpSyncProtocol.peekType(s.data) == MpSyncProtocol.TYPE_SERVER_META
                        && Integer.valueOf(25567).equals(MpSyncCodec.decodeServerMeta(s.data))));

        sent.clear();
        registry.handlePacket(PLAYER_A, MpSyncCodec.encodeServerMeta(12345), 1100L, (a, b) -> true, sink);
        assertTrue(sent.isEmpty(), "Forged client TYPE_SERVER_META must be dropped");

        // 地址解析与公网/局域网判定
        assertEquals("203.0.113.10", MpSyncClientManager.parseServerHost("203.0.113.10:25565"));
        assertEquals("::1", MpSyncClientManager.parseServerHost("[::1]:25565"));
        assertEquals("::1", MpSyncClientManager.parseServerHost("::1"));
        assertEquals("mc.example.com", MpSyncClientManager.parseServerHost("mc.example.com:25565"));
        assertTrue(MpStunProber.isPrivateOrLoopbackHost(null));
        assertTrue(MpStunProber.isPrivateOrLoopbackHost("127.0.0.1"));
        assertTrue(MpStunProber.isPrivateOrLoopbackHost("172.18.128.1"));
        assertTrue(MpStunProber.isPrivateOrLoopbackHost("192.168.1.5"));
        assertTrue(MpStunProber.isPrivateOrLoopbackHost("::1"));
        assertFalse(MpStunProber.isPrivateOrLoopbackHost("203.0.113.10"));
        assertFalse(MpStunProber.isPrivateOrLoopbackHost("100.64.0.1"));
        assertFalse(MpStunProber.isPrivateOrLoopbackHost("mc.example.com"));
    }
}
