package com.shiroha.mmdskin.client.animation;

import com.shiroha.mmdskin.bridge.runtime.NativeAnimationPort;
import com.shiroha.mmdskin.bridge.runtime.NativeModelLoadPort;
import com.shiroha.mmdskin.bridge.runtime.NativeModelMatrixPort;
import com.shiroha.mmdskin.bridge.runtime.NativeModelPort;
import com.shiroha.mmdskin.client.model.MmdModelInstance;
import com.shiroha.mmdskin.client.model.ModelKey;
import com.shiroha.mmdskin.client.model.ModelSource;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ModelAnimationControllerTest {

    @Test
    void oneShotSwordSwingFinishesNaturallyAndRestartsOnNewSwing() {
        AtomicBoolean layer1Finished = new AtomicBoolean(false);
        List<Long> layer1Transitions = new ArrayList<>();
        List<Boolean> layer1Loops = new ArrayList<>();
        Map<String, Long> handles = Map.of(
                "idle", 10L,
                "itemActive_minecraft.iron_sword_Right_swinging", 20L);

        NativeAnimationPort animPort = proxy(NativeAnimationPort.class, (method, args) -> {
            String name = method.getName();
            if ("loadAnimation".equals(name)) {
                return 0L;
            }
            if ("isLayerAnimationFinished".equals(name) && args != null && ((int) args[1]) == 1) {
                return layer1Finished.get();
            }
            if ("transitionAnimation".equals(name) && args != null && ((int) args[1]) == 1) {
                layer1Transitions.add((Long) args[2]);
            }
            if ("setLayerLoop".equals(name) && args != null && ((int) args[1]) == 1) {
                layer1Loops.add((Boolean) args[2]);
            }
            return defaultValue(method.getReturnType());
        });

        ModelAnimationController controller = new ModelAnimationController(
                (m, key) -> handles.getOrDefault(key, 0L));
        MmdModelInstance model = createModel(animPort);
        try {
            var swordSwing = MmdAnimationIntent.Action.play(
                    "itemActive_minecraft.diamond_sword_Right_swinging",
                    "itemActive_minecraft.iron_sword_Right_swinging",
                    "swingRight",
                    false);
            controller.apply(model, new MmdAnimationIntent("idle", swordSwing, null));
            assertEquals("itemActive_minecraft.iron_sword_Right_swinging", model.animationState().layerAnimationKeys[1]);
            assertEquals(List.of(20L), layer1Transitions);
            assertEquals(List.of(false), layer1Loops);
            assertTrue(model.animationState().layer1OneShotSwing);

            // 原版 0.30s 挥动窗口结束（clearsLayer），但挥剑 VMD 还没播完：不能立刻掐断
            controller.apply(model, new MmdAnimationIntent("idle", MmdAnimationIntent.Action.clear(), null));
            assertEquals("itemActive_minecraft.iron_sword_Right_swinging", model.animationState().layerAnimationKeys[1]);
            assertEquals(List.of(20L), layer1Transitions);

            // 玩家在收剑期间再挥一刀（上升沿）：立即重新触发 20L
            controller.apply(model, new MmdAnimationIntent("idle", swordSwing, null));
            assertEquals(List.of(20L, 20L), layer1Transitions);

            // 离开挥动且动画播完后：自然清理回空层
            layer1Finished.set(true);
            controller.apply(model, new MmdAnimationIntent("idle", MmdAnimationIntent.Action.clear(), null));
            assertNull(model.animationState().layerAnimationKeys[1]);
            assertFalse(model.animationState().layer1OneShotSwing);
            assertEquals(List.of(20L, 20L, 0L), layer1Transitions);
        } finally {
            model.close();
        }
    }

    @Test
    void bowUsingClearsImmediatelyWhenReleased() {
        List<Long> layer1Transitions = new ArrayList<>();
        Map<String, Long> handles = Map.of(
                "idle", 10L,
                "itemActive_minecraft.bow_Left_using", 30L);

        NativeAnimationPort animPort = proxy(NativeAnimationPort.class, (method, args) -> {
            String name = method.getName();
            if ("isLayerAnimationFinished".equals(name)) {
                return false;
            }
            if ("transitionAnimation".equals(name) && args != null && ((int) args[1]) == 1) {
                layer1Transitions.add((Long) args[2]);
            }
            return defaultValue(method.getReturnType());
        });

        ModelAnimationController controller = new ModelAnimationController(
                (m, key) -> handles.getOrDefault(key, 0L));
        MmdModelInstance model = createModel(animPort);
        try {
            var bowUsing = MmdAnimationIntent.Action.play(
                    "itemActive_minecraft.bow_Right_using",
                    "itemActive_minecraft.bow_Left_using",
                    "swingRight",
                    false);
            controller.apply(model, new MmdAnimationIntent("idle", bowUsing, null));
            assertEquals("itemActive_minecraft.bow_Left_using", model.animationState().layerAnimationKeys[1]);
            assertFalse(model.animationState().layer1OneShotSwing);

            // 松开右键拉弓：必须立即收手，不等待 9000 帧播完
            controller.apply(model, new MmdAnimationIntent("idle", MmdAnimationIntent.Action.clear(), null));
            assertNull(model.animationState().layerAnimationKeys[1]);
            assertEquals(List.of(30L, 0L), layer1Transitions);
        } finally {
            model.close();
        }
    }

    private static MmdModelInstance createModel(NativeAnimationPort animPort) {
        try {
            var ctor = MmdModelInstance.class.getDeclaredConstructor(
                    ModelKey.class, ModelSource.class, long.class,
                    NativeModelLoadPort.class, NativeAnimationPort.class,
                    NativeModelPort.class, NativeModelMatrixPort.class);
            ctor.setAccessible(true);
            return ctor.newInstance(
                    new ModelKey("Nahida", "p1", ModelKey.Usage.ENTITY),
                    new ModelSource("Nahida", "Nahida/model.pmx", "Nahida", NativeModelLoadPort.Format.PMX),
                    100L,
                    proxy(NativeModelLoadPort.class, (m, a) -> defaultValue(m.getReturnType())),
                    animPort,
                    proxy(NativeModelPort.class, (m, a) -> defaultValue(m.getReturnType())),
                    proxy(NativeModelMatrixPort.class, (m, a) -> defaultValue(m.getReturnType())));
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
    }

    @FunctionalInterface
    private interface Handler {
        Object invoke(java.lang.reflect.Method method, Object[] args);
    }

    @SuppressWarnings("unchecked")
    private static <T> T proxy(Class<T> type, Handler handler) {
        return (T) Proxy.newProxyInstance(
                type.getClassLoader(),
                new Class<?>[]{type},
                (p, m, a) -> handler.invoke(m, a));
    }

    private static Object defaultValue(Class<?> returnType) {
        if (returnType == boolean.class) return false;
        if (returnType == int.class) return 0;
        if (returnType == long.class) return 0L;
        if (returnType == float.class) return 0.0f;
        if (returnType == double.class) return 0.0d;
        return null;
    }
}
