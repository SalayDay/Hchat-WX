package h.Hchat.hooks.items.chatpriority

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatPriorityPolicyTest {
    private fun rows(vararg pairs: Pair<String, Long>) =
        pairs.map { ChatPriorityPolicy.Row(it.first, it.second) }

    @Test fun lowerNumberComesFirst() {
        val list = rows("a" to 900L, "b" to 800L, "c" to 700L, "d" to 600L)
        val levels = mapOf("a" to 5, "b" to 1, "c" to 10, "d" to 3)
        assertEquals(listOf("b", "d", "a", "c"), ChatPriorityPolicy.order(list, levels).map { list[it].username })
    }

    @Test fun unsetConversationsStayAfterAllPrioritiesInNativeOrder() {
        val list = rows("pinned" to 100L, "normal" to 200L, "low" to 300L)
        val levels = mapOf("low" to 10)
        assertEquals(
            listOf("low", "pinned", "normal"),
            ChatPriorityPolicy.order(list, levels).map { list[it].username }
        )
    }

    @Test fun sameLevelRanksLastSetFirst() {
        val list = rows("first" to 3000L, "second" to 1000L, "third" to 2000L)
        val levels = mapOf("first" to 1, "second" to 1, "third" to 1)
        val setAt = mapOf("first" to 100L, "second" to 300L, "third" to 200L)
        assertEquals(
            listOf("second", "third", "first"),
            ChatPriorityPolicy.order(list, levels, setAt).map { list[it].username }
        )
    }

    @Test fun sameLevelWithoutSetTimeFallsBackToMessageTime() {
        val list = rows("old" to 1000L, "new" to 3000L, "mid" to 2000L)
        val levels = mapOf("old" to 1, "new" to 1, "mid" to 1)
        assertEquals(
            listOf("new", "mid", "old"),
            ChatPriorityPolicy.order(list, levels).map { list[it].username }
        )
    }

    @Test fun sameLevelSameTimesKeepOriginalOrder() {
        val list = rows("a" to 1000L, "b" to 1000L, "c" to 1000L)
        val levels = mapOf("a" to 2, "b" to 2, "c" to 2)
        val setAt = mapOf("a" to 5L, "b" to 5L, "c" to 5L)
        assertEquals(
            listOf("a", "b", "c"),
            ChatPriorityPolicy.order(list, levels, setAt).map { list[it].username }
        )
    }

    @Test fun mixedLevelsThenSetTimeWithinLevel() {
        val list = rows("l2old" to 100L, "l1new" to 900L, "l1old" to 800L, "l2new" to 200L, "plain" to 50L)
        val levels = mapOf("l1new" to 1, "l1old" to 1, "l2old" to 2, "l2new" to 2)
        val setAt = mapOf("l1new" to 20L, "l1old" to 10L, "l2new" to 40L, "l2old" to 30L)
        assertEquals(
            listOf("l1new", "l1old", "l2new", "l2old", "plain"),
            ChatPriorityPolicy.order(list, levels, setAt).map { list[it].username }
        )
    }

    @Test fun resetToZeroRestoresNativePosition() {
        val list = rows("a" to 100L, "b" to 200L, "c" to 300L)
        assertEquals(
            listOf("c", "a", "b"),
            ChatPriorityPolicy.order(list, mapOf("c" to 1), mapOf("c" to 1L)).map { list[it].username }
        )
        assertEquals(
            listOf("a", "b", "c"),
            ChatPriorityPolicy.order(list, emptyMap()).map { list[it].username }
        )
    }

    @Test fun levelsOutsideRangeAreTreatedAsUnset() {
        assertEquals(0, ChatPriorityPolicy.effectiveLevel(null))
        assertEquals(0, ChatPriorityPolicy.effectiveLevel(0))
        assertEquals(0, ChatPriorityPolicy.effectiveLevel(11))
        assertEquals(1, ChatPriorityPolicy.effectiveLevel(1))
        assertEquals(10, ChatPriorityPolicy.effectiveLevel(10))
        val list = rows("out" to 500L, "in" to 100L)
        assertEquals(
            listOf("in", "out"),
            ChatPriorityPolicy.order(list, mapOf("out" to 11, "in" to 9)).map { list[it].username }
        )
    }

    @Test fun blankUsernameIsNeverPromoted() {
        val list = rows("" to 999L, "x" to 1L)
        assertEquals(
            listOf("", "x"),
            ChatPriorityPolicy.order(list, mapOf("" to 1)).map { list[it].username }
        )
    }

    @Test fun menuTitleShowsCurrentLevel() {
        assertEquals("设置优先级", ChatPriorityPolicy.menuTitle(0))
        assertEquals("设置优先级 (当前: 3)", ChatPriorityPolicy.menuTitle(3))
        assertEquals("设置优先级 (当前: 10)", ChatPriorityPolicy.menuTitle(10))
    }

    @Test fun levelLabelAndToastText() {
        assertEquals("默认", ChatPriorityPolicy.levelLabel(0))
        assertEquals("1", ChatPriorityPolicy.levelLabel(1))
        assertEquals("已恢复默认排序", ChatPriorityPolicy.savedToast(0))
        assertEquals("优先级已设为 1（最高）", ChatPriorityPolicy.savedToast(1))
        assertEquals("优先级已设为 10（最低）", ChatPriorityPolicy.savedToast(10))
        assertEquals("优先级已设为 5", ChatPriorityPolicy.savedToast(5))
    }

    @Test fun emptyConfigurationKeepsNativeOrder() {
        val list = rows("a" to 1L, "b" to 2L)
        assertEquals(listOf(0, 1), ChatPriorityPolicy.order(list, emptyMap()))
        assertTrue(ChatPriorityPolicy.order(emptyList(), mapOf("a" to 1)).isEmpty())
    }
}
