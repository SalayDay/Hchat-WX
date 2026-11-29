package h.Hchat.hooks.items.chatanimation

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatAnimationBindGateTest {
    @Test fun firstFillOfAnOpenChatDoesNotAnimateTheWholeScreen() {
        val gate = ChatAnimationBindGate()
        for (position in 0 until 20) {
            assertEquals(ChatAnimationBindGate.Decision.RESET, gate.onBind(position, 20))
        }
        assertFalse(gate.hasPendingInsert())
    }

    @Test fun onlyTheNewestRowAnimatesWhenOneMessageArrives() {
        val gate = ChatAnimationBindGate()
        gate.onBind(0, 20)
        // 新消息插入后只有末位是新行；其余绑定必须先复位残留变换。
        assertEquals(ChatAnimationBindGate.Decision.RESET, gate.onBind(0, 21))
        assertEquals(ChatAnimationBindGate.Decision.ANIMATE, gate.onBind(20, 21))
        assertFalse(gate.hasPendingInsert())
    }

    @Test fun scrollingWithUnchangedCountNeverAnimates() {
        val gate = ChatAnimationBindGate()
        gate.onBind(0, 20)
        for (position in listOf(5, 9, 19, 3, 0)) {
            assertEquals(ChatAnimationBindGate.Decision.RESET, gate.onBind(position, 20))
        }
    }

    @Test fun loadingHistoryOrBatchDoesNotAnimate() {
        val gate = ChatAnimationBindGate()
        gate.onBind(0, 20)
        // 一次加载 20 条历史远超单条增量，不能当成新消息。
        assertEquals(ChatAnimationBindGate.Decision.RESET, gate.onBind(19, 40))
        assertFalse(gate.hasPendingInsert())
    }

    @Test fun deletionOrRecallOverridesPendingInsert() {
        val gate = ChatAnimationBindGate()
        gate.onBind(0, 20)
        gate.onBind(20, 21)
        // 条目变少时既不动画也不能残留“待入场”。
        assertEquals(ChatAnimationBindGate.Decision.RESET, gate.onBind(3, 12))
        assertFalse(gate.hasPendingInsert())
    }

    @Test fun pendingInsertExpiresIfTheNewestRowIsNeverBound() {
        val gate = ChatAnimationBindGate()
        gate.onBind(0, 20)
        assertEquals(ChatAnimationBindGate.Decision.RESET, gate.onBind(10, 21))
        assertTrue(gate.hasPendingInsert())
        gate.expirePending()
        assertFalse(gate.hasPendingInsert())
        // 过期后即使末位稍后才被绑定，也不能补播动画。
        assertEquals(ChatAnimationBindGate.Decision.RESET, gate.onBind(20, 21))
    }

    @Test fun emptyAdapterThenFirstMessageCountsAsInsert() {
        val gate = ChatAnimationBindGate()
        gate.onBind(0, 20)
        assertEquals(ChatAnimationBindGate.Decision.RESET, gate.onBind(0, 0))
        // 空会话收到第一条消息：这就是一条新消息，应当播放动画。
        assertEquals(ChatAnimationBindGate.Decision.ANIMATE, gate.onBind(0, 1))
    }

    @Test fun resetForgetsTheBaselineForTheNextOpen() {
        val gate = ChatAnimationBindGate()
        gate.onBind(0, 20)
        gate.reset()
        assertEquals(ChatAnimationBindGate.Decision.RESET, gate.onBind(19, 21))
    }
}
