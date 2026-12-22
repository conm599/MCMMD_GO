// 负责跳过载有 MMD 乘客的船的隐形 water_patch 深度遮罩（y=0.5625），防止角色在船内被深度缓冲横切成两截。
package com.shiroha.mmdskin.mixin.neoforge;

import com.mojang.blaze3d.vertex.PoseStack;
import com.shiroha.mmdskin.client.draw.BoatWaterPatchSuppressor;
import net.minecraft.client.renderer.SubmitNodeCollector;
import net.minecraft.client.renderer.entity.BoatRenderer;
import net.minecraft.client.renderer.entity.state.BoatRenderState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(BoatRenderer.class)
public abstract class BoatRendererMixin {
    @Inject(method = "submitTypeAdditions", at = @At("HEAD"), cancellable = true)
    private void mmdskin$skipWaterPatchForMmdPassenger(BoatRenderState state, PoseStack poseStack,
                                                       SubmitNodeCollector collector, int light,
                                                       CallbackInfo ci) {
        if (BoatWaterPatchSuppressor.shouldSuppress(state)) {
            ci.cancel();
        }
    }
}
