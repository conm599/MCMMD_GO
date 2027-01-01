// 负责把不可变动画意图转换为模型动画层的最小状态变更。
package com.shiroha.mmdskin.client.animation;

import com.shiroha.mmdskin.client.model.MmdModelInstance;

import java.util.Objects;

public final class ModelAnimationController {
    private static final float TRANSITION_SECONDS = 0.25F;
    private static final float ACTION_TRANSITION_SECONDS = 0.05F;
    private static final float SWING_TRANSITION_SECONDS = 0.025F;
    private static final float HURT_TRANSITION_IN_SECONDS = 0.04F;
    private static final float HURT_TRANSITION_OUT_SECONDS = 0.18F;
    private static final int HURT_LAYER = 3;
    private static final String RIGHT_ARM_MASK_PRIMARY = "右肩";
    private static final String RIGHT_ARM_MASK_FALLBACK = "右腕";

    private final java.util.function.BiFunction<MmdModelInstance, String, Long> animationResolver;

    public ModelAnimationController(AnimationRepository animations) {
        this(Objects.requireNonNull(animations, "animations")::animationFor);
    }

    ModelAnimationController(java.util.function.BiFunction<MmdModelInstance, String, Long> animationResolver) {
        this.animationResolver = Objects.requireNonNull(animationResolver, "animationResolver");
    }

    public void apply(MmdModelInstance model, MmdAnimationIntent intent) {
        Objects.requireNonNull(model, "model");
        Objects.requireNonNull(intent, "intent");
        if (!intent.active() || model.animationState().playCustomAnim) {
            return;
        }

        transitionIfChanged(model, 0, intent.baseAnimation(), true);
        applyAction(model, intent.action());
        transitionIfChanged(model, 2, intent.postureAnimation(), true);
        applyHurt(model, intent.hurtAnimation(), intent.hurtTriggered(), intent.hurtTime());
    }

    private void applyAction(MmdModelInstance model, MmdAnimationIntent.Action action) {
        if (action.preserveCurrent()) {
            return;
        }
        var state = model.animationState();
        if (action.clearsLayer()) {
            state.lastActionWasSwingIntent = false;
            // 原版挥剑窗口仅 0.30s（约 9 帧），但新版挥剑 VMD 为 32 帧完整横扫；
            // 未播完前允许层 1 自然收尾，拉弓/喝水等 using 动作则仍立即收手。
            if (state.layer1OneShotSwing && !model.isLayerAnimationFinished(1)) {
                return;
            }
            state.layer1OneShotSwing = false;
            updateActionBoneMask(model, false);
            transitionIfChanged(model, 1, null, true);
            return;
        }

        ResolvedAnimation resolved = firstAvailable(model, action);
        if (resolved == null) {
            state.lastActionWasSwingIntent = false;
            state.layer1OneShotSwing = false;
            updateActionBoneMask(model, false);
            transitionIfChanged(model, 1, null, true);
            return;
        }
        boolean oneShotSwing = !action.loop() && isOneShotSwingKey(resolved.key());
        boolean forceRestart = oneShotSwing && !state.lastActionWasSwingIntent
                && Objects.equals(state.layerAnimationKeys[1], resolved.key());
        state.lastActionWasSwingIntent = oneShotSwing;
        state.layer1OneShotSwing = oneShotSwing;
        updateActionBoneMask(model, action.maskRightArm());
        if (forceRestart) {
            state.layerAnimationKeys[1] = resolved.key();
            state.stateLayers[1] = null;
            model.setLayerLoop(1, false);
            model.transitionAnimation(resolved.handle(), 1, SWING_TRANSITION_SECONDS);
            return;
        }
        transitionIfChanged(model, 1, resolved.key(), resolved.handle(), action.loop());
    }

    static boolean isOneShotSwingKey(String key) {
        return key != null && key.endsWith("_swinging");
    }

    private static void updateActionBoneMask(MmdModelInstance model, boolean maskRightArm) {
        if (model.animationState().layer1BoneMaskSet == maskRightArm) {
            return;
        }
        if (maskRightArm) {
            boolean applied = model.setLayerBoneMask(1, RIGHT_ARM_MASK_PRIMARY);
            if (!applied) {
                applied = model.setLayerBoneMask(1, RIGHT_ARM_MASK_FALLBACK);
            }
            model.animationState().layer1BoneMaskSet = applied;
        } else {
            model.setLayerBoneMask(1, null);
            model.animationState().layer1BoneMaskSet = false;
        }
    }

    private void applyHurt(MmdModelInstance model, String hurtAnimationKey, boolean explicitHurtTrigger, int hurtTime) {
        if (model.animationState().layerAnimationKeys.length <= HURT_LAYER) {
            return;
        }
        int prevHurtTime = model.animationState().lastHurtTime;
        model.animationState().lastHurtTime = Math.max(0, hurtTime);
        boolean risingEdge = explicitHurtTrigger || (hurtTime > 0 && hurtTime > prevHurtTime);
        if (risingEdge && hurtAnimationKey != null) {
            long handle = animationResolver.apply(model, hurtAnimationKey);
            if (handle != 0L) {
                model.animationState().layerAnimationKeys[HURT_LAYER] = hurtAnimationKey;
                model.animationState().stateLayers[HURT_LAYER] = null;
                model.setLayerLoop(HURT_LAYER, false);
                model.transitionAnimation(handle, HURT_LAYER, HURT_TRANSITION_IN_SECONDS);
                return;
            }
        }
        String activeHurt = model.animationState().layerAnimationKeys[HURT_LAYER];
        if (activeHurt != null && model.isLayerAnimationFinished(HURT_LAYER)) {
            model.animationState().layerAnimationKeys[HURT_LAYER] = null;
            model.animationState().stateLayers[HURT_LAYER] = null;
            model.transitionAnimation(0L, HURT_LAYER, HURT_TRANSITION_OUT_SECONDS);
        }
    }

    private ResolvedAnimation firstAvailable(MmdModelInstance model, MmdAnimationIntent.Action action) {
        ResolvedAnimation resolved = resolve(model, action.primaryAnimation());
        if (resolved != null) return resolved;
        resolved = resolve(model, action.secondaryAnimation());
        if (resolved != null) return resolved;
        return resolve(model, action.fallbackAnimation());
    }

    private ResolvedAnimation resolve(MmdModelInstance model, String animationKey) {
        if (animationKey == null) {
            return null;
        }
        long handle = animationResolver.apply(model, animationKey);
        return handle == 0L ? null : new ResolvedAnimation(animationKey, handle);
    }

    private void transitionIfChanged(MmdModelInstance model, int layer, String animationKey, boolean loop) {
        // 先检查是否已在该动画上，命中时直接跳过带全局 synchronized 锁的 animationFor。
        if (Objects.equals(model.animationState().layerAnimationKeys[layer], animationKey)) {
            return;
        }
        long handle = animationKey == null ? 0L : animationResolver.apply(model, animationKey);
        transitionIfChanged(model, layer, animationKey, handle, loop);
    }

    private static void transitionIfChanged(MmdModelInstance model, int layer, String animationKey,
                                            long animationHandle, boolean loop) {
        if (Objects.equals(model.animationState().layerAnimationKeys[layer], animationKey)) {
            return;
        }
        model.animationState().layerAnimationKeys[layer] = animationKey;
        model.animationState().stateLayers[layer] = null;
        model.setLayerLoop(layer, loop);
        float transitionSeconds = layer == 1
                ? (isOneShotSwingKey(animationKey) ? SWING_TRANSITION_SECONDS : ACTION_TRANSITION_SECONDS)
                : TRANSITION_SECONDS;
        model.transitionAnimation(animationHandle, layer, transitionSeconds);
    }

    private record ResolvedAnimation(String key, long handle) {
    }
}
