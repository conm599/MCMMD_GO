/* 文件职责：封装布娃娃原生调用的安全兜底与尸体身体中心坐标同步。 */
package com.shiroha.mmdskin.player.ragdoll;

import com.shiroha.mmdskin.bridge.runtime.NativeRagdollPort;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

// ========================================================================
// native 兜底
//
// Rust 原生库没重编（缺少布娃娃导出）时，调用会抛 UnsatisfiedLinkError——
// 那是 Error 不是 Exception，必须单独兜住，否则整个客户端会被带崩。
// 兜住之后的表现是：尸体照常渲染与播死亡动画，只是没有布娃娃物理。
// ========================================================================
final class RagdollNativeGateway {
    private static final Logger LOGGER = LogManager.getLogger();

    private final NativeRagdollPort ragdollPort;

    RagdollNativeGateway(NativeRagdollPort ragdollPort) {
        this.ragdollPort = ragdollPort;
    }

    boolean enterRagdoll(long handle, float[] params, long corpseId) {
        try {
            return ragdollPort.enterRagdoll(handle, params);
        } catch (Throwable error) {
            LOGGER.warn("[Ragdoll] 布娃娃启动异常: id={}", corpseId, error);
            return false;
        }
    }

    void disableRagdoll(long handle, long corpseId) {
        try {
            if (handle != 0L) {
                ragdollPort.disableRagdoll(handle);
            }
        } catch (Throwable error) {
            LOGGER.warn("[Ragdoll] 尸体释放异常: id={}", corpseId, error);
        }
    }

    void safeSetCloseEyesOnDeath(boolean enabled) {
        try {
            ragdollPort.setCloseEyesOnDeath(enabled);
        } catch (Throwable error) {
            LOGGER.warn("[Ragdoll] 设置死亡闭眼开关失败: enabled={}", enabled, error);
        }
    }

    void syncCorpseCenter(CorpseRecord corpse) {
        long handle = corpse.handle();
        if (handle == 0L) {
            return;
        }
        float[] offset = new float[3];
        try {
            if (!ragdollPort.getRagdollCenterOffset(handle, offset)) {
                return;
            }
        } catch (Throwable ignored) {
            return;
        }
        if (!Float.isFinite(offset[0]) || !Float.isFinite(offset[1]) || !Float.isFinite(offset[2])) {
            return;
        }
        applyLocalCenterOffset(corpse, offset[0], offset[1], offset[2]);
    }

    static void applyLocalCenterOffset(CorpseRecord corpse, float localX, float localY, float localZ) {
        if (!Float.isFinite(localX) || !Float.isFinite(localY) || !Float.isFinite(localZ)) {
            return;
        }
        double rad = -Math.toRadians(corpse.yawDegrees);
        double cos = Math.cos(rad);
        double sin = Math.sin(rad);
        double sx = localX * corpse.unitToMeter;
        double sy = localY * corpse.unitToMeter;
        double sz = localZ * corpse.unitToMeter;
        corpse.centerX = corpse.x + sx * cos + sz * sin;
        corpse.centerY = corpse.y + sy;
        corpse.centerZ = corpse.z - sx * sin + sz * cos;
    }

    void safeSetRagdollGround(long handle, float groundLocalY) {
        try {
            ragdollPort.setRagdollGround(handle, groundLocalY);
        } catch (Throwable error) {
            LOGGER.warn("[Ragdoll] 更新地面高度失败（原生库可能未重编）: handle={}", handle, error);
        }
    }

    void safeFreezeRagdoll(long handle) {
        try {
            ragdollPort.setModelPhysicsEnabled(handle, false);
            ragdollPort.setRagdollFrozen(handle, true);
        } catch (Throwable error) {
            LOGGER.warn("[Ragdoll] 冻结失败（原生库可能未重编）: handle={}", handle, error);
        }
    }

    void safeUnfreezeRagdoll(long handle) {
        try {
            ragdollPort.setRagdollFrozen(handle, false);
            ragdollPort.setModelPhysicsEnabled(handle, true);
        } catch (Throwable error) {
            LOGGER.warn("[Ragdoll] 解冻失败（原生库可能未重编）: handle={}", handle, error);
        }
    }

    boolean safeIsRagdollSettled(long handle) {
        try {
            return ragdollPort.isRagdollSettled(handle);
        } catch (Throwable ignored) {
            return false;
        }
    }

    boolean safeIsSharedRagdollWoken(long handle) {
        try {
            return ragdollPort.isSharedRagdollWoken(handle);
        } catch (Throwable ignored) {
            return false;
        }
    }
}
