// 负责把 MMD 世界模型绘制前移至固体地形/实体之后、半透明水体之前，避免水深缓冲遮挡水下模型与尸体。
package com.shiroha.mmdskin.mixin.neoforge;

import com.mojang.renderpearl.api.commands.RenderPass;
import com.shiroha.mmdskin.client.MmdClientRenderRuntime;
import com.shiroha.mmdskin.compat.iris.IrisCompatibility;
import com.shiroha.mmdskin.config.ConfigManager;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.client.renderer.chunk.ChunkSectionsToRender;
import net.minecraft.client.renderer.feature.FeatureRenderDispatcher;
import net.minecraft.world.phys.Vec3;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(LevelRenderer.class)
public abstract class LevelRendererMixin {
    private static final int FULL_BRIGHT_PACKED_LIGHT = 0xF000F0;

    @Unique
    private boolean mmdskin$worldFramePrepared;

    @Inject(method = "lambda$addMainPass$0", at = @At("HEAD"), require = 0)
    private void mmdskin$prepareWorldModelsBeforePass(CallbackInfo ci) {
        mmdskin$prepareWorldFrameOnce();
    }

    @Unique
    private void mmdskin$prepareWorldFrameOnce() {
        mmdskin$worldFramePrepared = true;
        if (IrisCompatibility.isShadowPass()) {
            MmdClientRenderRuntime.currentIfInstalled().ifPresent(rt -> rt.frameQueue().clear());
            return;
        }
        MmdClientRenderRuntime.currentIfInstalled().ifPresent(rt -> {
            Minecraft minecraft = Minecraft.getInstance();
            if (minecraft != null && minecraft.gameRenderer != null) {
                Vec3 camera = minecraft.gameRenderer.mainCamera().position();
                rt.prepareWorldFrame(camera.x, camera.y, camera.z, FULL_BRIGHT_PACKED_LIGHT);
            }
        });
    }

    @Inject(method = "executeSolid", at = @At("RETURN"))
    private void mmdskin$recordWorldModelsBeforeWater(
            ChunkSectionsToRender chunkSections,
            ChunkSectionsToRender.ImprovedFogTextures improvedFogTextures,
            FeatureRenderDispatcher.PreparedFrame preparedFrame,
            RenderPass renderPass,
            boolean hasWaterMask,
            CallbackInfo ci) {
        if (!mmdskin$worldFramePrepared) {
            mmdskin$prepareWorldFrameOnce();
        }
        mmdskin$worldFramePrepared = false;
        if (IrisCompatibility.isShadowPass()) {
            return;
        }
        if (IrisCompatibility.isShaderPackActive() && !ConfigManager.isIrisShaderEntityCompatEnabled()) {
            // 关闭 Iris 实体管线时，跳过主 pass 内被 Iris 拦截的录制，改为帧末独立 pass 用原 GPU 蒙皮管线绘制。
            return;
        }
        MmdClientRenderRuntime.currentIfInstalled().ifPresent(rt -> rt.recordPreparedWorldFrame(renderPass));
    }
}
