// 负责从实时玩家状态提取不持有实体引用的不可变动画意图。
package com.shiroha.mmdskin.player.animation;

import com.shiroha.mmdskin.client.animation.MmdAnimationIntent;
import com.shiroha.mmdskin.config.anim.AnimationPackMode;
import com.shiroha.mmdskin.config.anim.AnimationSelectionConfig;
import com.shiroha.mmdskin.config.anim.AnimationSlotRule;
import com.shiroha.mmdskin.config.anim.AnimationSlotSource;
import com.shiroha.mmdskin.player.runtime.EntityAnimState;
import net.minecraft.client.player.AbstractClientPlayer;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.tags.ItemTags;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.item.CrossbowItem;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.ItemUseAnimation;

public final class PlayerAnimationIntentExtractor {
    static final String DRINK_ANIMATION = "Drink";
    static final String MINE_ANIMATION = "mine";
    static final String PLACE_ANIMATION = "place";
    static final String HURT_ANIMATION = "hurt";

    private static final HurtTriggerTracker HURT_TRACKER = new HurtTriggerTracker();
    private static final JumpTriggerTracker JUMP_TRACKER = new JumpTriggerTracker();

    private PlayerAnimationIntentExtractor() {
    }

    public static void clearTrackers() {
        HURT_TRACKER.clear();
        JUMP_TRACKER.clear();
    }

    public static MmdAnimationIntent capture(AbstractClientPlayer player) {
        if (player == null) {
            return MmdAnimationIntent.none();
        }
        boolean dying = player.isDeadOrDying() || player.getHealth() <= 0.0F;
        int effectiveHurtTime = !dying ? Math.max(0, player.hurtTime) : 0;
        boolean allowSneakOverlay = !dying
                && player.isShiftKeyDown()
                && !player.isVisuallyCrawling()
                && !player.isSwimming()
                && !player.isFallFlying()
                && !player.isSleeping()
                && !player.isPassenger()
                && !player.onClimbable();
        return new MmdAnimationIntent(
                resolveBaseState(player).propertyName,
                resolveAction(player),
                allowSneakOverlay ? EntityAnimState.State.Sneak.propertyName : null,
                HURT_ANIMATION,
                false,
                effectiveHurtTime);
    }

    private static EntityAnimState.State resolveBaseState(AbstractClientPlayer player) {
        boolean dying = player.isDeadOrDying() || player.getHealth() <= 0.0F;
        boolean airSuppressed = dying
                || player.isFallFlying()
                || player.isSleeping()
                || player.isPassenger()
                || player.isSwimming()
                || player.onClimbable()
                || player.isVisuallyCrawling()
                || player.isInWater();
        boolean jumping = JUMP_TRACKER.isJumping(
                player.getUUID(), player.onGround(), player.getY() - player.yo, airSuppressed);
        if (dying) return EntityAnimState.State.Die;
        if (player.isFallFlying()) return EntityAnimState.State.ElytraFly;
        if (player.isSleeping()) return EntityAnimState.State.Sleep;
        if (player.isPassenger()) return resolveRidingState(player);
        if (player.isSwimming()) return EntityAnimState.State.Swim;
        if (player.onClimbable()) return resolveClimbingState(player);
        if (jumping && shouldPlayAirAnimation()) return EntityAnimState.State.Air;
        if (player.isVisuallyCrawling()) {
            return hasMovement(player) ? EntityAnimState.State.Crawl : EntityAnimState.State.LieDown;
        }
        if (player.isSprinting() && !player.isShiftKeyDown()) return EntityAnimState.State.Sprint;
        if (hasMovement(player)) return EntityAnimState.State.Walk;
        return EntityAnimState.State.Idle;
    }

    /**
     * 仅在自定义模式明确为 air 槽位选择「新」或指定自定义文件时切入跳跃状态，
     * 避免在默认「旧」动作下把第 0 层清成空动画（T-pose）。
     */
    private static boolean shouldPlayAirAnimation() {
        AnimationSelectionConfig config = AnimationSelectionConfig.current();
        if (config == null || config.mode() != AnimationPackMode.CUSTOM) {
            return false;
        }
        AnimationSlotRule rule = config.ruleFor(EntityAnimState.State.Air.propertyName);
        if (rule.source() == AnimationSlotSource.NEW) {
            return true;
        }
        return rule.source() == AnimationSlotSource.CUSTOM && rule.customFile() != null;
    }

    private static EntityAnimState.State resolveRidingState(AbstractClientPlayer player) {
        var vehicle = player.getVehicle();
        if (vehicle != null && isHorselike(vehicle.getType()) && hasMovement(player)) {
            return EntityAnimState.State.OnHorse;
        }
        return EntityAnimState.State.Ride;
    }

    private static EntityAnimState.State resolveClimbingState(AbstractClientPlayer player) {
        double verticalMovement = player.getY() - player.yo;
        if (verticalMovement > 0.0D) return EntityAnimState.State.OnClimbableUp;
        if (verticalMovement < 0.0D) return EntityAnimState.State.OnClimbableDown;
        return EntityAnimState.State.OnClimbable;
    }

    private static MmdAnimationIntent.Action resolveAction(AbstractClientPlayer player) {
        if (player.isSleeping()) {
            return MmdAnimationIntent.Action.clear();
        }
        if (player.hurtTime > 0) {
            return MmdAnimationIntent.Action.preserve();
        }
        if (player.isUsingItem()) {
            InteractionHand hand = player.getUsedItemHand();
            return actionFor(player.getItemInHand(hand), hand, true);
        }
        // 已装填的弩平时拿在手中也保持双手平举瞄准姿态
        ItemStack mainHand = player.getMainHandItem();
        if (isChargedCrossbow(mainHand)) {
            return actionFor(mainHand, InteractionHand.MAIN_HAND, true);
        }
        ItemStack offHand = player.getOffhandItem();
        if (isChargedCrossbow(offHand)) {
            return actionFor(offHand, InteractionHand.OFF_HAND, true);
        }
        // 26.3 起挥动状态改由 LivingEntity.SwingState 维护，挥动手通过 getCurrentSwing() 获取
        if (player.isSwinging()) {
            var swing = player.getCurrentSwing();
            if (swing != null) {
                InteractionHand hand = swing.hand();
                return actionFor(player.getItemInHand(hand), hand, false);
            }
        }
        return MmdAnimationIntent.Action.clear();
    }

    private static MmdAnimationIntent.Action actionFor(ItemStack stack, InteractionHand hand, boolean using) {
        String side = hand == InteractionHand.MAIN_HAND ? "Right" : "Left";
        String fallback = hand == InteractionHand.MAIN_HAND
                ? EntityAnimState.State.SwingRight.propertyName
                : EntityAnimState.State.SwingLeft.propertyName;
        String itemId = getItemId(stack);
        ItemUseAnimation useAnimation = stack.getUseAnimation();
        String handState = using ? "using" : "swinging";
        boolean swordSwing = !using && isSwordItem(stack, itemId);
        var candidates = resolveItemAnimationKeys(itemId, side, useAnimation, handState, swordSwing);
        String itemAnimation = candidates.get(0);
        String alternate = candidates.size() > 1 ? candidates.get(1) : null;
        String trigger = using ? resolveUseTriggerAnimationName(useAnimation) : null;
        if (trigger != null) {
            String safeFallback = suppressesSwingFallback(useAnimation) ? null : fallback;
            return MmdAnimationIntent.Action.play(trigger, itemAnimation, alternate != null ? alternate : safeFallback, false);
        }
        if (using && suppressesSwingFallback(useAnimation)) {
            return MmdAnimationIntent.Action.play(itemAnimation, alternate, null, false);
        }
        return MmdAnimationIntent.Action.play(itemAnimation, alternate, fallback, !using && !swordSwing);
    }

    private static boolean suppressesSwingFallback(ItemUseAnimation useAnimation) {
        return useAnimation == ItemUseAnimation.BOW
                || useAnimation == ItemUseAnimation.CROSSBOW
                || useAnimation == ItemUseAnimation.BLOCK;
    }

    private static boolean isChargedCrossbow(ItemStack stack) {
        return stack != null && !stack.isEmpty() && stack.getItem() instanceof CrossbowItem
                && CrossbowItem.isCharged(stack);
    }

    static java.util.List<String> resolveItemAnimationKeys(String itemName, String activeHand,
                                                           ItemUseAnimation useAnimation, String handState) {
        return resolveItemAnimationKeys(itemName, activeHand, useAnimation, handState, isSwordItemId(itemName));
    }

    static java.util.List<String> resolveItemAnimationKeys(String itemName, String activeHand,
                                                           ItemUseAnimation useAnimation, String handState,
                                                           boolean isSword) {
        java.util.ArrayList<String> keys = new java.util.ArrayList<>(2);
        keys.add(buildItemAnimationKey(itemName, activeHand, handState));
        if ("using".equals(handState) && (useAnimation == ItemUseAnimation.BOW || useAnimation == ItemUseAnimation.CROSSBOW)) {
            String alternateHand = "Right".equals(activeHand) ? "Left" : "Right";
            keys.add(buildItemAnimationKey(itemName, alternateHand, handState));
        } else if ("swinging".equals(handState) && isSword
                && !"minecraft.iron_sword".equals(itemName)) {
            // 默认新版挥剑动作仅命名为 iron_sword，其余剑类（优先 ItemTags.SWORDS 标签判定）缺专属动作时自动复用。
            keys.add(buildItemAnimationKey("minecraft.iron_sword", activeHand, handState));
        }
        return java.util.List.copyOf(keys);
    }

    static boolean isSwordItem(ItemStack stack, String itemId) {
        if (stack != null && !stack.isEmpty() && stack.is(ItemTags.SWORDS)) {
            return true;
        }
        return isSwordItemId(itemId);
    }

    static boolean isSwordItemId(String itemId) {
        return itemId != null && itemId.endsWith("_sword");
    }

    static String resolveUseTriggerAnimationName(ItemUseAnimation useAnimation) {
        if (useAnimation == null) {
            return null;
        }
        return switch (useAnimation) {
            case EAT, DRINK -> DRINK_ANIMATION;
            default -> null;
        };
    }

    static String buildItemAnimationKey(String itemName, String activeHand, String handState) {
        return "itemActive_" + itemName + "_" + activeHand + "_" + handState;
    }

    private static String getItemId(ItemStack stack) {
        return BuiltInRegistries.ITEM.getKey(stack.getItem()).toString().replace(':', '.');
    }

    private static boolean hasMovement(AbstractClientPlayer player) {
        return player.getX() != player.xo || player.getZ() != player.zo;
    }

    private static boolean isHorselike(EntityType<?> type) {
        return type == EntityTypes.HORSE || type == EntityTypes.DONKEY
                || type == EntityTypes.MULE || type == EntityTypes.SKELETON_HORSE
                || type == EntityTypes.ZOMBIE_HORSE;
    }
}
