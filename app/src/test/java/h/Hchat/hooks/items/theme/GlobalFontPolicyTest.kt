package h.Hchat.hooks.items.theme

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class GlobalFontPolicyTest {
    private val weights = intArrayOf(0, 400, 500, 600, 700)

    @Test fun weightIndexIsClampedToTheOfferedLadder() {
        assertEquals(0, GlobalFontPolicy.normalizedWeight(-3, weights))
        assertEquals(0, GlobalFontPolicy.normalizedWeight(0, weights))
        assertEquals(600, GlobalFontPolicy.normalizedWeight(3, weights))
        assertEquals(700, GlobalFontPolicy.normalizedWeight(99, weights))
        assertEquals(0, GlobalFontPolicy.normalizedWeight(2, intArrayOf()))
    }

    @Test fun styleOnlyKeepsTheLowTwoBits() {
        assertEquals(1, GlobalFontPolicy.targetStyle(1 or 0x10))
        assertEquals(2, GlobalFontPolicy.targetStyle(2))
        assertEquals(3, GlobalFontPolicy.targetStyle(3 or 0x40))
        assertTrue(GlobalFontPolicy.hasStyle(1))
        assertFalse(GlobalFontPolicy.hasStyle(0x10))
    }

    @Test fun cacheKeySeparatesFontSourceWeightAndStyle() {
        val first = GlobalFontPolicy.cacheKey(baseMarker = 11, weight = 700, style = 0)
        val otherBase = GlobalFontPolicy.cacheKey(baseMarker = 12, weight = 700, style = 0)
        val otherWeight = GlobalFontPolicy.cacheKey(baseMarker = 11, weight = 600, style = 0)
        val otherStyle = GlobalFontPolicy.cacheKey(baseMarker = 11, weight = 700, style = 1)
        assertEquals(4, setOf(first, otherBase, otherWeight, otherStyle).size)
        // 同一输入必须稳定，缓存才能命中。
        assertEquals(first, GlobalFontPolicy.cacheKey(11, 700, 0))
        assertNotEquals(first, otherStyle)
        // style 只有低两位参与，其它位不能把键拆开。
        assertEquals(
            GlobalFontPolicy.cacheKey(11, 700, 1),
            GlobalFontPolicy.cacheKey(11, 700, 1 or 0x40)
        )
    }

    @Test fun nothingIsReplacedWhenNoFontIsImportedAndWeightIsUnchanged() {
        assertFalse(GlobalFontPolicy.shouldReplace(hasCustomFont = false, weight = 0))
        assertTrue(GlobalFontPolicy.shouldReplace(hasCustomFont = false, weight = 700))
        assertTrue(GlobalFontPolicy.shouldReplace(hasCustomFont = true, weight = 0))
    }

    @Test fun onlyForeignTypefacesAreRefreshed() {
        assertTrue(GlobalFontPolicy.shouldRefresh(existingIsOurs = false))
        assertFalse(GlobalFontPolicy.shouldRefresh(existingIsOurs = true))
    }

    @Test fun cacheEvictsOnceLimitReached() {
        assertFalse(GlobalFontPolicy.shouldEvictCache(GlobalFontPolicy.CACHE_LIMIT - 1))
        assertTrue(GlobalFontPolicy.shouldEvictCache(GlobalFontPolicy.CACHE_LIMIT))
        assertTrue(GlobalFontPolicy.shouldEvictCache(GlobalFontPolicy.CACHE_LIMIT + 5))
    }
}
