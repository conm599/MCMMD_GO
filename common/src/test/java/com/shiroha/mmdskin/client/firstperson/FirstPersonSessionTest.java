/* 文件职责：验证 FirstPersonSession 的头骨姿态校验、眼位偏移计算、空值守卫与幂等 reset 行为。 */
package com.shiroha.mmdskin.client.firstperson;

import com.shiroha.mmdskin.bridge.runtime.NativeAnimationPort;
import com.shiroha.mmdskin.bridge.runtime.NativeModelLoadPort;
import com.shiroha.mmdskin.bridge.runtime.NativeModelPort;
import com.shiroha.mmdskin.client.model.ModelRepository;
import com.shiroha.mmdskin.player.port.VrRuntimePort;
import java.lang.reflect.Proxy;
import java.time.Clock;
import java.time.Duration;
import net.minecraft.world.phys.Vec3;
import org.joml.Quaternionf;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class FirstPersonSessionTest {

    @Test
    void validatesNonZeroFiniteEyeBoneValues() {
        assertFalse(FirstPersonSession.isNonZeroFinite(new float[]{0.0F, 0.0F, 0.0F}));
        assertFalse(FirstPersonSession.isNonZeroFinite(new float[]{Float.NaN, 1.0F, 0.0F}));
        assertFalse(FirstPersonSession.isNonZeroFinite(new float[]{0.0F, Float.POSITIVE_INFINITY, 0.0F}));
        assertFalse(FirstPersonSession.isNonZeroFinite(new float[]{0.0F, 0.0F, Float.NEGATIVE_INFINITY}));
        assertTrue(FirstPersonSession.isNonZeroFinite(new float[]{0.0F, 1.5F, 0.0F}));
        assertTrue(FirstPersonSession.isNonZeroFinite(new float[]{-0.01F, 0.0F, 0.0F}));
    }

    @Test
    void validatesHeadCameraPoseLengthValidityFlagAndFiniteness() {
        assertFalse(FirstPersonSession.isValidHeadCameraPose(new float[7]));
        assertFalse(FirstPersonSession.isValidHeadCameraPose(new float[]{0, 1, 2, 0, 0, 0, 1, 0.0F}));
        assertFalse(FirstPersonSession.isValidHeadCameraPose(new float[]{0, 1, 2, 0, 0, 0, 1, 0.5F}));
        assertTrue(FirstPersonSession.isValidHeadCameraPose(new float[]{0, 1, 2, 0, 0, 0, 1, 1.0F}));
        assertFalse(FirstPersonSession.isValidHeadCameraPose(new float[]{Float.NaN, 1, 2, 0, 0, 0, 1, 1.0F}));
        assertFalse(FirstPersonSession.isValidHeadCameraPose(new float[]{0, 1, 2, 0, Float.POSITIVE_INFINITY, 0, 1, 1.0F}));
        assertFalse(FirstPersonSession.isValidHeadCameraPose(new float[]{0, 1, 2, 0, 0, 0, Float.NaN, 1.0F}));
    }

    @Test
    void defaultStateAndResetAreSafeAndIdempotent() {
        int[] renderStateCalls = {0};
        VrRuntimePort vrRuntime = noopProxy(VrRuntimePort.class, (method, args) -> {
            if ("applyMmdRenderState".equals(method.getName())) {
                renderStateCalls[0]++;
            }
            return defaultValue(method.getReturnType());
        });
        FirstPersonSession session = createSession(vrRuntime);

        assertEquals(0L, session.activeModelHandle());
        assertFalse(session.eyeBoneValid());
        assertFalse(session.headRotationValid());
        assertEquals(Vec3.ZERO, session.scaledEyeBoneOffset());
        assertEquals(Vec3.ZERO, session.headCameraEyeOffset(false));
        assertEquals(Vec3.ZERO, session.headCameraEyeOffset(true));
        Quaternionf rot = session.headLocalRotation();
        assertEquals(0.0F, rot.x, 1e-6F);
        assertEquals(0.0F, rot.y, 1e-6F);
        assertEquals(0.0F, rot.z, 1e-6F);
        assertEquals(1.0F, rot.w, 1e-6F);

        session.captureUpdatedEyeAnchor(null, null, 0.0F, 0.5F);
        session.reset();
        session.close();

        assertEquals(0, renderStateCalls[0], "reset on clean session must not call applyMmdRenderState");
    }

    private static FirstPersonSession createSession(VrRuntimePort vrRuntime) {
        NativeModelPort modelPort = noopProxy(NativeModelPort.class, (m, a) -> defaultValue(m.getReturnType()));
        ModelRepository repository = new ModelRepository(
                noopProxy(NativeModelLoadPort.class, (m, a) -> defaultValue(m.getReturnType())),
                noopProxy(NativeAnimationPort.class, (m, a) -> defaultValue(m.getReturnType())),
                modelPort,
                Runnable::run,
                Clock.systemUTC(),
                Duration.ofSeconds(1));
        return new FirstPersonSession(repository, modelPort, vrRuntime);
    }

    @SuppressWarnings("unchecked")
    private static <T> T noopProxy(Class<T> type, java.util.function.BiFunction<java.lang.reflect.Method, Object[], Object> handler) {
        return (T) Proxy.newProxyInstance(
                type.getClassLoader(),
                new Class<?>[]{type},
                (proxy, method, args) -> {
                    if (method.getDeclaringClass() == Object.class) {
                        return switch (method.getName()) {
                            case "toString" -> type.getSimpleName() + "Proxy";
                            case "hashCode" -> System.identityHashCode(proxy);
                            case "equals" -> proxy == args[0];
                            default -> null;
                        };
                    }
                    return handler.apply(method, args);
                });
    }

    private static Object defaultValue(Class<?> returnType) {
        if (!returnType.isPrimitive()) {
            return null;
        }
        if (returnType == boolean.class) return false;
        if (returnType == int.class) return 0;
        if (returnType == long.class) return 0L;
        if (returnType == float.class) return 0.0F;
        if (returnType == double.class) return 0.0D;
        return 0;
    }
}
