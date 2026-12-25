// 负责在单次 native 帧推进前同步模型动画意图与世界运动状态。
package com.shiroha.mmdskin.client.frame;

import com.shiroha.mmdskin.client.animation.ModelAnimationController;
import com.shiroha.mmdskin.client.model.MmdModelInstance;
import com.shiroha.mmdskin.config.ConfigManager;
import com.shiroha.mmdskin.client.gpu.MmdRenderPipelines;
import com.shiroha.mmdskin.compat.iris.IrisCompatibility;

import java.util.Objects;

public final class MmdModelFramePreparation implements FrameUpdatePreparation {
    private static final float NATIVE_WORLD_SCALE = 0.09F;

    private final ModelAnimationController animations;

    public MmdModelFramePreparation(ModelAnimationController animations) {
        this.animations = Objects.requireNonNull(animations, "animations");
    }

    @Override
    public void prepare(FrameUpdateTarget target, MmdRenderSnapshot snapshot) {
        if (!(target instanceof MmdModelInstance model)) {
            return;
        }
        model.setGpuSkinningEnabled(shouldUseGpuSkinning());
        animations.apply(model, snapshot.animationIntent());
        MmdModelMotion motion = snapshot.motion();
        if (motion.synchronizeNative()) {
            model.setModelPositionAndYaw(
                    motion.x() * NATIVE_WORLD_SCALE,
                    motion.y() * NATIVE_WORLD_SCALE,
                    motion.z() * NATIVE_WORLD_SCALE,
                    motion.yawRadians());
        }
    }

    /**
     * 统一判定当前渲染环境下模型应使用的蒙皮后端。
     * 仅在玩家开启“光影时走 Iris 实体管线”且 Iris 光影激活时切到 CPU 蒙皮。
     */
    public static boolean shouldUseGpuSkinning() {
        boolean useIrisEntityPath = IrisCompatibility.isShaderPackActive()
                && ConfigManager.isIrisShaderEntityCompatEnabled();
        return ConfigManager.isGpuSkinningEnabled()
                && MmdRenderPipelines.isGpuReady()
                && !useIrisEntityPath;
    }
}
