// 负责探测 Iris 实体顶点格式（含 Super Resolution iris_velocity_ext 的 at_velocity / irisExt_velocity 属性），
// 保持零 MC 版本特定类导入，供 26.2 / 26.3 / 26.4 的 MmdIrisCompatBatch 复用。
package com.shiroha.mmdskin.client.gpu;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 描述 Iris 兼容渲染使用的顶点步长与可选逐顶点速度属性位置。
 *
 * @param vertexStride          单个顶点的总字节数（至少 {@link #MIN_STRIDE}）
 * @param velocityOffset        逐顶点 {@code float3} 速度属性的字节偏移；无速度属性时为 {@code -1}
 * @param velocityAttributeName 命中的属性名（{@code at_velocity} 或 {@code irisExt_velocity}）；无则为 {@code null}
 */
record IrisVertexLayout(int vertexStride, int velocityOffset, String velocityAttributeName) {
    private static final Logger LOGGER = LogManager.getLogger();
    private static final AtomicBoolean WARNED_RESOLVE = new AtomicBoolean(false);

    static final int MIN_STRIDE = 36;
    static final int DEFAULT_ENTITY_STRIDE = 56;
    static final int VELOCITY_BYTES = 12;
    static final List<String> VELOCITY_ATTRIBUTE_NAMES = List.of("at_velocity", "irisExt_velocity");

    static final IrisVertexLayout DEFAULT = new IrisVertexLayout(DEFAULT_ENTITY_STRIDE, -1, null);

    /** 顶点格式属性描述符（纯数据，便于跨 MC 版本测试）。 */
    record ElementSpec(String name, int offset, int byteSize) {
    }

    boolean hasVelocity() {
        return velocityOffset >= MIN_STRIDE
                && velocityOffset + VELOCITY_BYTES <= vertexStride
                && velocityAttributeName != null;
    }

    boolean canWriteIrisExt() {
        return vertexStride >= DEFAULT_ENTITY_STRIDE;
    }

    /**
     * 纯函数：从顶点总字节数与属性列表解析最终布局。
     * 若检测到 {@code at_velocity} / {@code irisExt_velocity} 且偏移与字节宽度有效（>= 12B），
     * 则标记为启用逐顶点速度输出；否则仅保留合法步长。
     */
    static IrisVertexLayout inspectFormat(int vertexSize, List<ElementSpec> elements) {
        if (vertexSize < MIN_STRIDE) {
            return DEFAULT;
        }
        if (elements != null && !elements.isEmpty()) {
            for (String candidate : VELOCITY_ATTRIBUTE_NAMES) {
                for (ElementSpec spec : elements) {
                    if (spec == null || !candidate.equals(spec.name())) {
                        continue;
                    }
                    if (spec.offset() >= MIN_STRIDE
                            && spec.byteSize() >= VELOCITY_BYTES
                            && spec.offset() + VELOCITY_BYTES <= vertexSize) {
                        return new IrisVertexLayout(vertexSize, spec.offset(), spec.name());
                    }
                }
            }
        }
        return new IrisVertexLayout(vertexSize, -1, null);
    }

    /**
     * 探测当前运行环境中的 {@code IrisVertexFormats.ENTITY} 布局。
     * 未安装 Iris 时静默回退至默认 56B 布局。
     */
    static IrisVertexLayout resolve() {
        try {
            Class<?> irisFormats = Class.forName("net.irisshaders.iris.vertices.IrisVertexFormats");
            Object entityFormat = irisFormats.getField("ENTITY").get(null);
            return resolveFromFormatObject(entityFormat);
        } catch (ClassNotFoundException ignored) {
            return DEFAULT;
        } catch (ReflectiveOperationException | RuntimeException e) {
            if (WARNED_RESOLVE.compareAndSet(false, true)) {
                LOGGER.warn("读取 IrisVertexFormats.ENTITY 顶点布局失败，回退默认值 {} 字节",
                        DEFAULT_ENTITY_STRIDE, e);
            }
            return DEFAULT;
        }
    }

    /** 通过反射读取任意 MC 版本的 {@code VertexFormat} 对象（blaze3d 或 renderpearl）。 */
    static IrisVertexLayout resolveFromFormatObject(Object formatObject) {
        if (formatObject == null) {
            return DEFAULT;
        }
        try {
            Method getVertexSize = formatObject.getClass().getMethod("getVertexSize");
            Object sizeValue = getVertexSize.invoke(formatObject);
            if (!(sizeValue instanceof Integer vertexSize) || vertexSize < MIN_STRIDE) {
                return DEFAULT;
            }
            List<ElementSpec> specs = readElementSpecsReflectively(formatObject);
            return inspectFormat(vertexSize, specs);
        } catch (ReflectiveOperationException | RuntimeException e) {
            if (WARNED_RESOLVE.compareAndSet(false, true)) {
                LOGGER.warn("解析 Iris 顶点格式元素失败，回退默认值 {} 字节", DEFAULT_ENTITY_STRIDE, e);
            }
            return DEFAULT;
        }
    }

    private static List<ElementSpec> readElementSpecsReflectively(Object formatObject) {
        Class<?> cls = formatObject.getClass();
        Method getElements = findNoArgMethod(cls, "getElements");
        if (getElements == null) {
            return List.of();
        }
        Object rawElements;
        try {
            rawElements = getElements.invoke(formatObject);
        } catch (ReflectiveOperationException e) {
            return List.of();
        }
        if (!(rawElements instanceof List<?> elements) || elements.isEmpty()) {
            return List.of();
        }

        Method getElementName = findSingleArgMethod(cls, "getElementName");
        Method getElementAttributeNames = findNoArgMethod(cls, "getElementAttributeNames");
        Method getOffset = findSingleArgMethod(cls, "getOffset");
        List<String> namesFallback = null;
        if (getElementName == null && getElementAttributeNames != null) {
            try {
                Object rawNames = getElementAttributeNames.invoke(formatObject);
                if (rawNames instanceof List<?> list) {
                    namesFallback = new ArrayList<>(list.size());
                    for (Object item : list) {
                        namesFallback.add(item != null ? item.toString() : null);
                    }
                }
            } catch (ReflectiveOperationException ignored) {
                namesFallback = null;
            }
        }

        List<ElementSpec> specs = new ArrayList<>(elements.size());
        for (int i = 0; i < elements.size(); i++) {
            Object el = elements.get(i);
            if (el == null) {
                continue;
            }
            String name = null;
            if (getElementName != null) {
                try {
                    Object n = getElementName.invoke(formatObject, el);
                    name = n != null ? n.toString() : null;
                } catch (ReflectiveOperationException ignored) {
                    name = null;
                }
            } else if (namesFallback != null && i < namesFallback.size()) {
                name = namesFallback.get(i);
            }
            if (name == null) {
                continue;
            }
            int offset = -1;
            if (getOffset != null) {
                try {
                    Object off = getOffset.invoke(formatObject, el);
                    if (off instanceof Integer intOff) {
                        offset = intOff;
                    }
                } catch (ReflectiveOperationException ignored) {
                    offset = -1;
                }
            }
            int byteSize = readElementByteSize(el);
            if (offset >= 0 && byteSize > 0) {
                specs.add(new ElementSpec(name, offset, byteSize));
            }
        }
        return specs;
    }

    private static int readElementByteSize(Object element) {
        Method byteSize = findNoArgMethod(element.getClass(), "byteSize");
        if (byteSize == null) {
            return -1;
        }
        try {
            Object value = byteSize.invoke(element);
            return value instanceof Integer size ? size : -1;
        } catch (ReflectiveOperationException ignored) {
            return -1;
        }
    }

    private static Method findNoArgMethod(Class<?> cls, String name) {
        try {
            return cls.getMethod(name);
        } catch (NoSuchMethodException ignored) {
            return null;
        }
    }

    private static Method findSingleArgMethod(Class<?> cls, String name) {
        for (Method method : cls.getMethods()) {
            if (method.getName().equals(name) && method.getParameterCount() == 1) {
                return method;
            }
        }
        return null;
    }
}
