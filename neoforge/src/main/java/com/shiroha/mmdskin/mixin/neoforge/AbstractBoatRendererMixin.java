// 负责在提取船渲染状态时标记是否载有 MMD 乘客，供 BoatRendererMixin 按需跳过隐形 water_patch 深度遮罩。
package com.shiroha.mmdskin.mixin.neoforge;

import com.shiroha.mmdskin.client.draw.BoatWaterPatchSuppressor;
import net.minecraft.client.renderer.entity.AbstractBoatRenderer;
import net.minecraft.client.renderer.entity.state.BoatRenderState;
import net.minecraft.world.entity.vehicle.boat.AbstractBoat;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(AbstractBoatRenderer.class)
public abstract class AbstractBoatRendererMixin {
    @Inject(
            method = "extractRenderState(Lnet/minecraft/world/entity/vehicle/boat/AbstractBoat;Lnet/minecraft/client/renderer/entity/state/BoatRenderState;F)V",
            at = @At("TAIL")
    )
    private void mmdskin$trackMmdPassenger(AbstractBoat boat, BoatRenderState state, float partialTick, CallbackInfo ci) {
        BoatWaterPatchSuppressor.update(boat, state);
    }
}
