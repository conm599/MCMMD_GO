// 负责定义单次帧推进所需的最小模型 Interface。
package com.shiroha.mmdskin.client.frame;

@FunctionalInterface
public interface FrameUpdateTarget {
    void update(MmdRenderSnapshot snapshot, float deltaSeconds);

    /** 动画 LOD 错峰种子（默认对象哈希，模型实例覆写为稳定 modelInstanceId）。 */
    default long lodStaggerSeed() {
        return System.identityHashCode(this);
    }
}

