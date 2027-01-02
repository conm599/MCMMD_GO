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

        SettingItem rigorous(String rigorousLabel, String rigorousHint) {
            if (rigorousLabel != null && !rigorousLabel.isEmpty()) {
                this.rigorousLabel = rigorousLabel;
            }
            if (rigorousHint != null) {
                this.rigorousHint = rigorousHint;
            }
            return this;
        }

        SettingItem rigorousWarning(String rigorousWarning) {
            this.rigorousWarning = rigorousWarning;
            return this;
        }

        SettingItem rigorousDepends(String rigorousDependsHint) {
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

        SettingsVisualTabs.addTabs(tabs);
        SettingsPhysicsTabs.addTabs(tabs);
        SettingsNetworkTabs.addTabs(tabs);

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
