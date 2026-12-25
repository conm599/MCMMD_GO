// 负责提供模型 GPU 资源与动态顶点上传的只读计数。
package com.shiroha.mmdskin.client.metrics;

public interface ModelGpuMetricsPort {
    long estimatedModelGpuBytes();

    long uploadedVertexBytes();

    long uploadCount();

    default int lastFrameGpuSkinningDraws() { return 0; }

    default int lastFrameCpuSkinningDraws() { return 0; }

    default int lastFrameIrisRustDraws() { return 0; }

    default int lastFrameIrisJavaDraws() { return 0; }
}
