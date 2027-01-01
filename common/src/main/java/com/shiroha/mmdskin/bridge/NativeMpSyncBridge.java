/* 文件职责：封装多人联机骨骼/表情/16段布娃娃 JNI 调用并提供旧原生库降级保护。 */
package com.shiroha.mmdskin.bridge;

import java.util.concurrent.atomic.AtomicBoolean;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

/**
 * 联机姿态同步原生桥接安全封装。
 *
 * <p>若运行环境中加载了旧版 native DLL（尚无联机同步导出函数），只记录一次告警并安全降级为无操作，绝不崩溃。
 */
public final class NativeMpSyncBridge {
    private static final Logger LOGGER = LogManager.getLogger();
    private static final AtomicBoolean LINK_FAILED = new AtomicBoolean(false);

    private NativeMpSyncBridge() {
    }

    public static boolean isAvailable() {
        return !LINK_FAILED.get();
    }

    public static String getBoneNamesJson(long modelHandle) {
        if (modelHandle <= 0L || LINK_FAILED.get()) {
            return null;
        }
        try {
            return NativeBindings.GetBoneNames(modelHandle);
        } catch (UnsatisfiedLinkError e) {
            markLinkFailed("GetBoneNames", e);
            return null;
        }
    }

    public static int getBoneLocalPoses(long modelHandle, int[] boneIndices, float[] outPoses7) {
        if (modelHandle <= 0L || LINK_FAILED.get() || boneIndices == null || outPoses7 == null) {
            return 0;
        }
        try {
            return NativeBindings.GetBoneLocalPoses(modelHandle, boneIndices, outPoses7);
        } catch (UnsatisfiedLinkError e) {
            markLinkFailed("GetBoneLocalPoses", e);
            return 0;
        }
    }

    public static void setRemoteBoneOverrides(long modelHandle, int[] boneIndices, float[] poses8, int count) {
        if (modelHandle <= 0L || LINK_FAILED.get()) {
            return;
        }
        try {
            NativeBindings.SetRemoteBoneOverrides(modelHandle, boneIndices, poses8, count);
        } catch (UnsatisfiedLinkError e) {
            markLinkFailed("SetRemoteBoneOverrides", e);
        }
    }

    public static void clearRemoteBoneOverrides(long modelHandle) {
        if (modelHandle <= 0L || LINK_FAILED.get()) {
            return;
        }
        try {
            NativeBindings.ClearRemoteBoneOverrides(modelHandle);
        } catch (UnsatisfiedLinkError e) {
            markLinkFailed("ClearRemoteBoneOverrides", e);
        }
    }

    public static int getRagdollBodyPoses(long modelHandle, float[] outPoses112) {
        if (modelHandle <= 0L || LINK_FAILED.get() || outPoses112 == null || outPoses112.length < 112) {
            return 0;
        }
        try {
            return NativeBindings.GetRagdollBodyPoses(modelHandle, outPoses112);
        } catch (UnsatisfiedLinkError e) {
            markLinkFailed("GetRagdollBodyPoses", e);
            return 0;
        }
    }

    public static void setRemoteRagdollBodyPoses(long modelHandle, int[] boneIndices, float[] poses7, int count) {
        if (modelHandle <= 0L || LINK_FAILED.get()) {
            return;
        }
        try {
            NativeBindings.SetRemoteRagdollBodyPoses(modelHandle, boneIndices, poses7, count);
        } catch (UnsatisfiedLinkError e) {
            markLinkFailed("SetRemoteRagdollBodyPoses", e);
        }
    }

    public static void clearRemoteRagdollBodyPoses(long modelHandle) {
        if (modelHandle <= 0L || LINK_FAILED.get()) {
            return;
        }
        try {
            NativeBindings.ClearRemoteRagdollBodyPoses(modelHandle);
        } catch (UnsatisfiedLinkError e) {
            markLinkFailed("ClearRemoteRagdollBodyPoses", e);
        }
    }

    public static int getMorphCount(long modelHandle) {
        if (modelHandle <= 0L || LINK_FAILED.get()) {
            return 0;
        }
        try {
            return (int) Math.min(Integer.MAX_VALUE, NativeBindings.GetMorphCount(modelHandle));
        } catch (UnsatisfiedLinkError e) {
            markLinkFailed("GetMorphCount", e);
            return 0;
        }
    }

    public static String getMorphName(long modelHandle, int index) {
        if (modelHandle <= 0L || LINK_FAILED.get()) {
            return null;
        }
        try {
            return NativeBindings.GetMorphName(modelHandle, index);
        } catch (UnsatisfiedLinkError e) {
            markLinkFailed("GetMorphName", e);
            return null;
        }
    }

    public static void setMorphWeight(long modelHandle, int index, float weight) {
        if (modelHandle <= 0L || LINK_FAILED.get()) {
            return;
        }
        try {
            NativeBindings.SetMorphWeight(modelHandle, index, weight);
        } catch (UnsatisfiedLinkError e) {
            markLinkFailed("SetMorphWeight", e);
        }
    }

    public static int getEffectiveMorphWeights(long modelHandle, float[] outWeights) {
        if (modelHandle <= 0L || LINK_FAILED.get() || outWeights == null) {
            return 0;
        }
        try {
            return NativeBindings.GetEffectiveMorphWeights(modelHandle, outWeights);
        } catch (UnsatisfiedLinkError e) {
            markLinkFailed("GetEffectiveMorphWeights", e);
            return 0;
        }
    }

    private static void markLinkFailed(String symbol, UnsatisfiedLinkError e) {
        if (LINK_FAILED.compareAndSet(false, true)) {
            LOGGER.warn("[联机同步] 当前原生库缺少 {}，已安全降级（重编 rust_engine 后生效）", symbol, e);
        }
    }
}
