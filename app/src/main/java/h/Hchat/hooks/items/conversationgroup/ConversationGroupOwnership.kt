package h.Hchat.hooks.items.conversationgroup

/**
 * 分组归属的纯判定逻辑（不引用任何 Android 类型，可在 JVM 回归）。
 *
 * 背景：`ConversationGroupStore.setConversationGroups` 本身是「独占归属」——
 * 把会话加进分组 B 时，会同时把它从分组 A 里移除。但过去分组 B 的选择/搜索列表
 * 仍然会列出 A 里的会话，用户选中后 A 里那条会**静默消失**，看起来像"分组串了"。
 *
 * 因此选择器需要提前排除「已属于其它分组」的会话：
 * - 目标分组自身不算；
 * - 目标分组的**祖先**不算（子分组天然继承上级分组的会话，排除掉会让人误以为丢会话）；
 * - 其余分组（含兄弟分组、以及其它子分组）里的会话一律排除。
 */
internal object ConversationGroupOwnership {
    /** 与 `ConversationGroupRuntime.virtualTalker` 保持一致的虚拟会话前缀。 */
    private const val VIRTUAL_PREFIX = "wxid_hchat_group_"

    fun isVirtualTalker(value: String?): Boolean =
        value?.startsWith(VIRTUAL_PREFIX) == true

    /** 目标分组的祖先 id 集合（按 parentId 链向上，最多 32 层防止脏数据成环）。 */
    fun ancestorIds(groups: List<ConversationGroup>, groupId: String): Set<String> {
        if (groups.isEmpty()) return emptySet()
        val byId = groups.associateBy { it.id }
        val ancestors = linkedSetOf<String>()
        var current = byId[groupId]?.parentId
        var guard = 0
        while (current != null && guard++ < 32) {
            val parent = byId[current] ?: break
            if (!ancestors.add(parent.id)) break
            current = parent.parentId
        }
        return ancestors
    }

    /** 已属于「其它分组」的会话 id 集合，供选择器排除。 */
    fun ownedByOtherGroups(groups: List<ConversationGroup>, groupId: String): Set<String> {
        if (groups.isEmpty()) return emptySet()
        val ancestors = ancestorIds(groups, groupId)
        return groups.asSequence()
            .filter { it.id != groupId && it.id !in ancestors }
            .flatMap { it.conversationIds.asSequence() }
            .map(String::trim)
            .filter { it.isNotEmpty() && !isVirtualTalker(it) }
            .toCollection(linkedSetOf())
    }
}
