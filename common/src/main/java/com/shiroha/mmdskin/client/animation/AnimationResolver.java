package com.shiroha.mmdskin.client.animation;

import com.shiroha.mmdskin.config.anim.AnimationPackMode;
import com.shiroha.mmdskin.config.anim.AnimationSelectionConfig;
import com.shiroha.mmdskin.config.anim.AnimationSlotRule;
import com.shiroha.mmdskin.config.anim.AnimationSlotSource;
import com.shiroha.mmdskin.config.anim.SprintVariant;

import java.io.File;
import java.util.List;
import java.util.Map;
import java.util.Random;

/**
 * 纯解析器：根据全局模式（内置新动作 / 内置旧动作 / 自定义）、槽位规则与目录资产返回目标动画文件。
 *
 * <p>本类不包含任何 native 调用或 MC 实体引用，方便在 JUnit 中完整测试。
 */
public final class AnimationResolver {
    private static final String[] EXTENSIONS = {".vmd", ".fbx"};

    private static final Map<String, String> NEW_FILE_MAP = Map.ofEntries(
            Map.entry("walk", "walk.vmd"),
            Map.entry("sprint", "run.vmd"),
            Map.entry("air", "jump.vmd"),
            Map.entry("mine", "mine.vmd"),
            Map.entry("place", "place.vmd"),
            Map.entry("hurt", "hurt.vmd"),
            Map.entry("sitDown", "sit_down.vmd"),
            Map.entry("standUp", "stand_up.vmd"),
            Map.entry("swingLeft", "swingLeft.vmd"),
            Map.entry("Drink", "Drink.vmd"),
            Map.entry("itemActive_minecraft.bow_Left_using", "itemActive_minecraft.bow_Left_using.vmd"),
            Map.entry("itemActive_minecraft.crossbow_Right_using", "itemActive_minecraft.crossbow_Right_using.vmd"),
            Map.entry("itemActive_minecraft.crossbow_Left_using", "itemActive_minecraft.crossbow_Left_using.vmd"),
            Map.entry("itemActive_minecraft.iron_sword_Right_swinging", "itemActive_minecraft.iron_sword_Right_swinging.vmd"),
            Map.entry("swim", "swim.vmd")
    );

    private static final Map<String, String> OLD_FALLBACK_MAP = Map.of(
            "mine", "swingRight.vmd",
            "place", "swingRight.vmd"
    );

    private final Random random;

    public AnimationResolver() {
        this(new Random());
    }

    public AnimationResolver(Random random) {
        this.random = random == null ? new Random() : random;
    }

    /**
     * 解析全局动作库层面应该播放的文件（不包含模型级 animations.json / anims 覆盖，
     * 后者由 {@link AnimationRepository} 最优先处理）。
     */
    public File resolveGlobal(String animationKey, AnimationSelectionConfig config, AnimationAssetCatalog catalog) {
        if (animationKey == null || animationKey.isBlank() || config == null || catalog == null) {
            return null;
        }
        return switch (config.mode()) {
            case BUILTIN_NEW -> resolveBuiltinNew(animationKey, config, catalog);
            case BUILTIN_OLD -> resolveBuiltinOld(animationKey, catalog);
            case CUSTOM -> resolveCustom(animationKey, config, catalog);
        };
    }

    private File resolveBuiltinNew(String key, AnimationSelectionConfig config, AnimationAssetCatalog catalog) {
        // 跳跃(air)默认使用旧行为（不播 jump.vmd），仅在自定义模式切换后启用
        if ("air".equals(key)) {
            return null;
        }
        if ("hurt".equals(key) && !config.hurtEnabledInNewMode()) {
            return null;
        }
        if ("sprint".equals(key)) {
            return resolveSprintNew(config.sprintVariant(), catalog);
        }
        File newFile = resolveFromNewDir(key, catalog);
        if (newFile != null) {
            return newFile;
        }
        // 新包未重做的动作自动回退内置旧动作
        return resolveBuiltinOld(key, catalog);
    }

    private File resolveBuiltinOld(String key, AnimationAssetCatalog catalog) {
        // 内置旧包没有受击动作、跳跃、坐下、起身
        if ("hurt".equals(key) || "air".equals(key) || "sitDown".equals(key) || "standUp".equals(key)) {
            return null;
        }
        File byKey = findByStem(catalog.defaultOldDir(), key);
        if (byKey != null) {
            return byKey;
        }
        String fallbackFile = OLD_FALLBACK_MAP.get(key);
        if (fallbackFile != null) {
            return AnimationAssetCatalog.existingSafeFile(catalog.defaultOldDir(), fallbackFile);
        }
        return null;
    }

    private File resolveCustom(String key, AnimationSelectionConfig config, AnimationAssetCatalog catalog) {
        AnimationSlotRule rule = config.ruleFor(key);
        return switch (rule.source()) {
            case DISABLED -> null;
            case NEW -> {
                if (rule.randomFromPool() && !rule.poolEntries().isEmpty()) {
                    File pooled = pickFromPool(rule.poolEntries(), catalog);
                    if (pooled != null) {
                        yield pooled;
                    }
                }
                if (rule.customFile() != null && rule.customFile().startsWith("new:")) {
                    File explicit = catalog.resolveToken(rule.customFile());
                    if (explicit != null) {
                        yield explicit;
                    }
                }
                if ("sprint".equals(key)) {
                    yield resolveSprintNew(config.sprintVariant(), catalog);
                }
                File newFile = resolveFromNewDir(key, catalog);
                yield newFile != null ? newFile : resolveBuiltinOld(key, catalog);
            }
            case OLD -> {
                if (rule.customFile() != null && rule.customFile().startsWith("old:")) {
                    File explicit = catalog.resolveToken(rule.customFile());
                    if (explicit != null) {
                        yield explicit;
                    }
                }
                yield findByStem(catalog.defaultOldDir(), key);
            }
            case CUSTOM -> {
                if (rule.randomFromPool() && !rule.poolEntries().isEmpty()) {
                    File pooled = pickFromPool(rule.poolEntries(), catalog);
                    if (pooled != null) {
                        yield pooled;
                    }
                }
                if (rule.customFile() != null) {
                    File explicit = catalog.resolveToken(rule.customFile());
                    if (explicit != null) {
                        yield explicit;
                    }
                }
                yield findByStem(catalog.customDir(), key);
            }
        };
    }

    private File resolveSprintNew(SprintVariant variant, AnimationAssetCatalog catalog) {
        File run = AnimationAssetCatalog.existingSafeFile(catalog.defaultNewDir(), "run.vmd");
        File jog = AnimationAssetCatalog.existingSafeFile(catalog.defaultNewDir(), "jog.vmd");
        File chosen = switch (variant) {
            case JOG -> jog != null ? jog : run;
            case RANDOM -> {
                if (run != null && jog != null) {
                    yield random.nextBoolean() ? run : jog;
                }
                yield run != null ? run : jog;
            }
            case RUN -> run != null ? run : jog;
        };
        if (chosen != null) {
            return chosen;
        }
        return findByStem(catalog.defaultOldDir(), "sprint");
    }

    private File resolveFromNewDir(String key, AnimationAssetCatalog catalog) {
        String mapped = NEW_FILE_MAP.get(key);
        if (mapped != null) {
            File exact = AnimationAssetCatalog.existingSafeFile(catalog.defaultNewDir(), mapped);
            if (exact != null) {
                return exact;
            }
        }
        return findByStem(catalog.defaultNewDir(), key);
    }

    private File pickFromPool(List<String> entries, AnimationAssetCatalog catalog) {
        if (entries == null || entries.isEmpty()) {
            return null;
        }
        List<File> available = entries.stream()
                .map(catalog::resolveToken)
                .filter(file -> file != null && file.isFile())
                .toList();
        if (available.isEmpty()) {
            return null;
        }
        return available.get(random.nextInt(available.size()));
    }

    public static File findByStem(File directory, String stem) {
        if (directory == null || stem == null || stem.isBlank()) {
            return null;
        }
        if (stem.contains("..") || stem.contains("/") || stem.contains("\\") || stem.contains(":")) {
            return null;
        }
        for (String ext : EXTENSIONS) {
            File candidate = AnimationAssetCatalog.existingSafeFile(directory, stem + ext);
            if (candidate != null) {
                return candidate;
            }
        }
        return null;
    }

    /** 检查某个槽位在当前配置下是否明确被禁用（用于在日志和控制器侧静默跳过）。 */
    public static boolean isSlotExplicitlyDisabled(String key, AnimationSelectionConfig config) {
        if (key == null || config == null) {
            return false;
        }
        if (config.mode() == AnimationPackMode.BUILTIN_NEW) {
            if ("air".equals(key)) {
                return true;
            }
            return "hurt".equals(key) && !config.hurtEnabledInNewMode();
        }
        if (config.mode() == AnimationPackMode.BUILTIN_OLD) {
            return "hurt".equals(key) || "air".equals(key) || "sitDown".equals(key) || "standUp".equals(key);
        }
        return config.ruleFor(key).source() == AnimationSlotSource.DISABLED;
    }
}
