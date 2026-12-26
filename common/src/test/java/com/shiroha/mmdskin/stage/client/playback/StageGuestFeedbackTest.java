// 文件职责：验证多人舞台缺包/缺文件诊断提示构建与房主显示名兜底逻辑。
package com.shiroha.mmdskin.stage.client.playback;

import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class StageGuestFeedbackTest {
    private static final StageGuestFeedback.MessageResolver RESOLVER = StageGuestFeedback.fallbackResolver();

    @Test
    void formatsMissingPackAndMissingMotionPackMessages() {
        String packMsg = StageGuestFeedback.formatMessage(StageGuestFeedback.missingPack("concert_pack"), RESOLVER);
        assertTrue(packMsg.contains("concert_pack"));

        String motionPackMsg = StageGuestFeedback.formatMessage(
                StageGuestFeedback.missingMotionPack("concert_pack", "custom_dance"),
                RESOLVER
        );
        assertTrue(motionPackMsg.contains("custom_dance"));
        assertTrue(motionPackMsg.contains("concert_pack"));
    }

    @Test
    void formatsMissingMotionFilesAndDeduplicatesEntries() {
        StageGuestFeedback.Diagnostic diagnostic = StageGuestFeedback.missingMotionFiles(
                "concert_pack",
                null,
                Arrays.asList("dance.vmd", " ", null, "dance.vmd", "morph.vmd")
        );
        assertEquals(List.of("dance.vmd", "morph.vmd"), diagnostic.missingMotionFiles());

        String msg = StageGuestFeedback.formatMessage(diagnostic, RESOLVER);
        assertTrue(msg.contains("concert_pack"));
        assertTrue(msg.contains("dance.vmd, morph.vmd"));
    }

    @Test
    void handlesOptionalMissingFilesAndEmptyLists() {
        assertNull(StageGuestFeedback.missingOptionalFiles("concert_pack", List.of(), " ", ""));

        StageGuestFeedback.Diagnostic audioOnly = StageGuestFeedback.missingOptionalFiles(
                "concert_pack", List.of(), null, "bgm.mp3");
        assertNotNull(audioOnly);
        String audioMsg = StageGuestFeedback.formatMessage(audioOnly, RESOLVER);
        assertTrue(audioMsg.contains("concert_pack"));
        assertTrue(audioMsg.contains("bgm.mp3"));
        assertFalse(audioMsg.contains("动作["));

        StageGuestFeedback.Diagnostic mixed = StageGuestFeedback.missingOptionalFiles(
                "concert_pack", List.of("a.vmd"), "cam.vmd", "bgm.ogg");
        assertNotNull(mixed);
        String mixedMsg = StageGuestFeedback.formatMessage(mixed, RESOLVER);
        assertTrue(mixedMsg.contains("a.vmd"));
        assertTrue(mixedMsg.contains("cam.vmd"));
        assertTrue(mixedMsg.contains("bgm.ogg"));
    }

    @Test
    void formatsNoUsableDataInvalidRequestAndRuntimeError() {
        String emptyNoUsable = StageGuestFeedback.formatMessage(
                StageGuestFeedback.noUsableData("empty_pack", List.of(), null, null),
                RESOLVER
        );
        assertTrue(emptyNoUsable.contains("empty_pack"));
        assertTrue(emptyNoUsable.contains("没有可用"));

        String missingCameraNoUsable = StageGuestFeedback.formatMessage(
                StageGuestFeedback.noUsableData("cam_pack", List.of(), "cam.vmd", null),
                RESOLVER
        );
        assertTrue(missingCameraNoUsable.contains("cam_pack"));
        assertTrue(missingCameraNoUsable.contains("cam.vmd"));

        String invalidMsg = StageGuestFeedback.formatMessage(StageGuestFeedback.invalidRequest(), RESOLVER);
        assertTrue(invalidMsg.contains("无效"));

        String runtimeMsg = StageGuestFeedback.formatMessage(
                StageGuestFeedback.runtimeError("live_pack", "startStage failed"),
                RESOLVER
        );
        assertTrue(runtimeMsg.contains("live_pack"));
        assertTrue(runtimeMsg.contains("startStage failed"));
    }

    @Test
    void resolvesHostDisplayNameWithEntityThenPlayerInfoThenFriendlyFallback() {
        UUID hostUuid = UUID.fromString("12345678-9abc-def0-1234-56789abcdef0");

        assertEquals("EntityHost",
                StageGuestFeedback.resolveHostDisplayName(hostUuid, "EntityHost", "TabHost", RESOLVER));
        assertEquals("TabHost",
                StageGuestFeedback.resolveHostDisplayName(hostUuid, "  ", "TabHost", RESOLVER));
        assertEquals("玩家 (12345678)",
                StageGuestFeedback.resolveHostDisplayName(hostUuid, null, "", RESOLVER));
        assertEquals("玩家 (unknown)",
                StageGuestFeedback.resolveHostDisplayName(null, null, null, RESOLVER));
    }
}
