// 负责验证材质管线分类、绘制排序、骨骼调色板合批以及 Iris 批签名稳定性。
package com.shiroha.mmdskin.client.gpu;

import com.shiroha.mmdskin.bridge.render.NativeDrawCommand;
import com.shiroha.mmdskin.client.draw.PipelineVariant;
import org.junit.jupiter.api.Test;

import java.lang.reflect.RecordComponent;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MmdGpuDrawDeviceTest {
    @Test
    void shouldKeepOpaqueMaterialInDepthWritingPipeline() {
        NativeDrawCommand opaque = command(NativeDrawCommand.FLAG_VISIBLE);

        assertFalse(MmdGpuDrawDevice.requiresTransparentPipeline(false, opaque));
    }

    @Test
    void shouldUseTransparentPipelineOnlyForExplicitVisibilityOrMaterialAlpha() {
        NativeDrawCommand transparent = command(
                NativeDrawCommand.FLAG_VISIBLE | NativeDrawCommand.FLAG_TRANSPARENT);

        assertTrue(MmdGpuDrawDevice.requiresTransparentPipeline(false, transparent));
        assertTrue(MmdGpuDrawDevice.requiresTransparentPipeline(true, command(NativeDrawCommand.FLAG_VISIBLE)));
    }

    @Test
    void shouldRespectMaterialDoubleSidedFlagForSingleAndDoubleSidedMaterials() {
        NativeDrawCommand singleSided = command(NativeDrawCommand.FLAG_VISIBLE);
        NativeDrawCommand doubleSided = command(
                NativeDrawCommand.FLAG_VISIBLE | NativeDrawCommand.FLAG_DOUBLE_SIDED);

        assertEquals(PipelineVariant.TOON,
                MmdGpuDrawDevice.selectMainPipeline(PipelineVariant.TOON, singleSided, false));
        assertEquals(PipelineVariant.TOON_DOUBLE_SIDED,
                MmdGpuDrawDevice.selectMainPipeline(PipelineVariant.TOON, doubleSided, false));
        assertEquals(PipelineVariant.OPAQUE,
                MmdGpuDrawDevice.selectMainPipeline(PipelineVariant.OPAQUE, singleSided, false));
        assertEquals(PipelineVariant.OPAQUE_DOUBLE_SIDED,
                MmdGpuDrawDevice.selectMainPipeline(PipelineVariant.OPAQUE, doubleSided, false));
    }

    @Test
    void shouldGroupOpaqueDrawsByRenderStateWithoutReorderingTransparentDraws() {
        List<MmdGpuDrawDevice.DrawOrderKey> draws = new ArrayList<>(List.of(
                new MmdGpuDrawDevice.DrawOrderKey(false, 1.0, false, PipelineVariant.TOON, true, 2L, 20L, 0L),
                new MmdGpuDrawDevice.DrawOrderKey(false, 1.0, true, PipelineVariant.TOON_OUTLINE, true, 2L, 20L, 1L),
                new MmdGpuDrawDevice.DrawOrderKey(true, 10.0, false, PipelineVariant.TOON_TRANSLUCENT, false, 1L, 10L, 2L),
                new MmdGpuDrawDevice.DrawOrderKey(true, 10.0, true, PipelineVariant.TOON_OUTLINE, false, 1L, 10L, 3L),
                new MmdGpuDrawDevice.DrawOrderKey(false, 9.0, false, PipelineVariant.TOON, true, 2L, 10L, 4L),
                new MmdGpuDrawDevice.DrawOrderKey(false, 9.0, true, PipelineVariant.TOON_OUTLINE, true, 2L, 10L, 5L),
                new MmdGpuDrawDevice.DrawOrderKey(false, 4.0, false, PipelineVariant.TOON, false, 1L, 30L, 6L),
                new MmdGpuDrawDevice.DrawOrderKey(false, 4.0, false, PipelineVariant.TOON, true, 1L, 10L, 7L),
                new MmdGpuDrawDevice.DrawOrderKey(false, 4.0, false, PipelineVariant.TOON, true, 2L, 20L, 8L),
                new MmdGpuDrawDevice.DrawOrderKey(false, 4.0, false, PipelineVariant.OPAQUE, false, 3L, 30L, 9L),
                new MmdGpuDrawDevice.DrawOrderKey(true, 50.0, false, PipelineVariant.TRANSLUCENT, true, 9L, 90L, 10L),
                new MmdGpuDrawDevice.DrawOrderKey(true, 25.0, false, PipelineVariant.OPAQUE, false, 0L, 0L, 11L)
        ));

        draws.sort(MmdGpuDrawDevice.DRAW_ORDER_COMPARATOR);

        List<Long> sequences = draws.stream().map(MmdGpuDrawDevice.DrawOrderKey::sequence).toList();
        // 不透明主绘制在前（按 pipeline -> gpuSkinning -> vertexBuffer -> textureView -> sequence 稳定分组）：
        // OPAQUE(9) -> TOON/CPU(6) -> TOON/GPU/vb1(7) -> TOON/GPU/vb2/tex10(4) -> TOON/GPU/vb2/tex20(0,8)
        // 不透明描边在其后：TOON_OUTLINE/vb2/tex10(5) -> TOON_OUTLINE/vb2/tex20(1)
        // 半透明严格保持在最后，按距离从远到近（50 -> 25 -> 10），同距离按 sequence 保留主绘制->描边顺序(2,3)
        assertEquals(List.of(9L, 6L, 7L, 4L, 0L, 8L, 5L, 1L, 10L, 11L, 2L, 3L), sequences);
    }

    @Test
    void shouldIncludeMaterialRevisionAndPackedLightInIrisSignatureWithoutVertexOrPoseRevision() {
        MmdGpuDrawDevice.IrisSignatureInput base =
                new MmdGpuDrawDevice.IrisSignatureInput(100L, 0, 36, false, 1L, 0x00F0_0020);
        MmdGpuDrawDevice.IrisSignatureInput same =
                new MmdGpuDrawDevice.IrisSignatureInput(100L, 0, 36, false, 1L, 0x00F0_0020);
        MmdGpuDrawDevice.IrisSignatureInput changedMaterial =
                new MmdGpuDrawDevice.IrisSignatureInput(100L, 0, 36, false, 2L, 0x00F0_0020);
        MmdGpuDrawDevice.IrisSignatureInput changedLight =
                new MmdGpuDrawDevice.IrisSignatureInput(100L, 0, 36, false, 1L, 0x00E0_0020);

        long baseSig = MmdGpuDrawDevice.computeIrisBatchSignatureFromInputs(List.of(base), 1, 0);
        assertEquals(baseSig, MmdGpuDrawDevice.computeIrisBatchSignatureFromInputs(List.of(same), 1, 0));
        assertNotEquals(baseSig, MmdGpuDrawDevice.computeIrisBatchSignatureFromInputs(List.of(changedMaterial), 1, 0));
        assertNotEquals(baseSig, MmdGpuDrawDevice.computeIrisBatchSignatureFromInputs(List.of(changedLight), 1, 0));

        Set<String> fields = Arrays.stream(MmdGpuDrawDevice.IrisSignatureInput.class.getRecordComponents())
                .map(RecordComponent::getName)
                .collect(Collectors.toSet());
        assertTrue(fields.contains("materialRevision"));
        assertTrue(fields.contains("packedLight"));
        assertFalse(fields.contains("vertexRevision"));
        assertFalse(fields.contains("poseRevision"));
    }

    @Test
    void shouldBatchMultipleMaterialBonePalettesIntoSingleContiguousSpan() {
        int matrixBytes = 16 * Float.BYTES;
        int slotBytes = 4 * matrixBytes;
        ByteBuffer paletteStaging = ByteBuffer.allocateDirect(6 * matrixBytes).order(ByteOrder.LITTLE_ENDIAN);
        for (int matrix = 0; matrix < 6; matrix++) {
            paletteStaging.putFloat(matrix * matrixBytes, (float) (matrix + 1));
        }
        List<NativeDrawCommand> commands = List.of(
                commandWithPalette(0, 0),  // 前导空槽位，应被跳过
                commandWithPalette(3, 2),  // 非单调偏移：矩阵 3,4 -> 槽位 1 (span index 0)
                commandWithPalette(0, 0),  // 中间空槽位
                commandWithPalette(0, 3)   // 矩阵 0,1,2 -> 槽位 3 (span index 2)
        );

        MmdGpuDrawDevice.BonePaletteBatchSpan probe = MmdGpuDrawDevice.packBonePaletteBatch(
                paletteStaging, paletteStaging.capacity(), commands, slotBytes, null);
        assertEquals(1, probe.firstSlot());
        assertEquals(3 * slotBytes, probe.totalBytes());
        assertFalse(probe.packed());

        ByteBuffer target = ByteBuffer.allocateDirect(probe.totalBytes()).order(ByteOrder.LITTLE_ENDIAN);
        MmdGpuDrawDevice.BonePaletteBatchSpan packed = MmdGpuDrawDevice.packBonePaletteBatch(
                paletteStaging, paletteStaging.capacity(), commands, slotBytes, target);
        assertTrue(packed.packed());
        assertEquals(1, packed.firstSlot());
        assertEquals(3 * slotBytes, packed.totalBytes());
        assertEquals(0, target.position());
        assertEquals(3 * slotBytes, target.limit());

        // 槽位 1 (offset 0) 存放矩阵 3, 4
        assertEquals(4.0F, target.getFloat(0), 1e-6F);
        assertEquals(5.0F, target.getFloat(matrixBytes), 1e-6F);
        // 槽位 3 (offset 2*slotBytes) 存放矩阵 0, 1, 2
        assertEquals(1.0F, target.getFloat(2 * slotBytes), 1e-6F);
        assertEquals(2.0F, target.getFloat(2 * slotBytes + matrixBytes), 1e-6F);
        assertEquals(3.0F, target.getFloat(2 * slotBytes + 2 * matrixBytes), 1e-6F);
    }

    @Test
    void shouldSkipOverflowingPaletteOffsetsWithoutThrowing() {
        int matrixBytes = 16 * Float.BYTES;
        ByteBuffer paletteStaging = ByteBuffer.allocateDirect(4 * matrixBytes).order(ByteOrder.LITTLE_ENDIAN);
        List<NativeDrawCommand> commands = List.of(
                commandWithPalette(Integer.MAX_VALUE / 4, 2),
                commandWithPalette(Integer.MAX_VALUE / 64 + 1, 2)
        );
        MmdGpuDrawDevice.BonePaletteBatchSpan span = MmdGpuDrawDevice.packBonePaletteBatch(
                paletteStaging, paletteStaging.capacity(), commands, 4 * matrixBytes, null);
        assertEquals(0, span.totalBytes());
        assertFalse(span.packed());
    }

    @Test
    void shouldSkipToonOutlineForLowPrecisionCrowdMobsAndRespectExistingConditions() {
        assertTrue(MmdGpuDrawDevice.shouldEmitToonOutline(false, true, true, true, true));
        assertFalse(MmdGpuDrawDevice.shouldEmitToonOutline(false, true, true, true, false));
        assertFalse(MmdGpuDrawDevice.shouldEmitToonOutline(true, true, true, true, true));
        assertFalse(MmdGpuDrawDevice.shouldEmitToonOutline(false, false, true, true, true));
        assertFalse(MmdGpuDrawDevice.shouldEmitToonOutline(false, true, false, true, true));
        assertFalse(MmdGpuDrawDevice.shouldEmitToonOutline(false, true, true, false, true));
    }

    @Test
    void shouldReuseAndGrowSharedDirectBufferWithLittleEndianOrder() {
        ByteBuffer empty = MmdGpuDrawDevice.growDirectBuffer(null, 0);
        assertTrue(empty.isDirect());
        assertEquals(ByteOrder.LITTLE_ENDIAN, empty.order());
        assertEquals(0, empty.capacity());

        ByteBuffer initial = MmdGpuDrawDevice.growDirectBuffer(null, 100);
        assertTrue(initial.isDirect());
        assertEquals(ByteOrder.LITTLE_ENDIAN, initial.order());
        assertEquals(100, initial.capacity());

        assertSame(initial, MmdGpuDrawDevice.growDirectBuffer(initial, 64));
        assertSame(initial, MmdGpuDrawDevice.growDirectBuffer(initial, 100));

        ByteBuffer doubled = MmdGpuDrawDevice.growDirectBuffer(initial, 120);
        assertTrue(doubled.isDirect());
        assertEquals(ByteOrder.LITTLE_ENDIAN, doubled.order());
        assertEquals(200, doubled.capacity());

        ByteBuffer jumped = MmdGpuDrawDevice.growDirectBuffer(doubled, 1000);
        assertTrue(jumped.isDirect());
        assertEquals(ByteOrder.LITTLE_ENDIAN, jumped.order());
        assertEquals(1000, jumped.capacity());

        assertThrows(IllegalArgumentException.class, () -> MmdGpuDrawDevice.growDirectBuffer(null, -1));
    }

    @Test
    void shouldDeduplicateAndPackUniqueBoneSlots() {
        int matrixBytes = 16 * Float.BYTES;
        int slotBytes = 4 * matrixBytes;
        ByteBuffer paletteStaging = ByteBuffer.allocateDirect(5 * matrixBytes).order(ByteOrder.LITTLE_ENDIAN);
        for (int matrix = 0; matrix < 5; matrix++) {
            paletteStaging.putFloat(matrix * matrixBytes, (float) (matrix + 10));
        }
        List<NativeDrawCommand> commands = List.of(
                commandWithPalette(0, 2), // slot 0 (matrices 0,1)
                commandWithPalette(0, 0), // invalid/empty -> -1
                commandWithPalette(2, 3), // slot 1 (matrices 2,3,4)
                commandWithPalette(0, 2), // 复用 slot 0
                commandWithPalette(2, 3)  // 复用 slot 1
        );

        MmdGpuDrawDevice.BoneSlotPlan plan = MmdGpuDrawDevice.buildBoneSlotPlan(
                commands, paletteStaging.capacity(), slotBytes);
        assertEquals(2, plan.uniqueSlotCount());
        assertArrayEquals(new int[]{0, -1, 1, 0, 1}, plan.commandSlots());

        MmdGpuDrawDevice.BonePaletteBatchSpan probe = MmdGpuDrawDevice.packUniqueBonePalettes(
                paletteStaging, paletteStaging.capacity(), plan, slotBytes, null);
        assertEquals(0, probe.firstSlot());
        assertEquals(2 * slotBytes, probe.totalBytes());
        assertFalse(probe.packed());

        ByteBuffer target = ByteBuffer.allocateDirect(probe.totalBytes()).order(ByteOrder.LITTLE_ENDIAN);
        MmdGpuDrawDevice.BonePaletteBatchSpan packed = MmdGpuDrawDevice.packUniqueBonePalettes(
                paletteStaging, paletteStaging.capacity(), plan, slotBytes, target);
        assertTrue(packed.packed());
        assertEquals(10.0F, target.getFloat(0), 1e-6F);
        assertEquals(11.0F, target.getFloat(matrixBytes), 1e-6F);
        assertEquals(12.0F, target.getFloat(slotBytes), 1e-6F);
        assertEquals(13.0F, target.getFloat(slotBytes + matrixBytes), 1e-6F);
        assertEquals(14.0F, target.getFloat(slotBytes + 2 * matrixBytes), 1e-6F);
    }

    @Test
    void shouldDetectTopologyLayoutShiftEvenWhenDrawCountMatches() {
        NativeDrawCommand a = new NativeDrawCommand(0, 0, 6, 1.0F, 0, NativeDrawCommand.FLAG_VISIBLE,
                0.0F, 0.0F, 0.0F, 0xFFFFFFFF, 0, 2);
        NativeDrawCommand b = new NativeDrawCommand(1, 6, 6, 1.0F, 1, NativeDrawCommand.FLAG_VISIBLE,
                0.0F, 0.0F, 0.0F, 0xFFFFFFFF, 2, 2);
        // 仅材质色/透明度变化（材质 Morph）不得触发拓扑重建
        NativeDrawCommand aColorOnly = new NativeDrawCommand(0, 0, 6, 0.8F, 0, NativeDrawCommand.FLAG_VISIBLE,
                0.0F, 0.0F, 0.0F, 0x80FFFFFF, 0, 2);
        assertFalse(MmdGpuDrawDevice.commandsTopologyChanged(List.of(a, b), List.of(aColorOnly, b)));

        // 即使条数完全一样，firstIndex 平移或 materialId 重排必须触发重建
        NativeDrawCommand aShifted = new NativeDrawCommand(0, 3, 6, 1.0F, 0, NativeDrawCommand.FLAG_VISIBLE,
                0.0F, 0.0F, 0.0F, 0xFFFFFFFF, 0, 2);
        assertTrue(MmdGpuDrawDevice.commandsTopologyChanged(List.of(a, b), List.of(aShifted, b)));
        assertTrue(MmdGpuDrawDevice.commandsTopologyChanged(List.of(a, b), List.of(b, a)));
    }

    private static NativeDrawCommand command(int flags) {
        return new NativeDrawCommand(0, 0, 3, 1.0F, 0, flags,
                0.0F, 0.0F, 0.0F, 0xFFFFFFFF);
    }

    private static NativeDrawCommand commandWithPalette(int paletteOffset, int paletteCount) {
        return new NativeDrawCommand(0, 0, 3, 1.0F, 0, NativeDrawCommand.FLAG_VISIBLE,
                0.0F, 0.0F, 0.0F, 0xFFFFFFFF, paletteOffset, paletteCount);
    }
}
