package h.Hchat.hooks.items.bottombarstyle

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 底栏红点调色板回归：索引夹取、颜色不透明且互不相同、标签与颜色一一对应。 */
class BottomBarPaletteTest {
    @Test
    fun labelsMatchColorCount() {
        assertEquals(BottomBarStyleStore.COLORS.size, BottomBarStyleStore.COLOR_LABELS.size)
    }

    @Test
    fun indexIsClampedToPaletteBounds() {
        assertEquals(BottomBarStyleStore.COLORS.first(), BottomBarStyleStore.colorAt(-5))
        assertEquals(BottomBarStyleStore.COLORS.last(), BottomBarStyleStore.colorAt(99))
        assertEquals(BottomBarStyleStore.COLORS[2], BottomBarStyleStore.colorAt(2))
    }

    @Test
    fun defaultPaletteEntryIsWeChatRed() {
        assertEquals(0xFFFF3B30.toInt(), BottomBarStyleStore.colorAt(0))
    }

    @Test
    fun everyPaletteColorIsOpaqueAndDistinct() {
        val colors = BottomBarStyleStore.COLORS
        assertTrue(colors.isNotEmpty())
        colors.forEach { assertTrue("颜色必须不透明: $it", ((it ushr 24) and 0xFF) == 0xFF) }
        assertEquals(colors.size, colors.distinct().size)
        assertNotEquals(BottomBarStyleStore.colorAt(0), BottomBarStyleStore.colorAt(1))
    }
}
