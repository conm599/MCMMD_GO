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

    static void initialize() {
        check3DSkinFolder();
        extractResourcePack(PathConstants.getDefaultAnimDir(), "/assets/mmdskin/default_anim/", DEFAULT_ANIM_FILES, "默认旧动画");
        extractResourcePack(PathConstants.getDefaultAnimNewDir(), "/assets/mmdskin/default_anim_new/", DEFAULT_ANIM_NEW_FILES, "默认新动画");
        extractResourcePack(PathConstants.getRagdollAnimDir(), "/assets/mmdskin/default_ragdoll/", DEFAULT_RAGDOLL_ANIM_FILES, "布娃娃死亡前置动画");
        ensureEntityPlayerDirectory();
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
