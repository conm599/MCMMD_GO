package com.shiroha.mmdskin.client.model;

import com.shiroha.mmdskin.bridge.runtime.NativeAnimationPort;
import com.shiroha.mmdskin.bridge.runtime.NativeModelLoadPort;
import com.shiroha.mmdskin.bridge.runtime.NativeModelMatrixPort;
import com.shiroha.mmdskin.bridge.runtime.NativeModelPort;
import com.shiroha.mmdskin.client.draw.FrameRenderQueue;
import com.shiroha.mmdskin.client.frame.MmdFrameUpdater;
import com.shiroha.mmdskin.scene.client.ScenePlacement;
import com.shiroha.mmdskin.scene.client.SceneRenderContributor;
import com.shiroha.mmdskin.scene.client.SceneSession;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ModelRepositoryTest {

    @Test
    void invalidateAllShouldDisposeAllLoadedModelsAndForceFreshReload() {
        AtomicLong nextHandle = new AtomicLong(100L);
        List<Long> deletedHandles = new ArrayList<>();
        List<Long> disposedEvents = new ArrayList<>();

        ModelRepository repository = createRepository(nextHandle, deletedHandles, disposedEvents);
        ModelKey firstKey = new ModelKey("Nahida", "player-1", ModelKey.Usage.ENTITY);
        ModelKey secondKey = new ModelKey("Nahida", "player-2", ModelKey.Usage.ENTITY);

        long h1;
        try (ModelLease lease1 = repository.acquire(firstKey).orElseThrow();
             ModelLease lease2 = repository.acquire(secondKey).orElseThrow()) {
            h1 = lease1.instance().handle();
            assertNotEquals(h1, lease2.instance().handle());
            assertEquals(2, repository.loadedCount());
        }

        repository.invalidateAll();

        assertEquals(0, repository.loadedCount());
        assertEquals(2, deletedHandles.size());
        assertEquals(2, disposedEvents.size());
        assertTrue(deletedHandles.contains(h1));

        try (ModelLease reloaded = repository.acquire(firstKey).orElseThrow()) {
            assertNotEquals(h1, reloaded.instance().handle());
        }
    }

    @Test
    void sceneSessionShouldReacquireFreshModelWhenLeaseReleasedAndRepositoryInvalidated() {
        AtomicLong nextHandle = new AtomicLong(200L);
        List<Long> deletedHandles = new ArrayList<>();
        List<Long> disposedEvents = new ArrayList<>();
        ModelRepository repository = createRepository(nextHandle, deletedHandles, disposedEvents);

        SceneSession scene = new SceneSession(
                repository,
                new SceneRenderContributor(new FrameRenderQueue(), new MmdFrameUpdater()));
        scene.place(new ScenePlacement("Nahida", 0.0, 64.0, 0.0, 0.0f));
        assertTrue(scene.isActive());

        scene.releaseLease();
        repository.invalidateAll();
        assertFalse(scene.isActive());
        assertEquals("Nahida", scene.modelName());

        scene.tick();
        assertTrue(scene.isActive());
        assertEquals(1, deletedHandles.size());
        scene.remove();
    }

    @Test
    void evictUnusedShouldProtectRecentlyUsedActiveModelsAndDisposeEvictedInstances() {
        AtomicLong nextHandle = new AtomicLong(300L);
        List<Long> deletedHandles = new ArrayList<>();
        List<Long> disposedEvents = new ArrayList<>();
        List<Long> instanceDisposedHandles = new ArrayList<>();
        ModelRepository repository = createRepository(nextHandle, deletedHandles, disposedEvents,
                instance -> instanceDisposedHandles.add(instance.handle()));

        ModelKey k1 = new ModelKey("Mob", "mob-1", ModelKey.Usage.ENTITY);
        ModelKey k2 = new ModelKey("Mob", "mob-2", ModelKey.Usage.ENTITY);
        ModelKey k3 = new ModelKey("Mob", "mob-3", ModelKey.Usage.ENTITY);

        // tick 1：三个模型都刚刚使用并释放 lease（模拟帧末 finishWorldFrame 后 leases 全为 0）
        repository.tick();
        long h1;
        try (ModelLease l1 = repository.acquire(k1).orElseThrow();
             ModelLease l2 = repository.acquire(k2).orElseThrow();
             ModelLease l3 = repository.acquire(k3).orElseThrow()) {
            h1 = l1.instance().handle();
        }
        // 本 tick 与紧随其后的下一 tick 必须保护这三个活跃模型，绝不误逐出
        repository.evictUnused(2);
        assertEquals(3, repository.loadedCount());
        assertTrue(deletedHandles.isEmpty());

        repository.tick();
        repository.evictUnused(2);
        assertEquals(3, repository.loadedCount());

        // 再过一个 tick（只有 k2/k3 继续活跃），k1 超出保护窗后才被逐出并触发 instanceDisposer
        repository.tick();
        try (ModelLease l2 = repository.acquire(k2).orElseThrow();
             ModelLease l3 = repository.acquire(k3).orElseThrow()) {
            assertEquals(3, repository.loadedCount());
        }
        repository.evictUnused(2);
        assertEquals(2, repository.loadedCount());
        assertEquals(List.of(h1), deletedHandles);
        assertEquals(List.of(h1), instanceDisposedHandles);
        assertEquals(List.of(h1), disposedEvents);
    }

    @Test
    void modelInstanceShouldCachePhysicsAndRidingFlagsToAvoidRedundantJni() {
        List<Boolean> physicsCalls = new ArrayList<>();
        List<Boolean> ridingCalls = new ArrayList<>();
        NativeModelLoadPort loadPort = noopProxy(NativeModelLoadPort.class, (method, args) -> {
            if ("setPhysicsEnabled".equals(method.getName()) && args != null && args.length == 2) {
                physicsCalls.add((Boolean) args[1]);
            }
            return defaultReturnValue(method.getReturnType());
        });
        NativeModelPort modelPort = noopProxy(NativeModelPort.class, (method, args) -> {
            if ("setRidingMode".equals(method.getName()) && args != null && args.length == 2) {
                ridingCalls.add((Boolean) args[1]);
            }
            return defaultReturnValue(method.getReturnType());
        });
        MmdModelInstance instance = new MmdModelInstance(
                new ModelKey("Nahida", "e1", ModelKey.Usage.ENTITY),
                new ModelSource("Nahida", "Nahida/model.pmx", "Nahida", NativeModelLoadPort.Format.PMX),
                42L,
                loadPort,
                noopProxy(NativeAnimationPort.class, (m, a) -> defaultReturnValue(m.getReturnType())),
                modelPort,
                noopProxy(NativeModelMatrixPort.class, (m, a) -> defaultReturnValue(m.getReturnType())));
        try {
            instance.setPhysicsEnabled(true);
            instance.setPhysicsEnabled(true);
            instance.setPhysicsEnabled(false);
            instance.setPhysicsEnabled(false);
            assertEquals(List.of(true, false), physicsCalls);

            instance.setRidingMode(false);
            instance.setRidingMode(false);
            instance.setRidingMode(true);
            instance.setRidingMode(true);
            assertEquals(List.of(false, true), ridingCalls);
        } finally {
            instance.close();
        }
    }

    @Test
    void modelInstanceShouldCacheAnimationMorphEvaluationFlagAndDefaultTrue() {
        List<Boolean> morphEvalCalls = new ArrayList<>();
        NativeModelPort modelPort = noopProxy(NativeModelPort.class, (method, args) -> {
            if ("setAnimationMorphEvaluationEnabled".equals(method.getName()) && args != null && args.length == 2) {
                morphEvalCalls.add((Boolean) args[1]);
            }
            return defaultReturnValue(method.getReturnType());
        });
        MmdModelInstance instance = new MmdModelInstance(
                new ModelKey("Nahida", "e2", ModelKey.Usage.ENTITY),
                new ModelSource("Nahida", "Nahida/model.pmx", "Nahida", NativeModelLoadPort.Format.PMX),
                43L,
                noopProxy(NativeModelLoadPort.class, (m, a) -> defaultReturnValue(m.getReturnType())),
                noopProxy(NativeAnimationPort.class, (m, a) -> defaultReturnValue(m.getReturnType())),
                modelPort,
                noopProxy(NativeModelMatrixPort.class, (m, a) -> defaultReturnValue(m.getReturnType())));
        try {
            assertTrue(instance.isAnimationMorphEvaluationEnabled());

            instance.setAnimationMorphEvaluationEnabled(true);
            instance.setAnimationMorphEvaluationEnabled(true);
            assertTrue(instance.isAnimationMorphEvaluationEnabled());

            instance.setAnimationMorphEvaluationEnabled(false);
            instance.setAnimationMorphEvaluationEnabled(false);
            assertFalse(instance.isAnimationMorphEvaluationEnabled());

            instance.setAnimationMorphEvaluationEnabled(true);
            instance.setAnimationMorphEvaluationEnabled(true);
            assertTrue(instance.isAnimationMorphEvaluationEnabled());

            assertEquals(List.of(true, false, true), morphEvalCalls);
        } finally {
            instance.close();
        }
    }

    @Test
    void evictUnusedShouldProtectActiveModelsAcrossManyTicksAtLowFpsAndRespectGracePeriod() {
        AtomicLong nowMillis = new AtomicLong(1_000L);
        Clock fakeClock = new Clock() {
            @Override public java.time.ZoneId getZone() { return java.time.ZoneOffset.UTC; }
            @Override public Clock withZone(java.time.ZoneId zone) { return this; }
            @Override public java.time.Instant instant() { return java.time.Instant.ofEpochMilli(nowMillis.get()); }
        };
        AtomicLong nextHandle = new AtomicLong(400L);
        List<Long> deletedHandles = new ArrayList<>();
        List<Long> disposedEvents = new ArrayList<>();
        List<Long> instanceDisposedHandles = new ArrayList<>();
        ModelRepository repository = createRepository(nextHandle, deletedHandles, disposedEvents,
                instance -> instanceDisposedHandles.add(instance.handle()), fakeClock);

        ModelKey k1 = new ModelKey("Mob", "mob-1", ModelKey.Usage.ENTITY);
        ModelKey k2 = new ModelKey("Mob", "mob-2", ModelKey.Usage.ENTITY);
        ModelKey k3 = new ModelKey("Mob", "mob-3", ModelKey.Usage.ENTITY);

        // 帧 1：三个模型都已使用并释放 lease
        repository.beginFrame(1L);
        long h1;
        try (ModelLease l1 = repository.acquire(k1).orElseThrow();
             ModelLease l2 = repository.acquire(k2).orElseThrow();
             ModelLease l3 = repository.acquire(k3).orElseThrow()) {
            h1 = l1.instance().handle();
        }

        // 模拟低帧率/卡顿：帧号仍在帧 1..2 保护窗内，但连续跑了 5 个 client tick（时间只过去 250ms）
        for (int i = 0; i < 5; i++) {
            nowMillis.addAndGet(50L);
            repository.tick();
            repository.evictUnused(2);
        }
        assertEquals(3, repository.loadedCount());
        assertTrue(deletedHandles.isEmpty());

        // 帧 5：k1 已经连续 4 帧未出现，但距离上次访问仅 2s (< EVICT_GRACE_MILLIS)，依然受冷却时间保护
        nowMillis.addAndGet(1_750L);
        repository.beginFrame(5L);
        try (ModelLease l2 = repository.acquire(k2).orElseThrow();
             ModelLease l3 = repository.acquire(k3).orElseThrow()) {
            assertEquals(3, repository.loadedCount());
        }
        repository.evictUnused(2);
        assertEquals(3, repository.loadedCount());
        assertTrue(deletedHandles.isEmpty());

        // 超过 5s 冷却时间且超出 2 帧保护窗后，k1 才会被回收
        nowMillis.addAndGet(ModelRepository.EVICT_GRACE_MILLIS);
        repository.evictUnused(2);
        assertEquals(2, repository.loadedCount());
        assertEquals(List.of(h1), deletedHandles);
        assertEquals(List.of(h1), instanceDisposedHandles);
        assertEquals(List.of(h1), disposedEvents);
    }

    private static ModelRepository createRepository(
            AtomicLong nextHandle,
            List<Long> deletedHandles,
            List<Long> disposedEvents) {
        return createRepository(nextHandle, deletedHandles, disposedEvents, instance -> { }, Clock.systemUTC());
    }

    private static ModelRepository createRepository(
            AtomicLong nextHandle,
            List<Long> deletedHandles,
            List<Long> disposedEvents,
            java.util.function.Consumer<MmdModelInstance> instanceDisposer) {
        return createRepository(nextHandle, deletedHandles, disposedEvents, instanceDisposer, Clock.systemUTC());
    }

    private static ModelRepository createRepository(
            AtomicLong nextHandle,
            List<Long> deletedHandles,
            List<Long> disposedEvents,
            java.util.function.Consumer<MmdModelInstance> instanceDisposer,
            Clock clock) {
        NativeModelLoadPort loadPort = noopProxy(NativeModelLoadPort.class, (method, args) -> {
            if ("loadModel".equals(method.getName())) {
                return nextHandle.getAndIncrement();
            }
            return defaultReturnValue(method.getReturnType());
        });
        NativeAnimationPort animPort = noopProxy(NativeAnimationPort.class,
                (method, args) -> defaultReturnValue(method.getReturnType()));
        NativeModelPort modelPort = noopProxy(NativeModelPort.class, (method, args) -> {
            if ("deleteModel".equals(method.getName()) && args != null && args.length == 1) {
                deletedHandles.add((Long) args[0]);
            }
            return defaultReturnValue(method.getReturnType());
        });
        NativeModelMatrixPort matrixPort = noopProxy(NativeModelMatrixPort.class,
                (method, args) -> defaultReturnValue(method.getReturnType()));
        Executor directExecutor = Runnable::run;
        return new ModelRepository(
                loadPort,
                animPort,
                modelPort,
                matrixPort,
                directExecutor,
                clock,
                Duration.ofSeconds(5),
                disposedEvents::add,
                instanceDisposer,
                handle -> null,
                name -> new ModelSource(name, name + "/model.pmx", name, NativeModelLoadPort.Format.PMX));
    }

    @FunctionalInterface
    private interface MethodHandler {
        Object invoke(java.lang.reflect.Method method, Object[] args);
    }

    @SuppressWarnings("unchecked")
    private static <T> T noopProxy(Class<T> iface, MethodHandler handler) {
        return (T) Proxy.newProxyInstance(
                iface.getClassLoader(),
                new Class<?>[]{iface},
                (proxy, method, args) -> handler.invoke(method, args));
    }

    private static Object defaultReturnValue(Class<?> returnType) {
        if (returnType == boolean.class) return false;
        if (returnType == int.class) return 0;
        if (returnType == long.class) return 0L;
        if (returnType == float.class) return 0.0f;
        if (returnType == double.class) return 0.0d;
        return null;
    }
}
