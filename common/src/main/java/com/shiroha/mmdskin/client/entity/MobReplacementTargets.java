/* 文件职责：动态枚举可配置模型替换的生物目标（基于注册表与属性表，零硬编码），并附带分类与已绑定实体标签。 */
package com.shiroha.mmdskin.client.entity;

import java.text.Collator;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import net.minecraft.core.Holder;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.MobCategory;
import net.minecraft.world.entity.ai.attributes.DefaultAttributes;

public final class MobReplacementTargets {
    public static final String CATEGORY_ALL = "ALL";
    public static final String CATEGORY_MONSTER = "MONSTER";
    public static final String CATEGORY_CREATURE = "CREATURE";
    public static final String CATEGORY_AQUATIC = "AQUATIC";
    public static final String CATEGORY_AMBIENT = "AMBIENT";
    public static final String CATEGORY_MISC = "MISC";

    public static final List<String> CATEGORY_ORDER = List.of(
            CATEGORY_MONSTER,
            CATEGORY_CREATURE,
            CATEGORY_AQUATIC,
            CATEGORY_AMBIENT,
            CATEGORY_MISC
    );

    private MobReplacementTargets() {
    }

    /**
     * 每次调用按当前注册表与已绑定标签实时采集：
     * <ul>
     *   <li>在标题界面未进世界时也能通过 {@link DefaultAttributes#hasSupplier} 完整列出全部原版生物；</li>
     *   <li>进入世界后数据包标签已绑定，{@link Holder#tags()} 会自动带上全部原版与模组标签，无需硬编码标签名。</li>
     * </ul>
     */
    public static List<Target> all() {
        List<Target> targets = new ArrayList<>();
        for (EntityType<?> entityType : BuiltInRegistries.ENTITY_TYPE) {
            if (!isSupported(entityType)) {
                continue;
            }
            Identifier entityTypeId = BuiltInRegistries.ENTITY_TYPE.getKey(entityType);
            if (entityTypeId == null) {
                continue;
            }
            String categoryKey = normalizeCategoryKey(entityType.getCategory().name());
            boolean vanilla = "minecraft".equals(entityTypeId.getNamespace());
            List<String> tagIds = readBoundTagIds(entityType);
            targets.add(new Target(entityTypeId, entityType, entityType.getDescription(), categoryKey, vanilla, tagIds));
        }
        Collator collator = Collator.getInstance(Locale.getDefault());
        collator.setStrength(Collator.SECONDARY);
        targets.sort(Comparator
                .comparing((Target t) -> t.displayName().getString(), collator)
                .thenComparing(t -> t.entityTypeId().toString()));
        return List.copyOf(targets);
    }

    public static boolean isSupported(EntityType<?> entityType) {
        if (entityType == null) {
            return false;
        }
        boolean isPlayer = entityType == EntityTypes.PLAYER;
        boolean hasAttributes = DefaultAttributes.hasSupplier(entityType);
        boolean isNonMiscCategory = entityType.getCategory() != MobCategory.MISC;
        return isSupportedEntity(isPlayer, hasAttributes, isNonMiscCategory);
    }

    /**
     * 纯判断逻辑：排除玩家；只要注册了生物属性（covers villager/iron_golem/snow_golem/copper_golem/armor_stand/mannequin
     * 以及全部模组生物和未来版本新生物）或属于非 MISC 生物分类，即纳入可替换目标。
     */
    public static boolean isSupportedEntity(boolean isPlayer, boolean hasAttributes, boolean isNonMiscCategory) {
        if (isPlayer) {
            return false;
        }
        return hasAttributes || isNonMiscCategory;
    }

    public static String normalizeCategoryKey(String rawCategoryName) {
        if (rawCategoryName == null || rawCategoryName.isBlank()) {
            return CATEGORY_MISC;
        }
        return switch (rawCategoryName.toUpperCase(Locale.ROOT)) {
            case "MONSTER" -> CATEGORY_MONSTER;
            case "CREATURE" -> CATEGORY_CREATURE;
            case "AMBIENT" -> CATEGORY_AMBIENT;
            case "AXOLOTLS", "WATER_CREATURE", "WATER_AMBIENT", "UNDERGROUND_WATER_CREATURE" -> CATEGORY_AQUATIC;
            default -> CATEGORY_MISC;
        };
    }

    public static int categoryRank(String categoryKey) {
        int idx = CATEGORY_ORDER.indexOf(normalizeCategoryKey(categoryKey));
        return idx >= 0 ? idx : CATEGORY_ORDER.size();
    }

    public static boolean matchesSearch(String queryLower, String entityTypeId, String displayName,
                                        String currentModel, List<String> tagIds) {
        if (queryLower == null || queryLower.isBlank()) {
            return true;
        }
        String needle = queryLower.trim().toLowerCase(Locale.ROOT);
        boolean tagOnly = needle.startsWith("#");
        String tagNeedle = tagOnly ? needle.substring(1) : needle;
        if (!tagOnly) {
            if (containsIgnoreCase(displayName, needle)
                    || containsIgnoreCase(entityTypeId, needle)
                    || containsIgnoreCase(currentModel, needle)) {
                return true;
            }
        }
        if (tagNeedle.isEmpty() || tagIds == null || tagIds.isEmpty()) {
            return false;
        }
        for (String tag : tagIds) {
            if (containsIgnoreCase(tag, tagNeedle)) {
                return true;
            }
        }
        return false;
    }

    public static String findMatchedTag(String queryLower, List<String> tagIds) {
        if (queryLower == null || queryLower.isBlank() || tagIds == null || tagIds.isEmpty()) {
            return null;
        }
        String needle = queryLower.trim().toLowerCase(Locale.ROOT);
        if (needle.startsWith("#")) {
            needle = needle.substring(1);
        }
        if (needle.isEmpty()) {
            return null;
        }
        for (String tag : tagIds) {
            if (containsIgnoreCase(tag, needle)) {
                return tag;
            }
        }
        return null;
    }

    private static List<String> readBoundTagIds(EntityType<?> entityType) {
        Holder<EntityType<?>> holder = BuiltInRegistries.ENTITY_TYPE.wrapAsHolder(entityType);
        List<String> tags = holder.tags()
                .map(tagKey -> tagKey.location().toString().toLowerCase(Locale.ROOT))
                .distinct()
                .sorted()
                .toList();
        return tags;
    }

    private static boolean containsIgnoreCase(String value, String lowerNeedle) {
        return value != null && !value.isEmpty() && value.toLowerCase(Locale.ROOT).contains(lowerNeedle);
    }

    public record Target(
            Identifier entityTypeId,
            EntityType<?> entityType,
            Component displayName,
            String categoryKey,
            boolean vanilla,
            List<String> tagIds
    ) {
        public Target {
            categoryKey = normalizeCategoryKey(categoryKey);
            tagIds = tagIds == null ? List.of() : List.copyOf(tagIds);
        }
    }
}
