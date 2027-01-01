/* 文件职责：验证 Smallest-Three 四元数压缩误差、骨名字典、姿态帧、表情帧、16 段布娃娃帧与序号回绕边界。 */
package com.shiroha.mmdskin.player.sync.mp;

import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MpSyncCodecTest {

    @Test
    void smallestThreeQuaternionRoundTripStaysWithinSubDegreePrecision() {
        float[][] tests = {
                {0.0f, 0.0f, 0.0f, 1.0f},
                {0.0f, 0.0f, 0.0f, -1.0f},
                {0.70710678f, 0.0f, 0.0f, 0.70710678f},
                {0.25f, -0.55f, 0.35f, 0.715f},
                {-0.6f, 0.3f, -0.7f, 0.245f},
                {0.99f, 0.05f, -0.02f, 0.13f}
        };
        float[] out = new float[4];
        for (float[] q : tests) {
            float len = (float) Math.sqrt(q[0] * q[0] + q[1] * q[1] + q[2] * q[2] + q[3] * q[3]);
            float nx = q[0] / len, ny = q[1] / len, nz = q[2] / len, nw = q[3] / len;
            int packed = MpSyncCodec.packQuat(nx, ny, nz, nw);
            MpSyncCodec.unpackQuat(packed, out, 0);
            float errRad = MpSyncCodec.quatAngleDiffRad(nx, ny, nz, nw, out[0], out[1], out[2], out[3]);
            assertTrue(errRad < 0.004f, "Expected < 0.23 deg error, got rad=" + errRad);
        }
        // NaN / zero 必须安全归一为单位四元数
        MpSyncCodec.unpackQuat(MpSyncCodec.packQuat(Float.NaN, 0f, 0f, 0f), out, 0);
        assertEquals(1.0f, out[3], 1e-4f);
    }

    @Test
    void boneDictAndPoseFrameRoundTripAndMissingBonesPreserveIndices() {
        List<String> names = List.of("センター", "上半身", "頭", "CustomWing_L", "CustomTail_01");
        byte[] dictBytes = MpSyncCodec.encodeBoneDict(names);
        MpSyncCodec.BoneDict decodedDict = MpSyncCodec.decodeBoneDict(dictBytes);
        assertNotNull(decodedDict);
        assertEquals(names, decodedDict.boneNames());
        assertEquals(MpSyncCodec.computeDictHash(names), decodedDict.dictHash());

        List<MpSyncCodec.BoneDelta> deltas = List.of(
                new MpSyncCodec.BoneDelta(0, 1.25f, -0.50f, 2.10f, true, 0.0f, 0.3827f, 0.0f, 0.9239f),
                new MpSyncCodec.BoneDelta(3, 0f, 0f, 0f, false, 0.5f, -0.5f, 0.5f, 0.5f)
        );
        byte[] poseBytes = MpSyncCodec.encodePoseFrame(
                new MpSyncCodec.PoseFrame(42, true, decodedDict.dictHash(), 18.0f, deltas));
        assertTrue(poseBytes.length < 40, "Expected compact pose frame, got " + poseBytes.length + "B");

        MpSyncCodec.PoseFrame decodedPose = MpSyncCodec.decodePoseFrame(poseBytes);
        assertNotNull(decodedPose);
        assertEquals(42, decodedPose.seq());
        assertTrue(decodedPose.keyframe());
        assertEquals(2, decodedPose.bones().size());
        assertTrue(decodedPose.bones().get(0).hasTranslation());
        assertFalse(decodedPose.bones().get(1).hasTranslation());
        assertEquals(3, decodedPose.bones().get(1).dictIndex());
        assertEquals(1.25f, decodedPose.bones().get(0).tx(), 0.01f);

        // 身高归一化缩放检查（高个子 20u 驱动矮个子 10u → 位移减半）
        assertEquals(1.0f, MpSyncCodec.scaleRootTranslation(2.0f, 20.0f, 10.0f), 1e-4f);
    }

    @Test
    void ragdollAndMorphAndMalformedPacketsHandleSafely() {
        byte[] startBytes = MpSyncCodec.encodeRagdollStart(
                new MpSyncCodec.RagdollStart(7, 12.5, 64.0, -33.25, 1.2f, 16.5f));
        MpSyncCodec.RagdollStart start = MpSyncCodec.decodeRagdollStart(startBytes);
        assertNotNull(start);
        assertEquals(7, start.corpseSyncId());
        assertEquals(12.5, start.worldX(), 1e-6);

        List<MpSyncCodec.RagdollBodyPose> bodies = new ArrayList<>();
        for (int i = 0; i < MpSyncProtocol.RAGDOLL_BODY_COUNT; i++) {
            bodies.add(new MpSyncCodec.RagdollBodyPose(i, i * 0.25f, -i * 0.1f, 0.5f, 0f, 0f, 0f, 1f));
        }
        byte[] ragBytes = MpSyncCodec.encodeRagdollPose(new MpSyncCodec.RagdollPoseFrame(7, 9, true, bodies));
        assertTrue(ragBytes.length <= 170, "Full 16-body ragdoll packet should be <= 170B, got " + ragBytes.length);
        MpSyncCodec.RagdollPoseFrame decodedRag = MpSyncCodec.decodeRagdollPose(ragBytes);
        assertNotNull(decodedRag);
        assertTrue(decodedRag.frozen());
        assertEquals(16, decodedRag.bodies().size());

        byte[] morphBytes = MpSyncCodec.encodeMorphFrame(new MpSyncCodec.MorphFrame(
                100, List.of(new MpSyncCodec.MorphEntry("まばたき", 0.75f))));
        MpSyncCodec.MorphFrame morph = MpSyncCodec.decodeMorphFrame(morphBytes);
        assertNotNull(morph);
        assertEquals(1, morph.entries().size());
        assertEquals("まばたき", morph.entries().get(0).name());
        assertEquals(0.75f, morph.entries().get(0).weight(), 0.01f);

        // 序号回绕判定
        assertTrue(MpSyncCodec.isSeqNewer(0, 65535));
        assertTrue(MpSyncCodec.isSeqNewer(2, 65535));
        assertFalse(MpSyncCodec.isSeqNewer(65535, 0));
        assertFalse(MpSyncCodec.isSeqNewer(10, 10));

        // 截断包与越界包安全拒绝
        assertNull(MpSyncCodec.decodePoseFrame(new byte[]{MpSyncProtocol.TYPE_POSE_FRAME, 0, 1}));
        assertNull(MpSyncCodec.decodeBoneDict(new byte[]{MpSyncProtocol.TYPE_BONE_DICT, 0, 0, 0, 0, 1, 0}));
        assertNull(MpSyncCodec.decodeRagdollPose(new byte[MpSyncProtocol.MAX_PACKET_BYTES + 1]));
    }
}
