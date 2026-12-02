package h.Hchat.hooks.items.secretfriends

import android.content.Context
import android.content.SharedPreferences
import h.Hchat.preferences.HchatStorage
import java.util.Collections

/**
 * 密友名单与解锁状态的常驻内存缓存。
 *
 * 红线（来自本次需求）：
 * - `onBindViewHolder`、搜索回调、消息入库链路里**绝不读磁盘**：这里所有读取都发生在
 *   [attach] / [reload] / [setFriend] / 设置页写入之后，热路径只做一次 `Set.contains`；
 * - 名单与开关全部 volatile，跨线程可见，不加锁；
 * - 解锁状态只存内存，进程重启即回到锁定（避免忘关暴露）。
 */
object SecretFriendsStore {
    const val PREFS_NAME = "Hchat_feature_secret_friends"

    @Volatile private var enabled = false
    @Volatile private var passcode = SecretFriendsSettings.DEFAULT_PASSCODE
    @Volatile private var gestureUnlock = SecretFriendsSettings.DEFAULT_GESTURE
    @Volatile private var menuEntry = SecretFriendsSettings.DEFAULT_MENU_ENTRY
    @Volatile private var subtleNotify = SecretFriendsSettings.DEFAULT_SUBTLE

    /** 不可变快照：写时整体替换，读时无锁。 */
    @Volatile private var friends: Set<String> = emptySet()

    @Volatile private var unlockedState = false

    private var prefs: SharedPreferences? = null
    private val lock = Any()

    fun attach(context: Context) {
        val preferences = HchatStorage.preferences(context, PREFS_NAME)
        synchronized(lock) {
            prefs = preferences
            reloadLocked()
        }
        preferences.registerOnSharedPreferenceChangeListener { _, _ -> reload() }
    }

    fun reload() {
        synchronized(lock) { reloadLocked() }
    }

    private fun reloadLocked() {
        val preferences = prefs ?: return
        enabled = preferences.getBoolean(SecretFriendsSettings.KEY_ENABLE, SecretFriendsSettings.DEFAULT_ENABLE)
        passcode = preferences
            .getString(SecretFriendsSettings.KEY_PASSCODE, SecretFriendsSettings.DEFAULT_PASSCODE)
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: SecretFriendsSettings.DEFAULT_PASSCODE
        gestureUnlock = preferences.getBoolean(
            SecretFriendsSettings.KEY_GESTURE,
            SecretFriendsSettings.DEFAULT_GESTURE
        )
        menuEntry = preferences.getBoolean(
            SecretFriendsSettings.KEY_MENU_ENTRY,
            SecretFriendsSettings.DEFAULT_MENU_ENTRY
        )
        subtleNotify = preferences.getBoolean(
            SecretFriendsSettings.KEY_SUBTLE,
            SecretFriendsSettings.DEFAULT_SUBTLE
        )
        friends = Collections.unmodifiableSet(
            SecretFriendsSettings.decode(
                preferences.getString(SecretFriendsSettings.KEY_LIST, "")
            )
        )
        // 关掉总开关时强制回到锁定，避免关掉后仍处于解锁态。
        if (!enabled) unlockedState = false
    }

    fun enabled(): Boolean = enabled

    fun unlocked(): Boolean = unlockedState

    fun gestureEnabled(): Boolean = gestureUnlock

    fun menuEntryEnabled(): Boolean = menuEntry

    fun subtleNotifyEnabled(): Boolean = subtleNotify

    fun names(): Set<String> = friends

    /** 热路径判定：O(1)、零分配、不读磁盘。 */
    fun isHidden(talker: String?): Boolean {
        if (!enabled || unlockedState || talker.isNullOrEmpty()) return false
        return friends.contains(talker)
    }

    /** 首页过滤用：解锁或关闭时返回空集合，宿主列表保持原样。 */
    fun hiddenSnapshot(): Set<String> =
        if (!enabled || unlockedState) emptySet() else friends

    fun passcode(): String = passcode

    /** 口令匹配后立即解锁（仅内存态）。 */
    fun unlock(input: String?): Boolean {
        val candidate = input?.trim().orEmpty()
        if (!enabled || candidate.isEmpty()) return false
        if (!candidate.equals(passcode, ignoreCase = false)) return false
        if (unlockedState) return false
        unlockedState = true
        return true
    }

    fun lock() {
        unlockedState = false
    }

    /** 手势解锁：不校验口令时使用的直接解锁入口。 */
    fun unlockDirectly() {
        if (enabled) unlockedState = true
    }

    fun toggleFriend(talker: String, add: Boolean): Set<String> {
        val id = talker.trim()
        if (id.isEmpty()) return friends
        val next = LinkedHashSet(friends)
        if (add) next.add(id) else next.remove(id)
        val snapshot = Collections.unmodifiableSet(next)
        synchronized(lock) {
            friends = snapshot
            prefs?.edit()?.putString(SecretFriendsSettings.KEY_LIST, SecretFriendsSettings.encode(next))?.apply()
        }
        return snapshot
    }
}

object SecretFriendsSettings {
    const val PREFS_NAME = SecretFriendsStore.PREFS_NAME

    const val KEY_ENABLE = "enabled"
    const val KEY_PASSCODE = "passcode"
    const val KEY_GESTURE = "gesture_unlock"
    const val KEY_MENU_ENTRY = "menu_entry"
    const val KEY_SUBTLE = "subtle_vibrate"
    const val KEY_LIST = "secret_list"

    const val DEFAULT_ENABLE = false
    const val DEFAULT_PASSCODE = "#6666"
    const val DEFAULT_GESTURE = true
    const val DEFAULT_MENU_ENTRY = true
    const val DEFAULT_SUBTLE = true

    private const val MAX_ENTRIES = 500

    fun encode(names: Collection<String>): String =
        names.asSequence()
            .map(String::trim)
            .filter { it.isNotEmpty() }
            .distinct()
            .take(MAX_ENTRIES)
            .joinToString("\n")

    fun decode(raw: String?): LinkedHashSet<String> {
        if (raw.isNullOrEmpty()) return LinkedHashSet()
        val result = LinkedHashSet<String>()
        raw.lineSequence().forEach { line ->
            val id = line.trim()
            if (id.isNotEmpty() && result.size < MAX_ENTRIES) result.add(id)
        }
        return result
    }

    /** 只接受 wxid_/gh_/数字@chatroom 这类明显标识，避免把昵称写进名单。 */
    fun looksLikeUsername(value: String): Boolean {
        val id = value.trim()
        if (id.isEmpty() || id.length > 64) return false
        if (id.endsWith("@chatroom") || id.endsWith("@im.chatroom")) return true
        if (id.startsWith("wxid_")) return true
        if (id.startsWith("gh_")) return true
        return false
    }
}
