// 文件职责：验证 MmdModelInstance.applyModelConfig 持久化应用眼球与材质显隐配置且避免无意义重复 JNI 下发。
package com.shiroha.mmdskin.client.model;

import com.shiroha.mmdskin.bridge.runtime.NativeAnimationPort;
import com.shiroha.mmdskin.bridge.runtime.NativeModelLoadPort;
import com.shiroha.mmdskin.bridge.runtime.NativeModelMatrixPort;
import com.shiroha.mmdskin.bridge.runtime.NativeModelPort;
import com.shiroha.mmdskin.config.ModelConfigData;
import com.shiroha.mmdskin.config.UIConstants;
import org.junit.jupiter.api.Test;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MmdModelInstanceConfigTest {
    @Test
    void shouldApplyEyeTrackingAngleAndHiddenMaterialsOnInitAndSkipRedundantCalls() {
        RecordingNativeModelPort port = new RecordingNativeModelPort(5);
        MmdModelInstance instance = createInstance(port);

        assertEquals(1, port.eyeTrackingCalls.size());
        assertTrue(port.eyeTrackingCalls.getFirst());
        assertEquals(1, port.eyeMaxAngleCalls.size());
        assertEquals(ModelConfigData.DEFAULT_EYE_MAX_ANGLE, port.eyeMaxAngleCalls.getFirst(), 1e-6F);
        assertTrue(port.materialVisibleCalls.isEmpty());

        ModelConfigData config = new ModelConfigData();
        config.eyeTrackingEnabled = false;
        config.eyeMaxAngle = 0.45F;
        config.hiddenMaterials = Set.of(1, 3, 99, -2);
        instance.applyModelConfig(config);

        assertEquals(List.of(true, false), port.eyeTrackingCalls);
        assertEquals(2, port.eyeMaxAngleCalls.size());
        assertEquals(0.45F, port.eyeMaxAngleCalls.getLast(), 1e-6F);
        assertEquals(Map.of(1, false, 3, false), port.materialStates);
        assertEquals(2, port.materialVisibleCalls.size());

        // 相同配置再次下发不应触发重复 JNI 调用
        instance.applyModelConfig(config);
        assertEquals(2, port.eyeTrackingCalls.size());
        assertEquals(2, port.eyeMaxAngleCalls.size());
        assertEquals(2, port.materialVisibleCalls.size());

        // 移除隐藏项 1、新增隐藏项 2 时仅做差量下发
        ModelConfigData updated = config.copy();
        updated.hiddenMaterials = Set.of(2, 3);
        instance.applyModelConfig(updated);

        assertEquals(Map.of(1, true, 2, false, 3, false), port.materialStates);
        assertEquals(4, port.materialVisibleCalls.size());

        // null 配置回退默认并恢复所有被隐藏材质
        instance.applyModelConfig(null);
        assertFalse(port.eyeTrackingCalls.get(1));
        assertTrue(port.eyeTrackingCalls.getLast());
        assertEquals(ModelConfigData.DEFAULT_EYE_MAX_ANGLE, port.eyeMaxAngleCalls.getLast(), 1e-6F);
        assertEquals(Map.of(1, true, 2, true, 3, true), port.materialStates);
    }

    @Test
    void shouldIgnoreHiddenMaterialWritesWhenMaterialCountIsZero() {
        RecordingNativeModelPort port = new RecordingNativeModelPort(0);
        MmdModelInstance instance = createInstance(port);

        ModelConfigData config = new ModelConfigData();
        config.hiddenMaterials = Set.of(0, 1);
        instance.applyModelConfig(config);

        assertTrue(port.materialVisibleCalls.isEmpty());
    }

    @Test
    void shouldRetryHiddenMaterialsWhenMaterialCountBecomesReady() {
        RecordingNativeModelPort port = new RecordingNativeModelPort(0);
        MmdModelInstance instance = createInstance(port);

        ModelConfigData config = new ModelConfigData();
        config.hiddenMaterials = Set.of(0, 2);
        instance.applyModelConfig(config);
        assertTrue(port.materialVisibleCalls.isEmpty(), "材质数未就绪时不能下发显隐");

        // 原生模型材质数就绪后，使用完全相同的配置再次调用必须自动重试补应用
        port.materialCount = 4;
        instance.applyModelConfig(config);
        assertEquals(Map.of(0, false, 2, false), port.materialStates);
        assertEquals(2, port.materialVisibleCalls.size());

        // 成功应用后再次调用相同配置不应重复下发
        instance.applyModelConfig(config);
        assertEquals(2, port.materialVisibleCalls.size());

        // 若中途材质数再次不可用，保留上次已成功应用的集合，待恢复后按差量补应用
        port.materialCount = 0;
        ModelConfigData updated = config.copy();
        updated.hiddenMaterials = Set.of(2, 3);
        instance.applyModelConfig(updated);
        assertEquals(2, port.materialVisibleCalls.size());

        port.materialCount = 4;
        instance.applyModelConfig(updated);
        assertEquals(Map.of(0, true, 2, false, 3, false), port.materialStates);
        assertEquals(4, port.materialVisibleCalls.size());
    }

    private static MmdModelInstance createInstance(RecordingNativeModelPort port) {
        ModelKey key = new ModelKey(UIConstants.DEFAULT_MODEL_NAME, "entity-1", ModelKey.Usage.ENTITY);
        ModelSource source = new ModelSource(
                UIConstants.DEFAULT_MODEL_NAME,
                "model.pmx",
                "dir",
                NativeModelLoadPort.Format.PMX);
        return new MmdModelInstance(key, source, 42L, new NoopLoadPort(), new NoopAnimationPort(), port, new NoopMatrixPort());
    }

    private static final class RecordingNativeModelPort implements NativeModelPort {
        private int materialCount;
        private final List<Boolean> eyeTrackingCalls = new ArrayList<>();
        private final List<Float> eyeMaxAngleCalls = new ArrayList<>();
        private final List<String> materialVisibleCalls = new ArrayList<>();
        private final Map<Integer, Boolean> materialStates = new HashMap<>();

        private RecordingNativeModelPort(int materialCount) {
            this.materialCount = materialCount;
        }

        @Override
        public boolean setLayerBoneMask(long modelHandle, int layer, String rootBoneName) {
            return false;
        }

        @Override
        public boolean setLayerBoneExclude(long modelHandle, int layer, String rootBoneName) {
            return false;
        }

        @Override
        public long getModelMemoryUsage(long modelHandle) {
            return 0L;
        }

        @Override
        public void setFirstPersonMode(long modelHandle, boolean enabled) {
        }

        @Override
        public void getEyeBonePosition(long modelHandle, float[] output) {
        }

        @Override
        public void setEyeTrackingEnabled(long modelHandle, boolean enabled) {
            eyeTrackingCalls.add(enabled);
        }

        @Override
        public void setEyeMaxAngle(long modelHandle, float maxAngle) {
            eyeMaxAngleCalls.add(maxAngle);
        }

        @Override
        public void setAutoBlinkEnabled(long modelHandle, boolean enabled) {
        }

        @Override
        public int getMaterialCount(long modelHandle) {
            return materialCount;
        }

        @Override
        public void setMaterialVisible(long modelHandle, int materialIndex, boolean visible) {
            materialVisibleCalls.add(materialIndex + ":" + visible);
            materialStates.put(materialIndex, visible);
        }

        @Override
        public void setAllMaterialsVisible(long modelHandle, boolean visible) {
        }

        @Override
        public void deleteModel(long modelHandle) {
        }
    }

    private static final class NoopLoadPort implements NativeModelLoadPort {
        @Override
        public long loadModel(String modelFile, String modelDirectory, Format format, int animationLayers) {
            return 0L;
        }

        @Override
        public boolean isVrm(long modelHandle) {
            return false;
        }

        @Override
        public void updateModel(long modelHandle, float deltaSeconds) {
        }

        @Override
        public void resetPhysics(long modelHandle) {
        }

        @Override
        public void setPhysicsEnabled(long modelHandle, boolean enabled) {
        }

        @Override
        public void setModelPositionAndYaw(long modelHandle, float x, float y, float z, float yawRadians) {
        }
    }

    private static final class NoopAnimationPort implements NativeAnimationPort {
        @Override
        public long loadAnimation(long modelHandle, String path) {
            return 0L;
        }

        @Override
        public void deleteAnimation(long animationHandle) {
        }

        @Override
        public void changeAnimation(long modelHandle, long animationHandle, int layer) {
        }

        @Override
        public void transitionAnimation(long modelHandle, int layer, long animationHandle, float transitionSeconds) {
        }

        @Override
        public void setLayerLoop(long modelHandle, int layer, boolean loop) {
        }

        @Override
        public boolean isLayerAnimationFinished(long modelHandle, int layer) {
            return false;
        }

        @Override
        public void seekLayer(long modelHandle, int layer, float frame) {
        }
    }

    private static final class NoopMatrixPort implements NativeModelMatrixPort {
        @Override
        public boolean copyHandMatrix(long modelHandle, Hand hand, ByteBuffer destination) {
            return false;
        }
    }
}
