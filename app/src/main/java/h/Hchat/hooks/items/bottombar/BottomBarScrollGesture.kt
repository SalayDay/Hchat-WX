package h.Hchat.hooks.items.bottombar

/**
 * 把「手指在会话列表上的竖向位移」翻译成底栏的收起 / 弹回动作。
 *
 * ## 为什么按手指位移，而不是读 RecyclerView 的滚动偏移
 *
 * 8.0.80 的首页会话列表是
 * `com.tencent.mm.ui.conversation.recycler.ConversationRecyclerView`
 * （继承 `WxRecyclerView` → `X2CRecyclerView` → `RecyclerView`）。它**没有重写**
 * `onTouchEvent`，只重写了 `dispatchTouchEvent`；而 `onTouchEvent` 只有在
 * ViewGroup 决定自己消费后续事件之后才会收到 MOVE，ACTION_DOWN 往往被子行吃掉，
 * 所以「在 onTouchEvent 里记一个起点的滚动偏移」既拿不到完整手势，
 * 还要依赖 `computeVerticalScrollOffset()`（需要在布局稳定时才有意义）。
 *
 * 直接读手指的 Y 位移没有这些前提：一次手势里 DOWN 记起点，MOVE 累计位移，
 * 向上移动（内容向下浏览）累计到阈值就收起，反向累计到阈值就弹回，抬手即弹回。
 *
 * 纯逻辑，不依赖 Android，便于 JVM 回归。
 */
internal class BottomBarScrollGesture(
    private val hideThresholdPx: Float = DEFAULT_THRESHOLD_PX,
    private val showThresholdPx: Float = DEFAULT_THRESHOLD_PX
) {
    enum class Action {
        /** 位移不够，什么都不做。 */
        NONE,

        /** 向下浏览（手指上移）：收起底栏。 */
        HIDE,

        /** 向上滑（手指下移）：弹回底栏。 */
        SHOW
    }

    private var tracking = false
    private var lastY = 0f

    /** 上一次触发动作之后累计的位移，正数表示手指在上移。 */
    private var travelled = 0f

    fun onDown(y: Float) {
        tracking = true
        lastY = y
        travelled = 0f
    }

    fun onMove(y: Float): Action {
        if (!tracking) {
            // 只拿到 MOVE（DOWN 被别的层级消费）时，把这一下当作起点，不误触发。
            onDown(y)
            return Action.NONE
        }
        val delta = lastY - y
        lastY = y
        travelled += delta
        if (travelled >= hideThresholdPx) {
            travelled = 0f
            return Action.HIDE
        }
        if (travelled <= -showThresholdPx) {
            travelled = 0f
            return Action.SHOW
        }
        return Action.NONE
    }

    /** 手指抬起 / 手势取消：按产品语义「停止后弹回」。 */
    fun onUp(): Action {
        tracking = false
        travelled = 0f
        return Action.SHOW
    }

    fun reset() {
        tracking = false
        travelled = 0f
    }

    companion object {
        /** 默认阈值；调用方按屏幕密度换算成 px。 */
        const val DEFAULT_THRESHOLD_DP = 12f
        const val DEFAULT_THRESHOLD_PX = DEFAULT_THRESHOLD_DP
    }
}
