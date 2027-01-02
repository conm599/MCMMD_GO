/* 文件职责：定义渲染层可读取的全局渲染配置。 */
package com.shiroha.mmdskin.config;

public interface IRenderConfig {
    boolean isLightingEnabled();

    default boolean isGpuSkinningEnabled() { return true; }

    default boolean isIrisShaderEntityCompatEnabled() { return false; }

    default boolean isIrisMotionVectorEnabled() { return true; }

    default boolean isIrisSuppressVanillaShadow() { return true; }

    default int getIrisSamplingLod() { return 2; }

    default boolean isIrisStaticSkipEnabled() { return false; }

    int getModelPoolMaxCount();

    default boolean isPerformanceProfilingEnabled() { return false; }

    default int getPerformanceLogIntervalSeconds() { return 5; }

    default int getMaxVisibleModelsPerFrame() { return 20; }

    /** 加载前距离闸门（格）：超过且未加载则不加载模型；0 = 不限制。 */
    default float getModelLoadMaxDistance() { return 64.0f; }

    default float getAnimationLodMediumDistance() { return 24.0f; }

    default float getAnimationLodFarDistance() { return 48.0f; }

    default int getAnimationLodMediumUpdateInterval() { return 2; }

    default int getAnimationLodFarUpdateInterval() { return 4; }

    default boolean isHighPrecisionModelLimitEnabled() { return true; }

    default int getHighPrecisionModelLimit() { return 16; }

    default String getLodPreset() { return "BALANCED"; }

    default boolean isFrustumCullingEnabled() { return true; }

    default boolean isFirstPersonModelEnabled() { return false; }

    default boolean isFirstPersonHeadFollowEnabled() { return false; }

    default float getFirstPersonCameraForwardOffset() { return 0.0f; }

    default float getFirstPersonCameraVerticalOffset() { return 0.0f; }

    default boolean isFirstPersonNeckCutEnabled() { return false; }

    default float getFirstPersonNeckCutOffset() { return 0.0f; }

    default boolean isModelHeightArmReachEnabled() { return false; }

    default void setModelHeightArmReachEnabled(boolean enabled) {}

    default boolean isDebugHudEnabled() { return false; }

    default int getTextureCacheBudgetMB() { return 256; }

    default boolean isSimpleTextMode() { return true; }
}
