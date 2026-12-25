/* 文件职责：验证 256B MmdUniforms std140 布局、自发光亮度抬升与世界太阳/月亮方向计算。 */
package com.shiroha.mmdskin.client.gpu;

import com.mojang.blaze3d.buffers.Std140Builder;
import com.shiroha.mmdskin.bridge.render.NativeDrawCommand;
import com.shiroha.mmdskin.client.draw.PipelineVariant;
import org.joml.Matrix4f;
import org.junit.jupiter.api.Test;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MmdUniformsAndLightTest {
    @Test
    void uniformBlockMatches256BytesStd140Layout() {
        assertEquals(256, MmdGpuDrawDevice.UNIFORM_BLOCK_BYTES);
        ByteBuffer buffer = ByteBuffer.allocateDirect(MmdGpuDrawDevice.UNIFORM_BLOCK_BYTES)
                .order(ByteOrder.LITTLE_ENDIAN);
        Std140Builder.intoBuffer(buffer)
                .putMat4f(new Matrix4f())
                .putMat4f(new Matrix4f())
                .putVec4(1.0F, 1.0F, 1.0F, 1.0F)
                .putVec4(1.0F, 1.0F, 1.0F, 1.0F)
                .putFloat(1.0F)
                .putFloat(1.0F)
                .putFloat(0.002F)
                .putFloat(0.35F)
                .putInt(4)
                .putFloat(5.6F)
                .putFloat(0.02F)
                .putFloat(96.0F)
                .putFloat(0.015F)
                .putFloat(1.0F)
                .putFloat(0.0F)
                .putVec3(0.06F, 0.08F, 0.12F)
                .putVec3(0.78F, 0.84F, 0.94F)
                .putVec4(0.5F, 0.7F, 0.3F, 2.0F);
        assertEquals(256, buffer.position());
        assertEquals(2.0F, buffer.getFloat(252), 1e-6F);
    }

    @Test
    void boostPackedLightRaisesOnlyBlockLightFloorAndPreservesSkyLight() {
        int darkNight = (0x0020 << 16) | 0x0010;
        assertEquals(darkNight, MmdGpuDrawDevice.boostPackedLight(darkNight, 0.0F));
        assertEquals(darkNight, MmdGpuDrawDevice.boostPackedLight(darkNight, Float.NaN));

        int half = MmdGpuDrawDevice.boostPackedLight(darkNight, 0.5F);
        assertEquals(0x0020, (half >>> 16) & 0xFFFF);
        assertEquals(120, half & 0xFFFF);

        int brighter = (0x00F0 << 16) | 200;
        assertEquals(brighter, MmdGpuDrawDevice.boostPackedLight(brighter, 0.5F));
        assertEquals((0x00F0 << 16) | 240, MmdGpuDrawDevice.boostPackedLight(brighter, 1.5F));
    }

    @Test
    void worldToonLightDirClampsVerticalRangeAndNormalizesAcrossDayAndNight() {
        float[] out = new float[3];
        for (long t : new long[]{0L, 3000L, 6000L, 12000L, 15000L, 18000L, 23500L, -6000L}) {
            MmdGpuDrawDevice.computeWorldToonLightDir(t, out);
            float len = (float) Math.sqrt(out[0] * out[0] + out[1] * out[1] + out[2] * out[2]);
            assertEquals(1.0F, len, 1e-4F, "time=" + t);
            assertTrue(out[1] > 0.20F && out[1] < 0.96F, "y out of expected range at t=" + t + ": " + out[1]);
        }
        assertEquals(1 << 4, NativeDrawCommand.FLAG_FACE);
    }

    @Test
    void skyBrightnessAndLightFactorRespondToDayNightWhilePreservingBlockLight() {
        float noonSky = MmdGpuDrawDevice.computeSkyBrightness(6000L);
        float midnightSky = MmdGpuDrawDevice.computeSkyBrightness(18000L);
        assertEquals(1.0F, noonSky, 1e-4F);
        assertEquals(0.22F, midnightSky, 1e-4F);

        int openSkyNoTorch = (240 << 16);
        int openSkyWithTorch = (240 << 16) | 240;
        int darkCave = 0;

        assertEquals(1.0F, MmdGpuDrawDevice.lightFactor(openSkyNoTorch, noonSky), 1e-4F);
        float midnightOpen = MmdGpuDrawDevice.lightFactor(openSkyNoTorch, midnightSky);
        assertTrue(midnightOpen < 0.30F && midnightOpen > 0.24F, "midnightOpen=" + midnightOpen);
        assertEquals(1.0F, MmdGpuDrawDevice.lightFactor(openSkyWithTorch, midnightSky), 1e-4F);
        assertEquals(0.06F, MmdGpuDrawDevice.lightFactor(darkCave, noonSky), 1e-4F);
    }

    @Test
    void toonStyleFlagEncodesStyleFaceAndSunStrengthWithoutCollision() {
        assertEquals(0.0F, MmdGpuDrawDevice.encodeToonStyleFlag(false, false, 1.0F), 1e-6F);
        assertEquals(0.0F, MmdGpuDrawDevice.encodeToonStyleFlag(false, true, 0.5F), 1e-6F);
        assertEquals(1.0F, MmdGpuDrawDevice.encodeToonStyleFlag(true, false, 0.0F), 1e-6F);
        assertEquals(2.0F, MmdGpuDrawDevice.encodeToonStyleFlag(true, false, 1.0F), 1e-6F);
        assertEquals(3.0F, MmdGpuDrawDevice.encodeToonStyleFlag(true, true, 0.0F), 1e-6F);
        assertEquals(4.0F, MmdGpuDrawDevice.encodeToonStyleFlag(true, true, 1.0F), 1e-6F);
    }

    @Test
    void irisModeDisablesToonPipelineForWorldDraws() {
        assertEquals(PipelineVariant.OPAQUE,
                MmdGpuDrawDevice.resolveEffectivePipeline(PipelineVariant.TOON, true, false));
        assertEquals(PipelineVariant.TOON,
                MmdGpuDrawDevice.resolveEffectivePipeline(PipelineVariant.TOON, false, false));
        assertEquals(PipelineVariant.TOON,
                MmdGpuDrawDevice.resolveEffectivePipeline(PipelineVariant.TOON, true, true));
        assertEquals(PipelineVariant.GLOWING,
                MmdGpuDrawDevice.resolveEffectivePipeline(PipelineVariant.GLOWING, true, false));
    }

    @Test
    void toonReliefStrengthPreservesTorchShadingWhileSuppressingUnlitCave() {
        assertEquals(0.0F, MmdGpuDrawDevice.computeToonReliefStrength(0.0F, 0.0F), 1e-6F);
        assertEquals(0.65F, MmdGpuDrawDevice.computeToonReliefStrength(0.0F, 1.0F), 1e-6F);
        assertEquals(0.325F, MmdGpuDrawDevice.computeToonReliefStrength(0.0F, 0.5F), 1e-6F);
        assertEquals(1.0F, MmdGpuDrawDevice.computeToonReliefStrength(1.0F, 0.0F), 1e-6F);
        assertEquals(1.0F, MmdGpuDrawDevice.computeToonReliefStrength(1.0F, 1.0F), 1e-6F);
    }
}
