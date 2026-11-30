package h.Hchat.hooks.items.custombottombar

/**
 * 「N个置顶聊天」折叠条的纯判定逻辑，便于 JVM 回归。
 *
 * 微信 8.0.80 的首页置顶折叠条没有稳定的类名或 id（混淆 + 可能改版），
 * 所以用可见文本作为锚点；只要文案里含「置顶聊天」就认定是它。
 */
internal object PinnedPillPolicy {
    /** 折叠条文案锚点。 */
    const val TEXT_ANCHOR = "置顶聊天"

    /** 悬浮底栏与胶囊之间的间距（dp）。 */
    const val GAP_DP = 8f

    /** 胶囊高度（dp）。 */
    const val HEIGHT_DP = 36f

    /** 胶囊左右内边距（dp）。 */
    const val HORIZONTAL_PADDING_DP = 16f

    /** 圆角半径（dp）：足够大即视为全圆角胶囊。 */
    const val RADIUS_DP = 999f

    fun isPinnedBarText(text: CharSequence?): Boolean {
        val value = text?.toString()?.trim().orEmpty()
        return value.isNotEmpty() && value.contains(TEXT_ANCHOR)
    }

    /**
     * 胶囊相对原生位置的纵向偏移（负值向上）。
     *
     * 悬浮底栏自身带有 translationY：收起时为正、展开时为 0。
     * 胶囊要始终保持在底栏正上方，所以偏移必须把底栏当前的位移一起算进去。
     */
    fun offsetFor(barHeightPx: Int, gapPx: Int, barTranslationY: Float): Float =
        -(barHeightPx + gapPx) + barTranslationY

    /** 底栏是否处于收起状态（按位移判断，不依赖内部状态）。 */
    fun isBarHidden(barTranslationY: Float, thresholdPx: Float): Boolean =
        barTranslationY > thresholdPx

    /** 折叠条文案里的数字（"17个置顶聊天" → 17），解析不到返回 -1。 */
    fun countOf(text: CharSequence?): Int {
        val value = text?.toString().orEmpty()
        if (value.isEmpty()) return -1
        val digits = StringBuilder()
        for (ch in value) {
            if (ch.isDigit()) digits.append(ch) else if (digits.isNotEmpty()) break
        }
        return digits.toString().toIntOrNull() ?: -1
    }
}
