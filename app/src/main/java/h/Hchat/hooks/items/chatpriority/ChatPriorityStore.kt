package h.Hchat.hooks.items.chatpriority

import android.content.Context
import h.Hchat.preferences.ConfigStore
import org.json.JSONObject

/**
 * 「优先级」的本地配置：wxid → 1~10 的整数，数值越小越靠前。
 *
 * - **0 表示未设置**：写入 0 时直接从配置里移除该 wxid，会话立刻回到微信原生位置；
 * - 只存模块自己的偏好，不写微信数据库、不改原生置顶 flag、不同步服务器；
 * - 总数上限 30，超过时返回 [SetResult.MAX_REACHED]，由界面提示。
 */
internal class ChatPriorityStore(context: Context) {
    private val prefs = ConfigStore(context).getFeaturePrefs(ChatPriorityFeature.ID)

    enum class SetResult { OK, REMOVED, UNCHANGED, MAX_REACHED, FAILED }

    fun levels(): Map<String, Int> {
        val raw = prefs.getString(KEY_MAP, "").orEmpty()
        if (raw.isBlank()) return emptyMap()
        return runCatching {
            val json = JSONObject(raw)
            buildMap {
                json.keys().forEach { username ->
                    val level = json.optInt(username, 0)
                    if (username.isNotBlank() && level in MIN_LEVEL..MAX_LEVEL) {
                        put(username, level)
                    }
                }
            }
        }.getOrDefault(emptyMap())
    }

    fun levelOf(username: String): Int = levels()[username] ?: 0

    fun count(): Int = levels().size

    /**
     * 设置某个会话的优先级：0 或越界值都视为“恢复默认”（移除配置）。
     * 新增条目受 [MAX_ENTRIES] 限制，修改已有条目不受限制。
     */
    fun setLevel(username: String, level: Int): SetResult {
        val talker = username.trim()
        if (talker.isEmpty()) return SetResult.FAILED
        val current = levels().toMutableMap()
        val existed = current.containsKey(talker)
        val target = if (level in MIN_LEVEL..MAX_LEVEL) level else 0
        return when {
            target == 0 && !existed -> SetResult.UNCHANGED
            target == 0 -> save(current.apply { remove(talker) })?.let {
                if (it) SetResult.REMOVED else SetResult.FAILED
            } ?: SetResult.FAILED
            !existed && current.size >= MAX_ENTRIES -> SetResult.MAX_REACHED
            current[talker] == target -> SetResult.UNCHANGED
            else -> {
                current[talker] = target
                save(current)?.let { if (it) SetResult.OK else SetResult.FAILED } ?: SetResult.FAILED
            }
        }
    }

    fun remove(username: String): Boolean {
        val current = levels().toMutableMap()
        if (current.remove(username.trim()) == null) return false
        return save(current) == true
    }

    private fun save(levels: Map<String, Int>): Boolean? {
        val json = JSONObject()
        levels.entries.sortedBy { it.key }.forEach { (username, level) -> json.put(username, level) }
        return runCatching { prefs.edit().putString(KEY_MAP, json.toString()).commit() }.getOrNull()
    }

    fun observe(onChanged: () -> Unit): android.content.SharedPreferences.OnSharedPreferenceChangeListener {
        val listener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == KEY_MAP) onChanged()
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        return listener
    }

    fun stopObserving(listener: android.content.SharedPreferences.OnSharedPreferenceChangeListener) {
        runCatching { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }

    companion object {
        const val KEY_MAP = "priority_map"
        const val MIN_LEVEL = 1
        const val MAX_LEVEL = 10
        const val MAX_ENTRIES = 30
    }
}
