package com.shiroha.mmdskin.client.animation;

import com.shiroha.mmdskin.config.anim.AnimationSlotRule;

import java.io.File;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

/**
 * 扫描 {@code 3d-skin/} 下各动作目录的可用文件清单（纯文件系统只读工具）。
 */
public final class AnimationAssetCatalog {
    public static final String PREFIX_NEW = "new:";
    public static final String PREFIX_OLD = "old:";
    public static final String PREFIX_RAGDOLL = "ragdoll:";
    public static final String PREFIX_CUSTOM = "custom:";

    private final File defaultNewDir;
    private final File defaultOldDir;
    private final File ragdollDir;
    private final File customDir;

    private volatile List<String> newFiles = List.of();
    private volatile List<String> oldFiles = List.of();
    private volatile List<String> ragdollFiles = List.of();
    private volatile List<String> customFiles = List.of();

    public AnimationAssetCatalog(File defaultNewDir, File defaultOldDir, File ragdollDir, File customDir) {
        this.defaultNewDir = defaultNewDir;
        this.defaultOldDir = defaultOldDir;
        this.ragdollDir = ragdollDir;
        this.customDir = customDir;
        rescan();
    }

    public synchronized void rescan() {
        newFiles = listAnimFiles(defaultNewDir);
        oldFiles = listAnimFiles(defaultOldDir);
        ragdollFiles = listAnimFiles(ragdollDir);
        customFiles = listAnimFiles(customDir);
    }

    public File defaultNewDir() {
        return defaultNewDir;
    }

    public File defaultOldDir() {
        return defaultOldDir;
    }

    public File ragdollDir() {
        return ragdollDir;
    }

    public File customDir() {
        return customDir;
    }

    public List<String> newFiles() {
        return newFiles;
    }

    public List<String> oldFiles() {
        return oldFiles;
    }

    public List<String> ragdollFiles() {
        return ragdollFiles;
    }

    public List<String> customFiles() {
        return customFiles;
    }

    /** 返回供死亡布娃娃混选池勾选的全部候选 token（ragdoll:* + old:die.vmd + custom:*）。 */
    public List<String> listDeathPoolCandidates() {
        List<String> out = new ArrayList<>();
        for (String name : ragdollFiles) {
            out.add(PREFIX_RAGDOLL + name);
        }
        if (oldFiles.contains("die.vmd")) {
            out.add(PREFIX_OLD + "die.vmd");
        }
        for (String name : customFiles) {
            out.add(PREFIX_CUSTOM + name);
        }
        return Collections.unmodifiableList(out);
    }

    /** 返回供自定义单槽位选择的全部候选 token（new:* + old:* + custom:*）。 */
    public List<String> listAllCandidateTokens() {
        List<String> out = new ArrayList<>();
        for (String name : newFiles) {
            out.add(PREFIX_NEW + name);
        }
        for (String name : oldFiles) {
            out.add(PREFIX_OLD + name);
        }
        for (String name : customFiles) {
            out.add(PREFIX_CUSTOM + name);
        }
        return Collections.unmodifiableList(out);
    }

    /** 将带前缀的相对 token 解析为安全存在的绝对文件，拒绝任何路径穿越。 */
    public File resolveToken(String token) {
        if (!AnimationSlotRule.isSafeEntryToken(token)) {
            return null;
        }
        String trimmed = token.trim();
        int colon = trimmed.indexOf(':');
        if (colon < 0) {
            return existingSafeFile(customDir, trimmed);
        }
        String prefix = trimmed.substring(0, colon);
        String fileName = trimmed.substring(colon + 1);
        File baseDir = switch (prefix) {
            case "new" -> defaultNewDir;
            case "old" -> defaultOldDir;
            case "ragdoll" -> ragdollDir;
            case "custom" -> customDir;
            default -> null;
        };
        return existingSafeFile(baseDir, fileName);
    }

    public static File existingSafeFile(File directory, String fileName) {
        if (directory == null || !AnimationSlotRule.isSafeRelativeFileName(fileName)) {
            return null;
        }
        File candidate = new File(directory, fileName.trim());
        try {
            String baseCanonical = directory.getCanonicalPath();
            String fileCanonical = candidate.getCanonicalPath();
            if (!fileCanonical.startsWith(baseCanonical + File.separator)) {
                return null;
            }
        } catch (Exception ignored) {
            return null;
        }
        return candidate.isFile() ? candidate : null;
    }

    private static List<String> listAnimFiles(File directory) {
        if (directory == null || !directory.isDirectory()) {
            return List.of();
        }
        File[] files = directory.listFiles(file -> {
            if (!file.isFile()) {
                return false;
            }
            String lower = file.getName().toLowerCase(Locale.ROOT);
            return lower.endsWith(".vmd") || lower.endsWith(".fbx");
        });
        if (files == null || files.length == 0) {
            return List.of();
        }
        List<String> names = new ArrayList<>(files.length);
        for (File file : files) {
            if (AnimationSlotRule.isSafeRelativeFileName(file.getName())) {
                names.add(file.getName());
            }
        }
        Collections.sort(names, String.CASE_INSENSITIVE_ORDER);
        return Collections.unmodifiableList(names);
    }
}
