package com.shiroha.mmdskin.config;

import java.io.File;
import java.nio.file.Path;

/**
 * 路径常量类，集中管理所有文件路径
 */

public final class PathConstants {

    public static final String SKIN_ROOT_DIR = "3d-skin";
    public static final String CONFIG_ROOT_DIR = "config/mmdskin";

    public static final String ENTITY_PLAYER_DIR = "EntityPlayer";
    public static final String SCENE_MODEL_DIR = "SceneModel";

    public static final String DEFAULT_ANIM_DIR = "DefaultAnim";
    public static final String DEFAULT_ANIM_NEW_DIR = "DefaultAnimNew";
    public static final String RAGDOLL_ANIM_DIR = "Ragdoll";
    public static final String CUSTOM_ANIM_DIR = "CustomAnim";
    public static final String STAGE_ANIM_DIR = "StageAnim";
    public static final String MODEL_ANIMS_DIR = "anims";
    public static final String MODEL_ANIM_CONFIG = "animations.json";

    public static final String DEFAULT_MORPH_DIR = "DefaultMorph";
    public static final String CUSTOM_MORPH_DIR = "CustomMorph";

    public static final String SHADER_DIR = "shader";

    public static final String ACTION_WHEEL_CONFIG = "action_wheel.json";
    public static final String MODEL_SELECTOR_CONFIG = "model_selector.json";
    public static final String MORPH_WHEEL_CONFIG = "morph_wheel.json";
    public static final String MAIN_CONFIG = "config.json";
    public static final String STAGE_CONFIG = "stage_config.json";
    public static final String ANIMATION_SELECTION_CONFIG = "animation_selection.json";

    public static final String VMD_EXTENSION = ".vmd";
    public static final String VPD_EXTENSION = ".vpd";
    public static final String PMX_EXTENSION = ".pmx";
    public static final String PMD_EXTENSION = ".pmd";
    public static final String[] AUDIO_EXTENSIONS = {".mp3", ".ogg", ".wav"};

    private PathConstants() {}

    /**
     * 游戏根目录。
     *
     * <p><b>本类不得 import 任何 {@code net.minecraft.client.*} 的类</b>：
     * 它可能在服务端或独立逻辑中被调用，而专用服务器 jar 里没有 {@code net.minecraft.client.Minecraft}，
     * 一旦引用就是 NoClassDefFoundError。游戏目录由平台层通过
     * {@link GameDirectoryProvider} 注入（Fabric 的 {@code onInitialize()}）。
     */
    public static String getGameDirectory() {
        return GameDirectoryProvider.get().getAbsolutePath();
    }

    public static File getSkinRootDir() {
        return new File(getGameDirectory(), SKIN_ROOT_DIR);
    }

    public static String getSkinRootPath() {
        return getSkinRootDir().getAbsolutePath();
    }

    public static File getConfigRootDir() {
        return new File(getGameDirectory(), CONFIG_ROOT_DIR);
    }

    public static Path getConfigRootPath() {
        return getConfigRootDir().toPath();
    }

    public static File getEntityPlayerDir() {
        return new File(getSkinRootDir(), ENTITY_PLAYER_DIR);
    }

    public static File getSceneModelDir() {
        return new File(getSkinRootDir(), SCENE_MODEL_DIR);
    }

    public static File getDefaultAnimDir() {
        return new File(getSkinRootDir(), DEFAULT_ANIM_DIR);
    }

    public static File getDefaultAnimNewDir() {
        return new File(getSkinRootDir(), DEFAULT_ANIM_NEW_DIR);
    }

    public static File getRagdollAnimDir() {
        return new File(getSkinRootDir(), RAGDOLL_ANIM_DIR);
    }

    public static File getCustomAnimDir() {
        return new File(getSkinRootDir(), CUSTOM_ANIM_DIR);
    }

    public static File getStageAnimDir() {
        return new File(getSkinRootDir(), STAGE_ANIM_DIR);
    }

    public static File getDefaultMorphDir() {
        return new File(getSkinRootDir(), DEFAULT_MORPH_DIR);
    }

    public static File getCustomMorphDir() {
        return new File(getSkinRootDir(), CUSTOM_MORPH_DIR);
    }

    public static File getShaderDir() {
        return new File(getSkinRootDir(), SHADER_DIR);
    }

    public static File getModelDir(String modelName) {
        return new File(getEntityPlayerDir(), modelName);
    }

    public static File getConfigFile(String configFileName) {
        return new File(getConfigRootDir(), configFileName);
    }

    public static File getActionWheelConfigFile() {
        return getConfigFile(ACTION_WHEEL_CONFIG);
    }

    public static File getModelSelectorConfigFile() {
        return getConfigFile(MODEL_SELECTOR_CONFIG);
    }

    public static File getMorphWheelConfigFile() {
        return getConfigFile(MORPH_WHEEL_CONFIG);
    }

    public static File getAnimationSelectionConfigFile() {
        return getConfigFile(ANIMATION_SELECTION_CONFIG);
    }

    public static File getModelAnimsDir(String modelName) {
        return new File(getModelDir(modelName), MODEL_ANIMS_DIR);
    }

    public static File getModelAnimsDirByPath(String modelDirPath) {
        return new File(modelDirPath, MODEL_ANIMS_DIR);
    }

    public static File getModelAnimConfigFile(String modelDirPath) {
        return new File(modelDirPath, MODEL_ANIM_CONFIG);
    }

    /**
     * 校验单个目录/文件条目名是否安全：禁止空串、控制字符、路径分隔符、盘符/冒号及 "." / ".."。
     */
    public static boolean isSafeEntryName(String name) {
        if (name == null || name.isBlank()) {
            return false;
        }
        String trimmed = name.trim();
        if (".".equals(trimmed) || "..".equals(trimmed)) {
            return false;
        }
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            if (c < 0x20 || c == '/' || c == '\\' || c == ':') {
                return false;
            }
        }
        return true;
    }

    /**
     * 校验网络/配置传入的模型名是否安全（阻止路径穿越、反斜杠、盘符与控制字符）。
     */
    public static boolean isSafeModelPath(String modelName) {
        if (modelName == null || modelName.isBlank()) {
            return false;
        }
        if (modelName.startsWith("/") || modelName.endsWith("/")) {
            return false;
        }
        for (int i = 0; i < modelName.length(); i++) {
            char c = modelName.charAt(i);
            if (c < 0x20 || c == '\\' || c == ':') {
                return false;
            }
        }
        String[] segments = modelName.split("/", -1);
        for (String segment : segments) {
            if (segment.isBlank() || ".".equals(segment) || "..".equals(segment)) {
                return false;
            }
        }
        return true;
    }

    /**
     * 在 baseDir 下安全解析单个子项；非法名称或规范化后逃逸出 baseDir 时返回 null。
     */
    public static File resolveChildSafe(File baseDir, String rawName) {
        if (baseDir == null || !isSafeEntryName(rawName)) {
            return null;
        }
        java.nio.file.Path base = baseDir.toPath().toAbsolutePath().normalize();
        java.nio.file.Path candidate = base.resolve(rawName).normalize();
        if (!candidate.startsWith(base) || candidate.equals(base)) {
            return null;
        }
        return candidate.toFile();
    }

    public static String getModelAssetPath(String modelName, String fileName) {
        return new File(getModelDir(modelName), fileName).getAbsolutePath();
    }

    public static String getDefaultAnimPath(String animName) {
        File safe = resolveChildSafe(getDefaultAnimDir(), animName + VMD_EXTENSION);
        return safe != null ? safe.getAbsolutePath() : null;
    }

    public static String getCustomAnimPath(String animName) {
        File safe = resolveChildSafe(getCustomAnimDir(), animName + VMD_EXTENSION);
        return safe != null ? safe.getAbsolutePath() : null;
    }

    public static String getDefaultMorphPath(String morphName) {
        File safe = resolveChildSafe(getDefaultMorphDir(), morphName + VPD_EXTENSION);
        return safe != null ? safe.getAbsolutePath() : null;
    }

    public static String getCustomMorphPath(String morphName) {
        File safe = resolveChildSafe(getCustomMorphDir(), morphName + VPD_EXTENSION);
        return safe != null ? safe.getAbsolutePath() : null;
    }

    public static String getModelMorphPath(String modelName, String morphName) {
        File modelDir = resolveChildSafe(getEntityPlayerDir(), modelName);
        if (modelDir == null) {
            return null;
        }
        File safe = resolveChildSafe(modelDir, morphName + VPD_EXTENSION);
        return safe != null ? safe.getAbsolutePath() : null;
    }

    public static boolean ensureDirectoryExists(File dir) {
        if (!dir.exists()) {
            return dir.mkdirs();
        }
        return false;
    }

    public static void ensureStageAnimDir() {
        File stageDir = getStageAnimDir();
        if (!stageDir.exists()) {
            stageDir.mkdirs();
        }
    }

    public static void ensureSceneModelDir() {
        File sceneDir = getSceneModelDir();
        if (!sceneDir.exists()) {
            sceneDir.mkdirs();
        }
    }
}
