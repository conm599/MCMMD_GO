package com.shiroha.mmdskin.player.animation;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 独立的起跳/滞空检测器：在离地且存在向上位移时激活跳跃状态，落地后复位。
 */
public final class JumpTriggerTracker {
    private static final int MAX_TRACKED_ENTITIES = 256;
    private static final double MIN_JUMP_RISE_PER_TICK = 0.04D;

    private final Map<UUID, Boolean> airborneState = new ConcurrentHashMap<>();

    /**
     * 更新离地状态并返回当前是否应播放跳跃动作（{@code air}）。
     */
    public boolean isJumping(UUID entityId, boolean onGround, double deltaY, boolean suppressed) {
        if (entityId == null) {
            return false;
        }
        if (suppressed || onGround) {
            airborneState.remove(entityId);
            return false;
        }
        if (Boolean.TRUE.equals(airborneState.get(entityId))) {
            return true;
        }
        if (deltaY >= MIN_JUMP_RISE_PER_TICK) {
            if (airborneState.size() > MAX_TRACKED_ENTITIES) {
                airborneState.clear();
            }
            airborneState.put(entityId, Boolean.TRUE);
            return true;
        }
        return false;
    }

    public void reset(UUID entityId) {
        if (entityId != null) {
            airborneState.remove(entityId);
        }
    }

    public void clear() {
        airborneState.clear();
    }
}
