package com.shiroha.mmdskin.client.frame;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * 每帧物理模型配额调度器：确保实际运行 Bullet3 物理的世界数严格受 {@code maxPhysicsModelsPerFrame} 约束。
 *
 * <p>基于上一帧观测到的候选模型距离分布决定本帧准入集合（本地活人玩家始终优先保留配额，
 * 其余实体与未休眠尸体按距离从近到远竞争剩余名额）。第一帧预热期默认放行避免首帧闪烁。
 */
public final class PhysicsBudgetCoordinator {
    public static final double VISIBLE_HYSTERESIS_FACTOR = 0.80D;

    /** 物理配额排序：本地玩家优先，其余活体与未休眠尸体按真实距离竞争（不受可见迟滞影响）。 */
    private static final Comparator<Candidate> BUDGET_ORDER = Comparator
            .comparing((Candidate c) -> !c.priority())
            .thenComparingDouble(Candidate::distanceSquared)
            .thenComparingLong(Candidate::modelInstanceId);

    /** 可见名额排序：与 FrameRenderQueue.TRUNCATE_ORDER 对齐，本地玩家/活体永远优先于尸体。 */
    private static final Comparator<Candidate> VISIBLE_ORDER = Comparator
            .comparing((Candidate c) -> !c.priority())
            .thenComparing(Candidate::corpse)
            .thenComparingDouble(Candidate::sortDistanceSquared)
            .thenComparingLong(Candidate::modelInstanceId);

    private final java.util.Map<Long, Candidate> candidatesById = new java.util.LinkedHashMap<>();
    private final List<Candidate> candidates = new ArrayList<>();
    private final Set<Long> allowedIds = new HashSet<>();
    private final Set<Long> visibleAllowedIds = new HashSet<>();
    private final Set<Long> previousVisibleIds = new HashSet<>();
    private final java.util.Map<Long, Integer> ranks = new java.util.HashMap<>();
    private int currentLimit;
    private int visibleLimit;
    private boolean hasSnapshot;

    public void beginFrame(int maxPhysicsModelsPerFrame) {
        beginFrame(maxPhysicsModelsPerFrame, 0);
    }

    public void beginFrame(int maxPhysicsModelsPerFrame, int maxVisibleModelsPerFrame) {
        currentLimit = maxPhysicsModelsPerFrame;
        visibleLimit = maxVisibleModelsPerFrame;
        candidatesById.clear();
        candidates.clear();
    }

    public void record(long modelInstanceId, double distanceSquared, boolean priority) {
        record(modelInstanceId, distanceSquared, priority, false);
    }

    public void record(long modelInstanceId, double distanceSquared, boolean priority, boolean corpse) {
        if (modelInstanceId <= 0L) {
            return;
        }
        double safeDist = Double.isFinite(distanceSquared) && distanceSquared >= 0.0D
                ? distanceSquared : Double.MAX_VALUE;
        boolean wasVisible = visibleLimit > 0 && previousVisibleIds.contains(modelInstanceId);
        double sortDist = wasVisible && safeDist < Double.MAX_VALUE
                ? safeDist * VISIBLE_HYSTERESIS_FACTOR
                : safeDist;
        Candidate existing = candidatesById.get(modelInstanceId);
        if (existing != null) {
            candidatesById.put(modelInstanceId, new Candidate(
                    modelInstanceId,
                    Math.min(existing.distanceSquared(), safeDist),
                    Math.min(existing.sortDistanceSquared(), sortDist),
                    existing.priority() || priority,
                    existing.corpse() && corpse));
        } else {
            candidatesById.put(modelInstanceId, new Candidate(modelInstanceId, safeDist, sortDist, priority, corpse));
        }
    }

    public boolean isAllowed(long modelInstanceId) {
        if (currentLimit <= 0 || !hasSnapshot) {
            return true;
        }
        return allowedIds.contains(modelInstanceId);
    }

    /**
     * 基于带迟滞带与稳定平局键的上一帧排名判断是否准入本帧可见集合。
     * 新出现的模型仅在名额未满时首帧放行；已参与竞争并被淘汰的模型必须等本帧排名胜出后再入镜。
     */
    public boolean isVisibleAllowed(long modelInstanceId) {
        if (visibleLimit <= 0 || !hasSnapshot) {
            return true;
        }
        if (visibleAllowedIds.contains(modelInstanceId)) {
            return true;
        }
        return !ranks.containsKey(modelInstanceId) && visibleAllowedIds.size() < visibleLimit;
    }

    public int rankOf(long modelInstanceId) {
        if (!hasSnapshot) {
            return -1;
        }
        return ranks.getOrDefault(modelInstanceId, -1);
    }

    public void finishFrame() {
        candidates.clear();
        candidates.addAll(candidatesById.values());
        allowedIds.clear();
        visibleAllowedIds.clear();
        ranks.clear();
        if (candidates.isEmpty()) {
            previousVisibleIds.clear();
            hasSnapshot = false;
            return;
        }
        if (currentLimit > 0) {
            candidates.sort(BUDGET_ORDER);
            int keep = Math.min(currentLimit, candidates.size());
            for (int i = 0; i < keep; i++) {
                allowedIds.add(candidates.get(i).modelInstanceId());
            }
        }
        candidates.sort(VISIBLE_ORDER);
        for (int i = 0; i < candidates.size(); i++) {
            ranks.put(candidates.get(i).modelInstanceId(), i);
        }
        previousVisibleIds.clear();
        if (visibleLimit > 0) {
            int keepVisible = Math.min(visibleLimit, candidates.size());
            for (int i = 0; i < keepVisible; i++) {
                long id = candidates.get(i).modelInstanceId();
                visibleAllowedIds.add(id);
                previousVisibleIds.add(id);
            }
        }
        hasSnapshot = true;
    }

    public void reset() {
        candidatesById.clear();
        candidates.clear();
        allowedIds.clear();
        visibleAllowedIds.clear();
        previousVisibleIds.clear();
        ranks.clear();
        hasSnapshot = false;
    }

    private record Candidate(long modelInstanceId, double distanceSquared,
                             double sortDistanceSquared, boolean priority, boolean corpse) {
    }
}
