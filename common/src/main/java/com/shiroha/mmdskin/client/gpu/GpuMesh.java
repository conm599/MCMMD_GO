// 负责单个 MMD 模型的 GPU 网格缓冲、拓扑重建、CPU 顶点上传与骨骼调色板打包。
package com.shiroha.mmdskin.client.gpu;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.commands.CommandEncoder;
import com.mojang.renderpearl.api.pipeline.IndexType;
import com.shiroha.mmdskin.bridge.render.NativeDrawCommand;
import com.shiroha.mmdskin.bridge.render.NativeRenderDataPort;
import com.shiroha.mmdskin.client.draw.MmdDrawRequest;
import com.shiroha.mmdskin.client.texture.TextureKey;
import com.shiroha.mmdskin.client.texture.TextureRepository;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Optional;
import java.util.function.IntFunction;
import java.util.function.LongConsumer;

final class GpuMesh implements AutoCloseable {
    /** 单个 draw command 的骨骼调色板槽位大小：48 个 mat4。 */
    static final int BONE_SLOT_BYTES = MmdRenderPipelines.MAX_PALETTE_BONES * 16 * Float.BYTES;

    final long meshId;
    private final IntFunction<ByteBuffer> sharedVertexUploadStaging;
    private final LongConsumer vertexUploadRecorder;
    private final OutlineIndexBuilder.Lazy lazyOutlineIndices = new OutlineIndexBuilder.Lazy();
    GpuBuffer vertexBuffer;
    GpuBuffer indexBuffer;
    GpuBuffer outlineIndexBuffer;
    GpuBuffer boneBuffer;
    IndexType indexType;
    NativeRenderDataPort.IndexType nativeIndexType;
    ByteBuffer indexStaging;
    ByteBuffer vertexStaging;
    private ByteBuffer commandStaging;
    private ByteBuffer paletteStaging;
    private ByteBuffer boneUploadStaging;
    List<NativeDrawCommand> commands = List.of();
    List<Optional<TextureKey>> commandTextureKeys = List.of();
    private BoneSlotPlan boneSlotPlan = BoneSlotPlan.EMPTY;
    int[] commandBoneSlots = new int[0];
    private int boneBufferSlots;
    private int vertexBytes;
    private int indexBytes;
    int indexCount;
    private int drawCount;
    private long uploadedRevision = -1L;
    long latestVertexRevision = -1L;
    private int latestVertexBytes = 0;
    private long latestModelHandle = -1L;
    long commandRevision = -1L;
    private long paletteRevision = -1L;
    boolean gpuSkinning;
    private int vertexStride;
    private int paletteEntryCount;

    GpuMesh(long meshId,
            IntFunction<ByteBuffer> sharedVertexUploadStaging,
            LongConsumer vertexUploadRecorder) {
        this.meshId = meshId;
        this.sharedVertexUploadStaging = java.util.Objects.requireNonNull(
                sharedVertexUploadStaging, "sharedVertexUploadStaging");
        this.vertexUploadRecorder = java.util.Objects.requireNonNull(
                vertexUploadRecorder, "vertexUploadRecorder");
    }

    void prepare(NativeRenderDataPort nativeData, TextureRepository textures,
                 CommandEncoder encoder, MmdDrawRequest request,
                 NativeRenderDataPort.MeshDescription description,
                 boolean deferCpuVertices) {
        if (!matches(description)) {
            rebuildTopology(nativeData, encoder, request.model().nativeHandle(), description);
        }
        latestVertexRevision = description.vertexRevision();
        latestVertexBytes = description.vertexBufferBytes();
        latestModelHandle = request.model().nativeHandle();
        if (!deferCpuVertices) {
            ensureCpuVerticesUploaded(nativeData, encoder);
        }
        if (commandRevision != description.materialRevision()
                || commands.size() != description.drawCommandCount()) {
            int commandBytes = Math.multiplyExact(description.drawCommandCount(), NativeDrawCommand.BYTES);
            commandStaging.clear().limit(commandBytes);
            requireWritten("copyDrawCommands",
                    nativeData.copyDrawCommands(request.model().nativeHandle(), commandStaging), commandBytes);
            ArrayList<NativeDrawCommand> decoded = new ArrayList<>(description.drawCommandCount());
            ArrayList<Optional<TextureKey>> resolvedKeys = new ArrayList<>(description.drawCommandCount());
            long nativeHandle = request.model().nativeHandle();
            for (int index = 0; index < description.drawCommandCount(); index++) {
                NativeDrawCommand cmd = NativeDrawCommand.read(commandStaging, index);
                decoded.add(cmd);
                if (textures != null && cmd.textureIndex() >= 0) {
                    resolvedKeys.add(textures.resolveKey(nativeHandle, cmd.textureIndex()));
                } else {
                    resolvedKeys.add(Optional.empty());
                }
            }
            List<NativeDrawCommand> previousCommands = commands;
            // 动态切换材质显隐可能让合批组重排但保持缓冲总尺寸不变，此时必须比对 draw 布局强制重建 GPU 拓扑。
            if (description.gpuSkinningActive()
                    && commandRevision != -1L
                    && commandsTopologyChanged(previousCommands, decoded)) {
                rebuildTopology(nativeData, encoder, nativeHandle, description);
                latestVertexRevision = description.vertexRevision();
                latestVertexBytes = description.vertexBufferBytes();
                latestModelHandle = nativeHandle;
                if (!deferCpuVertices) {
                    ensureCpuVerticesUploaded(nativeData, encoder);
                }
            }
            commands = List.copyOf(decoded);
            commandTextureKeys = List.copyOf(resolvedKeys);
            if (description.gpuSkinningActive()) {
                boneSlotPlan = buildBoneSlotPlan(commands, description.paletteBufferBytes(), BONE_SLOT_BYTES);
                commandBoneSlots = boneSlotPlan.commandSlots();
                ensureBoneBufferCapacity(nativeHandle, Math.max(boneSlotPlan.uniqueSlotCount(), 1));
            } else {
                boneSlotPlan = BoneSlotPlan.EMPTY;
                commandBoneSlots = new int[0];
            }
            commandRevision = description.materialRevision();
            // draw command 的 palette 区间可能随材质变化，必须重新写骨骼槽位。
            paletteRevision = -1L;
        }
        if (description.gpuSkinningActive() && paletteRevision != description.poseRevision()) {
            int paletteBytes = description.paletteBufferBytes();
            paletteStaging.clear().limit(paletteBytes);
            requireWritten("copyBonePaletteMatrices",
                    nativeData.copyBonePaletteMatrices(request.model().nativeHandle(), paletteStaging),
                    paletteBytes);
            paletteRevision = description.poseRevision();
            uploadBonePalette(encoder, paletteBytes);
        }
    }

    private void ensureBoneBufferCapacity(long modelHandle, int requiredSlots) {
        if (boneBuffer != null && !boneBuffer.isClosed() && boneBufferSlots >= requiredSlots) {
            return;
        }
        if (boneBuffer != null) {
            boneBuffer.close();
        }
        boneBufferSlots = requiredSlots;
        boneBuffer = RenderSystem.getDevice().createBuffer(
                () -> "MMD bone palette " + modelHandle,
                GpuBuffer.USAGE_UNIFORM | GpuBuffer.USAGE_COPY_DST,
                Math.multiplyExact((long) requiredSlots, BONE_SLOT_BYTES));
    }

    void ensureCpuVerticesUploaded(NativeRenderDataPort nativeData, CommandEncoder encoder) {
        if (latestModelHandle <= 0L || uploadedRevision == latestVertexRevision) {
            return;
        }
        int bytes = latestVertexBytes;
        ByteBuffer staging;
        if (gpuSkinning) {
            staging = sharedVertexUploadStaging.apply(bytes);
        } else {
            if (vertexStaging == null || vertexStaging.capacity() < bytes) {
                vertexStaging = direct(bytes);
            }
            staging = vertexStaging;
        }
        staging.clear().limit(bytes);
        requireWritten("copyFrameVertices",
                nativeData.copyFrameVertices(latestModelHandle, staging),
                bytes);
        staging.position(0);
        staging.limit(bytes);
        encoder.writeToBuffer(vertexBuffer.slice(), staging);
        vertexUploadRecorder.accept(bytes);
        uploadedRevision = latestVertexRevision;
    }

    /**
     * 将本模型所有材质的骨骼调色板连续打包进 boneUploadStaging，每模型每姿态修订仅提交 1 次
     * {@code encoder.writeToBuffer(...)}，消除逐材质细碎上传。
     */
    private void uploadBonePalette(CommandEncoder encoder, int paletteBytes) {
        if (boneBuffer == null || commands.isEmpty() || paletteStaging == null || boneSlotPlan.uniqueSlotCount() <= 0) {
            return;
        }
        BonePaletteBatchSpan span = packUniqueBonePalettes(
                paletteStaging, paletteBytes, boneSlotPlan, BONE_SLOT_BYTES, boneUploadStaging);
        if (span.totalBytes() <= 0) {
            return;
        }
        if (!span.packed()) {
            int previous = boneUploadStaging == null ? 0 : boneUploadStaging.capacity();
            boneUploadStaging = direct(Math.max(span.totalBytes(), previous * 2));
            span = packUniqueBonePalettes(
                    paletteStaging, paletteBytes, boneSlotPlan, BONE_SLOT_BYTES, boneUploadStaging);
            if (!span.packed()) {
                return;
            }
        }
        encoder.writeToBuffer(
                boneBuffer.slice((long) span.firstSlot() * BONE_SLOT_BYTES, span.totalBytes()),
                boneUploadStaging);
    }

    GpuBuffer ensureOutlineIndexBuffer(long modelHandle) {
        if (outlineIndexBuffer != null && !outlineIndexBuffer.isClosed()) {
            return outlineIndexBuffer;
        }
        ByteBuffer outlineIndices = lazyOutlineIndices.take();
        if (outlineIndices == null) {
            return null;
        }
        outlineIndexBuffer = RenderSystem.getDevice().createBuffer(
                () -> "MMD outline indices " + modelHandle,
                GpuBuffer.USAGE_INDEX | GpuBuffer.USAGE_COPY_DST, outlineIndices);
        // GPU 蒙皮不走 Iris Java 回退，描边索引上传完成后立即释放源索引引用。
        if (gpuSkinning) {
            lazyOutlineIndices.clear();
        }
        return outlineIndexBuffer;
    }

    private boolean matches(NativeRenderDataPort.MeshDescription description) {
        return vertexBuffer != null && indexBuffer != null
                && vertexBytes == description.vertexBufferBytes()
                && indexBytes == description.indexBufferBytes()
                && indexCount == description.indexCount()
                && drawCount == description.drawCommandCount()
                && gpuSkinning == description.gpuSkinningActive()
                && vertexStride == description.vertexStride()
                && paletteEntryCount == description.paletteEntryCount()
                && indexType == toGpuIndexType(description.indexType());
    }

    private void rebuildTopology(NativeRenderDataPort nativeData, CommandEncoder encoder,
                                 long modelHandle, NativeRenderDataPort.MeshDescription description) {
        closeBuffers();
        vertexBytes = description.vertexBufferBytes();
        indexBytes = description.indexBufferBytes();
        indexCount = description.indexCount();
        drawCount = description.drawCommandCount();
        gpuSkinning = description.gpuSkinningActive();
        vertexStride = description.vertexStride();
        paletteEntryCount = description.paletteEntryCount();
        indexType = toGpuIndexType(description.indexType());
        nativeIndexType = description.indexType();
        ByteBuffer indices = direct(description.indexBufferBytes());
        requireWritten("copyIndices", nativeData.copyIndices(modelHandle, indices),
                description.indexBufferBytes());
        indices.clear().limit(description.indexBufferBytes());
        indexBuffer = RenderSystem.getDevice().createBuffer(
                () -> "MMD static indices " + modelHandle,
                GpuBuffer.USAGE_INDEX | GpuBuffer.USAGE_COPY_DST, indices);
        lazyOutlineIndices.reset(indices, description.indexCount(), description.indexType());
        // GPU 蒙皮不走 Iris Java 回退，无需在 GpuMesh 上重复保留 indexStaging。
        indexStaging = gpuSkinning ? null : indices;
        vertexBuffer = RenderSystem.getDevice().createBuffer(
                () -> "MMD dynamic vertices " + modelHandle,
                GpuBuffer.USAGE_VERTEX | GpuBuffer.USAGE_COPY_DST, description.vertexBufferBytes());
        // GPU 蒙皮路径不上传 CPU 顶点，避免常驻持有大块堆外 DirectByteBuffer；回退时按需分配。
        vertexStaging = gpuSkinning ? null : direct(description.vertexBufferBytes());
        commandStaging = direct(Math.multiplyExact(description.drawCommandCount(), NativeDrawCommand.BYTES));
        paletteStaging = direct(description.paletteBufferBytes());
        boneSlotPlan = BoneSlotPlan.EMPTY;
        commandBoneSlots = new int[0];
        boneBufferSlots = 0;
        uploadedRevision = -1L;
        latestVertexRevision = -1L;
        commandRevision = -1L;
        paletteRevision = -1L;
        commands = List.of();
        commandTextureKeys = List.of();
    }

    private static ByteBuffer direct(int bytes) {
        return ByteBuffer.allocateDirect(bytes).order(ByteOrder.LITTLE_ENDIAN);
    }

    private static IndexType toGpuIndexType(NativeRenderDataPort.IndexType type) {
        return type == NativeRenderDataPort.IndexType.SHORT
                ? IndexType.SHORT : IndexType.INT;
    }

    private static void requireWritten(String operation, int actual, int expected) {
        if (actual != expected) {
            throw new IllegalStateException(operation + " wrote " + actual + " bytes, expected " + expected);
        }
    }

    private void closeBuffers() {
        lazyOutlineIndices.clear();
        if (vertexBuffer != null) {
            vertexBuffer.close();
            vertexBuffer = null;
        }
        if (indexBuffer != null) {
            indexBuffer.close();
            indexBuffer = null;
        }
        if (outlineIndexBuffer != null) {
            outlineIndexBuffer.close();
            outlineIndexBuffer = null;
        }
        if (boneBuffer != null) {
            boneBuffer.close();
            boneBuffer = null;
        }
        vertexStaging = null;
        indexStaging = null;
    }

    long estimatedGpuBytes() {
        long bytes = vertexBuffer == null ? 0L : vertexBytes;
        if (indexBuffer != null) {
            bytes = Math.addExact(bytes, indexBytes);
        }
        if (outlineIndexBuffer != null) {
            bytes = Math.addExact(bytes, indexBytes);
        }
        if (boneBuffer != null) {
            bytes = Math.addExact(bytes, Math.multiplyExact((long) boneBufferSlots, BONE_SLOT_BYTES));
        }
        return bytes;
    }

    @Override
    public void close() {
        closeBuffers();
        vertexStaging = null;
        indexStaging = null;
        nativeIndexType = null;
        commandStaging = null;
        paletteStaging = null;
        boneUploadStaging = null;
        boneSlotPlan = BoneSlotPlan.EMPTY;
        commandBoneSlots = new int[0];
        boneBufferSlots = 0;
        commands = List.of();
        commandTextureKeys = List.of();
    }

    static boolean commandsTopologyChanged(List<NativeDrawCommand> previous, List<NativeDrawCommand> current) {
        if (previous.size() != current.size()) {
            return true;
        }
        for (int i = 0; i < current.size(); i++) {
            NativeDrawCommand a = previous.get(i);
            NativeDrawCommand b = current.get(i);
            if (a.materialId() != b.materialId()
                    || a.firstIndex() != b.firstIndex()
                    || a.indexCount() != b.indexCount()
                    || a.paletteOffset() != b.paletteOffset()
                    || a.paletteCount() != b.paletteCount()) {
                return true;
            }
        }
        return false;
    }

    static BoneSlotPlan buildBoneSlotPlan(List<NativeDrawCommand> commands, int paletteBytes, int boneSlotBytes) {
        if (commands == null || commands.isEmpty() || paletteBytes <= 0 || boneSlotBytes <= 0) {
            return BoneSlotPlan.EMPTY;
        }
        int matrixBytes = 16 * Float.BYTES;
        int[] commandSlots = new int[commands.size()];
        Arrays.fill(commandSlots, -1);
        HashMap<Long, Integer> uniqueSlotByRange = new HashMap<>();
        int[] slotOffsets = new int[commands.size()];
        int[] slotCounts = new int[commands.size()];
        int uniqueCount = 0;
        for (int index = 0; index < commands.size(); index++) {
            NativeDrawCommand command = commands.get(index);
            int offset = command.paletteOffset();
            int count = command.paletteCount();
            if (count <= 0 || offset < 0) {
                continue;
            }
            long srcOffsetLong = (long) offset * matrixBytes;
            long payloadBytesLong = (long) count * matrixBytes;
            if (payloadBytesLong > boneSlotBytes || srcOffsetLong + payloadBytesLong > paletteBytes) {
                continue;
            }
            long rangeKey = ((long) offset << 32) | (count & 0xFFFFFFFFL);
            Integer existing = uniqueSlotByRange.get(rangeKey);
            if (existing != null) {
                commandSlots[index] = existing;
            } else {
                int slot = uniqueCount++;
                uniqueSlotByRange.put(rangeKey, slot);
                slotOffsets[slot] = offset;
                slotCounts[slot] = count;
                commandSlots[index] = slot;
            }
        }
        if (uniqueCount == 0) {
            return BoneSlotPlan.EMPTY;
        }
        return new BoneSlotPlan(
                commandSlots,
                Arrays.copyOf(slotOffsets, uniqueCount),
                Arrays.copyOf(slotCounts, uniqueCount),
                uniqueCount);
    }

    static BonePaletteBatchSpan packUniqueBonePalettes(ByteBuffer paletteStaging, int paletteBytes,
                                                       BoneSlotPlan plan, int boneSlotBytes,
                                                       ByteBuffer target) {
        if (paletteStaging == null || plan == null || plan.uniqueSlotCount() <= 0 || boneSlotBytes <= 0 || paletteBytes <= 0) {
            return BonePaletteBatchSpan.EMPTY;
        }
        int matrixBytes = 16 * Float.BYTES;
        int totalBytes = Math.multiplyExact(plan.uniqueSlotCount(), boneSlotBytes);
        if (target == null || target.capacity() < totalBytes) {
            return new BonePaletteBatchSpan(0, totalBytes, false);
        }
        ByteBuffer src = paletteStaging.duplicate().order(ByteOrder.LITTLE_ENDIAN);
        target.clear();
        target.limit(totalBytes);
        for (int slot = 0; slot < plan.uniqueSlotCount(); slot++) {
            int srcOffset = plan.slotOffsets()[slot] * matrixBytes;
            int payloadBytes = plan.slotCounts()[slot] * matrixBytes;
            int dstOffset = slot * boneSlotBytes;
            src.clear();
            src.position(srcOffset);
            src.limit(srcOffset + payloadBytes);
            target.position(dstOffset);
            target.put(src);
        }
        target.position(0);
        target.limit(totalBytes);
        return new BonePaletteBatchSpan(0, totalBytes, true);
    }

    static BonePaletteBatchSpan packBonePaletteBatch(ByteBuffer paletteStaging, int paletteBytes,
                                                     List<NativeDrawCommand> commands, int boneSlotBytes,
                                                     ByteBuffer target) {
        if (paletteStaging == null || commands.isEmpty() || boneSlotBytes <= 0 || paletteBytes <= 0) {
            return BonePaletteBatchSpan.EMPTY;
        }
        int matrixBytes = 16 * Float.BYTES;
        int firstSlot = -1;
        int lastSlot = -1;
        for (int index = 0; index < commands.size(); index++) {
            NativeDrawCommand command = commands.get(index);
            int offset = command.paletteOffset();
            int count = command.paletteCount();
            if (count <= 0 || offset < 0) {
                continue;
            }
            long srcOffsetLong = (long) offset * matrixBytes;
            long payloadBytesLong = (long) count * matrixBytes;
            if (payloadBytesLong > boneSlotBytes || srcOffsetLong + payloadBytesLong > paletteBytes) {
                continue;
            }
            if (firstSlot < 0) {
                firstSlot = index;
            }
            lastSlot = index;
        }
        if (firstSlot < 0) {
            return BonePaletteBatchSpan.EMPTY;
        }
        int spanSlots = lastSlot - firstSlot + 1;
        int totalBytes = Math.multiplyExact(spanSlots, boneSlotBytes);
        if (target == null || target.capacity() < totalBytes) {
            return new BonePaletteBatchSpan(firstSlot, totalBytes, false);
        }
        ByteBuffer src = paletteStaging.duplicate().order(ByteOrder.LITTLE_ENDIAN);
        target.clear();
        target.limit(totalBytes);
        for (int index = firstSlot; index <= lastSlot; index++) {
            NativeDrawCommand command = commands.get(index);
            int offset = command.paletteOffset();
            int count = command.paletteCount();
            if (count <= 0 || offset < 0) {
                continue;
            }
            long srcOffsetLong = (long) offset * matrixBytes;
            long payloadBytesLong = (long) count * matrixBytes;
            if (payloadBytesLong > boneSlotBytes || srcOffsetLong + payloadBytesLong > paletteBytes) {
                continue;
            }
            int srcOffset = (int) srcOffsetLong;
            int payloadBytes = (int) payloadBytesLong;
            int dstOffset = (index - firstSlot) * boneSlotBytes;
            src.clear();
            src.position(srcOffset);
            src.limit(srcOffset + payloadBytes);
            target.position(dstOffset);
            target.put(src);
        }
        target.position(0);
        target.limit(totalBytes);
        return new BonePaletteBatchSpan(firstSlot, totalBytes, true);
    }

    record BoneSlotPlan(int[] commandSlots, int[] slotOffsets, int[] slotCounts, int uniqueSlotCount) {
        static final BoneSlotPlan EMPTY = new BoneSlotPlan(new int[0], new int[0], new int[0], 0);
    }

    record BonePaletteBatchSpan(int firstSlot, int totalBytes, boolean packed) {
        static final BonePaletteBatchSpan EMPTY = new BonePaletteBatchSpan(0, 0, false);
    }
}
