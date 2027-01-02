// 负责通过纯反射接入 Super Resolution 的 IrisAPI.EVENT_BUS（零硬依赖 SR/Iris/NeoForge），
// 在光影执行 SR upscale 之前将 MMD 角色逐顶点运动向量叠加写入 SR 读取的 motion_vectors 贴图。
package com.shiroha.mmdskin.compat.sr;

import com.shiroha.mmdskin.client.gpu.SrVelocityFrameQueue;
import com.shiroha.mmdskin.client.gpu.SrVelocityOverlayRenderer;
import com.shiroha.mmdskin.config.ConfigManager;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.joml.Matrix4f;
import org.joml.Matrix4fc;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.List;
import java.util.Optional;
import java.util.function.Consumer;

public final class SrMotionVectorBridge {
    private static final Logger LOGGER = LogManager.getLogger();
    private static final long ACTIVE_WINDOW_MS = 1500L;

    private static volatile boolean installAttempted;
    private static volatile boolean installed;
    private static volatile long lastTriggerMs;

    private static Field motionVectorsField;
    private static Field depthTextureField;
    private static Method getSourceTextureMethod;
    private static Method texHandleMethod;
    private static Method texWidthMethod;
    private static Method texHeightMethod;
    private static Method getCurrentConfigMethod;
    private static Method getUpscaleRatioMethod;
    private static Method getRenderScaleMethod;
    private static Method getPassNameMethod;
    private static Object capturedRenderingState;
    private static Method getGbufferProjectionMethod;
    private static SrVelocityOverlayRenderer overlayRenderer;

    private static boolean warnedHookFailure;

    private SrMotionVectorBridge() {
    }

    /** 幂等注册 IrisAPI Composite BeforePassRender 监听（未安装 SR 时静默跳过）。 */
    public static void ensureInstalled() {
        if (installAttempted) {
            return;
        }
        synchronized (SrMotionVectorBridge.class) {
            if (installAttempted) {
                return;
            }
            installAttempted = true;
            try {
                Class<?> irisApi = Class.forName("io.homo.irisapi.IrisAPI");
                Object eventBus = irisApi.getField("EVENT_BUS").get(null);
                Class<?> beforePassEvent = Class.forName(
                        "io.homo.irisapi.IrisCompositePassRenderingEvent$BeforePassRender");
                Class<?> eventPriorityClass = Class.forName("net.neoforged.bus.api.EventPriority");
                @SuppressWarnings({"unchecked", "rawtypes"})
                Object highPriority = Enum.valueOf((Class<Enum>) eventPriorityClass, "HIGH");
                Class<?> dispatcher = Class.forName(
                        "io.homo.superresolution.shadercompat.IrisShaderCompatUpscaleDispatcher");
                Class<?> compatUtils = Class.forName(
                        "io.homo.superresolution.shadercompat.IrisShaderCompatUtils");
                Class<?> srConfig = Class.forName(
                        "io.homo.superresolution.common.config.SuperResolutionConfig");
                Class<?> texInfoClass = Class.forName(
                        "io.homo.superresolution.common.minecraft.handler.shadercompat.ShaderCompatTextureInfo");
                Class<?> iTexClass = Class.forName(
                        "io.homo.superresolution.core.graphics.impl.texture.ITexture");
                Class<?> gpuObjClass = Class.forName(
                        "io.homo.superresolution.core.graphics.impl.GpuObject");

                motionVectorsField = dispatcher.getField("motionVectorsTexture");
                depthTextureField = dispatcher.getField("depthTexture");
                getSourceTextureMethod = texInfoClass.getMethod("getSourceTexture");
                texHandleMethod = gpuObjClass.getMethod("handle");
                texWidthMethod = iTexClass.getMethod("getWidth");
                texHeightMethod = iTexClass.getMethod("getHeight");
                getCurrentConfigMethod = compatUtils.getMethod("getCurrentConfig");
                getUpscaleRatioMethod = srConfig.getMethod("getUpscaleRatio");
                getRenderScaleMethod = srConfig.getMethod("getRenderScaleFactor");
                getPassNameMethod = beforePassEvent.getMethod("getPassName");

                Class<?> capturedCls = Class.forName("net.irisshaders.iris.uniforms.CapturedRenderingState");
                capturedRenderingState = capturedCls.getField("INSTANCE").get(null);
                getGbufferProjectionMethod = capturedCls.getMethod("getGbufferProjection");

                overlayRenderer = new SrVelocityOverlayRenderer();

                Method addListener = eventBus.getClass().getMethod(
                        "addListener", eventPriorityClass, Class.class, Consumer.class);
                Consumer<Object> listener = SrMotionVectorBridge::onBeforeCompositePass;
                addListener.invoke(eventBus, highPriority, beforePassEvent, listener);
                installed = true;
                LOGGER.info("已挂接 Super Resolution IrisCompositePass 运动向量叠加钩子");
            } catch (ClassNotFoundException ignored) {
                // 未安装 Super Resolution，静默跳过
            } catch (ReflectiveOperationException | RuntimeException e) {
                if (!warnedHookFailure) {
                    warnedHookFailure = true;
                    LOGGER.warn("挂接 Super Resolution 运动向量钩子失败，保持回退路径", e);
                }
            }
        }
    }

    /** 仅当 SR 钩子已安装且最近确实触发过 upscale pass 时返回 true，避免无谓 CPU 顶点拷贝。 */
    public static boolean isRecentlyActive() {
        return installed && (System.currentTimeMillis() - lastTriggerMs) <= ACTIVE_WINDOW_MS;
    }

    public static boolean captureProjectionMatrix(Matrix4f out) {
        if (!installed || capturedRenderingState == null || getGbufferProjectionMethod == null || out == null) {
            return false;
        }
        try {
            Object mat = getGbufferProjectionMethod.invoke(capturedRenderingState);
            if (mat instanceof Matrix4fc m && m.isFinite()) {
                out.set(m);
                return true;
            }
        } catch (ReflectiveOperationException | RuntimeException ignored) {
            // 忽略单帧反射异常，回退跳过
        }
        return false;
    }

    private static void onBeforeCompositePass(Object event) {
        if (!installed || !ConfigManager.isIrisShaderEntityCompatEnabled()
                || !ConfigManager.isIrisMotionVectorEnabled()) {
            return;
        }
        try {
            String passName = (String) getPassNameMethod.invoke(event);
            String triggerPass = resolveTriggerPassName();
            if (passName == null || triggerPass == null || !passName.equals(triggerPass)) {
                return;
            }
            lastTriggerMs = System.currentTimeMillis();

            SrVelocityFrameQueue queue = SrVelocityFrameQueue.shared();
            if (!queue.hasQueued()) {
                return;
            }

            Object motionInfo = motionVectorsField.get(null);
            Object depthInfo = depthTextureField.get(null);
            if (motionInfo == null || depthInfo == null) {
                return;
            }
            Object motionTex = getSourceTextureMethod.invoke(motionInfo);
            Object depthTex = getSourceTextureMethod.invoke(depthInfo);
            if (motionTex == null || depthTex == null) {
                return;
            }

            int motionId = (int) ((Long) texHandleMethod.invoke(motionTex)).longValue();
            int depthId = (int) ((Long) texHandleMethod.invoke(depthTex)).longValue();
            int texW = (Integer) texWidthMethod.invoke(motionTex);
            int texH = (Integer) texHeightMethod.invoke(motionTex);
            int depthW = (Integer) texWidthMethod.invoke(depthTex);
            int depthH = (Integer) texHeightMethod.invoke(depthTex);
            if (motionId <= 0 || depthId <= 0 || texW <= 0 || texH <= 0) {
                return;
            }

            float renderScale = Math.clamp((Float) getRenderScaleMethod.invoke(null), 0.1F, 1.0F);
            float upscaleRatio = Math.max(1.0F, (Float) getUpscaleRatioMethod.invoke(null));
            int renderW = Math.min(Math.max(1, Math.round(texW * renderScale)), Math.min(texW, depthW));
            int renderH = Math.min(Math.max(1, Math.round(texH * renderScale)), Math.min(texH, depthH));

            List<SrVelocityFrameQueue.ModelSnapshot> snapshots = queue.drainFrame();
            if (!snapshots.isEmpty() && overlayRenderer != null) {
                overlayRenderer.renderOverlay(motionId, depthId, renderW, renderH, upscaleRatio, snapshots);
            }
        } catch (ReflectiveOperationException | RuntimeException e) {
            if (!warnedHookFailure) {
                warnedHookFailure = true;
                LOGGER.warn("执行 Super Resolution 运动向量叠加时发生异常", e);
            }
        }
    }

    private static String resolveTriggerPassName() throws ReflectiveOperationException {
        Object optObj = getCurrentConfigMethod.invoke(null);
        if (!(optObj instanceof Optional<?> opt) || opt.isEmpty()) {
            return null;
        }
        Object profile = opt.get();
        Boolean profileEnabled = (Boolean) profile.getClass().getField("enabled").get(profile);
        if (!Boolean.TRUE.equals(profileEnabled)) {
            return null;
        }
        Object upscale = profile.getClass().getField("upscale").get(profile);
        if (upscale == null) {
            return null;
        }
        Boolean upscaleEnabled = (Boolean) upscale.getClass().getField("enabled").get(upscale);
        if (!Boolean.TRUE.equals(upscaleEnabled)) {
            return null;
        }
        Object trigger = upscale.getClass().getField("trigger").get(upscale);
        if (trigger == null) {
            return null;
        }
        // SRShaderCompatData$PipelineTrigger 字段为 pass（或 passName），按顺序探测
        for (String name : new String[]{"pass", "passName"}) {
            try {
                Object value = trigger.getClass().getField(name).get(trigger);
                if (value instanceof String s && !s.isEmpty()) {
                    return s;
                }
            } catch (NoSuchFieldException ignored) {
                // 继续探测候选字段
            }
        }
        return null;
    }
}
