package h.Hchat.hooks.items.chatpriority

import android.content.SharedPreferences
import h.Hchat.dexkit.DexMethodCache
import h.Hchat.event.Events
import h.Hchat.hooks.core.BaseFeature
import h.Hchat.hooks.core.DexInstallScheduler
import h.Hchat.hooks.core.FeatureContext
import h.Hchat.hooks.core.HookRegistry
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
 * 会话优先级：给会话设置 1~10 的优先级，数值越小越靠前（1 最高，0 恢复默认）。
 *
 * 数据只存在模块自己的偏好里：不写微信数据库、不改原生置顶 flag、不同步服务器。
 * 排序发生在首页分页结果的内存列表上（并补入沉底会话），不参与 SQL，因此不影响游标分页。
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
    }
}

class ChatPrioritySettingsProvider : SimpleFeatureSettingsProvider(
    ChatPriorityFeature.ID,
    "优先级",
    "长按会话设置 1~10 的优先级：数值越小越靠前，0 恢复默认",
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
    private val menuTargets = Collections.synchronizedMap(WeakHashMap<android.view.MenuItem, String>())
    @Volatile private var pendingMenuTalker: String? = null
    @Volatile private var pendingMenuActivity: android.app.Activity? = null
    @Volatile private var menuClickHookInstalled = false
    @Volatile private var levels: Map<String, Int> = emptyMap()
    /** 同级排序依据：最后设置的排最前。 */
    @Volatile private var setTimes: Map<String, Long> = emptyMap()
    /** 最近一次见到的 Activity（分页 Hook / 长按菜单），不依赖 WeChatApis 的全局活动查询。 */
    @Volatile private var lastActivity: java.lang.ref.WeakReference<android.app.Activity>? = null
    @Volatile private var entryCount = 0
    @Volatile private var installFinished = false
    private var conversationSubscription: h.Hchat.hooks.api.conversation.WeChatConversationChangeApi.Subscription? = null
    private var listener: SharedPreferences.OnSharedPreferenceChangeListener? = null

    /** 会话变更去抖后重新应用顺序；声明在 init 之前，避免初始化顺序问题。 */
    private val defenderTask = Runnable { refreshHomeImmediately() }

    init {
        reload()
        listener = store.observe {
            reload()
            HLog.event("[Hchat:ChatPriority] 配置已更新 entries=$entryCount")
            // 设置页与长按面板共用同一份配置，任何一侧改动都立即刷新首页。
            refreshHomeImmediately()
        }
        installConversationChangeDefender()
    }

    private fun reload() {
        val snapshot = store.entries()
        entryCount = snapshot.size
        levels = snapshot.mapValues { it.value.level }
        setTimes = snapshot.mapValues { it.value.setAt }
    }

    /** 记住当前 Activity：分页 Hook 的数据源对象里有 Context，长按菜单里有 Activity。 */
    private fun captureActivity(source: Any?) {
        if (source == null) return
        val activity = activityOf(source) ?: return
        lastActivity = java.lang.ref.WeakReference(activity)
    }

    private fun activityOf(source: Any?): android.app.Activity? {
        if (source is android.app.Activity) return source
        if (source is android.content.Context) return unwrapActivity(source)
        var current: Class<*>? = source?.javaClass
        while (current != null && current != Any::class.java) {
            for (field in KavaReflector.declaredFields(current)) {
                if (Modifier.isStatic(field.modifiers)) continue
                if (!android.content.Context::class.java.isAssignableFrom(field.type)) continue
                val context = KavaReflector.readField(field, source) as? android.content.Context
                unwrapActivity(context)?.let { return it }
            }
            current = current.superclass
        }
        return null
    }

    private fun unwrapActivity(context: android.content.Context?): android.app.Activity? {
        var current = context
        var depth = 0
        while (current != null && depth < 8) {
            if (current is android.app.Activity) return current
            current = (current as? android.content.ContextWrapper)?.baseContext
            depth++
        }
        return null
    }

    private fun currentActivity(hint: android.app.Activity? = null): android.app.Activity? {
        hint?.let { if (!it.isFinishing && !it.isDestroyed) return it }
        lastActivity?.get()?.let { if (!it.isFinishing && !it.isDestroyed) return it }
        return h.Hchat.hooks.api.core.WeChatApis.currentActivity()?.currentActivity()
            ?.takeIf { !it.isFinishing && !it.isDestroyed }
    }

    /**
     * 微信收到新消息时会局部更新会话（把该会话挪到最前），这会临时把优先会话挤下去。
     * 监听模块已有的会话变更事件，300ms 去抖后重新应用顺序。
     */
    private fun installConversationChangeDefender() {
        runCatching {
            val changes = h.Hchat.hooks.api.core.WeChatApis.conversationChanges() ?: return
            conversationSubscription = changes.subscribe {
                if (levels.isEmpty()) return@subscribe
                mainHandler.removeCallbacks(defenderTask)
                mainHandler.postDelayed(defenderTask, DEFENDER_DELAY_MS)
            }
        }.onFailure { logger("优先级：会话变更监听未安装，仅依赖分页刷新", it) }
    }

    @Synchronized
    fun install(): Boolean {
        if (installFinished) return hookedMethods.isNotEmpty()
        return runCatching {
            DexInstallScheduler.runDexKitTask(Runnable {
                cachedPageMethods().forEach(::hookPage)
            })
            val menuInstalled = installConversationMenu()
            installFinished = true
            logger(
                "优先级：首页分页入口 ${hookedMethods.size} 个、长按菜单 " +
                    "${if (menuInstalled) "已挂载" else "未命中"}，已设置 $entryCount 个会话",
                null
            )
            hookedMethods.isNotEmpty() || menuInstalled
        }.getOrElse {
            logger("优先级 Hook 安装失败", it)
            false
        }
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

    /** 首页分页方法：锚点与首页投影功能一致（`all flag is same, count:` / `message_fold_config2`）。 */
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

    /** 行对象里的会话实体：按“行类型里的 storage 对象字段”识别，不写混淆类名。 */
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

    /** 原生会话时间，用于同优先级之间按“最新消息时间倒序”。 */
    private fun timeOf(row: Any?): Long {
        val native = rowConversation(row) ?: return 0L
        return (KavaReflector.readField(native, "field_conversationTime") as? Number)?.toLong() ?: 0L
    }

    // ------------------------------------------------------------------ 排序

    fun reorder(pageResult: Any?, listField: Field) {
        if (levels.isEmpty()) return
        @Suppress("UNCHECKED_CAST")
        val list = KavaReflector.readField(listField, pageResult) as? MutableList<Any?> ?: return
        applyOrder(list)
    }

    /** 一次应用的结果：是否改动、补入了多少条。 */
    private data class ApplyResult(val changed: Boolean, val inserted: Int)

    /**
     * 分页回调与“保存后即时刷新”共用的排序/补全逻辑。
     *
     * 顺序由 [ChatPriorityPolicy.order] 决定：1~10 在前（数值越小越靠前），
     * 同级按原生消息时间倒序，未设置的会话保持原生顺序（因此微信原生置顶仍在它们最前）。
     */
    private fun applyOrder(list: MutableList<Any?>): ApplyResult? {
        if (list.isEmpty()) return null
        val levelsNow = levels
        if (levelsNow.isEmpty()) return null
        val inserted = insertMissingPriorities(list, levelsNow)
        val line = list.map { ChatPriorityPolicy.Row(usernameOf(it).orEmpty(), timeOf(it)) }
        val order = ChatPriorityPolicy.order(line, levelsNow, setTimes)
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
            val priorityCount = line.count { ChatPriorityPolicy.effectiveLevel(levelsNow[it.username]) > 0 }
            HLog.event(
                "[Hchat:ChatPriority] 已重排首页会话：本页 ${list.size} 条，优先级命中 $priorityCount 条，" +
                    "补入 $inserted 条（首次）"
            )
        }
        if (changed) logTopOrder(list, "重排后")
        return if (changed) ApplyResult(true, inserted) else null
    }

    /**
     * 把配置里存在、但当前列表没有的会话补进来（沉底/很久没消息的会话）。
     *
     * 查询结果在 [ChatPriorityRows] 里做了内存缓存，滑动或频繁刷新不会反复查库；
     * 任何一步失败只跳过该会话，绝不影响其它会话。
     */
    private fun insertMissingPriorities(
        list: MutableList<Any?>,
        levelsNow: Map<String, Int>
    ): Int {
        val template = list.firstOrNull() ?: return 0
        val entityClass = rows.entityClass(template)
        val present = list.asSequence().mapNotNull { usernameOf(it) }.toHashSet()
        var inserted = 0
        for (username in levelsNow.keys) {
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
            list.add(inserted, row)
            present += username
            inserted++
        }
        return inserted
    }

    private class PageReorderHooker(
        private val runtime: ChatPriorityRuntime,
        private val listField: Field
    ) : XposedInterface.Hooker {
        override fun intercept(chain: XposedInterface.Chain): Any? {
            // 分页数据源对象里带着 Context，顺手记住 Activity，供保存后的即时刷新使用。
            runCatching { runtime.captureActivity(chain.thisObject) }
            val result = chain.proceed()
            // 分页结果出来后立刻重排 + 补入沉底会话；失败只影响本功能。
            runCatching { runtime.reorder(result, listField) }
                .onFailure { runtime.logMenuFailure(it) }
            return result
        }
    }

    /**
     * 打印排完后的前几条，用来区分两种失败：
     * - 这里已经是优先会话在前 → 排序没问题，是界面没用这份列表；
     * - 这里顺序没变 → 排序/命中没生效（再看 usernameOf 是否为 null）。
     */
    private fun logTopOrder(list: List<Any?>, stage: String) {
        runCatching {
            val top = list.take(5).map { usernameOf(it) ?: "<null>" }
            HLog.event("[Hchat:ChatPriority] ${stage}顺序：${top.joinToString(" > ")}")
        }
    }

    private fun logMissingOnce(username: String) {
        if (!missingLogged.compareAndSet(false, true)) return
        logger("优先级：无法为 $username 构造会话行，本次跳过（其它会话不受影响）", null)
    }

    // ------------------------------------------------------------------ 刷新

    private fun refreshHomeImmediately(hint: android.app.Activity? = null) {
        refreshStages.clear()
        // 入口必打一条：否则“保存了但没刷新”只能靠猜。
        HLog.event("[Hchat:ChatPriority] 触发即时刷新：entries=${levels.size} hint=${hint?.javaClass?.simpleName}")
        attemptRefresh(hint, 0)
    }

    private fun attemptRefresh(hint: android.app.Activity?, attempt: Int) {
        // 整个尝试包在 runCatching 里：Activity 查询等前置步骤一旦抛异常，
        // 之前会静默消失在 SharedPreferences 回调里，看起来就是“保存了但没刷新”。
        runCatching { attemptRefreshInner(hint, attempt) }
            .onFailure { logger("优先级：即时刷新异常（attempt=$attempt）", it) }
    }

    private fun attemptRefreshInner(hint: android.app.Activity?, attempt: Int) {
        val activity = currentActivity(hint)
        if (activity == null) {
            if (attempt < MAX_REFRESH_ATTEMPTS - 1) {
                mainHandler.postDelayed({ attemptRefresh(hint, attempt + 1) }, REFRESH_RETRY_DELAY_MS)
            } else {
                refreshStageOnce("no-activity", "当前没有可用的 Activity")
            }
            return
        }
        mainHandler.post {
            HLog.event(
                "[Hchat:ChatPriority] 刷新执行：attempt=$attempt activity=${activity.javaClass.simpleName}"
            )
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
                if (attempt == 0) {
                    HLog.event(
                        "[Hchat:ChatPriority] 已定位首页列表：adapter=${adapter.javaClass.simpleName} 条数=${list.size}"
                    )
                }
                val before = list.size
                val result = applyOrder(list)
                if (result == null) {
                    refreshStageOnce(
                        "not-applicable",
                        "没有可应用的配置（levels=${levels.size}，列表=${list.size} 条）"
                    )
                    return@post
                }
                if (!result.changed) {
                    HLog.event("[Hchat:ChatPriority] 保存后检查完成：顺序已正确，无需调整（${list.size} 条）")
                    return@post
                }
                KavaReflector.invokeMethod(adapter, "notifyDataSetChanged")
                HLog.event(
                    "[Hchat:ChatPriority] 保存后已即时刷新首页列表：$before→${list.size} 条，" +
                        "补入 ${result.inserted} 条"
                )
            }.onFailure { logger("优先级：即时刷新首页失败", it) }
            if (shouldRetry && attempt < MAX_REFRESH_ATTEMPTS - 1) {
                mainHandler.postDelayed({ attemptRefresh(hint, attempt + 1) }, REFRESH_RETRY_DELAY_MS)
            } else if (shouldRetry) {
                refreshStageOnce("no-recycler", "重试 $MAX_REFRESH_ATTEMPTS 次仍未找到会话列表视图")
            }
        }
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

    private fun refreshStageOnce(stage: String, detail: String) {
        if (!refreshStages.add(stage)) return
        logger("优先级：即时刷新未执行($stage) $detail", null)
    }

    // ------------------------------------------------------------------ 长按菜单

    /**
     * 会话长按菜单：8.0.80 的原生入口是 `onCreateContextMenu(ContextMenu, View, ContextMenuInfo)`，
     * 选中项由同一声明类里的 `onMMMenuItemSelected(MenuItem, int)` 回调消费。
     */
    private fun installConversationMenu(): Boolean {
        val create = runCatching {
            h.Hchat.hooks.items.quickcontactedit.ConversationMenuLocator
                .menuCreateMethod(context, logger)
        }.getOrNull() ?: return false
        return runCatching {
            HookRegistry.get().hook(create, ConversationMenuCreateHooker(this))
        }.onFailure { logger("优先级：会话长按菜单挂载失败", it) }.isSuccess
    }

    private class ConversationMenuCreateHooker(private val owner: ChatPriorityRuntime) : XposedInterface.Hooker {
        override fun intercept(chain: XposedInterface.Chain): Any? {
            val result = chain.proceed()
            runCatching { owner.decorateConversationMenu(chain) }
                .onFailure { owner.logMenuFailure(it) }
            return result
        }
    }

    /** 在原生菜单上补一项“设置优先级 (当前: N)”，并挂上当前会话的点击回调。 */
    private fun decorateConversationMenu(chain: XposedInterface.Chain) {
        val menu = chain.args.getOrNull(0) as? android.view.ContextMenu ?: return
        val listener = chain.thisObject ?: return
        val talker = resolveSelectedTalker(listener) ?: return
        if (!installMenuClickHook(listener)) return
        val current = ChatPriorityPolicy.effectiveLevel(levels[talker])
        runCatching { menu.removeItem(MENU_ITEM_ID) }
        val groupId = runCatching { menu.getItem(0).groupId }.getOrDefault(0)
        val item = menu.add(groupId, MENU_ITEM_ID, menu.size(), ChatPriorityPolicy.menuTitle(current))
        menuTargets[item] = talker
        pendingMenuTalker = talker
        pendingMenuActivity = resolveActivity(listener)
        pendingMenuActivity?.let { captureActivity(it) }
        if (menuLogged.compareAndSet(false, true)) {
            HLog.event("[Hchat:ChatPriority] 会话长按菜单已加入「${item.title}」：$talker")
        }
    }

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

    private fun resolveActivity(listener: Any): android.app.Activity? {
        var current: Class<*>? = listener.javaClass
        while (current != null && current != Any::class.java) {
            for (field in KavaReflector.declaredFields(current)) {
                if (!android.app.Activity::class.java.isAssignableFrom(field.type)) continue
                (KavaReflector.readField(field, listener) as? android.app.Activity)?.let { return it }
            }
            current = current.superclass
        }
        return null
    }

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
            val talker = owner.menuTargets.remove(item) ?: owner.pendingMenuTalker ?: return chain.proceed()
            val activity = owner.pendingMenuActivity
                ?: (chain.args.firstNotNullOfOrNull { it as? android.app.Activity })
                ?: h.Hchat.hooks.api.core.WeChatApis.currentActivity()?.currentActivity()
            owner.pendingMenuTalker = null
            owner.pendingMenuActivity = null
            if (talker.isBlank() || activity == null) return chain.proceed()
            owner.showPrioritySheet(activity, talker)
            return null
        }
    }

    /** 打开底部滑出面板；保存后立即写配置、提示并刷新首页。 */
    private fun showPrioritySheet(activity: android.app.Activity, talker: String) {
        val displayName = runCatching {
            h.Hchat.hooks.api.core.WeChatApis.contacts()?.getDisplayName(talker)
        }.getOrNull()?.takeIf { it.isNotBlank() } ?: talker
        val current = ChatPriorityPolicy.effectiveLevel(levels[talker])
        ChatPrioritySheet.show(activity, displayName, current) { level ->
            saveLevel(activity, talker, level)
        }
    }

    private fun saveLevel(activity: android.app.Activity, talker: String, level: Int) {
        val result = store.setLevel(talker, level)
        reload()
        val message = when (result) {
            ChatPriorityStore.SetResult.MAX_REACHED -> "最多设置 30 个优先会话"
            ChatPriorityStore.SetResult.UNCHANGED -> ChatPriorityPolicy.savedToast(level)
            else -> ChatPriorityPolicy.savedToast(level)
        }
        runCatching {
            android.widget.Toast.makeText(activity, message, android.widget.Toast.LENGTH_SHORT).show()
        }
        HLog.event(
            "[Hchat:ChatPriority] 保存优先级：$talker level=$level result=$result total=$entryCount"
        )
        when (result) {
            ChatPriorityStore.SetResult.OK,
            ChatPriorityStore.SetResult.REMOVED,
            ChatPriorityStore.SetResult.UNCHANGED -> refreshHomeImmediately(activity)
            else -> Unit
        }
    }

    fun logMenuFailure(error: Throwable) {
        if (menuLogged.compareAndSet(false, true)) logger("优先级：会话菜单处理异常", error)
    }

    fun destroy() {
        hookedMethods.clear()
        menuTargets.clear()
        pendingMenuTalker = null
        pendingMenuActivity = null
        mainHandler.removeCallbacks(defenderTask)
        runCatching { conversationSubscription?.unsubscribe() }
        conversationSubscription = null
        listener?.let { store.stopObserving(it) }
        listener = null
        synchronized(listFields) { listFields.clear() }
    }

    private companion object {
        const val CACHE_PAGES = "chat_priority_pages_v1"
        const val CONVERSATION_PACKAGE = "com.tencent.mm.storage."
        /** 会话长按菜单项 ID（H C P R = Hchat Chat PRiority）。 */
        const val MENU_ITEM_ID = 0x48435052
        const val CONVERSATION_RECYCLER = "ConversationRecyclerView"
        const val RECYCLER_VIEW = "RecyclerView"
        const val MAX_REFRESH_ATTEMPTS = 3
        const val REFRESH_RETRY_DELAY_MS = 250L
        const val DEFENDER_DELAY_MS = 300L
    }
}
