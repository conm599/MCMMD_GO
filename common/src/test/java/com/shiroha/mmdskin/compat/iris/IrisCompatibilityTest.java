// 文件职责：验证 IrisCompatibility 反射异常的单次告警守卫与返回值行为。
package com.shiroha.mmdskin.compat.iris;

import org.junit.jupiter.api.Test;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

class IrisCompatibilityTest {
    public static final class TestTargets {
        private TestTargets() {
        }

        public static boolean returnsTrue() {
            return true;
        }

        public static boolean returnsFalse() {
            return false;
        }

        public static boolean alwaysThrows() {
            throw new IllegalStateException("boom");
        }
    }

    @Test
    void invokeBooleanReturnsMethodResultWithoutWarning() throws Exception {
        Method trueMethod = TestTargets.class.getMethod("returnsTrue");
        Method falseMethod = TestTargets.class.getMethod("returnsFalse");
        AtomicBoolean warned = new AtomicBoolean(false);
        AtomicInteger warnCount = new AtomicInteger();

        assertTrue(IrisCompatibility.invokeBoolean(trueMethod, null, warned, e -> warnCount.incrementAndGet()));
        assertFalse(IrisCompatibility.invokeBoolean(falseMethod, null, warned, e -> warnCount.incrementAndGet()));
        assertFalse(warned.get());
        assertEquals(0, warnCount.get());
    }

    @Test
    void invokeBooleanWarnsOnlyOnceOnRepeatedReflectiveFailures() throws Exception {
        Method throwingMethod = TestTargets.class.getMethod("alwaysThrows");
        AtomicBoolean warned = new AtomicBoolean(false);
        List<ReflectiveOperationException> captured = new ArrayList<>();

        assertFalse(IrisCompatibility.invokeBoolean(throwingMethod, null, warned, captured::add));
        assertFalse(IrisCompatibility.invokeBoolean(throwingMethod, null, warned, captured::add));
        assertFalse(IrisCompatibility.invokeBoolean(throwingMethod, null, warned, captured::add));

        assertTrue(warned.get());
        assertEquals(1, captured.size());
        assertInstanceOf(InvocationTargetException.class, captured.get(0));
    }

    @Test
    void separateFlagsWarnIndependently() throws Exception {
        Method throwingMethod = TestTargets.class.getMethod("alwaysThrows");
        AtomicBoolean shaderWarned = new AtomicBoolean(false);
        AtomicBoolean shadowWarned = new AtomicBoolean(false);
        AtomicInteger shaderCount = new AtomicInteger();
        AtomicInteger shadowCount = new AtomicInteger();

        assertFalse(IrisCompatibility.invokeBoolean(throwingMethod, null, shaderWarned, e -> shaderCount.incrementAndGet()));
        assertFalse(IrisCompatibility.invokeBoolean(throwingMethod, null, shadowWarned, e -> shadowCount.incrementAndGet()));
        assertFalse(IrisCompatibility.invokeBoolean(throwingMethod, null, shaderWarned, e -> shaderCount.incrementAndGet()));
        assertFalse(IrisCompatibility.invokeBoolean(throwingMethod, null, shadowWarned, e -> shadowCount.incrementAndGet()));

        assertEquals(1, shaderCount.get());
        assertEquals(1, shadowCount.get());
    }

    @Test
    void warnOnceRunsActionAtMostOnceAndHandlesNullsSafely() {
        AtomicBoolean flag = new AtomicBoolean(false);
        AtomicInteger count = new AtomicInteger();

        IrisCompatibility.warnOnce(null, count::incrementAndGet);
        IrisCompatibility.warnOnce(flag, null);
        IrisCompatibility.warnOnce(flag, count::incrementAndGet);
        IrisCompatibility.warnOnce(flag, count::incrementAndGet);

        assertEquals(1, count.get());
    }
}
