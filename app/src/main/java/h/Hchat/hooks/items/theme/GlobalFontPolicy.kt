package h.Hchat.hooks.items.theme

/**
 * 全局字体的纯判定逻辑。
 *
 * 微信 8.0.80 逆向结论：
 * - 245 处 `TextView#setTypeface(Typeface)`、61 处 `(Typeface,int)`，
 *   另有 97 处直接 `Paint#setTypeface`（自绘文本完全绕过 TextView）；
 * - `TextView#setTypeface(tf, style)` 内部会再调一次 `setTypeface(tf)`，
 *   所以“两参入口替换一次”不够：内层会把带字重/斜体的结果覆盖成裸字体；
 * - 缓存键原来只有 `weight * 4 + style`，不含字体来源，两个不同 base 会互相串字形。
 */
internal object GlobalFontPolicy {

    const val STYLE_MASK = 3
    const val NORMAL_STYLE = 0
    const val BOLD_STYLE = 1
    const val ITALIC_STYLE = 2

    /** 缓存上限：Typeface 来自微信各自创建的实例，键会随 base 增长，必须限长。 */
    const val CACHE_LIMIT = 24

    fun normalizedWeight(index: Int, weights: IntArray): Int {
        if (weights.isEmpty()) return 0
        return weights[index.coerceIn(0, weights.size - 1)]
    }

    fun targetStyle(style: Int): Int = style and STYLE_MASK

    fun hasStyle(style: Int): Boolean = targetStyle(style) != NORMAL_STYLE

    /**
     * 缓存键必须同时覆盖“字体来源 / 字重 / style”。
     *
     * `baseMarker` 是 base Typeface 的身份标记（调用方用 identityHashCode 或固定常量），
     * 这样同为 weight=700 的两种原字体不会拿到同一个替换结果。
     */
    fun cacheKey(baseMarker: Int, weight: Int, style: Int): Long =
        (baseMarker.toLong() and 0xFFFFFFFFL) shl 32 or
            ((weight.toLong() and 0xFFFFL) shl 16) or
            (targetStyle(style).toLong() and 0xFFFFL)

    /** 未导入字体、也没调字重时什么都不做，保持微信原字体。 */
    fun shouldReplace(hasCustomFont: Boolean, weight: Int): Boolean = hasCustomFont || weight > 0

    /** 刷新已存在控件：只有当前字体不是我们生成的才重设，避免把 BOLD/ITALIC 冲掉。 */
    fun shouldRefresh(existingIsOurs: Boolean): Boolean = !existingIsOurs

    fun shouldEvictCache(size: Int): Boolean = size >= CACHE_LIMIT
}
