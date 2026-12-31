/* 文件职责：跨平台安全打开本地模型或动作文件夹（不依赖 MC 易变动的 Util.OS 方法）。 */
package com.shiroha.mmdskin.ui.guide;

import com.shiroha.mmdskin.config.PathConstants;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.awt.Desktop;
import java.awt.GraphicsEnvironment;
import java.io.File;
import java.util.Locale;

public final class GuideDirectoryOpener {
    private static final Logger LOGGER = LogManager.getLogger();

    private GuideDirectoryOpener() {
    }

    public static boolean openModelDir() {
        return open(PathConstants.getEntityPlayerDir());
    }

    public static boolean openAnimDir() {
        return open(PathConstants.getCustomAnimDir());
    }

    public static boolean openModelAnimsDir(String modelDir) {
        if (modelDir == null || modelDir.isBlank()) {
            return openModelDir();
        }
        return open(PathConstants.getModelAnimsDirByPath(modelDir));
    }

    public static boolean open(File dir) {
        if (dir == null) {
            return false;
        }
        try {
            PathConstants.ensureDirectoryExists(dir);
            if (!GraphicsEnvironment.isHeadless() && Desktop.isDesktopSupported()) {
                Desktop desktop = Desktop.getDesktop();
                if (desktop.isSupported(Desktop.Action.OPEN)) {
                    desktop.open(dir);
                    return true;
                }
            }
            String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
            String path = dir.getAbsolutePath();
            ProcessBuilder pb;
            if (os.contains("win")) {
                pb = new ProcessBuilder("explorer.exe", path);
            } else if (os.contains("mac")) {
                pb = new ProcessBuilder("open", path);
            } else {
                pb = new ProcessBuilder("xdg-open", path);
            }
            pb.start();
            return true;
        } catch (Exception e) {
            LOGGER.warn("打开文件夹失败: {} - {}", dir.getAbsolutePath(), e.getMessage());
            return false;
        }
    }
}
