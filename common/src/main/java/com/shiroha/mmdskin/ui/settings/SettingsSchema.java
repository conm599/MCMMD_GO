/* 文件职责：声明式定义 MMD GO 设置界面的全部页签、分组、设置项、默认值、依赖关系与简易/严谨双文案。 */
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

    public record EnumOption(String value, String label, String rigorousLabel) {
        public EnumOption(String value, String label) {
            this(value, label, label);
        }

        public String displayLabel(String itemKey, boolean simpleMode) {
            String key = "mmdskin.settings.item." + itemKey + ".opt." + value;
            return SettingsI18n.resolveMode(key, simpleMode, label, rigorousLabel);
        }
    }

    public record SettingTab(
            String id,
            String name,
            String rigorousName,
            boolean specialMobList,
            List<SettingGroup> groups) {
        public SettingTab(String id, String name, boolean specialMobList, List<SettingGroup> groups) {
            this(id, name, name, specialMobList, groups);
        }

        public String displayName(boolean simpleMode) {
            return SettingsI18n.resolveMode("mmdskin.settings.tab." + id, simpleMode, name, rigorousName);
        }

        public List<SettingItem> allItems() {
            ArrayList<SettingItem> list = new ArrayList<>();
            for (SettingGroup group : groups) {
                list.addAll(group.items());
            }
            return list;
        }
    }

    public record SettingGroup(String id, String name, String rigorousName, List<SettingItem> items) {
        public SettingGroup(String name, List<SettingItem> items) {
            this(name, name, name, items);
        }

        public SettingGroup(String id, String name, List<SettingItem> items) {
            this(id, name, name, items);
        }

        public String displayName(boolean simpleMode) {
            if (id == null || id.isEmpty()) {
                return simpleMode ? name : rigorousName;
            }
            return SettingsI18n.resolveMode("mmdskin.settings.group." + id, simpleMode, name, rigorousName);
        }
    }

    public static final class SettingItem {
        public final String key;
        public final String label;
        public final String hint;
        public final String warning;
        private String rigorousLabel;
        private String rigorousHint;
        private String rigorousWarning;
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
        private String rigorousDependsHint;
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
            this.rigorousLabel = label;
            this.rigorousHint = hint;
            this.rigorousWarning = warning;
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
            this.rigorousDependsHint = dependsHint;
            this.getter = getter;
            this.setter = setter;
        }

        private SettingItem rigorous(String rigorousLabel, String rigorousHint) {
            if (rigorousLabel != null && !rigorousLabel.isEmpty()) {
                this.rigorousLabel = rigorousLabel;
            }
            if (rigorousHint != null) {
                this.rigorousHint = rigorousHint;
            }
            return this;
        }

        private SettingItem rigorousWarning(String rigorousWarning) {
            this.rigorousWarning = rigorousWarning;
            return this;
        }

        private SettingItem rigorousDepends(String rigorousDependsHint) {
            this.rigorousDependsHint = rigorousDependsHint;
            return this;
        }

        public String displayLabel(boolean simpleMode) {
            return SettingsI18n.resolveMode(
                    "mmdskin.settings.item." + key + ".label", simpleMode, label, rigorousLabel);
        }

        public String displayHint(boolean simpleMode) {
            if ((hint == null || hint.isEmpty()) && (rigorousHint == null || rigorousHint.isEmpty())) {
                return "";
            }
            return SettingsI18n.resolveMode(
                    "mmdskin.settings.item." + key + ".hint", simpleMode, hint, rigorousHint);
        }

        public String displayWarning(boolean simpleMode) {
            if ((warning == null || warning.isEmpty()) && (rigorousWarning == null || rigorousWarning.isEmpty())) {
                return "";
            }
            return SettingsI18n.resolveMode(
                    "mmdskin.settings.item." + key + ".warning", simpleMode, warning, rigorousWarning);
        }

        public String displayDependsHint(boolean simpleMode) {
            if ((dependsHint == null || dependsHint.isEmpty())
                    && (rigorousDependsHint == null || rigorousDependsHint.isEmpty())) {
                return "";
            }
            return SettingsI18n.resolveMode(
                    "mmdskin.settings.item." + key + ".depends", simpleMode, dependsHint, rigorousDependsHint);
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
            return formatValue(value, true);
        }

        public String formatValue(Object value, boolean simpleMode) {
            if (type == ItemType.BOOL) {
                return Boolean.TRUE.equals(value)
                        ? SettingsI18n.resolve("mmdskin.settings.ui.yes", "是")
                        : SettingsI18n.resolve("mmdskin.settings.ui.no", "否");
            }
            if (type == ItemType.ENUM) {
                String raw = String.valueOf(value);
                for (EnumOption option : options) {
                    if (option.value().equals(raw)) {
                        return option.displayLabel(key, simpleMode);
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
            return matchesSearch(queryLower, true);
        }

        public boolean matchesSearch(String queryLower, boolean simpleMode) {
            if (queryLower == null || queryLower.isEmpty()) {
                return true;
            }
            String haystack = (displayLabel(simpleMode)
                    + " " + displayHint(simpleMode)
                    + " " + label
                    + " " + rigorousLabel
                    + " " + (hint == null ? "" : hint)
                    + " " + (rigorousHint == null ? "" : rigorousHint)
                    + " " + (tab == null ? "" : tab.displayName(simpleMode) + " " + tab.name() + " " + tab.rigorousName())
                    + " " + key).toLowerCase(Locale.ROOT);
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

        tabs.add(new SettingTab("render", "画面与视角", "渲染设置", false, List.of(
                new SettingGroup("interface", "界面与文案", "界面与本地化", List.of(
                        SettingItem.enumChoice("simpleTextMode", "文案风格",
                                "简易模式用直白好懂的说法，严谨模式显示完整技术术语。",
                                true, false, false, "SIMPLE",
                                List.of(
                                        new EnumOption("SIMPLE", "简易", "简易"),
                                        new EnumOption("RIGOROUS", "严谨", "严谨")
                                ),
                                null, null,
                                d -> d.simpleTextMode ? "SIMPLE" : "RIGOROUS",
                                (d, v) -> d.simpleTextMode = !"RIGOROUS".equals(v))
                                .rigorous("文案模式", "控制设置项说明文本的详细程度（简易白话 / 严谨工程术语）。")
                )),
                new SettingGroup("lighting", "明暗与亮度", "光照与蒙皮", List.of(
                        SettingItem.bool("lightingEnabled", "角色受光", "让角色跟着环境明暗变化，白天亮、夜里暗。", null,
                                true, false, false, true, null, null,
                                d -> d.lightingEnabled, (d, v) -> d.lightingEnabled = v)
                                .rigorous("启用模型光照", "根据游戏内光照贴图与实体亮度计算模型明暗。"),
                        SettingItem.bool("gpuSkinningEnabled", "显卡加速动作", "把模型动作计算交给显卡处理，通常更流畅。", null,
                                false, false, true, true, null, null,
                                d -> d.gpuSkinningEnabled, (d, v) -> d.gpuSkinningEnabled = v)
                                .rigorous("GPU 蒙皮", "将骨骼蒙皮计算交由顶点着色器完成，不可用时自动回退 CPU。"),
                        SettingItem.floatNum("modelEmission", "夜间补光", "让角色在黑夜或山洞里稍微更亮一点（开光影时建议调成 0）。",
                                true, false, false, 0.0f, 0.0f, 1.0f, 0.05f, 2, "",
                                null, null,
                                d -> d.modelEmission, (d, v) -> d.modelEmission = v)
                                .rigorous("模型自发光 / 夜间补光", "抬高暗处与夜间的角色亮度下限并保留 3渲2 立体层次（建议开启光影时调整为 0）。")
                )),
                new SettingGroup("first_person", "第一人称", "第一人称", List.of(
                        SettingItem.bool("firstPersonModelEnabled", "低头看见身体", "第一人称低头时能看到自己的角色身体。", null,
                                true, false, false, false, null, null,
                                d -> d.firstPersonModelEnabled, (d, v) -> d.firstPersonModelEnabled = v)
                                .rigorous("第一人称模型显示", "第一人称视角下渲染自身 MMD 模型身体并自动隐藏头部。"),
                        SettingItem.bool("firstPersonHeadFollowEnabled", "镜头跟着头歪", null,
                                "开启后，做动作歪头或倒地翻滚时画面会跟着晃动，容易头晕。",
                                false, false, false, false, null, null,
                                d -> d.firstPersonHeadFollowEnabled, (d, v) -> d.firstPersonHeadFollowEnabled = v)
                                .rigorous("完全跟随头部运动", null)
                                .rigorousWarning("开启后，角色动作歪头以及死亡布娃娃翻滚会导致第一人称视角剧烈晃动 / 倒转。"),
                        SettingItem.floatNum("firstPersonCameraForwardOffset", "视角前后位置", "调大往前移，调小往后移。",
                                false, false, false, 0.0f, -2.0f, 2.0f, 0.005f, 3, "",
                                null, null,
                                d -> d.firstPersonCameraForwardOffset, (d, v) -> d.firstPersonCameraForwardOffset = v)
                                .rigorous("第一人称相机前后偏移", "调整相机相对头骨基准位置的 Z 轴前后偏移量。"),
                        SettingItem.floatNum("firstPersonCameraVerticalOffset", "视角上下位置", "调大往上抬，调小往下压。",
                                false, false, false, 0.0f, -2.0f, 2.0f, 0.005f, 3, "",
                                null, null,
                                d -> d.firstPersonCameraVerticalOffset, (d, v) -> d.firstPersonCameraVerticalOffset = v)
                                .rigorous("第一人称相机上下偏移", "调整相机相对头骨基准位置的 Y 轴上下偏移量。"),
                        SettingItem.bool("firstPersonNeckCutEnabled", "手动隐藏头部高度", "自动隐藏领口不对时，可以自己定一条线切掉头部。", null,
                                false, false, false, false, null, null,
                                d -> d.firstPersonNeckCutEnabled, (d, v) -> d.firstPersonNeckCutEnabled = v)
                                .rigorous("手动脖子切割平面", "替代自动骨骼权重隐藏，按指定水平平面高度裁切头部顶点。"),
                        SettingItem.floatNum("firstPersonNeckCutOffset", "头部裁切高度", "需要先打开「手动隐藏头部高度」。",
                                false, false, false, 0.0f, -4.0f, 4.0f, 0.01f, 3, "",
                                d -> d.firstPersonNeckCutEnabled, "未开启",
                                d -> d.firstPersonNeckCutOffset, (d, v) -> d.firstPersonNeckCutOffset = v)
                                .rigorous("脖子切割平面高度", "相对脖子基准高度的 Y 轴偏移（仅在开启「手动脖子切割平面」时生效）。")
                                .rigorousDepends("未生效"),
                        SettingItem.bool("modelHeightArmReachEnabled", "按身高调伸手距离", "高个子模型摸得更远，矮个子模型更近（默认保持原版距离）。", null,
                                false, false, false, false, null, null,
                                d -> d.modelHeightArmReachEnabled, (d, v) -> d.modelHeightArmReachEnabled = v)
                                .rigorous("按模型身高缩放交互距离", "根据已加载模型的身高与臂长比例缩放第一人称与服务端触及距离。")
                ))
        )));

        tabs.add(new SettingTab("perf", "流畅度", "性能设置", false, List.of(
                new SettingGroup("budget", "数量与距离限制", "预算与距离", List.of(
                        SettingItem.bool("highPrecisionModelLimitEnabled", "远人自动省电", "人太多时自动让远处的人动作更新慢一点，但不会消失。", null,
                                false, true, true, true, null, null,
                                d -> d.highPrecisionModelLimitEnabled, (d, v) -> d.highPrecisionModelLimitEnabled = v)
                                .rigorous("同屏高精度上限", "超过上限的远距角色按距离递增降频，不会直接从视野消失。"),
                        SettingItem.intNum("highPrecisionModelLimit", "满帧角色上限", "你自己永远满帧；超过这个人数后，远处的人会降低刷新。",
                                false, true, true, 16, 1, 64, 1, " 个",
                                d -> d.highPrecisionModelLimitEnabled, "未开启",
                                d -> d.highPrecisionModelLimit, (d, v) -> d.highPrecisionModelLimit = v)
                                .rigorous("高精度模型数量上限", "本地玩家永远优先；超出数量后按距离拉大动画更新间隔。")
                                .rigorousDepends("未生效"),
                        SettingItem.bool("frustumCullingEnabled", "不画背对的角色", "屏幕外看不到的角色暂时跳过更新，省下不少性能。", null,
                                false, true, true, true, null, null,
                                d -> d.frustumCullingEnabled, (d, v) -> d.frustumCullingEnabled = v)
                                .rigorous("视锥体剔除", "跳过视锥体范围外非豁免模型的更新（豁免第一人称与尸体交接）。"),
                        SettingItem.intNum("modelPoolMaxCount", "已加载模型缓存", "留着常用模型下次切换更快，但会占内存和显存。",
                                false, false, false, 20, 4, 128, 1, "",
                                null, null,
                                d -> d.modelPoolMaxCount, (d, v) -> d.modelPoolMaxCount = v)
                                .rigorous("模型池缓存上限", "内存/显存中保留的最大已加载模型实例数量（上限 128）。"),
                        SettingItem.intNum("maxVisibleModelsPerFrame", "同屏最多显示人数", "超过这个数量的远距离角色暂时不画。",
                                false, false, true, 20, 1, 128, 1, "",
                                null, null,
                                d -> d.maxVisibleModelsPerFrame, (d, v) -> d.maxVisibleModelsPerFrame = v)
                                .rigorous("每帧最大可见模型数", "单帧允许提交绘制的最大 MMD 模型数量（上限 128）。"),
                        SettingItem.floatNum("modelLoadMaxDistance", "多远开始加载模型", "填 0 表示不限距离；太远还没加载的人先不加载。",
                                false, false, true, 64.0f, 0.0f, 256.0f, 4.0f, 0, " 格",
                                null, null,
                                d -> d.modelLoadMaxDistance, (d, v) -> d.modelLoadMaxDistance = v)
                                .rigorous("模型加载距离闸门", "0 = 不限制；超过距离且尚未加载时不触发 PMX 解析与 GPU 缓冲创建。"),
                        SettingItem.intNum("textureCacheBudgetMB", "贴图缓存上限", "数值越大切换模型越顺滑，但更吃显存。",
                                false, false, false, 256, 64, 2048, 32, " MB",
                                null, null,
                                d -> d.textureCacheBudgetMB, (d, v) -> d.textureCacheBudgetMB = v)
                                .rigorous("纹理缓存预算", "未引用待释放贴图的显存软预算上限（64 ~ 2048 MB）。")
                )),
                new SettingGroup("lod", "远处动作降频", "动画降频", List.of(
                        SettingItem.enumChoice("lodPreset", "省电档位", "离镜头远的人自动少算几帧动作，改了下面数值会变成自定义。",
                                false, true, true, "BALANCED",
                                List.of(
                                        new EnumOption("OFF", "关闭", "关闭"),
                                        new EnumOption("BALANCED", "均衡", "均衡"),
                                        new EnumOption("AGGRESSIVE", "激进", "激进")
                                ),
                                null, null,
                                d -> SettingsPresets.detectLodPreset(d).id(),
                                (d, v) -> SettingsPresets.applyLodPreset(d, SettingsPresets.LodPreset.fromId(v)))
                                .rigorous("远距 LOD 预设", "根据相机距离降低动画与物理更新频率；微调下方参数后自动保持自定义值。"),
                        SettingItem.floatNum("animationLodMediumDistance", "中距离分界", "超过这个距离开始轻度降频。",
                                false, false, true, 24.0f, 4.0f, 128.0f, 2.0f, 0, " 格",
                                null, null,
                                d -> d.animationLodMediumDistance, (d, v) -> d.animationLodMediumDistance = v)
                                .rigorous("中距降频起始距离", "超过该距离后切换为中距动画更新间隔。"),
                        SettingItem.intNum("animationLodMediumUpdateInterval", "中距离刷新间隔", "每几帧算一次动作（会自动补时间，不会变慢动作）。",
                                false, false, true, 2, 1, 8, 1, " 帧",
                                null, null,
                                d -> d.animationLodMediumUpdateInterval, (d, v) -> d.animationLodMediumUpdateInterval = v)
                                .rigorous("中距更新间隔", "中距离区间每 N 帧推进一次动画求值（累计 delta 保持速率一致）。"),
                        SettingItem.floatNum("animationLodFarDistance", "远距离分界", "超过这个距离开始大幅降频。",
                                false, false, true, 48.0f, 8.0f, 192.0f, 4.0f, 0, " 格",
                                null, null,
                                d -> d.animationLodFarDistance, (d, v) -> d.animationLodFarDistance = v)
                                .rigorous("远距降频起始距离", "超过该距离后切换为远距动画更新间隔。"),
                        SettingItem.intNum("animationLodFarUpdateInterval", "远距离刷新间隔", "每几帧算一次动作（同样不会变慢动作）。",
                                false, false, true, 4, 1, 16, 1, " 帧",
                                null, null,
                                d -> d.animationLodFarUpdateInterval, (d, v) -> d.animationLodFarUpdateInterval = v)
                                .rigorous("远距更新间隔", "远距离区间每 N 帧推进一次动画求值（累计 delta 保持速率一致）。")
                )),
                new SettingGroup("profiling", "卡顿日志", "性能采样", List.of(
                        SettingItem.bool("performanceProfilingEnabled", "记录卡顿信息", "每隔一段时间往日志里写一次耗时统计。", null,
                                false, false, false, false, null, null,
                                d -> d.performanceProfilingEnabled, (d, v) -> d.performanceProfilingEnabled = v)
                                .rigorous("启用性能统计日志", "定期向日志输出帧耗时与运行时资源占用采样。"),
                        SettingItem.intNum("performanceLogIntervalSeconds", "记录间隔", "多久写一次日志。",
                                false, false, false, 5, 1, 60, 1, " 秒",
                                d -> d.performanceProfilingEnabled, "未开启",
                                d -> d.performanceLogIntervalSeconds, (d, v) -> d.performanceLogIntervalSeconds = v)
                                .rigorous("统计输出间隔", "性能采样日志刷新周期（1 ~ 60 秒）。")
                                .rigorousDepends("未生效")
                ))
        )));

        tabs.add(new SettingTab("toon", "动漫风格", "卡通渲染设置", false, List.of(
                new SettingGroup("toon_main", "基础开关与画风", "主开关与色阶", List.of(
                        SettingItem.bool("toonRenderingEnabled", "开启 3渲2 效果", "让角色更像二次元动画，明暗分明还带描边。", null,
                                true, false, false, false, null, null,
                                d -> d.toonRenderingEnabled, (d, v) -> d.toonRenderingEnabled = v)
                                .rigorous("启用卡通渲染", "开启阶梯化漫反射阴影、边缘光与外轮廓描边管线。"),
                        SettingItem.enumChoice("toonStyle", "渲染风格", "经典是原来的效果；二次元色块更干净，还会跟着太阳方向变化。",
                                true, false, false, "CLASSIC",
                                List.of(
                                        new EnumOption("CLASSIC", "经典", "经典"),
                                        new EnumOption("ANIME", "二次元", "二次元")
                                ),
                                d -> d.toonRenderingEnabled, "未开启",
                                d -> d.toonStyle == 1 ? "ANIME" : "CLASSIC",
                                (d, v) -> d.toonStyle = "ANIME".equals(v) ? 1 : 0)
                                .rigorous("渲染风格", "经典保留原有 3渲2 算法；二次元使用赛璐珞色块、暖色过渡带、同色描边与太阳方向联动。")
                                .rigorousDepends("未生效"),
                        SettingItem.intNum("toonLevels", "明暗层次", "只在「经典」风格下有用，数字越大过渡越柔和。",
                                false, false, false, 4, 2, 5, 1, "",
                                d -> d.toonRenderingEnabled && d.toonStyle == 0, "仅经典可用",
                                d -> d.toonLevels, (d, v) -> d.toonLevels = v)
                                .rigorous("色阶数量", "明暗分层的阶数（2 ~ 5，仅经典风格生效）。")
                                .rigorousDepends("仅经典生效"),
                        SettingItem.floatNum("toonRimPower", "轮廓光清晰度", "控制角色边缘那一圈高光的宽窄。",
                                false, false, false, 5.6f, 0.1f, 10.0f, 0.1f, 1, "",
                                d -> d.toonRenderingEnabled, "未开启",
                                d -> d.toonRimPower, (d, v) -> d.toonRimPower = v)
                                .rigorous("边缘光锐度", "Fresnel 边缘光衰减指数（0.1 ~ 10.0）。")
                                .rigorousDepends("未生效"),
                        SettingItem.floatNum("toonRimIntensity", "轮廓光亮度", "调大边缘高光更明显，调到 0 关掉。",
                                false, false, false, 0.02f, 0.0f, 1.0f, 0.01f, 2, "",
                                d -> d.toonRenderingEnabled, "未开启",
                                d -> d.toonRimIntensity, (d, v) -> d.toonRimIntensity = v)
                                .rigorous("边缘光强度", "边缘光混合亮度系数（0.00 ~ 1.00）。")
                                .rigorousDepends("未生效")
                )),
                new SettingGroup("toon_outline", "高光与描边", "高光与描边", List.of(
                        SettingItem.floatNum("toonSpecularPower", "高光锐利度", "头发/衣服反光斑的大小。",
                                false, false, false, 96.0f, 1.0f, 128.0f, 1.0f, 0, "",
                                d -> d.toonRenderingEnabled, "未开启",
                                d -> d.toonSpecularPower, (d, v) -> d.toonSpecularPower = v)
                                .rigorous("高光锐度", "Blinn-Phong 高光边界指数（1 ~ 128）。")
                                .rigorousDepends("未生效"),
                        SettingItem.floatNum("toonSpecularIntensity", "高光亮度", "反光有多明显。",
                                false, false, false, 0.015f, 0.0f, 1.0f, 0.005f, 3, "",
                                d -> d.toonRenderingEnabled, "未开启",
                                d -> d.toonSpecularIntensity, (d, v) -> d.toonSpecularIntensity = v)
                                .rigorous("高光强度", "高光贡献权重（0.000 ~ 1.000）。")
                                .rigorousDepends("未生效"),
                        SettingItem.bool("toonOutlineEnabled", "开启描边", "给角色外面画一圈细线，更有手绘动漫感。", null,
                                true, false, false, false,
                                d -> d.toonRenderingEnabled, "先开 3渲2",
                                d -> d.toonOutlineEnabled, (d, v) -> d.toonOutlineEnabled = v)
                                .rigorous("启用描边", "使用背面法线外扩绘制模型外轮廓线。")
                                .rigorousDepends("未生效"),
                        SettingItem.floatNum("toonOutlineWidth", "描边粗细", "外轮廓线的宽度，调太大线会变粗重。",
                                true, false, false, 0.0022f, 0.001f, 0.02f, 0.0005f, 4, "",
                                d -> d.toonRenderingEnabled && d.toonOutlineEnabled, "先开描边",
                                d -> d.toonOutlineWidth, (d, v) -> d.toonOutlineWidth = v)
                                .rigorous("描边宽度", "外轮廓线顶点外扩系数（0.0010 ~ 0.0200）。")
                                .rigorousDepends("未生效")
                )),
                new SettingGroup("toon_color", "阴影与描边配色", "阴影与描边颜色", List.of(
                        SettingItem.floatNum("toonShadowR", "阴影红 (R)", null, false, false, false, 0.78f, 0.0f, 1.0f, 0.01f, 2, "",
                                d -> d.toonRenderingEnabled, "未开启", d -> d.toonShadowR, (d, v) -> d.toonShadowR = v)
                                .rigorousDepends("未生效"),
                        SettingItem.floatNum("toonShadowG", "阴影绿 (G)", null, false, false, false, 0.84f, 0.0f, 1.0f, 0.01f, 2, "",
                                d -> d.toonRenderingEnabled, "未开启", d -> d.toonShadowG, (d, v) -> d.toonShadowG = v)
                                .rigorousDepends("未生效"),
                        SettingItem.floatNum("toonShadowB", "阴影蓝 (B)", null, false, false, false, 0.94f, 0.0f, 1.0f, 0.01f, 2, "",
                                d -> d.toonRenderingEnabled, "未开启", d -> d.toonShadowB, (d, v) -> d.toonShadowB = v)
                                .rigorousDepends("未生效"),
                        SettingItem.floatNum("toonOutlineR", "描边红 (R)", null, false, false, false, 0.06f, 0.0f, 1.0f, 0.01f, 2, "",
                                d -> d.toonRenderingEnabled && d.toonOutlineEnabled, "先开描边", d -> d.toonOutlineR, (d, v) -> d.toonOutlineR = v)
                                .rigorousDepends("未生效"),
                        SettingItem.floatNum("toonOutlineG", "描边绿 (G)", null, false, false, false, 0.08f, 0.0f, 1.0f, 0.01f, 2, "",
                                d -> d.toonRenderingEnabled && d.toonOutlineEnabled, "先开描边", d -> d.toonOutlineG, (d, v) -> d.toonOutlineG = v)
                                .rigorousDepends("未生效"),
                        SettingItem.floatNum("toonOutlineB", "描边蓝 (B)", null, false, false, false, 0.12f, 0.0f, 1.0f, 0.01f, 2, "",
                                d -> d.toonRenderingEnabled && d.toonOutlineEnabled, "先开描边", d -> d.toonOutlineB, (d, v) -> d.toonOutlineB = v)
                                .rigorousDepends("未生效")
                ))
        )));

        tabs.add(new SettingTab("physics", "头发与裙摆物理", "物理引擎设置（Bullet3）", false, List.of(
                new SettingGroup("physics_main", "开关与范围", "主控与预算", List.of(
                        SettingItem.bool("physicsEnabled", "开启头发裙摆飘动", "关掉后头发、裙子和饰品会静止不动，能省性能。", null,
                                true, false, false, true, null, null,
                                d -> d.physicsEnabled, (d, v) -> d.physicsEnabled = v)
                                .rigorous("启用物理模拟", "控制头发、裙摆、饰品等 Bullet3 次级动力学模拟。"),
                        SettingItem.intNum("maxPhysicsModelsPerFrame", "同时算物理人数", "人太多时，超出名额的远处角色不飘动。",
                                false, false, true, 10, 1, 64, 1, "",
                                d -> d.physicsEnabled, "未开启",
                                d -> d.maxPhysicsModelsPerFrame, (d, v) -> d.maxPhysicsModelsPerFrame = v)
                                .rigorous("每帧最大物理模型数", "单帧允许步进 Bullet 物理的最大非本地模型数（上限 64）。")
                                .rigorousDepends("未生效"),
                        SettingItem.floatNum("physicsLodMaxDistance", "飘动生效距离", "填 0 表示不限距离；太远的角色就不算飘动了。",
                                false, false, true, 24.0f, 0.0f, 128.0f, 2.0f, 0, " 格",
                                d -> d.physicsEnabled, "未开启",
                                d -> d.physicsLodMaxDistance, (d, v) -> d.physicsLodMaxDistance = v)
                                .rigorous("物理生效距离", "0 = 不限制；超过该距离后关闭次级物理步进。")
                                .rigorousDepends("未生效"),
                        SettingItem.floatNum("physicsSpringBaselineOffset", "裙摆蓬松度", "负数偏垂贴身，正数更蓬松撑开。",
                                false, false, false, 0.0f, -45.0f, 60.0f, 1.0f, 0, "",
                                d -> d.physicsEnabled, "未开启",
                                d -> d.physicsSpringBaselineOffset, (d, v) -> d.physicsSpringBaselineOffset = v)
                                .rigorous("物理蓬松度偏移", "以 60 FPS 为 0 点偏移弹簧基准，负值偏垂，正值更蓬松。")
                                .rigorousDepends("未生效")
                )),
                new SettingGroup("physics_solver", "手感与限速", "求解与限速", List.of(
                        SettingItem.floatNum("physicsGravityY", "下落重力", "数值越负，头发裙子越往下沉。",
                                false, false, false, -98.0f, -200.0f, 0.0f, 1.0f, 0, "",
                                d -> d.physicsEnabled, "未开启",
                                d -> d.physicsGravityY, (d, v) -> d.physicsGravityY = v)
                                .rigorous("重力加速度", "Bullet 物理世界 Y 轴重力加速度。")
                                .rigorousDepends("未生效"),
                        SettingItem.floatNum("physicsFps", "物理精细度", "数值越高飘得越顺，但更吃 CPU。",
                                false, false, false, 60.0f, 30.0f, 120.0f, 10.0f, 0, " FPS",
                                d -> d.physicsEnabled, "未开启",
                                d -> d.physicsFps, (d, v) -> d.physicsFps = v)
                                .rigorous("物理模拟频率", "固定步进模拟频率（30 ~ 120 Hz）。")
                                .rigorousDepends("未生效"),
                        SettingItem.intNum("physicsMaxSubstepCount", "最大追帧次数", "卡顿时防止物理直接炸飞。",
                                false, false, false, 5, 1, 15, 1, "",
                                d -> d.physicsEnabled, "未开启",
                                d -> d.physicsMaxSubstepCount, (d, v) -> d.physicsMaxSubstepCount = v)
                                .rigorous("最大子步数", "单帧允许执行的最大 Bullet 物理子步数（1 ~ 15）。")
                                .rigorousDepends("未生效"),
                        SettingItem.floatNum("physicsInertiaStrength", "跑动惯性", "走路转头时头发裙摆被甩开的幅度。",
                                false, false, false, 0.5f, 0.0f, 2.0f, 0.05f, 2, "",
                                d -> d.physicsEnabled, "未开启",
                                d -> d.physicsInertiaStrength, (d, v) -> d.physicsInertiaStrength = v)
                                .rigorous("惯性强度", "角色位移速度传递给次级刚体的惯性系数。")
                                .rigorousDepends("未生效"),
                        SettingItem.floatNum("physicsMaxLinearVelocity", "最高移动速度限制", "避免衣物突然飞太远。",
                                false, false, false, 20.0f, 1.0f, 100.0f, 1.0f, 0, "",
                                d -> d.physicsEnabled, "未开启",
                                d -> d.physicsMaxLinearVelocity, (d, v) -> d.physicsMaxLinearVelocity = v)
                                .rigorous("最大线速度", "刚体线速度安全钳制上限，防止极端力导致物理爆炸。")
                                .rigorousDepends("未生效"),
                        SettingItem.floatNum("physicsMaxAngularVelocity", "最高旋转速度限制", "避免头发饰品疯狂抽搐。",
                                false, false, false, 20.0f, 1.0f, 100.0f, 1.0f, 0, "",
                                d -> d.physicsEnabled, "未开启",
                                d -> d.physicsMaxAngularVelocity, (d, v) -> d.physicsMaxAngularVelocity = v)
                                .rigorous("最大角速度", "刚体角速度安全钳制上限，防止旋转抖动与爆炸。")
                                .rigorousDepends("未生效")
                )),
                new SettingGroup("physics_collision", "防穿模与防抖", "防穿模与稳定性", List.of(
                        SettingItem.bool("physicsJointsEnabled", "连接关节", "关掉后头发饰品会散架，一般别关。", null,
                                false, false, false, true, d -> d.physicsEnabled, "未开启",
                                d -> d.physicsJointsEnabled, (d, v) -> d.physicsJointsEnabled = v)
                                .rigorous("启用关节约束", null).rigorousDepends("未生效"),
                        SettingItem.bool("physicsKinematicFilter", "过滤多余碰撞", "减少头发和身体打架导致的抖动。", null,
                                false, false, false, true, d -> d.physicsEnabled, "未开启",
                                d -> d.physicsKinematicFilter, (d, v) -> d.physicsKinematicFilter = v)
                                .rigorous("运动学过滤", "忽略运动学刚体之间的冗余碰撞检测。")
                                .rigorousDepends("未生效"),
                        SettingItem.bool("physicsIdleStabilizeEnabled", "站着不动时稳住衣物", "待机时不乱抖，还能顺便省电。", null,
                                false, false, false, true, d -> d.physicsEnabled, "未开启",
                                d -> d.physicsIdleStabilizeEnabled, (d, v) -> d.physicsIdleStabilizeEnabled = v)
                                .rigorous("静止防抖稳定", "待机静止时抑制微小残余抖动并在稳定后休眠刚体。")
                                .rigorousDepends("未生效"),
                        SettingItem.bool("physicsGlobalCollisionEnabled", "身体整体防穿模", "防止衣服和长发陷进身体里面。", null,
                                false, false, false, true, d -> d.physicsEnabled, "未开启",
                                d -> d.physicsGlobalCollisionEnabled, (d, v) -> d.physicsGlobalCollisionEnabled = v)
                                .rigorous("身体全局防穿模", "使用躯干/骨盆/胸/头核心胶囊抵开深陷体内的动态刚体。")
                                .rigorousDepends("未生效"),
                        SettingItem.bool("physicsClothLegCollisionEnabled", "裙摆防穿腿", "跑步抬腿时把裙子往外顶开一点。", null,
                                false, false, false, false, d -> d.physicsEnabled, "未开启",
                                d -> d.physicsClothLegCollisionEnabled, (d, v) -> d.physicsClothLegCollisionEnabled = v)
                                .rigorous("衣物防腿穿模", "物理步进后用腿部胶囊实时抵开穿入腿部的裙摆刚体。")
                                .rigorousDepends("未生效"),
                        SettingItem.bool("physicsArmAvoidanceEnabled", "手臂自动避开裙摆", "让胳膊稍微张开点，不插进宽袖子或蓬蓬裙里。", null,
                                false, false, false, false, d -> d.physicsEnabled, "未开启",
                                d -> d.physicsArmAvoidanceEnabled, (d, v) -> d.physicsArmAvoidanceEnabled = v)
                                .rigorous("手臂自动避让", "采样稳态避让角，防止手臂或手掌穿入躯干与裙摆刚体。")
                                .rigorousDepends("未生效"),
                        SettingItem.floatNum("physicsArmAvoidanceDistance", "手臂外张距离", "调整手臂多避开一点还是贴近一点。",
                                false, false, false, 0.0f, -0.35f, 0.80f, 0.05f, 2, "",
                                d -> d.physicsEnabled && d.physicsArmAvoidanceEnabled, "先开避让",
                                d -> d.physicsArmAvoidanceDistance, (d, v) -> d.physicsArmAvoidanceDistance = v)
                                .rigorous("手臂避让距离偏移", "在自动避让基础上微调手臂离身体的额外间距。")
                                .rigorousDepends("未生效"),
                        SettingItem.bool("physicsSoftSolverEnabled", "更柔顺防抖", "待机更安静，但快跑时裙摆可能容易折角。", null,
                                false, false, false, false, d -> d.physicsEnabled, "未开启",
                                d -> d.physicsSoftSolverEnabled, (d, v) -> d.physicsSoftSolverEnabled = v)
                                .rigorous("柔顺消抖求解器", "关闭 = 标准防穿模求解器（默认）；开启 = 低刚度稳态消抖预设。")
                                .rigorousDepends("未生效"),
                        SettingItem.bool("physicsDebugLog", "物理调试日志", "排错时才需要打开。", null,
                                false, false, false, false, d -> d.physicsEnabled, "未开启",
                                d -> d.physicsDebugLog, (d, v) -> d.physicsDebugLog = v)
                                .rigorous("物理调试日志", "输出 Bullet 物理步进与状态调试信息。")
                                .rigorousDepends("未生效")
                ))
        )));

        tabs.add(new SettingTab("debug", "调试", "调试设置", false, List.of(
                new SettingGroup("debug_tools", "诊断工具", "调试工具", List.of(
                        SettingItem.bool("debugHudEnabled", "显示调试信息", "在屏幕左上角显示模型数量、内存和帧率。", null,
                                false, false, false, false, null, null,
                                d -> d.debugHudEnabled, (d, v) -> d.debugHudEnabled = v)
                                .rigorous("调试 HUD 叠加层", "在屏幕叠加显示 MMD 运行时统计、内存/显存占用与帧率信息。")
                ))
        )));

        tabs.add(new SettingTab("vr", "VR 模式", "VR 联动设置", false, List.of(
                new SettingGroup("vr_vivecraft", "Vivecraft 联动", "Vivecraft", List.of(
                        SettingItem.bool("vrEnabled", "开启 VR 追踪（暂不支持）", "装了 Vivecraft 后，让角色跟着你的头和手动。", "当前无法适配与优化，VR 功能暂不保证可用。",
                                false, false, false, false, null, null,
                                d -> d.vrEnabled, (d, v) -> d.vrEnabled = v)
                                .rigorous("启用 VR 联动（暂不支持）", "启用 Vivecraft 头部与手部追踪骨骼驱动联动。")
                                .rigorousWarning("当前暂无实机环境且暂停适配优化，不保证 Vivecraft 兼容性。"),
                        SettingItem.floatNum("vrArmIKStrength", "手部跟随强度", "0 不跟着动，1 完全跟着你的手。",
                                false, false, false, 1.0f, 0.0f, 1.0f, 0.05f, 2, "",
                                d -> d.vrEnabled, "未开启",
                                d -> d.vrArmIKStrength, (d, v) -> d.vrArmIKStrength = v)
                                .rigorous("VR 手臂 IK 强度", "VR 手部追踪驱动手臂骨骼的 IK 权重系数（0.00 ~ 1.00）。")
                                .rigorousDepends("未生效")
                ))
        )));

        tabs.add(new SettingTab("mob", "生物换皮", "生物替换", true, List.of()));

        tabs.add(new SettingTab("ragdoll", "死亡布娃娃", "布娃娃系统", false, List.of(
                new SettingGroup("ragdoll_core", "倒地与保留", "核心与保留策略", List.of(
                        SettingItem.bool("ragdollEnabled", "开启死亡布娃娃", "角色倒下时会软绵绵地摔倒在地上，不再是僵硬侧倒。", null,
                                true, false, false, true, null, null,
                                d -> d.ragdollEnabled, (d, v) -> d.ragdollEnabled = v)
                                .rigorous("启用布娃娃系统", "实体死亡时创建独立 MMD 尸体实例并由物理布娃娃接管倒地模拟。"),
                        SettingItem.enumChoice("corpseKeepMode", "尸体怎么清理", "决定倒地后的模型留多久，或者走远了就清掉。",
                                true, false, false, "NEARBY",
                                List.of(
                                        new EnumOption("NEARBY", "附近保留", "附近保留"),
                                        new EnumOption("SECONDS", "定时清理", "定时清理"),
                                        new EnumOption("FOREVER", "一直保留", "永久保留")
                                ),
                                d -> d.ragdollEnabled, "未开启",
                                d -> d.corpseKeepMode, (d, v) -> d.corpseKeepMode = v)
                                .rigorous("尸体保留策略", "控制死亡尸体何时被逐出（仍始终受最大尸体数量上限约束）。")
                                .rigorousDepends("未生效"),
                        SettingItem.intNum("maxCorpses", "最多留几具", "超过数量就会先清理最早倒下的那具。",
                                false, false, false, 2, 1, 64, 1, " 具",
                                d -> d.ragdollEnabled, "未开启",
                                d -> d.maxCorpses, (d, v) -> d.maxCorpses = v)
                                .rigorous("最大尸体数量", "并发尸体实例上限（1 ~ 64），超限时按死亡时间从早到晚逐出。")
                                .rigorousDepends("未生效"),
                        SettingItem.floatNum("corpseKeepRadius", "离开多远就清掉", "只在选了「附近保留」时有效。",
                                false, false, false, 48.0f, 8.0f, 256.0f, 4.0f, 0, " 格",
                                d -> d.ragdollEnabled && "NEARBY".equals(d.corpseKeepMode), "仅附近模式",
                                d -> (float) d.corpseKeepRadius, (d, v) -> d.corpseKeepRadius = v)
                                .rigorous("附近保留半径", "仅在 NEARBY 模式下生效，超出距离后自动释放尸体（8 ~ 256 格）。")
                                .rigorousDepends("未生效"),
                        SettingItem.intNum("corpseKeepSeconds", "倒地后留几秒", "只在选了「定时清理」时有效。",
                                false, false, false, 60, 5, 3600, 5, " 秒",
                                d -> d.ragdollEnabled && "SECONDS".equals(d.corpseKeepMode), "仅定时模式",
                                d -> (int) d.corpseKeepSeconds, (d, v) -> d.corpseKeepSeconds = v)
                                .rigorous("尸体保留秒数", "仅在 SECONDS 模式下生效，到期后自动释放尸体（5 ~ 3600 秒）。")
                                .rigorousDepends("未生效"),
                        SettingItem.bool("hideDeathPoof", "关掉死亡白烟", "不让原版白烟挡住倒地的角色。", null,
                                false, false, false, true, d -> d.ragdollEnabled, "未开启",
                                d -> d.hideDeathPoof, (d, v) -> d.hideDeathPoof = v)
                                .rigorous("隐藏死亡白烟", "存在 MMD 尸体时抑制原版死亡白色粒子。")
                                .rigorousDepends("未生效"),
                        SettingItem.bool("hijackDeathScreen", "倒地后自由看尸体", "死亡画面变透明，还可以点击「灵魂出窍」到处看。", null,
                                false, false, false, true, d -> d.ragdollEnabled, "未开启",
                                d -> d.hijackDeathScreen, (d, v) -> d.hijackDeathScreen = v)
                                .rigorous("接管死亡视角", "透明死亡屏并切换第三人称观察倒地尸体（困难模式除外）。")
                                .rigorousDepends("未生效")
                )),
                new SettingGroup("ragdoll_physics", "软硬与物理细节", "关节强度与底层物理参数", List.of(
                        SettingItem.floatNum("ragdollJointStrength", "关节软硬", "越大越僵硬，越小越软趴趴（开了随机物理会被随机区间盖过）。",
                                false, false, false, 1.20f, 0.30f, 4.00f, 0.05f, 2, "",
                                d -> d.ragdollEnabled, "未开启",
                                d -> d.ragdollJointStrength, (d, v) -> d.ragdollJointStrength = v)
                                .rigorous("关节强度", "1.20 = 标准手感，越大限位越硬（开启死亡物理随机时被随机区间覆盖）。")
                                .rigorousDepends("未生效"),
                        SettingItem.bool("ragdollRandomPhysicsEnabled", "每次倒地换点手感", "每次死亡都会稍微随机软硬、弹性和摩擦，更好玩。", null,
                                false, false, false, true, d -> d.ragdollEnabled, "未开启",
                                d -> d.ragdollRandomPhysicsEnabled, (d, v) -> d.ragdollRandomPhysicsEnabled = v)
                                .rigorous("死亡物理随机", "每次死亡启物理时在设定区间随机关节强度，并围绕下方 5 个基准值小幅扰动。")
                                .rigorousDepends("未生效"),
                        SettingItem.floatNum("ragdollRandomPhysicsMin", "随机软硬 · 最软", "随机抽取的下限。",
                                false, false, false, 0.20f, 0.00f, 5.00f, 0.05f, 2, "",
                                d -> d.ragdollEnabled && d.ragdollRandomPhysicsEnabled, "先开随机物理",
                                d -> d.ragdollRandomPhysicsMin, (d, v) -> d.ragdollRandomPhysicsMin = v)
                                .rigorous("死亡物理随机 · 最小值", "随机关节强度下限（0.00 ~ 5.00，反序自动交换）。")
                                .rigorousDepends("未生效"),
                        SettingItem.floatNum("ragdollRandomPhysicsMax", "随机软硬 · 最硬", "随机抽取的上限。",
                                false, false, false, 1.70f, 0.00f, 5.00f, 0.05f, 2, "",
                                d -> d.ragdollEnabled && d.ragdollRandomPhysicsEnabled, "先开随机物理",
                                d -> d.ragdollRandomPhysicsMax, (d, v) -> d.ragdollRandomPhysicsMax = v)
                                .rigorous("死亡物理随机 · 最大值", "随机关节强度上限（0.00 ~ 5.00，反序自动交换）。")
                                .rigorousDepends("未生效"),
                        SettingItem.floatNum("ragdollFriction", "地面抓地力", "越大越不容易滑行，调低像踩在冰上滑很远。",
                                false, false, false, 0.70f, 0.00f, 2.00f, 0.05f, 2, "",
                                d -> d.ragdollEnabled, "未开启",
                                d -> d.ragdollFriction, (d, v) -> d.ragdollFriction = v)
                                .rigorous("摩擦系数 (Friction)", "布娃娃刚体与地面的摩擦系数基准值（0.00 ~ 2.00，默认 0.70）。")
                                .rigorousDepends("未生效"),
                        SettingItem.floatNum("ragdollRestitution", "摔地回弹", "越高落地越会弹跳，调到 0 几乎不弹。",
                                false, false, false, 0.04f, 0.00f, 1.00f, 0.01f, 2, "",
                                d -> d.ragdollEnabled, "未开启",
                                d -> d.ragdollRestitution, (d, v) -> d.ragdollRestitution = v)
                                .rigorous("弹性系数 (Restitution)", "布娃娃刚体碰撞恢复系数基准值（0.00 ~ 1.00，默认 0.04）。")
                                .rigorousDepends("未生效"),
                        SettingItem.floatNum("ragdollLinearDamping", "空气阻力（滑动）", "越大滑行和下落停得越快。",
                                false, false, false, 0.22f, 0.00f, 0.99f, 0.02f, 2, "",
                                d -> d.ragdollEnabled, "未开启",
                                d -> d.ragdollLinearDamping, (d, v) -> d.ragdollLinearDamping = v)
                                .rigorous("线性阻尼 (Linear Damping)", "刚体线速度衰减阻尼基准值（0.00 ~ 0.99，默认 0.22）。")
                                .rigorousDepends("未生效"),
                        SettingItem.floatNum("ragdollAngularDamping", "空气阻力（翻滚）", "越大四肢摆动和翻滚停得越快。",
                                false, false, false, 0.55f, 0.00f, 0.99f, 0.02f, 2, "",
                                d -> d.ragdollEnabled, "未开启",
                                d -> d.ragdollAngularDamping, (d, v) -> d.ragdollAngularDamping = v)
                                .rigorous("角阻尼 (Angular Damping)", "刚体角速度衰减阻尼基准值（0.00 ~ 0.99，默认 0.55）。")
                                .rigorousDepends("未生效"),
                        SettingItem.floatNum("ragdollGravityMultiplier", "倒地重力倍数", "小于 1 像在月球慢飘，大于 1 砸地更重更快。",
                                false, false, false, 1.00f, 0.00f, 3.00f, 0.05f, 2, "×",
                                d -> d.ragdollEnabled, "未开启",
                                d -> d.ragdollGravityMultiplier, (d, v) -> d.ragdollGravityMultiplier = v)
                                .rigorous("重力倍率 (Gravity Multiplier)", "乘算至布娃娃基准重力 Y 的倍率（0.00 ~ 3.00，默认 1.00×）。")
                                .rigorousDepends("未生效"),
                        SettingItem.floatNum("ragdollDeathAnimSeconds", "先播几秒倒地动作", "填 0 就立刻变成布娃娃倒下。",
                                false, false, false, 0.0f, 0.0f, 5.0f, 0.1f, 1, " 秒",
                                d -> d.ragdollEnabled, "未开启",
                                d -> d.ragdollDeathAnimSeconds, (d, v) -> d.ragdollDeathAnimSeconds = v)
                                .rigorous("死亡动作过渡时间", "启物理前先播放死亡动画的秒数（0.0 ~ 5.0 秒）。")
                                .rigorousDepends("未生效"),
                        SettingItem.intNum("ragdollPhysicsKeepSeconds", "物理持续多久", "时间到了就定格成姿势，省 CPU。",
                                false, false, false, 5, 5, 3600, 1, " 秒",
                                d -> d.ragdollEnabled, "未开启",
                                d -> d.ragdollPhysicsKeepSeconds, (d, v) -> d.ragdollPhysicsKeepSeconds = v)
                                .rigorous("物理保持时长", "启物理后强制冻结模拟并定格姿态的阈值（5 ~ 3600 秒）。")
                                .rigorousDepends("未生效")
                )),
                new SettingGroup("ragdoll_world", "好玩的表现与交互", "世界交互与表现", List.of(
                        SettingItem.bool("ragdollWorldInteractionEnabled", "让尸体能被推动和炸飞", "允许尸体互相叠罗汉、被水流冲走、被 TNT 炸飞或被路过的人推开。",
                                "非常吃电脑性能，开之前请量力而行。",
                                false, false, false, false, d -> d.ragdollEnabled, "未开启",
                                d -> d.ragdollWorldInteractionEnabled, (d, v) -> d.ragdollWorldInteractionEnabled = v)
                                .rigorous("布娃娃世界物理交互", "将活动布娃娃纳入全局共享物理世界，支持堆叠、地形、水流、爆炸与实体碰撞。")
                                .rigorousWarning("性能开销极高，请按配置量力开启。")
                                .rigorousDepends("未生效"),
                        SettingItem.enumChoice("ragdollWorldInteractionTier", "交互精细度", "越高越真实，但也越卡。",
                                false, false, true, "MEDIUM",
                                List.of(
                                        new EnumOption("LOW", "低", "低"),
                                        new EnumOption("MEDIUM", "中", "中"),
                                        new EnumOption("HIGH", "高", "高")
                                ),
                                d -> d.ragdollEnabled && d.ragdollWorldInteractionEnabled, "先开世界交互",
                                d -> d.ragdollWorldInteractionTier, (d, v) -> d.ragdollWorldInteractionTier = v)
                                .rigorous("世界物理交互档位", "控制 3D 地形精度、推挤生物上限、流体探针密度与求解器迭代。")
                                .rigorousDepends("未生效"),
                        SettingItem.bool("ragdollAutoFreezeAndLodEnabled", "倒稳后提前省电", "不动了就早点冻结，远一点也减少计算。", null,
                                false, false, true, false, d -> d.ragdollEnabled, "未开启",
                                d -> d.ragdollAutoFreezeAndLodEnabled, (d, v) -> d.ragdollAutoFreezeAndLodEnabled = v)
                                .rigorous("尸体自动冻结与降频", "倒地静止后提前休眠物理并启用布娃娃后动画降频 LOD。")
                                .rigorousDepends("未生效"),
                        SettingItem.bool("ragdollRandomPoseEnabled", "倒地随机姿势", "每次倒下的方向和姿势都不一样，不会总是一个样。", null,
                                true, false, false, false, d -> d.ragdollEnabled, "未开启",
                                d -> d.ragdollRandomPoseEnabled, (d, v) -> d.ragdollRandomPoseEnabled = v)
                                .rigorous("死亡随机姿势", "启物理时施加随机倾倒方向与肢体角速度微扰。")
                                .rigorousDepends("未生效"),
                        SettingItem.bool("ragdollCloseEyesOnDeath", "死亡闭眼", "开启后倒地的角色会闭上眼睛，关掉保持睁眼。", null,
                                true, false, false, false, d -> d.ragdollEnabled, "未开启",
                                d -> d.ragdollCloseEyesOnDeath, (d, v) -> d.ragdollCloseEyesOnDeath = v)
                                .rigorous("死亡闭眼", "开启时强制将尸体眨眼表情设为 1.0；关闭则保持睁眼。")
                                .rigorousDepends("未生效"),
                        SettingItem.bool("ragdollForceCreateOnDeath", "秒重生也保留尸体", "解决开启「立即重生」时来不及生成尸体的问题。", null,
                                false, false, false, false, d -> d.ragdollEnabled, "未开启",
                                d -> d.ragdollForceCreateOnDeath, (d, v) -> d.ragdollForceCreateOnDeath = v)
                                .rigorous("死亡必建尸体", "在客户端死亡事件/死亡包到达瞬间登记尸体，不依赖渲染帧捕获。")
                                .rigorousDepends("未生效"),
                        SettingItem.bool("ragdollBetaReloadPreserve", "重载时保留尸体", "保存设置或切模型时尽量保住地上的尸体。", null,
                                false, true, false, false, d -> d.ragdollEnabled, "未开启",
                                d -> d.ragdollBetaReloadPreserve, (d, v) -> d.ragdollBetaReloadPreserve = v)
                                .rigorous("测试版重载保留尸体", "重载资源后保留尸体记录并重建实例（默认关闭以无差别清除）。")
                                .rigorousDepends("未生效")
                ))
        )));

        tabs.add(new SettingTab("multiplayer", "联机设置", "多人联机同步（实验性）", false, List.of(
                new SettingGroup("mp_sync", "骨骼与动作同步", "姿态与布娃娃同步 [实验性]（需双方开启）", List.of(
                        SettingItem.bool("mpSyncEnabled", "开启联机姿态同步",
                                "双方都开启且服务器装了本模组时，互传压缩后的骨骼动作、表情与布娃娃，绝不上传模型文件。",
                                null, true, true, false, false, null, null,
                                d -> d.mpSyncEnabled, (d, v) -> d.mpSyncEnabled = v)
                                .rigorous("启用高级联机同步",
                                        "通过双端能力握手协商，仅传输压缩骨骼姿态、表情权重与 16 段布娃娃位姿，永不传输 PMX/贴图资产。"),
                        SettingItem.bool("mpSyncCustomBones", "同步自定义骨骼与动作",
                                "对方没有你本地的动作文件时，也能看到你摆出的骨骼动作。第一人称未开「第一人称模型显示」时不发 A-Pose，对方会播本地动画。",
                                null, true, true, false, true,
                                d -> d.mpSyncEnabled, "未开启",
                                d -> d.mpSyncCustomBones, (d, v) -> d.mpSyncCustomBones = v)
                                .rigorous("同步自定义骨骼与局部姿态",
                                        "基于动态骨名字典与 Smallest-Three 四元数增量压缩传输，缺失骨名自动忽略；第一人称未开「第一人称模型显示」时暂停发包并下发空关键帧，避免向对端广播冻结 A-Pose。")
                                .rigorousDepends("未生效"),
                        SettingItem.bool("mpSyncRagdoll", "同步死亡布娃娃",
                                "默认关闭（纯本地计算渲染）；开启后仅在倒地瞬间发一次方向与物理参数，之后本地顺滑演算。",
                                null, true, true, false, false,
                                d -> d.mpSyncEnabled, "未开启",
                                d -> d.mpSyncRagdoll, (d, v) -> d.mpSyncRagdoll = v)
                                .rigorous("同步死亡布娃娃初态",
                                        "默认关闭（纯本地物理、零网络传输）；开启后仅在倒地瞬间单包发送坐标/朝向/速度向量/关节强度与已解析随机物理参数，掉落全程 0 持续带宽。")
                                .rigorousDepends("未生效"),
                        SettingItem.bool("mpSyncMorphs", "同步实时表情",
                                "将正在变化的面部表情权重一起同步给附近的联机玩家。",
                                null, false, true, false, true,
                                d -> d.mpSyncEnabled, "未开启",
                                d -> d.mpSyncMorphs, (d, v) -> d.mpSyncMorphs = v)
                                .rigorous("同步实时 Morph 权重",
                                        "仅发送非零且超出变化阈值的表情索引与量化权重。")
                                .rigorousDepends("未生效")
                )),
                new SettingGroup("mp_transport", "连接与防抖", "传输策略与防抖冗余", List.of(
                        SettingItem.bool("mpP2pEnabled", "优先尝试 P2P 直连",
                                "进范围先走服务器中转保证秒开，再后台尝试直连省带宽（无 UDP 时自动降级 TCP 中转）；关掉可隐藏彼此真实 IP。",
                                "直连成功后对端可看到你的网络连接地址，介意请关闭以仅走中转。",
                                true, true, false, true,
                                d -> d.mpSyncEnabled, "未开启",
                                d -> d.mpP2pEnabled, (d, v) -> d.mpP2pEnabled = v)
                                .rigorous("优先升级 P2P（失败/无 UDP 回退 TCP 中转）",
                                        "连接始终先走 MC 服务端中转；对端进范围后优先探测服务器同端口 UDP STUN 与国内 STUN 池，无可用 UDP 或打洞失败自动降级 TCP 中转。")
                                .rigorousWarning("P2P 直连会向对端暴露真实 IP 地址；关闭后强制仅走服务端中转。")
                                .rigorousDepends("未生效"),
                        SettingItem.intNum("mpMaxP2pPeers", "P2P 直连人数上限",
                                "同时直连的最多人数（5 ~ 50）；超出后自动改走服务器中转，数值越高越吃上传带宽。",
                                false, true, false, 12, 5, 50, 1, " 人",
                                d -> d.mpSyncEnabled && d.mpP2pEnabled, "需开 P2P",
                                d -> d.mpMaxP2pPeers, (d, v) -> d.mpMaxP2pPeers = v)
                                .rigorous("Mesh P2P 直连上限",
                                        "允许并发建立直连的对端数量（5 ~ 50，默认 12）；满员后新对端保持中转。")
                                .rigorousDepends("未生效"),
                        SettingItem.intNum("mpP2pGraceSeconds", "离开后保留连接时长",
                                "对方离开加载范围后等这么久再断直连，防止来回进出反复重连。",
                                false, true, false, 120, 30, 1200, 15, " 秒",
                                d -> d.mpSyncEnabled && d.mpP2pEnabled, "需开 P2P",
                                d -> d.mpP2pGraceSeconds, (d, v) -> d.mpP2pGraceSeconds = v)
                                .rigorous("P2P 离场防抖冗余时长",
                                        "对端离开区块加载范围后停发姿态包并保留低频保活洞（30 ~ 1200 秒，默认 120 秒）。")
                                .rigorousDepends("未生效")
                )),
                new SettingGroup("mp_bandwidth", "带宽与距离", "刷新频率与同步范围", List.of(
                        SettingItem.enumChoice("mpSyncRateHz", "动作发送频率",
                                "越高越顺滑，但越费带宽；远距离会自动降频。",
                                false, true, false, "15",
                                List.of(
                                        new EnumOption("10", "10 Hz（省流）", "10 Hz"),
                                        new EnumOption("15", "15 Hz（均衡）", "15 Hz"),
                                        new EnumOption("20", "20 Hz（丝滑）", "20 Hz")
                                ),
                                d -> d.mpSyncEnabled, "未开启",
                                d -> String.valueOf(d.mpSyncRateHz),
                                (d, v) -> {
                                    try {
                                        int hz = Integer.parseInt(v);
                                        d.mpSyncRateHz = hz <= 12 ? 10 : (hz >= 18 ? 20 : 15);
                                    } catch (NumberFormatException ignored) {
                                        d.mpSyncRateHz = 15;
                                    }
                                })
                                .rigorous("姿态快照发送频率上限",
                                        "近距离动态玩家发送频率上限（10 / 15 / 20 Hz）；中远距离自动按比例降频。")
                                .rigorousDepends("未生效"),
                        SettingItem.bool("mpSmoothingEnabled", "动作平滑补帧",
                                "在高延迟或网络波动时自动补齐中间动作，避免一顿一顿；介意微小延迟可关闭。",
                                null, false, true, false, true,
                                d -> d.mpSyncEnabled, "未开启",
                                d -> d.mpSmoothingEnabled, (d, v) -> d.mpSmoothingEnabled = v)
                                .rigorous("渲染帧平滑插值补帧",
                                        "按渲染帧时钟执行最短路径四元数 nlerp 与根骨 lerp（默认开启）；关闭后直接套用原始网络快照。")
                                .rigorousDepends("未生效"),
                        SettingItem.intNum("mpSyncMaxChunks", "最大同步区块",
                                "按区块算（默认 12 区块），自动不超过服务器视距；超距但仍可见时会自动降级为本地基础动作。",
                                false, true, false, 12, 2, 32, 1, " 区块",
                                d -> d.mpSyncEnabled, "未开启",
                                d -> d.mpSyncMaxChunks, (d, v) -> {
                                    d.mpSyncMaxChunks = Math.clamp(v, 2, 32);
                                    d.mpSyncMaxDistance = d.mpSyncMaxChunks * 16.0f;
                                })
                                .rigorous("联机同步最大区块半径",
                                        "有效范围 = min(此设定, 探测到的服务端有效视距)；超距触发 P2P 防抖，若仍可见则平滑退回本地预测基础动画（2 ~ 32 区块）。")
                                .rigorousDepends("未生效")
                ))
        )));

        tabs.add(new SettingTab("shader", "光影兼容", "光影兼容", false, List.of(
                new SettingGroup("shader_iris", "Iris 光影联动（大部分情况下符合预期）", "Iris 实体管线（大部分情况下符合预期）", List.of(
                        SettingItem.bool("irisShaderEntityCompatEnabled", "让角色吃光影效果",
                                "目前支持 Fabric；开启后角色会跟着光影包打光和泛光，同时自动关掉 3渲2。",
                                "部分光影包可能出现画面噪点或掉帧，有问题关掉就行；搭配 Sundial Lite 等光影若角色变成折面/马赛克，请在光影设置「法线」里开启「实体顶点TBN」。",
                                false, false, false, false, null, null,
                                d -> d.irisShaderEntityCompatEnabled, (d, v) -> d.irisShaderEntityCompatEnabled = v)
                                .rigorous("光影时走 Iris 实体管线", "目前支持 Fabric 端；开启后角色接入 Iris gbuffers_entities（自动停用卡通渲染与描边）。")
                                .rigorousWarning("部分光影包（如 MakeUp）可能出现表面噪点或性能下降。搭配 Super Resolution 时请选用自带适配的光影包（如 Sundial Lite，勿对未适配光影强开兼容模式以防白屏），并在光影设置 →「法线」开启「实体顶点TBN」以避免折面着色。"),
                        SettingItem.bool("irisMotionVectorEnabled", "输出角色运动向量",
                                "开启光影与 Super Resolution 超分时自动向 DLSS/FSR 叠加角色逐顶点真实速度，减少移动拖影。",
                                "生效条件：① 已启用 Iris 光影与「让角色吃光影效果」；② 安装 Super Resolution 且光影支持 superresolution.json 并正在触发超分（如 Sundial Lite）；③ 仅作用于活动中的 CPU 蒙皮 MMD 角色（不含冻结尸体/GUI）。静止时速度为 0，无法消除光影自带抖动噪点。",
                                false, true, false, true,
                                d -> d.irisShaderEntityCompatEnabled, "未开启",
                                d -> d.irisMotionVectorEnabled, (d, v) -> d.irisMotionVectorEnabled = v)
                                .rigorous("Iris 逐顶点运动向量", "在 SR 调用 upscale 前通过 IrisAPI BeforePassRender 将活动 MMD 角色的 (相机+实体+骨骼+物理) 屏幕空间速度以 LEQUAL 深度测试写入 motion_vectors 的 .rg 通道；关闭或未触发 SR 时自动跳过（零开销）。")
                                .rigorousWarning("生效条件：需同时开启 Iris 光影、本页「光影时走 Iris 实体管线」、本开关（默认开），且 Super Resolution 正对支持 superresolution.json 的光影执行 upscale（不含 GPU 蒙皮、冻结尸体与 GUI 预览；连续断帧 >3 帧自动重置基线）。静止时真实速度为 0，不消除光影 VBGI 等 1-spp 静态抖动噪点。若未来 SR 启用 68B at_velocity 管线，Rust 引擎也会自动协同输出。")
                                .rigorousDepends("未生效"),
                        SettingItem.bool("irisSuppressVanillaShadow", "隐藏方块影子",
                                "开光影时不要显示史蒂夫的方块人影。", null,
                                false, false, false, true, null, null,
                                d -> d.irisSuppressVanillaShadow, (d, v) -> d.irisSuppressVanillaShadow = v)
                                .rigorous("光影时隐藏原版方块人影", "在 Iris 阴影 pass 中抑制原版玩家方块影子。"),
                        SettingItem.enumChoice("irisSamplingLod", "光影刷新省电",
                                "越高越省性能，但动作更新会稍慢一些。",
                                false, false, true, "2",
                                List.of(
                                        new EnumOption("0", "关闭", "关闭"),
                                        new EnumOption("1", "低", "低"),
                                        new EnumOption("2", "中", "中"),
                                        new EnumOption("3", "高", "高")
                                ),
                                d -> d.irisShaderEntityCompatEnabled, "未开启",
                                d -> String.valueOf(d.irisSamplingLod),
                                (d, v) -> {
                                    try {
                                        d.irisSamplingLod = Math.clamp(Integer.parseInt(v), 0, 3);
                                    } catch (NumberFormatException ignored) {
                                        d.irisSamplingLod = 2;
                                    }
                                })
                                .rigorous("Iris 抽样 LOD", "控制 Iris 实体管线的抽样刷新间隔与极小三角形剔除强度。")
                                .rigorousDepends("未生效"),
                        SettingItem.bool("irisStaticSkipEnabled", "静止时复用上一帧",
                                "调试选项：不动的时候少算几次。", null,
                                false, false, false, false,
                                d -> d.irisShaderEntityCompatEnabled, "未开启",
                                d -> d.irisStaticSkipEnabled, (d, v) -> d.irisStaticSkipEnabled = v)
                                .rigorous("Iris 静态/慢动抽样复用", "调试：抽样 LOD 关闭时隔帧复用上一帧 GPU 顶点缓冲，跳过 CPU 展开与上传。")
                                .rigorousDepends("未生效")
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
