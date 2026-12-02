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

    override fun settingsProviders(): List<h.Hchat.ui.FeatureSettingsProvider> = listOf(
        ChatPrioritySettingsProvider()
    )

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
    private val comparatorHooks = ConcurrentHashMap.newKeySet<Method>()
    private val listFields = WeakHashMap<Class<*>, Field>()
    @Volatile private var lastPageSource: java.lang.ref.WeakReference<Any>? = null
    @Volatile private var activeRowClass: Class<*>? = null
    @Volatile private var lastRefreshAt = 0L
    @Volatile private var lastRefreshEntries = -1
    /** 配置指纹：只有“优先级内容真的变了”才允许立刻再刷一次，重复触发源自动合并。 */
    @Volatile private var lastRefreshFingerprint = 0
    /** 首次重排前的原生顺序（wxid 序列），用于移除优先级后恢复宿主排序。 */
    @Volatile private var nativeOrder: List<String> = emptyList()
    /** 定位到的首页列表容器 + adapter；命中期间不再遍历视图树（burst 单次 25~36ms 的来源）。 */
    @Volatile private var cachedBinding: java.lang.ref.WeakReference<HomeRowsBinding>? = null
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
    private var conversationSubscription: h.Hchat.hooks.api.runtime.WeChatDatabaseListenerApi.Subscription? = null
    private var listener: SharedPreferences.OnSharedPreferenceChangeListener? = null

    /**
     * 会话变更的合并刷新任务。
     *
     * 触发条件是「静默期已满足」或「最早一个待刷新事件已经等满硬上限」，
     * 由 [scheduleDefenderBurst] 计算，不会被持续到达的新消息无限推迟。
     */
    private val defenderTask = Runnable { flushDefenderBurst() }

    /** 下一次合并刷新的预计触发时刻（elapsedRealtime，0 表示当前没有排队）。 */
    @Volatile private var defenderScheduledAt = 0L

    /** 本轮合并窗口里第一个待刷新事件的时刻；0 表示窗口尚未打开。 */
    @Volatile private var defenderPendingSince = 0L

    /** 上一次合并刷新（非配置保存）的时刻；用于最小刷新间隔。 */
    @Volatile private var lastBurstFlushAt = 0L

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
     * 监听 rconversation 的原始数据库写入事件，合并后重新应用顺序。
     *
     * 这里刻意**不走** `WeChatConversationChangeApi`：那条链路每来一次写库都会
     * `conversationApi.getConversation(username)` 同步查一次库，而优先级功能只需要
     * 「哪条会话被改了」。直接订阅数据库变更、从 ContentValues / whereArgs 里取
     * username，零查询、零对象构造（除了这个轻量事件本身）。
     */
    private fun installConversationChangeDefender() {
        runCatching {
            val database = h.Hchat.hooks.api.core.WeChatApis.databaseChanges() ?: return
            conversationSubscription = database.subscribe { change ->
                if (change == null) return@subscribe
                if (!"rconversation".equals(change.table, ignoreCase = true)) return@subscribe
                val levelsNow = levels
                if (levelsNow.isEmpty()) return@subscribe
                // 只有变更涉及“已设优先级”的会话时才重排：新消息会让所有会话都触发一次变更，
                // 无条件重排会在消息线程上反复扫描列表，直接拖慢收消息。
                val affected = runCatching { changedUsernames(change) }.getOrDefault(emptyList())
                if (affected.none { levelsNow.containsKey(it) }) return@subscribe
                scheduleDefenderBurst(android.os.SystemClock.elapsedRealtime())
            }
        }.onFailure { logger("优先级：会话变更监听未安装，仅依赖分页刷新", it) }
    }

    /**
     * 只从变更快照里取 username，不查库。
     *
     * UPDATE / DELETE 的 where 条件里通常带 username，INSERT 的值里有 username，
     * 两者都覆盖；取不到就返回空集合，交给“本次不影响优先级”处理。
     */
    private fun changedUsernames(change: h.Hchat.hooks.api.model.DatabaseChange): List<String> {
        val result = LinkedHashSet<String>(2)
        val values = change.values
        if (values != null) {
            val valueName = runCatching { values.getAsString("username") }.getOrNull()
            if (!valueName.isNullOrEmpty()) result.add(valueName)
        }
        val where = change.whereClause
        if (!where.isNullOrEmpty() && where.contains("username", ignoreCase = true)) {
            change.whereArgs?.forEach { arg -> if (!arg.isNullOrEmpty()) result.add(arg) }
        }
        return result.toList()
    }

    /**
     * 合并会话变更：静默期 [DEFENDER_QUIET_MS] 内不再来新事件就刷新，
     * 但最早那个事件最多等 [DEFENDER_MAX_WAIT_MS]，避免持续消息把刷新永久推迟。
     *
     * 只在「新的预计触发时刻早于已排队时刻」时才重排 Handler 队列，
     * 因此稳态下每个合并窗口只 post 一次。
     */
    private fun scheduleDefenderBurst(now: Long) {
        if (levels.isEmpty()) return
        synchronized(defenderTask) {
            if (defenderPendingSince == 0L) defenderPendingSince = now
            val due = chatPriorityBurstGate(
                due = chatPriorityBurstDueAt(
                    now = now,
                    pendingSince = defenderPendingSince,
                    quietMs = DEFENDER_QUIET_MS,
                    maxWaitMs = DEFENDER_MAX_WAIT_MS
                ),
                lastFlushAt = lastBurstFlushAt,
                minIntervalMs = DEFENDER_MIN_INTERVAL_MS
            )
            // 截止时刻单调不减：更晚才需要重排，把触发点往后推（尾沿去抖）。
            if (!chatPriorityBurstShouldReschedule(defenderScheduledAt, due)) return
            mainHandler.removeCallbacks(defenderTask)
            defenderScheduledAt = due
            mainHandler.postDelayed(defenderTask, (due - now).coerceAtLeast(0L))
        }
    }

    /** 合并窗口到期：清空窗口状态并执行一次刷新（不走配置保存的 500ms 去重）。 */
    private fun flushDefenderBurst() {
        val now = android.os.SystemClock.elapsedRealtime()
        synchronized(defenderTask) {
            defenderScheduledAt = 0L
            defenderPendingSince = 0L
        }
        if (levels.isEmpty()) return
        lastBurstFlushAt = now
        refreshHome(null, REASON_BURST, dedupe = false)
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

    private fun usernameOf(row: Any?): String? = rows.username(row)

    private fun timeOf(row: Any?): Long = rows.conversationTime(row)

    // ------------------------------------------------------------------ 排序

    fun reorder(dataSource: Any?, pageResult: Any?, listField: Field) {
        if (dataSource != null) lastPageSource = java.lang.ref.WeakReference(dataSource)
        @Suppress("UNCHECKED_CAST")
        val list = KavaReflector.readField(listField, pageResult) as? MutableList<Any?> ?: return
        val rowClass = list.firstNotNullOfOrNull { rows.rowClass(it) }
            ?: rows.rowClassFromSource(dataSource)
        rowClass?.let {
            activeRowClass = it
            installPriorityComparator(it)
        }
        if (rowClass != null) rows.observeRealRows(list, levels.keys)
        applyOrder(list, dataSource, rowClass)
    }

    /** 行比较器在微信每次 MvvmList 排序时执行，覆盖后层按 native flag 的重排。 */
    private fun installPriorityComparator(rowClass: Class<*>) {
        val compare = KavaReflector.findMethodRecursive(rowClass, "compareTo", Any::class.java)
            ?.takeIf { it.returnType == Integer.TYPE && it.parameterCount == 1 }
            ?: return
        if (!comparatorHooks.add(compare)) return
        runCatching {
            HookRegistry.get().hook(compare, PriorityCompareHooker(this))
        }.onFailure {
            comparatorHooks.remove(compare)
            logger("优先级：会话行比较器挂载失败 ${compare.toGenericString()}", it)
        }
    }

    private class PriorityCompareHooker(private val runtime: ChatPriorityRuntime) : XposedInterface.Hooker {
        override fun intercept(chain: XposedInterface.Chain): Any? {
            val left = chain.thisObject
            val right = chain.args.getOrNull(0)
            val levels = runtime.levels
            if (levels.isEmpty()) return chain.proceed()
            val leftName = runtime.usernameOf(left).orEmpty()
            val rightName = runtime.usernameOf(right).orEmpty()
            val leftLevel = ChatPriorityPolicy.effectiveLevel(levels[leftName])
            val rightLevel = ChatPriorityPolicy.effectiveLevel(levels[rightName])
            if (leftLevel == 0 && rightLevel == 0) return chain.proceed()
            // Comparable 升序：优先级数字小的排前，未设置永远排在所有优先项之后。
            if (leftLevel == 0) return 1
            if (rightLevel == 0) return -1
            if (leftLevel != rightLevel) return leftLevel.compareTo(rightLevel)
            val setTimeOrder = (runtime.setTimes[rightName] ?: 0L)
                .compareTo(runtime.setTimes[leftName] ?: 0L)
            if (setTimeOrder != 0) return setTimeOrder
            // 同档、同设置时间时退回微信原生比较（flag / 最新消息时间 / username）。
            return chain.proceed()
        }
    }

    /** 一次应用的结果：是否改动、补入了多少条。 */
    private data class ApplyResult(val changed: Boolean, val inserted: Int)

    /** 分页和即时刷新共用；最终 MvvmList 排序由 PriorityCompareHooker 再次保证。 */
    private fun applyOrder(
        list: MutableList<Any?>,
        dataSource: Any? = lastPageSource?.get(),
        rowClassHint: Class<*>? = activeRowClass,
        captureNative: Boolean = false
    ): ApplyResult? {
        val levelsNow = levels
        if (levelsNow.isEmpty()) return restoreNativeOrder(list)
        val rowClass = list.firstNotNullOfOrNull { rows.rowClass(it) } ?:
            rowClassHint ?: rows.rowClassFromSource(dataSource)
        if (rowClass == null) {
            if (list.isEmpty()) return null
            logMissingOnce("<首页行类型未定位>")
            return null
        }
        activeRowClass = rowClass
        installPriorityComparator(rowClass)
        if (list.isNotEmpty()) rows.observeRealRows(list, levelsNow.keys)
        val inserted = insertMissingPriorities(list, levelsNow, dataSource, rowClass)
        // 记录“我们动手之前”的原生顺序：分页 Hook 拿到的就是微信自己的顺序，
        // 移除优先级后靠它把列表恢复回去（后续新增的会话按现有相对位置追加）。
        // 只有“刚拿到微信原生分页结果”的那条路径才能刷新基线；
        // 即时刷新面对的是已经被我们改过顺序的同一份列表，不能覆盖基线。
        if (captureNative) {
            nativeOrder = list.asSequence().mapNotNull { usernameOf(it) }.toList()
        }
        val line = list.map { ChatPriorityPolicy.Row(usernameOf(it).orEmpty(), timeOf(it)) }
        val order = ChatPriorityPolicy.order(line, levelsNow, setTimes)
        val reordered = order.indices.any { order[it] != it }
        if (!reordered) return ApplyResult(changed = inserted > 0, inserted = inserted)
        val snapshot = list.toList()
        val changed = runCatching {
            list.clear()
            order.forEach { list.add(snapshot[it]) }
            true
        }.onFailure { logger("优先级：当前会话列表不可重排", it) }.getOrDefault(false)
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
     * 取消全部优先级后，把列表恢复成 [nativeOrder] 记录的原生顺序。
     *
     * 只调整**当前页已有**的行：不认识的 wxid（用户新收到消息产生的新会话）保持
     * 现有相对顺序并排在已知行之后，因此不会把新消息挤到错误位置。
     */
    private fun restoreNativeOrder(list: MutableList<Any?>): ApplyResult? {
        if (list.isEmpty()) return null
        val reference = nativeOrder
        if (reference.isEmpty()) return restoreByNativeTime(list)
        val ranks = HashMap<String, Int>(reference.size * 2)
        reference.forEachIndexed { index, name ->
            if (name.isNotEmpty()) ranks.putIfAbsent(name, index)
        }
        if (ranks.isEmpty()) return null
        val original = list.toList()
        val ordered = original.withIndex().sortedWith(
            compareBy(
                { ranks[usernameOf(it.value).orEmpty()] ?: Int.MAX_VALUE },
                { it.index }
            )
        ).map { it.index }
        if (ordered.indices.all { ordered[it] == it }) return ApplyResult(false, 0)
        val changed = runCatching {
            list.clear()
            ordered.forEach { list.add(original[it]) }
            true
        }.getOrDefault(false)
        return if (changed) ApplyResult(true, 0) else null
    }

    /**
     * 没有基线时的兜底：微信首页原生顺序就是 `conversationTime` 倒序。
     * 只重排**有时间的行**，取不到时间的行保持在末尾，避免打乱刚插入的新会话。
     */
    private fun restoreByNativeTime(list: MutableList<Any?>): ApplyResult? {
        val original = list.toList()
        val ordered = original.withIndex().sortedWith(
            compareByDescending<IndexedValue<Any?>> { timeOf(it.value) }.thenBy { it.index }
        ).map { it.index }
        if (ordered.indices.all { ordered[it] == it }) return ApplyResult(false, 0)
        val changed = runCatching {
            list.clear()
            ordered.forEach { list.add(original[it]) }
            true
        }.getOrDefault(false)
        return if (changed) ApplyResult(true, 0) else null
    }

    /** 缺页会话用首页数据源的原生 builder 构造完整行，绝不复制别人的标题/摘要。 */
    private fun insertMissingPriorities(
        list: MutableList<Any?>,
        levelsNow: Map<String, Int>,
        dataSource: Any?,
        rowClass: Class<*>
    ): Int {
        val present = list.asSequence().mapNotNull { usernameOf(it) }.toHashSet()
        var inserted = 0
        for (username in levelsNow.keys) {
            if (username in present) continue
            val row = rows.buildRow(dataSource, rowClass, username)
            if (row == null) {
                logMissingOnce(username)
                continue
            }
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
            runCatching { runtime.reorder(chain.thisObject, result, listField) }
                .onFailure { runtime.logMenuFailure(it) }
            return result
        }
    }

    /** 只记录排序位置，不把会话 wxid 写入日志；日志采集关闭时整段跳过，连分配都不做。 */
    private fun logTopOrder(list: List<Any?>, stage: String) {
        if (!HLog.isCaptureEnabled()) return
        val top = list.take(5).mapIndexedNotNull { index, row ->
            val level = ChatPriorityPolicy.effectiveLevel(levels[usernameOf(row)])
            if (level > 0) "${index + 1}:$level" else null
        }
        HLog.event("[Hchat:ChatPriority] ${stage}前五位置：${top.joinToString(",").ifEmpty { "无优先会话" }}")
    }

    private fun logMissingOnce(username: String) {
        if (!missingLogged.compareAndSet(false, true)) return
        logger("优先级：无法为 $username 构造会话行，本次跳过（其它会话不受影响）", null)
    }

    // ------------------------------------------------------------------ 刷新

    private data class HomeRowsBinding(
        val widget: android.view.View,
        val adapter: Any,
        val owner: Any,
        val field: Field,
        val list: MutableList<Any?>,
        val rebuildIndex: Method?
    )

    private data class RefreshAttemptResult(
        val retry: Boolean = false,
        val stage: String = "",
        val detail: String = "",
        val binding: HomeRowsBinding? = null,
        val apply: ApplyResult? = null,
        val beforeCount: Int = 0
    )

    /** 配置保存 / 长按面板改动：保持原有语义，立即刷新且带 500ms 重复调用去重。 */
    private fun refreshHomeImmediately(hint: android.app.Activity? = null) {
        refreshHome(hint, REASON_CONFIG, dedupe = true)
    }

    /**
     * 刷新首页顺序。
     *
     * @param reason 只用于日志区分「配置保存」与「消息合并」两条来源。
     * @param dedupe 配置保存会同时触发直接调用与偏好监听，需要去重；
     *               消息合并窗口已经由 [scheduleDefenderBurst] 限速，不能再被去重吞掉。
     */
    private fun refreshHome(hint: android.app.Activity?, reason: String, dedupe: Boolean) {
        refreshStages.clear()
        val now = android.os.SystemClock.elapsedRealtime()
        val fingerprint = levels.hashCode() * 31 + setTimes.hashCode()
        // 同一份配置在 500ms 内的重复触发（保存后直接调用 + 偏好监听各一次）合并成一次；
        // 配置内容变了（含“移除最后一条”→ levels 变空）指纹必变，一定放行。
        if (dedupe && fingerprint == lastRefreshFingerprint &&
            now - lastRefreshAt < REFRESH_DEDUPE_MS
        ) {
            return
        }
        lastRefreshAt = now
        lastRefreshEntries = levels.size
        lastRefreshFingerprint = fingerprint
        // 注意：levels 为空时也必须刷新一次——把之前被重排过的列表恢复成原生顺序，
        // 否则取消最后一个优先级后首页会停在被我们改过的顺序上。
        attemptRefresh(hint, 0)
    }

    private fun attemptRefresh(hint: android.app.Activity?, attempt: Int) {
        runCatching { currentActivity(hint) }
            .onFailure { logger("优先级：取首页 Activity 失败（attempt=$attempt）", it) }
            .onSuccess { activity ->
                if (activity == null) {
                    if (attempt < MAX_REFRESH_ATTEMPTS - 1) {
                        mainHandler.postDelayed({ attemptRefresh(hint, attempt + 1) }, REFRESH_RETRY_DELAY_MS)
                    } else refreshStageOnce("no-activity", "当前没有可用的 Activity")
                    return@onSuccess
                }
                val posted = mainHandler.post {
                    // 不在 Handler.post lambda 内使用 return@post；那会跳过重试和终态日志。
                    val outcome = runCatching { refreshOnMain(activity, attempt) }
                        .onFailure { logger("优先级：即时刷新首页失败（attempt=$attempt）", it) }
                        .getOrElse { RefreshAttemptResult() }
                    when {
                        outcome.retry && attempt < MAX_REFRESH_ATTEMPTS - 1 ->
                            mainHandler.postDelayed({ attemptRefresh(hint, attempt + 1) }, REFRESH_RETRY_DELAY_MS)
                        outcome.retry -> refreshStageOnce(outcome.stage, outcome.detail)
                        outcome.apply == null -> Unit
                        else -> logRefreshResult(outcome)
                    }
                }
                if (!posted) logger("优先级：主线程 Handler.post 失败（attempt=$attempt）", null)
            }
    }

    /** 单次尝试返回状态，由外层统一负责重试/失败日志。 */
    private fun refreshOnMain(activity: android.app.Activity, attempt: Int): RefreshAttemptResult {
        val binding = resolveHomeRows(activity)
            ?: return RefreshAttemptResult(
                retry = true,
                stage = "no-home-list",
                detail = "没有找到带首页会话行的 RecyclerView/ListView"
            )
        // 滚动/惯性滑动期间 notifyDataSetChanged 会直接掉帧：首轮先让一次，
        // 重试轮无论状态如何都继续执行，保证顺序最终一定被修正（不会饿死）。
        if (attempt == 0 && isHomeListScrolling(binding.widget)) {
            return RefreshAttemptResult(
                retry = true,
                stage = "home-scrolling",
                detail = "首页列表正在滚动或惯性滑动，延后一次"
            )
        }
        val source = lastPageSource?.get()
        val before = binding.list.size
        val applied = applyOrder(binding.list, source, activeRowClass)
            ?: return RefreshAttemptResult(
                binding = binding,
                apply = ApplyResult(changed = false, inserted = 0),
                beforeCount = binding.list.size
            )
        if (applied.changed) {
            binding.rebuildIndex?.let { rebuild ->
                KavaReflector.invokeOrThrow(rebuild, binding.owner, binding.list)
            }
            // Modern path: adapter.data 与 ConcurrentMvvmList.r 是同一份 ArrayList。
            // Legacy path: binding.rebuildIndex 已同步刷新 position↔username 映射表。
            KavaReflector.invokeMethod(binding.adapter, "notifyDataSetChanged")
        }
        return RefreshAttemptResult(binding = binding, apply = applied, beforeCount = before)
    }

    /**
     * 首页会话列表是否正在滚动（拖动或惯性滑动）。
     *
     * 只对 RecyclerView 分支判定；取不到状态时按“静止”处理，避免把功能卡死。
     * 每次只做一次已解析方法的调用，不做字段扫描。
     */
    private fun isHomeListScrolling(widget: android.view.View): Boolean {
        if (!DEFER_WHILE_SCROLLING) return false
        if (!widget.javaClass.name.contains(RECYCLER_VIEW)) return false
        val state = runCatching {
            KavaReflector.invokeMethod(widget, "getScrollState") as? Int
        }.getOrNull() ?: return false
        // 0 = SCROLL_STATE_IDLE，1 = DRAGGING，2 = SETTLING
        return state != 0
    }

    private fun logRefreshResult(result: RefreshAttemptResult) {
        val binding = result.binding ?: return
        val applied = result.apply ?: return
        if (!applied.changed) return
        HLog.event(
                "[Hchat:ChatPriority] 保存后已即时刷新首页列表：${result.beforeCount}→${binding.list.size} 条，" +
                    "补入=${applied.inserted}，入口=${binding.widget.javaClass.simpleName}，" +
                "adapter=${binding.adapter.javaClass.simpleName}"
        )
    }

    /**
     * 复用上次定位到的首页列表容器。
     *
     * burst 刷新每次重新遍历视图树要 25~36ms（日志里“候选=2”就是那次全树扫描）；
     * 这里在缓存仍有效（View 附着、adapter 未换）时直接返回，单次降到一次字段读取。
     */
    private fun resolveHomeRows(activity: android.app.Activity): HomeRowsBinding? {
        cachedBinding?.get()?.let { cached ->
            val attached = cached.widget.isAttachedToWindow && cached.widget.parent != null
            val sameAdapter = runCatching {
                KavaReflector.invokeMethod(cached.widget, "getAdapter") === cached.adapter
            }.getOrDefault(false)
            if (attached && sameAdapter) return cached
            cachedBinding = null
        }
        val found = findHomeRows(activity.window?.decorView) ?: return null
        cachedBinding = java.lang.ref.WeakReference(found)
        return found
    }

    /** 同时支持 8.0.80 的 RecyclerView 与 ConversationListView 两条首页分支。 */
    private fun findHomeRows(root: android.view.View?): HomeRowsBinding? {
        val queue = ArrayDeque<android.view.View>()
        val seenViews = java.util.Collections.newSetFromMap(
            java.util.IdentityHashMap<android.view.View, Boolean>()
        )
        root?.let { queue.addLast(it) }
        val candidates = ArrayList<HomeRowsBinding>()
        while (queue.isNotEmpty()) {
            val view = queue.removeFirst()
            if (!seenViews.add(view)) continue
            val isRecycler = view.javaClass.name.contains(RECYCLER_VIEW)
            val isListView = view is android.widget.ListView
            if (isRecycler || isListView) {
                val adapter = runCatching { KavaReflector.invokeMethod(view, "getAdapter") }.getOrNull()
                if (adapter != null) findRowsList(view, adapter)?.let { candidates += it }
            }
            if (view is android.view.ViewGroup) {
                for (index in 0 until view.childCount) queue.addLast(view.getChildAt(index))
            }
        }
        if (candidates.isEmpty()) return null
        // 会话行最多者才是首页列表；页面上还有分组条、横滑 tab 等其它 RecyclerView。
        val best = candidates.maxByOrNull { binding ->
            val rows = binding.list.count { rows.username(it) != null }
            val named = if (binding.widget.javaClass.name.contains("Conversation")) 1_000_000 else 0
            named + rows
        } ?: return null
        val bestRows = best.list.count { rows.username(it) != null }
        if (bestRows == 0) {
            refreshStageOnce(
                "empty-home-list",
                "候选列表都没有会话行（候选 ${candidates.size} 个，最大 ${best.list.size} 条）"
            )
            return null
        }
        if (refreshStages.add("home-list-found")) {
            HLog.event(
                "[Hchat:ChatPriority] 首页列表定位：${best.widget.javaClass.simpleName} " +
                    "adapter=${best.adapter.javaClass.simpleName} 会话行=$bestRows/${best.list.size} " +
                    "候选=${candidates.size}"
            )
        }
        return best
    }

    private data class ObjectNode(val value: Any, val depth: Int)

    /**
     * Recycler adapter 直接持有 WxRecyclerAdapter.data；legacy adapter 通过 a1.r→f.d 持有 List。
     * 以行对象确实含 l4 会话实体为判据，不凭“第一个 List 字段”猜。
     */
    private fun findRowsList(widget: android.view.View, adapter: Any): HomeRowsBinding? {
        val queue = ArrayDeque<ObjectNode>()
        val visited = java.util.Collections.newSetFromMap(
            java.util.IdentityHashMap<Any, Boolean>()
        )
        queue.addLast(ObjectNode(adapter, 0))
        var visitedCount = 0
        while (queue.isNotEmpty() && visitedCount < MAX_ADAPTER_GRAPH_NODES) {
            val node = queue.removeFirst()
            val value = node.value
            if (!visited.add(value)) continue
            visitedCount++
            var klass: Class<*>? = value.javaClass
            while (klass != null && klass != Any::class.java) {
                val fields = KavaReflector.declaredFields(klass)
                val hasLegacyIndexes = fields.any { android.util.SparseArray::class.java.isAssignableFrom(it.type) } &&
                    fields.any { java.util.Map::class.java.isAssignableFrom(it.type) }
                for (field in fields) {
                    if (Modifier.isStatic(field.modifiers) || field.type.isPrimitive) continue
                    val child = KavaReflector.readField(field, value) ?: continue
                    if (child is List<*>) {
                        @Suppress("UNCHECKED_CAST")
                        val rowsList = child as? MutableList<Any?> ?: continue
                        val hasRows = rowsList.any { rows.username(it) != null }
                        val emptyCanonicalList = rowsList.isEmpty() &&
                            (field.name == "data" || hasLegacyIndexes)
                        if (hasRows || emptyCanonicalList) {
                            val rebuild = if (hasLegacyIndexes) {
                                KavaReflector.declaredMethods(klass).firstOrNull { method ->
                                    method.returnType == Void.TYPE && method.parameterTypes.size == 1 &&
                                        List::class.java.isAssignableFrom(method.parameterTypes[0])
                                }
                            } else null
                            return HomeRowsBinding(widget, adapter, value, field, rowsList, rebuild)
                        }
                    } else if (node.depth < MAX_ADAPTER_GRAPH_DEPTH && shouldInspectAdapterObject(child)) {
                        queue.addLast(ObjectNode(child, node.depth + 1))
                    }
                }
                klass = klass.superclass
            }
        }
        return null
    }

    private fun shouldInspectAdapterObject(value: Any): Boolean {
        val name = value.javaClass.name
        if (name.startsWith("android.") || name.startsWith("androidx.") ||
            name.startsWith("java.") || name.startsWith("kotlin.") ||
            name.startsWith("com.tencent.mm.sdk.") || value is android.content.Context ||
            value is android.view.View || value is ClassLoader || value is Class<*>
        ) return false
        return true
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
        synchronized(defenderTask) {
            defenderScheduledAt = 0L
            defenderPendingSince = 0L
        }
        lastBurstFlushAt = 0L
        runCatching { conversationSubscription?.unsubscribe() }
        conversationSubscription = null
        listener?.let { store.stopObserving(it) }
        listener = null
        synchronized(listFields) { listFields.clear() }
        comparatorHooks.clear()
        lastPageSource = null
    }

    private companion object {
        const val CACHE_PAGES = "chat_priority_pages_v1"
        const val CONVERSATION_PACKAGE = "com.tencent.mm.storage."
        /** 会话长按菜单项 ID（H C P R = Hchat Chat PRiority）。 */
        const val MENU_ITEM_ID = 0x48435052
        const val RECYCLER_VIEW = "RecyclerView"
        const val MAX_ADAPTER_GRAPH_NODES = 128
        const val MAX_ADAPTER_GRAPH_DEPTH = 5
        const val MAX_REFRESH_ATTEMPTS = 3
        const val REFRESH_RETRY_DELAY_MS = 250L
        const val REFRESH_DEDUPE_MS = 500L

        /** 消息合并窗口：静默期。与旧的 300ms 去抖保持一致，避免改变手感。 */
        const val DEFENDER_QUIET_MS = 300L

        /**
         * 消息合并窗口的硬上限：持续收消息时最早的待刷新事件最多等这么久。
         * 900ms = 3 个静默期，既不会让顺序长时间错乱，也不会每 300ms 全量重排一次。
         */
        const val DEFENDER_MAX_WAIT_MS = 900L

        /**
         * 两次合并刷新的最小间隔。
         *
         * 单靠 300ms 去抖时，事件以 400ms 节奏到达仍会每 400ms 全量重排一次；
         * 加这道下限后最坏约每 700ms 一次，同时不会影响配置保存的立即刷新。
         */
        const val DEFENDER_MIN_INTERVAL_MS = 300L

        /** 首页列表滚动时延后一次刷新，避免在滑动中断 notifyDataSetChanged。 */
        const val DEFER_WHILE_SCROLLING = true

        const val REASON_CONFIG = "config"
        const val REASON_BURST = "burst"
    }
}
