package h.Hchat.hooks.items.chatpriority

import android.content.Context
import h.Hchat.preferences.ConfigStore
import org.json.JSONArray

/**
 * 「优先级」的本地配置：一个有序的会话用户名列表。
 *
 * 顺序即优先级：越靠前越优先。只存在模块自己的偏好里，**不写微信数据库、
 * 不改原生置顶 flag、不同步服务器**，所以关闭功能或撤销后会话会回到原生顺序。
 */
internal class ChatPriorityStore(context: Context) {
    private val prefs = ConfigStore(context).getFeaturePrefs(ChatPriorityFeature.ID)

    fun usernames(): List<String> {
        val raw = prefs.getString(KEY_LIST, "").orEmpty()
        if (raw.isBlank()) return emptyList()
        return runCatching {
            val array = JSONArray(raw)
            buildList {
                for (index in 0 until array.length()) {
                    val value = array.optString(index, "")
                    if (value.isNotBlank() && value !in this) add(value)
                }
            }
        }.getOrDefault(emptyList())
    }

    fun save(usernames: List<String>): Boolean {
        val cleaned = usernames.asSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
            .take(MAX_ENTRIES)
            .toList()
        val encoded = JSONArray(cleaned).toString()
        return runCatching { prefs.edit().putString(KEY_LIST, encoded).commit() }.getOrDefault(false)
    }

    fun add(username: String): Boolean = save(usernames() + username)

    fun remove(username: String): Boolean = save(usernames() - username)

    fun move(username: String, delta: Int): Boolean {
        val current = usernames().toMutableList()
        val from = current.indexOf(username)
        if (from < 0) return false
        val to = (from + delta).coerceIn(0, current.size - 1)
        if (to == from) return false
        current.removeAt(from)
        current.add(to, username)
        return save(current)
    }

    fun levels(): Map<String, Int> = usernames().withIndex().associate { (index, name) -> name to index }

    fun observe(onChanged: () -> Unit): android.content.SharedPreferences.OnSharedPreferenceChangeListener {
        val listener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == KEY_LIST) onChanged()
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        return listener
    }

    fun stopObserving(listener: android.content.SharedPreferences.OnSharedPreferenceChangeListener) {
        runCatching { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }

    companion object {
        const val KEY_LIST = "priority_list"
        /** 上限只是防止异常配置把 SQL/内存拖垮，正常使用远小于此。 */
        const val MAX_ENTRIES = 200
    }
}
