/* 文件职责：管理单个远端玩家的传输状态机（先中转 → 范围内尝试 P2P → 离开范围防抖冗余期 → 超时释放）。 */
package com.shiroha.mmdskin.player.sync.mp;

/**
 * 单个对端连接生命周期状态机（纯逻辑类，便于完整单测）。
 *
 * <p>核心契约：
 * <ul>
 *   <li>进范围永远先进入 {@link State#RELAY_ACTIVE}，保证零等待开播；</li>
 *   <li>离开范围且处于 {@link State#P2P_DIRECT} 时进入 {@link State#P2P_GRACE} 防抖冗余期（默认 120s，30~1200s 可配），
 *       期间停发骨骼姿态包，仅发低频保活洞，回来立刻瞬切回直连不重新打洞；</li>
 *   <li>对端真正离线或任一方关闭总开关时，绕过防抖冗余立刻断开回 {@link State#IDLE}。</li>
 * </ul>
 */
public final class MpPeerStateMachine {
    public static final long PROBE_TIMEOUT_MS = 4_500L;
    public static final long KEEPALIVE_INTERVAL_MS = 15_000L;
    private static final long[] RETRY_BACKOFF_MS = {60_000L, 180_000L, 300_000L};

    public enum State {
        IDLE,
        RELAY_ACTIVE,
        P2P_PROBING,
        P2P_DIRECT,
        P2P_GRACE,
        RELAY_ONLY
    }

    public enum Action {
        NONE,
        START_P2P_PROBE,
        SEND_KEEPALIVE,
        TEARDOWN_P2P
    }

    private State state = State.IDLE;
    private long probeStartedAtMs;
    private long graceStartedAtMs;
    private long lastKeepaliveSentMs;
    private long retryAfterMs;
    private int consecutiveProbeFailures;

    public State state() {
        return state;
    }

    public boolean shouldSendPoseTraffic() {
        return state == State.RELAY_ACTIVE
                || state == State.P2P_PROBING
                || state == State.P2P_DIRECT
                || state == State.RELAY_ONLY;
    }

    public boolean shouldUseDirectP2pForData() {
        return state == State.P2P_DIRECT;
    }

    public boolean occupiesP2pSlot() {
        return state == State.P2P_PROBING
                || state == State.P2P_DIRECT
                || state == State.P2P_GRACE;
    }

    public long remainingGraceSeconds(long nowMs, int graceSeconds) {
        if (state != State.P2P_GRACE) {
            return 0L;
        }
        long clampedMs = Math.clamp(graceSeconds, 30, 1200) * 1000L;
        long elapsed = Math.max(0L, nowMs - graceStartedAtMs);
        return Math.max(0L, (clampedMs - elapsed + 999L) / 1000L);
    }

    public Action update(
            long nowMs,
            boolean bothSyncEnabled,
            boolean bothP2pEnabled,
            boolean inLoadedRange,
            int activeP2pSlots,
            int maxP2pPeers,
            int graceSeconds) {
        int clampedMax = Math.clamp(maxP2pPeers, 5, 50);
        long graceMs = Math.clamp(graceSeconds, 30, 1200) * 1000L;

        // 任一方关闭总开关：跳过防抖，立刻拆除
        if (!bothSyncEnabled) {
            return teardownNow();
        }

        // 任一方关闭 P2P：保持中转（若原本在直连/探测/防抖则立即拆除 P2P）
        if (!bothP2pEnabled) {
            if (occupiesP2pSlot()) {
                resetP2pTimers();
                state = inLoadedRange ? State.RELAY_ONLY : State.IDLE;
                return Action.TEARDOWN_P2P;
            }
            state = inLoadedRange ? State.RELAY_ONLY : State.IDLE;
            return Action.NONE;
        }

        return switch (state) {
            case IDLE -> {
                if (inLoadedRange) {
                    // 永远先走中转，保证首帧零等待
                    state = State.RELAY_ACTIVE;
                }
                yield Action.NONE;
            }
            case RELAY_ACTIVE, RELAY_ONLY -> {
                if (!inLoadedRange) {
                    state = State.IDLE;
                    yield Action.NONE;
                }
                if (activeP2pSlots < clampedMax && nowMs >= retryAfterMs) {
                    state = State.P2P_PROBING;
                    probeStartedAtMs = nowMs;
                    yield Action.START_P2P_PROBE;
                }
                state = State.RELAY_ACTIVE;
                yield Action.NONE;
            }
            case P2P_PROBING -> {
                if (!inLoadedRange) {
                    resetP2pTimers();
                    state = State.IDLE;
                    yield Action.TEARDOWN_P2P;
                }
                if (nowMs - probeStartedAtMs >= PROBE_TIMEOUT_MS) {
                    onProbeFailed(nowMs);
                    yield Action.TEARDOWN_P2P;
                }
                yield Action.NONE;
            }
            case P2P_DIRECT -> {
                if (!inLoadedRange) {
                    state = State.P2P_GRACE;
                    graceStartedAtMs = nowMs;
                    lastKeepaliveSentMs = nowMs;
                }
                yield Action.NONE;
            }
            case P2P_GRACE -> {
                if (inLoadedRange) {
                    // 冗余窗口内走回加载范围：0 毫秒瞬回直连
                    state = State.P2P_DIRECT;
                    yield Action.NONE;
                }
                if (nowMs - graceStartedAtMs >= graceMs) {
                    resetP2pTimers();
                    state = State.IDLE;
                    yield Action.TEARDOWN_P2P;
                }
                if (nowMs - lastKeepaliveSentMs >= KEEPALIVE_INTERVAL_MS) {
                    lastKeepaliveSentMs = nowMs;
                    yield Action.SEND_KEEPALIVE;
                }
                yield Action.NONE;
            }
        };
    }

    public void onProbeSucceeded(long nowMs) {
        if (state == State.P2P_PROBING
                || state == State.IDLE
                || state == State.RELAY_ACTIVE
                || state == State.RELAY_ONLY) {
            state = State.P2P_DIRECT;
            probeStartedAtMs = 0L;
            consecutiveProbeFailures = 0;
            retryAfterMs = 0L;
            lastKeepaliveSentMs = nowMs;
        }
    }

    public void onProbeFailed(long nowMs) {
        int idx = Math.min(consecutiveProbeFailures, RETRY_BACKOFF_MS.length - 1);
        consecutiveProbeFailures++;
        retryAfterMs = nowMs + RETRY_BACKOFF_MS[idx];
        resetP2pTimers();
        state = (state == State.P2P_GRACE) ? State.IDLE : State.RELAY_ONLY;
    }

    public Action onDisconnect() {
        return teardownNow();
    }

    private Action teardownNow() {
        boolean hadP2p = occupiesP2pSlot();
        resetP2pTimers();
        state = State.IDLE;
        return hadP2p ? Action.TEARDOWN_P2P : Action.NONE;
    }

    private void resetP2pTimers() {
        probeStartedAtMs = 0L;
        graceStartedAtMs = 0L;
        lastKeepaliveSentMs = 0L;
    }
}
