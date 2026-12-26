package com.shiroha.mmdskin.ui.selector.anim;

import com.shiroha.mmdskin.config.anim.AnimationPackMode;
import com.shiroha.mmdskin.config.anim.AnimationSelectionConfig;
import com.shiroha.mmdskin.config.anim.AnimationSlotRule;
import com.shiroha.mmdskin.config.anim.AnimationSlotSource;
import com.shiroha.mmdskin.config.anim.SprintVariant;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 纯 Java 动作选择界面草稿状态（不依赖任何 MC 类），便于完整单元测试。
 *
 * <p>切换顶部模式 Tab 时会保留用户在 {@link AnimationPackMode#CUSTOM} 下编辑的槽位草稿与死亡混选池。
 */
public final class AnimationSelectionState {
    public enum Category {
        MOVEMENT("mmdskin.anim.cat.movement"),
        COMBAT("mmdskin.anim.cat.combat"),
        HURT("mmdskin.anim.cat.hurt"),
        RAGDOLL("mmdskin.anim.cat.ragdoll"),
        OTHER("mmdskin.anim.cat.other");

        private final String translationKey;

        Category(String translationKey) {
            this.translationKey = translationKey;
        }

        public String translationKey() {
            return translationKey;
        }
    }

    public record SlotDescriptor(String slotKey, Category category, String labelKey, boolean hasBuiltinNew) {
    }

    public static final List<SlotDescriptor> ALL_SLOTS = List.of(
            new SlotDescriptor("walk", Category.MOVEMENT, "mmdskin.anim.slot.walk", true),
            new SlotDescriptor("sprint", Category.MOVEMENT, "mmdskin.anim.slot.sprint", true),
            new SlotDescriptor("air", Category.MOVEMENT, "mmdskin.anim.slot.air", true),
            new SlotDescriptor("idle", Category.MOVEMENT, "mmdskin.anim.slot.idle", false),
            new SlotDescriptor("sneak", Category.MOVEMENT, "mmdskin.anim.slot.sneak", false),
            new SlotDescriptor("swim", Category.MOVEMENT, "mmdskin.anim.slot.swim", true),
            new SlotDescriptor("crawl", Category.MOVEMENT, "mmdskin.anim.slot.crawl", false),
            new SlotDescriptor("lieDown", Category.MOVEMENT, "mmdskin.anim.slot.lieDown", false),
            new SlotDescriptor("elytraFly", Category.MOVEMENT, "mmdskin.anim.slot.elytraFly", false),

            new SlotDescriptor("mine", Category.COMBAT, "mmdskin.anim.slot.mine", true),
            new SlotDescriptor("place", Category.COMBAT, "mmdskin.anim.slot.place", true),
            new SlotDescriptor("swingRight", Category.COMBAT, "mmdskin.anim.slot.swingRight", false),
            new SlotDescriptor("swingLeft", Category.COMBAT, "mmdskin.anim.slot.swingLeft", true),
            new SlotDescriptor("itemActive_minecraft.iron_sword_Right_swinging", Category.COMBAT, "mmdskin.anim.slot.ironSwordSwing", true),
            new SlotDescriptor("itemActive_minecraft.bow_Left_using", Category.COMBAT, "mmdskin.anim.slot.bowUsing", true),

            new SlotDescriptor("hurt", Category.HURT, "mmdskin.anim.slot.hurt", true),

            new SlotDescriptor("sitDown", Category.OTHER, "mmdskin.anim.slot.sitDown", true),
            new SlotDescriptor("standUp", Category.OTHER, "mmdskin.anim.slot.standUp", true),
            new SlotDescriptor("sleep", Category.OTHER, "mmdskin.anim.slot.sleep", false),
            new SlotDescriptor("onClimbable", Category.OTHER, "mmdskin.anim.slot.onClimbable", false),
            new SlotDescriptor("onClimbableUp", Category.OTHER, "mmdskin.anim.slot.onClimbableUp", false),
            new SlotDescriptor("onClimbableDown", Category.OTHER, "mmdskin.anim.slot.onClimbableDown", false),
            new SlotDescriptor("ride", Category.OTHER, "mmdskin.anim.slot.ride", false),
            new SlotDescriptor("onHorse", Category.OTHER, "mmdskin.anim.slot.onHorse", false),
            new SlotDescriptor("Drink", Category.OTHER, "mmdskin.anim.slot.drink", true)
    );

    private AnimationPackMode mode;
    private SprintVariant sprintVariant;
    private boolean hurtEnabledInNewMode;
    private Category selectedCategory = Category.MOVEMENT;
    private String expandedSlotKey;
    private String searchQuery = "";
    private final Set<String> ragdollDeathPool = new LinkedHashSet<>();
    private final Map<String, AnimationSlotRule> slotRules = new LinkedHashMap<>();

    public AnimationSelectionState(AnimationSelectionConfig initial) {
        loadFrom(initial == null ? AnimationSelectionConfig.defaults() : initial);
    }

    public void loadFrom(AnimationSelectionConfig config) {
        this.mode = config.mode();
        this.sprintVariant = config.sprintVariant();
        this.hurtEnabledInNewMode = config.hurtEnabledInNewMode();
        this.ragdollDeathPool.clear();
        this.ragdollDeathPool.addAll(config.ragdollDeathPool());
        this.slotRules.clear();
        this.slotRules.putAll(AnimationSelectionConfig.defaultSlotRules());
        this.slotRules.putAll(config.slotRules());
        // 规范化历史配置：若某个没有内置新动作的槽位曾被误设为 NEW，自动回退为 OLD
        for (SlotDescriptor descriptor : ALL_SLOTS) {
            if (!descriptor.hasBuiltinNew()) {
                AnimationSlotRule rule = this.slotRules.get(descriptor.slotKey());
                if (rule != null && rule.source() == AnimationSlotSource.NEW) {
                    this.slotRules.put(descriptor.slotKey(), rule.withSource(AnimationSlotSource.OLD).withCustomFile(null));
                }
            }
        }
        this.expandedSlotKey = null;
    }

    public void resetDefaults() {
        loadFrom(AnimationSelectionConfig.defaults());
    }

    public AnimationPackMode mode() {
        return mode;
    }

    public void setMode(AnimationPackMode mode) {
        if (mode != null) {
            this.mode = mode;
            this.expandedSlotKey = null;
        }
    }

    public SprintVariant sprintVariant() {
        return sprintVariant;
    }

    public void setSprintVariant(SprintVariant variant) {
        if (variant != null) {
            this.sprintVariant = variant;
        }
    }

    public boolean hurtEnabledInNewMode() {
        return hurtEnabledInNewMode;
    }

    public void setHurtEnabledInNewMode(boolean enabled) {
        this.hurtEnabledInNewMode = enabled;
    }

    public Category selectedCategory() {
        return selectedCategory;
    }

    public void selectCategory(Category category) {
        if (category != null) {
            this.selectedCategory = category;
            this.expandedSlotKey = null;
        }
    }

    public String expandedSlotKey() {
        return expandedSlotKey;
    }

    public void toggleExpandedSlot(String slotKey) {
        if (slotKey == null || slotKey.equals(expandedSlotKey)) {
            this.expandedSlotKey = null;
        } else {
            this.expandedSlotKey = slotKey;
        }
    }

    public String searchQuery() {
        return searchQuery;
    }

    public void setSearchQuery(String query) {
        this.searchQuery = query == null ? "" : query.trim();
    }

    public AnimationSlotRule ruleFor(String slotKey) {
        return slotRules.getOrDefault(slotKey, AnimationSlotRule.of(AnimationSlotSource.OLD));
    }

    public static boolean slotHasBuiltinNew(String slotKey) {
        if (slotKey == null) {
            return false;
        }
        for (SlotDescriptor descriptor : ALL_SLOTS) {
            if (descriptor.slotKey().equals(slotKey)) {
                return descriptor.hasBuiltinNew();
            }
        }
        return true;
    }

    public void setSlotSource(String slotKey, AnimationSlotSource source) {
        if (slotKey == null || source == null) {
            return;
        }
        if (source == AnimationSlotSource.NEW && !slotHasBuiltinNew(slotKey)) {
            return;
        }
        AnimationSlotRule current = ruleFor(slotKey);
        if (source == AnimationSlotSource.CUSTOM) {
            slotRules.put(slotKey, current.withSource(source));
        } else {
            // 切到 新 / 旧 / 禁用 时清空残留的 customFile，避免界面副标题与解析结果继续命中旧文件
            slotRules.put(slotKey, current.withSource(source).withCustomFile(null));
            if (slotKey.equals(expandedSlotKey)) {
                expandedSlotKey = null;
            }
        }
    }

    public void setSlotCustomFile(String slotKey, String token) {
        if (slotKey == null || token == null || !AnimationSlotRule.isSafeEntryToken(token)) {
            return;
        }
        AnimationSlotRule current = ruleFor(slotKey);
        // 在自定义槽位下显式挑选具体文件时保持 source = CUSTOM，避免高亮按钮跳回 新 / 旧
        slotRules.put(slotKey, current.withSource(AnimationSlotSource.CUSTOM).withCustomFile(token));
    }

    public Set<String> ragdollDeathPool() {
        return Collections.unmodifiableSet(ragdollDeathPool);
    }

    public boolean isInDeathPool(String token) {
        return ragdollDeathPool.contains(token);
    }

    public void toggleDeathPoolEntry(String token) {
        if (token == null || !AnimationSlotRule.isSafeEntryToken(token)) {
            return;
        }
        if (!ragdollDeathPool.remove(token)) {
            ragdollDeathPool.add(token);
        }
    }

    public void selectAllDeathPool(List<String> candidates) {
        if (candidates == null) {
            return;
        }
        for (String token : candidates) {
            if (AnimationSlotRule.isSafeEntryToken(token)) {
                ragdollDeathPool.add(token);
            }
        }
    }

    public void clearDeathPool() {
        ragdollDeathPool.clear();
    }

    public List<SlotDescriptor> slotsFor(Category category) {
        String filter = searchQuery.toLowerCase(Locale.ROOT);
        List<SlotDescriptor> out = new ArrayList<>();
        for (SlotDescriptor descriptor : ALL_SLOTS) {
            if (descriptor.category() != category) {
                continue;
            }
            if (!filter.isEmpty() && !descriptor.slotKey().toLowerCase(Locale.ROOT).contains(filter)) {
                continue;
            }
            out.add(descriptor);
        }
        return out;
    }

    public AnimationSelectionConfig toConfig() {
        return new AnimationSelectionConfig(
                mode,
                sprintVariant,
                hurtEnabledInNewMode,
                new ArrayList<>(ragdollDeathPool),
                new LinkedHashMap<>(slotRules));
    }
}
