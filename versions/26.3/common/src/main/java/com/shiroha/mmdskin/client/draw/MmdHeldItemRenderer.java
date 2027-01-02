// 负责在接管玩家主体时立即提交 RenderState 中的双手物品。
package com.shiroha.mmdskin.client.draw;

import com.mojang.blaze3d.vertex.PoseStack;
import com.shiroha.mmdskin.bridge.runtime.NativeModelMatrixPort;
import com.shiroha.mmdskin.client.model.MmdModelInstance;
import com.shiroha.mmdskin.config.HeldItemTweak;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.SubmitNodeCollector;
import net.minecraft.client.renderer.entity.state.AvatarRenderState;
import net.minecraft.client.renderer.item.ItemStackRenderState;
import net.minecraft.client.renderer.texture.OverlayTexture;
import net.minecraft.tags.ItemTags;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.HumanoidArm;
import net.minecraft.world.item.CrossbowItem;
import net.minecraft.world.item.ItemDisplayContext;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.ItemUseAnimation;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.joml.Quaternionf;
import org.joml.Vector3f;

public final class MmdHeldItemRenderer {
    private static final Logger LOGGER = LogManager.getLogger();
    private static final Quaternionf ITEM_ORIENTATION = new Quaternionf()
            .rotateX((float) Math.toRadians(90.0D))
            .rotateY((float) Math.toRadians(180.0D));
    // 抵消原版 shield_blocking.json 的 rotationXYZ(45, ±155, 0)，让盾面垂直朝正前 (+Z)
    private static final Quaternionf SHIELD_BLOCK_RIGHT_BASE = new Quaternionf()
            .rotationXYZ((float) Math.toRadians(45.0D), (float) Math.toRadians(155.0D), 0.0F)
            .invert();
    private static final Quaternionf SHIELD_BLOCK_LEFT_BASE = new Quaternionf()
            .rotationXYZ((float) Math.toRadians(45.0D), (float) Math.toRadians(-155.0D), 0.0F)
            .invert();
    // 抵消原版 crossbow.json 的 thirdperson_righthand(-90, 0, -60) / lefthand(-90, 0, -30 经 LeftHand 镜像)，
    // 并外层 rotateY(+90°) 将实测朝向 -X 的箭尖转正至正前 (+Z)、弩身保持水平
    private static final Quaternionf CROSSBOW_AIM_TARGET = new Quaternionf()
            .rotateY((float) Math.toRadians(90.0D))
            .rotateX((float) Math.toRadians(90.0D))
            .rotateZ((float) Math.toRadians(45.0D));
    private static final Quaternionf CROSSBOW_AIM_RIGHT_BASE = new Quaternionf(CROSSBOW_AIM_TARGET)
            .mul(new Quaternionf().rotationXYZ((float) Math.toRadians(-90.0D), 0.0F, (float) Math.toRadians(-60.0D)).invert());
    private static final Quaternionf CROSSBOW_AIM_LEFT_BASE = new Quaternionf(CROSSBOW_AIM_TARGET)
            .mul(new Quaternionf().rotationXYZ((float) Math.toRadians(-90.0D), 0.0F, (float) Math.toRadians(-30.0D)).invert());
    private static final ItemStackRenderState PREVIEW_ITEM_STATE = new ItemStackRenderState();
    private static final Quaternionf SCRATCH_TWEAK_ROTATION = new Quaternionf();
    private static final Quaternionf SCRATCH_AIM_ROTATION = new Quaternionf();
    private static final Vector3f SCRATCH_HAND_POS = new Vector3f();

    private static volatile PreviewOverride previewOverride;

    public record PreviewOverride(
            String modelName,
            HeldItemTweak.Hand hand,
            HeldItemTweak.Category category,
            ItemStack previewStack,
            HeldItemTweak.Snapshot transform) {
    }

    public static void setPreviewOverride(PreviewOverride override) {
        previewOverride = override;
    }

    public static void clearPreviewOverride() {
        previewOverride = null;
        PREVIEW_ITEM_STATE.clear();
    }

    private MmdHeldItemRenderer() {
    }

    public static void render(AvatarRenderState state, MmdModelInstance model, PoseStack poseStack,
                              SubmitNodeCollector buffers, int packedLight, float bodyYawDegrees) {
        render(state, model, poseStack, buffers, packedLight, bodyYawDegrees, false);
    }

    public static void render(AvatarRenderState state, MmdModelInstance model, PoseStack poseStack,
                              SubmitNodeCollector buffers, int packedLight, float bodyYawDegrees,
                              boolean inventoryPreview) {
        poseStack.pushPose();
        try {
            float yawRadians = (float) Math.toRadians(-bodyYawDegrees);
            poseStack.last().pose().rotateY(yawRadians);
            poseStack.last().normal().rotateY(yawRadians);
            float renderScale = model.renderScale();
            poseStack.scale(renderScale, renderScale, renderScale);

            PreviewOverride activePreview = resolveActivePreview(model, inventoryPreview);
            if (activePreview != null) {
                renderPreview(state, model, activePreview, poseStack, buffers, packedLight);
                return;
            }

            HeldItemTweak.Snapshot rightTweak = resolveTweak(model, HeldItemTweak.Hand.RIGHT, state.rightHandItemStack);
            HeldItemTweak.Snapshot leftTweak = resolveTweak(model, HeldItemTweak.Hand.LEFT, state.leftHandItemStack);

            boolean swapRightBowToLeft = shouldSwapRightBowToLeft(state);
            if (swapRightBowToLeft) {
                // 主手弓临时改挂左手手心位置，朝向对齐模型前向与俯仰角，仍读取右手-弓微调保持一致
                renderHandAnchoredToAim(state.rightHandItemState, model, NativeModelMatrixPort.Hand.LEFT,
                        poseStack, buffers, packedLight, buildBowAimOrientation(state.xRot), rightTweak, 0.0F, 0.0F, 0.0F);
                renderHand(state.leftHandItemState, model, NativeModelMatrixPort.Hand.RIGHT,
                        poseStack, buffers, packedLight, ITEM_ORIENTATION, leftTweak);
            } else {
                // 26.3 起手持物在实体状态里改名为 rightHandItemState / leftHandItemState
                renderOrientedHand(state, state.rightHandItemState, state.rightHandItemStack, model,
                        NativeModelMatrixPort.Hand.RIGHT, HumanoidArm.RIGHT,
                        poseStack, buffers, packedLight, rightTweak);
                renderOrientedHand(state, state.leftHandItemState, state.leftHandItemStack, model,
                        NativeModelMatrixPort.Hand.LEFT, HumanoidArm.LEFT,
                        poseStack, buffers, packedLight, leftTweak);
            }
        } finally {
            poseStack.popPose();
        }
    }

    private static PreviewOverride resolveActivePreview(MmdModelInstance model, boolean inventoryPreview) {
        if (!inventoryPreview || model == null) {
            return null;
        }
        PreviewOverride current = previewOverride;
        if (current == null || current.previewStack() == null || current.previewStack().isEmpty()) {
            return null;
        }
        return current.modelName() != null && current.modelName().equals(model.modelName()) ? current : null;
    }

    private static void renderPreview(AvatarRenderState state, MmdModelInstance model,
                                      PreviewOverride preview, PoseStack poseStack,
                                      SubmitNodeCollector buffers, int packedLight) {
        Minecraft mc = Minecraft.getInstance();
        if (mc == null || mc.player == null) {
            return;
        }
        PREVIEW_ITEM_STATE.clear();
        ItemDisplayContext displayContext = preview.hand() == HeldItemTweak.Hand.LEFT
                ? ItemDisplayContext.THIRD_PERSON_LEFT_HAND
                : ItemDisplayContext.THIRD_PERSON_RIGHT_HAND;
        mc.getItemModelResolver().updateForLiving(PREVIEW_ITEM_STATE, preview.previewStack(), displayContext, mc.player);
        NativeModelMatrixPort.Hand targetHand = preview.hand() == HeldItemTweak.Hand.LEFT
                ? NativeModelMatrixPort.Hand.LEFT
                : NativeModelMatrixPort.Hand.RIGHT;
        HeldItemTweak.Snapshot tweak = preview.transform() != null
                ? preview.transform()
                : HeldItemTweak.Snapshot.IDENTITY;
        renderHand(PREVIEW_ITEM_STATE, model, targetHand, poseStack, buffers, packedLight, ITEM_ORIENTATION, tweak);
    }

    private static HeldItemTweak.Snapshot resolveTweak(MmdModelInstance model, HeldItemTweak.Hand hand, ItemStack stack) {
        HeldItemTweak.Category category = classifyItem(stack);
        return category == null ? HeldItemTweak.Snapshot.IDENTITY : model.heldItemTweak(hand, category);
    }

    static HeldItemTweak.Category classifyItem(ItemStack stack) {
        if (stack == null || stack.isEmpty()) {
            return null;
        }
        ItemUseAnimation anim = stack.getUseAnimation();
        boolean isBowOrCrossbow = anim == ItemUseAnimation.BOW || anim == ItemUseAnimation.CROSSBOW;
        boolean isBlockShield = anim == ItemUseAnimation.BLOCK;
        boolean isMeleeWeapon = stack.is(ItemTags.SWORDS) || stack.is(ItemTags.AXES) || anim == ItemUseAnimation.SPEAR;
        return HeldItemTweak.classify(isBowOrCrossbow, isBlockShield, isMeleeWeapon);
    }

    static boolean shouldSwapRightBowToLeft(AvatarRenderState state) {
        if (state == null || !state.isUsingItem || state.useItemHand == null) {
            return false;
        }
        HumanoidArm activeArm = state.useItemHand == InteractionHand.MAIN_HAND
                ? state.mainArm
                : state.mainArm.getOpposite();
        if (activeArm != HumanoidArm.RIGHT) {
            return false;
        }
        ItemStack stack = state.rightHandItemStack;
        return stack != null && !stack.isEmpty() && stack.getUseAnimation() == ItemUseAnimation.BOW;
    }

    /**
     * 拉弓时让弓在模型空间保持竖直立起、箭头沿前向（+Z）并跟随玩家俯仰角。
     */
    private static Quaternionf buildBowAimOrientation(float pitchDegrees) {
        float clampedPitch = Math.max(-89.0F, Math.min(89.0F, pitchDegrees));
        // 基准姿态 Q_now 在第一人称实测中为：弓面正对屏幕、弓弦在左、箭头朝右下约 32°。
        // 外层依次：rotateZ(-32°) 抬平箭头至正右(-X)并立起弓身 -> rotateY(+90°) 将箭头转至正前(+Z) -> rotateX(pitch) 跟随俯仰。
        return new Quaternionf()
                .rotateX((float) Math.toRadians(clampedPitch))
                .rotateY((float) Math.toRadians(90.0D))
                .rotateZ((float) Math.toRadians(-32.0D))
                .rotateX((float) Math.toRadians(90.0D))
                .rotateZ((float) Math.toRadians(90.0D))
                .rotateX((float) Math.toRadians(-5.0D))
                .rotateY((float) Math.toRadians(10.0D))
                .rotateZ((float) Math.toRadians(180.0D))
                .rotateX((float) Math.toRadians(90.0D))
                .rotateY((float) Math.toRadians(180.0D));
    }

    private static void renderOrientedHand(AvatarRenderState state, ItemStackRenderState itemState, ItemStack stack,
                                           MmdModelInstance model, NativeModelMatrixPort.Hand hand, HumanoidArm arm,
                                           PoseStack poseStack, SubmitNodeCollector buffers, int packedLight,
                                           HeldItemTweak.Snapshot tweak) {
        if (itemState.isEmpty()) {
            return;
        }
        boolean isLeft = arm == HumanoidArm.LEFT;
        if (isBlockingShield(state, stack, arm)) {
            renderHandAnchoredToAim(itemState, model, hand, poseStack, buffers, packedLight,
                    buildShieldBlockOrientation(state.xRot, isLeft), tweak, 0.0F, 0.0F, 0.8F);
            return;
        }
        if (isAimingCrossbow(state, stack, arm)) {
            renderHandAnchoredToAim(itemState, model, hand, poseStack, buffers, packedLight,
                    buildCrossbowAimOrientation(state.xRot, isLeft), tweak, 0.0F, 0.0F, 0.0F);
            return;
        }
        renderHand(itemState, model, hand, poseStack, buffers, packedLight, ITEM_ORIENTATION, tweak);
    }

    static boolean isBlockingShield(AvatarRenderState state, ItemStack stack, HumanoidArm arm) {
        if (state == null || !state.isUsingItem || state.useItemHand == null || stack == null || stack.isEmpty()) {
            return false;
        }
        HumanoidArm activeArm = state.useItemHand == InteractionHand.MAIN_HAND
                ? state.mainArm
                : state.mainArm.getOpposite();
        return activeArm == arm && stack.getUseAnimation() == ItemUseAnimation.BLOCK;
    }

    static boolean isAimingCrossbow(AvatarRenderState state, ItemStack stack, HumanoidArm arm) {
        if (stack == null || stack.isEmpty() || !(stack.getItem() instanceof CrossbowItem)) {
            return false;
        }
        if (CrossbowItem.isCharged(stack)) {
            return true;
        }
        if (state == null || !state.isUsingItem || state.useItemHand == null) {
            return false;
        }
        HumanoidArm activeArm = state.useItemHand == InteractionHand.MAIN_HAND
                ? state.mainArm
                : state.mainArm.getOpposite();
        return activeArm == arm && stack.getUseAnimation() == ItemUseAnimation.CROSSBOW;
    }

    private static Quaternionf buildShieldBlockOrientation(float pitchDegrees, boolean leftHand) {
        float clampedPitch = Math.max(-45.0F, Math.min(45.0F, pitchDegrees * 0.5F));
        Quaternionf base = leftHand ? SHIELD_BLOCK_LEFT_BASE : SHIELD_BLOCK_RIGHT_BASE;
        return SCRATCH_AIM_ROTATION.identity()
                .rotateX((float) Math.toRadians(clampedPitch))
                .mul(base);
    }

    private static Quaternionf buildCrossbowAimOrientation(float pitchDegrees, boolean leftHand) {
        float clampedPitch = Math.max(-89.0F, Math.min(89.0F, pitchDegrees));
        Quaternionf base = leftHand ? CROSSBOW_AIM_LEFT_BASE : CROSSBOW_AIM_RIGHT_BASE;
        return SCRATCH_AIM_ROTATION.identity()
                .rotateX((float) Math.toRadians(clampedPitch))
                .mul(base);
    }

    private static void renderHandAnchoredToAim(ItemStackRenderState item, MmdModelInstance model,
                                                NativeModelMatrixPort.Hand hand, PoseStack poseStack,
                                                SubmitNodeCollector buffers, int packedLight,
                                                Quaternionf orientation, HeldItemTweak.Snapshot tweak,
                                                float offsetX, float offsetY, float offsetZ) {
        if (item.isEmpty()) {
            return;
        }
        poseStack.pushPose();
        try {
            var handTransform = model.updateHandTransform(hand);
            if (handTransform == null) {
                return;
            }
            Vector3f handPos = handTransform.getTranslation(SCRATCH_HAND_POS);
            poseStack.translate(handPos.x + offsetX, handPos.y + offsetY, handPos.z + offsetZ);
            applyTweakAndSubmit(item, model, poseStack, buffers, packedLight, orientation, tweak);
        } catch (RuntimeException exception) {
            LOGGER.warn("MMD 瞄准/格挡手持物矩阵提交失败: {} {}", model.modelName(), hand, exception);
        } finally {
            poseStack.popPose();
        }
    }

    private static void renderHand(ItemStackRenderState item, MmdModelInstance model,
                                   NativeModelMatrixPort.Hand hand, PoseStack poseStack,
                                   SubmitNodeCollector buffers, int packedLight,
                                   Quaternionf orientation, HeldItemTweak.Snapshot tweak) {
        if (item.isEmpty()) {
            return;
        }
        poseStack.pushPose();
        try {
            var handTransform = model.updateHandTransform(hand);
            if (handTransform == null) {
                return;
            }
            poseStack.mulPose(handTransform);
            applyTweakAndSubmit(item, model, poseStack, buffers, packedLight, orientation, tweak);
        } catch (RuntimeException exception) {
            LOGGER.warn("MMD 手持物矩阵提交失败: {} {}", model.modelName(), hand, exception);
        } finally {
            poseStack.popPose();
        }
    }

    private static void applyTweakAndSubmit(ItemStackRenderState item, MmdModelInstance model,
                                            PoseStack poseStack, SubmitNodeCollector buffers,
                                            int packedLight, Quaternionf orientation,
                                            HeldItemTweak.Snapshot tweak) {
        HeldItemTweak.Snapshot active = tweak != null ? tweak : HeldItemTweak.Snapshot.IDENTITY;
        if (!active.identity()) {
            poseStack.translate(active.offsetX(), active.offsetY(), active.offsetZ());
        }
        // 26.3 的 PoseStack 用 rotate(Quaternionfc) 代替旧的 mulPose(Quaternionf)
        poseStack.rotate(orientation);
        if (active.hasRotation()) {
            SCRATCH_TWEAK_ROTATION.identity().rotateXYZ(
                    (float) Math.toRadians(active.rotX()),
                    (float) Math.toRadians(active.rotY()),
                    (float) Math.toRadians(active.rotZ()));
            poseStack.rotate(SCRATCH_TWEAK_ROTATION);
        }
        float itemScale = 10.0F * model.heldItemScale() * active.scale();
        poseStack.scale(itemScale, itemScale, itemScale);
        // 26.3：ItemStackRenderState.render(...) -> submit(pose, collector, light, overlay, outlineColor)
        item.submit(poseStack, buffers, packedLight, OverlayTexture.NO_OVERLAY, 0);
    }
}
