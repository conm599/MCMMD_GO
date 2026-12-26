package com.shiroha.mmdskin.player.ragdoll;

import com.shiroha.mmdskin.bridge.runtime.NativeRagdollPort;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.level.Level;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.util.ArrayList;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 共享布娃娃物理世界的锚点、地形缓存、实体推挤、水流冲量与爆炸同步辅助类。
 *
 * <p>集中管理所有复用的临时缓冲与 JNI 安全兜底调用，避免 {@link RagdollManager} 膨胀。
 */
final class RagdollSharedWorldSync {
    private static final Logger LOGGER = LogManager.getLogger();
    private static final AtomicBoolean WARNED_SYNC_ERROR = new AtomicBoolean(false);
    private static final long TERRAIN_PERIODIC_RECHECK_MS = 400L;

    private final NativeRagdollPort ragdollPort;
    private final float[] sharedBodyProbeBuf = new float[64];
    private final RagdollWorldInteraction.WorldScratch scratch = new RagdollWorldInteraction.WorldScratch();
    private final ArrayList<double[]> centerPool = new ArrayList<>();
    private final ArrayList<double[]> activeCentersView = new ArrayList<>();

    private double anchorX;
    private double anchorY;
    private double anchorZ;
    private boolean hasAnchor;
    private long lastStepFrameId = Long.MIN_VALUE;
    private int[] prevTerrainCellCoords = new int[0];
    private int prevTerrainCellCount;
    private int prevTerrainTier = -1;
    private long lastTerrainSyncMs;
    private boolean terrainSyncDirty = true;
    private boolean hadEntitiesLastTick;

    RagdollSharedWorldSync(NativeRagdollPort ragdollPort) {
        this.ragdollPort = ragdollPort;
    }

    boolean hasAnchor() {
        return hasAnchor;
    }

    double anchorX() {
        return anchorX;
    }

    double anchorY() {
        return anchorY;
    }

    double anchorZ() {
        return anchorZ;
    }

    void markTerrainDirty() {
        terrainSyncDirty = true;
    }

    void ensureAnchor(double x, double y, double z) {
        if (!hasAnchor) {
            anchorX = x;
            anchorY = y;
            anchorZ = z;
            hasAnchor = true;
        }
    }

    void clearIfAnchored() {
        if (hasAnchor) {
            resetAll();
        }
    }

    void resetAll() {
        safeClear();
        hasAnchor = false;
        lastStepFrameId = Long.MIN_VALUE;
        terrainSyncDirty = true;
        prevTerrainCellCount = 0;
        prevTerrainTier = -1;
        lastTerrainSyncMs = 0L;
        hadEntitiesLastTick = false;
    }

    void beginCenterCollection() {
        activeCentersView.clear();
    }

    void appendCenter(double x, double y, double z) {
        int idx = activeCentersView.size();
        double[] slot;
        if (idx < centerPool.size()) {
            slot = centerPool.get(idx);
        } else {
            slot = new double[3];
            centerPool.add(slot);
        }
        slot[0] = x;
        slot[1] = y;
        slot[2] = z;
        activeCentersView.add(slot);
    }

    boolean hasActiveCenters() {
        return !activeCentersView.isEmpty();
    }

    void clearEntitiesIfNeeded() {
        if (hadEntitiesLastTick) {
            safeSyncEntities(RagdollWorldInteraction.emptyFloats());
            hadEntitiesLastTick = false;
        }
    }

    void syncTerrainNow(Level level, int tierIndex, RagdollWorldInteraction.TierSpec spec, long now) {
        float[] terrain = RagdollWorldInteraction.collectTerrainBoxes(
                level, activeCentersView, anchorX, anchorY, anchorZ, spec, scratch);
        safeSyncTerrain(terrain);
        recordTerrainCells(tierIndex, now);
    }

    void syncTerrainIfNeeded(Level level, int tierIndex, RagdollWorldInteraction.TierSpec spec, long now) {
        if (isTerrainRescanNeeded(tierIndex, now)) {
            syncTerrainNow(level, tierIndex, spec, now);
        }
    }

    void syncEntities(Level level, Set<LivingEntity> corpseEntities, RagdollWorldInteraction.TierSpec spec) {
        float[] entities = RagdollWorldInteraction.collectEntityCapsules(
                level, activeCentersView, corpseEntities, anchorX, anchorY, anchorZ, spec);
        if (entities.length > 0) {
            safeSyncEntities(entities);
            hadEntitiesLastTick = true;
        } else if (hadEntitiesLastTick) {
            safeSyncEntities(RagdollWorldInteraction.emptyFloats());
            hadEntitiesLastTick = false;
        }
    }

    boolean hasAnyLiquidNearActiveCorpses(Level level) {
        return RagdollWorldInteraction.hasAnyLiquidNearCorpses(level, activeCentersView);
    }

    float[] computeWaterImpulses(
            long handle,
            float[] prevWorldPartPos,
            boolean hasPrevWorldPartPos,
            RagdollWorldInteraction.TierSpec spec,
            RagdollWorldInteraction.FluidSampler sampler) {
        int partCount = safeProbeBodies(handle, sharedBodyProbeBuf);
        if (partCount <= 0) {
            return null;
        }
        return RagdollWorldInteraction.computeWaterImpulses(
                sharedBodyProbeBuf,
                partCount,
                prevWorldPartPos,
                hasPrevWorldPartPos,
                anchorX,
                anchorY,
                anchorZ,
                spec,
                sampler,
                scratch);
    }

    void stepOnce(long frameId, float deltaSeconds) {
        if (!hasAnchor || lastStepFrameId == frameId) {
            return;
        }
        lastStepFrameId = frameId;
        try {
            ragdollPort.stepSharedWorld(deltaSeconds);
        } catch (RuntimeException | LinkageError e) {
            warnFirstSyncError("stepSharedWorld", e);
        }
    }

    void safeConfigure(boolean enabled, int tierIndex, float minWorldY) {
        try {
            ragdollPort.configureSharedWorld(enabled, tierIndex, minWorldY);
        } catch (RuntimeException | LinkageError e) {
            warnFirstSyncError("configureSharedWorld", e);
        }
    }

    void safeApplyImpulses(long handle, float[] impulses) {
        try {
            ragdollPort.applySharedWorldBodyImpulses(handle, impulses);
        } catch (RuntimeException | LinkageError e) {
            warnFirstSyncError("applySharedWorldBodyImpulses", e);
        }
    }

    void safeApplyExplosion(long handle, float cx, float cy, float cz, float radius, int tierIndex) {
        try {
            ragdollPort.applySharedWorldExplosion(handle, cx, cy, cz, radius, tierIndex);
        } catch (RuntimeException | LinkageError e) {
            warnFirstSyncError("applySharedWorldExplosion", e);
        }
    }

    private boolean isTerrainRescanNeeded(int tierIndex, long now) {
        if (terrainSyncDirty || prevTerrainTier != tierIndex || now - lastTerrainSyncMs >= TERRAIN_PERIODIC_RECHECK_MS) {
            return true;
        }
        int count = activeCentersView.size();
        if (count != prevTerrainCellCount) {
            return true;
        }
        for (int i = 0; i < count; i++) {
            double[] c = activeCentersView.get(i);
            int base = i * 3;
            if ((int) Math.floor(c[0]) != prevTerrainCellCoords[base]
                    || (int) Math.floor(c[1]) != prevTerrainCellCoords[base + 1]
                    || (int) Math.floor(c[2]) != prevTerrainCellCoords[base + 2]) {
                return true;
            }
        }
        return false;
    }

    private void recordTerrainCells(int tierIndex, long now) {
        int count = activeCentersView.size();
        if (prevTerrainCellCoords.length < count * 3) {
            prevTerrainCellCoords = new int[count * 3];
        }
        for (int i = 0; i < count; i++) {
            double[] c = activeCentersView.get(i);
            int base = i * 3;
            prevTerrainCellCoords[base] = (int) Math.floor(c[0]);
            prevTerrainCellCoords[base + 1] = (int) Math.floor(c[1]);
            prevTerrainCellCoords[base + 2] = (int) Math.floor(c[2]);
        }
        prevTerrainCellCount = count;
        prevTerrainTier = tierIndex;
        lastTerrainSyncMs = now;
        terrainSyncDirty = false;
    }

    private void safeSyncTerrain(float[] aabbs) {
        try {
            ragdollPort.syncSharedTerrain(aabbs);
        } catch (RuntimeException | LinkageError e) {
            warnFirstSyncError("syncSharedTerrain", e);
        }
    }

    private void safeSyncEntities(float[] entities) {
        try {
            ragdollPort.syncSharedEntities(entities);
        } catch (RuntimeException | LinkageError e) {
            warnFirstSyncError("syncSharedEntities", e);
        }
    }

    private void safeClear() {
        try {
            ragdollPort.clearSharedWorld();
        } catch (RuntimeException | LinkageError e) {
            warnFirstSyncError("clearSharedWorld", e);
        }
    }

    private int safeProbeBodies(long handle, float[] outPartPos4) {
        try {
            return ragdollPort.probeSharedWorldBodies(handle, outPartPos4);
        } catch (RuntimeException | LinkageError e) {
            warnFirstSyncError("probeSharedWorldBodies", e);
            return 0;
        }
    }

    private static void warnFirstSyncError(String operation, Throwable error) {
        if (WARNED_SYNC_ERROR.compareAndSet(false, true)) {
            LOGGER.warn("[共享布娃娃] 原生调用 {} 失败（后续同类异常不再刷屏）", operation, error);
        }
    }
}
