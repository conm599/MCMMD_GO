// 负责拥有单个模型的 native 句柄、动画状态和确定性生命周期。
package com.shiroha.mmdskin.client.model;

import com.shiroha.mmdskin.bridge.runtime.NativeAnimationPort;
import com.shiroha.mmdskin.bridge.runtime.NativeModelLoadPort;
import com.shiroha.mmdskin.bridge.runtime.NativeModelMatrixPort;
import com.shiroha.mmdskin.bridge.runtime.NativeModelPort;
import com.shiroha.mmdskin.client.frame.FrameUpdateTarget;
import com.shiroha.mmdskin.client.frame.MmdRenderSnapshot;
import com.shiroha.mmdskin.client.draw.DrawModelRef;
import com.shiroha.mmdskin.config.HeldItemTweak;
import com.shiroha.mmdskin.config.ModelConfigData;
import com.shiroha.mmdskin.config.ModelConfigManager;
import com.shiroha.mmdskin.player.runtime.EntityAnimState;
import org.joml.Matrix4f;
import org.joml.Matrix4fc;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

public final class MmdModelInstance implements FrameUpdateTarget, DrawModelRef, AutoCloseable {
    private static final float BASE_RENDER_SCALE = 0.09F;

    private final ModelKey key;
    private final ModelSource source;
    private final NativeModelLoadPort modelRuntime;
    private final NativeAnimationPort animations;
    private final NativeModelPort modelAccess;
    private final NativeModelMatrixPort modelMatrices;
    private final EntityAnimState animationState = new EntityAnimState(4);
    private final Properties properties = new Properties();
    private final ByteBuffer rightHandStaging = handMatrixStaging();
    private final ByteBuffer leftHandStaging = handMatrixStaging();
    private final Matrix4f rightHandTransform = new Matrix4f();
    private final Matrix4f leftHandTransform = new Matrix4f();
    private final AtomicBoolean closed = new AtomicBoolean();
    private final AtomicLong revision = new AtomicLong();
    private volatile long handle;
    private volatile boolean propertiesLoaded;
    private volatile float renderScale = BASE_RENDER_SCALE;
    private volatile float heldItemScale = ModelConfigData.DEFAULT_HELD_ITEM_SCALE;
    private volatile Map<String, HeldItemTweak.Snapshot> heldItemTweaks = Map.of();
    private volatile boolean gpuSkinningRequested;
    private volatile boolean gpuSkinningEnabled;
    private Boolean physicsEnabledCache;
    private Boolean ridingModeCache;
    private Boolean animationMorphEvaluationEnabledCache;
    private boolean modelConfigApplied;
    private boolean appliedEyeTrackingEnabled;
    private float appliedEyeMaxAngle;
    private Set<Integer> appliedHiddenMaterials = Set.of();

    MmdModelInstance(ModelKey key, ModelSource source, long handle,
                     NativeModelLoadPort modelRuntime, NativeAnimationPort animations,
                     NativeModelPort modelAccess, NativeModelMatrixPort modelMatrices) {
        if (handle <= 0L) {
            throw new IllegalArgumentException("handle must be positive");
        }
        this.key = key;
        this.source = source;
        this.handle = handle;
        this.modelRuntime = modelRuntime;
        this.animations = animations;
        this.modelAccess = modelAccess;
        this.modelMatrices = modelMatrices;
        loadProperties(false);
        modelRuntime.resetPhysics(handle);
    }

    public ModelKey key() {
        return key;
    }

    public String modelName() {
        return source.modelName();
    }

    public String modelDirectory() {
        return source.directory();
    }

    public long handle() {
        return handle;
    }

    public long revision() {
        return revision.get();
    }

    @Override
    public long modelInstanceId() {
        return handle();
    }

    @Override
    public long lodStaggerSeed() {
        return handle();
    }

    @Override
    public long nativeHandle() {
        return handle();
    }

    @Override
    public long nativeRevision() {
        return revision();
    }

    @Override
    public float renderScale() {
        return renderScale;
    }

    public float heldItemScale() {
        return heldItemScale;
    }

    public HeldItemTweak.Snapshot heldItemTweak(HeldItemTweak.Hand hand, HeldItemTweak.Category category) {
        if (hand == null || category == null) {
            return HeldItemTweak.Snapshot.IDENTITY;
        }
        HeldItemTweak.Snapshot found = heldItemTweaks.get(HeldItemTweak.key(hand, category));
        return found != null ? found : HeldItemTweak.Snapshot.IDENTITY;
    }

    public EntityAnimState animationState() {
        return animationState;
    }

    public Properties properties() {
        return properties;
    }

    public synchronized void loadProperties(boolean forceReload) {
        if (propertiesLoaded && !forceReload) {
            return;
        }
        ModelConfigData config = ModelConfigManager.getLiveConfig(modelName());
        applyModelConfig(config);
        propertiesLoaded = true;
    }

    public synchronized void applyModelConfig(ModelConfigData config) {
        ModelConfigData normalized = config == null ? new ModelConfigData() : config.normalizedCopy();
        properties.setProperty("size", Float.toString(normalized.modelScale));
        renderScale = BASE_RENDER_SCALE * normalized.modelScale;
        heldItemScale = normalized.heldItemScale;
        if (normalized.heldItemTweaks == null || normalized.heldItemTweaks.isEmpty()) {
            heldItemTweaks = Map.of();
        } else {
            Map<String, HeldItemTweak.Snapshot> snapshots = new java.util.HashMap<>();
            normalized.heldItemTweaks.forEach((k, v) -> {
                HeldItemTweak.Snapshot snap = HeldItemTweak.Snapshot.from(v);
                if (!snap.identity()) {
                    snapshots.put(k, snap);
                }
            });
            heldItemTweaks = snapshots.isEmpty() ? Map.of() : Map.copyOf(snapshots);
        }

        long currentHandle = handle;
        if (!closed.get() && currentHandle != 0L) {
            if (!modelConfigApplied || appliedEyeTrackingEnabled != normalized.eyeTrackingEnabled) {
                modelAccess.setEyeTrackingEnabled(currentHandle, normalized.eyeTrackingEnabled);
                appliedEyeTrackingEnabled = normalized.eyeTrackingEnabled;
            }
            if (!modelConfigApplied || Float.compare(appliedEyeMaxAngle, normalized.eyeMaxAngle) != 0) {
                modelAccess.setEyeMaxAngle(currentHandle, normalized.eyeMaxAngle);
                appliedEyeMaxAngle = normalized.eyeMaxAngle;
            }
            Set<Integer> targetHidden = normalized.hiddenMaterials == null || normalized.hiddenMaterials.isEmpty()
                    ? Set.of()
                    : Set.copyOf(normalized.hiddenMaterials);
            if (!modelConfigApplied) {
                if (applyHiddenMaterials(currentHandle, Set.of(), targetHidden)) {
                    appliedHiddenMaterials = targetHidden;
                }
            } else if (!appliedHiddenMaterials.equals(targetHidden)) {
                if (applyHiddenMaterials(currentHandle, appliedHiddenMaterials, targetHidden)) {
                    appliedHiddenMaterials = targetHidden;
                }
            }
            modelConfigApplied = true;
        }
        propertiesLoaded = true;
    }

    private boolean applyHiddenMaterials(long currentHandle, Set<Integer> previousHidden, Set<Integer> targetHidden) {
        if (previousHidden.isEmpty() && targetHidden.isEmpty()) {
            return true;
        }
        int materialCount = modelAccess.getMaterialCount(currentHandle);
        if (materialCount <= 0) {
            return false;
        }
        for (Integer index : previousHidden) {
            if (index != null && index >= 0 && index < materialCount && !targetHidden.contains(index)) {
                modelAccess.setMaterialVisible(currentHandle, index, true);
            }
        }
        for (Integer index : targetHidden) {
            if (index != null && index >= 0 && index < materialCount && !previousHidden.contains(index)) {
                modelAccess.setMaterialVisible(currentHandle, index, false);
            }
        }
        return true;
    }

    public Matrix4fc updateHandTransform(NativeModelMatrixPort.Hand hand) {
        ByteBuffer staging = hand == NativeModelMatrixPort.Hand.RIGHT ? rightHandStaging : leftHandStaging;
        Matrix4f transform = hand == NativeModelMatrixPort.Hand.RIGHT ? rightHandTransform : leftHandTransform;
        staging.clear();
        if (!modelMatrices.copyHandMatrix(requireOpenHandle(), hand, staging)) {
            return null;
        }
        staging.position(0);
        transform.set(staging.asFloatBuffer());
        return transform;
    }

    @Override
    public void update(MmdRenderSnapshot snapshot, float deltaSeconds) {
        long currentHandle = requireOpenHandle();
        modelRuntime.updateModel(currentHandle, Math.min(deltaSeconds, 0.25F));
        revision.incrementAndGet();
    }

    public float updatePrePhysics(MmdRenderSnapshot snapshot, float deltaSeconds) {
        long currentHandle = requireOpenHandle();
        float clampedDelta = Math.min(deltaSeconds, 0.25F);
        modelRuntime.updateModelPrePhysics(currentHandle, clampedDelta);
        revision.incrementAndGet();
        return clampedDelta;
    }

    public void flushPostPhysicsBatch(long[] handles, float[] dts) {
        modelRuntime.updateModelsPostPhysicsBatch(handles, dts);
    }

    public void markPostPhysicsComplete() {
        revision.incrementAndGet();
    }

    public void update(float deltaSeconds) {
        long currentHandle = requireOpenHandle();
        modelRuntime.updateModel(currentHandle, Math.min(deltaSeconds, 0.25F));
        revision.incrementAndGet();
    }

    public void changeAnimation(long animationHandle, int layer) {
        animations.changeAnimation(requireOpenHandle(), animationHandle, layer);
    }

    public void transitionAnimation(long animationHandle, int layer, float transitionSeconds) {
        animations.transitionAnimation(requireOpenHandle(), layer, animationHandle, transitionSeconds);
    }

    public void setLayerLoop(int layer, boolean loop) {
        animations.setLayerLoop(requireOpenHandle(), layer, loop);
    }

    public boolean isLayerAnimationFinished(int layer) {
        return animations.isLayerAnimationFinished(requireOpenHandle(), layer);
    }

    public void seekLayer(int layer, float frame) {
        animations.seekLayer(requireOpenHandle(), layer, frame);
    }

    public boolean setLayerBoneMask(int layer, String rootBoneName) {
        return modelAccess.setLayerBoneMask(requireOpenHandle(), layer, rootBoneName);
    }

    public void resetPhysics() {
        modelRuntime.resetPhysics(requireOpenHandle());
    }

    public void setPhysicsEnabled(boolean enabled) {
        if (physicsEnabledCache != null && physicsEnabledCache == enabled) {
            return;
        }
        physicsEnabledCache = enabled;
        modelRuntime.setPhysicsEnabled(requireOpenHandle(), enabled);
    }

    public void setFirstPersonMode(boolean enabled) {
        modelAccess.setFirstPersonMode(requireOpenHandle(), enabled);
    }

    public void setRidingMode(boolean riding) {
        if (ridingModeCache != null && ridingModeCache == riding) {
            return;
        }
        ridingModeCache = riding;
        modelAccess.setRidingMode(requireOpenHandle(), riding);
    }

    public void setAnimationMorphEvaluationEnabled(boolean enabled) {
        if (Boolean.valueOf(enabled).equals(animationMorphEvaluationEnabledCache)) {
            return;
        }
        animationMorphEvaluationEnabledCache = enabled;
        modelAccess.setAnimationMorphEvaluationEnabled(requireOpenHandle(), enabled);
    }

    public boolean isAnimationMorphEvaluationEnabled() {
        return animationMorphEvaluationEnabledCache == null || animationMorphEvaluationEnabledCache;
    }

    /** 读取实时头部相机姿态（模型局部空间 [x, y, z, qx, qy, qz, qw, valid]），返回是否有效。 */
    public boolean getHeadCameraPose(float[] out8) {
        if (out8 == null || out8.length < 8) {
            return false;
        }
        long currentHandle = handle;
        if (closed.get() || currentHandle == 0L) {
            return false;
        }
        modelAccess.getHeadCameraPose(currentHandle, out8);
        return out8[7] > 0.5F
                && Float.isFinite(out8[0]) && Float.isFinite(out8[1]) && Float.isFinite(out8[2])
                && Float.isFinite(out8[3]) && Float.isFinite(out8[4])
                && Float.isFinite(out8[5]) && Float.isFinite(out8[6]);
    }

    /**
     * 根据当前帧实时臀部骨骼局部 Y 高度和原版载具坐点锚点（{@code entity.getVehicleAttachmentPoint(vehicle).y}），
     * 动态计算把臀部恰好放到坐垫上所需的世界 Y 偏移。
     */
    public float computeRidingSeatOffsetY(float seatAnchorY) {
        if (!Float.isFinite(seatAnchorY)) {
            return 0.0F;
        }
        long currentHandle = handle;
        if (closed.get() || currentHandle == 0L) {
            return 0.0F;
        }
        float[] out4 = new float[4];
        modelAccess.getSeatBonePosition(currentHandle, out4);
        if (out4[3] <= 0.5F || !Float.isFinite(out4[1])) {
            return 0.0F;
        }
        return computeSeatOffsetY(seatAnchorY, out4[1], renderScale);
    }

    public static float computeSeatOffsetY(float seatAnchorY, float hipLocalY, float scale) {
        if (!Float.isFinite(seatAnchorY) || !Float.isFinite(hipLocalY) || !Float.isFinite(scale) || scale <= 0.0F) {
            return 0.0F;
        }
        float raw = seatAnchorY - hipLocalY * scale;
        return Math.max(-1.5F, Math.min(1.5F, raw));
    }

    public boolean setGpuSkinningEnabled(boolean enabled) {
        if (gpuSkinningRequested == enabled) {
            return !enabled || gpuSkinningEnabled;
        }
        gpuSkinningRequested = enabled;
        boolean accepted = modelAccess.setGpuSkinningEnabled(requireOpenHandle(), enabled);
        gpuSkinningEnabled = enabled && accepted;
        return accepted;
    }

    public void setModelPositionAndYaw(float x, float y, float z, float yawRadians) {
        modelRuntime.setModelPositionAndYaw(requireOpenHandle(), x, y, z, yawRadians);
    }

    public long ramUsage() {
        return modelAccess.getModelMemoryUsage(requireOpenHandle());
    }

    public void setMaterialVisible(int index, boolean visible) {
        modelAccess.setMaterialVisible(requireOpenHandle(), index, visible);
    }

    public boolean isClosed() {
        return closed.get() || handle == 0L;
    }

    private long requireOpenHandle() {
        long currentHandle = handle;
        if (closed.get() || currentHandle == 0L) {
            throw new IllegalStateException("model instance is closed");
        }
        return currentHandle;
    }

    private static ByteBuffer handMatrixStaging() {
        return ByteBuffer.allocateDirect(16 * Float.BYTES).order(ByteOrder.LITTLE_ENDIAN);
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        long currentHandle = handle;
        handle = 0L;
        animationState.dispose();
        if (currentHandle != 0L) {
            com.shiroha.mmdskin.expression.ModelMorphCatalog.invalidate(currentHandle);
            com.shiroha.mmdskin.expression.ExpressionApplicationService.invalidate(currentHandle);
            modelAccess.deleteModel(currentHandle);
        }
    }
}
