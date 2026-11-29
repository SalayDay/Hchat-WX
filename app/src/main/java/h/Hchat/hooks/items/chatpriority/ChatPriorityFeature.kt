package h.Hchat.hooks.items.chatpriority

import android.content.SharedPreferences
import h.Hchat.dexkit.DexMethodCache
import h.Hchat.event.Events
import h.Hchat.hooks.core.BaseFeature
import h.Hchat.hooks.core.DexInstallScheduler
import h.Hchat.hooks.core.FeatureContext
import h.Hchat.hooks.core.HookRegistry
import h.Hchat.preferences.HotConfig
import h.Hchat.ui.FeatureSettingsProvider
import h.Hchat.ui.SimpleFeatureSettingsProvider
import h.Hchat.utils.HLog
import h.Hchat.utils.KavaReflector
import io.github.libxposed.api.XposedInterface
import org.luckypray.dexkit.query.FindMethod
import org.luckypray.dexkit.query.matchers.MethodMatcher
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 聊天优先级：给会话设置优先级后，让它们在首页会话列表排到前面。
 *
 * 只重排**已经加载出来的那一页**会话的内存列表，不改微信数据库、不改原生置顶 flag，
 * 因此不会同步到服务器，也不会破坏游标分页（`flag < :cursor` 的游标语义保持原样）。
 * 关闭开关时完全不动列表，会话回到原生顺序。
 */
class ChatPriorityFeature : BaseFeature() {
    private var runtime: ChatPriorityRuntime? = null

    override fun featureId(): String = ID

    override fun name(): String = "优先级"

    override fun onFeatureInit(context: FeatureContext) {
        registerSettingsProvider(ChatPrioritySettingsProvider())
    }

    override fun onFeatureInstall(context: FeatureContext) {
        runtime = ChatPriorityRuntime(context) { message, throwable ->
            if (throwable == null) logBoot(message) else logError(message, throwable)
        }
        scheduleInstall()
        subscribe(Events.DexReady::class.java) { scheduleInstall() }
    }

    override fun onFeatureDestroy(context: FeatureContext) {
        runtime?.destroy()
        runtime = null
    }

    private fun scheduleInstall() {
        DexInstallScheduler.schedule(ID, name()) { runtime?.install() == true }
    }

    companion object {
        const val ID = "chat_priority"
        const val KEY_ENABLED = "enabled"
        const val DEFAULT_ENABLED = true
    }
}

class ChatPrioritySettingsProvider : SimpleFeatureSettingsProvider(
    ChatPriorityFeature.ID,
    "优先级",
    "给会话设置优先级，让它们排在首页会话列表前面（不改微信置顶、不同步服务器）",
    FeatureSettingsProvider.CATEGORY_PRACTICAL
)

private class ChatPriorityRuntime(
    private val context: FeatureContext,
    private val logger: (String, Throwable?) -> Unit
) {
    private val prefs: SharedPreferences = DexMethodCache.prefs(
        context.hostContext(),
        "Hchat_chat_priority_cache"
    )
    private val store = ChatPriorityStore(context.hostContext())
    private val hookedMethods = ConcurrentHashMap.newKeySet<Method>()
    private val listFields = WeakHashMap<Class<*>, Field>()
    private val applyLogged = AtomicBoolean(false)
    private val menuLogged = AtomicBoolean(false)
    /** 长按菜单项 → 会话用户名；菜单关闭后弱引用自然回收。 */
    private val menuTargets = java.util.Collections.synchronizedMap(WeakHashMap<android.view.MenuItem, String>())
    @Volatile private var pendingMenuTalker: String? = null
    @Volatile private var menuClickHookInstalled = false
    @Volatile private var levels: Map<String, Int> = emptyMap()
    @Volatile private var entryCount = 0
    private var listener: SharedPreferences.OnSharedPreferenceChangeListener? = null
    @Volatile private var installFinished = false

    private val enabled = HotConfig.flag(
        ChatPriorityFeature.ID,
        ChatPriorityFeature.KEY_ENABLED,
        ChatPriorityFeature.DEFAULT_ENABLED
    ) {
        context.configStore().getBoolean(
            ChatPriorityFeature.ID,
            ChatPriorityFeature.KEY_ENABLED,
            ChatPriorityFeature.DEFAULT_ENABLED
        )
    }

    init {
        reload()
        listener = store.observe {
            reload()
            HLog.event("[Hchat:ChatPriority] 配置已更新 entries=$entryCount")
        }
    }

    private fun reload() {
        val usernames = store.usernames()
        entryCount = usernames.size
        levels = usernames.withIndex().associate { (index, name) -> name to index }
    }

    @Synchronized
    fun install(): Boolean {
        if (installFinished) return hookedMethods.isNotEmpty()
        return runCatching {
            DexInstallScheduler.runDexKitTask(Runnable {
                cachedPageMethods().forEach(::hookPage)
            })
            // 会话长按菜单：与仓库已有的“快捷设置备注和标签”共用同一个原生创建入口。
            val menuInstalled = installConversationMenu()
            installFinished = true
            logger(
                "优先级：首页分页入口 ${hookedMethods.size} 个、长按菜单 ${if (menuInstalled) "已挂载" else "未命中"}，" +
                    "开关 ${if (enabled()) "开" else "关"}，已设置 $entryCount 个会话",
                null
            )
            hookedMethods.isNotEmpty() || menuInstalled
        }.getOrElse {
            logger("优先级 Hook 安装失败", it)
            false
        }
    }

    /**
     * 会话长按菜单：8.0.80 的原生入口是
     * `onCreateContextMenu(ContextMenu, View, ContextMenuInfo)`，选中项由同一声明类里的
     * `onMMMenuItemSelected(MenuItem, int)` 回调消费（与「快捷设置备注和标签」一致）。
     */
    private fun installConversationMenu(): Boolean {
        val create = runCatching {
            h.Hchat.hooks.items.quickcontactedit.ConversationMenuLocator
                .menuCreateMethod(context, logger)
        }.getOrNull() ?: return false
        val hooked = runCatching {
            HookRegistry.get().hook(create, ConversationMenuCreateHooker(this))
        }.onFailure { logger("优先级：会话长按菜单挂载失败", it) }.isSuccess
        return hooked
    }

    private class ConversationMenuCreateHooker(private val owner: ChatPriorityRuntime) : XposedInterface.Hooker {
        override fun intercept(chain: XposedInterface.Chain): Any? {
            val result = chain.proceed()
            runCatching { owner.decorateConversationMenu(chain) }
                .onFailure { owner.logMenuFailure(it) }
            return result
        }
    }

    /** 在原生菜单上补一项“设为优先/取消优先”，并挂上当前会话的点击回调。 */
    private fun decorateConversationMenu(chain: XposedInterface.Chain) {
        if (!enabled()) return
        val menu = chain.args.getOrNull(0) as? android.view.ContextMenu ?: return
        val listener = chain.thisObject ?: return
        val talker = resolveSelectedTalker(listener) ?: return
        if (!installMenuClickHook(listener)) return
        val prioritized = ChatPriorityPolicy.isPrioritized(talker, levels)
        runCatching { menu.removeItem(MENU_ITEM_ID) }
        val groupId = runCatching { menu.getItem(0).groupId }.getOrDefault(0)
        val item = menu.add(groupId, MENU_ITEM_ID, menu.size(), ChatPriorityPolicy.menuTitle(prioritized))
        menuTargets[item] = talker
        // 兜底：个别版本菜单项实例在点击前被重建时，仍能拿到这次长按的会话。
        pendingMenuTalker = talker
        if (menuLogged.compareAndSet(false, true)) {
            HLog.event("[Hchat:ChatPriority] 会话长按菜单已加入「${item.title}」：$talker")
        }
    }

    /**
     * 被长按的会话：原生界面对象上同时有 Activity 字段和“当前选中会话”的 String 字段。
     * 只接受确实是好友或群聊的用户名，避免把别的字符串当成会话。
     */
    private fun resolveSelectedTalker(listener: Any): String? {
        val contacts = h.Hchat.hooks.api.core.WeChatApis.contacts() ?: return null
        var current: Class<*>? = listener.javaClass
        while (current != null && current != Any::class.java) {
            for (field in KavaReflector.declaredFields(current)) {
                if (field.type != String::class.java || Modifier.isStatic(field.modifiers)) continue
                val value = (KavaReflector.readField(field, listener) as? String)?.trim().orEmpty()
                if (value.isEmpty()) continue
                val known = runCatching {
                    contacts.isFriend(value) || contacts.isGroup(value)
                }.getOrDefault(false)
                if (known) return value
            }
            current = current.superclass
        }
        return null
    }

    /** 会话菜单的选中回调挂在界面对象的某个回调实例上，按方法名与形状定位。 */
    private fun installMenuClickHook(listener: Any): Boolean {
        if (menuClickHookInstalled) return true
        val callback = KavaReflector.declaredFields(listener.javaClass)
            .filterNot { Modifier.isStatic(it.modifiers) }
            .mapNotNull { KavaReflector.readField(it, listener) }
            .firstOrNull { candidate ->
                KavaReflector.findMethod(
                    candidate.javaClass,
                    "onMMMenuItemSelected",
                    android.view.MenuItem::class.java,
                    Integer.TYPE
                ) != null
            } ?: return false
        val method = KavaReflector.findMethod(
            callback.javaClass,
            "onMMMenuItemSelected",
            android.view.MenuItem::class.java,
            Integer.TYPE
        ) ?: return false
        if (method.returnType != Void.TYPE) return false
        return runCatching {
            HookRegistry.get().hook(method, MenuClickHooker(this))
            menuClickHookInstalled = true
            true
        }.onFailure { logger("优先级：会话菜单点击回调挂载失败", it) }.getOrDefault(false)
    }

    private class MenuClickHooker(private val owner: ChatPriorityRuntime) : XposedInterface.Hooker {
        override fun intercept(chain: XposedInterface.Chain): Any? {
            val item = chain.args.firstNotNullOfOrNull { it as? android.view.MenuItem }
                ?: return chain.proceed()
            if (item.itemId != MENU_ITEM_ID) return chain.proceed()
            val talker = owner.menuTargets.remove(item)
                ?: owner.pendingMenuTalker
                ?: return chain.proceed()
            owner.pendingMenuTalker = null
            runCatching { owner.togglePriority(talker) }
                .onFailure { owner.logMenuFailure(it) }
            return null
        }
    }

    private fun togglePriority(talker: String) {
        val current = store.usernames()
        val prioritized = current.contains(talker)
        val success = if (prioritized) store.remove(talker) else store.add(talker)
        reload()
        val message = when {
            !success -> "优先级保存失败"
            prioritized -> "已取消优先"
            else -> "已设为优先，返回首页刷新后生效"
        }
        val activity = h.Hchat.hooks.api.core.WeChatApis.currentActivity()?.currentActivity()
        if (activity != null && !activity.isFinishing && !activity.isDestroyed) {
            android.widget.Toast.makeText(activity, message, android.widget.Toast.LENGTH_SHORT).show()
        }
        HLog.event("[Hchat:ChatPriority] 长按菜单切换成功：$talker prioritized=${!prioritized} total=$entryCount")
    }

    fun logMenuFailure(error: Throwable) {
        if (menuLogged.compareAndSet(false, true)) logger("优先级：会话菜单处理异常", error)
    }

    private fun hookPage(page: Method) {
        val listField = listFieldFor(page) ?: run {
            logger("优先级：分页结果里找不到列表字段 ${page.declaringClass.name}", null)
            return
        }
        if (!hookedMethods.add(page)) return
        runCatching {
            HookRegistry.get().hook(page, PageReorderHooker(this, listField))
        }.onFailure {
            hookedMethods.remove(page)
            logger("优先级：分页入口挂载失败 ${page.toGenericString()}", it)
        }
    }

    /**
     * 首页分页方法：锚点与首页投影功能一致（`all flag is same, count:` / `message_fold_config2`）。
     * 一次分页调用返回一页会话对象，重排它的内存列表即可，不触碰 SQL。
     */
    private fun cachedPageMethods(): List<Method> {
        val runtimeKey = DexMethodCache.runtimeKey(context.hostContext(), context.hostClassLoader())
        DexMethodCache.loadList(prefs, runtimeKey, context.hostClassLoader(), CACHE_PAGES)
            .takeIf { it.isNotEmpty() }?.let { return it }
        val found = context.dexKitBridge().findMethod(FindMethod().apply {
            matcher(MethodMatcher().apply {
                usingStrings(listOf("all flag is same, count:", "message_fold_config2"))
            })
        }).mapNotNull { data ->
            runCatching { data.getMethodInstance(context.hostClassLoader()) }.getOrNull()
        }.filter { method ->
            !Modifier.isAbstract(method.modifiers) && !Modifier.isStatic(method.modifiers) &&
                method.parameterTypes.size == 1 && !method.returnType.isPrimitive
        }.distinctBy { it.toGenericString() }
        if (found.isNotEmpty()) DexMethodCache.saveList(prefs, runtimeKey, CACHE_PAGES, found)
        return found
    }

    private fun listFieldFor(page: Method): Field? = synchronized(listFields) {
        listFields[page.returnType]?.let { return it }
        val field = KavaReflector.declaredFields(page.returnType).firstOrNull {
            !Modifier.isStatic(it.modifiers) && List::class.java.isAssignableFrom(it.type)
        }
        if (field != null) listFields[page.returnType] = field
        field
    }

    /** 行对象里的会话字段：按“行类型里唯一的 storage 对象字段”识别，不写混淆类名。 */
    private fun rowConversation(row: Any?): Any? {
        if (row == null) return null
        var current: Class<*>? = row.javaClass
        while (current != null && current != Any::class.java) {
            for (field in KavaReflector.declaredFields(current)) {
                if (Modifier.isStatic(field.modifiers) || field.type.isPrimitive) continue
                if (!field.type.name.startsWith(CONVERSATION_PACKAGE)) continue
                return KavaReflector.readField(field, row)
            }
            current = current.superclass
        }
        return null
    }

    private fun usernameOf(row: Any?): String? {
        val native = rowConversation(row) ?: return null
        return KavaReflector.readField(native, "field_username") as? String
    }

    /**
     * 就地重排分页结果的内存列表：优先级会话按配置顺序提前，其余保持原生顺序。
     * 任何一步不满足（关闭开关、无配置、列表不可变）都原样返回，绝不影响原生列表。
     */
    fun reorder(pageResult: Any?, listField: Field) {
        if (!enabled()) return
        val levelsNow = levels
        if (levelsNow.isEmpty()) return
        @Suppress("UNCHECKED_CAST")
        val list = KavaReflector.readField(listField, pageResult) as? MutableList<Any?> ?: return
        if (list.size < 2) return
        val names = list.map { usernameOf(it).orEmpty() }
        val order = ChatPriorityPolicy.order(names, levelsNow)
        if (order.indices.all { order[it] == it }) return
        val snapshot = list.toList()
        runCatching {
            list.clear()
            order.forEach { list.add(snapshot[it]) }
        }.onFailure {
            // 列表不可变时恢复原顺序失败也不影响宿主：微信下一次分页会重建。
            logger("优先级：重排失败，保留原生顺序", it)
            return
        }
        if (applyLogged.compareAndSet(false, true)) {
            val moved = order.takeWhile { index -> names.getOrNull(index) in levelsNow }.size
            HLog.event("[Hchat:ChatPriority] 已重排首页会话：本页 ${list.size} 条，其中优先级命中 $moved 条（首次）")
        }
    }

    fun destroy() {
        hookedMethods.clear()
        menuTargets.clear()
        pendingMenuTalker = null
        listener?.let { store.stopObserving(it) }
        listener = null
        synchronized(listFields) { listFields.clear() }
    }

    private class PageReorderHooker(
        private val runtime: ChatPriorityRuntime,
        private val listField: Field
    ) : XposedInterface.Hooker {
        override fun intercept(chain: XposedInterface.Chain): Any? {
            val result = chain.proceed()
            runCatching { runtime.reorder(result, listField) }
                .onFailure { runtime.logReorderFailure(it) }
            return result
        }
    }

    fun logReorderFailure(error: Throwable) {
        if (applyLogged.compareAndSet(false, true)) logger("优先级：重排异常", error)
    }

    private companion object {
        const val CACHE_PAGES = "chat_priority_pages_v1"
        const val CONVERSATION_PACKAGE = "com.tencent.mm.storage."
        /** 会话长按菜单项 ID（H C P R = Hchat Chat PRiority）。 */
        const val MENU_ITEM_ID = 0x48435052
    }
}
