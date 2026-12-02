package h.Hchat.hooks.items.custombottombar

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PinnedPillPolicyTest {
    @Test fun matchesCollapsedAndExpandedLabels() {
        assertTrue(PinnedPillPolicy.isPinnedBarText("17个置顶聊天"))
        assertTrue(PinnedPillPolicy.isPinnedBarText(" １ 个置顶聊天 "))
        assertTrue(PinnedPillPolicy.isPinnedBarText("折叠置顶聊天"))
        assertTrue(PinnedPillPolicy.isPinnedBarText("2 pinned chats"))
        assertTrue(PinnedPillPolicy.isPinnedBarText("Hide pinned chats"))
        assertFalse(PinnedPillPolicy.isPinnedBarText("置顶聊天"))
        assertFalse(PinnedPillPolicy.isPinnedBarText("取消置顶聊天"))
        assertFalse(PinnedPillPolicy.isPinnedBarText(null))
    }

    @Test fun calculatesContentWidthAndPercentageLimits() {
        assertEquals(240, PinnedPillPolicy.widthFor(1000, 0, 240))
        assertEquals(320, PinnedPillPolicy.widthFor(320, 0, 400))
        assertEquals(450, PinnedPillPolicy.widthFor(1000, 45, 240))
        assertEquals(670, PinnedPillPolicy.widthFor(1000, 67, 240))
        assertEquals(900, PinnedPillPolicy.widthFor(1000, 95, 240))
    }

    @Test fun keepsGapWhenBottomBarMoves() {
        assertEquals(755, PinnedPillPolicy.topAboveBar(800, 36, 9))
        assertEquals(855, PinnedPillPolicy.topAboveBar(900, 36, 9))
    }
}
