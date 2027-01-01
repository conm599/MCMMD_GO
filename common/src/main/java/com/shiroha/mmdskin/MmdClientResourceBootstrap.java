package com.shiroha.mmdskin;

import com.shiroha.mmdskin.config.PathConstants;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;

final class MmdClientResourceBootstrap {
    private static final String[] DEFAULT_ANIM_FILES = {
            "Drink.vmd", "crawl.vmd", "die.vmd", "elytraFly.vmd", "idle.vmd",
            "itemActive_minecraft.bow_Left_using.vmd", "itemActive_minecraft.iron_sword_Right_swinging.vmd",
            "itemActive_minecraft.shield_Left_using.vmd", "itemActive_minecraft.shield_Right_using.vmd",
            "lieDown.vmd", "onClimbable.vmd", "onClimbableDown.vmd", "onClimbableUp.vmd",
            "onHorse.vmd", "ride.vmd", "sleep.vmd", "sneak.vmd",
            "sprint.vmd", "swim.vmd", "swingLeft.vmd", "swingRight.vmd", "walk.vmd"
    };

    private static final String[] DEFAULT_ANIM_NEW_FILES = {
            "walk.vmd", "jog.vmd", "run.vmd", "jump.vmd",
            "mine.vmd", "place.vmd", "hurt.vmd", "sit_down.vmd", "stand_up.vmd",
            "swingLeft.vmd", "Drink.vmd",
            "itemActive_minecraft.bow_Left_using.vmd",
            "itemActive_minecraft.crossbow_Right_using.vmd",
            "itemActive_minecraft.crossbow_Left_using.vmd",
            "itemActive_minecraft.iron_sword_Right_swinging.vmd",
            "swim.vmd"
    };

    private static final String[] DEFAULT_RAGDOLL_ANIM_FILES = {
            "death_01_supine_spread.vmd", "death_02_prone.vmd",
            "death_03_left_curl.vmd", "death_04_right_spread.vmd",
            "death_05_kneel_prone.vmd", "death_06_supine_tuck.vmd",
            "death_07_prone_reach.vmd", "death_08_supine_twist.vmd"
    };

    private MmdClientResourceBootstrap() {
    }

    private static final String[] UNIVERSAL_SIT_FILES = {"ride.vmd", "onHorse.vmd"};
    private static final String UNIVERSAL_SIT_MARKER = ".universal_sit_v2";
    private static final String[] NEW_BOW_HOLD_FILES = {"itemActive_minecraft.bow_Left_using.vmd"};
    private static final String NEW_BOW_HOLD_MARKER = ".bow_hold_v1";
    private static final String[] NEW_SWORD_SWING_FILES = {"itemActive_minecraft.iron_sword_Right_swinging.vmd"};
    private static final String NEW_SWORD_SWING_MARKER = ".sword_swing_fast_v1";
    private static final String[] NEW_CROSSBOW_FILES = {
            "itemActive_minecraft.crossbow_Right_using.vmd",
            "itemActive_minecraft.crossbow_Left_using.vmd"
    };
    private static final String NEW_CROSSBOW_MARKER = ".crossbow_pose_v2";

    static void initialize() {
        check3DSkinFolder();
        extractResourcePack(PathConstants.getDefaultAnimDir(), "/assets/mmdskin/default_anim/", DEFAULT_ANIM_FILES, "默认旧动画");
        refreshUniversalSitAnimations(PathConstants.getDefaultAnimDir(), "/assets/mmdskin/default_anim/");
        extractResourcePack(PathConstants.getDefaultAnimNewDir(), "/assets/mmdskin/default_anim_new/", DEFAULT_ANIM_NEW_FILES, "默认新动画");
        refreshVersionedResources(PathConstants.getDefaultAnimNewDir(), "/assets/mmdskin/default_anim_new/",
                NEW_BOW_HOLD_FILES, NEW_BOW_HOLD_MARKER, "拉弓保持动作");
        refreshVersionedResources(PathConstants.getDefaultAnimNewDir(), "/assets/mmdskin/default_anim_new/",
                NEW_SWORD_SWING_FILES, NEW_SWORD_SWING_MARKER, "挥剑无前摇动作");
        refreshVersionedResources(PathConstants.getDefaultAnimNewDir(), "/assets/mmdskin/default_anim_new/",
                NEW_CROSSBOW_FILES, NEW_CROSSBOW_MARKER, "端弩动作");
        extractResourcePack(PathConstants.getRagdollAnimDir(), "/assets/mmdskin/default_ragdoll/", DEFAULT_RAGDOLL_ANIM_FILES, "布娃娃死亡前置动画");
        ensureEntityPlayerDirectory();
    }

    /** 一次性用高度修正后的通用坐下动作（25_Sit_坐下.vmd）覆盖旧版 ride.vmd / onHorse.vmd，后续仍保留用户手动替换自由。 */
    private static void refreshUniversalSitAnimations(File targetDir, String resourcePrefix) {
        refreshVersionedResources(targetDir, resourcePrefix, UNIVERSAL_SIT_FILES, UNIVERSAL_SIT_MARKER, "通用坐下动作");
    }

    private static void refreshVersionedResources(File targetDir, String resourcePrefix,
                                                  String[] fileNames, String markerName, String label) {
        PathConstants.ensureDirectoryExists(targetDir);
        File marker = new File(targetDir, markerName);
        if (marker.exists()) {
            return;
        }
        boolean allCopied = true;
        for (String fileName : fileNames) {
            File targetFile = new File(targetDir, fileName);
            try (InputStream is = MmdSkinClient.class.getResourceAsStream(resourcePrefix + fileName)) {
                if (is != null) {
                    Files.copy(is, targetFile.toPath(), StandardCopyOption.REPLACE_EXISTING);
                    MmdSkinClient.logger.info("已更新{}: {}", label, fileName);
                } else {
                    allCopied = false;
                }
            } catch (IOException e) {
                allCopied = false;
                MmdSkinClient.logger.warn("更新{}失败: {}", label, fileName, e);
            }
        }
        if (allCopied) {
            try {
                marker.createNewFile();
            } catch (IOException ignored) {
            }
        }
    }

    private static void ensureEntityPlayerDirectory() {
        PathConstants.ensureDirectoryExists(PathConstants.getEntityPlayerDir());
        PathConstants.ensureDirectoryExists(PathConstants.getCustomAnimDir());
        PathConstants.ensureDirectoryExists(PathConstants.getRagdollAnimDir());
        PathConstants.ensureDirectoryExists(PathConstants.getCustomMorphDir());
        PathConstants.ensureDirectoryExists(PathConstants.getDefaultMorphDir());
        PathConstants.ensureDirectoryExists(PathConstants.getSceneModelDir());
    }

    private static void extractResourcePack(File targetDir, String resourcePrefix, String[] fileNames, String label) {
        PathConstants.ensureDirectoryExists(targetDir);

        for (String fileName : fileNames) {
            File targetFile = new File(targetDir, fileName);
            if (targetFile.exists()) {
                continue;
            }

            try (InputStream is = MmdSkinClient.class.getResourceAsStream(resourcePrefix + fileName)) {
                if (is != null) {
                    Files.copy(is, targetFile.toPath(), StandardCopyOption.REPLACE_EXISTING);
                    MmdSkinClient.logger.info("提取{}: {}", label, fileName);
                }
            } catch (IOException e) {
                MmdSkinClient.logger.warn("提取{}失败: {}", label, fileName, e);
            }
        }
    }

    private static void check3DSkinFolder() {
        File skin3DFolder = PathConstants.getSkinRootDir();
        if (!skin3DFolder.exists()) {
            skin3DFolder.mkdirs();
        }
    }
}
