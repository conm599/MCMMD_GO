// 负责以不可变值描述一次模型帧更新需要的基础、动作、姿态与受击动画。
package com.shiroha.mmdskin.client.animation;

import java.util.Objects;

public record MmdAnimationIntent(
        String baseAnimation,
        Action action,
        String postureAnimation,
        String hurtAnimation,
        boolean hurtTriggered,
        int hurtTime) {
    private static final MmdAnimationIntent NONE = new MmdAnimationIntent(null, Action.clear(), null, null, false, 0);

    public MmdAnimationIntent(String baseAnimation, Action action, String postureAnimation) {
        this(baseAnimation, action, postureAnimation, null, false, 0);
    }

    public MmdAnimationIntent(String baseAnimation, Action action, String postureAnimation,
                              String hurtAnimation, boolean hurtTriggered) {
        this(baseAnimation, action, postureAnimation, hurtAnimation, hurtTriggered, hurtTriggered ? 1 : 0);
    }

    public MmdAnimationIntent {
        baseAnimation = Action.normalize(baseAnimation);
        action = Objects.requireNonNull(action, "action");
        postureAnimation = Action.normalize(postureAnimation);
        hurtAnimation = Action.normalize(hurtAnimation);
        hurtTime = Math.max(0, hurtTime);
    }

    public static MmdAnimationIntent none() {
        return NONE;
    }

    public boolean active() {
        return baseAnimation != null;
    }

    public record Action(
            String primaryAnimation,
            String secondaryAnimation,
            String fallbackAnimation,
            boolean loop,
            boolean preserveCurrent,
            boolean maskRightArm) {
        private static final Action CLEAR = new Action(null, null, null, true, false, false);
        private static final Action PRESERVE = new Action(null, null, null, true, true, false);

        public Action(String primaryAnimation, String secondaryAnimation, String fallbackAnimation,
                      boolean loop, boolean preserveCurrent) {
            this(primaryAnimation, secondaryAnimation, fallbackAnimation, loop, preserveCurrent, false);
        }

        public Action {
            primaryAnimation = normalize(primaryAnimation);
            secondaryAnimation = normalize(secondaryAnimation);
            fallbackAnimation = normalize(fallbackAnimation);
        }

        public static Action clear() {
            return CLEAR;
        }

        public static Action preserve() {
            return PRESERVE;
        }

        public static Action play(String primaryAnimation, String secondaryAnimation,
                                  String fallbackAnimation, boolean loop) {
            return new Action(primaryAnimation, secondaryAnimation, fallbackAnimation, loop, false, false);
        }

        public static Action playMaskedRightArm(String primaryAnimation, String secondaryAnimation,
                                                String fallbackAnimation, boolean loop) {
            return new Action(primaryAnimation, secondaryAnimation, fallbackAnimation, loop, false, true);
        }

        private static String normalize(String value) {
            return value == null || value.isBlank() ? null : value;
        }

        public boolean clearsLayer() {
            return !preserveCurrent && primaryAnimation == null
                    && secondaryAnimation == null && fallbackAnimation == null;
        }
    }
}
