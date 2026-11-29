package h.Hchat.hooks.items.chatpriority

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatPriorityPolicyTest {
    private val page = listOf("alice", "bob", "carol", "dave")

    @Test fun emptyConfigurationKeepsNativeOrder() {
        assertEquals(listOf(0, 1, 2, 3), ChatPriorityPolicy.order(page, emptyMap()))
        assertEquals(listOf(0, 1, 2, 3), ChatPriorityPolicy.order(page, mapOf("zzz" to 0)))
    }

    @Test fun prioritizedConversationsMoveToTheFrontInConfiguredOrder() {
        val priority = mapOf("dave" to 1, "bob" to 0)
        val order = ChatPriorityPolicy.order(page, priority)
        // bob(0) 在 dave(1) 之前；其余保持原生相对顺序。
        assertEquals(listOf("bob", "dave", "alice", "carol"), order.map { page[it] })
    }

    @Test fun unconfiguredConversationsKeepTheirRelativeOrder() {
        val order = ChatPriorityPolicy.order(page, mapOf("carol" to 0))
        assertEquals(listOf("carol", "alice", "bob", "dave"), order.map { page[it] })
    }

    @Test fun configurationOrderWinsOverPageOrder() {
        val priority = mapOf("dave" to 0, "alice" to 1, "carol" to 2)
        val order = ChatPriorityPolicy.order(page, priority)
        assertEquals(listOf("dave", "alice", "carol", "bob"), order.map { page[it] })
    }

    @Test fun blankOrMissingUsernamesAreNeverPromoted() {
        val rows = listOf("", "bob", "carol")
        val order = ChatPriorityPolicy.order(rows, mapOf("" to 0, "carol" to 1))
        assertEquals(listOf("carol", "", "bob"), order.map { rows[it] })
    }

    @Test fun reorderIsStableWhenNothingIsConfiguredOnThisPage() {
        val order = ChatPriorityPolicy.order(page, mapOf("someone-else" to 0))
        assertEquals(page.indices.toList(), order)
    }

    @Test fun prioritizationHelperMatchesConfiguration() {
        val priority = mapOf("alice" to 0)
        assertTrue(ChatPriorityPolicy.isPrioritized("alice", priority))
        assertFalse(ChatPriorityPolicy.isPrioritized("bob", priority))
        assertFalse(ChatPriorityPolicy.isPrioritized(null, priority))
        assertFalse(ChatPriorityPolicy.isPrioritized("", priority))
    }

    @Test fun longPressMenuTitleReflectsCurrentState() {
        assertEquals("设为优先", ChatPriorityPolicy.menuTitle(prioritized = false))
        assertEquals("取消优先", ChatPriorityPolicy.menuTitle(prioritized = true))
    }
}
