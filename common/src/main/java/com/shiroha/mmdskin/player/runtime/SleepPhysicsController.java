// 负责在玩家睡觉期间关闭全部模型物理，并在起床 0.08 秒后再重置并恢复物理。
package com.shiroha.mmdskin.player.runtime;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

public final class SleepPhysicsController {
    static final long WAKE_RESUME_DELAY_NANOS = 80_000_000L;
    private static final SleepPhysicsController INSTANCE = new SleepPhysicsController();

    private final Map<UUID, State> states = new ConcurrentHashMap<>();

    public static SleepPhysicsController getInstance() {
        return INSTANCE;
    }

    public Decision update(UUID entityId, boolean sleeping, long nowNanos) {
        if (entityId == null) {
            return Decision.ALLOW;
        }
        if (sleeping) {
            State prev = states.put(entityId, State.SLEEPING);
            return (prev == null || !prev.sleeping) ? Decision.PAUSE_NOW : Decision.SUPPRESS;
        }
        State prev = states.get(entityId);
        if (prev == null) {
            return Decision.ALLOW;
        }
        if (prev.sleeping) {
            states.put(entityId, State.waking(nowNanos));
            return Decision.SUPPRESS;
        }
        if (nowNanos - prev.wakeStartNanos < WAKE_RESUME_DELAY_NANOS) {
            return Decision.SUPPRESS;
        }
        states.remove(entityId);
        return Decision.RESUME_NOW;
    }

    public void remove(UUID entityId) {
        if (entityId != null) {
            states.remove(entityId);
        }
    }

    public void clear() {
        states.clear();
    }

    public enum Decision {
        ALLOW,
        PAUSE_NOW,
        SUPPRESS,
        RESUME_NOW
    }

    private record State(boolean sleeping, long wakeStartNanos) {
        static final State SLEEPING = new State(true, 0L);

        static State waking(long nowNanos) {
            return new State(false, nowNanos);
        }
    }
}
