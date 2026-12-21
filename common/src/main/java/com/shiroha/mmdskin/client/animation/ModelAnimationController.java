// 负责把不可变动画意图转换为模型动画层的最小状态变更。
package com.shiroha.mmdskin.client.animation;

import com.shiroha.mmdskin.client.model.MmdModelInstance;

import java.util.Objects;

public final class ModelAnimationController {
    private static final float TRANSITION_SECONDS = 0.25F;
    private static final float ACTION_TRANSITION_SECONDS = 0.05F;
    private static final float HURT_TRANSITION_IN_SECONDS = 0.04F;
    private static final float HURT_TRANSITION_OUT_SECONDS = 0.18F;
    private static final int HURT_LAYER = 3;
    private static final String RIGHT_ARM_MASK_PRIMARY = "右肩";
    private static final String RIGHT_ARM_MASK_FALLBACK = "右腕";

    private final AnimationRepository animations;

    public ModelAnimationController(AnimationRepository animations) {
        this.animations = Objects.requireNonNull(animations, "animations");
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
        if (action.clearsLayer()) {
            updateActionBoneMask(model, false);
            transitionIfChanged(model, 1, null, true);
            return;
        }

        ResolvedAnimation resolved = firstAvailable(model, action);
        if (resolved == null) {
            updateActionBoneMask(model, false);
            transitionIfChanged(model, 1, null, true);
            return;
        }
        updateActionBoneMask(model, action.maskRightArm());
        transitionIfChanged(model, 1, resolved.key(), resolved.handle(), action.loop());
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
            long handle = animations.animationFor(model, hurtAnimationKey);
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
        long handle = animations.animationFor(model, animationKey);
        return handle == 0L ? null : new ResolvedAnimation(animationKey, handle);
    }

    private void transitionIfChanged(MmdModelInstance model, int layer, String animationKey, boolean loop) {
        long handle = animationKey == null ? 0L : animations.animationFor(model, animationKey);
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
        float transitionSeconds = layer == 1 ? ACTION_TRANSITION_SECONDS : TRANSITION_SECONDS;
        model.transitionAnimation(animationHandle, layer, transitionSeconds);
    }

    private record ResolvedAnimation(String key, long handle) {
    }
}
