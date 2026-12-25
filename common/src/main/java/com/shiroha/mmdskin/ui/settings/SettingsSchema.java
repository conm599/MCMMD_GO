/* 文件职责：声明式定义 MMD 自研设置界面的全部页签、分组、设置项、默认值、依赖关系与提示文案。 */
package com.shiroha.mmdskin.ui.settings;

import com.shiroha.mmdskin.config.ConfigData;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.function.BiConsumer;
import java.util.function.Function;
import java.util.function.Predicate;

public final class SettingsSchema {
    private SettingsSchema() {
    }

    public enum ItemType {
        BOOL,
        ENUM,
        NUMBER
    }

    public record EnumOption(String value, String label) {
    }

    public record SettingTab(String id, String name, boolean specialMobList, List<SettingGroup> groups) {
        public List<SettingItem> allItems() {
            ArrayList<SettingItem> list = new ArrayList<>();
            for (SettingGroup group : groups) {
                list.addAll(group.items());
            }
            return list;
        }
    }

    public record SettingGroup(String name, List<SettingItem> items) {
    }

    public static final class SettingItem {
        public final String key;
        public final String label;
        public final String hint;
        public final String warning;
        public final ItemType type;
        public final boolean basic;
        public final boolean experimental;
        public final boolean affectsQualityPreset;
        public final Object defaultValue;
        public final double min;
        public final double max;
        public final double step;
        public final int decimals;
        public final String unit;
        public final List<EnumOption> options;
        public final Predicate<ConfigData> enabledWhen;
        public final String dependsHint;
        public final Function<ConfigData, Object> getter;
        public final BiConsumer<ConfigData, Object> setter;
        public SettingTab tab;

        private SettingItem(
                String key, String label, String hint, String warning,
                ItemType type, boolean basic, boolean experimental, boolean affectsQualityPreset,
                Object defaultValue, double min, double max, double step, int decimals, String unit,
                List<EnumOption> options, Predicate<ConfigData> enabledWhen, String dependsHint,
                Function<ConfigData, Object> getter, BiConsumer<ConfigData, Object> setter) {
            this.key = key;
            this.label = label;
            this.hint = hint;
            this.warning = warning;
            this.type = type;
            this.basic = basic;
            this.experimental = experimental;
            this.affectsQualityPreset = affectsQualityPreset;
            this.defaultValue = defaultValue;
            this.min = min;
            this.max = max;
            this.step = step;
            this.decimals = decimals;
            this.unit = unit;
            this.options = options == null ? List.of() : options;
            this.enabledWhen = enabledWhen;
            this.dependsHint = dependsHint;
            this.getter = getter;
            this.setter = setter;
        }

        public Object get(ConfigData data) {
            return getter.apply(data);
        }

        public void set(ConfigData data, Object value) {
            setter.accept(data, value);
        }

        public boolean isActive(ConfigData data) {
            return enabledWhen == null || enabledWhen.test(data);
        }

        public boolean isModified(ConfigData data) {
            Object current = get(data);
            if (type == ItemType.NUMBER && current instanceof Number c && defaultValue instanceof Number d) {
                return Math.abs(c.doubleValue() - d.doubleValue()) > 1e-5;
            }
            return !String.valueOf(current).equals(String.valueOf(defaultValue));
        }

        public String formatValue(Object value) {
            if (type == ItemType.BOOL) {
                return Boolean.TRUE.equals(value) ? "是" : "否";
            }
            if (type == ItemType.ENUM) {
                String raw = String.valueOf(value);
                for (EnumOption option : options) {
                    if (option.value().equals(raw)) {
                        return option.label();
                    }
                }
                return raw;
            }
            if (value instanceof Number num) {
                String fmt = String.format(Locale.ROOT, "%." + decimals + "f", num.doubleValue());
                return unit == null || unit.isEmpty() ? fmt : fmt + unit;
            }
            return String.valueOf(value);
        }

        public String formatNumberInput(Object value) {
            if (value instanceof Number num) {
                return String.format(Locale.ROOT, "%." + decimals + "f", num.doubleValue());
            }
            return String.valueOf(value);
        }

        public boolean matchesSearch(String queryLower) {
            if (queryLower == null || queryLower.isEmpty()) {
                return true;
            }
            String haystack = (label + " " + (hint == null ? "" : hint) + " "
                    + (tab == null ? "" : tab.name()) + " " + key).toLowerCase(Locale.ROOT);
            return haystack.contains(queryLower);
        }

        public static SettingItem bool(
                String key, String label, String hint, String warning,
                boolean basic, boolean experimental, boolean affectsQuality,
                boolean def, Predicate<ConfigData> enabledWhen, String dependsHint,
                Function<ConfigData, Boolean> getter, BiConsumer<ConfigData, Boolean> setter) {
            return new SettingItem(key, label, hint, warning, ItemType.BOOL, basic, experimental, affectsQuality,
                    def, 0, 1, 1, 0, "", List.of(), enabledWhen, dependsHint,
                    d -> getter.apply(d), (d, v) -> setter.accept(d, Boolean.TRUE.equals(v)));
        }

        public static SettingItem intNum(
                String key, String label, String hint,
                boolean basic, boolean experimental, boolean affectsQuality,
                int def, int min, int max, int step, String unit,
                Predicate<ConfigData> enabledWhen, String dependsHint,
                Function<ConfigData, Integer> getter, BiConsumer<ConfigData, Integer> setter) {
            return new SettingItem(key, label, hint, null, ItemType.NUMBER, basic, experimental, affectsQuality,
                    def, min, max, step, 0, unit, List.of(), enabledWhen, dependsHint,
                    d -> getter.apply(d), (d, v) -> setter.accept(d, (int) Math.round(toDouble(v, def))));
        }

        public static SettingItem floatNum(
                String key, String label, String hint,
                boolean basic, boolean experimental, boolean affectsQuality,
                float def, float min, float max, float step, int decimals, String unit,
                Predicate<ConfigData> enabledWhen, String dependsHint,
                Function<ConfigData, Float> getter, BiConsumer<ConfigData, Float> setter) {
            return new SettingItem(key, label, hint, null, ItemType.NUMBER, basic, experimental, affectsQuality,
                    def, min, max, step, decimals, unit, List.of(), enabledWhen, dependsHint,
                    d -> getter.apply(d), (d, v) -> setter.accept(d, (float) toDouble(v, def)));
        }

        public static SettingItem enumChoice(
                String key, String label, String hint,
                boolean basic, boolean experimental, boolean affectsQuality,
                String def, List<EnumOption> options,
                Predicate<ConfigData> enabledWhen, String dependsHint,
                Function<ConfigData, String> getter, BiConsumer<ConfigData, String> setter) {
            return new SettingItem(key, label, hint, null, ItemType.ENUM, basic, experimental, affectsQuality,
                    def, 0, 1, 1, 0, "", options, enabledWhen, dependsHint,
                    d -> getter.apply(d), (d, v) -> setter.accept(d, String.valueOf(v)));
        }

        private static double toDouble(Object v, double fallback) {
            if (v instanceof Number n) {
                double d = n.doubleValue();
                return Double.isFinite(d) ? d : fallback;
            }
            return fallback;
        }
    }

    public static List<SettingTab> buildTabs() {
        List<SettingTab> tabs = new ArrayList<>();

        tabs.add(new SettingTab("render", "渲染设置", false, List.of(
                new SettingGroup("光照与蒙皮", List.of(
                        SettingItem.bool("lightingEnabled", "启用模型光照", "根据游戏内亮度调整模型明暗。", null,
                                true, false, false, true, null, null,
                                d -> d.lightingEnabled, (d, v) -> d.lightingEnabled = v),
                        SettingItem.bool("gpuSkinningEnabled", "GPU 蒙皮", "将骨骼蒙皮计算交由显卡完成，显著提升帧率。", null,
                                true, false, true, true, null, null,
                                d -> d.gpuSkinningEnabled, (d, v) -> d.gpuSkinningEnabled = v),
                        SettingItem.floatNum("modelEmission", "模型自发光 / 夜间补光", "抬高暗处与夜间的角色亮度，保留 3渲2 立体层次（建议开启光影时调整为 0）。",
                                true, false, false, 0.0f, 0.0f, 1.0f, 0.05f, 2, "",
                                null, null,
                                d -> d.modelEmission, (d, v) -> d.modelEmission = v)
                )),
                new SettingGroup("第一人称", List.of(
                        SettingItem.bool("firstPersonModelEnabled", "第一人称模型显示", "低头时在第一人称视角显示自身 MMD 模型身体。", null,
                                true, false, false, false, null, null,
                                d -> d.firstPersonModelEnabled, (d, v) -> d.firstPersonModelEnabled = v),
                        SettingItem.bool("firstPersonHeadFollowEnabled", "完全跟随头部运动", null,
                                "开启后，角色动作歪头以及死亡布娃娃翻滚会导致第一人称视角剧烈晃动 / 倒转。",
                                false, false, false, false, null, null,
                                d -> d.firstPersonHeadFollowEnabled, (d, v) -> d.firstPersonHeadFollowEnabled = v),
                        SettingItem.floatNum("firstPersonCameraForwardOffset", "第一人称相机前后偏移", "调整相机相对头部的 Z 轴前后位置。",
                                false, false, false, 0.0f, -2.0f, 2.0f, 0.005f, 3, "",
                                null, null,
                                d -> d.firstPersonCameraForwardOffset, (d, v) -> d.firstPersonCameraForwardOffset = v),
                        SettingItem.floatNum("firstPersonCameraVerticalOffset", "第一人称相机上下偏移", "调整相机相对头部的 Y 轴上下位置。",
                                false, false, false, 0.0f, -2.0f, 2.0f, 0.005f, 3, "",
                                null, null,
                                d -> d.firstPersonCameraVerticalOffset, (d, v) -> d.firstPersonCameraVerticalOffset = v),
                        SettingItem.bool("firstPersonNeckCutEnabled", "手动脖子切割平面", "替代自动骨骼权重隐藏，按指定高度裁切头部。", null,
                                false, false, false, false, null, null,
                                d -> d.firstPersonNeckCutEnabled, (d, v) -> d.firstPersonNeckCutEnabled = v),
                        SettingItem.floatNum("firstPersonNeckCutOffset", "脖子切割平面高度", "仅在开启「手动脖子切割平面」时生效。",
                                false, false, false, 0.0f, -4.0f, 4.0f, 0.01f, 3, "",
                                d -> d.firstPersonNeckCutEnabled, "未生效",
                                d -> d.firstPersonNeckCutOffset, (d, v) -> d.firstPersonNeckCutOffset = v),
                        SettingItem.bool("modelHeightArmReachEnabled", "按模型身高缩放交互距离", "根据模型身高与臂长缩放第一人称与服务端触及距离。", null,
                                false, false, false, false, null, null,
                                d -> d.modelHeightArmReachEnabled, (d, v) -> d.modelHeightArmReachEnabled = v)
                ))
        )));

        tabs.add(new SettingTab("perf", "性能设置", false, List.of(
                new SettingGroup("预算与距离", List.of(
                        SettingItem.bool("highPrecisionModelLimitEnabled", "同屏高精度上限", "超过上限的远距角色按距离递增降频，不会直接消失。", null,
                                true, true, true, true, null, null,
                                d -> d.highPrecisionModelLimitEnabled, (d, v) -> d.highPrecisionModelLimitEnabled = v),
                        SettingItem.intNum("highPrecisionModelLimit", "高精度模型数量上限", "本地玩家永远优先；超出数量后自动拉大更新间隔。",
                                false, true, true, 16, 1, 64, 1, " 个",
                                d -> d.highPrecisionModelLimitEnabled, "未生效",
                                d -> d.highPrecisionModelLimit, (d, v) -> d.highPrecisionModelLimit = v),
                        SettingItem.bool("frustumCullingEnabled", "视锥体剔除", "跳过视野范围外模型的更新（豁免第一人称与尸体交接）。", null,
                                true, true, true, true, null, null,
                                d -> d.frustumCullingEnabled, (d, v) -> d.frustumCullingEnabled = v),
                        SettingItem.intNum("modelPoolMaxCount", "模型池缓存上限", "内存/显存中保留的最大已加载模型数量。",
                                false, false, false, 20, 4, 128, 1, "",
                                null, null,
                                d -> d.modelPoolMaxCount, (d, v) -> d.modelPoolMaxCount = v),
                        SettingItem.intNum("maxVisibleModelsPerFrame", "每帧最大可见模型数", "超出该数量的远距模型不再提交绘制。",
                                true, false, true, 20, 1, 128, 1, "",
                                null, null,
                                d -> d.maxVisibleModelsPerFrame, (d, v) -> d.maxVisibleModelsPerFrame = v),
                        SettingItem.floatNum("modelLoadMaxDistance", "模型加载距离闸门", "0 = 不限制；超过距离且尚未加载时不触发加载。",
                                false, false, true, 64.0f, 0.0f, 256.0f, 4.0f, 0, " 格",
                                null, null,
                                d -> d.modelLoadMaxDistance, (d, v) -> d.modelLoadMaxDistance = v),
                        SettingItem.intNum("textureCacheBudgetMB", "纹理缓存预算", "显存中缓存的贴图最大占用上限。",
                                false, false, false, 256, 64, 2048, 32, " MB",
                                null, null,
                                d -> d.textureCacheBudgetMB, (d, v) -> d.textureCacheBudgetMB = v)
                )),
                new SettingGroup("动画降频", List.of(
                        SettingItem.enumChoice("lodPreset", "远距 LOD 预设", "根据相机距离降低动画与物理更新频率；微调下方参数后自动保留手动值。",
                                true, true, true, "BALANCED",
                                List.of(
                                        new EnumOption("OFF", "关闭"),
                                        new EnumOption("BALANCED", "均衡"),
                                        new EnumOption("AGGRESSIVE", "激进")
                                ),
                                null, null,
                                d -> SettingsPresets.detectLodPreset(d).id(),
                                (d, v) -> SettingsPresets.applyLodPreset(d, SettingsPresets.LodPreset.fromId(v))),
                        SettingItem.floatNum("animationLodMediumDistance", "中距降频起始距离", "超过该距离按中距间隔更新动画。",
                                false, false, true, 24.0f, 4.0f, 128.0f, 2.0f, 0, " 格",
                                null, null,
                                d -> d.animationLodMediumDistance, (d, v) -> d.animationLodMediumDistance = v),
                        SettingItem.intNum("animationLodMediumUpdateInterval", "中距更新间隔", "每 N 帧推进一次动画（自动累计时间防止变慢）。",
                                false, false, true, 2, 1, 8, 1, " 帧",
                                null, null,
                                d -> d.animationLodMediumUpdateInterval, (d, v) -> d.animationLodMediumUpdateInterval = v),
                        SettingItem.floatNum("animationLodFarDistance", "远距降频起始距离", "超过该距离按远距间隔更新动画。",
                                false, false, true, 48.0f, 8.0f, 192.0f, 4.0f, 0, " 格",
                                null, null,
                                d -> d.animationLodFarDistance, (d, v) -> d.animationLodFarDistance = v),
                        SettingItem.intNum("animationLodFarUpdateInterval", "远距更新间隔", "每 N 帧推进一次动画（自动累计时间防止变慢）。",
                                false, false, true, 4, 1, 16, 1, " 帧",
                                null, null,
                                d -> d.animationLodFarUpdateInterval, (d, v) -> d.animationLodFarUpdateInterval = v)
                )),
                new SettingGroup("性能采样", List.of(
                        SettingItem.bool("performanceProfilingEnabled", "启用性能统计日志", "定期向日志输出帧耗时与资源占用统计。", null,
                                false, false, false, false, null, null,
                                d -> d.performanceProfilingEnabled, (d, v) -> d.performanceProfilingEnabled = v),
                        SettingItem.intNum("performanceLogIntervalSeconds", "统计输出间隔", "日志输出周期。",
                                false, false, false, 5, 1, 60, 1, " 秒",
                                d -> d.performanceProfilingEnabled, "未生效",
                                d -> d.performanceLogIntervalSeconds, (d, v) -> d.performanceLogIntervalSeconds = v)
                ))
        )));

        tabs.add(new SettingTab("toon", "卡通渲染设置", false, List.of(
                new SettingGroup("主开关与色阶", List.of(
                        SettingItem.bool("toonRenderingEnabled", "启用卡通渲染", "开启阶梯阴影、边缘光与描边效果。", null,
                                true, false, false, false, null, null,
                                d -> d.toonRenderingEnabled, (d, v) -> d.toonRenderingEnabled = v),
                        SettingItem.enumChoice("toonStyle", "渲染风格", "经典保留原有 3渲2 算法；二次元使用干净赛璐珞色块、暖色过渡带、贴图同色描边与太阳方向联动。",
                                true, false, false, "CLASSIC",
                                List.of(
                                        new EnumOption("CLASSIC", "经典"),
                                        new EnumOption("ANIME", "二次元")
                                ),
                                d -> d.toonRenderingEnabled, "未生效",
                                d -> d.toonStyle == 1 ? "ANIME" : "CLASSIC",
                                (d, v) -> d.toonStyle = "ANIME".equals(v) ? 1 : 0),
                        SettingItem.intNum("toonLevels", "色阶数量", "明暗分层的阶数（2-5，仅经典风格生效）。",
                                false, false, false, 4, 2, 5, 1, "",
                                d -> d.toonRenderingEnabled && d.toonStyle == 0, "仅经典生效",
                                d -> d.toonLevels, (d, v) -> d.toonLevels = v),
                        SettingItem.floatNum("toonRimPower", "边缘光锐度", "边缘光衰减指数。",
                                false, false, false, 5.6f, 0.1f, 10.0f, 0.1f, 1, "",
                                d -> d.toonRenderingEnabled, "未生效",
                                d -> d.toonRimPower, (d, v) -> d.toonRimPower = v),
                        SettingItem.floatNum("toonRimIntensity", "边缘光强度", "边缘光亮度。",
                                false, false, false, 0.02f, 0.0f, 1.0f, 0.01f, 2, "",
                                d -> d.toonRenderingEnabled, "未生效",
                                d -> d.toonRimIntensity, (d, v) -> d.toonRimIntensity = v)
                )),
                new SettingGroup("高光与描边", List.of(
                        SettingItem.floatNum("toonSpecularPower", "高光锐度", "高光边界锐度（1-128）。",
                                false, false, false, 96.0f, 1.0f, 128.0f, 1.0f, 0, "",
                                d -> d.toonRenderingEnabled, "未生效",
                                d -> d.toonSpecularPower, (d, v) -> d.toonSpecularPower = v),
                        SettingItem.floatNum("toonSpecularIntensity", "高光强度", "高光亮度。",
                                false, false, false, 0.015f, 0.0f, 1.0f, 0.005f, 3, "",
                                d -> d.toonRenderingEnabled, "未生效",
                                d -> d.toonSpecularIntensity, (d, v) -> d.toonSpecularIntensity = v),
                        SettingItem.bool("toonOutlineEnabled", "启用描边", "绘制模型外轮廓线。", null,
                                false, false, false, false,
                                d -> d.toonRenderingEnabled, "未生效",
                                d -> d.toonOutlineEnabled, (d, v) -> d.toonOutlineEnabled = v),
                        SettingItem.floatNum("toonOutlineWidth", "描边宽度", "外轮廓线粗细。",
                                false, false, false, 0.0022f, 0.001f, 0.02f, 0.0005f, 4, "",
                                d -> d.toonRenderingEnabled && d.toonOutlineEnabled, "未生效",
                                d -> d.toonOutlineWidth, (d, v) -> d.toonOutlineWidth = v)
                )),
                new SettingGroup("阴影与描边颜色", List.of(
                        SettingItem.floatNum("toonShadowR", "阴影红 (R)", null, false, false, false, 0.78f, 0.0f, 1.0f, 0.01f, 2, "",
                                d -> d.toonRenderingEnabled, "未生效", d -> d.toonShadowR, (d, v) -> d.toonShadowR = v),
                        SettingItem.floatNum("toonShadowG", "阴影绿 (G)", null, false, false, false, 0.84f, 0.0f, 1.0f, 0.01f, 2, "",
                                d -> d.toonRenderingEnabled, "未生效", d -> d.toonShadowG, (d, v) -> d.toonShadowG = v),
                        SettingItem.floatNum("toonShadowB", "阴影蓝 (B)", null, false, false, false, 0.94f, 0.0f, 1.0f, 0.01f, 2, "",
                                d -> d.toonRenderingEnabled, "未生效", d -> d.toonShadowB, (d, v) -> d.toonShadowB = v),
                        SettingItem.floatNum("toonOutlineR", "描边红 (R)", null, false, false, false, 0.06f, 0.0f, 1.0f, 0.01f, 2, "",
                                d -> d.toonRenderingEnabled && d.toonOutlineEnabled, "未生效", d -> d.toonOutlineR, (d, v) -> d.toonOutlineR = v),
                        SettingItem.floatNum("toonOutlineG", "描边绿 (G)", null, false, false, false, 0.08f, 0.0f, 1.0f, 0.01f, 2, "",
                                d -> d.toonRenderingEnabled && d.toonOutlineEnabled, "未生效", d -> d.toonOutlineG, (d, v) -> d.toonOutlineG = v),
                        SettingItem.floatNum("toonOutlineB", "描边蓝 (B)", null, false, false, false, 0.12f, 0.0f, 1.0f, 0.01f, 2, "",
                                d -> d.toonRenderingEnabled && d.toonOutlineEnabled, "未生效", d -> d.toonOutlineB, (d, v) -> d.toonOutlineB = v)
                ))
        )));

        tabs.add(new SettingTab("physics", "物理引擎设置（Bullet3）", false, List.of(
                new SettingGroup("主控与预算", List.of(
                        SettingItem.bool("physicsEnabled", "启用物理模拟", "控制头发、裙摆、饰品等次级物理。", null,
                                true, false, false, true, null, null,
                                d -> d.physicsEnabled, (d, v) -> d.physicsEnabled = v),
                        SettingItem.intNum("maxPhysicsModelsPerFrame", "每帧最大物理模型数", "超出预算的远距模型关闭次级物理。",
                                false, false, true, 10, 1, 64, 1, "",
                                d -> d.physicsEnabled, "未生效",
                                d -> d.maxPhysicsModelsPerFrame, (d, v) -> d.maxPhysicsModelsPerFrame = v),
                        SettingItem.floatNum("physicsLodMaxDistance", "物理生效距离", "0 = 不限制；超过距离关闭头发/裙摆物理。",
                                false, false, true, 24.0f, 0.0f, 128.0f, 2.0f, 0, " 格",
                                d -> d.physicsEnabled, "未生效",
                                d -> d.physicsLodMaxDistance, (d, v) -> d.physicsLodMaxDistance = v),
                        SettingItem.floatNum("physicsSpringBaselineOffset", "物理蓬松度偏移", "以 60 帧为 0 点，负值偏垂，正值更蓬松。",
                                false, false, false, 0.0f, -45.0f, 60.0f, 1.0f, 0, "",
                                d -> d.physicsEnabled, "未生效",
                                d -> d.physicsSpringBaselineOffset, (d, v) -> d.physicsSpringBaselineOffset = v)
                )),
                new SettingGroup("求解与限速", List.of(
                        SettingItem.floatNum("physicsGravityY", "重力加速度", "Y 轴重力强度。",
                                false, false, false, -98.0f, -200.0f, 0.0f, 1.0f, 0, "",
                                d -> d.physicsEnabled, "未生效",
                                d -> d.physicsGravityY, (d, v) -> d.physicsGravityY = v),
                        SettingItem.floatNum("physicsFps", "物理模拟频率", "固定步进频率。",
                                false, false, false, 60.0f, 30.0f, 120.0f, 10.0f, 0, " FPS",
                                d -> d.physicsEnabled, "未生效",
                                d -> d.physicsFps, (d, v) -> d.physicsFps = v),
                        SettingItem.intNum("physicsMaxSubstepCount", "最大子步数", "单帧允许的最大物理子步数量。",
                                false, false, false, 5, 1, 15, 1, "",
                                d -> d.physicsEnabled, "未生效",
                                d -> d.physicsMaxSubstepCount, (d, v) -> d.physicsMaxSubstepCount = v),
                        SettingItem.floatNum("physicsInertiaStrength", "惯性强度", "运动时传递给头发/裙摆的惯性系数。",
                                false, false, false, 0.5f, 0.0f, 2.0f, 0.05f, 2, "",
                                d -> d.physicsEnabled, "未生效",
                                d -> d.physicsInertiaStrength, (d, v) -> d.physicsInertiaStrength = v),
                        SettingItem.floatNum("physicsMaxLinearVelocity", "最大线速度", "限制刚体线速度防止爆炸。",
                                false, false, false, 20.0f, 1.0f, 100.0f, 1.0f, 0, "",
                                d -> d.physicsEnabled, "未生效",
                                d -> d.physicsMaxLinearVelocity, (d, v) -> d.physicsMaxLinearVelocity = v),
                        SettingItem.floatNum("physicsMaxAngularVelocity", "最大角速度", "限制刚体角速度防止抽搐。",
                                false, false, false, 20.0f, 1.0f, 100.0f, 1.0f, 0, "",
                                d -> d.physicsEnabled, "未生效",
                                d -> d.physicsMaxAngularVelocity, (d, v) -> d.physicsMaxAngularVelocity = v)
                )),
                new SettingGroup("防穿模与稳定性", List.of(
                        SettingItem.bool("physicsJointsEnabled", "启用关节约束", null, null,
                                false, false, false, true, d -> d.physicsEnabled, "未生效",
                                d -> d.physicsJointsEnabled, (d, v) -> d.physicsJointsEnabled = v),
                        SettingItem.bool("physicsKinematicFilter", "运动学过滤", "忽略运动学刚体之间的多余碰撞。", null,
                                false, false, false, true, d -> d.physicsEnabled, "未生效",
                                d -> d.physicsKinematicFilter, (d, v) -> d.physicsKinematicFilter = v),
                        SettingItem.bool("physicsIdleStabilizeEnabled", "静止防抖稳定", "待机静止时抑制微抖并休眠省电。", null,
                                false, false, false, true, d -> d.physicsEnabled, "未生效",
                                d -> d.physicsIdleStabilizeEnabled, (d, v) -> d.physicsIdleStabilizeEnabled = v),
                        SettingItem.bool("physicsGlobalCollisionEnabled", "身体全局防穿模", "用躯干/手臂/腿部胶囊抵开衣物和长发。", null,
                                false, false, false, true, d -> d.physicsEnabled, "未生效",
                                d -> d.physicsGlobalCollisionEnabled, (d, v) -> d.physicsGlobalCollisionEnabled = v),
                        SettingItem.bool("physicsClothLegCollisionEnabled", "衣物防腿穿模", "物理步进后抵开穿入腿部的裙摆刚体。", null,
                                false, false, false, false, d -> d.physicsEnabled, "未生效",
                                d -> d.physicsClothLegCollisionEnabled, (d, v) -> d.physicsClothLegCollisionEnabled = v),
                        SettingItem.bool("physicsArmAvoidanceEnabled", "手臂自动避让", "防止手臂/手掌穿入躯干或裙摆。", null,
                                false, false, false, false, d -> d.physicsEnabled, "未生效",
                                d -> d.physicsArmAvoidanceEnabled, (d, v) -> d.physicsArmAvoidanceEnabled = v),
                        SettingItem.floatNum("physicsArmAvoidanceDistance", "手臂避让距离偏移", "额外避让间距。",
                                false, false, false, 0.60f, -0.35f, 0.80f, 0.05f, 2, "",
                                d -> d.physicsEnabled && d.physicsArmAvoidanceEnabled, "未生效",
                                d -> d.physicsArmAvoidanceDistance, (d, v) -> d.physicsArmAvoidanceDistance = v),
                        SettingItem.bool("physicsSoftSolverEnabled", "柔顺消抖求解器", "关闭 = 标准防穿模求解器（默认）。", null,
                                false, false, false, false, d -> d.physicsEnabled, "未生效",
                                d -> d.physicsSoftSolverEnabled, (d, v) -> d.physicsSoftSolverEnabled = v),
                        SettingItem.bool("physicsDebugLog", "物理调试日志", "输出物理步进调试信息。", null,
                                false, false, false, false, d -> d.physicsEnabled, "未生效",
                                d -> d.physicsDebugLog, (d, v) -> d.physicsDebugLog = v)
                ))
        )));

        tabs.add(new SettingTab("debug", "调试设置", false, List.of(
                new SettingGroup("调试工具", List.of(
                        SettingItem.bool("debugHudEnabled", "调试 HUD 叠加层", "在屏幕显示 MMD 运行时与帧率信息。", null,
                                false, false, false, false, null, null,
                                d -> d.debugHudEnabled, (d, v) -> d.debugHudEnabled = v),
                        SettingItem.intNum("debugRapidDeathCount", "连续死亡压测次数", "保存时若 > 0 会触发一次连续死亡压测并自动归零。",
                                false, true, false, 0, 0, 50, 1, " 次",
                                null, null,
                                d -> d.debugRapidDeathCount, (d, v) -> d.debugRapidDeathCount = v)
                ))
        )));

        tabs.add(new SettingTab("vr", "VR 联动设置", false, List.of(
                new SettingGroup("Vivecraft", List.of(
                        SettingItem.bool("vrEnabled", "启用 VR 联动", "开启 Vivecraft 手部与头部追踪联动。", null,
                                false, false, false, false, null, null,
                                d -> d.vrEnabled, (d, v) -> d.vrEnabled = v),
                        SettingItem.floatNum("vrArmIKStrength", "VR 手臂 IK 强度", "手臂追踪权重。",
                                false, false, false, 1.0f, 0.0f, 1.0f, 0.05f, 2, "",
                                d -> d.vrEnabled, "未生效",
                                d -> d.vrArmIKStrength, (d, v) -> d.vrArmIKStrength = v)
                ))
        )));

        tabs.add(new SettingTab("mob", "生物替换", true, List.of()));

        tabs.add(new SettingTab("ragdoll", "布娃娃系统", false, List.of(
                new SettingGroup("核心与保留策略", List.of(
                        SettingItem.bool("ragdollEnabled", "启用布娃娃系统", "死亡时用物理布娃娃替代原版倒地动画。", null,
                                true, false, false, true, null, null,
                                d -> d.ragdollEnabled, (d, v) -> d.ragdollEnabled = v),
                        SettingItem.enumChoice("corpseKeepMode", "尸体保留策略", "控制死亡尸体何时被清理。",
                                false, false, false, "NEARBY",
                                List.of(new EnumOption("NEARBY", "附近保留"), new EnumOption("SECONDS", "定时清理"), new EnumOption("FOREVER", "永久保留")),
                                d -> d.ragdollEnabled, "未生效",
                                d -> d.corpseKeepMode, (d, v) -> d.corpseKeepMode = v),
                        SettingItem.intNum("maxCorpses", "最大尸体数量", "超过数量时淘汰最早尸体。",
                                false, false, false, 2, 1, 64, 1, " 具",
                                d -> d.ragdollEnabled, "未生效",
                                d -> d.maxCorpses, (d, v) -> d.maxCorpses = v),
                        SettingItem.floatNum("corpseKeepRadius", "附近保留半径", "仅在「附近保留」模式下生效。",
                                false, false, false, 48.0f, 8.0f, 256.0f, 4.0f, 0, " 格",
                                d -> d.ragdollEnabled && "NEARBY".equals(d.corpseKeepMode), "未生效",
                                d -> (float) d.corpseKeepRadius, (d, v) -> d.corpseKeepRadius = v),
                        SettingItem.intNum("corpseKeepSeconds", "尸体保留秒数", "仅在「定时清理」模式下生效。",
                                false, false, false, 60, 5, 3600, 5, " 秒",
                                d -> d.ragdollEnabled && "SECONDS".equals(d.corpseKeepMode), "未生效",
                                d -> (int) d.corpseKeepSeconds, (d, v) -> d.corpseKeepSeconds = v),
                        SettingItem.bool("hideDeathPoof", "隐藏死亡白烟", null, null,
                                false, false, false, true, d -> d.ragdollEnabled, "未生效",
                                d -> d.hideDeathPoof, (d, v) -> d.hideDeathPoof = v),
                        SettingItem.bool("hijackDeathScreen", "接管死亡视角", "死亡后平滑观察倒地尸体。", null,
                                false, false, false, true, d -> d.ragdollEnabled, "未生效",
                                d -> d.hijackDeathScreen, (d, v) -> d.hijackDeathScreen = v)
                )),
                new SettingGroup("关节强度与随机物理", List.of(
                        SettingItem.floatNum("ragdollJointStrength", "关节强度", "1.20 = 标准手感，越大越僵硬（开启死亡物理随机时被随机区间覆盖）。",
                                false, false, false, 1.20f, 0.30f, 4.00f, 0.05f, 2, "",
                                d -> d.ragdollEnabled, "未生效",
                                d -> d.ragdollJointStrength, (d, v) -> d.ragdollJointStrength = v),
                        SettingItem.bool("ragdollRandomPhysicsEnabled", "死亡物理随机", "每次死亡在下方区间内随机抽取关节强度。", null,
                                false, false, false, true, d -> d.ragdollEnabled, "未生效",
                                d -> d.ragdollRandomPhysicsEnabled, (d, v) -> d.ragdollRandomPhysicsEnabled = v),
                        SettingItem.floatNum("ragdollRandomPhysicsMin", "死亡物理随机 · 最小值", "随机区间下限。",
                                false, false, false, 0.20f, 0.00f, 5.00f, 0.05f, 2, "",
                                d -> d.ragdollEnabled && d.ragdollRandomPhysicsEnabled, "未生效",
                                d -> d.ragdollRandomPhysicsMin, (d, v) -> d.ragdollRandomPhysicsMin = v),
                        SettingItem.floatNum("ragdollRandomPhysicsMax", "死亡物理随机 · 最大值", "随机区间上限。",
                                false, false, false, 1.70f, 0.00f, 5.00f, 0.05f, 2, "",
                                d -> d.ragdollEnabled && d.ragdollRandomPhysicsEnabled, "未生效",
                                d -> d.ragdollRandomPhysicsMax, (d, v) -> d.ragdollRandomPhysicsMax = v),
                        SettingItem.floatNum("ragdollDeathAnimSeconds", "死亡动作过渡时间", "启用布娃娃前先播多少秒死亡动作。",
                                false, false, false, 0.0f, 0.0f, 5.0f, 0.1f, 1, " 秒",
                                d -> d.ragdollEnabled, "未生效",
                                d -> d.ragdollDeathAnimSeconds, (d, v) -> d.ragdollDeathAnimSeconds = v),
                        SettingItem.intNum("ragdollPhysicsKeepSeconds", "物理保持时长", "倒地多久后强制冻结物理。",
                                false, false, false, 5, 5, 3600, 1, " 秒",
                                d -> d.ragdollEnabled, "未生效",
                                d -> d.ragdollPhysicsKeepSeconds, (d, v) -> d.ragdollPhysicsKeepSeconds = v)
                )),
                new SettingGroup("世界交互与表现", List.of(
                        SettingItem.bool("ragdollWorldInteractionEnabled", "布娃娃世界物理交互", "允许尸体互相堆叠并与方块、水流、爆炸和生物交互。",
                                "性能开销极高，请按配置量力开启。",
                                false, false, false, false, d -> d.ragdollEnabled, "未生效",
                                d -> d.ragdollWorldInteractionEnabled, (d, v) -> d.ragdollWorldInteractionEnabled = v),
                        SettingItem.enumChoice("ragdollWorldInteractionTier", "世界物理交互档位", "决定地形精度与求解器迭代次数。",
                                false, false, true, "MEDIUM",
                                List.of(new EnumOption("LOW", "低"), new EnumOption("MEDIUM", "中"), new EnumOption("HIGH", "高")),
                                d -> d.ragdollEnabled && d.ragdollWorldInteractionEnabled, "未生效",
                                d -> d.ragdollWorldInteractionTier, (d, v) -> d.ragdollWorldInteractionTier = v),
                        SettingItem.bool("ragdollAutoFreezeAndLodEnabled", "尸体自动冻结与降频", "倒地静止后提前冻结物理并启用降频。", null,
                                false, false, true, false, d -> d.ragdollEnabled, "未生效",
                                d -> d.ragdollAutoFreezeAndLodEnabled, (d, v) -> d.ragdollAutoFreezeAndLodEnabled = v),
                        SettingItem.bool("ragdollRandomPoseEnabled", "死亡随机姿势", null, null,
                                false, false, false, false, d -> d.ragdollEnabled, "未生效",
                                d -> d.ragdollRandomPoseEnabled, (d, v) -> d.ragdollRandomPoseEnabled = v),
                        SettingItem.bool("ragdollCloseEyesOnDeath", "死亡闭眼", "关闭 = 睁眼，开启 = 强制闭眼。", null,
                                false, false, false, false, d -> d.ragdollEnabled, "未生效",
                                d -> d.ragdollCloseEyesOnDeath, (d, v) -> d.ragdollCloseEyesOnDeath = v),
                        SettingItem.bool("ragdollForceCreateOnDeath", "死亡必建尸体", "死亡事件到达瞬间登记尸体，解决秒重生无尸体问题。", null,
                                false, false, false, false, d -> d.ragdollEnabled, "未生效",
                                d -> d.ragdollForceCreateOnDeath, (d, v) -> d.ragdollForceCreateOnDeath = v),
                        SettingItem.bool("ragdollBetaReloadPreserve", "测试版重载保留尸体", "重载资源后尝试保留并重建现存布娃娃。", null,
                                false, true, false, false, d -> d.ragdollEnabled, "未生效",
                                d -> d.ragdollBetaReloadPreserve, (d, v) -> d.ragdollBetaReloadPreserve = v)
                ))
        )));

        tabs.add(new SettingTab("shader", "光影兼容（测试/实验性）", false, List.of(
                new SettingGroup("Iris 实体管线 [测试 / 实验性]", List.of(
                        SettingItem.bool("irisShaderEntityCompatEnabled", "光影时走 Iris 实体管线",
                                "目前支持 Fabric 端；开启后角色吃光影光照与泛光，并自动停用卡通渲染与描边。",
                                "部分光影包（如 MakeUp）可能出现表面噪点或性能下降，出现问题请关闭。",
                                true, true, false, false, null, null,
                                d -> d.irisShaderEntityCompatEnabled, (d, v) -> d.irisShaderEntityCompatEnabled = v),
                        SettingItem.bool("irisSuppressVanillaShadow", "光影时隐藏原版方块人影",
                                "避免 Iris 阴影 pass 中出现史蒂夫方块人影。", null,
                                false, true, false, true, null, null,
                                d -> d.irisSuppressVanillaShadow, (d, v) -> d.irisSuppressVanillaShadow = v),
                        SettingItem.enumChoice("irisSamplingLod", "Iris 抽样 LOD",
                                "控制抽样刷新间隔与极小三角形剔除。",
                                false, true, true, "2",
                                List.of(new EnumOption("0", "关闭"), new EnumOption("1", "低"), new EnumOption("2", "中"), new EnumOption("3", "高")),
                                d -> d.irisShaderEntityCompatEnabled, "未生效",
                                d -> String.valueOf(d.irisSamplingLod),
                                (d, v) -> {
                                    try {
                                        d.irisSamplingLod = Math.clamp(Integer.parseInt(v), 0, 3);
                                    } catch (NumberFormatException ignored) {
                                        d.irisSamplingLod = 2;
                                    }
                                }),
                        SettingItem.bool("irisStaticSkipEnabled", "Iris 静态/慢动抽样复用",
                                "调试：抽样 LOD 关闭时隔帧复用上一帧 GPU 顶点缓冲。", null,
                                false, true, false, false,
                                d -> d.irisShaderEntityCompatEnabled, "未生效",
                                d -> d.irisStaticSkipEnabled, (d, v) -> d.irisStaticSkipEnabled = v)
                ))
        )));

        for (SettingTab tab : tabs) {
            for (SettingGroup group : tab.groups()) {
                for (SettingItem item : group.items()) {
                    item.tab = tab;
                }
            }
        }
        return tabs;
    }

    public static List<SettingItem> basicItems(List<SettingTab> tabs) {
        List<SettingItem> out = new ArrayList<>();
        for (SettingTab tab : tabs) {
            for (SettingItem item : tab.allItems()) {
                if (item.basic) {
                    out.add(item);
                }
            }
        }
        return out;
    }

    public static List<SettingItem> allItems(List<SettingTab> tabs) {
        List<SettingItem> out = new ArrayList<>();
        for (SettingTab tab : tabs) {
            out.addAll(tab.allItems());
        }
        return out;
    }
}
