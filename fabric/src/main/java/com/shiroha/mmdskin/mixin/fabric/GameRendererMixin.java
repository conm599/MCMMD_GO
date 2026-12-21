// 负责在 Iris 光影激活且退出 WorldRenderPass 后（清深度之前）绘制未走 Iris 管线的 MMD 模型与已冻结布娃娃尸体。
package com.shiroha.mmdskin.mixin.fabric;

import com.shiroha.mmdskin.client.MmdClientRenderRuntime;
import com.shiroha.mmdskin.compat.iris.IrisCompatibility;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.GameRenderer;
import net.minecraft.world.phys.Vec3;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(GameRenderer.class)
public abstract class GameRendererMixin {
    private static final int FULL_BRIGHT_PACKED_LIGHT = 0xF000F0;

    // 必须注入在 render3dHud HEAD（LevelRenderer.render 结束、clearDepthTexture 清空主深度之前），
    // 这样 Iris 已退出 WorldRenderPass 不会跳过绘制，同时主渲染目标的地形深度遮挡仍完整有效。
    // 开启 Iris 实体管线时，已记录进主 Pass 的活体批次只会释放租约，仅补画绕过 Iris 的已冻结尸体批次。
    @Inject(method = "render3dHud", at = @At("HEAD"))
    private void mmdskin$flushAfterIrisWorldPass(CallbackInfo ci) {
        if (!IrisCompatibility.isShaderPackActive()) {
            return;
        }
        MmdClientRenderRuntime.currentIfInstalled().ifPresent(runtime -> {
            Minecraft minecraft = Minecraft.getInstance();
            if (minecraft != null && minecraft.gameRenderer != null) {
                Vec3 camera = minecraft.gameRenderer.mainCamera().position();
                runtime.finishWorldFrame(camera.x, camera.y, camera.z, FULL_BRIGHT_PACKED_LIGHT);
            }
        });
    }
}
