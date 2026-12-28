// 负责保证每个模型实例在一个渲染帧内最多推进一次，并按距离做动画 LOD 降频。
package com.shiroha.mmdskin.client.frame;

import com.shiroha.mmdskin.config.ConfigManager;

import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.WeakHashMap;

public final class MmdFrameUpdater {
    private final FrameUpdatePreparation preparation;
    private final Map<FrameUpdateTarget, Boolean> updatedTargets = new IdentityHashMap<>();
    private final List<PendingPostPhysics> pendingPostPhysics = new ArrayList<>();
    /**
     * 动画 LOD 状态（每个目标一份）：连续没推进的帧数 + 这些帧累计的 deltaSeconds。
     *
     * <p>用 WeakHashMap 而不是 IdentityHashMap：键是模型实例，实例被模型池回收销毁后
     * 条目会自动消失，不会因为"曾经渲染过"而把一批已销毁的实例一直攥在 Java 侧。
     */
    private final Map<FrameUpdateTarget, AnimationLodState> lodStates = new WeakHashMap<>();
    private long currentFrame = Long.MIN_VALUE;

    public MmdFrameUpdater() {
        this(FrameUpdatePreparation.NONE);
    }

    public MmdFrameUpdater(FrameUpdatePreparation preparation) {
        this.preparation = Objects.requireNonNull(preparation, "preparation");
    }

    public boolean updateOnce(long frameId, FrameUpdateTarget target,
                              MmdRenderSnapshot snapshot, float deltaSeconds) {
        return updateOnce(frameId, target, snapshot, deltaSeconds, false);
    }

    /**
     * 推进一个模型。
     *
     * @param animationLodEnabled 是否按距离降频推进。实体路径开启；尸体 / 场景 / 第一人称
     *                             保持每帧推进——尸体的布娃娃交接依赖"骨骼真的被更新过"
     *                             （见 {@code RagdollManager} 里"远离视线的尸体不能停在 T-pose"）。
     */
    public boolean updateOnce(long frameId, FrameUpdateTarget target,
                              MmdRenderSnapshot snapshot, float deltaSeconds,
                              boolean animationLodEnabled) {
        return updateOnce(frameId, target, snapshot, deltaSeconds, animationLodEnabled, 1);
    }

    public boolean updateOnce(long frameId, FrameUpdateTarget target,
                              MmdRenderSnapshot snapshot, float deltaSeconds,
                              boolean animationLodEnabled, int extraInterval) {
        Objects.requireNonNull(target, "target");
        Objects.requireNonNull(snapshot, "snapshot");
        if (!Float.isFinite(deltaSeconds) || deltaSeconds < 0.0F) {
            throw new IllegalArgumentException("deltaSeconds must be finite and non-negative");
        }
        beginFrame(frameId);
        if (updatedTargets.put(target, Boolean.TRUE) != null) {
            return false;
        }
        if (!animationLodEnabled && extraInterval <= 1) {
            AnimationLodState state = lodStates.computeIfAbsent(target, ignored -> new AnimationLodState());
            float stepDelta = deltaSeconds;
            if (state.wasCulled || state.needsDeltaClamp) {
                state.wasCulled = false;
                state.needsDeltaClamp = false;
                state.pendingFrames = 0;
                state.pendingDelta = 0.0F;
                stepDelta = clampResumedDelta(deltaSeconds);
            }
            state.hasUpdatedOnce = true;
            preparation.prepare(target, snapshot);
            target.update(snapshot, stepDelta);
            return true;
        }
        return advanceWithLod(target, snapshot, deltaSeconds, Math.max(1, extraInterval), false);
    }

    /**
     * 两段式更新 Phase 1（主线程同步）：仅运行动画层/Morph/首次骨骼传播，
     * 返回实际消费的步长（>= 0）并登记待批量执行的 Phase 2；若本帧跳过则返回 -1。
     */
    public float updateOncePrePhysics(long frameId, FrameUpdateTarget target,
                                      MmdRenderSnapshot snapshot, float deltaSeconds,
                                      boolean animationLodEnabled, int extraInterval) {
        Objects.requireNonNull(target, "target");
        Objects.requireNonNull(snapshot, "snapshot");
        if (!Float.isFinite(deltaSeconds) || deltaSeconds < 0.0F) {
            throw new IllegalArgumentException("deltaSeconds must be finite and non-negative");
        }
        beginFrame(frameId);
        if (updatedTargets.put(target, Boolean.TRUE) != null) {
            return -1.0F;
        }
        if (!animationLodEnabled && extraInterval <= 1) {
            AnimationLodState state = lodStates.computeIfAbsent(target, ignored -> new AnimationLodState());
            float stepDelta = deltaSeconds;
            if (state.wasCulled || state.needsDeltaClamp) {
                state.wasCulled = false;
                state.needsDeltaClamp = false;
                state.pendingFrames = 0;
                state.pendingDelta = 0.0F;
                stepDelta = clampResumedDelta(deltaSeconds);
            }
            state.hasUpdatedOnce = true;
            preparation.prepare(target, snapshot);
            float applied = invokePrePhysics(target, snapshot, stepDelta);
            pendingPostPhysics.add(new PendingPostPhysics(target, applied));
            return applied;
        }
        float[] appliedOut = new float[]{-1.0F};
        if (advanceWithLodCapture(target, snapshot, deltaSeconds, Math.max(1, extraInterval), true, appliedOut)) {
            pendingPostPhysics.add(new PendingPostPhysics(target, appliedOut[0]));
            return appliedOut[0];
        }
        return -1.0F;
    }

    public List<PendingPostPhysics> drainPendingPostPhysics() {
        if (pendingPostPhysics.isEmpty()) {
            return List.of();
        }
        List<PendingPostPhysics> drained = List.copyOf(pendingPostPhysics);
        pendingPostPhysics.clear();
        return drained;
    }

    public void clearPendingPostPhysics() {
        pendingPostPhysics.clear();
    }

    public record PendingPostPhysics(FrameUpdateTarget target, float deltaSeconds) {
    }

    private static float invokePrePhysics(FrameUpdateTarget target, MmdRenderSnapshot snapshot, float stepDelta) {
        if (target instanceof com.shiroha.mmdskin.client.model.MmdModelInstance modelInstance) {
            return modelInstance.updatePrePhysics(snapshot, stepDelta);
        }
        target.update(snapshot, stepDelta);
        return stepDelta;
    }

    /**
     * 按距离 LOD 与同屏高精度上限排名计算本帧更新间隔（取更省的一档）。
     */
    public static int computeEffectiveInterval(int distanceInterval, int budgetRank,
                                               boolean highPrecisionEnabled, int highPrecisionLimit) {
        int base = Math.max(1, distanceInterval);
        if (!highPrecisionEnabled || highPrecisionLimit <= 0 || budgetRank < 0 || budgetRank < highPrecisionLimit) {
            return base;
        }
        int overflow = budgetRank - highPrecisionLimit;
        int limitInterval = overflow < 8 ? 2 : (overflow < 16 ? 3 : 4);
        return Math.max(base, limitInterval);
    }

    /**
     * 视锥体剔除恢复进入视野时的累计时间钳制，防止发丝/裙摆瞬间弹飞。
     */
    public static float clampResumedDelta(float accumulatedDelta) {
        if (!Float.isFinite(accumulatedDelta) || accumulatedDelta <= 0.0F) {
            return 0.0F;
        }
        return Math.min(accumulatedDelta, 0.10F);
    }

    /**
     * 按距离 LOD 推进：跳过的帧把 delta 攒起来，下次一次性补上。
     *
     * <p>必须攒 delta：直接把跳过的帧丢掉的话，动画会"变慢"而不是"降频"
     * （远处的模型动作会明显滞后），这是这类降频实现最容易做错的地方。
     */
    private boolean advanceWithLod(FrameUpdateTarget target, MmdRenderSnapshot snapshot,
                                   float deltaSeconds, int extraInterval, boolean prePhysicsOnly) {
        return advanceWithLodCapture(target, snapshot, deltaSeconds, extraInterval, prePhysicsOnly, null);
    }

    private boolean advanceWithLodCapture(FrameUpdateTarget target, MmdRenderSnapshot snapshot,
                                          float deltaSeconds, int extraInterval,
                                          boolean prePhysicsOnly, float[] appliedOut) {
        int interval = Math.max(animationLodInterval(snapshot.cameraDistanceSquared()), extraInterval);
        AnimationLodState state = lodStates.computeIfAbsent(target, ignored -> new AnimationLodState());
        boolean forceImmediate = !state.hasUpdatedOnce;
        boolean shouldClamp = state.wasCulled || state.needsDeltaClamp;
        state.pendingFrames++;
        state.pendingDelta += deltaSeconds;
        if (state.pendingFrames < interval && !forceImmediate) {
            // 本帧不推进：delta 先存着，等攒够一个间隔再一次性喂给引擎；
            // 已更新过的模型从剔除/超限跳过恢复时也遵守 interval，避免边界闪烁击穿 LOD。
            return false;
        }
        float accumulatedDelta = state.pendingDelta;
        boolean firstInit = !state.hasUpdatedOnce;
        state.pendingFrames = (firstInit && interval > 1)
                ? Math.floorMod(target.lodStaggerSeed(), interval)
                : 0;
        state.pendingDelta = 0.0F;
        state.wasCulled = false;
        state.needsDeltaClamp = false;
        state.hasUpdatedOnce = true;
        // 从视锥体剔除或超限跳过恢复的首帧钳制 delta，防止发丝/裙摆弹飞；
        // 正常 LOD 累积帧保留真实 delta，防止低帧率时远处动作变慢。
        float stepDelta = shouldClamp ? clampResumedDelta(accumulatedDelta) : accumulatedDelta;
        preparation.prepare(target, snapshot);
        if (prePhysicsOnly) {
            float applied = invokePrePhysics(target, snapshot, stepDelta);
            if (appliedOut != null && appliedOut.length > 0) {
                appliedOut[0] = applied;
            }
        } else {
            target.update(snapshot, stepDelta);
        }
        return true;
    }

    /** 标记目标本帧因视锥体剔除被跳过；清零残余累计时间，下次入镜更新时钳制 delta。 */
    public void markCulled(FrameUpdateTarget target) {
        if (target == null) {
            return;
        }
        AnimationLodState state = lodStates.computeIfAbsent(target, ignored -> new AnimationLodState());
        state.wasCulled = true;
        state.needsDeltaClamp = true;
        state.pendingFrames = 0;
        state.pendingDelta = 0.0F;
    }

    /** 标记目标本帧因可见预算超限被跳过；恢复时只钳制 delta 防弹飞，不绕过 LOD 降频间隔。 */
    public void markSkipped(FrameUpdateTarget target) {
        if (target == null) {
            return;
        }
        AnimationLodState state = lodStates.computeIfAbsent(target, ignored -> new AnimationLodState());
        state.needsDeltaClamp = true;
        state.pendingFrames = 0;
        state.pendingDelta = 0.0F;
    }

    /**
     * 距离 → 推进间隔（帧）。
     *
     * <p>近（{@code animationLodMediumDistance} 以内）每帧推进；
     * 中（medium..far）每 {@code animationLodMediumUpdateInterval} 帧推进一次；
     * 远（{@code animationLodFarDistance} 以外）每 {@code animationLodFarUpdateInterval} 帧一次。
     */
    private static int animationLodInterval(double cameraDistanceSquared) {
        float mediumDistance = ConfigManager.getAnimationLodMediumDistance();
        if (cameraDistanceSquared <= (double) mediumDistance * mediumDistance) {
            return 1;
        }
        float farDistance = ConfigManager.getAnimationLodFarDistance();
        if (cameraDistanceSquared <= (double) farDistance * farDistance) {
            return Math.max(1, ConfigManager.getAnimationLodMediumUpdateInterval());
        }
        return Math.max(1, ConfigManager.getAnimationLodFarUpdateInterval());
    }

    private void beginFrame(long frameId) {
        if (currentFrame == frameId) {
            return;
        }
        currentFrame = frameId;
        updatedTargets.clear();
        pendingPostPhysics.clear();
    }

    private static final class AnimationLodState {
        /** 连续没真正推进的帧数。 */
        private int pendingFrames;
        /** 这些帧累计的秒数（下次推进时一次性传入）。 */
        private float pendingDelta;
        /** 是否已经真正推进过至少一帧（区分首帧强制初始化与边界闪烁恢复）。 */
        private boolean hasUpdatedOnce;
        /** 上一帧是否被视锥体剔除跳过。 */
        private boolean wasCulled;
        /** 恢复后的下一次更新是否需要钳制 delta 防止物理弹飞。 */
        private boolean needsDeltaClamp;
    }
}
