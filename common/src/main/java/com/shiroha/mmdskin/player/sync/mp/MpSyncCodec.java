/* 文件职责：实现多人联机骨骼/表情/16段布娃娃的二进制编解码与 Smallest-Three 四元数压缩。 */
package com.shiroha.mmdskin.player.sync.mp;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * 紧凑二进制编解码器。
 *
 * <p>旋转使用 Smallest-Three 四元数压缩（2 bit 最大分量下标 + 3 × 10 bit 有符号分量 = 4 字节/骨），
 * 最大角误差 &lt; 0.1°；平移使用 int16 定点量化（6 字节/骨）。
 */
public final class MpSyncCodec {
    private static final float INV_SQRT_2 = 0.70710678f;
    private static final float QUAT_MAX_INT = 511.0f;
    public static final float LOCAL_POS_SCALE = 0.005f;
    public static final float RAGDOLL_POS_SCALE = 0.01f;
    public static final float DEFAULT_ROT_DEADZONE_RAD = 0.0087f; // ~0.5°
    public static final float DEFAULT_POS_DEADZONE = 0.02f;

    public static final byte BONE_FLAG_HAS_TRANSLATION = 1 << 0;
    public static final byte POSE_FLAG_KEYFRAME = 1 << 0;

    public record BoneDelta(int dictIndex, float tx, float ty, float tz, boolean hasTranslation,
                            float qx, float qy, float qz, float qw) {
    }

    public record PoseFrame(int seq, boolean keyframe, int dictHash, float sourceHeightUnits,
                            List<BoneDelta> bones) {
    }

    public record BoneDict(int dictHash, List<String> boneNames) {
    }

    public record MorphEntry(String name, float weight) {
    }

    public record MorphFrame(int seq, List<MorphEntry> entries) {
    }

    public record RagdollStart(int corpseSyncId, double worldX, double worldY, double worldZ,
                               float yawRadians, float modelHeightUnits,
                               boolean hasPhysicsParams,
                               float velX, float velY, float velZ,
                               float jointStrength,
                               float friction, float restitution,
                               float linearDamping, float angularDamping,
                               float gravityMultiplier,
                               float randomSeed) {
        public RagdollStart(int corpseSyncId, double worldX, double worldY, double worldZ,
                            float yawRadians, float modelHeightUnits) {
            this(corpseSyncId, worldX, worldY, worldZ, yawRadians, modelHeightUnits,
                    false, 0.0f, 0.0f, 0.0f, 0.0f, 0.70f, 0.04f, 0.22f, 0.55f, 1.0f, 0.0f);
        }
    }

    public record RagdollBodyPose(int bodyIndex, float px, float py, float pz,
                                  float qx, float qy, float qz, float qw) {
    }

    public record RagdollPoseFrame(int corpseSyncId, int seq, boolean frozen, List<RagdollBodyPose> bodies) {
    }

    private MpSyncCodec() {
    }

    // ==================== 压缩原语 ====================

    /** 将单位四元数 (x,y,z,w) 压缩为 4 字节 int（Smallest-Three）。 */
    public static int packQuat(float x, float y, float z, float w) {
        if (!Float.isFinite(x) || !Float.isFinite(y) || !Float.isFinite(z) || !Float.isFinite(w)) {
            return packNormalizedQuat(0.0f, 0.0f, 0.0f, 1.0f);
        }
        float lenSq = x * x + y * y + z * z + w * w;
        if (lenSq < 1e-8f) {
            return packNormalizedQuat(0.0f, 0.0f, 0.0f, 1.0f);
        }
        float invLen = (float) (1.0 / Math.sqrt(lenSq));
        return packNormalizedQuat(x * invLen, y * invLen, z * invLen, w * invLen);
    }

    private static int packNormalizedQuat(float x, float y, float z, float w) {
        float ax = Math.abs(x), ay = Math.abs(y), az = Math.abs(z), aw = Math.abs(w);
        int maxIdx = 0;
        float maxVal = ax;
        if (ay > maxVal) { maxIdx = 1; maxVal = ay; }
        if (az > maxVal) { maxIdx = 2; maxVal = az; }
        if (aw > maxVal) { maxIdx = 3; }

        float[] c = {x, y, z, w};
        float sign = c[maxIdx] < 0.0f ? -1.0f : 1.0f;
        int packed = (maxIdx & 0x3) << 30;
        int shift = 20;
        for (int i = 0; i < 4; i++) {
            if (i == maxIdx) continue;
            float v = Math.clamp((c[i] * sign) / INV_SQRT_2, -1.0f, 1.0f);
            int q = Math.round(v * QUAT_MAX_INT); // -511..511
            packed |= (q & 0x3FF) << shift;
            shift -= 10;
        }
        return packed;
    }

    /** 将 4 字节 Smallest-Three 四元数解压写入 out[offset..offset+4]（顺序 x, y, z, w）。 */
    public static void unpackQuat(int packed, float[] out, int offset) {
        int maxIdx = (packed >>> 30) & 0x3;
        int a = signExtend10((packed >>> 20) & 0x3FF);
        int b = signExtend10((packed >>> 10) & 0x3FF);
        int c = signExtend10(packed & 0x3FF);

        float fa = (a / QUAT_MAX_INT) * INV_SQRT_2;
        float fb = (b / QUAT_MAX_INT) * INV_SQRT_2;
        float fc = (c / QUAT_MAX_INT) * INV_SQRT_2;
        float sumSq = fa * fa + fb * fb + fc * fc;
        float fm = (float) Math.sqrt(Math.max(0.0f, 1.0f - sumSq));

        float[] vals = {fa, fb, fc};
        int vi = 0;
        for (int i = 0; i < 4; i++) {
            out[offset + i] = (i == maxIdx) ? fm : vals[vi++];
        }
    }

    private static int signExtend10(int value) {
        return (value << 22) >> 22;
    }

    public static short packCoord(float value, float scale) {
        if (!Float.isFinite(value) || scale <= 0.0f) {
            return 0;
        }
        int q = Math.round(value / scale);
        return (short) Math.clamp(q, Short.MIN_VALUE, Short.MAX_VALUE);
    }

    public static float unpackCoord(short value, float scale) {
        return value * scale;
    }

    /** 回绕安全的 u16 序号新旧判定。 */
    public static boolean isSeqNewer(int candidate, int lastSeen) {
        int diff = (candidate - lastSeen) & 0xFFFF;
        return diff > 0 && diff < 0x8000;
    }

    /** 计算两个单位四元数之间的夹角（弧度）。 */
    public static float quatAngleDiffRad(float ax, float ay, float az, float aw,
                                         float bx, float by, float bz, float bw) {
        float dot = Math.abs(ax * bx + ay * by + az * bz + aw * bw);
        dot = Math.min(1.0f, dot);
        return (float) (2.0 * Math.acos(dot));
    }

    /** 按身高比例归一化根骨平移，避免高个子驱动矮个子时悬空或入地。 */
    public static float scaleRootTranslation(float value, float sourceHeight, float targetHeight) {
        if (!Float.isFinite(value) || !Float.isFinite(sourceHeight) || !Float.isFinite(targetHeight)
                || sourceHeight < 1e-3f || targetHeight < 1e-3f) {
            return value;
        }
        float ratio = Math.clamp(targetHeight / sourceHeight, 0.25f, 4.0f);
        return value * ratio;
    }

    /** 计算骨名列表的稳定 FNV-1a 32-bit 哈希。 */
    public static int computeDictHash(List<String> boneNames) {
        int hash = 0x811c9dc5;
        for (String name : boneNames) {
            byte[] bytes = name.getBytes(StandardCharsets.UTF_8);
            for (byte b : bytes) {
                hash ^= (b & 0xFF);
                hash *= 0x01000193;
            }
            hash ^= 0xFF;
            hash *= 0x01000193;
        }
        return hash;
    }

    // ==================== 编解码：Hello ====================

    public static byte[] encodeHello(MpSyncProtocol.Capabilities caps) {
        ByteBuffer buf = ByteBuffer.allocate(16).order(ByteOrder.BIG_ENDIAN);
        buf.put(MpSyncProtocol.TYPE_HELLO);
        buf.put((byte) caps.version());
        buf.putShort((short) caps.flags());
        buf.putFloat(caps.modelHeightUnits());
        buf.put((byte) caps.preferredRateHz());
        buf.put((byte) caps.maxP2pPeers());
        return Arrays.copyOf(buf.array(), buf.position());
    }

    public static MpSyncProtocol.Capabilities decodeHello(byte[] data) {
        if (data == null || data.length < 10 || data[0] != MpSyncProtocol.TYPE_HELLO) {
            return null;
        }
        ByteBuffer buf = ByteBuffer.wrap(data).order(ByteOrder.BIG_ENDIAN);
        buf.get(); // type
        int version = buf.get() & 0xFF;
        int flags = buf.getShort() & 0xFFFF;
        float height = buf.getFloat();
        int rateHz = buf.get() & 0xFF;
        int maxPeers = buf.get() & 0xFF;
        return new MpSyncProtocol.Capabilities(version, flags, height, rateHz, maxPeers);
    }

    // ==================== 编解码：BoneDict ====================

    public static byte[] encodeBoneDict(List<String> boneNames) {
        int hash = computeDictHash(boneNames);
        ByteBuffer buf = ByteBuffer.allocate(MpSyncProtocol.MAX_PACKET_BYTES).order(ByteOrder.BIG_ENDIAN);
        buf.put(MpSyncProtocol.TYPE_BONE_DICT);
        buf.putInt(hash);
        int countPos = buf.position();
        buf.putShort((short) 0);
        int written = 0;
        for (String name : boneNames) {
            if (written >= MpSyncProtocol.MAX_DICT_BONES || name == null || name.isEmpty()) {
                continue;
            }
            byte[] utf8 = name.getBytes(StandardCharsets.UTF_8);
            if (utf8.length > MpSyncProtocol.MAX_BONE_NAME_BYTES) {
                continue;
            }
            if (buf.remaining() < 1 + utf8.length) {
                break;
            }
            buf.put((byte) utf8.length);
            buf.put(utf8);
            written++;
        }
        buf.putShort(countPos, (short) written);
        return Arrays.copyOf(buf.array(), buf.position());
    }

    public static BoneDict decodeBoneDict(byte[] data) {
        if (data == null || data.length < 7 || data.length > MpSyncProtocol.MAX_PACKET_BYTES
                || data[0] != MpSyncProtocol.TYPE_BONE_DICT) {
            return null;
        }
        ByteBuffer buf = ByteBuffer.wrap(data).order(ByteOrder.BIG_ENDIAN);
        buf.get();
        int hash = buf.getInt();
        int count = buf.getShort() & 0xFFFF;
        if (count > MpSyncProtocol.MAX_DICT_BONES) {
            return null;
        }
        List<String> names = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            if (buf.remaining() < 1) {
                return null;
            }
            int len = buf.get() & 0xFF;
            if (len == 0 || len > MpSyncProtocol.MAX_BONE_NAME_BYTES || buf.remaining() < len) {
                return null;
            }
            byte[] utf8 = new byte[len];
            buf.get(utf8);
            names.add(new String(utf8, StandardCharsets.UTF_8));
        }
        return new BoneDict(hash, names);
    }

    // ==================== 编解码：PoseFrame ====================

    public static byte[] encodePoseFrame(PoseFrame frame) {
        ByteBuffer buf = ByteBuffer.allocate(MpSyncProtocol.MAX_PACKET_BYTES).order(ByteOrder.BIG_ENDIAN);
        buf.put(MpSyncProtocol.TYPE_POSE_FRAME);
        buf.putShort((short) (frame.seq() & 0xFFFF));
        buf.put(frame.keyframe() ? POSE_FLAG_KEYFRAME : 0);
        buf.putInt(frame.dictHash());
        buf.putShort(packCoord(frame.sourceHeightUnits(), 0.01f));
        int countPos = buf.position();
        buf.put((byte) 0);
        int written = 0;
        for (BoneDelta b : frame.bones()) {
            int entryBytes = 2 + 4 + (b.hasTranslation() ? 6 : 0);
            if (written >= 255 || buf.remaining() < entryBytes) {
                break;
            }
            int encodedIdx = (b.dictIndex() & 0x7FFF) | (b.hasTranslation() ? 0x8000 : 0);
            buf.putShort((short) encodedIdx);
            buf.putInt(packQuat(b.qx(), b.qy(), b.qz(), b.qw()));
            if (b.hasTranslation()) {
                buf.putShort(packCoord(b.tx(), LOCAL_POS_SCALE));
                buf.putShort(packCoord(b.ty(), LOCAL_POS_SCALE));
                buf.putShort(packCoord(b.tz(), LOCAL_POS_SCALE));
            }
            written++;
        }
        buf.put(countPos, (byte) written);
        return Arrays.copyOf(buf.array(), buf.position());
    }

    public static PoseFrame decodePoseFrame(byte[] data) {
        if (data == null || data.length < 11 || data.length > MpSyncProtocol.MAX_PACKET_BYTES
                || data[0] != MpSyncProtocol.TYPE_POSE_FRAME) {
            return null;
        }
        ByteBuffer buf = ByteBuffer.wrap(data).order(ByteOrder.BIG_ENDIAN);
        buf.get();
        int seq = buf.getShort() & 0xFFFF;
        boolean keyframe = (buf.get() & POSE_FLAG_KEYFRAME) != 0;
        int dictHash = buf.getInt();
        float sourceHeight = unpackCoord(buf.getShort(), 0.01f);
        int count = buf.get() & 0xFF;
        List<BoneDelta> bones = new ArrayList<>(count);
        float[] q = new float[4];
        for (int i = 0; i < count; i++) {
            if (buf.remaining() < 6) {
                return null;
            }
            int encodedIdx = buf.getShort() & 0xFFFF;
            boolean hasTrans = (encodedIdx & 0x8000) != 0;
            int dictIdx = encodedIdx & 0x7FFF;
            unpackQuat(buf.getInt(), q, 0);
            float tx = 0.0f, ty = 0.0f, tz = 0.0f;
            if (hasTrans) {
                if (buf.remaining() < 6) {
                    return null;
                }
                tx = unpackCoord(buf.getShort(), LOCAL_POS_SCALE);
                ty = unpackCoord(buf.getShort(), LOCAL_POS_SCALE);
                tz = unpackCoord(buf.getShort(), LOCAL_POS_SCALE);
            }
            bones.add(new BoneDelta(dictIdx, tx, ty, tz, hasTrans, q[0], q[1], q[2], q[3]));
        }
        return new PoseFrame(seq, keyframe, dictHash, sourceHeight, bones);
    }

    // ==================== 编解码：MorphFrame ====================

    public static byte[] encodeMorphFrame(MorphFrame frame) {
        ByteBuffer buf = ByteBuffer.allocate(MpSyncProtocol.MAX_PACKET_BYTES).order(ByteOrder.BIG_ENDIAN);
        buf.put(MpSyncProtocol.TYPE_MORPH_FRAME);
        buf.putShort((short) (frame.seq() & 0xFFFF));
        int countPos = buf.position();
        buf.put((byte) 0);
        int written = 0;
        for (MorphEntry e : frame.entries()) {
            if (written >= MpSyncProtocol.MAX_MORPH_ENTRIES || e.name() == null || e.name().isEmpty()) {
                continue;
            }
            byte[] utf8 = e.name().getBytes(StandardCharsets.UTF_8);
            if (utf8.length > 48 || buf.remaining() < 2 + utf8.length) {
                break;
            }
            int w = Math.round(Math.clamp(Float.isFinite(e.weight()) ? e.weight() : 0.0f, 0.0f, 1.0f) * 255.0f);
            buf.put((byte) utf8.length);
            buf.put(utf8);
            buf.put((byte) w);
            written++;
        }
        buf.put(countPos, (byte) written);
        return Arrays.copyOf(buf.array(), buf.position());
    }

    public static MorphFrame decodeMorphFrame(byte[] data) {
        if (data == null || data.length < 4 || data.length > MpSyncProtocol.MAX_PACKET_BYTES
                || data[0] != MpSyncProtocol.TYPE_MORPH_FRAME) {
            return null;
        }
        ByteBuffer buf = ByteBuffer.wrap(data).order(ByteOrder.BIG_ENDIAN);
        buf.get();
        int seq = buf.getShort() & 0xFFFF;
        int count = buf.get() & 0xFF;
        if (count > MpSyncProtocol.MAX_MORPH_ENTRIES) {
            return null;
        }
        List<MorphEntry> entries = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            if (buf.remaining() < 2) {
                return null;
            }
            int len = buf.get() & 0xFF;
            if (len == 0 || len > 48 || buf.remaining() < len + 1) {
                return null;
            }
            byte[] utf8 = new byte[len];
            buf.get(utf8);
            float weight = (buf.get() & 0xFF) / 255.0f;
            entries.add(new MorphEntry(new String(utf8, StandardCharsets.UTF_8), weight));
        }
        return new MorphFrame(seq, entries);
    }

    // ==================== 编解码：Ragdoll (16 段) ====================

    public static byte[] encodeRagdollStart(RagdollStart start) {
        ByteBuffer buf = ByteBuffer.allocate(start.hasPhysicsParams() ? 77 : 37)
                .order(ByteOrder.BIG_ENDIAN);
        buf.put(MpSyncProtocol.TYPE_RAGDOLL_START);
        buf.putInt(start.corpseSyncId());
        buf.putDouble(start.worldX());
        buf.putDouble(start.worldY());
        buf.putDouble(start.worldZ());
        buf.putFloat(start.yawRadians());
        buf.putFloat(start.modelHeightUnits());
        if (start.hasPhysicsParams()) {
            buf.putFloat(start.velX());
            buf.putFloat(start.velY());
            buf.putFloat(start.velZ());
            buf.putFloat(start.jointStrength());
            buf.putFloat(start.friction());
            buf.putFloat(start.restitution());
            buf.putFloat(start.linearDamping());
            buf.putFloat(start.angularDamping());
            buf.putFloat(start.gravityMultiplier());
            buf.putFloat(start.randomSeed());
        }
        return Arrays.copyOf(buf.array(), buf.position());
    }

    public static RagdollStart decodeRagdollStart(byte[] data) {
        if (data == null || data.length < 37 || data[0] != MpSyncProtocol.TYPE_RAGDOLL_START) {
            return null;
        }
        ByteBuffer buf = ByteBuffer.wrap(data).order(ByteOrder.BIG_ENDIAN);
        buf.get();
        int corpseId = buf.getInt();
        double x = buf.getDouble();
        double y = buf.getDouble();
        double z = buf.getDouble();
        float yaw = buf.getFloat();
        float height = buf.getFloat();
        if (!Double.isFinite(x) || !Double.isFinite(y) || !Double.isFinite(z)
                || !Float.isFinite(yaw) || !Float.isFinite(height)) {
            return null;
        }
        if (data.length >= 77) {
            float vx = buf.getFloat();
            float vy = buf.getFloat();
            float vz = buf.getFloat();
            float jointStrength = buf.getFloat();
            float friction = buf.getFloat();
            float restitution = buf.getFloat();
            float linearDamping = buf.getFloat();
            float angularDamping = buf.getFloat();
            float gravityMultiplier = buf.getFloat();
            float randomSeed = buf.getFloat();
            if (!Float.isFinite(vx) || !Float.isFinite(vy) || !Float.isFinite(vz)
                    || !Float.isFinite(jointStrength) || !Float.isFinite(friction)
                    || !Float.isFinite(restitution) || !Float.isFinite(linearDamping)
                    || !Float.isFinite(angularDamping) || !Float.isFinite(gravityMultiplier)
                    || !Float.isFinite(randomSeed)) {
                return null;
            }
            return new RagdollStart(
                    corpseId, x, y, z, yaw, Math.clamp(height, 2.0f, 120.0f),
                    true,
                    Math.clamp(vx, -30.0f, 30.0f),
                    Math.clamp(vy, -30.0f, 30.0f),
                    Math.clamp(vz, -30.0f, 30.0f),
                    Math.clamp(jointStrength, 0.05f, 5.0f),
                    Math.clamp(friction, 0.0f, 2.0f),
                    Math.clamp(restitution, 0.0f, 1.0f),
                    Math.clamp(linearDamping, 0.0f, 0.99f),
                    Math.clamp(angularDamping, 0.0f, 0.99f),
                    Math.clamp(gravityMultiplier, 0.0f, 3.0f),
                    Math.max(0.0f, randomSeed));
        }
        return new RagdollStart(corpseId, x, y, z, yaw, Math.clamp(height, 2.0f, 120.0f));
    }

    public static byte[] encodeRagdollPose(RagdollPoseFrame frame) {
        int mask = 0;
        for (RagdollBodyPose b : frame.bodies()) {
            if (b.bodyIndex() >= 0 && b.bodyIndex() < MpSyncProtocol.RAGDOLL_BODY_COUNT) {
                mask |= (1 << b.bodyIndex());
            }
        }
        ByteBuffer buf = ByteBuffer.allocate(10 + MpSyncProtocol.RAGDOLL_BODY_COUNT * 10)
                .order(ByteOrder.BIG_ENDIAN);
        buf.put(frame.frozen() ? MpSyncProtocol.TYPE_RAGDOLL_FREEZE : MpSyncProtocol.TYPE_RAGDOLL_POSE);
        buf.putInt(frame.corpseSyncId());
        buf.putShort((short) (frame.seq() & 0xFFFF));
        buf.putShort((short) mask);
        for (int idx = 0; idx < MpSyncProtocol.RAGDOLL_BODY_COUNT; idx++) {
            if ((mask & (1 << idx)) == 0) continue;
            RagdollBodyPose found = null;
            for (RagdollBodyPose b : frame.bodies()) {
                if (b.bodyIndex() == idx) {
                    found = b;
                    break;
                }
            }
            if (found == null) continue;
            buf.putShort(packCoord(found.px(), RAGDOLL_POS_SCALE));
            buf.putShort(packCoord(found.py(), RAGDOLL_POS_SCALE));
            buf.putShort(packCoord(found.pz(), RAGDOLL_POS_SCALE));
            buf.putInt(packQuat(found.qx(), found.qy(), found.qz(), found.qw()));
        }
        return Arrays.copyOf(buf.array(), buf.position());
    }

    public static RagdollPoseFrame decodeRagdollPose(byte[] data) {
        if (data == null || data.length < 9 || data.length > MpSyncProtocol.MAX_PACKET_BYTES) {
            return null;
        }
        byte type = data[0];
        if (type != MpSyncProtocol.TYPE_RAGDOLL_POSE && type != MpSyncProtocol.TYPE_RAGDOLL_FREEZE) {
            return null;
        }
        ByteBuffer buf = ByteBuffer.wrap(data).order(ByteOrder.BIG_ENDIAN);
        buf.get();
        int corpseId = buf.getInt();
        int seq = buf.getShort() & 0xFFFF;
        int mask = buf.getShort() & 0xFFFF;
        List<RagdollBodyPose> bodies = new ArrayList<>();
        float[] q = new float[4];
        for (int idx = 0; idx < MpSyncProtocol.RAGDOLL_BODY_COUNT; idx++) {
            if ((mask & (1 << idx)) == 0) continue;
            if (buf.remaining() < 10) {
                return null;
            }
            float px = unpackCoord(buf.getShort(), RAGDOLL_POS_SCALE);
            float py = unpackCoord(buf.getShort(), RAGDOLL_POS_SCALE);
            float pz = unpackCoord(buf.getShort(), RAGDOLL_POS_SCALE);
            unpackQuat(buf.getInt(), q, 0);
            bodies.add(new RagdollBodyPose(idx, px, py, pz, q[0], q[1], q[2], q[3]));
        }
        return new RagdollPoseFrame(corpseId, seq, type == MpSyncProtocol.TYPE_RAGDOLL_FREEZE, bodies);
    }

    public static byte[] encodeRagdollRemove(int corpseSyncId) {
        return ByteBuffer.allocate(5).order(ByteOrder.BIG_ENDIAN)
                .put(MpSyncProtocol.TYPE_RAGDOLL_REMOVE)
                .putInt(corpseSyncId)
                .array();
    }

    public static Integer decodeRagdollRemove(byte[] data) {
        if (data == null || data.length < 5 || data[0] != MpSyncProtocol.TYPE_RAGDOLL_REMOVE) {
            return null;
        }
        return ByteBuffer.wrap(data).order(ByteOrder.BIG_ENDIAN).getInt(1);
    }

    public static byte[] encodePeerReset() {
        return new byte[]{MpSyncProtocol.TYPE_PEER_RESET};
    }

    public static byte[] encodeServerMeta(int stunPort) {
        int clamped = Math.clamp(stunPort, 0, 65535);
        return new byte[]{
                MpSyncProtocol.TYPE_SERVER_META,
                (byte) ((clamped >>> 8) & 0xFF),
                (byte) (clamped & 0xFF)
        };
    }

    public static Integer decodeServerMeta(byte[] data) {
        if (data == null || data.length < 3 || data[0] != MpSyncProtocol.TYPE_SERVER_META) {
            return null;
        }
        return ((data[1] & 0xFF) << 8) | (data[2] & 0xFF);
    }
}
