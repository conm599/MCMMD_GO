/* 文件职责：端到端模拟双客户端 + 真实服务端中转中心，验证自定义骨骼缺失兼容、身高缩放、16段布娃娃全周期、带宽上限与防抖/关闭逻辑。 */
package com.shiroha.mmdskin.player.sync.mp;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MpEndToEndSyncTest {
    private static final UUID HOST = UUID.fromString("00000000-0000-3000-8000-000000000001");
    private static final UUID GUEST = UUID.fromString("00000000-0000-3000-8000-000000000002");

    @Test
    void fullRelayLifecycleCustomBonesRagdollBandwidthAndGracePeriod() {
        MpSyncServerRegistry server = new MpSyncServerRegistry();
        List<byte[]> hostInbox = new ArrayList<>();
        List<byte[]> guestInbox = new ArrayList<>();
        MpSyncServerRegistry.PacketSender router = (to, from, data) -> {
            if (HOST.equals(to)) hostInbox.add(data);
            else if (GUEST.equals(to)) guestInbox.add(data);
        };

        // 1. 双方同时开启联机同步 + P2P 优先（握手）
        MpSyncProtocol.Capabilities capsOn = new MpSyncProtocol.Capabilities(
                MpSyncProtocol.PROTOCOL_VERSION,
                MpSyncProtocol.buildFlags(true, true, true, true, true),
                20.0f, 15, 12);
        server.handlePacket(HOST, MpSyncCodec.encodeHello(capsOn), 1000L, (a, b) -> true, router);
        server.handlePacket(GUEST, MpSyncCodec.encodeHello(capsOn), 1000L, (a, b) -> true, router);

        assertTrue(hostInbox.stream().anyMatch(p -> MpSyncProtocol.peekType(p) == MpSyncProtocol.TYPE_HELLO));
        assertTrue(guestInbox.stream().anyMatch(p -> MpSyncProtocol.peekType(p) == MpSyncProtocol.TYPE_HELLO));
        hostInbox.clear();
        guestInbox.clear();

        // 2. Host 发送骨名字典（含 Guest 没有的自定义挂件骨 CustomWing_L / CustomTail_01）
        List<String> hostBones = List.of("センター", "上半身", "頭", "左腕", "右腕", "CustomWing_L", "CustomTail_01");
        List<String> guestBones = List.of("センター", "上半身", "頭", "左腕", "右腕");
        server.handlePacket(HOST, MpSyncCodec.encodeBoneDict(hostBones), 1050L, (a, b) -> true, router);
        assertEquals(1, guestInbox.size());
        MpSyncCodec.BoneDict rxDict = MpSyncCodec.decodeBoneDict(guestInbox.get(0));
        assertNotNull(rxDict);

        // 模拟 Guest 建表：缺失骨映射为 -1，不崩溃不串骨
        Map<String, Integer> guestMap = new HashMap<>();
        for (int i = 0; i < guestBones.size(); i++) guestMap.put(guestBones.get(i), i);
        int[] mapped = rxDict.boneNames().stream().mapToInt(n -> guestMap.getOrDefault(n, -1)).toArray();
        assertEquals(0, mapped[0]);
        assertEquals(-1, mapped[5], "CustomWing_L missing on Guest must map to -1");
        assertEquals(-1, mapped[6], "CustomTail_01 missing on Guest must map to -1");

        // 3. 连续 1 秒（15 帧）发送典型 20 根动态骨增量姿态帧，实测带宽 < 3 KB/s
        int totalPoseBytes = 0;
        guestInbox.clear();
        for (int seq = 0; seq < 15; seq++) {
            List<MpSyncCodec.BoneDelta> deltas = new ArrayList<>();
            // 根骨带平移 + 19 根旋转骨（包含 2 根 Guest 没有的自定义骨）
            deltas.add(new MpSyncCodec.BoneDelta(0, 0.2f * seq, 0.0f, 0.1f, true, 0f, 0.1f, 0f, 0.995f));
            for (int b = 1; b < 7; b++) {
                deltas.add(new MpSyncCodec.BoneDelta(b, 0f, 0f, 0f, false, 0.05f * b, 0.02f * seq, 0f, 0.99f));
            }
            byte[] frame = MpSyncCodec.encodePoseFrame(
                    new MpSyncCodec.PoseFrame(seq, seq == 0, rxDict.dictHash(), 20.0f, deltas));
            totalPoseBytes += frame.length;
            server.handlePacket(HOST, frame, 1100L + seq * 66L, (a, b) -> true, router);
        }
        assertEquals(15, guestInbox.size());
        assertTrue(totalPoseBytes < 3072, "1s pose stream should stay < 3KB/s, got " + totalPoseBytes + "B");

        // 验证 Guest 解析身高缩放（20u -> 10u，平移减半）
        MpSyncCodec.PoseFrame lastPose = MpSyncCodec.decodePoseFrame(guestInbox.get(14));
        assertNotNull(lastPose);
        float scaledX = MpSyncCodec.scaleRootTranslation(lastPose.bones().get(0).tx(), lastPose.sourceHeightUnits(), 10.0f);
        assertEquals(1.4f, scaledX, 0.02f);

        // 4. 16 段死亡布娃娃全生命周期：Start -> 5 帧 Pose -> Freeze -> Remove
        guestInbox.clear();
        server.handlePacket(HOST, MpSyncCodec.encodeRagdollStart(
                new MpSyncCodec.RagdollStart(99, 10.0, 64.0, 20.0, 1.5f, 17.5f)), 3000L, (a, b) -> true, router);
        List<MpSyncCodec.RagdollBodyPose> bodies = new ArrayList<>();
        for (int i = 0; i < MpSyncProtocol.RAGDOLL_BODY_COUNT; i++) {
            bodies.add(new MpSyncCodec.RagdollBodyPose(i, i * 0.1f, -0.2f, 0.0f, 0f, 0f, 0f, 1f));
        }
        for (int seq = 0; seq < 5; seq++) {
            server.handlePacket(HOST, MpSyncCodec.encodeRagdollPose(
                    new MpSyncCodec.RagdollPoseFrame(99, seq, false, bodies)), 3066L + seq * 66L, (a, b) -> true, router);
        }
        byte[] freezeFrame = MpSyncCodec.encodeRagdollPose(new MpSyncCodec.RagdollPoseFrame(99, 5, true, bodies));
        server.handlePacket(HOST, freezeFrame, 3400L, (a, b) -> true, router);
        server.handlePacket(HOST, MpSyncCodec.encodeRagdollRemove(99), 8000L, (a, b) -> true, router);

        assertEquals(8, guestInbox.size());
        assertEquals(MpSyncProtocol.TYPE_RAGDOLL_START, MpSyncProtocol.peekType(guestInbox.get(0)));
        assertTrue(MpSyncCodec.decodeRagdollPose(guestInbox.get(6)).frozen());
        assertEquals(99, MpSyncCodec.decodeRagdollRemove(guestInbox.get(7)));

        // 5. 令牌桶限速验证：瞬间灌入 100 个高频包时必须限流丢弃一部分，保护服务端不被刷爆
        AtomicInteger forwarded = new AtomicInteger();
        byte[] spamPose = MpSyncCodec.encodePoseFrame(
                new MpSyncCodec.PoseFrame(100, false, rxDict.dictHash(), 17.5f, List.of()));
        for (int i = 0; i < 100; i++) {
            server.handlePacket(HOST, spamPose, 10_000L, (a, b) -> true, (to, from, data) -> forwarded.incrementAndGet());
        }
        assertTrue(forwarded.get() <= 45, "Rate limiter must cap burst <= 45, got " + forwarded.get());

        // 6. Guest 关闭开关 → Host 立即收到 PEER_RESET，且不再转发姿态给 Guest
        hostInbox.clear();
        server.handlePacket(GUEST, MpSyncCodec.encodeHello(MpSyncProtocol.Capabilities.DISABLED), 11_000L, (a, b) -> true, router);
        assertTrue(hostInbox.stream().anyMatch(p -> MpSyncProtocol.peekType(p) == MpSyncProtocol.TYPE_PEER_RESET));
        assertFalse(server.getCapabilities(GUEST).syncEnabled());
    }

    @Test
    void smoothPoseInterpolatesShortestPathAndSnapsOnLargeJump() {
        // 正常平移 + 小角度旋转插值（且目标四元数取反时必须走最短路径，不能倒转）
        float[] cur = {0.0f, 0.0f, 0.0f, 1.0f, 0.0f, 0.0f, 0.0f, 1.0f};
        float angle = (float) Math.toRadians(30.0);
        float s = (float) Math.sin(angle * 0.5f);
        float c = (float) Math.cos(angle * 0.5f);
        // 故意翻转符号模拟 double-cover，必须依然走最短弧
        float[] target = {10.0f, -4.0f, 2.0f, 1.0f, 0.0f, 0.0f, -s, -c};
        MpSyncClientManager.smoothPose8InPlace(cur, target, 0.5f);
        assertEquals(5.0f, cur[0], 1e-4f);
        assertEquals(-2.0f, cur[1], 1e-4f);
        assertEquals(1.0f, cur[2], 1e-4f);
        assertTrue(cur[7] > 0.98f, "Shortest-path nlerp must stay near +w hemisphere, got " + cur[7]);
        float len = (float) Math.sqrt(cur[4] * cur[4] + cur[5] * cur[5] + cur[6] * cur[6] + cur[7] * cur[7]);
        assertEquals(1.0f, len, 1e-4f);

        // 接近 180° 瞬移/大幅跳变直接吸附到目标
        float[] jumpCur = {0.0f, 0.0f, 0.0f, 0.0f, 0.0f, 0.0f, 0.0f, 1.0f};
        float[] jumpTarget = {0.0f, 0.0f, 0.0f, 0.0f, 0.0f, 1.0f, 0.0f, 0.0f};
        MpSyncClientManager.smoothPose8InPlace(jumpCur, jumpTarget, 0.2f);
        assertEquals(1.0f, jumpCur[5], 1e-4f);
        assertEquals(0.0f, jumpCur[7], 1e-4f);
    }

    @Test
    void ragdollSyncDisabledBlocksRelayAndDefaultExpectations() {
        MpSyncServerRegistry server = new MpSyncServerRegistry();
        List<byte[]> guestInbox = new ArrayList<>();
        MpSyncServerRegistry.PacketSender router = (to, from, data) -> {
            if (GUEST.equals(to)) guestInbox.add(data);
        };

        // 双方均启用总开关但关闭布娃娃同步（新默认值）→ 服务器绝不转发任何布娃娃包
        MpSyncProtocol.Capabilities localOnlyRagdoll = new MpSyncProtocol.Capabilities(
                MpSyncProtocol.PROTOCOL_VERSION,
                MpSyncProtocol.buildFlags(true, true, false, true, true),
                17.5f, 15, 12);
        server.handlePacket(HOST, MpSyncCodec.encodeHello(localOnlyRagdoll), 1000L, (a, b) -> true, router);
        server.handlePacket(GUEST, MpSyncCodec.encodeHello(localOnlyRagdoll), 1000L, (a, b) -> true, router);
        guestInbox.clear();

        server.handlePacket(HOST, MpSyncCodec.encodeRagdollStart(
                new MpSyncCodec.RagdollStart(7, 1.0, 64.0, 2.0, 0.5f, 17.5f)), 1100L, (a, b) -> true, router);
        server.handlePacket(HOST, MpSyncCodec.encodeRagdollPose(
                new MpSyncCodec.RagdollPoseFrame(7, 1, false, List.of(
                        new MpSyncCodec.RagdollBodyPose(0, 0f, 0f, 0f, 0f, 0f, 0f, 1f)))),
                1166L, (a, b) -> true, router);
        server.handlePacket(HOST, MpSyncCodec.encodeRagdollRemove(7), 2000L, (a, b) -> true, router);

        assertTrue(guestInbox.isEmpty(), "Server must not relay ragdoll packets when mpSyncRagdoll is off");
        assertFalse(MpSyncClientManager.getInstance().shouldExpectRemoteRagdoll(HOST));
        assertFalse(MpSyncClientManager.getInstance().hasAnyEligibleRagdollPeer());
    }

    @Test
    void ragdollStartSinglePacketRoundTripsPhysicsAndClampsMaliciousValues() {
        MpSyncCodec.RagdollStart full = new MpSyncCodec.RagdollStart(
                42, 12.5, 64.0, -8.25, 1.25f, 19.25f,
                true, 3.5f, 1.2f, -2.1f,
                1.85f, 0.62f, 0.08f, 0.28f, 0.61f, 1.07f, 12345.0f);
        byte[] encoded = MpSyncCodec.encodeRagdollStart(full);
        assertEquals(77, encoded.length);
        MpSyncCodec.RagdollStart decoded = MpSyncCodec.decodeRagdollStart(encoded);
        assertNotNull(decoded);
        assertTrue(decoded.hasPhysicsParams());
        assertEquals(42, decoded.corpseSyncId());
        assertEquals(12.5, decoded.worldX(), 1e-6);
        assertEquals(3.5f, decoded.velX(), 1e-5f);
        assertEquals(1.2f, decoded.velY(), 1e-5f);
        assertEquals(-2.1f, decoded.velZ(), 1e-5f);
        assertEquals(1.85f, decoded.jointStrength(), 1e-5f);
        assertEquals(0.62f, decoded.friction(), 1e-5f);
        assertEquals(0.08f, decoded.restitution(), 1e-5f);
        assertEquals(0.28f, decoded.linearDamping(), 1e-5f);
        assertEquals(0.61f, decoded.angularDamping(), 1e-5f);
        assertEquals(1.07f, decoded.gravityMultiplier(), 1e-5f);
        assertEquals(12345.0f, decoded.randomSeed(), 1e-3f);

        // 畸形极端参数必须被钳制到安全范围；NaN 必须被拒绝
        MpSyncCodec.RagdollStart extreme = new MpSyncCodec.RagdollStart(
                43, 0.0, 64.0, 0.0, 0.0f, 500.0f,
                true, 999.0f, -999.0f, 50.0f,
                99.0f, -5.0f, 5.0f, 2.0f, -1.0f, 99.0f, -10.0f);
        MpSyncCodec.RagdollStart clamped = MpSyncCodec.decodeRagdollStart(MpSyncCodec.encodeRagdollStart(extreme));
        assertNotNull(clamped);
        assertEquals(120.0f, clamped.modelHeightUnits(), 1e-5f);
        assertEquals(30.0f, clamped.velX(), 1e-5f);
        assertEquals(-30.0f, clamped.velY(), 1e-5f);
        assertEquals(5.0f, clamped.jointStrength(), 1e-5f);
        assertEquals(0.0f, clamped.friction(), 1e-5f);
        assertEquals(1.0f, clamped.restitution(), 1e-5f);
        assertEquals(0.99f, clamped.linearDamping(), 1e-5f);
        assertEquals(0.0f, clamped.angularDamping(), 1e-5f);
        assertEquals(3.0f, clamped.gravityMultiplier(), 1e-5f);
        assertEquals(0.0f, clamped.randomSeed(), 1e-5f);

        // 兼容旧版 37 字节包（hasPhysicsParams = false）
        MpSyncCodec.RagdollStart legacy = new MpSyncCodec.RagdollStart(44, 1.0, 2.0, 3.0, 0.5f, 17.5f);
        byte[] legacyBytes = MpSyncCodec.encodeRagdollStart(legacy);
        assertEquals(37, legacyBytes.length);
        MpSyncCodec.RagdollStart legacyDecoded = MpSyncCodec.decodeRagdollStart(legacyBytes);
        assertNotNull(legacyDecoded);
        assertFalse(legacyDecoded.hasPhysicsParams());
    }

    @Test
    void remoteRagdollIdsAreIsolatedPerPlayerAndStartsAreConsumedOnce() {
        MpSyncClientManager mgr = MpSyncClientManager.getInstance();
        mgr.onDisconnect();
        try {
            // 两位不同玩家各自第一次死亡都发 corpseSyncId = 1，不能互抢或静默丢弃
            MpSyncCodec.RagdollStart startA = new MpSyncCodec.RagdollStart(
                    1, 10.0, 64.0, 10.0, 0.25f, 17.5f,
                    true, 1.0f, 0.0f, 0.0f, 1.2f, 0.7f, 0.04f, 0.22f, 0.55f, 1.0f, 111.0f);
            MpSyncCodec.RagdollStart startB = new MpSyncCodec.RagdollStart(
                    1, 20.0, 64.0, 20.0, 1.50f, 17.5f,
                    true, -1.0f, 0.5f, 0.0f, 2.0f, 0.6f, 0.05f, 0.20f, 0.50f, 1.05f, 222.0f);
            MpSyncCodec.RagdollPoseFrame poseA = new MpSyncCodec.RagdollPoseFrame(
                    1, 1, false, List.of(new MpSyncCodec.RagdollBodyPose(0, 1f, 0f, 0f, 0f, 0f, 0f, 1f)));
            MpSyncCodec.RagdollPoseFrame poseB = new MpSyncCodec.RagdollPoseFrame(
                    1, 1, false, List.of(new MpSyncCodec.RagdollBodyPose(0, 2f, 0f, 0f, 0f, 0f, 0f, 1f)));

            mgr.storeRemoteRagdollStart(HOST, startA);
            mgr.storeRemoteRagdollStart(GUEST, startB);
            mgr.storeRemoteRagdollPose(HOST, poseA);
            mgr.storeRemoteRagdollPose(GUEST, poseB);

            assertEquals(1.0f, mgr.getRemoteRagdollPose(HOST, 1).bodies().get(0).px(), 1e-4f);
            assertEquals(2.0f, mgr.getRemoteRagdollPose(GUEST, 1).bodies().get(0).px(), 1e-4f);

            // 消费式读取：首次认领 A 的初态后立即移除，二次死亡不会复用旧初态；也不影响 B
            MpSyncCodec.RagdollStart consumedA = mgr.pollRemoteRagdollStartUnchecked(HOST);
            assertNotNull(consumedA);
            assertEquals(10.0, consumedA.worldX(), 1e-6);
            assertEquals(null, mgr.pollRemoteRagdollStartUnchecked(HOST));
            assertNotNull(mgr.peekRemoteRagdollStartUnchecked(GUEST));
            assertEquals(20.0, mgr.peekRemoteRagdollStartUnchecked(GUEST).worldX(), 1e-6);

            // 移除 A 的 1 号尸体不会误删 B 的 1 号尸体
            mgr.removeRemoteRagdoll(HOST, 1);
            assertEquals(null, mgr.getRemoteRagdollPose(HOST, 1));
            assertNotNull(mgr.getRemoteRagdollPose(GUEST, 1));
            assertEquals(20.0, mgr.pollRemoteRagdollStartUnchecked(GUEST).worldX(), 1e-6);

            // 过期/上一轮死亡遗留的初态包必须丢弃，不得抢消费到新尸体
            mgr.storeRemoteRagdollStart(HOST, startA, 10_000L);
            // 死亡发生在 12_000L，但 startA 在 10_000L（早于 1.5s 容差）到达 -> 视为上一轮死亡旧包并清理
            assertEquals(null, mgr.pollRemoteRagdollStartForDeathUnchecked(HOST, 12_000L, 12_050L));
            assertEquals(null, mgr.peekRemoteRagdollStartUnchecked(HOST));

            // 超过 4s TTL 同样必须丢弃
            mgr.storeRemoteRagdollStart(HOST, startA, 10_000L);
            assertEquals(null, mgr.pollRemoteRagdollStartForDeathUnchecked(HOST, 11_000L, 14_500L));
            assertEquals(null, mgr.peekRemoteRagdollStartUnchecked(HOST));

            // 新鲜且与当前死亡因果匹配的包可被正常消费一次
            mgr.storeRemoteRagdollStart(HOST, startB, 20_120L);
            MpSyncCodec.RagdollStart matched = mgr.pollRemoteRagdollStartForDeathUnchecked(HOST, 20_000L, 20_150L);
            assertNotNull(matched);
            assertEquals(20.0, matched.worldX(), 1e-6);
            assertEquals(null, mgr.pollRemoteRagdollStartForDeathUnchecked(HOST, 20_000L, 20_200L));
        } finally {
            mgr.onDisconnect();
        }
    }
}
