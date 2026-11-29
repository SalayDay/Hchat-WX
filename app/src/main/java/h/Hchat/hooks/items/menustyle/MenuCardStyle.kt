package h.Hchat.hooks.items.menustyle

/**
 * 长按菜单卡片的纯数值规则。
 *
 * 这里只做 ARGB / dp 换算，不引用任何 Android 类型，方便纯 JVM 回归
 * “卡片配色、圆角、描边”这些最容易在重构里被改坏的常量。
 *
 * 配色策略：微信原生菜单把可见底色画在内容视图上（8.0.80 的聊天长按菜单是
 * 4dp 圆角、#ff4c4c4c 的实心卡片，条目文字为 #ffffffff）。这里保留原生色相、
 * 只降低不透明度并加大圆角，这样无论原生是深色还是浅色卡片，文字对比度都不会被破坏。
 */
internal object MenuCardStyle {
    /** 卡片不透明度：保留约 12% 的透光，叠在聊天背景上形成磨砂观感。 */
    const val CARD_ALPHA = 0xE0

    /** 取不到原生底色时的兜底：8.0.80 原生菜单底为 #ff4c4c4c，夜间为 #ff404040。 */
    const val FALLBACK_LIGHT = 0xFF4C4C4C.toInt()
    const val FALLBACK_DARK = 0xFF404040.toInt()

    /** 描边在深浅两种模式下都用低透明度白色，只勾出卡片边缘。 */
    const val STROKE_LIGHT = 0x33FFFFFF
    const val STROKE_DARK = 0x2EFFFFFF

    const val CORNER_DP = 16f
    const val STROKE_DP = 0.5f

    /**
     * 卡片底色。
     *
     * @param baseArgb 原生底色（ARGB）；为 null 或全透明时按夜间/浅色兜底。
     */
    fun cardColor(baseArgb: Int?, night: Boolean): Int {
        val base = baseArgb?.takeIf { alphaOf(it) > 0 }
            ?: if (night) FALLBACK_DARK else FALLBACK_LIGHT
        return withAlpha(base, CARD_ALPHA)
    }

    fun withAlpha(color: Int, alpha: Int): Int =
        (color and 0x00FFFFFF) or (alpha.coerceIn(0, 0xFF) shl 24)

    fun alphaOf(color: Int): Int = (color ushr 24) and 0xFF

    fun cornerRadiusPx(density: Float): Float = density * CORNER_DP

    fun strokeWidthPx(density: Float): Int = (density * STROKE_DP).toInt().coerceAtLeast(1)

    fun strokeColor(night: Boolean): Int = if (night) STROKE_DARK else STROKE_LIGHT
}
