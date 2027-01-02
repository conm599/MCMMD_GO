// 文件职责：把配置数据对象适配为运行时配置读取接口。
package com.shiroha.mmdskin.config;

public abstract class AbstractMmdSkinConfig implements ConfigManager.IConfigProvider {
    protected ConfigData data;

    protected AbstractMmdSkinConfig(ConfigData data) {
        this.data = data;
    }

    @Override public boolean isLightingEnabled() { return data.lightingEnabled; }
    @Override public boolean isGpuSkinningEnabled() { return data.gpuSkinningEnabled; }
    @Override public boolean isIrisShaderEntityCompatEnabled() { return data.irisShaderEntityCompatEnabled; }
    @Override public boolean isIrisMotionVectorEnabled() { return data.irisMotionVectorEnabled; }
    @Override public boolean isIrisSuppressVanillaShadow() { return data.irisSuppressVanillaShadow; }
    @Override public int getIrisSamplingLod() { return Math.clamp(data.irisSamplingLod, 0, 3); }
    @Override public boolean isIrisStaticSkipEnabled() { return data.irisStaticSkipEnabled; }
    @Override public int getModelPoolMaxCount() { return data.modelPoolMaxCount; }
    @Override public boolean isPerformanceProfilingEnabled() { return data.performanceProfilingEnabled; }
    @Override public int getPerformanceLogIntervalSeconds() { return data.performanceLogIntervalSeconds; }
    @Override public int getMaxVisibleModelsPerFrame() { return data.maxVisibleModelsPerFrame; }
    @Override public float getModelLoadMaxDistance() { return data.modelLoadMaxDistance; }
    @Override public float getAnimationLodMediumDistance() { return data.animationLodMediumDistance; }
    @Override public float getAnimationLodFarDistance() { return data.animationLodFarDistance; }
    @Override public int getAnimationLodMediumUpdateInterval() { return data.animationLodMediumUpdateInterval; }
    @Override public int getAnimationLodFarUpdateInterval() { return data.animationLodFarUpdateInterval; }
    @Override public boolean isHighPrecisionModelLimitEnabled() { return data.highPrecisionModelLimitEnabled; }
    @Override public int getHighPrecisionModelLimit() { return data.highPrecisionModelLimit; }
    @Override public String getLodPreset() { return data.lodPreset; }
    @Override public boolean isFrustumCullingEnabled() { return data.frustumCullingEnabled; }

    @Override public boolean isToonRenderingEnabled() { return data.toonRenderingEnabled; }
    @Override public int getToonStyle() { return data.toonStyle == 1 ? 1 : 0; }
    @Override public float getModelEmission() { return Math.clamp(data.modelEmission, 0.0f, 1.0f); }
    @Override public int getToonLevels() { return data.toonLevels; }
    @Override public boolean isToonOutlineEnabled() { return data.toonOutlineEnabled; }
    @Override public float getToonOutlineWidth() { return data.toonOutlineWidth; }
    @Override public float getToonRimPower() { return data.toonRimPower; }
    @Override public float getToonRimIntensity() { return data.toonRimIntensity; }
    @Override public float getToonShadowR() { return data.toonShadowR; }
    @Override public float getToonShadowG() { return data.toonShadowG; }
    @Override public float getToonShadowB() { return data.toonShadowB; }
    @Override public float getToonSpecularPower() { return data.toonSpecularPower; }
    @Override public float getToonSpecularIntensity() { return data.toonSpecularIntensity; }
    @Override public float getToonOutlineR() { return data.toonOutlineR; }
    @Override public float getToonOutlineG() { return data.toonOutlineG; }
    @Override public float getToonOutlineB() { return data.toonOutlineB; }

    @Override public boolean isPhysicsEnabled() { return data.physicsEnabled; }
    @Override public float getPhysicsGravityY() { return data.physicsGravityY; }
    @Override public float getPhysicsFps() { return data.physicsFps; }
    @Override public float getPhysicsSpringBaselineOffset() { return data.physicsSpringBaselineOffset; }
    @Override public int getPhysicsMaxSubstepCount() { return data.physicsMaxSubstepCount; }
    @Override public float getPhysicsInertiaStrength() { return data.physicsInertiaStrength; }
    @Override public float getPhysicsMaxLinearVelocity() { return data.physicsMaxLinearVelocity; }
    @Override public float getPhysicsMaxAngularVelocity() { return data.physicsMaxAngularVelocity; }
    @Override public boolean isPhysicsJointsEnabled() { return data.physicsJointsEnabled; }
    @Override public boolean isPhysicsKinematicFilter() { return data.physicsKinematicFilter; }
    @Override public boolean isPhysicsDebugLog() { return data.physicsDebugLog; }
    @Override public boolean isPhysicsArmAvoidanceEnabled() { return data.physicsArmAvoidanceEnabled; }
    @Override public float getPhysicsArmAvoidanceDistance() { return data.physicsArmAvoidanceDistance; }
    @Override public boolean isPhysicsClothLegCollisionEnabled() { return data.physicsClothLegCollisionEnabled; }
    @Override public boolean isPhysicsIdleStabilizeEnabled() { return data.physicsIdleStabilizeEnabled; }
    @Override public boolean isPhysicsGlobalCollisionEnabled() { return data.physicsGlobalCollisionEnabled; }
    @Override public boolean isPhysicsSoftSolverEnabled() { return data.physicsSoftSolverEnabled; }
    @Override public int getMaxPhysicsModelsPerFrame() { return data.maxPhysicsModelsPerFrame; }
    @Override public float getPhysicsLodMaxDistance() { return data.physicsLodMaxDistance; }

    @Override public boolean isFirstPersonModelEnabled() { return data.firstPersonModelEnabled; }
    @Override public boolean isFirstPersonHeadFollowEnabled() { return data.firstPersonHeadFollowEnabled; }
    @Override public float getFirstPersonCameraForwardOffset() { return data.firstPersonCameraForwardOffset; }
    @Override public float getFirstPersonCameraVerticalOffset() { return data.firstPersonCameraVerticalOffset; }
    @Override public boolean isFirstPersonNeckCutEnabled() { return data.firstPersonNeckCutEnabled; }
    @Override public float getFirstPersonNeckCutOffset() { return data.firstPersonNeckCutOffset; }
    @Override public boolean isModelHeightArmReachEnabled() { return data.modelHeightArmReachEnabled; }
    @Override public void setModelHeightArmReachEnabled(boolean enabled) { data.modelHeightArmReachEnabled = enabled; }

    @Override public boolean isRagdollEnabled() { return data.ragdollEnabled; }
    @Override public String getCorpseKeepMode() { return data.corpseKeepMode; }
    @Override public double getCorpseKeepRadius() { return data.corpseKeepRadius; }
    @Override public long getCorpseKeepSeconds() { return data.corpseKeepSeconds; }
    @Override public int getMaxCorpses() { return data.maxCorpses; }
    @Override public float getRagdollJointStrength() { return data.ragdollJointStrength; }
    @Override public boolean isHideDeathPoof() { return data.hideDeathPoof; }
    @Override public boolean isHijackDeathScreen() { return data.hijackDeathScreen; }
    @Override public float getRagdollDeathAnimSeconds() { return data.ragdollDeathAnimSeconds; }
    @Override public int getRagdollPhysicsKeepSeconds() { return data.ragdollPhysicsKeepSeconds; }
    @Override public boolean isRagdollRandomPoseEnabled() { return data.ragdollRandomPoseEnabled; }
    @Override public boolean isRagdollRandomPhysicsEnabled() { return data.ragdollRandomPhysicsEnabled; }
    @Override public float getRagdollRandomPhysicsMin() { return data.ragdollRandomPhysicsMin; }
    @Override public float getRagdollRandomPhysicsMax() { return data.ragdollRandomPhysicsMax; }
    @Override public boolean isRagdollCloseEyesOnDeath() { return data.ragdollCloseEyesOnDeath; }
    @Override public boolean isRagdollAutoFreezeAndLodEnabled() { return data.ragdollAutoFreezeAndLodEnabled; }
    @Override public boolean isRagdollWorldInteractionEnabled() { return data.ragdollWorldInteractionEnabled; }
    @Override public String getRagdollWorldInteractionTier() { return data.ragdollWorldInteractionTier; }
    @Override public boolean isRagdollBetaReloadPreserveEnabled() { return data.ragdollBetaReloadPreserve; }
    @Override public boolean isRagdollForceCreateOnDeath() { return data.ragdollForceCreateOnDeath; }
    @Override public float getRagdollFriction() { return data.ragdollFriction; }
    @Override public float getRagdollRestitution() { return data.ragdollRestitution; }
    @Override public float getRagdollLinearDamping() { return data.ragdollLinearDamping; }
    @Override public float getRagdollAngularDamping() { return data.ragdollAngularDamping; }
    @Override public float getRagdollGravityMultiplier() { return data.ragdollGravityMultiplier; }
    @Override public boolean isDebugHudEnabled() { return data.debugHudEnabled; }
    @Override public int getTextureCacheBudgetMB() { return data.textureCacheBudgetMB; }
    @Override public boolean isSimpleTextMode() { return data.simpleTextMode; }
    @Override public String getMobModelReplacement(String entityTypeId) {
        return data.mobModelReplacements.getOrDefault(entityTypeId, "");
    }

    @Override public boolean isVREnabled() { return data.vrEnabled; }
    @Override public float getVRArmIKStrength() { return data.vrArmIKStrength; }

    @Override public boolean isMpSyncEnabled() { return data.mpSyncEnabled; }
    @Override public boolean isMpP2pEnabled() { return data.mpP2pEnabled; }
    @Override public boolean isMpSyncCustomBones() { return data.mpSyncCustomBones; }
    @Override public boolean isMpSyncRagdoll() { return data.mpSyncRagdoll; }
    @Override public boolean isMpSyncMorphs() { return data.mpSyncMorphs; }
    @Override public int getMpMaxP2pPeers() { return Math.clamp(data.mpMaxP2pPeers, 5, 50); }
    @Override public int getMpP2pGraceSeconds() { return Math.clamp(data.mpP2pGraceSeconds, 30, 1200); }
    @Override public int getMpSyncRateHz() { return data.mpSyncRateHz; }
    @Override public boolean isMpSmoothingEnabled() { return data.mpSmoothingEnabled; }
    @Override public int getMpSyncMaxChunks() { return data.mpSyncMaxChunks; }
    @Override public float getMpSyncMaxDistance() { return data.mpSyncMaxChunks * 16.0f; }
    @Override public String getMpCustomStunServers() { return data.mpCustomStunServers == null ? "" : data.mpCustomStunServers; }
}
