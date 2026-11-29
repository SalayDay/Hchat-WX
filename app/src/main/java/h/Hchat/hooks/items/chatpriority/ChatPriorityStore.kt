package h.Hchat.hooks.items.chatpriority

import android.content.Context
import h.Hchat.preferences.ConfigStore
import org.json.JSONObject

/**
 * 「优先级」的本地配置：wxid → 1~10 的整数（数值越小越靠前），并记录设置时间。
 *
 * - **0 表示未设置**：写入 0 时直接从配置里移除该 wxid，会话立刻回到微信原生位置；
 * - 同一优先级的排序按**设置时间倒序**（最后设置的排最前），所以重复设置同一档位
 *   也会刷新时间戳并把该会话顶上去；
 * - 只存模块自己的偏好，不写微信数据库、不改原生置顶 flag、不同步服务器；
 * - 总数上限 30，超过时返回 [SetResult.MAX_REACHED]。
 */
internal class ChatPriorityStore(context: Context) {
    private val prefs = ConfigStore(context).getFeaturePrefs(ChatPriorityFeature.ID)

    /** 一条配置：档位 + 设置时间（毫秒）。 */
    data class Entry(val level: Int, val setAt: Long)

    enum class SetResult { OK, REMOVED, UNCHANGED, MAX_REACHED, FAILED }

    fun entries(): Map<String, Entry> {
        val rawLevels = prefs.getString(KEY_MAP, "").orEmpty()
        if (rawLevels.isBlank()) return emptyMap()
        val rawTimes = prefs.getString(KEY_SET_AT, "").orEmpty()
        val times = runCatching { JSONObject(rawTimes) }.getOrNull()
        return runCatching {
            val json = JSONObject(rawLevels)
            buildMap {
                json.keys().forEach { username ->
                    val level = json.optInt(username, 0)
                    if (username.isBlank() || level !in MIN_LEVEL..MAX_LEVEL) return@forEach
                    val setAt = times?.optLong(username, 0L) ?: 0L
                    put(username, Entry(level, setAt))
                }
            }
        }.getOrDefault(emptyMap())
    }

    fun levels(): Map<String, Int> = entries().mapValues { it.value.level }

    fun setTimes(): Map<String, Long> = entries().mapValues { it.value.setAt }

    fun levelOf(username: String): Int = entries()[username]?.level ?: 0

    fun count(): Int = entries().size

    /**
     * 设置优先级：0 或越界值都视为“恢复默认”（移除配置）。
     * 同一档位重复设置会刷新设置时间，从而把该会话排到同级最前。
     */
    fun setLevel(username: String, level: Int): SetResult {
        val talker = username.trim()
        if (talker.isEmpty()) return SetResult.FAILED
        val current = entries().toMutableMap()
        val existed = current.containsKey(talker)
        val target = if (level in MIN_LEVEL..MAX_LEVEL) level else 0
        return when {
            target == 0 && !existed -> SetResult.UNCHANGED
            target == 0 -> {
                current.remove(talker)
                if (save(current)) SetResult.REMOVED else SetResult.FAILED
            }
            !existed && current.size >= MAX_ENTRIES -> SetResult.MAX_REACHED
            else -> {
                // 毫秒粒度下快速连点可能同 timestamp；强制全局递增，确保“最后设置”的顺序确定。
                val nextSetAt = maxOf(System.currentTimeMillis(), (current.values.maxOfOrNull { it.setAt } ?: 0L) + 1L)
                current[talker] = Entry(target, nextSetAt)
                if (save(current)) SetResult.OK else SetResult.FAILED
            }
        }
    }

    fun remove(username: String): Boolean {
        val current = entries().toMutableMap()
        if (current.remove(username.trim()) == null) return false
        return save(current)
    }

    private fun save(entries: Map<String, Entry>): Boolean {
        val levels = JSONObject()
        val times = JSONObject()
        entries.entries.sortedBy { it.key }.forEach { (username, entry) ->
            levels.put(username, entry.level)
            times.put(username, entry.setAt)
        }
        return runCatching {
            prefs.edit()
                .putString(KEY_MAP, levels.toString())
                .putString(KEY_SET_AT, times.toString())
                .commit()
        }.getOrDefault(false)
    }

    fun observe(onChanged: () -> Unit): android.content.SharedPreferences.OnSharedPreferenceChangeListener {
        val listener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, _ ->
            onChanged()
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        return listener
    }

    fun stopObserving(listener: android.content.SharedPreferences.OnSharedPreferenceChangeListener) {
        runCatching { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }

    companion object {
        const val KEY_MAP = "priority_map"
        const val KEY_SET_AT = "priority_set_at"
        const val MIN_LEVEL = 1
        const val MAX_LEVEL = 10
        const val MAX_ENTRIES = 30
    }
}
