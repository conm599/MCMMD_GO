package com.shiroha.mmdskin.neoforge.config;

import com.shiroha.mmdskin.config.AbstractMmdSkinConfig;
import com.shiroha.mmdskin.config.ConfigData;
import com.shiroha.mmdskin.config.ConfigManager;
import net.neoforged.fml.loading.FMLPaths;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * NeoForge 配置实现
 * 继承 AbstractMmdSkinConfig，只需提供平台特定的 configPath
 */
public final class MmdSkinConfig extends AbstractMmdSkinConfig {
    private static final Logger logger = LogManager.getLogger();
    private static final String CONFIG_DIR_NAME = "mmdskin";
    private static final String LEGACY_CONFIG_DIR_NAME = "MmdSkin";
    private static MmdSkinConfig instance;
    private static Path configPath;

    private MmdSkinConfig() {
        this(resolveConfigPath(FMLPaths.CONFIGDIR.get()));
    }

    private MmdSkinConfig(Path resolvedPath) {
        super(ConfigData.load(resolvedPath));
        configPath = resolvedPath;
    }

    private static Path resolveConfigPath(Path configRoot) {
        Path newDir = configRoot.resolve(CONFIG_DIR_NAME);
        Path legacyDir = configRoot.resolve(LEGACY_CONFIG_DIR_NAME);
        if (!Files.isDirectory(legacyDir)) {
            return newDir;
        }
        try {
            if (Files.exists(newDir)) {
                if (Files.isSameFile(legacyDir, newDir)) {
                    // 大小写不敏感文件系统（如 Windows）：两者指向同一目录，直接使用小写路径
                    return newDir;
                }
                logger.warn("[MmdSkinConfig] 检测到旧配置目录 {} 与新目录 {} 同时存在，将优先使用新目录（旧目录未被覆盖或删除）",
                        legacyDir, newDir);
                return newDir;
            }
            Files.move(legacyDir, newDir);
            logger.info("[MmdSkinConfig] 已将旧配置目录 {} 迁移至 {}", legacyDir, newDir);
            return newDir;
        } catch (IOException e) {
            logger.warn("[MmdSkinConfig] 迁移旧配置目录 {} 至 {} 失败，将兼容读取旧目录", legacyDir, newDir, e);
            return legacyDir;
        }
    }

    public static void init() {
        instance = new MmdSkinConfig();
        ConfigManager.init(instance);
    }

    public static ConfigData getData() {
        return instance.data;
    }

    public static void save() {
        instance.data.save(configPath);
    }
}
