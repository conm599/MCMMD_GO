package com.shiroha.mmdskin.player.animation;

import net.minecraft.world.item.ItemUseAnimation;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class AnimationStateManagerTest {
    @Test
    void shouldResolveDrinkAnimationForEatAndDrinkTriggers() {
        assertEquals("Drink", AnimationStateManager.resolveUseTriggerAnimationName(ItemUseAnimation.DRINK));
        assertEquals("Drink", AnimationStateManager.resolveUseTriggerAnimationName(ItemUseAnimation.EAT));
    }

    @Test
    void shouldIgnoreNonConsumableUseTriggers() {
        assertNull(AnimationStateManager.resolveUseTriggerAnimationName(ItemUseAnimation.BOW));
        assertNull(AnimationStateManager.resolveUseTriggerAnimationName(ItemUseAnimation.BLOCK));
        assertNull(AnimationStateManager.resolveUseTriggerAnimationName(ItemUseAnimation.NONE));
    }

    @Test
    void shouldFallbackToOppositeHandAnimationWhenUsingBow() {
        assertEquals(
                List.of("itemActive_minecraft.bow_Right_using", "itemActive_minecraft.bow_Left_using"),
                AnimationStateManager.resolveItemAnimationKeys("minecraft.bow", "Right", ItemUseAnimation.BOW, "using")
        );
    }

    @Test
    void shouldKeepSingleLookupForNormalUsingItems() {
        assertEquals(
                List.of("itemActive_minecraft.shield_Right_using"),
                AnimationStateManager.resolveItemAnimationKeys("minecraft.shield", "Right", ItemUseAnimation.BLOCK, "using")
        );
    }

    @Test
    void shouldFallbackOtherSwordsToIronSwordSwingAnimation() {
        assertEquals(
                List.of("itemActive_minecraft.diamond_sword_Right_swinging",
                        "itemActive_minecraft.iron_sword_Right_swinging"),
                AnimationStateManager.resolveItemAnimationKeys("minecraft.diamond_sword", "Right", ItemUseAnimation.NONE, "swinging")
        );
        assertEquals(
                List.of("itemActive_minecraft.netherite_sword_Right_swinging",
                        "itemActive_minecraft.iron_sword_Right_swinging"),
                AnimationStateManager.resolveItemAnimationKeys("minecraft.netherite_sword", "Right", ItemUseAnimation.NONE, "swinging")
        );
        assertEquals(
                List.of("itemActive_minecraft.iron_sword_Right_swinging"),
                AnimationStateManager.resolveItemAnimationKeys("minecraft.iron_sword", "Right", ItemUseAnimation.NONE, "swinging")
        );
        // 模组剑（名称不带 _sword，但命中 ItemTags.SWORDS）同样应自动复用挥剑动作
        assertEquals(
                List.of("itemActive_modded.katana_Right_swinging",
                        "itemActive_minecraft.iron_sword_Right_swinging"),
                PlayerAnimationIntentExtractor.resolveItemAnimationKeys("modded.katana", "Right", ItemUseAnimation.NONE, "swinging", true)
        );
        // 非剑物品（不命中标签也不以 _sword 结尾）不复用挥剑动作
        assertEquals(
                List.of("itemActive_minecraft.stick_Right_swinging"),
                PlayerAnimationIntentExtractor.resolveItemAnimationKeys("minecraft.stick", "Right", ItemUseAnimation.NONE, "swinging", false)
        );
    }
}
