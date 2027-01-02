/* 文件职责：协调纯 Rust P2P 建连、MC 服务端定向信令交换、AES-256-GCM 帧加密、Ping/Pong RTT 与防抖保活。 */
package com.shiroha.mmdskin.player.sync.mp;

import com.shiroha.mmdskin.bridge.NativeMpP2pBridge;
import com.shiroha.mmdskin.config.ConfigManager;
import com.shiroha.mmdskin.config.IMultiplayerConfig;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

/**
 * 客户端 P2P 网状直连协调器（基于纯 Rust {@code mp_p2p} 引擎 + JDK 内置 AES-256-GCM）。
 *
 * <p>信令走 MC 服务端定向转发（{@link MpSyncProtocol#TYPE_P2P_SIGNAL}），永不向无关玩家暴露候选地址。
 */
public final class MpP2pCoordinator {
    private static final Logger LOGGER = LogManager.getLogger();
    private static final long UNVERIFIED_PING_RETRY_MS = 500L;
    private static final long VERIFIED_PING_REFRESH_MS = 5_000L;
    private static final long DEAD_PEER_TIMEOUT_MS = 15_000L;
    // 定向信令子类型
    public static final byte SUB_OFFER = 1;
    public static final byte SUB_ANSWER = 2;
    public static final byte SUB_CANDIDATE = 3;
    public static final byte SUB_GATHER_DONE = 4;
    public static final byte SUB_TEARDOWN = 5;

    // 加密 UDP 内层帧类型
    private static final byte FRAME_PING = 1;
    private static final byte FRAME_PONG = 2;
    private static final byte FRAME_DATA = 3;

    public interface Callback {
        void onDirectVerified(UUID peerId, long nowMs);
        void onDirectFailed(UUID peerId, long nowMs);
        void onDecryptedData(UUID peerId, byte[] mpSyncPayload);
    }

    private static final class Session {
        final UUID peerId;
        final long agentId;
        volatile MpP2pCrypto crypto;
        volatile boolean verified;
        volatile boolean iceConnected;
        volatile long lastRttMs = -1L;
        volatile long lastPingSentMs;
        volatile long lastPongReceivedMs;

        Session(UUID peerId, long agentId) {
            this.peerId = peerId;
            this.agentId = agentId;
        }
    }

    private final MpStunProber stunProber = new MpStunProber();
    private final Map<UUID, Session> sessions = new ConcurrentHashMap<>();
    private final Map<UUID, Long> peerGenerations = new ConcurrentHashMap<>();
    private final java.util.concurrent.ConcurrentLinkedQueue<PendingProbe> pendingProbes =
            new java.util.concurrent.ConcurrentLinkedQueue<>();
    private final java.util.concurrent.ConcurrentLinkedQueue<PendingAnswer> pendingAnswers =
            new java.util.concurrent.ConcurrentLinkedQueue<>();
    private volatile Consumer<byte[]> signalSender;
    private volatile String serverHost;
    private volatile int serverStunPort;

    private static final int MULTI_STUN_COUNT = 2;

    private record PendingProbe(UUID peerId, long generation, List<MpStunProber.StunEndpoint> stuns) {}
    private record PendingAnswer(UUID peerId, long generation, byte[] key, String remoteSdp,
                                 List<MpStunProber.StunEndpoint> stuns) {}
    private static final int MAX_BUFFERED_CANDIDATES = 64;
    private static final class PendingSignals {
        final long generation;
        final java.util.List<String> candidates = new java.util.ArrayList<>();
        boolean gatherDone;

        PendingSignals(long generation) {
            this.generation = generation;
        }
    }
    private final Map<UUID, PendingSignals> pendingSignals = new ConcurrentHashMap<>();

    public void bindSignalSender(Consumer<byte[]> sender) {
        this.signalSender = sender;
    }

    public void setGameServerStun(String host, int port) {
        String normalizedHost = (host == null || host.isBlank()) ? null : host.trim();
        int normalizedPort = Math.clamp(port, 0, 65535);
        if (java.util.Objects.equals(this.serverHost, normalizedHost)
                && this.serverStunPort == normalizedPort) {
            return;
        }
        this.serverHost = normalizedHost;
        this.serverStunPort = normalizedPort;
        this.stunProber.invalidate();
    }

    /** 进服或切服后在后台预热最快 STUN 列表，避免应答端收到 OFFER 时因冷缓存退回 stuns=none。 */
    public void warmUpStunAsync() {
        if (!ConfigManager.isMpSyncEnabled() || !ConfigManager.isMpP2pEnabled()) {
            return;
        }
        stunProber.probeTopAsync(
                serverHost,
                serverStunPort,
                ConfigManager.getMpCustomStunServers(),
                IMultiplayerConfig.DEFAULT_DOMESTIC_STUN_SERVERS,
                MULTI_STUN_COUNT
        );
    }

    public boolean isSessionVerified(UUID peerId) {
        if (peerId == null) {
            return false;
        }
        Session s = sessions.get(peerId);
        return s != null && s.verified;
    }

    private long currentGeneration(UUID peerId) {
        return peerGenerations.getOrDefault(peerId, 0L);
    }

    private long bumpGeneration(UUID peerId) {
        return peerGenerations.merge(peerId, 1L, Long::sum);
    }

    public int averageRttMs() {
        long sum = 0L;
        int count = 0;
        for (Session s : sessions.values()) {
            if (s.verified && s.lastRttMs >= 0L) {
                sum += s.lastRttMs;
                count++;
            }
        }
        return count == 0 ? -1 : (int) (sum / count);
    }

    public boolean sendDirectData(UUID peerId, byte[] mpSyncPayload) {
        Session s = sessions.get(peerId);
        if (s == null || !s.verified || s.crypto == null || mpSyncPayload == null) {
            return false;
        }
        byte[] inner = new byte[1 + mpSyncPayload.length];
        inner[0] = FRAME_DATA;
        System.arraycopy(mpSyncPayload, 0, inner, 1, mpSyncPayload.length);
        byte[] encrypted = s.crypto.encrypt(inner);
        return encrypted != null && NativeMpP2pBridge.send(s.agentId, encrypted);
    }

    public void sendKeepalive(UUID peerId) {
        Session s = sessions.get(peerId);
        if (s != null && s.crypto != null && s.iceConnected) {
            sendPing(s);
        }
    }

    public void startProbe(UUID localId, UUID peerId) {
        if (localId == null || peerId == null || !NativeMpP2pBridge.isAvailable()) {
            return;
        }
        if (sessions.containsKey(peerId)) {
            return;
        }
        // 确定性角色分配避免双向 Offer 冲突（glare）
        if (localId.compareTo(peerId) >= 0) {
            return;
        }
        long gen = currentGeneration(peerId);
        stunProber.probeTopAsync(
                serverHost,
                serverStunPort,
                ConfigManager.getMpCustomStunServers(),
                IMultiplayerConfig.DEFAULT_DOMESTIC_STUN_SERVERS,
                MULTI_STUN_COUNT
        ).thenAccept(endpoints -> pendingProbes.offer(
                new PendingProbe(peerId, gen, endpoints != null ? endpoints : List.of())));
    }

    private static long createAgentForStuns(List<MpStunProber.StunEndpoint> stuns) {
        if (stuns == null || stuns.isEmpty()) {
            return NativeMpP2pBridge.createAgent(null, 0);
        }
        String[] hosts = new String[stuns.size()];
        int[] ports = new int[stuns.size()];
        for (int i = 0; i < stuns.size(); i++) {
            MpStunProber.StunEndpoint ep = stuns.get(i);
            hosts[i] = ep.host();
            ports[i] = ep.port();
        }
        return NativeMpP2pBridge.createAgentWithStuns(hosts, ports);
    }

    private static String formatStunSummary(List<MpStunProber.StunEndpoint> stuns) {
        if (stuns == null || stuns.isEmpty()) {
            return "none";
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < stuns.size(); i++) {
            if (i > 0) sb.append(',');
            sb.append(stuns.get(i).host()).append(':').append(stuns.get(i).port());
        }
        return sb.toString();
    }

    private void startPendingProbes(Callback callback) {
        PendingProbe pending;
        while ((pending = pendingProbes.poll()) != null) {
            if (pending.generation() != currentGeneration(pending.peerId())) {
                continue;
            }
            if (sessions.containsKey(pending.peerId())) {
                continue;
            }
            if (pending.stuns().isEmpty() && !MpStunProber.isPrivateOrLoopbackHost(serverHost)) {
                LOGGER.info("[联机P2P] 服务器与公共 STUN 均无 UDP 响应（可能封禁 UDP），自动降级为 MC 服务端 TCP 中转 peer={}",
                        pending.peerId());
                callback.onDirectFailed(pending.peerId(), System.currentTimeMillis());
                continue;
            }
            long agentId = createAgentForStuns(pending.stuns());
            if (agentId <= 0L) {
                continue;
            }
            Session s = new Session(pending.peerId(), agentId);
            byte[] key = MpP2pCrypto.generateSessionKey();
            s.crypto = new MpP2pCrypto(key, true);
            if (sessions.putIfAbsent(pending.peerId(), s) != null) {
                NativeMpP2pBridge.destroyAgent(agentId);
                continue;
            }
            String sdp = NativeMpP2pBridge.getLocalDescription(agentId);
            if (sdp == null || sdp.isEmpty()) {
                teardown(pending.peerId(), false);
                continue;
            }
            byte[] sdpBytes = sdp.getBytes(StandardCharsets.UTF_8);
            byte[] body = new byte[MpP2pCrypto.KEY_BYTES + sdpBytes.length];
            System.arraycopy(key, 0, body, 0, MpP2pCrypto.KEY_BYTES);
            System.arraycopy(sdpBytes, 0, body, MpP2pCrypto.KEY_BYTES, sdpBytes.length);
            sendSignal(pending.peerId(), SUB_OFFER, body);
            NativeMpP2pBridge.gatherCandidates(agentId);
            LOGGER.info("[联机P2P] 已向 {} 发起 OFFER (stuns={})",
                    pending.peerId(), formatStunSummary(pending.stuns()));
        }

        PendingAnswer answer;
        while ((answer = pendingAnswers.poll()) != null) {
            if (answer.generation() != currentGeneration(answer.peerId())) {
                continue;
            }
            if (!ConfigManager.isMpSyncEnabled() || !ConfigManager.isMpP2pEnabled()) {
                continue;
            }
            if (answer.stuns().isEmpty() && !MpStunProber.isPrivateOrLoopbackHost(serverHost)) {
                LOGGER.info("[联机P2P] 未探测到可用 UDP STUN（可能封禁 UDP），通知对端降级为 TCP 中转 peer={}",
                        answer.peerId());
                sendSignal(answer.peerId(), SUB_TEARDOWN, new byte[0]);
                callback.onDirectFailed(answer.peerId(), System.currentTimeMillis());
                continue;
            }
            completeAnswer(answer.peerId(), answer.key(), answer.remoteSdp(), answer.stuns(), callback);
        }
    }

    private void completeAnswer(UUID senderId, byte[] key, String remoteSdp,
                                List<MpStunProber.StunEndpoint> stuns, Callback callback) {
        long agentId = createAgentForStuns(stuns);
        if (agentId <= 0L) return;
        Session s = new Session(senderId, agentId);
        s.crypto = new MpP2pCrypto(key, false);
        Session prev = sessions.put(senderId, s);
        if (prev != null) {
            NativeMpP2pBridge.destroyAgent(prev.agentId);
        }
        if (!NativeMpP2pBridge.setRemoteDescription(agentId, remoteSdp)) {
            LOGGER.warn("[联机P2P] setRemoteDescription(OFFER) 失败，回退中转 peer={}", senderId);
            teardown(senderId, true);
            callback.onDirectFailed(senderId, System.currentTimeMillis());
            return;
        }
        PendingSignals buffered = pendingSignals.remove(senderId);
        if (buffered != null && buffered.generation == currentGeneration(senderId)) {
            for (String cand : buffered.candidates) {
                NativeMpP2pBridge.addRemoteCandidate(agentId, cand);
            }
            if (buffered.gatherDone) {
                NativeMpP2pBridge.setRemoteGatheringDone(agentId);
            }
        }
        String answerSdp = NativeMpP2pBridge.getLocalDescription(agentId);
        if (answerSdp != null && !answerSdp.isEmpty()) {
            sendSignal(senderId, SUB_ANSWER, answerSdp.getBytes(StandardCharsets.UTF_8));
            NativeMpP2pBridge.gatherCandidates(agentId);
            LOGGER.info("[联机P2P] 已向 {} 回复 ANSWER (stuns={})",
                    senderId, formatStunSummary(stuns));
        }
    }

    public void handleSignal(UUID senderId, byte[] packet, Callback callback) {
        if (senderId == null || packet == null || packet.length < 18
                || packet[0] != MpSyncProtocol.TYPE_P2P_SIGNAL) {
            return;
        }
        if (!ConfigManager.isMpSyncEnabled() || !ConfigManager.isMpP2pEnabled()) {
            return;
        }
        byte subType = packet[17];
        int bodyLen = packet.length - 18;
        byte[] body = new byte[bodyLen];
        if (bodyLen > 0) {
            System.arraycopy(packet, 18, body, 0, bodyLen);
        }

        switch (subType) {
            case SUB_OFFER -> {
                if (body.length <= MpP2pCrypto.KEY_BYTES) return;
                byte[] key = new byte[MpP2pCrypto.KEY_BYTES];
                System.arraycopy(body, 0, key, 0, MpP2pCrypto.KEY_BYTES);
                String remoteSdp = new String(body, MpP2pCrypto.KEY_BYTES,
                        body.length - MpP2pCrypto.KEY_BYTES, StandardCharsets.UTF_8);
                teardown(senderId, false);
                long gen = currentGeneration(senderId);
                List<MpStunProber.StunEndpoint> stuns =
                        stunProber.getCachedTop(System.currentTimeMillis(), MULTI_STUN_COUNT);
                if (!stuns.isEmpty()) {
                    completeAnswer(senderId, key, remoteSdp, stuns, callback);
                } else {
                    pendingSignals.put(senderId, new PendingSignals(gen));
                    stunProber.probeTopAsync(
                            serverHost,
                            serverStunPort,
                            ConfigManager.getMpCustomStunServers(),
                            IMultiplayerConfig.DEFAULT_DOMESTIC_STUN_SERVERS,
                            MULTI_STUN_COUNT
                    ).thenAccept(endpoints -> pendingAnswers.offer(
                            new PendingAnswer(senderId, gen, key, remoteSdp,
                                    endpoints != null ? endpoints : List.of())));
                }
            }
            case SUB_ANSWER -> {
                Session s = sessions.get(senderId);
                if (s != null) {
                    String answerSdp = new String(body, StandardCharsets.UTF_8);
                    boolean ok = NativeMpP2pBridge.setRemoteDescription(s.agentId, answerSdp);
                    if (!ok) {
                        LOGGER.warn("[联机P2P] setRemoteDescription(ANSWER) 失败，回退中转 peer={}", senderId);
                        teardown(senderId, true);
                        callback.onDirectFailed(senderId, System.currentTimeMillis());
                    }
                }
            }
            case SUB_CANDIDATE -> {
                Session s = sessions.get(senderId);
                String cand = new String(body, StandardCharsets.UTF_8);
                if (s != null) {
                    NativeMpP2pBridge.addRemoteCandidate(s.agentId, cand);
                } else {
                    PendingSignals buf = pendingSignals.get(senderId);
                    if (buf != null && buf.generation == currentGeneration(senderId)
                            && buf.candidates.size() < MAX_BUFFERED_CANDIDATES) {
                        buf.candidates.add(cand);
                    }
                }
            }
            case SUB_GATHER_DONE -> {
                Session s = sessions.get(senderId);
                if (s != null) {
                    NativeMpP2pBridge.setRemoteGatheringDone(s.agentId);
                } else {
                    PendingSignals buf = pendingSignals.get(senderId);
                    if (buf != null && buf.generation == currentGeneration(senderId)) {
                        buf.gatherDone = true;
                    }
                }
            }
            case SUB_TEARDOWN -> {
                LOGGER.info("[联机P2P] 收到对端 {} 的拆除通知，降级回中转", senderId);
                teardown(senderId, false);
                callback.onDirectFailed(senderId, System.currentTimeMillis());
            }
            default -> { }
        }
    }

    public void poll(long nowMs, Callback callback) {
        startPendingProbes(callback);
        if (sessions.isEmpty()) {
            return;
        }
        for (Session s : sessions.values()) {
            List<NativeMpP2pBridge.P2pEvent> events = NativeMpP2pBridge.drainEvents(s.agentId, 64);
            for (NativeMpP2pBridge.P2pEvent ev : events) {
                if (ev instanceof NativeMpP2pBridge.P2pEvent.Candidate c) {
                    sendSignal(s.peerId, SUB_CANDIDATE, c.sdp().getBytes(StandardCharsets.UTF_8));
                } else if (ev instanceof NativeMpP2pBridge.P2pEvent.GatheringDone) {
                    sendSignal(s.peerId, SUB_GATHER_DONE, new byte[0]);
                } else if (ev instanceof NativeMpP2pBridge.P2pEvent.StateChanged sc) {
                    if (sc.state() == NativeMpP2pBridge.STATE_CONNECTED
                            || sc.state() == NativeMpP2pBridge.STATE_COMPLETED) {
                        if (!s.iceConnected) {
                            s.iceConnected = true;
                            s.lastPongReceivedMs = nowMs;
                            LOGGER.info("[联机P2P] ICE 已连通 peer={} state={}，发送加密 Ping 验证", s.peerId, sc.state());
                            sendPing(s, nowMs);
                        }
                    } else if (sc.state() == NativeMpP2pBridge.STATE_FAILED) {
                        LOGGER.warn("[联机P2P] ICE 连接失败 peer={}，回退中转", s.peerId);
                        teardown(s.peerId, false);
                        callback.onDirectFailed(s.peerId, nowMs);
                        break;
                    }
                } else if (ev instanceof NativeMpP2pBridge.P2pEvent.Data d) {
                    handleEncryptedPacket(s, d.bytes(), nowMs, callback);
                }
            }
            if (!sessions.containsKey(s.peerId)) {
                continue;
            }
            if (s.iceConnected) {
                if (!s.verified && nowMs - s.lastPingSentMs >= UNVERIFIED_PING_RETRY_MS) {
                    sendPing(s, nowMs);
                } else if (s.verified && nowMs - s.lastPingSentMs >= VERIFIED_PING_REFRESH_MS) {
                    sendPing(s, nowMs);
                }
                if (s.verified && s.lastPongReceivedMs > 0L
                        && nowMs - s.lastPongReceivedMs >= DEAD_PEER_TIMEOUT_MS) {
                    LOGGER.warn("[联机P2P] 对端 {} 超过 15s 未响应加密 Pong，回退中转", s.peerId);
                    teardown(s.peerId, true);
                    callback.onDirectFailed(s.peerId, nowMs);
                }
            }
        }
    }

    private void handleEncryptedPacket(Session s, byte[] encrypted, long nowMs, Callback callback) {
        if (s.crypto == null) return;
        byte[] plain = s.crypto.decrypt(encrypted);
        if (plain == null || plain.length < 1) {
            MpSyncMetrics.getInstance().recordDropped();
            return;
        }
        byte frameType = plain[0];
        if (frameType == FRAME_PING && plain.length >= 9) {
            byte[] pong = new byte[9];
            pong[0] = FRAME_PONG;
            System.arraycopy(plain, 1, pong, 1, 8);
            byte[] enc = s.crypto.encrypt(pong);
            if (enc != null) NativeMpP2pBridge.send(s.agentId, enc);
        } else if (frameType == FRAME_PONG && plain.length >= 9) {
            long sentNanos = ByteBuffer.wrap(plain, 1, 8).order(ByteOrder.BIG_ENDIAN).getLong();
            long rttMs = Math.max(0L, (System.nanoTime() - sentNanos) / 1_000_000L);
            s.lastRttMs = s.lastRttMs < 0L ? rttMs : (s.lastRttMs * 3 + rttMs) / 4;
            s.lastPongReceivedMs = nowMs;
            if (!s.verified) {
                s.verified = true;
                LOGGER.info("[联机P2P] 加密直连验证成功 peer={} rtt={}ms", s.peerId, s.lastRttMs);
                callback.onDirectVerified(s.peerId, nowMs);
            }
        } else if (frameType == FRAME_DATA && plain.length > 1) {
            byte[] inner = new byte[plain.length - 1];
            System.arraycopy(plain, 1, inner, 0, inner.length);
            callback.onDecryptedData(s.peerId, inner);
        }
    }

    private void sendPing(Session s) {
        sendPing(s, System.currentTimeMillis());
    }

    private void sendPing(Session s, long nowMs) {
        s.lastPingSentMs = nowMs;
        ByteBuffer ping = ByteBuffer.allocate(9).order(ByteOrder.BIG_ENDIAN);
        ping.put(FRAME_PING);
        ping.putLong(System.nanoTime());
        byte[] enc = s.crypto.encrypt(ping.array());
        if (enc != null) {
            NativeMpP2pBridge.send(s.agentId, enc);
        }
    }

    public void teardown(UUID peerId, boolean notifyRemote) {
        if (peerId == null) {
            return;
        }
        bumpGeneration(peerId);
        pendingProbes.removeIf(p -> peerId.equals(p.peerId()));
        pendingAnswers.removeIf(a -> peerId.equals(a.peerId()));
        pendingSignals.remove(peerId);
        Session removed = sessions.remove(peerId);
        if (removed != null) {
            if (notifyRemote) {
                sendSignal(peerId, SUB_TEARDOWN, new byte[0]);
            }
            NativeMpP2pBridge.destroyAgent(removed.agentId);
        }
    }

    public void clear() {
        pendingProbes.clear();
        pendingAnswers.clear();
        pendingSignals.clear();
        for (UUID peerId : sessions.keySet()) {
            teardown(peerId, false);
        }
        sessions.clear();
        peerGenerations.clear();
    }

    private void sendSignal(UUID targetId, byte subType, byte[] body) {
        Consumer<byte[]> sender = signalSender;
        if (sender == null) return;
        int len = 18 + body.length;
        if (len > MpSyncProtocol.MAX_PACKET_BYTES) {
            LOGGER.warn("[联机P2P] 信令包超限丢弃 subType={} len={}", subType, len);
            return;
        }
        ByteBuffer buf = ByteBuffer.allocate(len).order(ByteOrder.BIG_ENDIAN);
        buf.put(MpSyncProtocol.TYPE_P2P_SIGNAL);
        buf.putLong(targetId.getMostSignificantBits());
        buf.putLong(targetId.getLeastSignificantBits());
        buf.put(subType);
        buf.put(body);
        sender.accept(buf.array());
    }

    public static UUID extractSignalTarget(byte[] packet) {
        if (packet == null || packet.length < 18 || packet[0] != MpSyncProtocol.TYPE_P2P_SIGNAL) {
            return null;
        }
        ByteBuffer buf = ByteBuffer.wrap(packet, 1, 16).order(ByteOrder.BIG_ENDIAN);
        return new UUID(buf.getLong(), buf.getLong());
    }

    public void forEachActiveSession(BiConsumer<UUID, Boolean> consumer) {
        sessions.forEach((id, s) -> consumer.accept(id, s.verified));
    }
}
