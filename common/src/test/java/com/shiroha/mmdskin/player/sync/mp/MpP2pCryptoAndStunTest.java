/* 文件职责：验证 AES-256-GCM 帧加密防篡改、微型 STUN 应答/探活回环与定向信令隐私隔离。 */
package com.shiroha.mmdskin.player.sync.mp;

import com.shiroha.mmdskin.config.IMultiplayerConfig;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MpP2pCryptoAndStunTest {
    private static final UUID A = UUID.fromString("11111111-1111-1111-1111-111111111111");
    private static final UUID B = UUID.fromString("22222222-2222-2222-2222-222222222222");
    private static final UUID C = UUID.fromString("33333333-3333-3333-3333-333333333333");

    @Test
    void aesGcmRoundTripAndTamperRejection() {
        byte[] key = MpP2pCrypto.generateSessionKey();
        MpP2pCrypto offerer = new MpP2pCrypto(key, true);
        MpP2pCrypto answerer = new MpP2pCrypto(key, false);
        MpP2pCrypto wrong = new MpP2pCrypto(MpP2pCrypto.generateSessionKey(), false);

        byte[] plain1 = "pose-frame-encrypted-test-1".getBytes();
        byte[] plain2 = "pose-frame-encrypted-test-2".getBytes();
        byte[] enc1 = offerer.encrypt(plain1);
        byte[] enc2 = offerer.encrypt(plain2);
        assertNotNull(enc1);
        assertNotNull(enc2);
        assertEquals(plain1.length + MpP2pCrypto.OVERHEAD_BYTES, enc1.length);

        // 禁止自反射与错误密钥
        assertNull(offerer.decrypt(enc1), "Reflected frame from same direction must be rejected");
        assertNull(wrong.decrypt(enc1), "Wrong key must fail authentication");

        // 乱序接收（先 2 后 1）允许，重放拒绝
        assertArrayEquals(plain2, answerer.decrypt(enc2));
        assertNull(answerer.decrypt(enc2), "Replayed frame must be rejected");
        assertArrayEquals(plain1, answerer.decrypt(enc1));
        assertNull(answerer.decrypt(enc1), "Replayed out-of-order frame must be rejected");

        // 反向通信（answerer -> offerer）独立密钥正常工作
        byte[] reply = "pong-reply".getBytes();
        byte[] encReply = answerer.encrypt(reply);
        assertArrayEquals(reply, offerer.decrypt(encReply));
        assertNull(offerer.decrypt(encReply), "Replayed reply must be rejected");

        // 篡改密文与伪造高序号包不得污染抗重放窗口
        byte[] enc3 = offerer.encrypt("pose-3".getBytes());
        byte[] tampered = enc3.clone();
        tampered[tampered.length - 1] ^= 0x01;
        assertNull(answerer.decrypt(tampered), "Tampered frame must be rejected");
        assertArrayEquals("pose-3".getBytes(), answerer.decrypt(enc3), "Valid frame must still pass after forged packet");
    }

    @Test
    void stunResponderAnswersRealRfc5389LoopbackAndParsesDomesticPool() {
        List<MpStunProber.StunEndpoint> parsed = MpStunProber.parseServerList(
                IMultiplayerConfig.DEFAULT_DOMESTIC_STUN_SERVERS);
        assertEquals(5, parsed.size());
        assertEquals("stun.biliapi.net", parsed.get(0).host());
        assertEquals(3478, parsed.get(0).port());

        try (MpStunResponder responder = new MpStunResponder()) {
            assertTrue(responder.start(0));
            int port = responder.boundPort();
            assertTrue(port > 0);
            long rtt = MpStunProber.probeOnce("127.0.0.1", port, 1000);
            assertTrue(rtt >= 0L, "Loopback STUN probe should succeed, got rtt=" + rtt);
        }
    }

    @Test
    void stunProberSelectsDistinctHostsAndProbesTwoEndpoints() throws Exception {
        List<MpStunProber.StunEndpoint> ordered = List.of(
                new MpStunProber.StunEndpoint("stun-a.example", 3478, 10, false),
                new MpStunProber.StunEndpoint("STUN-A.example", 3479, 12, false),
                new MpStunProber.StunEndpoint("stun-b.example", 3478, 25, false),
                new MpStunProber.StunEndpoint("stun-c.example", 3478, 40, false));
        List<MpStunProber.StunEndpoint> top2 = MpStunProber.selectDistinctEndpoints(ordered, 2);
        assertEquals(2, top2.size());
        assertEquals("stun-a.example", top2.get(0).host());
        assertEquals("stun-b.example", top2.get(1).host());

        try (MpStunResponder r1 = new MpStunResponder();
             MpStunResponder r2 = new MpStunResponder()) {
            assertTrue(r1.start(0));
            assertTrue(r2.start(0));
            MpStunProber prober = new MpStunProber();
            String csv = "127.0.0.1:" + r1.boundPort() + ",127.0.0.1:" + r2.boundPort();
            List<MpStunProber.StunEndpoint> probed = prober.probeTopAsync(null, 0, csv, "", 2).get();
            assertEquals(2, probed.size());
            assertEquals(2, prober.getCachedTop(System.currentTimeMillis(), 2).size());
            assertNotNull(prober.getCachedBest(System.currentTimeMillis()));
        }
    }

    @Test
    void directedP2pSignalIsPrivateAndBlocksWhenP2pDisabled() {
        MpSyncServerRegistry registry = new MpSyncServerRegistry();
        record Msg(UUID to, UUID from, byte type) {}
        List<Msg> sent = new ArrayList<>();
        MpSyncServerRegistry.PacketSender sink = (to, from, data) ->
                sent.add(new Msg(to, from, MpSyncProtocol.peekType(data)));

        MpSyncProtocol.Capabilities p2pOn = new MpSyncProtocol.Capabilities(
                MpSyncProtocol.PROTOCOL_VERSION,
                MpSyncProtocol.buildFlags(true, true, true, true, true),
                17.5f, 15, 12);
        MpSyncProtocol.Capabilities p2pOff = new MpSyncProtocol.Capabilities(
                MpSyncProtocol.PROTOCOL_VERSION,
                MpSyncProtocol.buildFlags(true, true, true, true, false),
                17.5f, 15, 12);

        registry.handlePacket(A, MpSyncCodec.encodeHello(p2pOn), 100L, (x, y) -> true, sink);
        registry.handlePacket(B, MpSyncCodec.encodeHello(p2pOn), 100L, (x, y) -> true, sink);
        registry.handlePacket(C, MpSyncCodec.encodeHello(p2pOff), 100L, (x, y) -> true, sink);
        sent.clear();

        // A -> B 定向信令：只有 B 收到，绝不泄露给 C
        byte[] sigToB = ByteBuffer.allocate(20)
                .put(MpSyncProtocol.TYPE_P2P_SIGNAL)
                .putLong(B.getMostSignificantBits())
                .putLong(B.getLeastSignificantBits())
                .put(MpP2pCoordinator.SUB_CANDIDATE)
                .put((byte) 1)
                .put((byte) 2)
                .array();
        registry.handlePacket(A, sigToB, 110L, (x, y) -> true, sink);
        assertEquals(1, sent.size());
        assertEquals(B, sent.get(0).to());
        assertEquals(A, sent.get(0).from());

        // A -> C 定向信令：C 关闭了 P2P → 直接拦截
        sent.clear();
        byte[] sigToC = ByteBuffer.allocate(20)
                .put(MpSyncProtocol.TYPE_P2P_SIGNAL)
                .putLong(C.getMostSignificantBits())
                .putLong(C.getLeastSignificantBits())
                .put(MpP2pCoordinator.SUB_CANDIDATE)
                .put((byte) 1)
                .put((byte) 2)
                .array();
        registry.handlePacket(A, sigToC, 120L, (x, y) -> true, sink);
        assertTrue(sent.isEmpty(), "Signal to peer with P2P disabled must be blocked");
    }
}
