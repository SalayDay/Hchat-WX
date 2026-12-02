package h.Hchat.hooks.items.chatanimation

/**
 * 决定「这一次 `onBindViewHolder` 要不要播放入场动画」的纯逻辑。
 *
 * ## 为什么按「条目数量增长」而不是按「View 是不是新建的」
 *
 * 8.0.80 的聊天列表是 `com.tencent.mm.ui.chatting.adapter.k`（ChattingDataAdapterV3）+
 * `ChattingLinearLayoutManager`，而 `MMChattingListView#m` 里显式做了：
 *
 * ```text
 * setItemAnimator(null)                      // 没有 ItemAnimator，不能靠它做入场
 * setRecycledViewPool(new qw5.a(0x32))       // 每种 viewType 复用池 50 个
 * ```
 *
 * 也就是说：新消息绑定到的几乎一定是**复用过的** View（池子里有 50 个同类型 View），
 * 原来按 View 实例做「只动一次」的闩锁，会让新消息全部被跳过。
 * 这里改成按数据语义判断：只有**条目总数增加**（一条新消息被插入）时，
 * 才让「最新一行」播放动画；滚动复用、局部刷新、重排都不会触发。
 *
 * ## 最新一行是哪个位置
 *
 * `MMChattingListView` 用的是 `ChattingLinearLayoutManager(context)`，
 * 内部走的是 `LinearLayoutManager(Context)`（VERTICAL + reverseLayout=false），
 * 加上 `MMPullDownView` 的「下拉加载历史」挂在顶部，所以**位置 0 是最旧、末位是最新**。
 * 因此最新一行是 `count - 1`。
 *
 * ## 过期
 *
 * 新消息插入后，如果最新一行当时不在屏幕内（用户翻着旧消息），RecyclerView 可能
 * 根本不绑定它。为了避免「以后某次滚动时才突然补一个动画」，调用方在一次布局结束后
 * 调用 [expirePending]，或让 [pendingExpired] 按时间把它丢掉。
 *
 * 该类只保存「条目数 / 待播状态 / 首次观测时刻」三个标量，不含任何 Android 依赖，
 * 可以在 JVM 单测里直接覆盖。
 */
internal class ChatAnimationBindGate(
    /** 允许触发入场动画的最大条目增量；一次加载历史会远超这个值。 */
    private val maxGrowthForInsert: Int = MAX_GROWTH_FOR_INSERT
) {
    enum class Decision {
        /** 这一行是新插入的最新消息，播放入场动画。 */
        ANIMATE,

        /** 不是新插入的行（滚动复用 / 重排 / 首次填充），把残留的变换复位即可。 */
        RESET
    }

    /** 上一次观测到的条目总数；`-1` 表示还没观测过（刚打开聊天）。 */
    private var lastCount = -1

    /** 已经观察到条目增长，正在等「最新一行」绑定。 */
    private var pendingInsert = false

    /** 首次观测时刻（调用方时钟，毫秒）；0 表示尚未记录。 */
    private var firstSeen = 0L

    /** 进入待播状态的时刻；0 表示当前没有待播状态。 */
    private var pendingSince = 0L

    /** 滚动期间观测到过绑定，滚动停下后需要重新对齐基线。 */
    private var scrollDirty = false

    fun onBind(position: Int, count: Int, now: Long = 0L): Decision {
        if (count <= 0) {
            lastCount = count
            pendingInsert = false
            pendingSince = 0L
            return Decision.RESET
        }
        if (lastCount < 0) {
            // 首次填充（打开聊天）：整屏都是「新增」，不做整屏动画，只记录基线。
            lastCount = count
            pendingInsert = false
            pendingSince = 0L
            return Decision.RESET
        }
        if (count < lastCount) {
            // 撤回 / 删除：条目变少不可能是新消息入场。
            lastCount = count
            pendingInsert = false
            pendingSince = 0L
            return Decision.RESET
        }
        if (count > lastCount) {
            val growth = count - lastCount
            lastCount = count
            pendingInsert = growth <= maxGrowthForInsert
            pendingSince = if (pendingInsert && now > 0L) now else 0L
        }
        if (!pendingInsert) return Decision.RESET
        // 只认列表底部两行：末位是「最新一行」，倒数第二行是气泡尚未测量到末位时的落点。
        if (position < count - 2) return Decision.RESET
        pendingInsert = false
        pendingSince = 0L
        return Decision.ANIMATE
    }

    /** 一轮布局结束（或 View 已脱离）后丢弃未兑现的入场机会。 */
    fun expirePending() {
        pendingInsert = false
        pendingSince = 0L
    }

    fun hasPendingInsert(): Boolean = pendingInsert

    /** 待播状态是否已经超时；没有时间戳（单测/旧调用）时按未超时处理。 */
    fun pendingExpired(now: Long, ttl: Long): Boolean =
        pendingInsert && pendingSince > 0L && now - pendingSince > ttl

    fun lastCount(): Int = lastCount

    /** 首次观测时刻，供调用方判断「刚进聊天页」的静默窗口。 */
    fun firstSeenAt(): Long = firstSeen

    /**
     * 首屏批量绑定期间只对齐基线：记录首次观测时刻、同步条目数并清掉待播状态。
     */
    fun align(count: Int, now: Long) {
        if (firstSeen == 0L && now > 0L) firstSeen = now
        if (count >= 0) lastCount = count
        pendingInsert = false
        pendingSince = 0L
        scrollDirty = false
    }

    /** 滚动中发生绑定：不播动画，只记下“滚动结束后要重新对齐”。 */
    fun markScrolling() {
        scrollDirty = true
        pendingInsert = false
        pendingSince = 0L
    }

    /** 取出并清除“滚动脏”标记：返回 true 表示调用方要重新对齐基线。 */
    fun consumeScrollReset(): Boolean {
        if (!scrollDirty) return false
        scrollDirty = false
        return true
    }

    fun reset() {
        lastCount = -1
        pendingInsert = false
        pendingSince = 0L
        firstSeen = 0L
        scrollDirty = false
    }

    companion object {
        /** 一次加载历史通常是 20 条以上；单条消息 / 连发几条都落在这个范围内。 */
        const val MAX_GROWTH_FOR_INSERT = 3
    }
}
