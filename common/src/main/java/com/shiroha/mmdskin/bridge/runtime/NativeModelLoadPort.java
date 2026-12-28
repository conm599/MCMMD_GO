// 负责定义模型解析与基础帧更新的 native Interface。
package com.shiroha.mmdskin.bridge.runtime;

public interface NativeModelLoadPort {
    long loadModel(String modelFile, String modelDirectory, Format format, int animationLayers);

    boolean isVrm(long modelHandle);

    void updateModel(long modelHandle, float deltaSeconds);

    default void updateModelPrePhysics(long modelHandle, float deltaSeconds) {
        updateModel(modelHandle, deltaSeconds);
    }

    default void updateModelsPostPhysicsBatch(long[] modelHandles, float[] deltaSeconds) {
        // 默认实现供测试 fake 与单步回退路径使用：PrePhysics 已完成整步更新时无需二次推进。
    }

    void resetPhysics(long modelHandle);

    void setPhysicsEnabled(long modelHandle, boolean enabled);

    void setModelPositionAndYaw(long modelHandle, float x, float y, float z, float yawRadians);

    enum Format {
        PMX,
        PMD,
        VRM
    }
}

