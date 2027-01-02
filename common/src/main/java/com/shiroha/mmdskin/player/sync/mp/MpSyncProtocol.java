/* 文件职责：定义多人联机同步协议常量、包类型枚举、能力位掩码与双方互开判断。 */
package com.shiroha.mmdskin.player.sync.mp;

/**
 * MMD GO 多人联机同步协议定义（仅传输骨骼/表情/16段布娃娃姿态，永不传输 PMX/贴图文件）。
 */
public final class MpSyncProtocol {
    public static final int PROTOCOL_VERSION = 1;
    /** 单个联机同步二进制包硬上限（字节），防止恶意大包放大。 */
    public static final int MAX_PACKET_BYTES = 1536;
    /** 单次字典协商允许携带的最大骨骼名数。 */
    public static final int MAX_DICT_BONES = 128;
    /** 单条骨骼名最大 UTF-8 字节数。 */
    public static final int MAX_BONE_NAME_BYTES = 64;
    /** 死亡布娃娃固定解剖学刚体段数（与 rust_engine::ragdoll::spec::BODY_COUNT 一致）。 */
    public static final int RAGDOLL_BODY_COUNT = 16;
    /** 单帧最多允许携带的表情 Morph 条目数。 */
    public static final int MAX_MORPH_ENTRIES = 64;

    // 1 字节包类型
    public static final byte TYPE_HELLO = 1;
    public static final byte TYPE_BONE_DICT = 2;
    public static final byte TYPE_POSE_FRAME = 3;
    public static final byte TYPE_MORPH_FRAME = 4;
    public static final byte TYPE_RAGDOLL_START = 5;
    public static final byte TYPE_RAGDOLL_POSE = 6;
    public static final byte TYPE_RAGDOLL_FREEZE = 7;
    public static final byte TYPE_RAGDOLL_REMOVE = 8;
    public static final byte TYPE_PEER_RESET = 9;
    /** 第二阶段 ICE/STUN 定向信令包类型。 */
    public static final byte TYPE_P2P_SIGNAL = 10;
    /** 服务端下发给客户端的元信息（当前携带独立服同端口 UDP STUN 端口，禁止客户端伪造中转）。 */
    public static final byte TYPE_SERVER_META = 11;
    /** 服务端发出的控制帧专用发送者伪 UUID。 */
    public static final java.util.UUID SERVER_SENDER_UUID = new java.util.UUID(0L, 0L);

    // 能力位掩码
    public static final int CAP_SYNC_ENABLED = 1 << 0;
    public static final int CAP_CUSTOM_BONES = 1 << 1;
    public static final int CAP_RAGDOLL = 1 << 2;
    public static final int CAP_MORPHS = 1 << 3;
    public static final int CAP_P2P_ENABLED = 1 << 4;

    public record Capabilities(
            int version,
            int flags,
            float modelHeightUnits,
            int preferredRateHz,
            int maxP2pPeers) {
        public static final Capabilities DISABLED = new Capabilities(PROTOCOL_VERSION, 0, 17.5f, 15, 12);

        public Capabilities {
            modelHeightUnits = Float.isFinite(modelHeightUnits)
                    ? Math.clamp(modelHeightUnits, 2.0f, 60.0f)
                    : 17.5f;
            preferredRateHz = preferredRateHz <= 12 ? 10 : (preferredRateHz >= 18 ? 20 : 15);
            maxP2pPeers = Math.clamp(maxP2pPeers, 5, 50);
        }

        public boolean syncEnabled() {
            return version == PROTOCOL_VERSION && (flags & CAP_SYNC_ENABLED) != 0;
        }

        public boolean customBones() {
            return syncEnabled() && (flags & CAP_CUSTOM_BONES) != 0;
        }

        public boolean ragdoll() {
            return syncEnabled() && (flags & CAP_RAGDOLL) != 0;
        }

        public boolean morphs() {
            return syncEnabled() && (flags & CAP_MORPHS) != 0;
        }

        public boolean p2pEnabled() {
            return syncEnabled() && (flags & CAP_P2P_ENABLED) != 0;
        }

        public boolean canSyncWith(Capabilities other) {
            return other != null && this.syncEnabled() && other.syncEnabled();
        }

        public boolean canSyncBonesWith(Capabilities other) {
            return other != null && this.customBones() && other.customBones();
        }

        public boolean canSyncRagdollWith(Capabilities other) {
            return other != null && this.ragdoll() && other.ragdoll();
        }

        public boolean canSyncMorphsWith(Capabilities other) {
            return other != null && this.morphs() && other.morphs();
        }

        public boolean canP2pWith(Capabilities other) {
            return other != null && this.p2pEnabled() && other.p2pEnabled();
        }
    }

    public static int buildFlags(boolean syncEnabled, boolean customBones, boolean ragdoll,
                                 boolean morphs, boolean p2pEnabled) {
        if (!syncEnabled) {
            return 0;
        }
        int flags = CAP_SYNC_ENABLED;
        if (customBones) flags |= CAP_CUSTOM_BONES;
        if (ragdoll) flags |= CAP_RAGDOLL;
        if (morphs) flags |= CAP_MORPHS;
        if (p2pEnabled) flags |= CAP_P2P_ENABLED;
        return flags;
    }

    public static byte peekType(byte[] data) {
        return (data == null || data.length == 0) ? 0 : data[0];
    }

    public static boolean isRelayableType(byte type) {
        return type == TYPE_BONE_DICT
                || type == TYPE_POSE_FRAME
                || type == TYPE_MORPH_FRAME
                || type == TYPE_RAGDOLL_START
                || type == TYPE_RAGDOLL_POSE
                || type == TYPE_RAGDOLL_FREEZE
                || type == TYPE_RAGDOLL_REMOVE
                || type == TYPE_PEER_RESET;
    }

    public static boolean isHighFrequencyType(byte type) {
        return type == TYPE_POSE_FRAME || type == TYPE_MORPH_FRAME || type == TYPE_RAGDOLL_POSE;
    }

    private MpSyncProtocol() {
    }
}
