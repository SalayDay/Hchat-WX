package h.Hchat.hooks.items.custombottombar

internal object PinnedPillPolicy {
    const val MODE_FLOATING_PILL = 0
    const val MODE_FOLLOW_LIST = 1
    const val MODE_NATIVE = 2

    const val WIDTH_WRAP_CONTENT = 0
    const val WIDTH_MIN_PERCENT = 45
    const val WIDTH_MAX_PERCENT = 90
    const val GAP_DP = 9f
    const val HORIZONTAL_PADDING_DP = 16f
    const val RADIUS_DP = 999f

    private val collapsedLabel = Regex("(?:[0-9０-９]+\\s*个\\s*置顶聊天|[0-9]+\\s+pinned chats?)", RegexOption.IGNORE_CASE)

    fun isPinnedBarText(text: CharSequence?): Boolean {
        val value = text?.toString()?.trim() ?: return false
        return collapsedLabel.containsMatchIn(value) || value == "折叠置顶聊天" ||
            value.equals("Hide pinned chats", ignoreCase = true)
    }

    fun widthFor(windowWidth: Int, percent: Int, contentWidth: Int): Int {
        val available = windowWidth.coerceAtLeast(1)
        return if (percent == WIDTH_WRAP_CONTENT) {
            contentWidth.coerceIn(1, available)
        } else {
            (available.toLong() * percent.coerceIn(WIDTH_MIN_PERCENT, WIDTH_MAX_PERCENT) / 100)
                .toInt().coerceAtLeast(1)
        }
    }

    fun topAboveBar(barTop: Int, pillHeight: Int, gap: Int): Int = barTop - pillHeight - gap
}
