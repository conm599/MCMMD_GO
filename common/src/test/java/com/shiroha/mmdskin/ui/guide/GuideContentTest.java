/* 文件职责：验证游戏内说明书章节目录、命令解析与关键词搜索纯逻辑。 */
package com.shiroha.mmdskin.ui.guide;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class GuideContentTest {
    @Test
    void parsesClientGuideCommandsAndIgnoresOtherCommands() {
        assertEquals("", GuideContent.parseGuideCommand("mmdguide"));
        assertEquals("", GuideContent.parseGuideCommand("/mmdguide"));
        assertEquals("held_item", GuideContent.parseGuideCommand("/mmdguide held_item"));
        assertEquals("animations", GuideContent.parseGuideCommand("MMDGuide  ANIMATIONS "));
        assertNull(GuideContent.parseGuideCommand("mmdguide2"));
        assertNull(GuideContent.parseGuideCommand("/help"));
        assertNull(GuideContent.parseGuideCommand(null));
    }

    @Test
    void fallsBackToQuickStartWhenSectionIdUnknown() {
        assertEquals("quick_start", GuideContent.findSection(null).id());
        assertEquals("quick_start", GuideContent.findSection("not_exist").id());
        assertEquals("held_item", GuideContent.findSection("held_item").id());
    }

    @Test
    void searchesAcrossSectionsUsingResolvedText() {
        List<GuideContent.SearchHit> vmdHits = GuideContent.search("VMD: 0", k -> null);
        assertFalse(vmdHits.isEmpty());
        assertTrue(vmdHits.stream().anyMatch(h -> h.section().id().equals("animations")));

        List<GuideContent.SearchHit> swordHits = GuideContent.search("铁剑", k -> null);
        assertFalse(swordHits.isEmpty());
        assertTrue(swordHits.stream().anyMatch(h -> h.section().id().equals("held_item")));

        assertTrue(GuideContent.search("   ", k -> null).isEmpty());
        assertTrue(GuideContent.search("definitely-no-match-xyz", k -> null).isEmpty());

        assertEquals("multiplayer", GuideContent.findSection("multiplayer").id());
        List<GuideContent.SearchHit> p2pHits = GuideContent.search("P2P", k -> null);
        assertFalse(p2pHits.isEmpty());
        assertTrue(p2pHits.stream().anyMatch(h -> h.section().id().equals("multiplayer")));

        List<GuideContent.SearchHit> tbnHits = GuideContent.search("实体顶点TBN", k -> null);
        assertFalse(tbnHits.isEmpty());
        assertTrue(tbnHits.stream().anyMatch(h -> h.section().id().equals("performance")));
    }
}
