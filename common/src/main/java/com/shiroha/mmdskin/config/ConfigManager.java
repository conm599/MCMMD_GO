/* 文件职责：向运行时提供线程安全的全局配置读取入口。 */
package com.shiroha.mmdskin.config;

public final class ConfigManager {
    private static volatile IConfigProvider provider;

    private ConfigManager() {
    }

    public static void init(IConfigProvider configProvider) {
        provider = configProvider;
    }

    public static boolean isLightingEnabled() {
        return provider != null ? provider.isLightingEnabled() : true;
    }

    public static boolean isGpuSkinningEnabled() {
        return provider != null ? provider.isGpuSkinningEnabled() : true;
    }

    public static boolean isIrisShaderEntityCompatEnabled() {
        return provider != null ? provider.isIrisShaderEntityCompatEnabled() : false;
    }

    public static boolean isIrisMotionVectorEnabled() {
        return provider != null ? provider.isIrisMotionVectorEnabled() : true;
    }

    public static boolean isIrisSuppressVanillaShadow() {
        return provider != null ? provider.isIrisSuppressVanillaShadow() : true;
    }

    public static int getIrisSamplingLod() {
        return provider != null ? Math.clamp(provider.getIrisSamplingLod(), 0, 3) : 2;
    }

    public static boolean isIrisStaticSkipEnabled() {
        return provider != null ? provider.isIrisStaticSkipEnabled() : false;
    }

    public static int getModelPoolMaxCount() {
        return provider != null ? provider.getModelPoolMaxCount() : 20;
    }

    public static boolean isPerformanceProfilingEnabled() {
        return provider != null ? provider.isPerformanceProfilingEnabled() : false;
    }

    public static int getPerformanceLogIntervalSeconds() {
        return provider != null ? provider.getPerformanceLogIntervalSeconds() : 5;
    }

    public static int getMaxVisibleModelsPerFrame() {
        return provider != null ? provider.getMaxVisibleModelsPerFrame() : 20;
    }

    /**
     * 加载前距离闸门（格）；0 = 不限制。
     *
     * <p>用来在 acquire 之前挡掉远离相机的实体：不触发 PMX 解析、独立 Bullet 物理世界
     * 与 GPU buffer 的创建，模型一多时的卡顿主要就来自这里。
     */
    public static float getModelLoadMaxDistance() {
        return provider != null ? provider.getModelLoadMaxDistance() : 64.0f;
    }

    public static float getAnimationLodMediumDistance() {
        return provider != null ? provider.getAnimationLodMediumDistance() : 24.0f;
    }

    public static float getAnimationLodFarDistance() {
        return provider != null ? provider.getAnimationLodFarDistance() : 48.0f;
    }

    public static int getAnimationLodMediumUpdateInterval() {
        return provider != null ? provider.getAnimationLodMediumUpdateInterval() : 2;
    }

    public static int getAnimationLodFarUpdateInterval() {
        return provider != null ? provider.getAnimationLodFarUpdateInterval() : 4;
    }

    public static boolean isHighPrecisionModelLimitEnabled() {
        return provider != null ? provider.isHighPrecisionModelLimitEnabled() : true;
    }

    public static int getHighPrecisionModelLimit() {
        return provider != null ? Math.clamp(provider.getHighPrecisionModelLimit(), 1, 64) : 16;
    }

    public static String getLodPreset() {
        return provider != null ? provider.getLodPreset() : "BALANCED";
    }

    public static boolean isFrustumCullingEnabled() {
        return provider != null ? provider.isFrustumCullingEnabled() : true;
    }

    public static boolean isToonRenderingEnabled() {
        return provider != null ? provider.isToonRenderingEnabled() : false;
    }

    public static int getToonStyle() {
        return provider != null ? (provider.getToonStyle() == 1 ? 1 : 0) : 0;
    }

    public static float getModelEmission() {
        if (provider == null) {
            return 0.0f;
        }
        float v = provider.getModelEmission();
        return Float.isFinite(v) ? Math.clamp(v, 0.0f, 1.0f) : 0.0f;
    }

    public static int getToonLevels() {
        return provider != null ? provider.getToonLevels() : 4;
    }

    public static boolean isToonOutlineEnabled() {
        return provider != null ? provider.isToonOutlineEnabled() : false;
    }

    public static float getToonOutlineWidth() {
        return provider != null ? provider.getToonOutlineWidth() : 0.0022f;
    }

    public static float getToonRimPower() {
        return provider != null ? provider.getToonRimPower() : 5.6f;
    }

    public static float getToonRimIntensity() {
        return provider != null ? provider.getToonRimIntensity() : 0.02f;
    }

    public static float getToonShadowR() {
        return provider != null ? provider.getToonShadowR() : 0.78f;
    }

    public static float getToonShadowG() {
        return provider != null ? provider.getToonShadowG() : 0.84f;
    }

    public static float getToonShadowB() {
        return provider != null ? provider.getToonShadowB() : 0.94f;
    }

    public static float getToonSpecularPower() {
        return provider != null ? provider.getToonSpecularPower() : 96.0f;
    }

    public static float getToonSpecularIntensity() {
        return provider != null ? provider.getToonSpecularIntensity() : 0.015f;
    }

    public static float getToonOutlineR() {
        return provider != null ? provider.getToonOutlineR() : 0.06f;
    }

    public static float getToonOutlineG() {
        return provider != null ? provider.getToonOutlineG() : 0.08f;
    }

    public static float getToonOutlineB() {
        return provider != null ? provider.getToonOutlineB() : 0.12f;
    }

    public static boolean isPhysicsEnabled() {
        return provider != null ? provider.isPhysicsEnabled() : true;
    }

    public static float getPhysicsGravityY() {
        return provider != null ? provider.getPhysicsGravityY() : -98.0f;
    }

    public static float getPhysicsFps() {
        return provider != null ? provider.getPhysicsFps() : 60.0f;
    }

    public static int getPhysicsMaxSubstepCount() {
        return provider != null ? provider.getPhysicsMaxSubstepCount() : 5;
    }

    public static float getPhysicsInertiaStrength() {
        return provider != null ? provider.getPhysicsInertiaStrength() : 0.5f;
    }

    public static float getPhysicsMaxLinearVelocity() {
        return provider != null ? provider.getPhysicsMaxLinearVelocity() : 20.0f;
    }

    public static float getPhysicsMaxAngularVelocity() {
        return provider != null ? provider.getPhysicsMaxAngularVelocity() : 20.0f;
    }

    public static boolean isPhysicsJointsEnabled() {
        return provider != null ? provider.isPhysicsJointsEnabled() : true;
    }

    public static boolean isPhysicsKinematicFilter() {
        return provider != null ? provider.isPhysicsKinematicFilter() : true;
    }

    public static boolean isPhysicsDebugLog() {
        return provider != null ? provider.isPhysicsDebugLog() : false;
    }

    public static boolean isPhysicsArmAvoidanceEnabled() {
        return provider != null ? provider.isPhysicsArmAvoidanceEnabled() : false;
    }

    public static float getPhysicsArmAvoidanceDistance() {
        return provider != null ? provider.getPhysicsArmAvoidanceDistance() : 0.0f;
    }

    public static boolean isPhysicsClothLegCollisionEnabled() {
        return provider != null ? provider.isPhysicsClothLegCollisionEnabled() : false;
    }

    public static boolean isPhysicsIdleStabilizeEnabled() {
        return provider != null ? provider.isPhysicsIdleStabilizeEnabled() : true;
    }

    public static boolean isPhysicsGlobalCollisionEnabled() {
        return provider != null ? provider.isPhysicsGlobalCollisionEnabled() : true;
    }

    public static boolean isPhysicsSoftSolverEnabled() {
        return provider != null ? provider.isPhysicsSoftSolverEnabled() : false;
    }

    public static float getPhysicsSpringBaselineOffset() {
        return provider != null ? provider.getPhysicsSpringBaselineOffset() : 0.0f;
    }

    public static int getMaxPhysicsModelsPerFrame() {
        return provider != null ? provider.getMaxPhysicsModelsPerFrame() : 10;
    }

    public static float getPhysicsLodMaxDistance() {
        return provider != null ? provider.getPhysicsLodMaxDistance() : 24.0f;
    }

    public static boolean isFirstPersonModelEnabled() {
        return provider != null ? provider.isFirstPersonModelEnabled() : false;
    }

    public static boolean isFirstPersonHeadFollowEnabled() {
        return provider != null && provider.isFirstPersonHeadFollowEnabled();
    }

    public static float getFirstPersonCameraForwardOffset() {
        return provider != null ? provider.getFirstPersonCameraForwardOffset() : 0.0f;
    }

    public static float getFirstPersonCameraVerticalOffset() {
        return provider != null ? provider.getFirstPersonCameraVerticalOffset() : 0.0f;
    }

    public static boolean isFirstPersonNeckCutEnabled() {
        return provider != null && provider.isFirstPersonNeckCutEnabled();
    }

    public static float getFirstPersonNeckCutOffset() {
        return provider != null ? provider.getFirstPersonNeckCutOffset() : 0.0f;
    }

    public static boolean isModelHeightArmReachEnabled() {
        return provider != null && provider.isModelHeightArmReachEnabled();
    }

    public static void setModelHeightArmReachEnabled(boolean enabled) {
        if (provider != null) {
            provider.setModelHeightArmReachEnabled(enabled);
        }
    }

    public static int getTextureCacheBudgetMB() {
        return provider != null ? provider.getTextureCacheBudgetMB() : 256;
    }

    public static boolean isSimpleTextMode() {
        return provider == null || provider.isSimpleTextMode();
    }

    public static boolean isDebugHudEnabled() {
        return provider != null ? provider.isDebugHudEnabled() : false;
    }

    public static boolean isVREnabled() {
        return provider != null ? provider.isVREnabled() : false;
    }

    public static float getVRArmIKStrength() {
        return provider != null ? provider.getVRArmIKStrength() : 1.0f;
    }

    public static String getMobModelReplacement(String entityTypeId) {
        return provider != null ? provider.getMobModelReplacement(entityTypeId) : "";
    }

    public static boolean isRagdollEnabled() {
        return provider != null ? provider.isRagdollEnabled() : true;
    }

    public static String getCorpseKeepMode() {
        return provider != null ? provider.getCorpseKeepMode() : "NEARBY";
    }

    public static double getCorpseKeepRadius() {
        return provider != null ? provider.getCorpseKeepRadius() : 48.0;
    }

    public static long getCorpseKeepSeconds() {
        return provider != null ? provider.getCorpseKeepSeconds() : 60;
    }

    public static int getMaxCorpses() {
        return provider != null ? provider.getMaxCorpses() : 2;
    }

    public static float getRagdollJointStrength() {
        return provider != null ? provider.getRagdollJointStrength() : 1.20f;
    }

    public static boolean isHideDeathPoof() {
        return provider != null ? provider.isHideDeathPoof() : true;
    }

    public static boolean isHijackDeathScreen() {
        return provider != null ? provider.isHijackDeathScreen() : true;
    }

    public static float getRagdollDeathAnimSeconds() {
        return provider != null ? provider.getRagdollDeathAnimSeconds() : 0.0f;
    }

    public static int getRagdollPhysicsKeepSeconds() {
        return provider != null ? provider.getRagdollPhysicsKeepSeconds() : 5;
    }

    public static boolean isRagdollRandomPoseEnabled() {
        return provider != null ? provider.isRagdollRandomPoseEnabled() : false;
    }

    public static boolean isRagdollRandomPhysicsEnabled() {
        return provider != null ? provider.isRagdollRandomPhysicsEnabled() : true;
    }

    public static float getRagdollRandomPhysicsMin() {
        return provider != null ? provider.getRagdollRandomPhysicsMin() : 0.20f;
    }

    public static float getRagdollRandomPhysicsMax() {
        return provider != null ? provider.getRagdollRandomPhysicsMax() : 1.70f;
    }

    public static boolean isRagdollCloseEyesOnDeath() {
        return provider != null && provider.isRagdollCloseEyesOnDeath();
    }

    public static boolean isRagdollAutoFreezeAndLodEnabled() {
        return provider != null ? provider.isRagdollAutoFreezeAndLodEnabled() : false;
    }

    public static boolean isRagdollWorldInteractionEnabled() {
        return provider != null && provider.isRagdollWorldInteractionEnabled();
    }

    public static String getRagdollWorldInteractionTier() {
        return ConfigData.normalizeRagdollWorldInteractionTier(
                provider != null ? provider.getRagdollWorldInteractionTier() : "MEDIUM");
    }

    /** 返回 0=LOW, 1=MEDIUM, 2=HIGH（与原生共享世界档位枚举一致）。 */
    public static int getRagdollWorldInteractionTierIndex() {
        return switch (getRagdollWorldInteractionTier()) {
            case "LOW" -> 0;
            case "HIGH" -> 2;
            default -> 1;
        };
    }

    public static boolean isRagdollBetaReloadPreserveEnabled() {
        return provider != null && provider.isRagdollBetaReloadPreserveEnabled();
    }

    public static boolean isRagdollForceCreateOnDeath() {
        return provider != null && provider.isRagdollForceCreateOnDeath();
    }

    public static float getRagdollFriction() {
        return provider != null ? provider.getRagdollFriction() : 0.70f;
    }

    public static float getRagdollRestitution() {
        return provider != null ? provider.getRagdollRestitution() : 0.04f;
    }

    public static float getRagdollLinearDamping() {
        return provider != null ? provider.getRagdollLinearDamping() : 0.22f;
    }

    public static float getRagdollAngularDamping() {
        return provider != null ? provider.getRagdollAngularDamping() : 0.55f;
    }

    public static float getRagdollGravityMultiplier() {
        return provider != null ? provider.getRagdollGravityMultiplier() : 1.00f;
    }

    public static boolean isMpSyncEnabled() {
        return provider != null && provider.isMpSyncEnabled();
    }

    public static boolean isMpP2pEnabled() {
        return provider == null || provider.isMpP2pEnabled();
    }

    public static boolean isMpSyncCustomBones() {
        return provider == null || provider.isMpSyncCustomBones();
    }

    public static boolean isMpSyncRagdoll() {
        return provider != null && provider.isMpSyncRagdoll();
    }

    public static boolean isMpSyncMorphs() {
        return provider == null || provider.isMpSyncMorphs();
    }

    public static int getMpMaxP2pPeers() {
        return provider != null ? Math.clamp(provider.getMpMaxP2pPeers(), 5, 50) : 12;
    }

    public static int getMpP2pGraceSeconds() {
        return provider != null ? Math.clamp(provider.getMpP2pGraceSeconds(), 30, 1200) : 120;
    }

    public static int getMpSyncRateHz() {
        int hz = provider != null ? provider.getMpSyncRateHz() : 15;
        if (hz <= 12) return 10;
        return hz >= 18 ? 20 : 15;
    }

    public static boolean isMpSmoothingEnabled() {
        return provider == null || provider.isMpSmoothingEnabled();
    }

    public static int getMpSyncMaxChunks() {
        return provider != null ? Math.clamp(provider.getMpSyncMaxChunks(), 2, 32) : 12;
    }

    public static float getMpSyncMaxDistance() {
        return getMpSyncMaxChunks() * 16.0f;
    }

    public static String getMpCustomStunServers() {
        return provider != null && provider.getMpCustomStunServers() != null
                ? provider.getMpCustomStunServers().trim()
                : "";
    }

    public interface IConfigProvider
            extends IRenderConfig, IToonConfig, IPhysicsConfig, IVRConfig, IRagdollConfig, IMultiplayerConfig {
        String getMobModelReplacement(String entityTypeId);
    }
}
