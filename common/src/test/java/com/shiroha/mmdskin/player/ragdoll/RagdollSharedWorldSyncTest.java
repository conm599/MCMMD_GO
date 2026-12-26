package com.shiroha.mmdskin.player.ragdoll;

import com.shiroha.mmdskin.bridge.runtime.NativeRagdollPort;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;

class RagdollSharedWorldSyncTest {
    private static final class ThrowingPort implements NativeRagdollPort {
        private final Throwable toThrow;

        ThrowingPort(Throwable toThrow) {
            this.toThrow = toThrow;
        }

        private void boom() {
            if (toThrow instanceof RuntimeException re) {
                throw re;
            }
            if (toThrow instanceof Error err) {
                throw err;
            }
        }

        @Override public boolean enterRagdoll(long modelHandle, float[] params) { return false; }
        @Override public void disableRagdoll(long modelHandle) {}
        @Override public void setRagdollGround(long modelHandle, float groundLocalY) {}
        @Override public void applyRagdollVelocityDelta(long modelHandle, float vx, float vy, float vz,
                                                        float yawRadians, float worldToModelScale, boolean upperBodyOnly) {}
        @Override public boolean isRagdollActive(long modelHandle) { return false; }
        @Override public void setRagdollFrozen(long modelHandle, boolean frozen) {}
        @Override public void setModelPhysicsEnabled(long modelHandle, boolean enabled) {}
        @Override public String getRagdollDebugInfo(long modelHandle) { return ""; }

        @Override
        public void configureSharedWorld(boolean enabled, int tier, float minWorldY) {
            boom();
        }

        @Override
        public void applySharedWorldBodyImpulses(long modelHandle, float[] impulses) {
            boom();
        }

        @Override
        public void applySharedWorldExplosion(long modelHandle, float cx, float cy, float cz, float radius, int tier) {
            boom();
        }
    }

    @Test
    void catchesRuntimeExceptionAndLinkageErrorWithoutSwallowingFatalErrors() {
        RagdollSharedWorldSync runtimeSync = new RagdollSharedWorldSync(new ThrowingPort(new IllegalStateException("boom")));
        assertDoesNotThrow(() -> runtimeSync.safeConfigure(true, 1, -64.0F));
        assertDoesNotThrow(() -> runtimeSync.safeApplyImpulses(1L, new float[]{0.0F}));
        assertDoesNotThrow(() -> runtimeSync.safeApplyExplosion(1L, 0.0F, 0.0F, 0.0F, 4.0F, 1));

        RagdollSharedWorldSync linkageSync = new RagdollSharedWorldSync(new ThrowingPort(new UnsatisfiedLinkError("abi")));
        assertDoesNotThrow(() -> linkageSync.safeConfigure(true, 1, -64.0F));

        RagdollSharedWorldSync fatalSync = new RagdollSharedWorldSync(new ThrowingPort(new AssertionError("fatal")));
        assertThrows(AssertionError.class, () -> fatalSync.safeConfigure(true, 1, -64.0F));
    }
}
