package h.Hchat.hooks.items.menustyle

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 菜单卡片配色/圆角/描边回归。
 *
 * 8.0.80 原生长按菜单是 #ff4c4c4c 实心 4dp 圆角卡片、条目文字 #ffffffff；
 * 这里保证改造后仍然“保留原生色相、只降不透明度、圆角更大”，文字对比度不会被破坏。
 */
class MenuCardStyleTest {
    @Test
    fun cardKeepsNativeHueAndOnlyAddsTransparency() {
        val native = 0xFF4C4C4C.toInt()
        val card = MenuCardStyle.cardColor(native, night = false)
        assertEquals(native and 0x00FFFFFF, card and 0x00FFFFFF)
        assertEquals(MenuCardStyle.CARD_ALPHA, MenuCardStyle.alphaOf(card))
        assertTrue(MenuCardStyle.alphaOf(card) in 1..0xFE)
    }

    @Test
    fun lightCardPreservesWhiteTextContrast() {
        // 原生深色底 + 白色文字：改造后仍是深色半透明，不会变成白底白字。
        val card = MenuCardStyle.cardColor(0xFF4C4C4C.toInt(), night = false)
        assertEquals(0x4C, (card shr 16) and 0xFF)
        assertEquals(0x4C, (card shr 8) and 0xFF)
        assertEquals(0x4C, card and 0xFF)
    }

    @Test
    fun nightCardUsesNightNativeColor() {
        val card = MenuCardStyle.cardColor(0xFF404040.toInt(), night = true)
        assertEquals(0xFF404040.toInt() and 0x00FFFFFF, card and 0x00FFFFFF)
        assertEquals(MenuCardStyle.CARD_ALPHA, MenuCardStyle.alphaOf(card))
    }

    @Test
    fun missingOrTransparentNativeColorFallsBackPerMode() {
        assertEquals(
            MenuCardStyle.FALLBACK_LIGHT and 0x00FFFFFF,
            MenuCardStyle.cardColor(null, night = false) and 0x00FFFFFF
        )
        assertEquals(
            MenuCardStyle.FALLBACK_DARK and 0x00FFFFFF,
            MenuCardStyle.cardColor(0x00123456, night = true) and 0x00FFFFFF
        )
    }

    @Test
    fun alphaHelperClampsToByteRange() {
        assertEquals(0xFF112233.toInt(), MenuCardStyle.withAlpha(0x00112233, 0xFF))
        assertEquals(0x00112233, MenuCardStyle.withAlpha(0xFF112233.toInt(), 0))
        assertEquals(0xFF112233.toInt(), MenuCardStyle.withAlpha(0x80112233.toInt(), 0x1FF))
    }

    @Test
    fun cornerRadiusAndStrokeAreDensityScaled() {
        assertEquals(0f, MenuCardStyle.cornerRadiusPx(0f), 0f)
        assertEquals(MenuCardStyle.CORNER_DP * 2f, MenuCardStyle.cornerRadiusPx(2f), 0.0001f)
        // 任何密度下描边都至少 1px，避免半透明卡片在高密度屏上没有边缘。
        assertEquals(1, MenuCardStyle.strokeWidthPx(1f))
        assertEquals(1, MenuCardStyle.strokeWidthPx(2f))
        assertEquals(2, MenuCardStyle.strokeWidthPx(4f))
    }

    @Test
    fun strokeColorDiffersByMode() {
        assertNotEquals(MenuCardStyle.strokeColor(false), MenuCardStyle.strokeColor(true))
        assertEquals(0x33, MenuCardStyle.alphaOf(MenuCardStyle.strokeColor(false)))
    }
}
