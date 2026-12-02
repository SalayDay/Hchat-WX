package h.Hchat.hooks.items.chatpriority

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 会话变更合并窗口的纯逻辑回归。
 *
 * 目标：持续到达的消息既不能每条触发一次全量重排，也不能把刷新无限推迟。
 * 这里不仅测单个判定函数，还按真实调度顺序（事件 → 计算截止 → 到期触发）跑完整模拟。
 */
class ChatPriorityBurstWindowTest {
    private val quiet = 300L
    private val maxWait = 900L
    private val minInterval = 700L

    @Test fun quietPeriodWinsWhenTrafficStops() {
        val due = chatPriorityBurstDueAt(now = 0L, pendingSince = 0L, quietMs = quiet, maxWaitMs = maxWait)
        assertEquals(300L, due)
    }

    @Test fun quietPeriodIsMeasuredFromTheLatestEvent() {
        // 最后一个事件在 t=500，硬上限仍是 t=900，静默期 800 更早 → 用 800。
        val due = chatPriorityBurstDueAt(now = 500L, pendingSince = 0L, quietMs = quiet, maxWaitMs = maxWait)
        assertEquals(800L, due)
    }

    @Test fun hardCapWinsUnderSustainedTraffic() {
        // 事件一直不断，静默期被推到 1500，但硬上限锁在 900。
        val due = chatPriorityBurstDueAt(now = 1200L, pendingSince = 0L, quietMs = quiet, maxWaitMs = maxWait)
        assertEquals(900L, due)
    }

    @Test fun sustainedStreamNeverPostponesBeyondHardCap() {
        var pendingSince = 0L
        var now = 0L
        while (now <= 5000L) {
            if (pendingSince == 0L) pendingSince = now
            val due = chatPriorityBurstDueAt(now, pendingSince, quiet, maxWait)
            assertTrue("due=$due must not exceed hard cap", due <= pendingSince + maxWait)
            assertTrue("due=$due must not exceed the quiet deadline", due <= now + quiet)
            // 只有硬上限已经过期（主线程忙、定时器被拖后）时才允许 due 早于 now，
            // 此时 Handler.postDelayed 用 0 延迟立即执行。
            assertTrue(
                "due=$due earlier than now=$now without hitting the hard cap",
                due >= now || due == pendingSince + maxWait
            )
            now += 50L
        }
    }

    @Test fun reschedulesWhenNothingIsQueued() {
        assertTrue(chatPriorityBurstShouldReschedule(scheduledAt = 0L, due = 300L))
    }

    @Test fun pushesTheDeadlineLaterForTrailingEdgeDebounce() {
        // 旧实现只在「更早」时重排，导致去抖退化成「从第一个事件起 300ms 触发」。
        // 现在必须把截止时刻往后推。
        assertTrue(chatPriorityBurstShouldReschedule(scheduledAt = 300L, due = 600L))
    }

    @Test fun keepsTheTimerWhenTheDeadlineDoesNotMove() {
        assertFalse(chatPriorityBurstShouldReschedule(scheduledAt = 300L, due = 300L))
        // 截止时刻单调不减，理论上不会更早；万一传入更早值也不重排。
        assertFalse(chatPriorityBurstShouldReschedule(scheduledAt = 900L, due = 600L))
    }

    @Test fun minIntervalGatesFrequentFlushes() {
        // 上一次合并刷新在 t=1000，最小间隔 700 → 不早于 1700。
        assertEquals(1700L, chatPriorityBurstGate(due = 1300L, lastFlushAt = 1000L, minIntervalMs = minInterval))
        // 已经晚于下限时保持原截止时刻。
        assertEquals(2000L, chatPriorityBurstGate(due = 2000L, lastFlushAt = 1000L, minIntervalMs = minInterval))
        // 从未刷新过时不加限制。
        assertEquals(300L, chatPriorityBurstGate(due = 300L, lastFlushAt = 0L, minIntervalMs = minInterval))
    }

    @Test fun sustainedBurstFlushesRoughlyOncePerHardCap() {
        // 每 50ms 一条消息持续 5 秒：应当约每 900ms 刷新一次（5~7 次），而不是每 300ms 一次。
        val flushes = simulate(eventIntervalMs = 50L, durationMs = 5000L)
        assertTrue("too many flushes: $flushes", flushes <= 8)
        assertTrue("too few flushes: $flushes", flushes >= 4)
    }

    @Test fun moderateTrafficIsGatedByMinInterval() {
        // 每 400ms 一条消息：单靠 300ms 去抖会每 400ms 刷新一次；
        // 最小间隔 700ms 应把它压到约 7 次以内。
        val flushes = simulate(eventIntervalMs = 400L, durationMs = 5000L)
        assertTrue("too many flushes: $flushes", flushes <= 9)
        assertTrue("too few flushes: $flushes", flushes >= 5)
    }

    @Test fun singleMessageStillFlushesOnce() {
        val flushes = simulate(eventIntervalMs = 10_000L, durationMs = 0L)
        assertEquals(1, flushes)
    }

    /**
     * 按真实调度顺序模拟：50ms 一跳，事件按 [eventIntervalMs] 到达，
     * 每到一跳检查已排队的截止时刻是否到期（模拟主线程空闲时执行 queued runnable）。
     */
    private fun simulate(eventIntervalMs: Long, durationMs: Long): Int {
        val tick = 50L
        var scheduledAt = 0L
        var pendingSince = 0L
        var lastFlushAt = 0L
        var flushes = 0
        var now = 0L
        while (now <= durationMs) {
            if (now % eventIntervalMs == 0L) {
                if (pendingSince == 0L) pendingSince = now
                val due = chatPriorityBurstGate(
                    due = chatPriorityBurstDueAt(now, pendingSince, quiet, maxWait),
                    lastFlushAt = lastFlushAt,
                    minIntervalMs = minInterval
                )
                if (chatPriorityBurstShouldReschedule(scheduledAt, due)) scheduledAt = due
            }
            if (scheduledAt != 0L && scheduledAt <= now) {
                flushes++
                lastFlushAt = now
                scheduledAt = 0L
                pendingSince = 0L
            }
            now += tick
        }
        if (scheduledAt != 0L) flushes++
        return flushes
    }
}
