package h.Hchat.hooks.items.chatpriority

/**
 * 「优先级」的纯排序规则，便于 JVM 回归。
 *
 * 只对**当前已加载的那一页**会话做稳定重排：
 * 1. 设置了优先级的会话按配置顺序排在最前（配置顺序即优先级）；
 * 2. 其余会话保持微信原生顺序（原生置顶仍然在最前面，因为它在原始顺序里本来就靠前）。
 *
 * 不参与 SQL 排序，因此不会影响微信的游标分页；也不写数据库。
 */
internal object ChatPriorityPolicy {

    /**
     * 返回重排后的下标顺序。
     *
     * @param usernames 当前页按原生顺序排列的会话用户名（未知可传空串）
     * @param priority  优先级配置：用户名 → 等级，越小越优先
     */
    fun order(usernames: List<String>, priority: Map<String, Int>): List<Int> {
        if (usernames.isEmpty() || priority.isEmpty()) return usernames.indices.toList()
        val prioritized = ArrayList<IndexedValue<String>>()
        val others = ArrayList<IndexedValue<String>>()
        usernames.forEachIndexed { index, name ->
            val entry = IndexedValue(index, name)
            if (name.isNotBlank() && priority.containsKey(name)) prioritized.add(entry) else others.add(entry)
        }
        if (prioritized.isEmpty()) return usernames.indices.toList()
        // 只有配置里出现、且在当前页命中的会话才提前；配置顺序优先，其次保持页内相对顺序。
        prioritized.sortWith(
            compareBy<IndexedValue<String>> { priority[it.value] ?: Int.MAX_VALUE }
                .thenBy { it.index }
        )
        return (prioritized + others).map { it.index }
    }

    /** 会话是否在优先级配置里；界面和诊断共用。 */
    fun isPrioritized(username: String?, priority: Map<String, Int>): Boolean =
        !username.isNullOrBlank() && priority.containsKey(username)

    /** 长按菜单里显示的动作文案：已设置就显示取消，否则显示设为优先。 */
    fun menuTitle(prioritized: Boolean): String = if (prioritized) "取消优先" else "设为优先"
}
