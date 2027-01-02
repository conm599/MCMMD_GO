package com.shiroha.mmdskin.stage.client.playback;

import com.shiroha.mmdskin.config.PathConstants;
import com.shiroha.mmdskin.stage.domain.model.StageDescriptor;

public record StagePlaybackStartRequest(StageDescriptor descriptor, Float startFrame,
                                        Float hostHeightOffset, String motionPackName) {
    public StagePlaybackStartRequest {
        descriptor = descriptor != null ? descriptor.copy() : null;
        motionPackName = sanitizePackName(motionPackName);
    }

    private static String sanitizePackName(String packName) {
        return PathConstants.isSafeEntryName(packName) ? packName : null;
    }
}
