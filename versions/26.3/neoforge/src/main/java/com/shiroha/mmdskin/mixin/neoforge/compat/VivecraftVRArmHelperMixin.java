/** 文件职责：在 Vivecraft VR 手臂辅助渲染前拦截原生手臂。 */
package com.shiroha.mmdskin.mixin.neoforge.compat;

import com.mojang.blaze3d.vertex.PoseStack;
import com.shiroha.mmdskin.compat.vr.VRArmHider;
import net.minecraft.client.renderer.SubmitNodeCollector;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import net.minecraft.client.renderer.state.level.PlayerRenderState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Coerce;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Pseudo
@Mixin(targets = "org.vivecraft.client_vr.render.helpers.VRArmHelper", remap = false)
public abstract class VivecraftVRArmHelperMixin {
    @Inject(
            method = "renderVRHands(Lnet/minecraft/client/renderer/SubmitNodeCollector;Lorg/vivecraft/client_vr/render/renderstates/VRRenderState;Lnet/minecraft/client/renderer/state/level/CameraRenderState;Lnet/minecraft/client/renderer/state/level/PlayerRenderState;Lcom/mojang/blaze3d/vertex/PoseStack;ZZZZI)I",
            at = @At("HEAD"),
            cancellable = true,
            remap = false,
            require = 0
    )
    private static void mmdskin$cancelVivecraftHands(SubmitNodeCollector submitNodeCollector,
                                                     @Coerce Object vrRenderState,
                                                     CameraRenderState cameraRenderState,
                                                     PlayerRenderState playerRenderState,
                                                     PoseStack poseStack,
                                                     boolean renderMainHand,
                                                     boolean renderOffhand,
                                                     boolean menuMainHand,
                                                     boolean menuOffhand,
                                                     int packedLight,
                                                     CallbackInfoReturnable<Integer> cir) {
        if (VRArmHider.shouldHideVRArms()) {
            cir.setReturnValue(packedLight);
        }
    }
}
