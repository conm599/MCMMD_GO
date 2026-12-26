/* 文件职责：验证 DefaultMaterialVisibilityGateway 的材质读取、显隐配置覆盖、持久化与异常容错分支。 */
package com.shiroha.mmdskin.ui.selector.adapter;

import com.shiroha.mmdskin.bridge.runtime.NativeModelPort;
import com.shiroha.mmdskin.bridge.runtime.NativeModelQueryPort;
import com.shiroha.mmdskin.config.ModelConfigData;
import com.shiroha.mmdskin.config.ModelConfigManager;
import com.shiroha.mmdskin.ui.selector.application.MaterialVisibilityApplicationService.MaterialEntryState;
import com.shiroha.mmdskin.ui.selector.application.MaterialVisibilityApplicationService.MaterialScreenContext;
import java.io.File;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiFunction;
import java.util.function.Supplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DefaultMaterialVisibilityGatewayTest {

    @TempDir
    Path tempDir;

    @AfterEach
    void tearDown() throws Exception {
        ModelConfigManager.invalidateAll();
        setConfigRootDirSupplier(null);
    }

    @Test
    void loadsLiveVisibilityFromQueryPortWhenConfigModelNameIsBlank() {
        NativeModelPort modelPort = proxy(NativeModelPort.class, (method, args) -> {
            if ("getMaterialCount".equals(method.getName())) {
                return 3;
            }
            return defaultValue(method.getReturnType());
        });
        NativeModelQueryPort queryPort = proxy(NativeModelQueryPort.class, (method, args) -> switch (method.getName()) {
            case "getMaterialName" -> "mat_" + args[1];
            case "isMaterialVisible" -> ((int) args[1]) != 1;
            default -> defaultValue(method.getReturnType());
        });

        DefaultMaterialVisibilityGateway gateway = new DefaultMaterialVisibilityGateway(modelPort, queryPort);
        List<MaterialEntryState> entries = gateway.loadMaterials(new MaterialScreenContext(7L, "alice", ""));

        assertEquals(3, entries.size());
        assertEquals("mat_0", entries.get(0).name());
        assertTrue(entries.get(0).visible());
        assertFalse(entries.get(1).visible());
        assertTrue(entries.get(2).visible());

        List<MaterialEntryState> nullConfig = gateway.loadMaterials(new MaterialScreenContext(7L, "alice", null));
        assertEquals(3, nullConfig.size());
        assertFalse(nullConfig.get(1).visible());
    }

    @Test
    void appliesAndSavesHiddenMaterialsUsingModelConfigManager() throws Exception {
        setConfigRootDirSupplier(() -> tempDir.toFile());
        ModelConfigData initial = new ModelConfigData();
        initial.hiddenMaterials = Set.of(1);
        ModelConfigManager.saveConfig("demo", initial);

        NativeModelPort modelPort = proxy(NativeModelPort.class, (method, args) -> {
            if ("getMaterialCount".equals(method.getName())) {
                return 3;
            }
            return defaultValue(method.getReturnType());
        });
        NativeModelQueryPort queryPort = proxy(NativeModelQueryPort.class, (method, args) -> switch (method.getName()) {
            case "getMaterialName" -> "part_" + args[1];
            case "isMaterialVisible" -> true;
            default -> defaultValue(method.getReturnType());
        });

        DefaultMaterialVisibilityGateway gateway = new DefaultMaterialVisibilityGateway(modelPort, queryPort);
        List<MaterialEntryState> loaded = gateway.loadMaterials(new MaterialScreenContext(11L, "alice", "demo"));

        assertTrue(loaded.get(0).visible());
        assertFalse(loaded.get(1).visible());
        assertTrue(loaded.get(2).visible());

        gateway.saveHiddenMaterials("demo", Set.of(0, 2));
        assertEquals(Set.of(0, 2), ModelConfigManager.getConfig("demo").hiddenMaterials);
    }

    @Test
    void handlesZeroMaterialsAndDelegatesVisibilityWritesWithExceptionSafety() {
        AtomicInteger setAllCalls = new AtomicInteger();
        AtomicBoolean lastAllVisible = new AtomicBoolean();
        AtomicInteger lastIndex = new AtomicInteger(-1);
        AtomicBoolean lastVisible = new AtomicBoolean();

        NativeModelPort okPort = proxy(NativeModelPort.class, (method, args) -> switch (method.getName()) {
            case "getMaterialCount" -> 0;
            case "setAllMaterialsVisible" -> {
                setAllCalls.incrementAndGet();
                lastAllVisible.set((boolean) args[1]);
                yield null;
            }
            case "setMaterialVisible" -> {
                lastIndex.set((int) args[1]);
                lastVisible.set((boolean) args[2]);
                yield null;
            }
            default -> defaultValue(method.getReturnType());
        });
        DefaultMaterialVisibilityGateway okGateway =
                new DefaultMaterialVisibilityGateway(okPort, NativeModelQueryPort.noop());

        assertTrue(okGateway.loadMaterials(new MaterialScreenContext(1L, "alice", "")).isEmpty());
        okGateway.setAllVisible(1L, true);
        assertEquals(1, setAllCalls.get());
        assertTrue(lastAllVisible.get());
        okGateway.setMaterialVisible(1L, 2, false);
        assertEquals(2, lastIndex.get());
        assertFalse(lastVisible.get());

        NativeModelPort failingPort = proxy(NativeModelPort.class, (method, args) -> {
            throw new IllegalStateException("model released");
        });
        DefaultMaterialVisibilityGateway failingGateway =
                new DefaultMaterialVisibilityGateway(failingPort, NativeModelQueryPort.noop());

        assertDoesNotThrow(() -> failingGateway.setAllVisible(99L, false));
        assertDoesNotThrow(() -> failingGateway.setMaterialVisible(99L, 0, true));
    }

    private static void setConfigRootDirSupplier(Supplier<File> supplier) throws Exception {
        Method method = ModelConfigManager.class.getDeclaredMethod("setConfigRootDirSupplierForTesting", Supplier.class);
        method.setAccessible(true);
        method.invoke(null, supplier);
    }

    @SuppressWarnings("unchecked")
    private static <T> T proxy(Class<T> type, BiFunction<Method, Object[], Object> handler) {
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
        if (!returnType.isPrimitive()) return null;
        if (returnType == boolean.class) return false;
        if (returnType == int.class) return 0;
        if (returnType == long.class) return 0L;
        if (returnType == float.class) return 0.0F;
        if (returnType == double.class) return 0.0D;
        return 0;
    }
}
