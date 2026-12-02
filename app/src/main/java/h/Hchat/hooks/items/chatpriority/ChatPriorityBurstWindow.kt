package h.Hchat.hooks.items.chatpriority

/**
 * 会话变更合并窗口的纯逻辑。
 *
 * 抽成独立文件（不依赖 Android / 反射 / 配置）有两个原因：
 * 1. 刷屏时「持续到达的消息既不能每条触发一次全量重排，也不能把刷新无限推迟」
 *    是这条链路唯一的不变量，必须能被 JVM 单测直接覆盖；
 * 2. 让 [ChatPriorityFeature] 只负责调度，判定规则集中在一处，改参数不会漏改判定。
 */

/**
 * 合并窗口的自然截止时刻：静默期与硬上限取较小者。
 *
 * 注意这是**单调不减**的：随着 `now` 前进，`now + quietMs` 变大，直到被硬上限截断。
 * 因此调用方要按「截止时刻往后推」来重排 Handler，而不是「只在更早时才重排」——
 * 后者会把去抖退化成「从第一个事件起固定 [quietMs] 触发」。
 *
 * @param now 当前事件时刻
 * @param pendingSince 本轮窗口里第一个待刷新事件的时刻
 * @param quietMs 静默期（最后一次事件之后再等多久）
 * @param maxWaitMs 硬上限（从 pendingSince 起算，防止被持续消息饿死）
 */
internal fun chatPriorityBurstDueAt(
    now: Long,
    pendingSince: Long,
    quietMs: Long,
    maxWaitMs: Long
): Long {
    val quiet = now + quietMs
    val hard = pendingSince + maxWaitMs
    return if (quiet < hard) quiet else hard
}

/**
 * 两次合并刷新之间的最小间隔。
 *
 * 静默期只有 300ms，如果事件恰好以 400ms 的节奏到达，单靠去抖会变成每 400ms 一次全量重排。
 * 这里给「合并刷新」加一道下限：距离上一次合并刷新不足 [minIntervalMs] 时把截止时刻推到
 * `lastFlushAt + minIntervalMs`。配置保存那条路径不受影响（它是立即刷新）。
 *
 * @param lastFlushAt 上一次合并刷新的时刻；0 表示本进程还没刷新过
 */
internal fun chatPriorityBurstGate(
    due: Long,
    lastFlushAt: Long,
    minIntervalMs: Long
): Long {
    if (lastFlushAt <= 0L || minIntervalMs <= 0L) return due
    val notBefore = lastFlushAt + minIntervalMs
    return if (due < notBefore) notBefore else due
}

/**
 * 是否需要重排 Handler 队列。
 *
 * 截止时刻是单调不减的，所以「更晚」才是需要重排的情况（把触发点往后推）；
 * 已经排了更早或相同的时刻就不用重复 post。
 */
internal fun chatPriorityBurstShouldReschedule(scheduledAt: Long, due: Long): Boolean =
    scheduledAt == 0L || due > scheduledAt
