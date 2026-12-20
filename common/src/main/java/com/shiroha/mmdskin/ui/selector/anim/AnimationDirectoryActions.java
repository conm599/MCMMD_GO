package com.shiroha.mmdskin.ui.selector.anim;

import com.shiroha.mmdskin.config.PathConstants;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.io.File;
import java.io.IOException;
import java.util.Locale;

/**
 * 负责安全创建并打开 {@code 3d-skin/} 下对应的动作目录。
 */
public final class AnimationDirectoryActions {
    private static final Logger LOGGER = LogManager.getLogger();

    private AnimationDirectoryActions() {
    }

    public static void openForCategory(AnimationSelectionState.Category category) {
        File dir = switch (category) {
            case RAGDOLL -> PathConstants.getRagdollAnimDir();
            default -> PathConstants.getCustomAnimDir();
        };
        openDirectory(dir);
    }

    public static void openDirectory(File dir) {
        if (dir == null) {
            return;
        }
        PathConstants.ensureDirectoryExists(dir);
        String path = dir.getAbsolutePath();
        String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        try {
            if (os.contains("win")) {
                new ProcessBuilder("explorer.exe", path).start();
            } else if (os.contains("mac")) {
                new ProcessBuilder("open", path).start();
            } else {
                new ProcessBuilder("xdg-open", path).start();
            }
        } catch (IOException e) {
            LOGGER.warn("无法打开动作目录 {}: {}", path, e.getMessage());
        }
    }
}
