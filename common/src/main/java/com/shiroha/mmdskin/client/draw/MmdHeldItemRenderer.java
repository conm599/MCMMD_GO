// 负责在接管玩家主体时立即提交 RenderState 中的双手物品。
package com.shiroha.mmdskin.client.draw;

import com.mojang.blaze3d.vertex.PoseStack;
import com.shiroha.mmdskin.bridge.runtime.NativeModelMatrixPort;
import com.shiroha.mmdskin.client.model.MmdModelInstance;
import net.minecraft.client.renderer.SubmitNodeCollector;
import net.minecraft.client.renderer.entity.state.AvatarRenderState;
import net.minecraft.client.renderer.item.ItemStackRenderState;
import net.minecraft.client.renderer.texture.OverlayTexture;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.HumanoidArm;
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

    private MmdHeldItemRenderer() {
    }

    public static void render(AvatarRenderState state, MmdModelInstance model, PoseStack poseStack,
                              SubmitNodeCollector buffers, int packedLight, float bodyYawDegrees) {
        poseStack.pushPose();
        try {
            float yawRadians = (float) Math.toRadians(-bodyYawDegrees);
            poseStack.last().pose().rotateY(yawRadians);
            poseStack.last().normal().rotateY(yawRadians);
            float renderScale = model.renderScale();
            poseStack.scale(renderScale, renderScale, renderScale);

            boolean swapRightBowToLeft = shouldSwapRightBowToLeft(state);
            if (swapRightBowToLeft) {
                // 主手弓临时改挂左手手心位置，朝向对齐模型前向与俯仰角，避免被手腕骨骼扭歪
                renderHandAnchoredToAim(state.rightHandItemState, model, NativeModelMatrixPort.Hand.LEFT,
                        poseStack, buffers, packedLight, buildBowAimOrientation(state.xRot));
                renderHand(state.leftHandItemState, model, NativeModelMatrixPort.Hand.RIGHT,
                        poseStack, buffers, packedLight, ITEM_ORIENTATION);
            } else {
                // 26.3 起手持物在实体状态里改名为 rightHandItemState / leftHandItemState
                renderHand(state.rightHandItemState, model, NativeModelMatrixPort.Hand.RIGHT,
                        poseStack, buffers, packedLight, ITEM_ORIENTATION);
                renderHand(state.leftHandItemState, model, NativeModelMatrixPort.Hand.LEFT,
                        poseStack, buffers, packedLight, ITEM_ORIENTATION);
            }
        } finally {
            poseStack.popPose();
        }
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

    private static void renderHandAnchoredToAim(ItemStackRenderState item, MmdModelInstance model,
                                                NativeModelMatrixPort.Hand hand, PoseStack poseStack,
                                                SubmitNodeCollector buffers, int packedLight,
                                                Quaternionf orientation) {
        if (item.isEmpty()) {
            return;
        }
        poseStack.pushPose();
        try {
            var handTransform = model.updateHandTransform(hand);
            if (handTransform == null) {
                return;
            }
            Vector3f handPos = handTransform.getTranslation(new Vector3f());
            poseStack.translate(handPos.x, handPos.y, handPos.z);
            poseStack.rotate(orientation);
            float itemScale = 10.0F * model.heldItemScale();
            poseStack.scale(itemScale, itemScale, itemScale);
            item.submit(poseStack, buffers, packedLight, OverlayTexture.NO_OVERLAY, 0);
        } catch (RuntimeException exception) {
            LOGGER.warn("MMD 拉弓手持物矩阵提交失败: {} {}", model.modelName(), hand, exception);
        } finally {
            poseStack.popPose();
        }
    }

    private static void renderHand(ItemStackRenderState item, MmdModelInstance model,
                                   NativeModelMatrixPort.Hand hand, PoseStack poseStack,
                                   SubmitNodeCollector buffers, int packedLight,
                                   Quaternionf orientation) {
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
            // 26.3 的 PoseStack 用 rotate(Quaternionfc) 代替旧的 mulPose(Quaternionf)
            poseStack.rotate(orientation);
            float itemScale = 10.0F * model.heldItemScale();
            poseStack.scale(itemScale, itemScale, itemScale);
            // 26.3：ItemStackRenderState.render(...) -> submit(pose, collector, light, overlay, outlineColor)
            item.submit(poseStack, buffers, packedLight, OverlayTexture.NO_OVERLAY, 0);
        } catch (RuntimeException exception) {
            LOGGER.warn("MMD 手持物矩阵提交失败: {} {}", model.modelName(), hand, exception);
        } finally {
            poseStack.popPose();
        }
    }
}
