/* 文件职责：客户端多人联机同步协调器，管理能力握手、骨名字典协商、压缩姿态收发、防抖状态机与远端覆盖超时恢复。 */
package com.shiroha.mmdskin.player.sync.mp;

import com.google.gson.Gson;
import com.google.gson.reflect.TypeToken;
import com.shiroha.mmdskin.bridge.NativeMpSyncBridge;
import com.shiroha.mmdskin.client.MmdClientRenderRuntime;
import com.shiroha.mmdskin.client.firstperson.FirstPersonSession;
import com.shiroha.mmdskin.config.ConfigManager;
import com.shiroha.mmdskin.player.model.PlayerModelResolver;
import java.lang.reflect.Type;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import net.minecraft.client.Minecraft;
import net.minecraft.world.entity.player.Player;

/**
 * 第一阶段（服务端中转闭环）客户端联机同步管理器。
 *
 * <p>第二阶段接入 {@code libjuice} P2P 时只需在本类的发送分流点切向直连通道，上层协议/字典/压缩/状态机无需改动。
 */
public final class MpSyncClientManager {
    private static final org.apache.logging.log4j.Logger LOGGER =
            org.apache.logging.log4j.LogManager.getLogger();
    private static final MpSyncClientManager INSTANCE = new MpSyncClientManager();
    private static final Gson GSON = new Gson();
    private static final Type STRING_LIST_TYPE = new TypeToken<List<String>>() {}.getType();
    private static final long KEYFRAME_INTERVAL_MS = 1_500L;
    // 超时必须显著大于关键帧间隔（3×1.5s），避免发送端静止无增量包时每 0.6s 误清覆盖闪烁回初始姿态
    private static final long REMOTE_POSE_TIMEOUT_MS = 4_500L;
    private static final long HELLO_HEARTBEAT_MS = 5_000L;
    // 渲染帧指数平滑响应系数（18/s → ~90% 收敛耗时 ~125ms，60/120/144 FPS 下消除 15Hz 阶梯卡顿）
    private static final float SMOOTH_RESPONSE_PER_SEC = 18.0f;
    // 单帧大角度跳变阈值（|dot| < 0.20 即 > ~157°）直接瞬切，防止瞬移/切模型拉扯穿模
    private static final float SNAP_QUAT_ABS_DOT = 0.20f;

    /** 与 rust_engine::ragdoll::spec::BODY_PARTS 顺序严格一致的 16 段主骨候选名。 */
    private static final String[][] RAGDOLL_BODY_BONE_CANDIDATES = {
            {"センター", "腰", "下半身"},
            {"上半身"},
            {"上半身2", "上半身3"},
            {"頭"},
            {"左腕"}, {"左ひじ", "左肘"}, {"左手首"},
            {"右腕"}, {"右ひじ", "右肘"}, {"右手首"},
            {"左足"}, {"左ひざ", "左膝"}, {"左足首"},
            {"右足"}, {"右ひざ", "右膝"}, {"右足首"}
    };

    private static final Set<String> TRANSLATABLE_BONES = Set.of(
            "全ての親", "センター", "グルーブ", "腰", "下半身",
            "左足ＩＫ", "右足ＩＫ", "左つま先ＩＫ", "右つま先ＩＫ",
            "左足IK", "右足IK", "左つま先IK", "右つま先IK"
    );

    private static final class RemotePeer {
        final UUID playerId;
        final MpPeerStateMachine stateMachine = new MpPeerStateMachine();
        volatile MpSyncProtocol.Capabilities caps = MpSyncProtocol.Capabilities.DISABLED;
        volatile int dictHash;
        volatile List<String> dictNames = List.of();
        volatile long cachedTargetModelHandle;
        volatile int[] mappedBoneIndices = new int[0];
        volatile Map<String, Integer> morphNameToIndex = Map.of();
        volatile int lastPoseSeq = -1;
        volatile int lastMorphSeq = -1;
        volatile long lastPoseReceivedMs;
        volatile boolean hasActiveBoneOverride;
        volatile boolean visibleOutOfRange;
        // 接收端合并表（targetBoneIdx -> float[8]）：关键帧重置、增量帧按骨合并，避免 Rust 侧被小增量包全量冲掉
        final Map<Integer, float[]> mergedBonePoses = new HashMap<>();
        // 渲染帧平滑插值缓存（targetBoneIdx -> float[8]），消除低频网络包的阶梯掉帧感
        final Map<Integer, float[]> smoothedBonePoses = new HashMap<>();
        int[] scratchOutIdx = new int[0];
        float[] scratchOutPoses8 = new float[0];

        RemotePeer(UUID playerId) {
            this.playerId = playerId;
        }
    }

    private record RemoteCorpseKey(UUID owner, int corpseSyncId) {}

    private final Map<UUID, RemotePeer> remotePeers = new ConcurrentHashMap<>();
    private final Map<UUID, MpSyncCodec.RagdollStart> pendingRemoteRagdollStarts = new ConcurrentHashMap<>();
    private final Map<RemoteCorpseKey, MpSyncCodec.RagdollPoseFrame> remoteRagdollPoses = new ConcurrentHashMap<>();
    private final Map<UUID, Integer> remotePlayerActiveCorpse = new ConcurrentHashMap<>();
    private final Map<Long, int[]> cachedRagdollBoneMaps = new ConcurrentHashMap<>();
    private final Object ragdollScratchLock = new Object();
    private final float[] ragdollPoseFlatBuf = new float[MpSyncProtocol.RAGDOLL_BODY_COUNT * 7];
    private final int[] ragdollApplyIdx = new int[MpSyncProtocol.RAGDOLL_BODY_COUNT];
    private final float[] ragdollApplyPoses7 = new float[MpSyncProtocol.RAGDOLL_BODY_COUNT * 7];
    private final MpP2pCoordinator p2pCoordinator = new MpP2pCoordinator();
    private final MpP2pCoordinator.Callback p2pCallback = new MpP2pCoordinator.Callback() {
        @Override
        public void onDirectVerified(UUID peerId, long nowMs) {
            RemotePeer peer = remotePeers.get(peerId);
            if (peer != null && buildLocalCapabilities().canP2pWith(peer.caps)) {
                peer.stateMachine.onProbeSucceeded(nowMs);
            }
        }

        @Override
        public void onDirectFailed(UUID peerId, long nowMs) {
            RemotePeer peer = remotePeers.get(peerId);
            if (peer != null) {
                peer.stateMachine.onProbeFailed(nowMs);
            }
        }

        @Override
        public void onDecryptedData(UUID peerId, byte[] mpSyncPayload) {
            handleIncoming(peerId, mpSyncPayload);
        }
    };

    private volatile Consumer<byte[]> relaySender;
    private volatile BooleanSupplier relayAvailable;

    // 本机发送状态
    private long localModelHandle;
    private List<String> localDictNames = List.of();
    private int[] localBoneIndices = new int[0];
    private int localDictHash;
    private float[] prevLocalPoses7 = new float[0];
    private float[] curLocalPoses7 = new float[0];
    private boolean hasPrevLocalPose;
    private int localPoseSeq;
    private long lastPoseSentMs;
    private long lastKeyframeSentMs;

    private int localMorphSeq;
    private String[] localMorphNames = new String[0];
    private float[] localMorphWeights = new float[0];
    private float[] prevLocalMorphWeights = new float[0];
    private long lastMorphSentMs;

    private MpSyncProtocol.Capabilities lastSentCaps;
    private long lastHelloSentMs;
    private volatile String currentServerHost;

    private MpSyncClientManager() {
    }

    public static MpSyncClientManager getInstance() {
        return INSTANCE;
    }

    public void bindTransport(BooleanSupplier available, Consumer<byte[]> sender) {
        this.relayAvailable = available;
        this.relaySender = sender;
        this.p2pCoordinator.bindSignalSender(sender);
    }

    public void setGameServerStun(String host, int port) {
        this.p2pCoordinator.setGameServerStun(host, port);
        if (isTransportAvailable()) {
            this.p2pCoordinator.warmUpStunAsync();
        }
    }

    static String parseServerHost(String address) {
        if (address == null || address.isBlank()) {
            return null;
        }
        String trimmed = address.trim();
        if (trimmed.startsWith("[")) {
            int close = trimmed.indexOf(']');
            return close > 1 ? trimmed.substring(1, close).trim() : null;
        }
        int colon = trimmed.indexOf(':');
        if (colon > 0 && trimmed.indexOf(':', colon + 1) < 0) {
            return trimmed.substring(0, colon).trim();
        }
        return trimmed;
    }

    public void onJoin() {
        lastSentCaps = null;
        lastHelloSentMs = 0L;
        hasPrevLocalPose = false;
        localModelHandle = 0L;
        Minecraft mc = Minecraft.getInstance();
        if (mc != null && mc.getCurrentServer() != null) {
            currentServerHost = parseServerHost(mc.getCurrentServer().ip);
        } else {
            currentServerHost = null;
        }
        p2pCoordinator.setGameServerStun(currentServerHost, 0);
        MpSyncMetrics.getInstance().setServerSupported(isTransportAvailable());
        sendHelloIfNeeded(System.currentTimeMillis(), true);
        p2pCoordinator.warmUpStunAsync();
    }

    public void onDisconnect() {
        Minecraft mc = Minecraft.getInstance();
        if (mc != null && mc.level != null) {
            for (RemotePeer peer : remotePeers.values()) {
                clearRemoteOverride(mc, peer);
            }
        }
        p2pCoordinator.clear();
        p2pCoordinator.setGameServerStun(null, 0);
        currentServerHost = null;
        remotePeers.clear();
        pendingRemoteRagdollStarts.clear();
        remoteRagdollPoses.clear();
        remotePlayerActiveCorpse.clear();
        cachedRagdollBoneMaps.clear();
        localModelHandle = 0L;
        localDictNames = List.of();
        localBoneIndices = new int[0];
        localDictHash = 0;
        localPoseSeq = 0;
        localMorphSeq = 0;
        hasPrevLocalPose = false;
        lastSentCaps = null;
        MpSyncMetrics.getInstance().reset();
    }

    public void tick(Minecraft mc) {
        if (mc == null || mc.player == null || mc.level == null) {
            return;
        }
        long nowMs = System.currentTimeMillis();
        boolean available = isTransportAvailable();
        MpSyncMetrics.getInstance().setServerSupported(available);
        if (!available) {
            int serverChunks = detectServerViewChunks(mc);
            updateMetrics(nowMs, Math.min(ConfigManager.getMpSyncMaxChunks(), serverChunks), serverChunks);
            return;
        }

        sendHelloIfNeeded(nowMs, false);
        p2pCoordinator.poll(nowMs, p2pCallback);
        MpSyncProtocol.Capabilities localCaps = buildLocalCapabilities();

        // 更新所有远端玩家防抖状态机与超时恢复
        int activeP2pSlots = countActiveP2pSlots();
        int maxPeers = ConfigManager.getMpMaxP2pPeers();
        int graceSeconds = ConfigManager.getMpP2pGraceSeconds();
        int serverChunks = detectServerViewChunks(mc);
        int effectiveChunks = Math.min(ConfigManager.getMpSyncMaxChunks(), serverChunks);
        double maxDistBlocks = effectiveChunks * 16.0;
        double maxDistSq = maxDistBlocks * maxDistBlocks;
        for (RemotePeer peer : remotePeers.values()) {
            Player remotePlayer = mc.level.getPlayerByUUID(peer.playerId);
            boolean visible = remotePlayer != null && !remotePlayer.isRemoved();
            boolean inRange = visible && remotePlayer.distanceToSqr(mc.player) <= maxDistSq;
            peer.visibleOutOfRange = visible && !inRange;
            // 超出有效同步区块但视野里仍可见：平滑降级回本地基础动画（走/跑/待机），不冻成雕塑
            if (peer.visibleOutOfRange && peer.hasActiveBoneOverride) {
                clearRemoteOverride(mc, peer);
            }
            boolean bothSync = localCaps.canSyncWith(peer.caps);
            boolean bothP2p = localCaps.canP2pWith(peer.caps);
            boolean wasOccupying = peer.stateMachine.occupiesP2pSlot();
            MpPeerStateMachine.Action action = peer.stateMachine.update(
                    nowMs, bothSync, bothP2p, inRange, activeP2pSlots, maxPeers, graceSeconds);
            if (!wasOccupying && peer.stateMachine.occupiesP2pSlot()) {
                activeP2pSlots++;
            } else if (wasOccupying && !peer.stateMachine.occupiesP2pSlot()) {
                activeP2pSlots = Math.max(0, activeP2pSlots - 1);
            }
            if (action == MpPeerStateMachine.Action.START_P2P_PROBE) {
                if (p2pCoordinator.isSessionVerified(peer.playerId) && bothP2p) {
                    peer.stateMachine.onProbeSucceeded(nowMs);
                } else {
                    p2pCoordinator.startProbe(mc.player.getUUID(), peer.playerId);
                }
            } else if (action == MpPeerStateMachine.Action.SEND_KEEPALIVE) {
                p2pCoordinator.sendKeepalive(peer.playerId);
            } else if (action == MpPeerStateMachine.Action.TEARDOWN_P2P) {
                p2pCoordinator.teardown(peer.playerId, true);
                if (!bothSync) {
                    clearRemoteOverride(mc, peer);
                }
            }
            // 若超过 600ms 没收到新姿态帧，自动清掉远端骨骼覆盖并恢复正常动画，避免网络抖动卡成雕塑
            if (peer.hasActiveBoneOverride && nowMs - peer.lastPoseReceivedMs > REMOTE_POSE_TIMEOUT_MS) {
                clearRemoteOverride(mc, peer);
            }
        }

        updateMetrics(nowMs, effectiveChunks, serverChunks);
    }

    private static int detectServerViewChunks(Minecraft mc) {
        int chunks = mc.options != null ? mc.options.getEffectiveRenderDistance() : 12;
        if (chunks <= 0 && mc.level != null) {
            chunks = mc.level.getServerSimulationDistance();
        }
        return Math.clamp(chunks <= 0 ? 12 : chunks, 2, 32);
    }

    /**
     * 每渲染帧调用（60/120/144 Hz）：
     * 1. 高频排空 P2P 加密 UDP 事件（将延迟从 50ms tick 抖动压到 1 帧）；
     * 2. 按精确毫秒间隔发送姿态（消除 20 TPS 拍频导致的 15Hz -> 10Hz 掉帧）；
     * 3. 对所有远端玩家执行最短路径四元数 nlerp + 根骨 lerp 插值。
     */
    public void onRenderFrame(Minecraft mc, float deltaSeconds) {
        if (mc == null || mc.player == null || mc.level == null) {
            return;
        }
        if (!isTransportAvailable()) {
            return;
        }
        long nowMs = System.currentTimeMillis();
        p2pCoordinator.poll(nowMs, p2pCallback);
        smoothRemotePeers(mc, deltaSeconds);

        MpSyncProtocol.Capabilities localCaps = buildLocalCapabilities();
        if (!localCaps.syncEnabled()) {
            return;
        }
        boolean hasEligiblePeer = false;
        for (RemotePeer peer : remotePeers.values()) {
            if (peer.stateMachine.shouldSendPoseTraffic() && localCaps.canSyncWith(peer.caps)) {
                hasEligiblePeer = true;
                break;
            }
        }
        if (!hasEligiblePeer) {
            return;
        }
        // 第一人称下渲染器推进的是 Usage.FIRST_PERSON 模型，Usage.ENTITY 句柄会冻结在 A-Pose/旧帧；
        // 因此优先采样正在活跃渲染的第一人称句柄，第三人称再回落 PlayerModelResolver (Usage.ENTITY)。
        long fpHandle = resolveActiveFirstPersonHandle();
        if (fpHandle > 0L) {
            sampleAndSendLocalModel(nowMs, fpHandle, localCaps);
            return;
        }
        // 第一人称且未开启第一人称模型显示时，MC 不会渲染推进 Usage.ENTITY 句柄（始终冻结在 A-Pose）；
        // 停发静止骨架并下发一帧空关键帧通知接收端立即退回本地动画（不断开 P2P）。
        if (mc.options != null
                && mc.options.getCameraType() == net.minecraft.client.CameraType.FIRST_PERSON) {
            pauseLocalPoseBroadcastIfNeeded(localCaps);
            return;
        }
        try (PlayerModelResolver.Result resolved = PlayerModelResolver.resolve(mc.player)) {
            if (resolved == null) {
                return;
            }
            sampleAndSendLocalModel(nowMs, resolved.model().handle(), localCaps);
        }
    }

    private void smoothRemotePeers(Minecraft mc, float deltaSeconds) {
        if (!ConfigManager.isMpSmoothingEnabled()
                || remotePeers.isEmpty()
                || mc.level == null
                || !ConfigManager.isMpSyncCustomBones()) {
            return;
        }
        float clampedDt = Float.isFinite(deltaSeconds) ? Math.clamp(deltaSeconds, 0.0f, 0.1f) : 0.0f;
        float alpha = clampedDt <= 0.0f ? 1.0f : (float) (1.0 - Math.exp(-SMOOTH_RESPONSE_PER_SEC * clampedDt));
        for (RemotePeer peer : remotePeers.values()) {
            if (!peer.hasActiveBoneOverride || peer.mergedBonePoses.isEmpty() || !peer.caps.customBones()) {
                continue;
            }
            Player target = mc.level.getPlayerByUUID(peer.playerId);
            if (target == null) {
                continue;
            }
            try (PlayerModelResolver.Result resolved = PlayerModelResolver.resolve(target)) {
                if (resolved == null) {
                    continue;
                }
                long targetHandle = resolved.model().handle();
                if (targetHandle != peer.cachedTargetModelHandle) {
                    continue;
                }
                int count = peer.mergedBonePoses.size();
                if (peer.scratchOutIdx.length < count) {
                    peer.scratchOutIdx = new int[count];
                    peer.scratchOutPoses8 = new float[count * 8];
                }
                int slot = 0;
                for (Map.Entry<Integer, float[]> entry : peer.mergedBonePoses.entrySet()) {
                    Integer boneIdx = entry.getKey();
                    float[] targetPose = entry.getValue();
                    float[] curPose = peer.smoothedBonePoses.get(boneIdx);
                    if (curPose == null) {
                        curPose = targetPose.clone();
                        peer.smoothedBonePoses.put(boneIdx, curPose);
                    } else {
                        smoothPose8InPlace(curPose, targetPose, alpha);
                    }
                    peer.scratchOutIdx[slot] = boneIdx;
                    System.arraycopy(curPose, 0, peer.scratchOutPoses8, slot * 8, 8);
                    slot++;
                }
                NativeMpSyncBridge.setRemoteBoneOverrides(targetHandle, peer.scratchOutIdx, peer.scratchOutPoses8, slot);
            }
        }
    }

    static void smoothPose8InPlace(float[] current, float[] target, float alpha) {
        if (alpha >= 0.999f) {
            System.arraycopy(target, 0, current, 0, 8);
            return;
        }
        // 根骨平移线性插值
        if (target[3] > 0.5f && current[3] > 0.5f) {
            current[0] += (target[0] - current[0]) * alpha;
            current[1] += (target[1] - current[1]) * alpha;
            current[2] += (target[2] - current[2]) * alpha;
        } else {
            current[0] = target[0];
            current[1] = target[1];
            current[2] = target[2];
        }
        current[3] = target[3];

        // 最短路径四元数 nlerp（点积为负时翻转符号避免绕远路旋转）
        float qx = target[4], qy = target[5], qz = target[6], qw = target[7];
        float dot = current[4] * qx + current[5] * qy + current[6] * qz + current[7] * qw;
        if (Math.abs(dot) < SNAP_QUAT_ABS_DOT) {
            current[4] = qx;
            current[5] = qy;
            current[6] = qz;
            current[7] = qw;
            return;
        }
        if (dot < 0.0f) {
            qx = -qx;
            qy = -qy;
            qz = -qz;
            qw = -qw;
        }
        float rx = current[4] + (qx - current[4]) * alpha;
        float ry = current[5] + (qy - current[5]) * alpha;
        float rz = current[6] + (qz - current[6]) * alpha;
        float rw = current[7] + (qw - current[7]) * alpha;
        float lenSq = rx * rx + ry * ry + rz * rz + rw * rw;
        if (lenSq > 1e-8f && Float.isFinite(lenSq)) {
            float invLen = (float) (1.0 / Math.sqrt(lenSq));
            current[4] = rx * invLen;
            current[5] = ry * invLen;
            current[6] = rz * invLen;
            current[7] = rw * invLen;
        } else {
            current[4] = qx;
            current[5] = qy;
            current[6] = qz;
            current[7] = qw;
        }
    }

    private static long resolveActiveFirstPersonHandle() {
        FirstPersonSession session = MmdClientRenderRuntime.currentIfInstalled()
                .map(r -> r.firstPerson().session())
                .orElse(null);
        if (session == null || !session.desktopActive()) {
            return 0L;
        }
        long handle = session.activeModelHandle();
        return handle > 0L ? handle : 0L;
    }

    private void pauseLocalPoseBroadcastIfNeeded(MpSyncProtocol.Capabilities localCaps) {
        if (!hasPrevLocalPose) {
            return;
        }
        hasPrevLocalPose = false;
        if (localCaps.customBones() && localDictHash != 0) {
            int seq = (localPoseSeq++) & 0xFFFF;
            byte[] clearFrame = MpSyncCodec.encodePoseFrame(new MpSyncCodec.PoseFrame(
                    seq, true, localDictHash, localCaps.modelHeightUnits(), List.of()));
            sendRaw(clearFrame);
        }
    }

    private void sampleAndSendLocalModel(long nowMs, long handle, MpSyncProtocol.Capabilities localCaps) {
        if (handle != localModelHandle) {
            rebuildLocalDictionary(handle);
            sendRaw(MpSyncCodec.encodeBoneDict(localDictNames));
            hasPrevLocalPose = false;
            lastKeyframeSentMs = 0L;
        }
        if (localCaps.customBones() && localBoneIndices.length > 0) {
            sendPoseIfDue(nowMs, handle, localCaps.preferredRateHz(), localCaps.modelHeightUnits());
        }
        if (localCaps.morphs() && localMorphNames.length > 0) {
            sendMorphsIfDue(nowMs, handle);
        }
    }

    public void handleIncoming(UUID senderId, byte[] data) {
        if (senderId == null || data == null || data.length == 0
                || data.length > MpSyncProtocol.MAX_PACKET_BYTES) {
            MpSyncMetrics.getInstance().recordDropped();
            return;
        }
        Minecraft mc = Minecraft.getInstance();
        if (mc == null || mc.player == null) {
            return;
        }
        byte type = MpSyncProtocol.peekType(data);
        if (type == MpSyncProtocol.TYPE_SERVER_META) {
            if (!MpSyncProtocol.SERVER_SENDER_UUID.equals(senderId)) {
                return;
            }
            Integer stunPort = MpSyncCodec.decodeServerMeta(data);
            if (stunPort != null && stunPort > 0 && currentServerHost != null) {
                p2pCoordinator.setGameServerStun(currentServerHost, stunPort);
                p2pCoordinator.warmUpStunAsync();
            }
            return;
        }
        if (senderId.equals(mc.player.getUUID())) {
            return;
        }
        MpSyncMetrics.getInstance().recordReceived(data.length);
        switch (type) {
            case MpSyncProtocol.TYPE_HELLO -> {
                MpSyncProtocol.Capabilities caps = MpSyncCodec.decodeHello(data);
                if (caps != null) {
                    RemotePeer peer = remotePeers.computeIfAbsent(senderId, RemotePeer::new);
                    MpSyncProtocol.Capabilities prevCaps = peer.caps;
                    peer.caps = caps;
                    if (!caps.syncEnabled()) {
                        resetPeerSession(mc, peer);
                    } else {
                        if (!prevCaps.syncEnabled()) {
                            resetPeerSequenceAndDict(peer);
                        }
                        if (localDictNames.size() > 0 && buildLocalCapabilities().canSyncBonesWith(caps)) {
                            sendRaw(MpSyncCodec.encodeBoneDict(localDictNames));
                        }
                    }
                }
            }
            case MpSyncProtocol.TYPE_P2P_SIGNAL -> p2pCoordinator.handleSignal(senderId, data, p2pCallback);
            case MpSyncProtocol.TYPE_PEER_RESET -> resetAndRemovePeer(mc, senderId);
            case MpSyncProtocol.TYPE_BONE_DICT -> {
                MpSyncCodec.BoneDict dict = MpSyncCodec.decodeBoneDict(data);
                if (dict != null) {
                    RemotePeer peer = remotePeers.computeIfAbsent(senderId, RemotePeer::new);
                    if (peer.dictHash != dict.dictHash()) {
                        peer.lastPoseSeq = -1;
                        peer.mergedBonePoses.clear();
                        peer.smoothedBonePoses.clear();
                        peer.dictHash = dict.dictHash();
                        peer.dictNames = dict.boneNames();
                        peer.cachedTargetModelHandle = 0L; // 仅在字典真变化时重建映射，避免心跳重放清掉合并姿态表
                    }
                }
            }
            case MpSyncProtocol.TYPE_POSE_FRAME -> handleIncomingPose(mc, senderId, data);
            case MpSyncProtocol.TYPE_MORPH_FRAME -> handleIncomingMorph(mc, senderId, data);
            case MpSyncProtocol.TYPE_RAGDOLL_START -> {
                if (!ConfigManager.isMpSyncEnabled() || !ConfigManager.isMpSyncRagdoll()) {
                    return;
                }
                MpSyncCodec.RagdollStart start = MpSyncCodec.decodeRagdollStart(data);
                if (start != null) {
                    storeRemoteRagdollStart(senderId, start);
                }
            }
            case MpSyncProtocol.TYPE_RAGDOLL_POSE, MpSyncProtocol.TYPE_RAGDOLL_FREEZE -> {
                if (!ConfigManager.isMpSyncEnabled() || !ConfigManager.isMpSyncRagdoll()) {
                    return;
                }
                MpSyncCodec.RagdollPoseFrame frame = MpSyncCodec.decodeRagdollPose(data);
                if (frame != null) {
                    storeRemoteRagdollPose(senderId, frame);
                }
            }
            case MpSyncProtocol.TYPE_RAGDOLL_REMOVE -> {
                if (!ConfigManager.isMpSyncEnabled() || !ConfigManager.isMpSyncRagdoll()) {
                    return;
                }
                Integer corpseId = MpSyncCodec.decodeRagdollRemove(data);
                if (corpseId != null) {
                    removeRemoteRagdoll(senderId, corpseId);
                }
            }
            default -> MpSyncMetrics.getInstance().recordDropped();
        }
    }

    void storeRemoteRagdollStart(UUID senderId, MpSyncCodec.RagdollStart start) {
        if (senderId == null || start == null) {
            return;
        }
        pendingRemoteRagdollStarts.put(senderId, start);
        remotePlayerActiveCorpse.put(senderId, start.corpseSyncId());
    }

    void storeRemoteRagdollPose(UUID senderId, MpSyncCodec.RagdollPoseFrame frame) {
        if (senderId == null || frame == null) {
            return;
        }
        remoteRagdollPoses.put(new RemoteCorpseKey(senderId, frame.corpseSyncId()), frame);
        remotePlayerActiveCorpse.put(senderId, frame.corpseSyncId());
    }

    void removeRemoteRagdoll(UUID senderId, int corpseId) {
        if (senderId == null) {
            return;
        }
        pendingRemoteRagdollStarts.computeIfPresent(senderId,
                (id, existing) -> existing.corpseSyncId() == corpseId ? null : existing);
        remoteRagdollPoses.remove(new RemoteCorpseKey(senderId, corpseId));
        remotePlayerActiveCorpse.remove(senderId, corpseId);
    }

    MpSyncCodec.RagdollStart pollRemoteRagdollStartUnchecked(UUID playerId) {
        return playerId == null ? null : pendingRemoteRagdollStarts.remove(playerId);
    }

    MpSyncCodec.RagdollStart peekRemoteRagdollStartUnchecked(UUID playerId) {
        return playerId == null ? null : pendingRemoteRagdollStarts.get(playerId);
    }

    public void onPlayerLeave(UUID playerId) {
        if (playerId == null) {
            return;
        }
        resetAndRemovePeer(Minecraft.getInstance(), playerId);
    }

    private void resetAndRemovePeer(Minecraft mc, UUID playerId) {
        clearRemoteRagdollState(playerId);
        RemotePeer removed = remotePeers.remove(playerId);
        p2pCoordinator.teardown(playerId, false);
        if (removed != null) {
            removed.stateMachine.onDisconnect();
            resetPeerSequenceAndDict(removed);
            if (mc != null) {
                clearRemoteOverride(mc, removed);
            }
        }
    }

    private void resetPeerSession(Minecraft mc, RemotePeer peer) {
        clearRemoteRagdollState(peer.playerId);
        peer.stateMachine.onDisconnect();
        p2pCoordinator.teardown(peer.playerId, false);
        resetPeerSequenceAndDict(peer);
        if (mc != null) {
            clearRemoteOverride(mc, peer);
        }
    }

    private void clearRemoteRagdollState(UUID playerId) {
        pendingRemoteRagdollStarts.remove(playerId);
        remotePlayerActiveCorpse.remove(playerId);
        remoteRagdollPoses.keySet().removeIf(key -> playerId.equals(key.owner()));
    }

    private static void resetPeerSequenceAndDict(RemotePeer peer) {
        peer.lastPoseSeq = -1;
        peer.lastMorphSeq = -1;
        peer.lastPoseReceivedMs = 0L;
        peer.dictHash = 0;
        peer.dictNames = List.of();
        peer.cachedTargetModelHandle = 0L;
        peer.mappedBoneIndices = new int[0];
        peer.morphNameToIndex = Map.of();
        peer.visibleOutOfRange = false;
    }

    /** 发送本地 16 段布娃娃快照（由 RagdollManager 调用）。 */
    public void publishLocalRagdollPose(int corpseSyncId, long modelHandle, int seq, boolean frozen) {
        if (!isTransportAvailable() || !ConfigManager.isMpSyncEnabled() || !ConfigManager.isMpSyncRagdoll()) {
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
        sendRaw(MpSyncCodec.encodeRagdollPose(new MpSyncCodec.RagdollPoseFrame(corpseSyncId, seq, frozen, bodies)));
    }

    public void publishLocalRagdollStart(int corpseSyncId, double x, double y, double z,
                                         float yawRadians, float modelHeightUnits) {
        if (!isTransportAvailable() || !ConfigManager.isMpSyncEnabled() || !ConfigManager.isMpSyncRagdoll()) {
            return;
        }
        sendRaw(MpSyncCodec.encodeRagdollStart(
                new MpSyncCodec.RagdollStart(corpseSyncId, x, y, z, yawRadians, modelHeightUnits)));
    }

    /** 倒地瞬间单包发送：权威坐标/朝向 + 速度方向向量 + 关节强度/随机物理参数与种子（掉落全程 0 持续流量）。 */
    public void publishLocalRagdollStart(int corpseSyncId, double x, double y, double z,
                                         float yawRadians, float modelHeightUnits,
                                         float velX, float velY, float velZ,
                                         float jointStrength,
                                         float friction, float restitution,
                                         float linearDamping, float angularDamping,
                                         float gravityMultiplier,
                                         float randomSeed) {
        if (!isTransportAvailable() || !ConfigManager.isMpSyncEnabled() || !ConfigManager.isMpSyncRagdoll()) {
            return;
        }
        byte[] encoded = MpSyncCodec.encodeRagdollStart(new MpSyncCodec.RagdollStart(
                corpseSyncId, x, y, z, yawRadians, modelHeightUnits,
                true, velX, velY, velZ,
                jointStrength, friction, restitution, linearDamping, angularDamping,
                gravityMultiplier, randomSeed));
        sendRaw(encoded);
        LOGGER.info("[Ragdoll] 发送倒地初态包: syncId={} bytes={} hasPhysics=true", corpseSyncId, encoded.length);
    }

    public void publishLocalRagdollRemove(int corpseSyncId) {
        if (!isTransportAvailable() || !ConfigManager.isMpSyncEnabled()) {
            return;
        }
        sendRaw(MpSyncCodec.encodeRagdollRemove(corpseSyncId));
    }

    public MpSyncCodec.RagdollPoseFrame getRemoteRagdollPose(UUID ownerId, int corpseSyncId) {
        if (ownerId == null) {
            return null;
        }
        return remoteRagdollPoses.get(new RemoteCorpseKey(ownerId, corpseSyncId));
    }

    public MpSyncCodec.RagdollPoseFrame getRemoteRagdollPose(int corpseSyncId) {
        for (Map.Entry<RemoteCorpseKey, MpSyncCodec.RagdollPoseFrame> entry : remoteRagdollPoses.entrySet()) {
            if (entry.getKey().corpseSyncId() == corpseSyncId) {
                return entry.getValue();
            }
        }
        return null;
    }

    /** 消费式读取指定远端玩家待认领的权威布娃娃初态包（认领即移除，防止二次死亡复用上次死亡坐标）。 */
    public MpSyncCodec.RagdollStart consumeRemoteRagdollStartForPlayer(UUID playerId) {
        if (playerId == null || !ConfigManager.isMpSyncEnabled() || !ConfigManager.isMpSyncRagdoll()) {
            return null;
        }
        RemotePeer peer = remotePeers.get(playerId);
        if (peer == null || !peer.caps.ragdoll()) {
            return null;
        }
        return pollRemoteRagdollStartUnchecked(playerId);
    }

    /** 查询指定远端玩家当前最新的权威布娃娃起点（只读视图，不消费）。 */
    public MpSyncCodec.RagdollStart getLatestRemoteRagdollStartForPlayer(UUID playerId) {
        if (playerId == null || !ConfigManager.isMpSyncEnabled() || !ConfigManager.isMpSyncRagdoll()) {
            return null;
        }
        RemotePeer peer = remotePeers.get(playerId);
        if (peer == null || !peer.caps.ragdoll()) {
            return null;
        }
        return peekRemoteRagdollStartUnchecked(playerId);
    }

    /** 判断某远端玩家是否具备活跃的布娃娃同步通道（用于接收端避免重复创建再销毁本地 Bullet 世界）。 */
    public boolean shouldExpectRemoteRagdoll(UUID playerId) {
        if (playerId == null || !ConfigManager.isMpSyncEnabled() || !ConfigManager.isMpSyncRagdoll()) {
            return false;
        }
        RemotePeer peer = remotePeers.get(playerId);
        return peer != null && peer.caps.ragdoll() && peer.stateMachine.shouldSendPoseTraffic();
    }

    /** 查询指定远端玩家当前最新的权威 16 段布娃娃位姿（双方互开时返回非 null）。 */
    public MpSyncCodec.RagdollPoseFrame getLatestRemoteRagdollPoseForPlayer(UUID playerId) {
        if (playerId == null || !ConfigManager.isMpSyncEnabled() || !ConfigManager.isMpSyncRagdoll()) {
            return null;
        }
        RemotePeer peer = remotePeers.get(playerId);
        if (peer == null || !peer.caps.ragdoll()) {
            return null;
        }
        Integer corpseId = remotePlayerActiveCorpse.get(playerId);
        return corpseId == null ? null : remoteRagdollPoses.get(new RemoteCorpseKey(playerId, corpseId));
    }

    /** 将远端 16 段权威布娃娃位姿映射到指定尸体模型上（不创建本地 Bullet 世界）。 */
    public boolean applyRemoteRagdollPose(long targetModelHandle, MpSyncCodec.RagdollPoseFrame frame) {
        return applyRemoteRagdollPose(targetModelHandle, frame, 1.0f);
    }

    /** 将远端 16 段权威布娃娃位姿按缩放比映射到指定尸体模型上（避免双端 modelScale 不同造成肢体错位）。 */
    public boolean applyRemoteRagdollPose(long targetModelHandle, MpSyncCodec.RagdollPoseFrame frame,
                                          float posScaleRatio) {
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

    public void clearCachedRagdollBoneMap(long targetModelHandle) {
        if (targetModelHandle > 0L) {
            cachedRagdollBoneMaps.remove(targetModelHandle);
            NativeMpSyncBridge.clearRemoteRagdollBodyPoses(targetModelHandle);
        }
    }

    private int[] buildRagdollBoneMap(long modelHandle) {
        List<String> names = parseBoneNames(modelHandle);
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

    public boolean hasAnyEligibleRagdollPeer() {
        if (!ConfigManager.isMpSyncEnabled() || !ConfigManager.isMpSyncRagdoll()) {
            return false;
        }
        for (RemotePeer peer : remotePeers.values()) {
            if (peer.caps.ragdoll() && peer.stateMachine.shouldSendPoseTraffic()) {
                return true;
            }
        }
        return false;
    }

    private void handleIncomingPose(Minecraft mc, UUID senderId, byte[] data) {
        if (mc.level == null || !ConfigManager.isMpSyncEnabled() || !ConfigManager.isMpSyncCustomBones()) {
            return;
        }
        RemotePeer peer = remotePeers.get(senderId);
        if (peer == null || !peer.caps.customBones() || peer.visibleOutOfRange) {
            return;
        }
        MpSyncCodec.PoseFrame frame = MpSyncCodec.decodePoseFrame(data);
        if (frame == null || frame.dictHash() != peer.dictHash) {
            MpSyncMetrics.getInstance().recordDropped();
            return;
        }
        if (peer.lastPoseSeq >= 0 && !MpSyncCodec.isSeqNewer(frame.seq(), peer.lastPoseSeq)) {
            MpSyncMetrics.getInstance().recordDropped();
            return;
        }
        Player target = mc.level.getPlayerByUUID(senderId);
        if (target == null) {
            return;
        }
        try (PlayerModelResolver.Result resolved = PlayerModelResolver.resolve(target)) {
            if (resolved == null) {
                return;
            }
            long targetHandle = resolved.model().handle();
            ensureRemoteBoneMapping(peer, targetHandle);
            int[] map = peer.mappedBoneIndices;
            float targetHeight = 17.5f;
            if (frame.keyframe()) {
                peer.mergedBonePoses.clear();
            }
            for (MpSyncCodec.BoneDelta delta : frame.bones()) {
                int di = delta.dictIndex();
                if (di < 0 || di >= map.length || map[di] < 0) {
                    // B 模型缺少 A 的自定义骨骼 → 安全忽略，不报错不串骨
                    continue;
                }
                float[] pose8 = new float[]{
                        MpSyncCodec.scaleRootTranslation(delta.tx(), frame.sourceHeightUnits(), targetHeight),
                        MpSyncCodec.scaleRootTranslation(delta.ty(), frame.sourceHeightUnits(), targetHeight),
                        MpSyncCodec.scaleRootTranslation(delta.tz(), frame.sourceHeightUnits(), targetHeight),
                        delta.hasTranslation() ? 1.0f : 0.0f,
                        delta.qx(),
                        delta.qy(),
                        delta.qz(),
                        delta.qw()
                };
                peer.mergedBonePoses.put(map[di], pose8);
            }
            if (frame.keyframe()) {
                peer.smoothedBonePoses.keySet().retainAll(peer.mergedBonePoses.keySet());
            }
            if (!peer.mergedBonePoses.isEmpty()) {
                // 平滑插值开启且已有覆盖时由渲染帧插值下发；关闭插值或首帧建立时立即直写
                if (!ConfigManager.isMpSmoothingEnabled() || !peer.hasActiveBoneOverride) {
                    int count = peer.mergedBonePoses.size();
                    if (peer.scratchOutIdx.length < count) {
                        peer.scratchOutIdx = new int[count];
                        peer.scratchOutPoses8 = new float[count * 8];
                    }
                    peer.smoothedBonePoses.clear();
                    int slot = 0;
                    for (Map.Entry<Integer, float[]> entry : peer.mergedBonePoses.entrySet()) {
                        float[] copy = entry.getValue().clone();
                        peer.smoothedBonePoses.put(entry.getKey(), copy);
                        peer.scratchOutIdx[slot] = entry.getKey();
                        System.arraycopy(copy, 0, peer.scratchOutPoses8, slot * 8, 8);
                        slot++;
                    }
                    NativeMpSyncBridge.setRemoteBoneOverrides(targetHandle, peer.scratchOutIdx, peer.scratchOutPoses8, slot);
                }
                peer.hasActiveBoneOverride = true;
            } else if (frame.keyframe() && peer.hasActiveBoneOverride) {
                // 对端进入未渲染第一人称态发来的空关键帧：立即清掉覆盖，平滑退回本地正常动画
                clearRemoteOverride(mc, peer);
            }
            peer.lastPoseSeq = frame.seq();
            peer.lastPoseReceivedMs = System.currentTimeMillis();
        }
    }

    private void handleIncomingMorph(Minecraft mc, UUID senderId, byte[] data) {
        if (mc.level == null || !ConfigManager.isMpSyncEnabled() || !ConfigManager.isMpSyncMorphs()) {
            return;
        }
        RemotePeer peer = remotePeers.get(senderId);
        if (peer == null || !peer.caps.morphs()) {
            return;
        }
        MpSyncCodec.MorphFrame frame = MpSyncCodec.decodeMorphFrame(data);
        if (frame == null) {
            MpSyncMetrics.getInstance().recordDropped();
            return;
        }
        if (peer.lastMorphSeq >= 0 && !MpSyncCodec.isSeqNewer(frame.seq(), peer.lastMorphSeq)) {
            MpSyncMetrics.getInstance().recordDropped();
            return;
        }
        Player target = mc.level.getPlayerByUUID(senderId);
        if (target == null) {
            return;
        }
        try (PlayerModelResolver.Result resolved = PlayerModelResolver.resolve(target)) {
            if (resolved == null) {
                return;
            }
            long targetHandle = resolved.model().handle();
            ensureRemoteBoneMapping(peer, targetHandle);
            Map<String, Integer> morphMap = peer.morphNameToIndex;
            for (MpSyncCodec.MorphEntry entry : frame.entries()) {
                Integer idx = morphMap.get(entry.name());
                if (idx != null) {
                    NativeMpSyncBridge.setMorphWeight(targetHandle, idx, entry.weight());
                }
            }
            peer.lastMorphSeq = frame.seq();
        }
    }

    private void sendPoseIfDue(long nowMs, long handle, int rateHz, float sourceHeight) {
        long minIntervalMs = 1000L / Math.max(10, rateHz);
        if (nowMs - lastPoseSentMs < minIntervalMs) {
            return;
        }
        long t0 = System.nanoTime();
        int n = localBoneIndices.length;
        int copied = NativeMpSyncBridge.getBoneLocalPoses(handle, localBoneIndices, curLocalPoses7);
        if (copied <= 0) {
            return;
        }
        boolean keyframe = !hasPrevLocalPose || (nowMs - lastKeyframeSentMs >= KEYFRAME_INTERVAL_MS);
        List<MpSyncCodec.BoneDelta> deltas = new ArrayList<>();
        for (int i = 0; i < Math.min(copied, n); i++) {
            int base = i * 7;
            float tx = curLocalPoses7[base], ty = curLocalPoses7[base + 1], tz = curLocalPoses7[base + 2];
            float qx = curLocalPoses7[base + 3], qy = curLocalPoses7[base + 4],
                    qz = curLocalPoses7[base + 5], qw = curLocalPoses7[base + 6];
            boolean translatable = TRANSLATABLE_BONES.contains(localDictNames.get(i));
            boolean changed = keyframe;
            if (!changed) {
                float angle = MpSyncCodec.quatAngleDiffRad(
                        qx, qy, qz, qw,
                        prevLocalPoses7[base + 3], prevLocalPoses7[base + 4],
                        prevLocalPoses7[base + 5], prevLocalPoses7[base + 6]);
                if (angle >= MpSyncCodec.DEFAULT_ROT_DEADZONE_RAD) {
                    changed = true;
                } else if (translatable) {
                    float dx = Math.abs(tx - prevLocalPoses7[base]);
                    float dy = Math.abs(ty - prevLocalPoses7[base + 1]);
                    float dz = Math.abs(tz - prevLocalPoses7[base + 2]);
                    if (dx >= MpSyncCodec.DEFAULT_POS_DEADZONE
                            || dy >= MpSyncCodec.DEFAULT_POS_DEADZONE
                            || dz >= MpSyncCodec.DEFAULT_POS_DEADZONE) {
                        changed = true;
                    }
                }
            }
            if (changed) {
                deltas.add(new MpSyncCodec.BoneDelta(i, tx, ty, tz, translatable, qx, qy, qz, qw));
            }
        }
        if (deltas.isEmpty()) {
            lastPoseSentMs = nowMs;
            return;
        }
        System.arraycopy(curLocalPoses7, 0, prevLocalPoses7, 0, n * 7);
        hasPrevLocalPose = true;
        int seq = (localPoseSeq++) & 0xFFFF;
        byte[] packet = MpSyncCodec.encodePoseFrame(
                new MpSyncCodec.PoseFrame(seq, keyframe, localDictHash, sourceHeight, deltas));
        MpSyncMetrics.getInstance().recordCodecDurationNanos(System.nanoTime() - t0);
        sendRaw(packet);
        lastPoseSentMs = nowMs;
        if (keyframe) {
            lastKeyframeSentMs = nowMs;
        }
    }

    private void sendMorphsIfDue(long nowMs, long handle) {
        if (nowMs - lastMorphSentMs < 100L) {
            return;
        }
        int copied = NativeMpSyncBridge.getEffectiveMorphWeights(handle, localMorphWeights);
        if (copied <= 0) {
            return;
        }
        List<MpSyncCodec.MorphEntry> changed = new ArrayList<>();
        for (int i = 0; i < Math.min(copied, localMorphNames.length); i++) {
            float cur = localMorphWeights[i];
            float prev = prevLocalMorphWeights[i];
            if (Math.abs(cur - prev) >= 0.02f) {
                changed.add(new MpSyncCodec.MorphEntry(localMorphNames[i], cur));
                prevLocalMorphWeights[i] = cur;
            }
        }
        lastMorphSentMs = nowMs;
        if (!changed.isEmpty()) {
            int seq = (localMorphSeq++) & 0xFFFF;
            sendRaw(MpSyncCodec.encodeMorphFrame(new MpSyncCodec.MorphFrame(seq, changed)));
        }
    }

    private void rebuildLocalDictionary(long handle) {
        localModelHandle = handle;
        List<String> allNames = parseBoneNames(handle);
        List<String> selectedNames = new ArrayList<>();
        List<Integer> selectedIndices = new ArrayList<>();
        Set<String> seen = new HashSet<>();

        // 优先收录标准核心主骨（16 段布娃娃基础骨）
        for (String[] candidates : RAGDOLL_BODY_BONE_CANDIDATES) {
            for (String c : candidates) {
                int idx = allNames.indexOf(c);
                if (idx >= 0 && seen.add(c)) {
                    selectedNames.add(c);
                    selectedIndices.add(idx);
                    break;
                }
            }
        }
        // 再收录可移动根骨/IK 骨以及模型中的前序自定义骨（上限 128 根，避免大包）
        for (int i = 0; i < allNames.size() && selectedNames.size() < MpSyncProtocol.MAX_DICT_BONES; i++) {
            String name = allNames.get(i);
            if (name == null || name.isEmpty() || !seen.add(name)) {
                continue;
            }
            if (name.startsWith("髪") || name.startsWith("前髪") || name.startsWith("後髪")
                    || name.startsWith("スカート") || name.startsWith("skirt")) {
                // 头发/裙摆次级物理骨不同步，交由对端本地 Bullet3 模拟
                continue;
            }
            selectedNames.add(name);
            selectedIndices.add(i);
        }

        localDictNames = Collections.unmodifiableList(selectedNames);
        localDictHash = MpSyncCodec.computeDictHash(localDictNames);
        localBoneIndices = selectedIndices.stream().mapToInt(Integer::intValue).toArray();
        curLocalPoses7 = new float[localBoneIndices.length * 7];
        prevLocalPoses7 = new float[localBoneIndices.length * 7];

        int morphCount = Math.min(MpSyncProtocol.MAX_MORPH_ENTRIES, NativeMpSyncBridge.getMorphCount(handle));
        localMorphNames = new String[morphCount];
        localMorphWeights = new float[morphCount];
        prevLocalMorphWeights = new float[morphCount];
        for (int i = 0; i < morphCount; i++) {
            String mName = NativeMpSyncBridge.getMorphName(handle, i);
            localMorphNames[i] = mName == null ? "" : mName;
        }
    }

    private void ensureRemoteBoneMapping(RemotePeer peer, long targetHandle) {
        if (peer.cachedTargetModelHandle == targetHandle) {
            return;
        }
        List<String> targetNames = parseBoneNames(targetHandle);
        Map<String, Integer> nameToIdx = new HashMap<>(targetNames.size() * 2);
        for (int i = 0; i < targetNames.size(); i++) {
            nameToIdx.putIfAbsent(targetNames.get(i), i);
        }
        int[] mapped = new int[peer.dictNames.size()];
        for (int i = 0; i < peer.dictNames.size(); i++) {
            mapped[i] = nameToIdx.getOrDefault(peer.dictNames.get(i), -1);
        }
        peer.mappedBoneIndices = mapped;

        int morphCount = NativeMpSyncBridge.getMorphCount(targetHandle);
        Map<String, Integer> morphMap = new HashMap<>(morphCount * 2);
        for (int i = 0; i < morphCount; i++) {
            String name = NativeMpSyncBridge.getMorphName(targetHandle, i);
            if (name != null && !name.isEmpty()) {
                morphMap.putIfAbsent(name, i);
            }
        }
        peer.morphNameToIndex = morphMap;
        peer.mergedBonePoses.clear();
        peer.smoothedBonePoses.clear();
        peer.cachedTargetModelHandle = targetHandle;
    }

    private static List<String> parseBoneNames(long modelHandle) {
        String json = NativeMpSyncBridge.getBoneNamesJson(modelHandle);
        if (json == null || json.isEmpty()) {
            return List.of();
        }
        try {
            List<String> parsed = GSON.fromJson(json, STRING_LIST_TYPE);
            return parsed == null ? List.of() : parsed;
        } catch (RuntimeException ignored) {
            return List.of();
        }
    }

    private void clearRemoteOverride(Minecraft mc, RemotePeer peer) {
        peer.hasActiveBoneOverride = false;
        peer.mergedBonePoses.clear();
        peer.smoothedBonePoses.clear();
        if (mc.level == null) {
            return;
        }
        Player target = mc.level.getPlayerByUUID(peer.playerId);
        if (target == null) {
            return;
        }
        try (PlayerModelResolver.Result resolved = PlayerModelResolver.resolve(target)) {
            if (resolved != null) {
                NativeMpSyncBridge.clearRemoteBoneOverrides(resolved.model().handle());
            }
        }
    }

    private void sendHelloIfNeeded(long nowMs, boolean force) {
        MpSyncProtocol.Capabilities caps = buildLocalCapabilities();
        if (!force && caps.equals(lastSentCaps) && nowMs - lastHelloSentMs < HELLO_HEARTBEAT_MS) {
            return;
        }
        sendRaw(MpSyncCodec.encodeHello(caps));
        lastSentCaps = caps;
        lastHelloSentMs = nowMs;
    }

    private static MpSyncProtocol.Capabilities buildLocalCapabilities() {
        int flags = MpSyncProtocol.buildFlags(
                ConfigManager.isMpSyncEnabled(),
                ConfigManager.isMpSyncCustomBones(),
                ConfigManager.isMpSyncRagdoll(),
                ConfigManager.isMpSyncMorphs(),
                ConfigManager.isMpP2pEnabled());
        return new MpSyncProtocol.Capabilities(
                MpSyncProtocol.PROTOCOL_VERSION,
                flags,
                17.5f,
                ConfigManager.getMpSyncRateHz(),
                ConfigManager.getMpMaxP2pPeers());
    }

    private int countActiveP2pSlots() {
        int count = 0;
        for (RemotePeer peer : remotePeers.values()) {
            if (peer.stateMachine.occupiesP2pSlot()) {
                count++;
            }
        }
        return count;
    }

    private void updateMetrics(long nowMs, int effectiveChunks, int serverChunks) {
        int total = 0, p2p = 0, relay = 0, probing = 0, grace = 0;
        for (RemotePeer peer : remotePeers.values()) {
            MpPeerStateMachine.State st = peer.stateMachine.state();
            if (st == MpPeerStateMachine.State.IDLE) continue;
            total++;
            switch (st) {
                case P2P_DIRECT -> p2p++;
                case P2P_PROBING -> probing++;
                case P2P_GRACE -> grace++;
                case RELAY_ACTIVE, RELAY_ONLY -> relay++;
                default -> { }
            }
        }
        MpSyncMetrics.getInstance().updatePeerCounts(
                ConfigManager.isMpP2pEnabled(),
                total, p2p, relay, probing, grace,
                ConfigManager.getMpMaxP2pPeers(),
                p2pCoordinator.averageRttMs(),
                effectiveChunks,
                serverChunks);
    }

    private boolean isTransportAvailable() {
        BooleanSupplier supplier = relayAvailable;
        return supplier != null && supplier.getAsBoolean();
    }

    private void sendRaw(byte[] packet) {
        if (packet == null || packet.length == 0 || packet.length > MpSyncProtocol.MAX_PACKET_BYTES) {
            return;
        }
        // 高频骨骼/表情/布娃娃包优先走已验证的加密 P2P 直连，未直连的活跃对端自动走 MC 服务端中转
        byte type = MpSyncProtocol.peekType(packet);
        if (MpSyncProtocol.isHighFrequencyType(type)) {
            boolean needRelay = false;
            boolean sentAnyDirect = false;
            for (RemotePeer peer : remotePeers.values()) {
                if (!peer.stateMachine.shouldSendPoseTraffic()) {
                    continue;
                }
                if (peer.stateMachine.shouldUseDirectP2pForData()) {
                    if (p2pCoordinator.sendDirectData(peer.playerId, packet)) {
                        sentAnyDirect = true;
                        MpSyncMetrics.getInstance().recordSent(packet.length);
                    } else {
                        needRelay = true;
                    }
                } else {
                    needRelay = true;
                }
            }
            if (!needRelay && sentAnyDirect) {
                return;
            }
        }
        Consumer<byte[]> sender = relaySender;
        if (sender != null && isTransportAvailable()) {
            sender.accept(packet);
            MpSyncMetrics.getInstance().recordSent(packet.length);
        }
    }
}
