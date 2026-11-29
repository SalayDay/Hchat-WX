package h.Hchat.hooks.items.chatpriority

/**
 * 「优先级」的纯排序规则，便于 JVM 回归。
 *
 * 规则（与产品约定一致）：
 * 1. 1~10 为有效优先级，**数值越小越靠前**：1 在最顶，然后 2、3 … 10；
 * 2. 未设置（0）排在所有 1~10 之后，且保持微信原生顺序；
 * 3. 同级之间按**设置时间倒序**（最后设置的排最前），时间相同再按最新消息时间倒序；
 * 4. 有效优先会话永远压制微信原生置顶与普通会话。
 */
internal object ChatPriorityPolicy {
    /** 一行会话的最小信息：用户名 + 原生会话时间（毫秒）。 */
    data class Row(val username: String, val time: Long)

    /** 把任意配置值收敛成 0（未设置）或 1~10。 */
    fun effectiveLevel(level: Int?): Int =
        if (level != null && level in ChatPriorityStore.MIN_LEVEL..ChatPriorityStore.MAX_LEVEL) level else 0

    /**
     * 返回重排后的下标顺序。
     *
     * @param rows   当前页按原生顺序排列的行
     * @param levels 配置：wxid → 1~10
     * @param setAt  配置的设置时间：wxid → 毫秒（决定同级先后）
     */
    fun order(
        rows: List<Row>,
        levels: Map<String, Int>,
        setAt: Map<String, Long> = emptyMap()
    ): List<Int> {
        if (rows.isEmpty()) return emptyList()
        if (levels.isEmpty()) return rows.indices.toList()
        val prioritized = ArrayList<Int>()
        val others = ArrayList<Int>()
        rows.forEachIndexed { index, row ->
            if (effectiveLevel(levels[row.username]) > 0 && row.username.isNotBlank()) {
                prioritized += index
            } else {
                others += index
            }
        }
        if (prioritized.isEmpty()) return rows.indices.toList()
        prioritized.sortWith(
            compareBy<Int> { effectiveLevel(levels[rows[it].username]) }
                .thenByDescending { setAt[rows[it].username] ?: 0L }
                .thenByDescending { rows[it].time }
                .thenBy { it }
        )
        return prioritized + others
    }

    /** 长按菜单文案：未设置时是“设置优先级”，已设置时带上当前值。 */
    fun menuTitle(currentLevel: Int): String {
        val level = effectiveLevel(currentLevel)
        return if (level == 0) "设置优先级" else "设置优先级 (当前: $level)"
    }

    /** 头部大字：0 显示“默认”，其余显示数字。 */
    fun levelLabel(level: Int): String =
        if (effectiveLevel(level) == 0) "默认" else effectiveLevel(level).toString()

    /** 保存后的提示文案。 */
    fun savedToast(level: Int): String {
        val value = effectiveLevel(level)
        return when {
            value == 0 -> "已恢复默认排序"
            value == 1 -> "优先级已设为 1（最高）"
            value == ChatPriorityStore.MAX_LEVEL -> "优先级已设为 10（最低）"
            else -> "优先级已设为 $value"
        }
    }
}
