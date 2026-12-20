package com.shiroha.mmdskin.player.animation;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 独立的受击上升沿检测器：仅在 {@code hurtTime} 从 0 跳升或变大时触发一次受击踉跄，
 * 避免每帧重复重播导致动画抽搐。
 */
public final class HurtTriggerTracker {
    private static final int MAX_TRACKED_ENTITIES = 256;
    private final Map<UUID, Integer> lastHurtTimes = new ConcurrentHashMap<>();

    /**
     * 更新某实体的 {@code hurtTime} 并判断本帧是否刚刚受到新的伤害。
     */
    public boolean pollTriggered(UUID entityId, int hurtTime) {
        if (entityId == null) {
            return false;
        }
        if (hurtTime <= 0) {
            lastHurtTimes.remove(entityId);
            return false;
        }
        if (lastHurtTimes.size() > MAX_TRACKED_ENTITIES) {
            lastHurtTimes.clear();
        }
        Integer previous = lastHurtTimes.put(entityId, hurtTime);
        return previous == null || hurtTime > previous;
    }

    public void reset(UUID entityId) {
        if (entityId != null) {
            lastHurtTimes.remove(entityId);
        }
    }

    public void clear() {
        lastHurtTimes.clear();
    }
}
