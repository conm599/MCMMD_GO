// 负责在 Iris 绘制半透明水体之前快照纯固体深度缓冲，供帧末绘制 MMD 模型时避免水下身体被水面裁掉。
package com.shiroha.mmdskin.mixin.neoforge.compat;

import com.shiroha.mmdskin.client.MmdClientRenderRuntime;
import com.shiroha.mmdskin.compat.iris.IrisCompatibility;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Pseudo
@Mixin(targets = "net.irisshaders.iris.targets.RenderTargets", remap = false)
public abstract class IrisRenderTargetsMixin {
    @Inject(method = "copyPreTranslucentDepth", at = @At("HEAD"), remap = false, require = 0)
    private void mmdskin$snapshotPreTranslucentDepth(CallbackInfo ci) {
        if (!IrisCompatibility.isShaderPackActive() || IrisCompatibility.isShadowPass()) {
            return;
        }
        MmdClientRenderRuntime.currentIfInstalled().ifPresent(MmdClientRenderRuntime::snapshotPreTranslucentDepth);
    }
}
