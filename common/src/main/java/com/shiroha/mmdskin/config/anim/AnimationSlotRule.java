package com.shiroha.mmdskin.config.anim;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * 单个动作槽位的选择规则（不可变值对象）。
 *
 * <p>{@code customFile} 与 {@code poolEntries} 仅保存相对标识（例如 {@code new:run.vmd}、
 * {@code old:die.vmd}、{@code ragdoll:death_01_supine_spread.vmd}、{@code custom:foo.vmd}），
 * 严禁包含路径穿越片段。
 */
public record AnimationSlotRule(
        AnimationSlotSource source,
        String customFile,
        List<String> poolEntries,
        boolean randomFromPool) {

    public AnimationSlotRule {
        source = source == null ? AnimationSlotSource.NEW : source;
        customFile = sanitizeToken(customFile);
        poolEntries = sanitizeList(poolEntries);
    }

    public static AnimationSlotRule of(AnimationSlotSource source) {
        return new AnimationSlotRule(source, null, List.of(), false);
    }

    public static AnimationSlotRule custom(String customFile) {
        return new AnimationSlotRule(AnimationSlotSource.CUSTOM, customFile, List.of(), false);
    }

    public static AnimationSlotRule pool(AnimationSlotSource source, List<String> entries) {
        return new AnimationSlotRule(source, null, entries, true);
    }

    public AnimationSlotRule withSource(AnimationSlotSource nextSource) {
        return new AnimationSlotRule(nextSource, customFile, poolEntries, randomFromPool);
    }

    public AnimationSlotRule withCustomFile(String nextFile) {
        return new AnimationSlotRule(source, nextFile, poolEntries, randomFromPool);
    }

    public AnimationSlotRule withPool(List<String> nextPool, boolean random) {
        return new AnimationSlotRule(source, customFile, nextPool, random);
    }

    public static boolean isSafeRelativeFileName(String name) {
        if (name == null || name.isBlank()) {
            return false;
        }
        String trimmed = name.trim();
        if (trimmed.contains("..") || trimmed.contains("/") || trimmed.contains("\\") || trimmed.contains(":")) {
            return false;
        }
        String lower = trimmed.toLowerCase(java.util.Locale.ROOT);
        return lower.endsWith(".vmd") || lower.endsWith(".fbx");
    }

    public static boolean isSafeEntryToken(String token) {
        if (token == null || token.isBlank()) {
            return false;
        }
        String trimmed = token.trim();
        int colon = trimmed.indexOf(':');
        if (colon <= 0 || colon == trimmed.length() - 1) {
            return isSafeRelativeFileName(trimmed);
        }
        String prefix = trimmed.substring(0, colon);
        String file = trimmed.substring(colon + 1);
        if (!prefix.equals("new") && !prefix.equals("old") && !prefix.equals("ragdoll") && !prefix.equals("custom")) {
            return false;
        }
        return isSafeRelativeFileName(file);
    }

    private static String sanitizeToken(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String trimmed = raw.trim();
        return isSafeEntryToken(trimmed) ? trimmed : null;
    }

    private static List<String> sanitizeList(List<String> raw) {
        if (raw == null || raw.isEmpty()) {
            return List.of();
        }
        List<String> clean = new ArrayList<>(raw.size());
        for (String item : raw) {
            String safe = sanitizeToken(item);
            if (safe != null && !clean.contains(safe)) {
                clean.add(safe);
            }
        }
        return List.copyOf(clean);
    }
}
