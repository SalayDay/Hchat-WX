package h.Hchat.hooks.items.custombottombar

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PinnedPillPolicyTest {
    @Test fun matchesPinnedBarText() {
        assertTrue(PinnedPillPolicy.isPinnedBarText("17个置顶聊天"))
        assertTrue(PinnedPillPolicy.isPinnedBarText(" 1个置顶聊天 "))
        assertFalse(PinnedPillPolicy.isPinnedBarText("置顶"))
        assertFalse(PinnedPillPolicy.isPinnedBarText(""))
        assertFalse(PinnedPillPolicy.isPinnedBarText(null))
    }

    @Test fun parsesCountFromText() {
        assertEquals(17, PinnedPillPolicy.countOf("17个置顶聊天"))
        assertEquals(1, PinnedPillPolicy.countOf("1个置顶聊天"))
        assertEquals(-1, PinnedPillPolicy.countOf("置顶聊天"))
        assertEquals(-1, PinnedPillPolicy.countOf(null))
    }

    @Test fun offsetSitsAboveBottomBar() {
        // 底栏高 120px、间距 8px、未收起 → 上移 128px。
        assertEquals(-128f, PinnedPillPolicy.offsetFor(120, 8, 0f), 0.001f)
    }

    @Test fun offsetFollowsBottomBarHideAnimation() {
        // 底栏收起时 translationY 增大，胶囊跟着下移，仍保持 8px 间距。
        assertEquals(-28f, PinnedPillPolicy.offsetFor(120, 8, 100f), 0.001f)
        val shown = PinnedPillPolicy.offsetFor(120, 8, 0f)
        val hidden = PinnedPillPolicy.offsetFor(120, 8, 128f)
        assertTrue(hidden > shown)
    }

    @Test fun hiddenIsDetectedByTranslation() {
        assertFalse(PinnedPillPolicy.isBarHidden(0f, 4f))
        assertFalse(PinnedPillPolicy.isBarHidden(2f, 4f))
        assertTrue(PinnedPillPolicy.isBarHidden(40f, 4f))
    }
}
