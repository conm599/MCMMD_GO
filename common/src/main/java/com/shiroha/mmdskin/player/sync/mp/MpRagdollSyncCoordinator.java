/* 文件职责：管理多人联机 16 段布娃娃初态/位姿缓存、本地发送、远端映射与骨骼索引复用缓冲。 */
package com.shiroha.mmdskin.player.sync.mp;

import com.shiroha.mmdskin.bridge.NativeMpSyncBridge;
import com.shiroha.mmdskin.config.ConfigManager;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.LongFunction;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

/**
 * 独立于玩家实时骨骼姿态流的多人布娃娃同步子协调器。
 *
 * <p>复用固定长度 scratch 数组避免在高频调用下产生额外堆分配。
 */
final class MpRagdollSyncCoordinator {
    private static final Logger LOGGER = LogManager.getLogger();

    /** 与 rust_engine::ragdoll::spec::BODY_PARTS 顺序严格一致的 16 段主骨候选名。 */
    static final String[][] RAGDOLL_BODY_BONE_CANDIDATES = {
            {"センター", "腰", "下半身"},
            {"上半身"},
            {"上半身2", "上半身3"},
            {"頭"},
            {"左腕"}, {"左ひじ", "左肘"}, {"左手首"},
            {"右腕"}, {"右ひじ", "右肘"}, {"右手首"},
            {"左足"}, {"左ひざ", "左膝"}, {"左足首"},
            {"右足"}, {"右ひざ", "右膝"}, {"右足首"}
    };

    static final long REMOTE_START_MAX_AGE_MS = 4_000L;
    static final long REMOTE_START_EARLY_SKEW_MS = 1_500L;

    private record RemoteCorpseKey(UUID owner, int corpseSyncId) {}

    private record PendingRagdollStart(MpSyncCodec.RagdollStart start, long receivedAtMs) {}

    private final BooleanSupplier transportAvailable;
    private final Consumer<byte[]> rawSender;
    private final LongFunction<List<String>> boneNamesLoader;

    private final Map<UUID, PendingRagdollStart> pendingRemoteRagdollStarts = new ConcurrentHashMap<>();
    private final Map<RemoteCorpseKey, MpSyncCodec.RagdollPoseFrame> remoteRagdollPoses = new ConcurrentHashMap<>();
    private final Map<UUID, Integer> remotePlayerActiveCorpse = new ConcurrentHashMap<>();
    private final Map<Long, int[]> cachedRagdollBoneMaps = new ConcurrentHashMap<>();
    private final Object ragdollScratchLock = new Object();
    private final float[] ragdollPoseFlatBuf = new float[MpSyncProtocol.RAGDOLL_BODY_COUNT * 7];
    private final int[] ragdollApplyIdx = new int[MpSyncProtocol.RAGDOLL_BODY_COUNT];
    private final float[] ragdollApplyPoses7 = new float[MpSyncProtocol.RAGDOLL_BODY_COUNT * 7];

    MpRagdollSyncCoordinator(BooleanSupplier transportAvailable,
                             Consumer<byte[]> rawSender,
                             LongFunction<List<String>> boneNamesLoader) {
        this.transportAvailable = transportAvailable;
        this.rawSender = rawSender;
        this.boneNamesLoader = boneNamesLoader;
    }

    void storeRemoteStart(UUID senderId, MpSyncCodec.RagdollStart start) {
        storeRemoteStart(senderId, start, System.currentTimeMillis());
    }

    void storeRemoteStart(UUID senderId, MpSyncCodec.RagdollStart start, long receivedAtMs) {
        if (senderId == null || start == null) {
            return;
        }
        pendingRemoteRagdollStarts.put(senderId, new PendingRagdollStart(start, receivedAtMs));
        remotePlayerActiveCorpse.put(senderId, start.corpseSyncId());
    }

    void storeRemotePose(UUID senderId, MpSyncCodec.RagdollPoseFrame frame) {
        if (senderId == null || frame == null) {
            return;
        }
        remoteRagdollPoses.put(new RemoteCorpseKey(senderId, frame.corpseSyncId()), frame);
        remotePlayerActiveCorpse.put(senderId, frame.corpseSyncId());
    }

    void removeRemote(UUID senderId, int corpseId) {
        if (senderId == null) {
            return;
        }
        pendingRemoteRagdollStarts.computeIfPresent(senderId,
                (id, existing) -> existing.start().corpseSyncId() == corpseId ? null : existing);
        remoteRagdollPoses.remove(new RemoteCorpseKey(senderId, corpseId));
        remotePlayerActiveCorpse.remove(senderId, corpseId);
    }

    MpSyncCodec.RagdollStart pollRemoteStartUnchecked(UUID playerId) {
        if (playerId == null) {
            return null;
        }
        PendingRagdollStart pending = pendingRemoteRagdollStarts.remove(playerId);
        return pending == null ? null : pending.start();
    }

    MpSyncCodec.RagdollStart pollRemoteStartForDeath(UUID playerId, long corpseDeathTimeMs, long nowMs) {
        if (playerId == null) {
            return null;
        }
        PendingRagdollStart pending = pendingRemoteRagdollStarts.get(playerId);
        if (pending == null) {
            return null;
        }
        long ageMs = nowMs - pending.receivedAtMs();
        boolean expired = ageMs > REMOTE_START_MAX_AGE_MS;
        boolean fromPreviousDeath = pending.receivedAtMs() < corpseDeathTimeMs - REMOTE_START_EARLY_SKEW_MS;
        if (expired || fromPreviousDeath) {
            // 仅在值未被新包覆盖时移除，避免误删并发到达的当前死亡新包
            if (pendingRemoteRagdollStarts.remove(playerId, pending)) {
                LOGGER.info("[Ragdoll] 丢弃过期远端初态包: player={} startId={} ageMs={} fromPreviousDeath={}",
                        playerId, pending.start().corpseSyncId(), ageMs, fromPreviousDeath);
            }
            return null;
        }
        return pendingRemoteRagdollStarts.remove(playerId, pending) ? pending.start() : null;
    }

    MpSyncCodec.RagdollStart peekRemoteStartUnchecked(UUID playerId) {
        if (playerId == null) {
            return null;
        }
        PendingRagdollStart pending = pendingRemoteRagdollStarts.get(playerId);
        return pending == null ? null : pending.start();
    }

    void clearRemoteState(UUID playerId) {
        pendingRemoteRagdollStarts.remove(playerId);
        remotePlayerActiveCorpse.remove(playerId);
        remoteRagdollPoses.keySet().removeIf(key -> playerId.equals(key.owner()));
    }

    void clearAll() {
        pendingRemoteRagdollStarts.clear();
        remoteRagdollPoses.clear();
        remotePlayerActiveCorpse.clear();
        cachedRagdollBoneMaps.clear();
    }

    void publishLocalPose(int corpseSyncId, long modelHandle, int seq, boolean frozen) {
        if (!transportAvailable.getAsBoolean()
                || !ConfigManager.isMpSyncEnabled()
                || !ConfigManager.isMpSyncRagdoll()) {
            return;
        }
        List<MpSyncCodec.RagdollBodyPose> bodies;
        synchronized (ragdollScratchLock) {
            int mask = NativeMpSyncBridge.getRagdollBodyPoses(modelHandle, ragdollPoseFlatBuf);
            if (mask == 0) {
                return;
            }
            bodies = new ArrayList<>(MpSyncProtocol.RAGDOLL_BODY_COUNT);
            for (int i = 0; i < MpSyncProtocol.RAGDOLL_BODY_COUNT; i++) {
                if ((mask & (1 << i)) == 0) continue;
                int base = i * 7;
                bodies.add(new MpSyncCodec.RagdollBodyPose(
                        i, ragdollPoseFlatBuf[base], ragdollPoseFlatBuf[base + 1], ragdollPoseFlatBuf[base + 2],
                        ragdollPoseFlatBuf[base + 3], ragdollPoseFlatBuf[base + 4], ragdollPoseFlatBuf[base + 5], ragdollPoseFlatBuf[base + 6]));
            }
        }
        rawSender.accept(MpSyncCodec.encodeRagdollPose(
                new MpSyncCodec.RagdollPoseFrame(corpseSyncId, seq, frozen, bodies)));
    }

    void publishLocalStart(int corpseSyncId, double x, double y, double z,
                           float yawRadians, float modelHeightUnits) {
        if (!transportAvailable.getAsBoolean()
                || !ConfigManager.isMpSyncEnabled()
                || !ConfigManager.isMpSyncRagdoll()) {
            return;
        }
        rawSender.accept(MpSyncCodec.encodeRagdollStart(
                new MpSyncCodec.RagdollStart(corpseSyncId, x, y, z, yawRadians, modelHeightUnits)));
    }

    void publishLocalStart(int corpseSyncId, double x, double y, double z,
                           float yawRadians, float modelHeightUnits,
                           float velX, float velY, float velZ,
                           float jointStrength,
                           float friction, float restitution,
                           float linearDamping, float angularDamping,
                           float gravityMultiplier,
                           float randomSeed) {
        if (!transportAvailable.getAsBoolean()
                || !ConfigManager.isMpSyncEnabled()
                || !ConfigManager.isMpSyncRagdoll()) {
            return;
        }
        byte[] encoded = MpSyncCodec.encodeRagdollStart(new MpSyncCodec.RagdollStart(
                corpseSyncId, x, y, z, yawRadians, modelHeightUnits,
                true, velX, velY, velZ,
                jointStrength, friction, restitution, linearDamping, angularDamping,
                gravityMultiplier, randomSeed));
        rawSender.accept(encoded);
        LOGGER.info("[Ragdoll] 发送倒地初态包: syncId={} bytes={} hasPhysics=true pos=({}, {}, {})",
                corpseSyncId, encoded.length,
                String.format(java.util.Locale.ROOT, "%.2f", x),
                String.format(java.util.Locale.ROOT, "%.2f", y),
                String.format(java.util.Locale.ROOT, "%.2f", z));
    }

    void publishLocalRemove(int corpseSyncId) {
        if (!transportAvailable.getAsBoolean() || !ConfigManager.isMpSyncEnabled()) {
            return;
        }
        rawSender.accept(MpSyncCodec.encodeRagdollRemove(corpseSyncId));
    }

    MpSyncCodec.RagdollPoseFrame getRemotePose(UUID ownerId, int corpseSyncId) {
        if (ownerId == null) {
            return null;
        }
        return remoteRagdollPoses.get(new RemoteCorpseKey(ownerId, corpseSyncId));
    }

    MpSyncCodec.RagdollPoseFrame getRemotePose(int corpseSyncId) {
        for (Map.Entry<RemoteCorpseKey, MpSyncCodec.RagdollPoseFrame> entry : remoteRagdollPoses.entrySet()) {
            if (entry.getKey().corpseSyncId() == corpseSyncId) {
                return entry.getValue();
            }
        }
        return null;
    }

    MpSyncCodec.RagdollPoseFrame getActiveRemotePose(UUID playerId) {
        Integer corpseId = remotePlayerActiveCorpse.get(playerId);
        return corpseId == null ? null : remoteRagdollPoses.get(new RemoteCorpseKey(playerId, corpseId));
    }

    boolean applyRemotePose(long targetModelHandle, MpSyncCodec.RagdollPoseFrame frame, float posScaleRatio) {
        if (targetModelHandle <= 0L || frame == null || frame.bodies().isEmpty()) {
            return false;
        }
        float scale = Float.isFinite(posScaleRatio) && posScaleRatio > 0.0f
                ? Math.clamp(posScaleRatio, 0.25f, 4.0f)
                : 1.0f;
        int[] boneMap = cachedRagdollBoneMaps.computeIfAbsent(targetModelHandle, this::buildRagdollBoneMap);
        synchronized (ragdollScratchLock) {
            int count = 0;
            for (MpSyncCodec.RagdollBodyPose b : frame.bodies()) {
                int bi = b.bodyIndex();
                if (bi < 0 || bi >= boneMap.length || boneMap[bi] < 0 || count >= ragdollApplyIdx.length) {
                    continue;
                }
                ragdollApplyIdx[count] = boneMap[bi];
                int base = count * 7;
                ragdollApplyPoses7[base] = b.px() * scale;
                ragdollApplyPoses7[base + 1] = b.py() * scale;
                ragdollApplyPoses7[base + 2] = b.pz() * scale;
                ragdollApplyPoses7[base + 3] = b.qx();
                ragdollApplyPoses7[base + 4] = b.qy();
                ragdollApplyPoses7[base + 5] = b.qz();
                ragdollApplyPoses7[base + 6] = b.qw();
                count++;
            }
            if (count == 0) {
                return false;
            }
            NativeMpSyncBridge.setRemoteRagdollBodyPoses(targetModelHandle, ragdollApplyIdx, ragdollApplyPoses7, count);
            return true;
        }
    }

    void clearCachedBoneMap(long targetModelHandle) {
        if (targetModelHandle > 0L) {
            cachedRagdollBoneMaps.remove(targetModelHandle);
            NativeMpSyncBridge.clearRemoteRagdollBodyPoses(targetModelHandle);
        }
    }

    private int[] buildRagdollBoneMap(long modelHandle) {
        List<String> names = boneNamesLoader.apply(modelHandle);
        int[] map = new int[RAGDOLL_BODY_BONE_CANDIDATES.length];
        for (int part = 0; part < RAGDOLL_BODY_BONE_CANDIDATES.length; part++) {
            int found = -1;
            for (String candidate : RAGDOLL_BODY_BONE_CANDIDATES[part]) {
                int idx = names.indexOf(candidate);
                if (idx >= 0) {
                    found = idx;
                    break;
                }
            }
            map[part] = found;
        }
        return map;
    }
}
