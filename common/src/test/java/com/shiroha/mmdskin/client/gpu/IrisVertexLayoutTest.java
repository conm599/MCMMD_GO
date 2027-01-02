package com.shiroha.mmdskin.client.gpu;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class IrisVertexLayoutTest {

    @Test
    void standard56ByteFormatShouldNotEnableVelocity() {
        IrisVertexLayout layout = IrisVertexLayout.inspectFormat(56, List.of(
                new IrisVertexLayout.ElementSpec("Position", 0, 12),
                new IrisVertexLayout.ElementSpec("mc_midTexCoord", 44, 8),
                new IrisVertexLayout.ElementSpec("at_tangent", 52, 4)
        ));

        assertEquals(56, layout.vertexStride());
        assertEquals(-1, layout.velocityOffset());
        assertNull(layout.velocityAttributeName());
        assertTrue(layout.canWriteIrisExt());
        assertFalse(layout.hasVelocity());
    }

    @Test
    void shouldDetectAtVelocityFor263Format() {
        IrisVertexLayout layout = IrisVertexLayout.inspectFormat(68, List.of(
                new IrisVertexLayout.ElementSpec("at_tangent", 52, 4),
                new IrisVertexLayout.ElementSpec("at_velocity", 56, 12)
        ));

        assertEquals(68, layout.vertexStride());
        assertEquals(56, layout.velocityOffset());
        assertEquals("at_velocity", layout.velocityAttributeName());
        assertTrue(layout.hasVelocity());
    }

    @Test
    void shouldDetectLegacyIrisExtVelocityName() {
        IrisVertexLayout layout = IrisVertexLayout.inspectFormat(68, List.of(
                new IrisVertexLayout.ElementSpec("irisExt_velocity", 56, 12)
        ));

        assertEquals(68, layout.vertexStride());
        assertEquals(56, layout.velocityOffset());
        assertEquals("irisExt_velocity", layout.velocityAttributeName());
        assertTrue(layout.hasVelocity());
    }

    @Test
    void shouldRejectInvalidOffsetOrInsufficientVelocityBytes() {
        IrisVertexLayout tooSmall = IrisVertexLayout.inspectFormat(64, List.of(
                new IrisVertexLayout.ElementSpec("at_velocity", 56, 12)
        ));
        assertFalse(tooSmall.hasVelocity());

        IrisVertexLayout shortAttr = IrisVertexLayout.inspectFormat(68, List.of(
                new IrisVertexLayout.ElementSpec("at_velocity", 56, 8)
        ));
        assertFalse(shortAttr.hasVelocity());

        IrisVertexLayout badStride = IrisVertexLayout.inspectFormat(20, List.of());
        assertEquals(IrisVertexLayout.DEFAULT, badStride);
    }

    @Test
    void resolveFromNullFormatShouldReturnDefault56() {
        assertEquals(IrisVertexLayout.DEFAULT, IrisVertexLayout.resolveFromFormatObject(null));
    }

    @Test
    void resolveFromReflectiveFormatShouldReadAtVelocity() {
        FakeVertexFormat fake = new FakeVertexFormat(68,
                List.of(new FakeElement(12)),
                List.of("at_velocity"),
                new int[]{56});

        IrisVertexLayout layout = IrisVertexLayout.resolveFromFormatObject(fake);
        assertEquals(68, layout.vertexStride());
        assertEquals(56, layout.velocityOffset());
        assertEquals("at_velocity", layout.velocityAttributeName());
        assertTrue(layout.hasVelocity());
    }

    private record FakeElement(int size) {
        @SuppressWarnings("unused")
        public int byteSize() {
            return size;
        }
    }

    private record FakeVertexFormat(
            int vertexSize,
            List<FakeElement> elements,
            List<String> names,
            int[] offsets) {
        @SuppressWarnings("unused")
        public int getVertexSize() {
            return vertexSize;
        }

        @SuppressWarnings("unused")
        public List<FakeElement> getElements() {
            return elements;
        }

        @SuppressWarnings("unused")
        public List<String> getElementAttributeNames() {
            return names;
        }

        @SuppressWarnings("unused")
        public int getOffset(FakeElement element) {
            int idx = elements.indexOf(element);
            return idx >= 0 ? offsets[idx] : -1;
        }
    }
}
