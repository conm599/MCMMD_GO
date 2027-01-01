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
        MpP2pCrypto tx = new MpP2pCrypto(key);
        MpP2pCrypto rx = new MpP2pCrypto(key);
        MpP2pCrypto wrong = new MpP2pCrypto(MpP2pCrypto.generateSessionKey());

        byte[] plain = "pose-frame-encrypted-test".getBytes();
        byte[] enc = tx.encrypt(plain);
        assertNotNull(enc);
        assertEquals(plain.length + MpP2pCrypto.OVERHEAD_BYTES, enc.length);
        assertArrayEquals(plain, rx.decrypt(enc));
        assertNull(wrong.decrypt(enc), "Wrong key must fail authentication");

        byte[] tampered = enc.clone();
        tampered[tampered.length - 1] ^= 0x01;
        assertNull(rx.decrypt(tampered), "Tampered frame must be rejected");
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
