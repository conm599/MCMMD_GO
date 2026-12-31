// 负责集中探测 Iris 激活状态与阴影 pass 兼容回退条件。
package com.shiroha.mmdskin.compat.iris;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.Method;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

public final class IrisCompatibility {
    private static final Logger LOGGER = LogManager.getLogger();
    private static final MethodType BOOLEAN_NO_ARG = MethodType.methodType(boolean.class);
    private static final AtomicBoolean warnedApiDetect = new AtomicBoolean(false);
    private static final AtomicBoolean warnedShadowDetect = new AtomicBoolean(false);
    private static final AtomicBoolean warnedShaderActiveInvoke = new AtomicBoolean(false);
    private static final AtomicBoolean warnedShadowInvoke = new AtomicBoolean(false);
    private static volatile Detection detection;

    private IrisCompatibility() {
    }

    public static boolean isShaderPackActive() {
        Detection current = detection();
        if (current.shaderPackHandle() != null) {
            return invokeBooleanHandle(
                    current.shaderPackHandle(),
                    warnedShaderActiveInvoke,
                    exception -> LOGGER.warn("[IrisCompatibility] 调用 Iris API isShaderPackInUse 失败", exception)
            );
        }
        if (current.apiInstance() == null || current.shaderPackMethod() == null) {
            return false;
        }
        return invokeBoolean(
                current.shaderPackMethod(),
                current.apiInstance(),
                warnedShaderActiveInvoke,
                exception -> LOGGER.warn("[IrisCompatibility] 调用 Iris API isShaderPackInUse 失败", exception)
        );
    }

    public static boolean isShadowPass() {
        Detection current = detection();
        if (current.shadowHandle() != null) {
            return invokeBooleanHandle(
                    current.shadowHandle(),
                    warnedShadowInvoke,
                    exception -> LOGGER.warn("[IrisCompatibility] 调用 Iris ShadowRenderingState 失败", exception)
            );
        }
        Method shadowMethod = current.shadowMethod();
        return shadowMethod != null && invokeBoolean(
                shadowMethod,
                null,
                warnedShadowInvoke,
                exception -> LOGGER.warn("[IrisCompatibility] 调用 Iris ShadowRenderingState 失败", exception)
        );
    }

    private static Detection detection() {
        Detection current = detection;
        if (current != null) {
            return current;
        }
        synchronized (IrisCompatibility.class) {
            if (detection == null) {
                detection = detect();
            }
            return detection;
        }
    }

    private static Detection detect() {
        Object api = null;
        Method shaderPack = null;
        MethodHandle shaderPackHandle = null;
        try {
            Class<?> irisApi = Class.forName("net.irisshaders.iris.api.v0.IrisApi");
            api = irisApi.getMethod("getInstance").invoke(null);
            shaderPack = irisApi.getMethod("isShaderPackInUse");
            if (api != null) {
                shaderPackHandle = tryBindBooleanHandle(shaderPack, api);
            }
        } catch (ClassNotFoundException ignored) {
            return new Detection(null, null, null, null, null);
        } catch (ReflectiveOperationException exception) {
            warnOnce(warnedApiDetect, () ->
                    LOGGER.warn("[IrisCompatibility] Iris API 探测失败，将使用原版回退", exception));
        }

        Method shadow = null;
        MethodHandle shadowHandle = null;
        for (String className : new String[]{
                "net.irisshaders.iris.shadows.ShadowRenderingState",
                "net.coderbot.iris.shadows.ShadowRenderingState"}) {
            try {
                shadow = Class.forName(className).getMethod("areShadowsCurrentlyBeingRendered");
                shadowHandle = tryBindBooleanHandle(shadow, null);
                break;
            } catch (ClassNotFoundException ignored) {
                // 未安装 Iris 或该版本阴影类包名不同，继续尝试下一个候选名
            } catch (ReflectiveOperationException exception) {
                warnOnce(warnedShadowDetect, () ->
                        LOGGER.warn("[IrisCompatibility] 探测 {} 阴影状态方法失败", className, exception));
            }
        }
        return new Detection(api, shaderPack, shaderPackHandle, shadow, shadowHandle);
    }

    private static MethodHandle tryBindBooleanHandle(Method method, Object receiver) {
        try {
            MethodHandle handle = MethodHandles.publicLookup().unreflect(method);
            if (receiver != null) {
                handle = handle.bindTo(receiver);
            }
            return handle.asType(BOOLEAN_NO_ARG);
        } catch (IllegalAccessException | RuntimeException ignored) {
            return null;
        }
    }

    private static boolean invokeBooleanHandle(MethodHandle handle, AtomicBoolean warnedFlag,
                                               Consumer<Throwable> onError) {
        try {
            return (boolean) handle.invokeExact();
        } catch (Throwable throwable) {
            warnOnce(warnedFlag, () -> {
                if (onError != null) {
                    onError.accept(throwable);
                }
            });
            return false;
        }
    }

    static boolean invokeBoolean(Method method, Object receiver, AtomicBoolean warnedFlag,
                                 Consumer<ReflectiveOperationException> onError) {
        try {
            return Boolean.TRUE.equals(method.invoke(receiver));
        } catch (ReflectiveOperationException exception) {
            warnOnce(warnedFlag, () -> {
                if (onError != null) {
                    onError.accept(exception);
                }
            });
            return false;
        }
    }

    static void warnOnce(AtomicBoolean warnedFlag, Runnable warnAction) {
        if (warnedFlag != null && warnAction != null && warnedFlag.compareAndSet(false, true)) {
            warnAction.run();
        }
    }

    private record Detection(Object apiInstance, Method shaderPackMethod, MethodHandle shaderPackHandle,
                             Method shadowMethod, MethodHandle shadowHandle) {
    }
}

