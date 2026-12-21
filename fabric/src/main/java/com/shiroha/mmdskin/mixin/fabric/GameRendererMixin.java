// 负责在 Iris 光影激活且玩家关闭 Iris 实体管线时，等待 LevelRenderer.render 返回（Iris 退出 WorldRenderPass）后再用原 GPU 蒙皮管线绘制 MMD 模型。
package com.shiroha.mmdskin.mixin.fabric;

import com.mojang.blaze3d.systems.RenderSystem;
import com.shiroha.mmdskin.client.MmdClientRenderRuntime;
import com.shiroha.mmdskin.compat.iris.IrisCompatibility;
import com.shiroha.mmdskin.config.ConfigManager;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.GameRenderer;
import net.minecraft.world.phys.Vec3;
import org.joml.Matrix4f;
import org.joml.Matrix4fStack;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(GameRenderer.class)
public abstract class GameRendererMixin {
    private static final int FULL_BRIGHT_PACKED_LIGHT = 0xF000F0;

    // 必须注入在 LevelRenderer.render 刚返回、clearDepthTexture 清空主深度之前，
    // 这样 Iris 已退出 WorldRenderPass 不会跳过绘制，同时主渲染目标的地形深度遮挡仍完整有效。
    // LevelRenderer.render 返回前已弹出 modelViewStack 上的相机旋转矩阵，这里必须重新压栈，
    // 否则 getModelViewMatrixCopy() 会读到单位阵，导致角色飘在空中跟着视角转。
    @Inject(
            method = "renderLevel",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/client/renderer/LevelRenderer;render(Lcom/mojang/blaze3d/resource/GraphicsResourceAllocator;Lnet/minecraft/client/DeltaTracker;ZLnet/minecraft/client/renderer/state/level/CameraRenderState;Lorg/joml/Matrix4fc;Lcom/mojang/blaze3d/buffers/GpuBufferSlice;Lorg/joml/Vector4f;Z)V",
                    shift = At.Shift.AFTER
            )
    )
    private void mmdskin$flushAfterIrisWorldPass(CallbackInfo ci) {
        if (!IrisCompatibility.isShaderPackActive() || ConfigManager.isIrisShaderEntityCompatEnabled()) {
            return;
        }
        MmdClientRenderRuntime.currentIfInstalled().ifPresent(runtime -> {
            Minecraft minecraft = Minecraft.getInstance();
            if (minecraft != null && minecraft.gameRenderer != null) {
                var mainCamera = minecraft.gameRenderer.mainCamera();
                Vec3 camera = mainCamera.position();
                Matrix4fStack modelViewStack = RenderSystem.getModelViewStack();
                modelViewStack.pushMatrix();
                try {
                    modelViewStack.identity();
                    modelViewStack.mul(mainCamera.getViewRotationMatrix(new Matrix4f()));
                    runtime.flushWorldFrame(camera.x, camera.y, camera.z, FULL_BRIGHT_PACKED_LIGHT);
                } finally {
                    modelViewStack.popMatrix();
                }
            }
        });
    }
}
