/* 文件职责：封装 MC 26.2 的 ESC 按键查询差异。 */
package com.shiroha.mmdskin.stage.client.camera;

import com.mojang.blaze3d.platform.InputConstants;
import net.minecraft.client.Minecraft;

final class CameraInputCompat {
    private CameraInputCompat() {
    }

    static boolean isEscapeDown() {
        return InputConstants.isKeyDown(Minecraft.getInstance().getWindow(), InputConstants.KEY_ESCAPE);
    }
}
