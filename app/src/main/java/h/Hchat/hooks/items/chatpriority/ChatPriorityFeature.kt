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
    private val rows = ChatPriorityRows(context, logger)
    private val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private val hookedMethods = ConcurrentHashMap.newKeySet<Method>()
    private val listFields = WeakHashMap<Class<*>, Field>()
    private val applyLogged = AtomicBoolean(false)
    private val menuLogged = AtomicBoolean(false)
    private val missingLogged = AtomicBoolean(false)
    private val refreshStages: MutableSet<String> =
        java.util.Collections.synchronizedSet(HashSet<String>())
    /** 长按菜单项 → 会话用户名；菜单关闭后弱引用自然回收。 */
    private val menuTargets = java.util.Collections.synchronizedMap(WeakHashMap<android.view.MenuItem, String>())
    @Volatile private var pendingMenuTalker: String? = null
    @Volatile private var menuClickHookInstalled = false
    @Volatile private var levels: Map<String, Int> = emptyMap()
    @Volatile private var priorityOrder: List<String> = emptyList()
    @Volatile private var entryCount = 0
    private var listener: SharedPreferences.OnSharedPreferenceChangeListener? = null
    @Volatile private var installFinished = false
    private var conversationSubscription: h.Hchat.hooks.api.conversation.WeChatConversationChangeApi.Subscription? = null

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

    /** 会话变更去抖后重新应用顺序；声明在 init 之前，避免初始化顺序问题。 */
    private val defenderTask = Runnable { refreshHomeImmediately() }

    init {
        reload()
        listener = store.observe {
            reload()
            HLog.event("[Hchat:ChatPriority] 配置已更新 entries=$entryCount")
            // 设置页与长按菜单共用同一份配置，任何一侧改动都立即刷新首页。
            refreshHomeImmediately()
        }
        installConversationChangeDefender()
    }

    /**
     * 微信收到新消息时会局部更新会话（把该会话挪到最前），这会临时把优先会话挤下去。
     * 这里监听模块已有的会话变更事件，做 300ms 去抖后重新应用一次顺序，把优先会话拉回顶部。
     */
    private fun installConversationChangeDefender() {
        runCatching {
            val changes = h.Hchat.hooks.api.core.WeChatApis.conversationChanges() ?: return
            conversationSubscription = changes.subscribe {
                if (!enabled() || priorityOrder.isEmpty()) return@subscribe
                mainHandler.removeCallbacks(defenderTask)
                mainHandler.postDelayed(defenderTask, DEFENDER_DELAY_MS)
            }
        }.onFailure { logger("优先级：会话变更监听未安装，仅依赖分页刷新", it) }
    }

    private fun reload() {
        val usernames = store.usernames()
        entryCount = usernames.size
        priorityOrder = usernames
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
        // 点击完立即生效：改当前首页列表并通知刷新，不必等微信下一次原生分页。
        refreshHomeImmediately()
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
     * 就地重排分页结果的内存列表：
     * 1. 配置里但本页没有的会话，按 username 从 ConversationStorage 取实体（或造空实体）后插进来；
     * 2. 命中的会话按配置顺序排最前，其余保持原生顺序（原生置顶也被压到优先级之后）。
     */
    fun reorder(pageResult: Any?, listField: Field) {
        if (!enabled()) return
        if (levels.isEmpty()) return
        @Suppress("UNCHECKED_CAST")
        val list = KavaReflector.readField(listField, pageResult) as? MutableList<Any?> ?: return
        applyOrder(list) ?: return
    }

    /** 一次应用的结果：是否改动、补入了多少条。 */
    private data class ApplyResult(val changed: Boolean, val inserted: Int)

    /**
     * 真正的排序/补全逻辑，分页回调与“点击后即时刷新”共用。
     * 返回 null 表示列表为空或没有可做的事。
     */
    private fun applyOrder(list: MutableList<Any?>): ApplyResult? {
        if (list.isEmpty()) return null
        val priorities = priorityOrder
        if (priorities.isEmpty()) return null
        val levelsNow = levels
        val inserted = insertMissingPriorities(list, priorities)
        val names = list.map { usernameOf(it).orEmpty() }
        val order = ChatPriorityPolicy.order(names, levelsNow)
        val reordered = order.indices.any { order[it] != it }
        if (!reordered) return ApplyResult(changed = inserted > 0, inserted = inserted)
        val snapshot = list.toList()
        val changed = runCatching {
            list.clear()
            order.forEach { list.add(snapshot[it]) }
            true
        }.onFailure {
            logger("优先级：重排失败，保留原生顺序", it)
        }.getOrDefault(false)
        if (changed && applyLogged.compareAndSet(false, true)) {
            val moved = order.takeWhile { index -> names.getOrNull(index) in levelsNow }.size
            HLog.event(
                "[Hchat:ChatPriority] 已重排首页会话：本页 ${list.size} 条，优先级命中 $moved 条，" +
                    "补入 $inserted 条（首次）"
            )
        }
        return if (changed) ApplyResult(true, inserted) else null
    }

    /**
     * 把配置里存在、但当前页没有的会话补进列表。
     *
     * 优先用微信自己的 ConversationStorage 按 username 查询；连记录都没有时创建一个
     * 只带 username 的空会话实体。行对象用本页第一条真实行做模板克隆，避免缺字段崩溃。
     * 任何一步失败都只跳过该会话，绝不把首页拖崩。
     */
    private fun insertMissingPriorities(list: MutableList<Any?>, priorities: List<String>): Int {
        val template = list.firstOrNull() ?: return 0
        val entityClass = rows.entityClass(template)
        val present = list.asSequence().mapNotNull { usernameOf(it) }.toHashSet()
        var inserted = 0
        for (username in priorities) {
            if (username in present) continue
            val entity = rows.nativeConversation(template, username)
                ?: rows.virtualConversation(entityClass, username)
            if (entity == null) {
                logMissingOnce(username)
                continue
            }
            val row = rows.cloneRowFor(template, entity, username) ?: run {
                logMissingOnce(username)
                null
            } ?: continue
            if (list.any { usernameOf(it) == username }) continue
            // 插到最前即可，最终顺序由 ChatPriorityPolicy 统一决定。
            list.add(inserted, row)
            present += username
            inserted++
        }
        return inserted
    }

    private fun logMissingOnce(username: String) {
        if (!missingLogged.compareAndSet(false, true)) return
        logger("优先级：无法为 $username 构造会话行，本次跳过（其它会话不受影响）", null)
    }

    /**
     * 点击菜单后立即生效：直接改当前首页适配器的数据列表并通知刷新。
     * 首页 UI 可能还没就绪（启动早期），所以最多重试 3 次；每次用户操作重新记录诊断。
     */
    private fun refreshHomeImmediately() {
        refreshStages.clear()
        attemptRefresh(0)
    }

    private fun attemptRefresh(attempt: Int) {
        val activity = h.Hchat.hooks.api.core.WeChatApis.currentActivity()?.currentActivity()
        if (activity == null) {
            if (attempt < MAX_REFRESH_ATTEMPTS - 1) {
                mainHandler.postDelayed({ attemptRefresh(attempt + 1) }, REFRESH_RETRY_DELAY_MS)
            } else {
                refreshStageOnce("no-activity", "当前没有可用的 Activity")
            }
            return
        }
        mainHandler.post {
            var shouldRetry = false
            runCatching {
                val recycler = findConversationRecycler(activity.window?.decorView)
                if (recycler == null) {
                    shouldRetry = true
                    return@post
                }
                val adapter = KavaReflector.invokeMethod(recycler, "getAdapter")
                if (adapter == null) {
                    shouldRetry = true
                    return@post
                }
                val field = adapterListField(adapter.javaClass)
                if (field == null) {
                    refreshStageOnce("no-list", "adapter 里没找到会话列表字段: ${adapter.javaClass.name}")
                    return@post
                }
                @Suppress("UNCHECKED_CAST")
                val list = KavaReflector.readField(field, adapter) as? MutableList<Any?> ?: run {
                    refreshStageOnce("list-type", "会话列表不可变: ${adapter.javaClass.name}")
                    return@post
                }
                val before = list.size
                val result = applyOrder(list)
                if (result == null) {
                    refreshStageOnce("not-applicable", "没有可应用的优先级配置")
                    return@post
                }
                if (!result.changed) {
                    // 顺序本来就是对的（例如优先会话已在顶部），不需要刷新列表。
                    HLog.event("[Hchat:ChatPriority] 点击后检查完成：顺序已正确，无需调整（${list.size} 条）")
                    return@post
                }
                KavaReflector.invokeMethod(adapter, "notifyDataSetChanged")
                HLog.event(
                    "[Hchat:ChatPriority] 点击后已即时刷新首页列表：$before→${list.size} 条，" +
                        "补入 ${result.inserted} 条"
                )
            }.onFailure { logger("优先级：即时刷新首页失败", it) }
            if (shouldRetry && attempt < MAX_REFRESH_ATTEMPTS - 1) {
                mainHandler.postDelayed({ attemptRefresh(attempt + 1) }, REFRESH_RETRY_DELAY_MS)
            } else if (shouldRetry) {
                refreshStageOnce(
                    "no-recycler",
                    "重试 $MAX_REFRESH_ATTEMPTS 次仍未找到会话列表视图"
                )
            }
        }
    }

    private fun refreshStageOnce(stage: String, detail: String) {
        if (!refreshStages.add(stage)) return
        logger("优先级：即时刷新未执行($stage) $detail", null)
    }

    private fun findConversationRecycler(root: android.view.View?): Any? {
        var fallback: Any? = null
        val queue = ArrayDeque<android.view.View>()
        root?.let { queue.addLast(it) }
        while (queue.isNotEmpty()) {
            val view = queue.removeLast()
            val name = view.javaClass.name
            if (name.contains(RECYCLER_VIEW)) {
                if (name.contains(CONVERSATION_RECYCLER)) return view
                if (fallback == null) {
                    val adapter = runCatching { KavaReflector.invokeMethod(view, "getAdapter") }.getOrNull()
                    if (adapter != null && adapter.javaClass.name.contains("onversation")) fallback = view
                }
            }
            if (view is android.view.ViewGroup) {
                for (index in 0 until view.childCount) queue.addLast(view.getChildAt(index))
            }
        }
        return fallback
    }

    /** 适配器里的会话列表：类层次上第一个 List 字段（与微信自身持有的同一份引用）。 */
    private fun adapterListField(adapterClass: Class<*>): Field? = synchronized(listFields) {
        var current: Class<*>? = adapterClass
        while (current != null && current != Any::class.java) {
            val field = KavaReflector.declaredFields(current).firstOrNull {
                !Modifier.isStatic(it.modifiers) && List::class.java.isAssignableFrom(it.type)
            }
            if (field != null) return field
            current = current.superclass
        }
        null
    }

    fun destroy() {
        hookedMethods.clear()
        menuTargets.clear()
        pendingMenuTalker = null
        mainHandler.removeCallbacks(defenderTask)
        runCatching { conversationSubscription?.unsubscribe() }
        conversationSubscription = null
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
        /** 首页会话列表的真实类名后缀（8.0.80/76 均为此名，仅用于定位视图）。 */
        const val CONVERSATION_RECYCLER = "ConversationRecyclerView"
        /** 兜底：任意 RecyclerView，用 adapter 类名里是否含 conversation 再确认。 */
        const val RECYCLER_VIEW = "RecyclerView"
        /** 首页 UI 可能还没创建，最多重试 3 次。 */
        const val MAX_REFRESH_ATTEMPTS = 3
        const val REFRESH_RETRY_DELAY_MS = 250L
        /** 新消息局部更新后的去抖，避免每条消息都刷新一次。 */
        const val DEFENDER_DELAY_MS = 300L
    }
}
