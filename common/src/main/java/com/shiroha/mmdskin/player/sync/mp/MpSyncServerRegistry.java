/* 文件职责：服务端多人联机同步能力登记、双向开关校验、令牌桶限速与中转转发路由。 */
package com.shiroha.mmdskin.player.sync.mp;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 服务端联机同步路由与限速中心（纯 Java 实现，Fabric / NeoForge 双端共享）。
 */
public final class MpSyncServerRegistry {
    private static final double MAX_TOKENS = 45.0;
    private static final double REFILL_PER_SEC = 30.0;
    private static final double MAX_HELLO_TOKENS = 4.0;
    private static final double HELLO_REFILL_PER_SEC = 1.0;
    private static final double MAX_DICT_TOKENS = 4.0;
    private static final double DICT_REFILL_PER_SEC = 1.0;
    private static final double MAX_SIGNAL_TOKENS = 24.0;
    private static final double SIGNAL_REFILL_PER_SEC = 12.0;

    @FunctionalInterface
    public interface PacketSender {
        void send(UUID targetPlayer, UUID senderPlayer, byte[] data);
    }

    @FunctionalInterface
    public interface PairInRangePredicate {
        boolean inRange(UUID sender, UUID receiver);
    }

    private static final class TokenBucket {
        private final double maxTokens;
        private final double refillPerSec;
        private double tokens;
        private long lastRefillMs;

        TokenBucket(double maxTokens, double refillPerSec, long nowMs) {
            this.maxTokens = maxTokens;
            this.refillPerSec = refillPerSec;
            this.tokens = maxTokens;
            this.lastRefillMs = nowMs;
        }

        synchronized boolean tryConsume(long nowMs) {
            double elapsedSec = Math.max(0.0, (nowMs - lastRefillMs) / 1000.0);
            tokens = Math.min(maxTokens, tokens + elapsedSec * refillPerSec);
            lastRefillMs = nowMs;
            if (tokens < 1.0) {
                return false;
            }
            tokens -= 1.0;
            return true;
        }
    }

    private static final class PeerEntry {
        volatile MpSyncProtocol.Capabilities caps = MpSyncProtocol.Capabilities.DISABLED;
        volatile boolean helloReceived;
        volatile byte[] lastBoneDict;
        final TokenBucket highFreqBucket;
        final TokenBucket helloBucket;
        final TokenBucket dictBucket;
        final TokenBucket signalBucket;

        PeerEntry(long nowMs) {
            this.highFreqBucket = new TokenBucket(MAX_TOKENS, REFILL_PER_SEC, nowMs);
            this.helloBucket = new TokenBucket(MAX_HELLO_TOKENS, HELLO_REFILL_PER_SEC, nowMs);
            this.dictBucket = new TokenBucket(MAX_DICT_TOKENS, DICT_REFILL_PER_SEC, nowMs);
            this.signalBucket = new TokenBucket(MAX_SIGNAL_TOKENS, SIGNAL_REFILL_PER_SEC, nowMs);
        }

        boolean tryConsume(long nowMs) {
            return highFreqBucket.tryConsume(nowMs);
        }
    }

    private final Map<UUID, PeerEntry> peers = new ConcurrentHashMap<>();
    private volatile int serverStunPort;

    public void setServerStunPort(int port) {
        this.serverStunPort = Math.clamp(port, 0, 65535);
    }

    public int getServerStunPort() {
        return serverStunPort;
    }

    public void handlePacket(UUID sender, byte[] data, long nowMs,
                             PairInRangePredicate inRange, PacketSender senderFn) {
        if (sender == null || data == null || data.length == 0
                || data.length > MpSyncProtocol.MAX_PACKET_BYTES) {
            return;
        }
        byte type = MpSyncProtocol.peekType(data);
        if (type == MpSyncProtocol.TYPE_HELLO) {
            handleHello(sender, data, nowMs, senderFn);
            return;
        }
        if (type == MpSyncProtocol.TYPE_P2P_SIGNAL) {
            handleDirectedSignal(sender, data, nowMs, senderFn);
            return;
        }
        if (!MpSyncProtocol.isRelayableType(type)) {
            return;
        }

        PeerEntry entry = peers.get(sender);
        if (entry == null) {
            return;
        }
        MpSyncProtocol.Capabilities senderCaps = entry.caps;
        if (type == MpSyncProtocol.TYPE_PEER_RESET) {
            broadcastToEligible(sender, senderCaps, type, data, null, senderFn);
            return;
        }
        if (!senderCaps.syncEnabled()) {
            return;
        }
        if (MpSyncProtocol.isHighFrequencyType(type) && !entry.tryConsume(nowMs)) {
            return;
        }
        if (type == MpSyncProtocol.TYPE_BONE_DICT) {
            if (!entry.dictBucket.tryConsume(nowMs)) {
                return;
            }
            entry.lastBoneDict = data.clone();
        }
        broadcastToEligible(sender, senderCaps, type, data, inRange, senderFn);
    }

    private void handleHello(UUID sender, byte[] data, long nowMs, PacketSender senderFn) {
        MpSyncProtocol.Capabilities caps = MpSyncCodec.decodeHello(data);
        if (caps == null) {
            return;
        }
        PeerEntry entry = peers.computeIfAbsent(sender, id -> new PeerEntry(nowMs));
        if (!entry.helloBucket.tryConsume(nowMs)) {
            return;
        }
        boolean isFirstHello = !entry.helloReceived;
        MpSyncProtocol.Capabilities prev = entry.caps;
        entry.helloReceived = true;
        entry.caps = caps;
        if (!isFirstHello && caps.equals(prev)) {
            return;
        }
        if (isFirstHello && serverStunPort > 0) {
            senderFn.send(sender, MpSyncProtocol.SERVER_SENDER_UUID,
                    MpSyncCodec.encodeServerMeta(serverStunPort));
        }

        // 广播最新 HELLO 给其他已登记玩家，让双方感知彼此开关状态
        byte[] initialReset = isFirstHello ? MpSyncCodec.encodePeerReset() : null;
        for (Map.Entry<UUID, PeerEntry> other : peers.entrySet()) {
            UUID otherId = other.getKey();
            if (otherId.equals(sender)) continue;
            // 新会话首次登记时先下发一次 PEER_RESET 兜底，防止异常掉线后重连残留旧姿态序号丢帧
            if (initialReset != null) {
                senderFn.send(otherId, sender, initialReset);
            }
            senderFn.send(otherId, sender, data);
            // 同时把其他人的 HELLO 回推给刚上报的玩家
            byte[] otherHello = MpSyncCodec.encodeHello(other.getValue().caps);
            senderFn.send(sender, otherId, otherHello);
            // 若双方均已开启，把对方缓存的骨名字典补推给新人
            if (caps.canSyncBonesWith(other.getValue().caps)) {
                byte[] otherDict = other.getValue().lastBoneDict;
                if (otherDict != null) {
                    senderFn.send(sender, otherId, otherDict);
                }
                if (entry.lastBoneDict != null) {
                    senderFn.send(otherId, sender, entry.lastBoneDict);
                }
            }
        }

        // 若从开切到关：立刻通知所有人清除此人的远端骨骼覆盖
        if (prev.syncEnabled() && !caps.syncEnabled()) {
            entry.lastBoneDict = null;
            byte[] reset = MpSyncCodec.encodePeerReset();
            for (UUID otherId : peers.keySet()) {
                if (!otherId.equals(sender)) {
                    senderFn.send(otherId, sender, reset);
                }
            }
        }
    }

    private void handleDirectedSignal(UUID sender, byte[] data, long nowMs, PacketSender senderFn) {
        UUID target = MpP2pCoordinator.extractSignalTarget(data);
        if (target == null || target.equals(sender)) {
            return;
        }
        PeerEntry senderEntry = peers.get(sender);
        PeerEntry targetEntry = peers.get(target);
        if (senderEntry == null || targetEntry == null) {
            return;
        }
        if (!senderEntry.signalBucket.tryConsume(nowMs)) {
            return;
        }
        if (!senderEntry.caps.canP2pWith(targetEntry.caps)) {
            return;
        }
        // 仅定向转发给目标玩家，绝不广播给无关第三方（保护候选 IP 隐私）
        senderFn.send(target, sender, data);
    }

    private void broadcastToEligible(UUID sender, MpSyncProtocol.Capabilities senderCaps,
                                     byte type, byte[] data, PairInRangePredicate inRange,
                                     PacketSender senderFn) {
        for (Map.Entry<UUID, PeerEntry> other : peers.entrySet()) {
            UUID target = other.getKey();
            if (target.equals(sender)) continue;
            MpSyncProtocol.Capabilities targetCaps = other.getValue().caps;
            if (!isPairEligible(type, senderCaps, targetCaps)) {
                continue;
            }
            if (inRange != null && MpSyncProtocol.isHighFrequencyType(type)
                    && !inRange.inRange(sender, target)) {
                continue;
            }
            senderFn.send(target, sender, data);
        }
    }

    private static boolean isPairEligible(byte type, MpSyncProtocol.Capabilities a,
                                          MpSyncProtocol.Capabilities b) {
        return switch (type) {
            case MpSyncProtocol.TYPE_PEER_RESET -> true;
            case MpSyncProtocol.TYPE_BONE_DICT, MpSyncProtocol.TYPE_POSE_FRAME -> a.canSyncBonesWith(b);
            case MpSyncProtocol.TYPE_MORPH_FRAME -> a.canSyncMorphsWith(b);
            case MpSyncProtocol.TYPE_RAGDOLL_START,
                 MpSyncProtocol.TYPE_RAGDOLL_POSE,
                 MpSyncProtocol.TYPE_RAGDOLL_FREEZE,
                 MpSyncProtocol.TYPE_RAGDOLL_REMOVE -> a.canSyncRagdollWith(b);
            default -> false;
        };
    }

    public MpSyncProtocol.Capabilities getCapabilities(UUID playerId) {
        PeerEntry entry = peers.get(playerId);
        return entry == null ? MpSyncProtocol.Capabilities.DISABLED : entry.caps;
    }

    public void onPlayerLeave(UUID playerId) {
        onPlayerLeave(playerId, null);
    }

    public void onPlayerLeave(UUID playerId, PacketSender senderFn) {
        if (playerId == null) {
            return;
        }
        peers.remove(playerId);
        if (senderFn != null) {
            byte[] reset = MpSyncCodec.encodePeerReset();
            for (UUID otherId : peers.keySet()) {
                if (!otherId.equals(playerId)) {
                    senderFn.send(otherId, playerId, reset);
                }
            }
        }
    }

    public void clear() {
        peers.clear();
        serverStunPort = 0;
    }
}
