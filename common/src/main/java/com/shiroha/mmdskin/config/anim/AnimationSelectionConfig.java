package com.shiroha.mmdskin.config.anim;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.shiroha.mmdskin.config.PathConstants;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 独立管理 {@code config/mmdskin/animation_selection.json}。
 *
 * <p>默认启用 {@link AnimationPackMode#BUILTIN_NEW}：
 * <ul>
 *   <li>奔跑默认 {@link SprintVariant#RUN}（快跑 03），可在界面切慢跑 02 或随机混选；</li>
 *   <li>受击 {@code hurt}、坐下 {@code sitDown}、起身 {@code standUp}、挖矿 {@code mine}、放置 {@code place}、
 *       左手挥动 {@code swingLeft}、游泳 {@code swim} 默认启用新动作；跳跃 {@code air} 默认旧行为；</li>
 *   <li>布娃娃死亡前置动作池默认收录 8 个新前置动作（可混选旧 {@code die.vmd} 与自定义 VMD）。</li>
 * </ul>
 */
public final class AnimationSelectionConfig {
    private static final Logger LOGGER = LogManager.getLogger();
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static final int SCHEMA_VERSION = 1;

    public static final List<String> DEFAULT_RAGDOLL_DEATH_FILES = List.of(
            "death_01_supine_spread.vmd",
            "death_02_prone.vmd",
            "death_03_left_curl.vmd",
            "death_04_right_spread.vmd",
            "death_05_kneel_prone.vmd",
            "death_06_supine_tuck.vmd",
            "death_07_prone_reach.vmd",
            "death_08_supine_twist.vmd"
    );

    public static final List<String> DEFAULT_RAGDOLL_DEATH_TOKENS = DEFAULT_RAGDOLL_DEATH_FILES.stream()
            .map(name -> "ragdoll:" + name)
            .toList();

    private static volatile AnimationSelectionConfig cached;

    private final AnimationPackMode mode;
    private final SprintVariant sprintVariant;
    private final boolean hurtEnabledInNewMode;
    private final List<String> ragdollDeathPool;
    private final Map<String, AnimationSlotRule> slotRules;

    public AnimationSelectionConfig(
            AnimationPackMode mode,
            SprintVariant sprintVariant,
            boolean hurtEnabledInNewMode,
            List<String> ragdollDeathPool,
            Map<String, AnimationSlotRule> slotRules) {
        this.mode = mode == null ? AnimationPackMode.BUILTIN_NEW : mode;
        this.sprintVariant = sprintVariant == null ? SprintVariant.RUN : sprintVariant;
        this.hurtEnabledInNewMode = hurtEnabledInNewMode;
        this.ragdollDeathPool = sanitizePool(ragdollDeathPool);
        Map<String, AnimationSlotRule> cleanRules = new LinkedHashMap<>();
        if (slotRules != null) {
            slotRules.forEach((slot, rule) -> {
                if (slot != null && !slot.isBlank() && rule != null) {
                    cleanRules.put(slot, rule);
                }
            });
        }
        this.slotRules = Collections.unmodifiableMap(cleanRules);
    }

    public static AnimationSelectionConfig defaults() {
        Map<String, AnimationSlotRule> rules = defaultSlotRules();
        return new AnimationSelectionConfig(
                AnimationPackMode.BUILTIN_NEW,
                SprintVariant.RUN,
                true,
                DEFAULT_RAGDOLL_DEATH_TOKENS,
                rules);
    }

    public static Map<String, AnimationSlotRule> defaultSlotRules() {
        Map<String, AnimationSlotRule> rules = new LinkedHashMap<>();
        // 新动作重做过且默认启用的槽位
        rules.put("walk", AnimationSlotRule.of(AnimationSlotSource.NEW));
        rules.put("sprint", AnimationSlotRule.of(AnimationSlotSource.NEW));
        rules.put("air", AnimationSlotRule.of(AnimationSlotSource.OLD));
        rules.put("mine", AnimationSlotRule.of(AnimationSlotSource.NEW));
        rules.put("place", AnimationSlotRule.of(AnimationSlotSource.NEW));
        rules.put("hurt", AnimationSlotRule.of(AnimationSlotSource.NEW));
        rules.put("sitDown", AnimationSlotRule.of(AnimationSlotSource.NEW));
        rules.put("standUp", AnimationSlotRule.of(AnimationSlotSource.NEW));
        // 死亡布娃娃前置动作池（默认 8 个新动作）
        rules.put("die", AnimationSlotRule.pool(AnimationSlotSource.NEW, DEFAULT_RAGDOLL_DEATH_TOKENS));
        // 尚未重做的旧动作槽位
        rules.put("idle", AnimationSlotRule.of(AnimationSlotSource.OLD));
        rules.put("sneak", AnimationSlotRule.of(AnimationSlotSource.OLD));
        rules.put("swim", AnimationSlotRule.of(AnimationSlotSource.NEW));
        rules.put("crawl", AnimationSlotRule.of(AnimationSlotSource.OLD));
        rules.put("lieDown", AnimationSlotRule.of(AnimationSlotSource.OLD));
        rules.put("sleep", AnimationSlotRule.of(AnimationSlotSource.OLD));
        rules.put("elytraFly", AnimationSlotRule.of(AnimationSlotSource.OLD));
        rules.put("onClimbable", AnimationSlotRule.of(AnimationSlotSource.OLD));
        rules.put("onClimbableUp", AnimationSlotRule.of(AnimationSlotSource.OLD));
        rules.put("onClimbableDown", AnimationSlotRule.of(AnimationSlotSource.OLD));
        rules.put("ride", AnimationSlotRule.of(AnimationSlotSource.OLD));
        rules.put("onHorse", AnimationSlotRule.of(AnimationSlotSource.OLD));
        rules.put("swingRight", AnimationSlotRule.of(AnimationSlotSource.OLD));
        rules.put("swingLeft", AnimationSlotRule.of(AnimationSlotSource.NEW));
        rules.put("itemActive_minecraft.iron_sword_Right_swinging", AnimationSlotRule.of(AnimationSlotSource.NEW));
        rules.put("itemActive_minecraft.bow_Left_using", AnimationSlotRule.of(AnimationSlotSource.NEW));
        rules.put("itemActive_minecraft.crossbow_Right_using", AnimationSlotRule.of(AnimationSlotSource.NEW));
        rules.put("itemActive_minecraft.crossbow_Left_using", AnimationSlotRule.of(AnimationSlotSource.NEW));
        rules.put("Drink", AnimationSlotRule.of(AnimationSlotSource.NEW));
        return rules;
    }

    public AnimationPackMode mode() {
        return mode;
    }

    public SprintVariant sprintVariant() {
        return sprintVariant;
    }

    public boolean hurtEnabledInNewMode() {
        return hurtEnabledInNewMode;
    }

    public List<String> ragdollDeathPool() {
        return ragdollDeathPool;
    }

    public Map<String, AnimationSlotRule> slotRules() {
        return slotRules;
    }

    public AnimationSlotRule ruleFor(String slot) {
        if (slot == null) {
            return AnimationSlotRule.of(AnimationSlotSource.OLD);
        }
        AnimationSlotRule existing = slotRules.get(slot);
        if (existing != null) {
            return existing;
        }
        if ("walk".equals(slot) || "sprint".equals(slot)
                || "mine".equals(slot) || "place".equals(slot) || "hurt".equals(slot)
                || "sitDown".equals(slot) || "standUp".equals(slot)
                || "swim".equals(slot) || "swingLeft".equals(slot)
                || "itemActive_minecraft.crossbow_Right_using".equals(slot)
                || "itemActive_minecraft.crossbow_Left_using".equals(slot)) {
            return AnimationSlotRule.of(AnimationSlotSource.NEW);
        }
        return AnimationSlotRule.of(AnimationSlotSource.OLD);
    }

    public static AnimationSelectionConfig current() {
        AnimationSelectionConfig local = cached;
        if (local != null) {
            return local;
        }
        synchronized (AnimationSelectionConfig.class) {
            if (cached == null) {
                cached = loadFrom(PathConstants.getAnimationSelectionConfigFile().toPath());
            }
            return cached;
        }
    }

    public static void reload() {
        synchronized (AnimationSelectionConfig.class) {
            cached = loadFrom(PathConstants.getAnimationSelectionConfigFile().toPath());
        }
    }

    public static void save(AnimationSelectionConfig config) {
        AnimationSelectionConfig target = config == null ? defaults() : config;
        saveTo(PathConstants.getAnimationSelectionConfigFile().toPath(), target);
        synchronized (AnimationSelectionConfig.class) {
            cached = target;
        }
    }

    public static void setCachedForTests(AnimationSelectionConfig config) {
        cached = config;
    }

    public static AnimationSelectionConfig loadFrom(Path filePath) {
        if (filePath == null || !Files.isRegularFile(filePath)) {
            return defaults();
        }
        try {
            String json = Files.readString(filePath, StandardCharsets.UTF_8);
            return fromJson(json);
        } catch (Exception e) {
            LOGGER.warn("读取动作选择配置失败，回退默认值: {}", e.getMessage());
            return defaults();
        }
    }

    public static void saveTo(Path filePath, AnimationSelectionConfig config) {
        if (filePath == null || config == null) {
            return;
        }
        try {
            File parent = filePath.toFile().getParentFile();
            if (parent != null && !parent.exists()) {
                parent.mkdirs();
            }
            Files.writeString(filePath, toJson(config), StandardCharsets.UTF_8);
        } catch (IOException e) {
            LOGGER.warn("保存动作选择配置失败: {}", e.getMessage());
        }
    }

    public static String toJson(AnimationSelectionConfig config) {
        JsonObject root = new JsonObject();
        root.addProperty("schemaVersion", SCHEMA_VERSION);
        root.addProperty("mode", config.mode.id());
        root.addProperty("sprintVariant", config.sprintVariant.id());
        root.addProperty("hurtEnabledInNewMode", config.hurtEnabledInNewMode);

        JsonArray deathArr = new JsonArray();
        for (String entry : config.ragdollDeathPool) {
            deathArr.add(entry);
        }
        root.add("ragdollDeathPool", deathArr);

        JsonObject slotsObj = new JsonObject();
        config.slotRules.forEach((slot, rule) -> {
            JsonObject ruleObj = new JsonObject();
            ruleObj.addProperty("source", rule.source().id());
            if (rule.customFile() != null) {
                ruleObj.addProperty("customFile", rule.customFile());
            }
            if (!rule.poolEntries().isEmpty()) {
                JsonArray pool = new JsonArray();
                for (String item : rule.poolEntries()) {
                    pool.add(item);
                }
                ruleObj.add("pool", pool);
            }
            if (rule.randomFromPool()) {
                ruleObj.addProperty("randomFromPool", true);
            }
            slotsObj.add(slot, ruleObj);
        });
        root.add("slots", slotsObj);
        return GSON.toJson(root);
    }

    public static AnimationSelectionConfig fromJson(String json) {
        if (json == null || json.isBlank()) {
            return defaults();
        }
        try {
            JsonElement parsed = JsonParser.parseString(json);
            if (!parsed.isJsonObject()) {
                return defaults();
            }
            JsonObject root = parsed.getAsJsonObject();
            AnimationPackMode mode = root.has("mode")
                    ? AnimationPackMode.fromId(safeString(root.get("mode")))
                    : AnimationPackMode.BUILTIN_NEW;
            SprintVariant sprintVariant = root.has("sprintVariant")
                    ? SprintVariant.fromId(safeString(root.get("sprintVariant")))
                    : SprintVariant.RUN;
            boolean hurtEnabled = !root.has("hurtEnabledInNewMode")
                    || safeBoolean(root.get("hurtEnabledInNewMode"), true);

            List<String> deathPool = root.has("ragdollDeathPool") && root.get("ragdollDeathPool").isJsonArray()
                    ? readStringArray(root.getAsJsonArray("ragdollDeathPool"))
                    : DEFAULT_RAGDOLL_DEATH_TOKENS;

            Map<String, AnimationSlotRule> rules = new LinkedHashMap<>(defaultSlotRules());
            if (root.has("slots") && root.get("slots").isJsonObject()) {
                JsonObject slotsObj = root.getAsJsonObject("slots");
                for (Map.Entry<String, JsonElement> entry : slotsObj.entrySet()) {
                    if (!entry.getValue().isJsonObject()) {
                        continue;
                    }
                    String slot = entry.getKey();
                    JsonObject r = entry.getValue().getAsJsonObject();
                    AnimationSlotRule fallbackRule = rules.getOrDefault(slot, AnimationSlotRule.of(AnimationSlotSource.OLD));
                    AnimationSlotSource source = AnimationSlotSource.fromId(safeString(r.get("source")), fallbackRule.source());
                    String customFile = safeString(r.get("customFile"));
                    List<String> pool = r.has("pool") && r.get("pool").isJsonArray()
                            ? readStringArray(r.getAsJsonArray("pool"))
                            : List.of();
                    boolean random = r.has("randomFromPool") && safeBoolean(r.get("randomFromPool"), false);
                    rules.put(slot, new AnimationSlotRule(source, customFile, pool, random));
                }
            }
            return new AnimationSelectionConfig(mode, sprintVariant, hurtEnabled, deathPool, rules);
        } catch (Exception e) {
            LOGGER.warn("解析动作选择 JSON 失败，回退默认值: {}", e.getMessage());
            return defaults();
        }
    }

    private static List<String> sanitizePool(List<String> raw) {
        if (raw == null) {
            return List.of();
        }
        List<String> clean = new ArrayList<>(raw.size());
        for (String item : raw) {
            if (item != null && !item.isBlank() && AnimationSlotRule.isSafeEntryToken(item)) {
                String trimmed = item.trim();
                if (!clean.contains(trimmed)) {
                    clean.add(trimmed);
                }
            }
        }
        return List.copyOf(clean);
    }

    private static List<String> readStringArray(JsonArray arr) {
        List<String> out = new ArrayList<>(arr.size());
        for (JsonElement el : arr) {
            String str = safeString(el);
            if (str != null && !str.isBlank()) {
                out.add(str);
            }
        }
        return out;
    }

    private static String safeString(JsonElement el) {
        return el != null && el.isJsonPrimitive() && el.getAsJsonPrimitive().isString()
                ? el.getAsString()
                : null;
    }

    private static boolean safeBoolean(JsonElement el, boolean fallback) {
        return el != null && el.isJsonPrimitive() && el.getAsJsonPrimitive().isBoolean()
                ? el.getAsBoolean()
                : fallback;
    }
}
