package h.Hchat.hooks.items.conversationgroup

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ConversationGroupOwnershipTest {
    private fun group(id: String, parent: String?, ids: List<String>) =
        ConversationGroup(id = id, name = id, parentId = parent, conversationIds = ids)

    @Test fun conversationsInOtherGroupsAreExcluded() {
        val groups = listOf(
            group("a", null, listOf("room1@chatroom", "wxid_a")),
            group("b", null, listOf("wxid_b"))
        )
        val owned = ConversationGroupOwnership.ownedByOtherGroups(groups, "b")
        assertTrue("room1@chatroom" in owned)
        assertTrue("wxid_a" in owned)
        assertFalse("wxid_b" in owned)
    }

    @Test fun ownGroupConversationsAreNotExcluded() {
        val groups = listOf(group("a", null, listOf("room1@chatroom")))
        assertTrue(ConversationGroupOwnership.ownedByOtherGroups(groups, "a").isEmpty())
    }

    @Test fun ancestorConversationsStayAvailableForChildGroups() {
        val groups = listOf(
            group("parent", null, listOf("room1@chatroom")),
            group("child", "parent", emptyList())
        )
        // 子分组继承上级分组的会话，不能把上级的内容当成“其它分组”排除掉。
        assertTrue(ConversationGroupOwnership.ownedByOtherGroups(groups, "child").isEmpty())
    }

    @Test fun siblingGroupsStillExcludedFromNestedChild() {
        val groups = listOf(
            group("parent", null, emptyList()),
            group("child", "parent", emptyList()),
            group("sibling", null, listOf("room1@chatroom"))
        )
        assertTrue(
            "room1@chatroom" in
                ConversationGroupOwnership.ownedByOtherGroups(groups, "child")
        )
    }

    @Test fun virtualAndBlankEntriesAreIgnored() {
        val groups = listOf(
            group("a", null, listOf("", "  ", "wxid_hchat_group_abc", "room1@chatroom")),
            group("b", null, emptyList())
        )
        assertEquals(
            setOf("room1@chatroom"),
            ConversationGroupOwnership.ownedByOtherGroups(groups, "b")
        )
    }

    @Test fun emptyGroupListYieldsNothing() {
        assertTrue(ConversationGroupOwnership.ownedByOtherGroups(emptyList(), "a").isEmpty())
    }
}
