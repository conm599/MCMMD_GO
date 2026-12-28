/* 文件职责：负责尸体地面高度射线采样、自动/永久冻结状态流转及爆炸与共享世界唤醒。 */
package com.shiroha.mmdskin.player.ragdoll;

import com.shiroha.mmdskin.config.ConfigManager;
import net.minecraft.client.Minecraft;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.util.Collection;

final class CorpseFreezeController {
    private static final Logger LOGGER = LogManager.getLogger();

    /** 地面高度复检节流（毫秒）。 */
    private static final long GROUND_CHECK_INTERVAL_MS = 1000;
    /** 倒地启物理后允许开始检查静置休眠的最小延迟（毫秒）。 */
    private static final long AUTO_SETTLE_DELAY_MS = 2200L;
    /** 静置状态查询节流间隔（毫秒）。 */
    private static final long SETTLE_CHECK_INTERVAL_MS = 400L;
    /** 地面射线最大下探深度（方块）。 */
    private static final double GROUND_RAY_MAX_DEPTH = 32.0;

    private final RagdollNativeGateway nativeGateway;
    private final RagdollSharedWorldSync sharedWorldSync;

    CorpseFreezeController(RagdollNativeGateway nativeGateway, RagdollSharedWorldSync sharedWorldSync) {
        this.nativeGateway = nativeGateway;
        this.sharedWorldSync = sharedWorldSync;
    }

    // ========================================================================
    // 地面采样（射线检测）
    // ========================================================================

    /**
     * 从 (x, y+0.5, z) 垂直向下射线取最高实体方块表面（跳过水/岩浆等流体）。
     *
     * <p>历史水下裁剪问题已通过调整 MMD 渲染通道至半透明水之前解决，因此这里必须只检测实体方块，
     * 避免尸体被水表面当成“实体地板”平躺在半空水面之上。
     *
     * @param fallback 射线未命中实体方块时的返回值（保持当前地面，不突变）
     */
    double sampleGroundY(Level level, double x, double y, double z, double fallback) {
        if (level == null) {
            return fallback;
        }
        try {
            Vec3 from = new Vec3(x, y + 0.5, z);
            Vec3 to = new Vec3(x, y - GROUND_RAY_MAX_DEPTH, z);

            ClipContext solidClip = new ClipContext(
                    from, to,
                    ClipContext.Block.COLLIDER,
                    ClipContext.Fluid.NONE,
                    Minecraft.getInstance().player);
            BlockHitResult solidHit = level.clip(solidClip);
            if (solidHit.getType() == HitResult.Type.BLOCK) {
                return solidHit.getLocation().y;
            }
        } catch (Exception e) {
            LOGGER.debug("[Ragdoll] 地面射线检测失败，保持当前地面", e);
        }
        return fallback;
    }

    void updateCenterAndSharedWake(CorpseRecord corpse, boolean worldInteractionEnabled, long now) {
        // 布娃娃激活期间从引擎同步真实的骨盆/身体中心点到世界坐标
        if (corpse.ragdollReady && !corpse.physicsFrozen) {
            nativeGateway.syncCorpseCenter(corpse);
        } else if (worldInteractionEnabled
                && corpse.ragdollReady
                && corpse.physicsFrozen
                && !corpse.permanentFrozen) {
            long handle = corpse.handle();
            if (handle != 0L && nativeGateway.safeIsSharedRagdollWoken(handle)) {
                nativeGateway.safeUnfreezeRagdoll(handle);
                corpse.physicsFrozen = false;
                corpse.autoFrozen = false;
                corpse.lastSettleCheckMs = now;
                nativeGateway.syncCorpseCenter(corpse);
            }
        }
    }

    void updateGroundAndAutoUnfreeze(Level level, CorpseRecord corpse, long now) {
        // 地面高度复检（射线检测，节流；已永久冻结则跳过，静置自动休眠的仍检测以支持挖空地面续落）
        if (corpse.renderReady && !corpse.permanentFrozen
                && now - corpse.lastGroundCheckMs > GROUND_CHECK_INTERVAL_MS) {
            corpse.lastGroundCheckMs = now;
            double rayBaseY = Math.max(corpse.centerY, corpse.groundWorldY);
            double groundY = sampleGroundY(
                    level, corpse.centerX, rayBaseY, corpse.centerZ, corpse.groundWorldY);
            if (Math.abs(groundY - corpse.groundWorldY) > 0.01) {
                boolean dropped = groundY < corpse.groundWorldY - 0.05;
                LOGGER.info("[Ragdoll] 地面高度变化: id={} {} -> {}", corpse.id, corpse.groundWorldY, groundY);
                corpse.groundWorldY = groundY;
                corpse.pendingParams[0] = (float) ((groundY - corpse.y) / corpse.unitToMeter);
                long handle = corpse.handle();
                if (corpse.ragdollReady && handle != 0L) {
                    if (corpse.autoFrozen && dropped) {
                        nativeGateway.safeUnfreezeRagdoll(handle);
                        corpse.physicsFrozen = false;
                        corpse.autoFrozen = false;
                        corpse.lastSettleCheckMs = now;
                    }
                    nativeGateway.safeSetRagdollGround(handle, corpse.pendingParams[0]);
                }
            }
        }
    }

    void updateFreezeState(CorpseRecord corpse, long now) {
        // 物理冻结与静置自动休眠：
        // 1. 保持期到点 → 永久冻结；
        // 2. 开启「布娃娃静止冻结与动画 LOD」时，倒地 2.2 秒后全部刚体已静置 → 提前自动休眠，地面塌陷可恢复；
        //    若玩家在设置里关闭了该开关，则已自动休眠但未到保持期上限的尸体恢复激活。
        if (corpse.ragdollReady && !corpse.permanentFrozen) {
            int keepSeconds = ConfigManager.getRagdollPhysicsKeepSeconds();
            long handle = corpse.handle();
            boolean autoFreezeEnabled = ConfigManager.isRagdollAutoFreezeAndLodEnabled();
            if (keepSeconds > 0 && now - corpse.ragdollReadyMs > keepSeconds * 1000L && handle != 0L) {
                if (!corpse.physicsFrozen) {
                    nativeGateway.safeFreezeRagdoll(handle);
                }
                corpse.physicsFrozen = true;
                corpse.autoFrozen = false;
                corpse.permanentFrozen = true;
                LOGGER.info("[Ragdoll] 物理保持期到点，尸体冻结: id={} ({} s)", corpse.id, keepSeconds);
            } else if (!autoFreezeEnabled && corpse.autoFrozen && handle != 0L) {
                nativeGateway.safeUnfreezeRagdoll(handle);
                corpse.physicsFrozen = false;
                corpse.autoFrozen = false;
            } else if (autoFreezeEnabled && !corpse.physicsFrozen && handle != 0L
                    && now - corpse.ragdollReadyMs >= AUTO_SETTLE_DELAY_MS
                    && now - corpse.lastSettleCheckMs >= SETTLE_CHECK_INTERVAL_MS) {
                corpse.lastSettleCheckMs = now;
                if (nativeGateway.safeIsRagdollSettled(handle)) {
                    nativeGateway.safeFreezeRagdoll(handle);
                    corpse.physicsFrozen = true;
                    corpse.autoFrozen = true;
                }
            }
        }
    }

    void wakeForFluidImpulse(CorpseRecord corpse, long handle, long now) {
        if (corpse.physicsFrozen && corpse.autoFrozen) {
            nativeGateway.safeUnfreezeRagdoll(handle);
            corpse.physicsFrozen = false;
            corpse.autoFrozen = false;
            corpse.lastSettleCheckMs = now;
        }
    }

    /** 收到客户端爆炸包时唤醒附近尸体并施加 TNT 物理冲击波。 */
    void onWorldExplosion(Collection<CorpseRecord> corpses, double cx, double cy, double cz, float radius) {
        if (!ConfigManager.isRagdollEnabled()
                || !ConfigManager.isRagdollWorldInteractionEnabled()
                || corpses.isEmpty()
                || !sharedWorldSync.hasAnchor()) {
            return;
        }
        int tierIndex = ConfigManager.getRagdollWorldInteractionTierIndex();
        RagdollWorldInteraction.TierSpec spec = RagdollWorldInteraction.specForTier(tierIndex);
        double clampedRadius = Math.max(0.5, Math.min(24.0, radius));
        double wakeRange = clampedRadius * spec.explosionRadiusMultiplier() + 2.5;
        double wakeRangeSq = wakeRange * wakeRange;
        float relX = (float) (cx - sharedWorldSync.anchorX());
        float relY = (float) (cy - sharedWorldSync.anchorY());
        float relZ = (float) (cz - sharedWorldSync.anchorZ());
        long now = System.currentTimeMillis();

        for (CorpseRecord corpse : corpses) {
            if (!corpse.ragdollReady) {
                continue;
            }
            long handle = corpse.handle();
            if (handle == 0L) {
                continue;
            }
            double dx = corpse.centerX - cx;
            double dy = corpse.centerY - cy;
            double dz = corpse.centerZ - cz;
            if (dx * dx + dy * dy + dz * dz > wakeRangeSq) {
                continue;
            }
            if (corpse.physicsFrozen || corpse.permanentFrozen) {
                nativeGateway.safeUnfreezeRagdoll(handle);
                corpse.physicsFrozen = false;
                corpse.autoFrozen = false;
                corpse.permanentFrozen = false;
            }
            corpse.ragdollReadyMs = now;
            corpse.lastSettleCheckMs = now;
            corpse.hasPrevWorldPartPos = false;
            sharedWorldSync.markTerrainDirty();
            sharedWorldSync.safeApplyExplosion(handle, relX, relY, relZ, radius, tierIndex);
        }
    }
}
