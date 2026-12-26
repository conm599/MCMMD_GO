// 负责生成使用正常背面剔除绘制 Toon 描边的反向 winding 索引。
package com.shiroha.mmdskin.client.gpu;

import com.shiroha.mmdskin.bridge.render.NativeRenderDataPort;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

public final class OutlineIndexBuilder {
    private OutlineIndexBuilder() {
    }

    public static ByteBuffer reverseTriangles(ByteBuffer source, int indexCount,
                                              NativeRenderDataPort.IndexType indexType) {
        if (indexCount < 0 || indexCount % 3 != 0) {
            throw new IllegalArgumentException("triangle index count must be non-negative and divisible by three");
        }
        int bytes = Math.multiplyExact(indexCount, indexType.bytes());
        if (source == null || source.capacity() < bytes) {
            throw new IllegalArgumentException("source index buffer is too small");
        }
        ByteBuffer input = source.duplicate().order(ByteOrder.LITTLE_ENDIAN);
        ByteBuffer output = ByteBuffer.allocateDirect(bytes).order(ByteOrder.LITTLE_ENDIAN);
        for (int index = 0; index < indexCount; index += 3) {
            copyIndex(input, output, index, index, indexType);
            copyIndex(input, output, index + 2, index + 1, indexType);
            copyIndex(input, output, index + 1, index + 2, indexType);
        }
        output.clear();
        return output;
    }

    /**
     * 按需惰性构建反向 winding 描边索引缓冲。
     * 未调用 {@link #get()} 或 {@link #take()}（例如未开启描边或处于光影/GUI 上下文）前零内存分配。
     */
    public static final class Lazy {
        private ByteBuffer source;
        private int indexCount;
        private NativeRenderDataPort.IndexType indexType;
        private ByteBuffer built;
        private int buildCount;

        public void reset(ByteBuffer source, int indexCount, NativeRenderDataPort.IndexType indexType) {
            this.source = source;
            this.indexCount = indexCount;
            this.indexType = indexType;
            this.built = null;
        }

        public ByteBuffer get() {
            if (built == null && source != null && indexType != null && indexCount > 0) {
                built = reverseTriangles(source, indexCount, indexType);
                buildCount++;
            }
            return built;
        }

        /** 取出并释放对 CPU 临时缓冲的引用（供上传 GPU 后立刻回收）。 */
        public ByteBuffer take() {
            ByteBuffer buffer = get();
            built = null;
            return buffer;
        }

        public boolean isBuilt() {
            return built != null;
        }

        public int buildCount() {
            return buildCount;
        }

        public void clear() {
            source = null;
            indexCount = 0;
            indexType = null;
            built = null;
        }
    }

    private static void copyIndex(ByteBuffer source, ByteBuffer target, int sourceIndex,
                                  int targetIndex, NativeRenderDataPort.IndexType type) {
        int sourceOffset = sourceIndex * type.bytes();
        int targetOffset = targetIndex * type.bytes();
        if (type == NativeRenderDataPort.IndexType.SHORT) {
            target.putShort(targetOffset, source.getShort(sourceOffset));
        } else {
            target.putInt(targetOffset, source.getInt(sourceOffset));
        }
    }
}
