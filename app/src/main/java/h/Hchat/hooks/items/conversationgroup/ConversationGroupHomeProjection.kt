package h.Hchat.hooks.items.conversationgroup

import android.database.Cursor
import android.os.Handler
import android.os.Looper
import io.github.libxposed.api.XposedInterface
import h.Hchat.dexkit.DexMethodCache
import h.Hchat.hooks.core.FeatureContext
import h.Hchat.hooks.core.HookRegistry
import h.Hchat.hooks.items.conversationtabs.ConversationTabFilter
import h.Hchat.utils.HLog
import h.Hchat.utils.KavaReflector
import org.luckypray.dexkit.query.FindClass
import org.luckypray.dexkit.query.FindMethod
import org.luckypray.dexkit.query.matchers.ClassMatcher
import org.luckypray.dexkit.query.matchers.MethodMatcher
import java.lang.reflect.Constructor
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.lang.reflect.Member
import java.lang.reflect.Modifier
import java.lang.ref.WeakReference
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/** Homepage-only projection. Never changes the official account's stored parent or message data. */
internal object ConversationGroupHomeProjection {
    private const val TAG = "[Hchat:ConversationGroupHome]"
    private const val CACHE = "homepage_projection_v2"
/** 只在前几页打印投影日志，避免首页滚动时反复拼字符串。 */
private const val SAMPLE_LOG_PAGES = 4
/** 日志里最多附带几条会话名。 */
private const val SAMPLE_LIMIT = 5
    private val lifecycleLock = Any()
    @Volatile private var lifecycleGeneration = 0L
    private data class Installation(val lifecycle: Long, val hooks: Long)
    private val installed = ConcurrentHashMap.newKeySet<Member>()
    private val legacyDepth = ThreadLocal<Int>()
    private val refreshers = Collections.synchronizedMap(WeakHashMap<Any, Refresh>())
    /**
     * 需要"等下次捕获到刷新入口再补一次刷新"的持有者 → 安装代次。
     *
     * 首页刷新入口（绑定通知 / 增量更新）不是随时都在调用：刚进页或标签刚切换时
     * `refreshers` 可能还是空的。只打一句日志就放弃的话，用户切分组后首页不会重查，
     * 必须等微信自己下次刷新才生效。所以这里把本次刷新登记为"待补"，
     * 等下一次捕获到入口时立刻重放。
     */
    private val deferredRefreshers = WeakHashMap<Any, Installation>()
    private var refreshOnNextCapture: Installation? = null
    private val main = Handler(Looper.getMainLooper())
    /**
     * 首页隐藏会话的基础来源，由聊天分组功能通过 [install] 注入。
     *
     * 这里只保存"基础"一份，其他功能（如密友）的隐藏集合走 [extraHidden]，
     * 互不覆盖：谁先安装都不会把别人的过滤规则顶掉。
     */
    @Volatile private var baseHidden: () -> Set<String> = { emptySet() }

    /** 其它功能注册的隐藏来源；元素是各自的 volatile 快照读取器，本身不做磁盘/反射。 */
    private val extraHidden = CopyOnWriteArrayList<() -> Set<String>>()

    @Volatile private var legacyStorage: WeakReference<Any>? = null
    @Volatile private var tabFilter: () -> ConversationTabFilter? = { null }
    private data class QueryScope(val installation: Installation, val filter: ConversationTabFilter?, var rootApplied: Boolean = false)
    private val queryScopes = ThreadLocal<ArrayDeque<QueryScope>>()
    private val tabRefreshPending = AtomicBoolean(false)
    private val probeLogged = AtomicBoolean(false)
    /** 诊断计数：只打印前几次，避免日志本身成为性能问题。 */
    private val rootLogs = AtomicInteger()
    private val pageLogs = AtomicInteger()
    private val refreshLogs = AtomicInteger()
    private var delayedTabRefresh: Runnable? = null

    fun setTabFilter(provider: () -> ConversationTabFilter?) = synchronized(lifecycleLock) { tabFilter = provider }

    /**
     * 追加一个隐藏会话来源，返回注销句柄。
     *
     * 与 [install] 的 `hidden` 参数是**叠加**关系而不是替换：聊天分组自己的过滤规则
     * 仍然生效，密友之类的功能只追加自己的集合。provider 必须返回**内存快照**
     * （例如从 volatile 字段读出的 Set），不能在里面查库或做反射——它会在首页
     * 每一行过滤时被调用。
     */
    fun addHiddenProvider(provider: () -> Set<String>): AutoCloseable {
        if (extraHidden.none { it === provider }) extraHidden.add(provider)
        return AutoCloseable { removeHiddenProvider(provider) }
    }

    fun removeHiddenProvider(provider: () -> Set<String>) {
        extraHidden.removeAll { it === provider }
        notifyHiddenChanged()
    }

    /**
     * 隐藏集合发生变化（解锁/上锁、名单增删）后调用：请求一次首页重查。
     *
     * 内部复用现有 [refresh] 的合并与"未捕获到刷新入口就延迟重放"逻辑，
     * 不会在消息线程或后台线程直接重排列表。
     */
    fun notifyHiddenChanged() {
        refresh()
    }

    /**
     * 当前生效的隐藏集合。
     *
     * 热路径上的三条快路径：没有额外来源时零分配；只有密友一家且基础集合为空时
     * 直接返回它的快照；其余情况才做一次合并（集合本身很小）。
     */
    private fun currentHidden(): Set<String> {
        val extras = extraHidden
        if (extras.isEmpty()) return baseHidden()
        if (extras.size == 1) {
            val only = extras[0]()
            val base = baseHidden()
            if (base.isEmpty()) return only
            if (only.isEmpty()) return base
            return LinkedHashSet<String>(base.size + only.size).apply {
                addAll(base)
                addAll(only)
            }
        }
        val merged = LinkedHashSet<String>()
        merged.addAll(baseHidden())
        for (provider in extras) merged.addAll(provider())
        return merged
    }


    /**
     * 微信所有 Storage 对象都用 {@code field_<name>} 暴露字段，这比 {@code convertTo()} 稳定得多。
     * 后者返回的 ContentValues 只包含部分列：一旦某个版本裁掉了 username / unReadCount，
     * 读到的就是 null，而 null 会被上层当成"不是群、不是公众号、没有未读"，
     * 于是全部会话都被归进"私聊"，其它分组自然一片空白。
     */
    private object MissingStorageField
    private val storageFields = ConcurrentHashMap<String, Any>()

    private fun storageField(clazz: Class<*>?, name: String): Field? {
        if (clazz == null) return null
        val key = clazz.name + "#" + name
        when (val cached = storageFields[key]) {
            is Field -> return cached
            MissingStorageField -> return null
            else -> {}
        }
        var current: Class<*>? = clazz
        var found: Field? = null
        while (current != null && current != Any::class.java) {
            found = KavaReflector.declaredFields(current).firstOrNull { it.name == name }
            if (found != null) break
            current = current.superclass
        }
        found?.let { KavaReflector.accessible(it) }
        // 键是"类名#字段名"，类集合由当前微信版本决定，实际只有几十个，
        // 不需要清空——原来 512 就 clear() 会在首页绑定时周期性触发反射风暴。
        // 保险起见设一个远高于实际规模的硬上限，超限只放弃缓存（下次重算），不清盘。
        if (storageFields.size < 2048) storageFields[key] = found ?: MissingStorageField
        return found
    }

    private fun readStorageString(receiver: Any?, name: String): String? {
        if (receiver == null) return null
        val field = storageField(receiver.javaClass, name) ?: return null
        return runCatching { KavaReflector.readField(field, receiver) as? String }.getOrNull()
    }

    /**
     * 热路径字段槽位缓存：避开 storageField() 每次拼的 "class#field" 串。
     *
     * 首页分页投影每行要读 unread / unreadMute / verifyFlag 三个 int，
     * 原来每个都走一遍字符串拼接 + 字典查找；现在按 Class 缓存三个 Field。
     */
    private const val SLOT_UNREAD = 0
    private const val SLOT_UNREAD_MUTE = 1
    private const val SLOT_VERIFY = 2
    private object MissingSlotField
    private val intSlots = ConcurrentHashMap<Class<*>, Array<Any>>()

    private fun intField(receiver: Any?, slot: Int): Field? {
        if (receiver == null) return null
        val clazz = receiver.javaClass
        val cached = intSlots[clazz]
        val holder = cached ?: arrayOf(
            storageField(clazz, "field_unReadCount") ?: MissingSlotField,
            storageField(clazz, "field_unReadMuteCount") ?: MissingSlotField,
            storageField(clazz, "field_verifyFlag") ?: MissingSlotField
        ).also { if (intSlots.size < 512) intSlots[clazz] = it }
        return holder[slot] as? Field
    }

    /** 读不到字段时按 0 处理，与旧行为 `?: 0` 一致。 */
    private fun readSlotInt(receiver: Any?, slot: Int): Int {
        val field = intField(receiver, slot) ?: return 0
        return runCatching { (KavaReflector.readField(field, receiver) as? Number)?.toInt() ?: 0 }
            .getOrDefault(0)
    }
    fun hasTabFilterInQuery(): Boolean = queryScopes.get()?.lastOrNull()
        ?.takeIf { isActive(it.installation) }?.filter?.active == true

    private fun installation(): Installation = synchronized(lifecycleLock) {
        Installation(lifecycleGeneration, HookRegistry.get().installationGeneration()).also {
            if (!isActive(it)) throw CancellationException("首页安装代次已失效")
        }
    }

    private fun isActive(installation: Installation): Boolean =
        lifecycleGeneration == installation.lifecycle && HookRegistry.get().isInstallationGenerationActive(installation.hooks)

    private fun markQueryFilterApplied() {
        queryScopes.get()?.lastOrNull()?.rootApplied = true
    }

    private fun enterQuery(installation: Installation) {
        val scopes = queryScopes.get() ?: ArrayDeque<QueryScope>().also(queryScopes::set)
        if (scopes.lastOrNull()?.installation?.let { it != installation } == true) {
            scopes.clear()
            legacyDepth.remove()
        }
        scopes.addLast(QueryScope(installation, if (scopes.isEmpty()) tabFilter() else scopes.last().filter))
    }

    private fun leaveQuery(installation: Installation) {
        val scopes = queryScopes.get() ?: return
        if (scopes.lastOrNull()?.installation != installation) return
        if (scopes.isNotEmpty()) scopes.removeLast()
        if (scopes.isEmpty()) queryScopes.remove()
    }

    /** Only constructors reached inside the native homepage query receive tab predicates. */
    fun installTabs(context: FeatureContext): Boolean = runCatching {
        val installation = installation()
        check(install(context)) { "首页共享入口尚未就绪" }
        val prefs = DexMethodCache.prefs(context.hostContext(), "Hchat_conversation_group_home_cache")
        val runtime = DexMethodCache.runtimeKey(context.hostContext(), context.hostClassLoader())
        val cacheKey = "homepage_tabs_select_constructor_v2"
        val expected = arrayOf(
            String::class.java,
            Array<String>::class.java,
            Long::class.javaPrimitiveType!!,
            Boolean::class.javaPrimitiveType!!,
            Boolean::class.javaPrimitiveType!!
        )
        val cached = DexMethodCache.loadConstructor(prefs, runtime, context.hostClassLoader(), cacheKey)
            ?.takeIf { it.parameterTypes.contentEquals(expected) }
        val constructors: List<Constructor<*>> = if (cached != null) {
            listOf(cached)
        } else {
            DexMethodCache.clear(prefs, runtime, cacheKey)
            val candidates = context.dexKitBridge().findClass(FindClass().apply {
                matcher(ClassMatcher().apply {
                    usingStrings(listOf("MicroMsg.Sql.SelectSql", "explainQueryPlanSql: "))
                })
            }).asSequence()
                .mapNotNull { KavaReflector.loadClass(it.name, context.hostClassLoader()) }
                .flatMap { KavaReflector.declaredConstructors(it).asSequence() }
                .filter { it.parameterTypes.contentEquals(expected) }
                .distinctBy { it.declaringClass.name }
                .toList()
            check(candidates.size == 1) { "原生分页 SQL 构造器候选数异常: ${candidates.size}" }
            DexMethodCache.saveConstructor(prefs, runtime, cacheKey, candidates.single())
            candidates
        }
        constructors.forEach { constructor -> hook(constructor, TabSelectConstructorHook(installation), installation) }
        true
    }.getOrElse { HLog.e("$TAG 安装标签查询失败", it); false }

    private data class Refresh(val method: Method, val argument: WeakReference<Any>? = null)

    fun install(context: FeatureContext, hidden: (() -> Set<String>)? = null): Boolean = runCatching {
        val installation = installation()
        synchronized(lifecycleLock) {
            if (!isActive(installation)) throw CancellationException("首页安装代次已失效")
            if (hidden != null) baseHidden = hidden
        }
        val prefs = DexMethodCache.prefs(context.hostContext(), "Hchat_conversation_group_home_cache")
        val runtime = DexMethodCache.runtimeKey(context.hostContext(), context.hostClassLoader())
        val rootsProbedKey = "$runtime:homepage_tabs_root_probed"
        var methods = DexMethodCache.loadList(prefs, runtime, context.hostClassLoader(), CACHE)
        fun isRoot(method: Method) =
            method.parameterTypes.isEmpty() && method.returnType == String::class.java
        fun cacheComplete(cached: List<Method>): Boolean {
            val legacy = cached.filter { it.parameterTypes.size == 2 && it.returnType.isArray }
            val modern = cached.filter { it.parameterTypes.size == 1 && !it.returnType.isPrimitive }
            val roots = cached.filter(::isRoot)
            val notices = cached.filter {
                it.parameterTypes.size == 3 && it.returnType == Void.TYPE
            }
            val updates = cached.filter(::isModernUpdate)
            return (legacy.isNotEmpty() || modern.isNotEmpty()) &&
                (legacy.isEmpty() || roots.isNotEmpty() && notices.size >= legacy.size) &&
                (modern.isEmpty() || modern.all { page ->
                    updates.any { it.declaringClass.isAssignableFrom(page.declaringClass) }
                }) &&
                // 父级条件方法可能确实不存在（候选不唯一时我们会主动放弃），
                // 因此必须单独记住"已经找过"，否则每次启动都要重跑一遍 DexKit。
                prefs.getBoolean(rootsProbedKey, false)
        }
        if (!cacheComplete(methods)) {
            fun find(vararg anchors: String): List<Method> = context.dexKitBridge().findMethod(FindMethod().apply {
                matcher(MethodMatcher().apply { usingStrings(anchors.toList()) })
            }).mapNotNull { runCatching { it.getMethodInstance(context.hostClassLoader()) }.getOrNull() }
                .filter { !Modifier.isAbstract(it.modifiers) && !Modifier.isStatic(it.modifiers) }
            val legacy = find("MicroMsg.ConversationWithCacheAdapter", "refreshChangedConversation searchArray")
                .filter { it.parameterTypes.size == 2 && it.returnType.isArray }
            val modern = find("all flag is same, count:", "message_fold_config2")
                .filter { it.parameterTypes.size == 1 && !it.returnType.isPrimitive }
            // 首页父级 WHERE 的构造方法。8.0.80 起旧版 ConversationWithCacheAdapter 入口已经消失，
            // 但这个方法仍在，且是现代分页路径唯一能拿到 SQL 谓词的位置。
            // 注意：混淆后类名会落到根包（例如 lt4/h），不能按 com.tencent.mm.storage.* 过滤 ——
            // 那会把唯一候选全部滤掉，导致标签过滤永远只能靠逐行隐藏（分页被掏空后就不再加载）。
            val roots = find("((parentRef is null)")
                .filter(::isRoot)
                .distinctBy { it.declaringClass.name + "#" + it.name }
                .let { candidates ->
                    if (candidates.size > 1) {
                        HLog.e("$TAG 首页父级条件候选不唯一(${candidates.size})，本次跳过 SQL 下推")
                        emptyList()
                    } else {
                        candidates
                    }
                }
            val notices = if (legacy.isEmpty()) emptyList() else find("unreadcheck onConversationStorageNotifyChange")
                .filter { method -> legacy.any { it.declaringClass == method.declaringClass } && method.parameterTypes.size == 3 }
            val updates = if (modern.isEmpty()) emptyList() else find("remove conv, parentRef:")
                .filter { method -> modern.any { it.declaringClass.isAssignableFrom(method.declaringClass) } && isModernUpdate(method) }
            check(legacy.isNotEmpty() || modern.isNotEmpty()) { "没有定位到原生首页数据入口" }
            check(legacy.isEmpty() || (roots.size == 1 && notices.size == legacy.size)) { "旧版首页刷新入口不完整" }
            check(modern.isEmpty() || updates.isNotEmpty()) { "新版首页刷新入口不完整" }
            methods = (legacy + modern + roots + notices + updates).distinct()
            DexMethodCache.saveList(prefs, runtime, CACHE, methods)
            prefs.edit().putBoolean(rootsProbedKey, true).apply()
            HLog.e("$TAG 首页入口 legacy=${legacy.size} modern=${modern.size} roots=${roots.size} updates=${updates.size}")
        }
        val legacy = methods.filter { it.returnType.isArray }
        val modern = methods.filter { it.parameterTypes.size == 1 && !it.returnType.isPrimitive }
        val updates = methods.filter(::isModernUpdate)
        legacy.forEach { changes ->
            val notice = methods.single { it.declaringClass == changes.declaringClass && it.returnType == Void.TYPE }
            // Preserve the specialized native cursor type; only extend its WHERE expression in this scope.
            val queries = KavaReflector.declaredMethods(changes.declaringClass).filter {
                it.parameterTypes.isEmpty() && Cursor::class.java.isAssignableFrom(it.returnType)
            }
            check(queries.isNotEmpty()) { "旧版首页 Cursor 查询缺失" }
            (queries + changes).forEach { method -> hook(method, LegacyQueryHook(installation, notice), installation) }
        }
        methods.filter(::isRoot).forEach { root ->
            hook(root, RootWhereHook(installation), installation)
        }
        modern.forEach { page ->
            fun conversions(strict: Boolean) = KavaReflector.declaredMethods(page.declaringClass).filter { method ->
                method.parameterTypes.size == 2 &&
                    method.parameterTypes.none { it.isPrimitive || it == String::class.java } &&
                    method.returnType != Void.TYPE && !method.returnType.isPrimitive &&
                    (!strict || method.parameterTypes.all { it.name.startsWith("com.tencent.mm.storage.") })
            }
            // 优先沿用"两个 storage 参数"这个最精确的特征；混淆后包名可能被抹平，
            // 此时退回到仅按形状匹配，避免整个首页投影安装失败。
            val conversion = (conversions(true).singleOrNull() ?: conversions(false).singleOrNull())
                ?: error("未定位到首页行转换方法")
            val rowType = conversion.returnType
            val conversation = KavaReflector.declaredFields(rowType).single {
                !Modifier.isStatic(it.modifiers) && it.type == conversion.parameterTypes[0]
            }
            val listField = KavaReflector.declaredFields(page.returnType).single {
                !Modifier.isStatic(it.modifiers) && List::class.java.isAssignableFrom(it.type)
            }
            val contact = KavaReflector.declaredFields(rowType).firstOrNull {
                !Modifier.isStatic(it.modifiers) && it.type == conversion.parameterTypes[1]
            }
            val visible = KavaReflector.declaredMethods(page.declaringClass).single {
                it.returnType == Boolean::class.javaPrimitiveType && it.parameterTypes.contentEquals(arrayOf(rowType))
            }
            val storageClass = conversion.parameterTypes[0]
            val convertTo = KavaReflector.declaredMethods(storageClass)
                .firstOrNull { it.name == "convertTo" && it.parameterTypes.isEmpty() }
                ?.let { KavaReflector.accessible(it) }

            /** 已经拿到 native 存储对象时直接用它，避免重复读 conversation 字段。 */
            fun usernameOf(native: Any?): String? {
                if (native == null) return null
                readStorageString(native, "field_username")?.takeIf { it.isNotEmpty() }?.let { return it }
                // 回退：convertTo 是 Storage 对象的公开序列化接口，但只导出部分列。
                val values = convertTo?.let { runCatching { KavaReflector.invoke(it, native) }.getOrNull() }
                    as? android.content.ContentValues
                return values?.getAsString("username")
            }

            fun username(row: Any?): String? =
                usernameOf(KavaReflector.readField(conversation, row))
            hook(page, ModernPageHook(installation, updates, listField, conversation, contact, ::usernameOf), installation)
            hook(visible, RowVisibilityHook(installation, conversation, contact, ::username, ::usernameOf), installation)
        }
        updates.forEach { update ->
            // 上游同步：增量更新之前先挂"绑定通知"回调，才能稳定拿到刷新入口。
            installModernBindingHook(update, installation)
            hook(update, ModernUpdateHook(installation, update), installation)
        }
        true
    }.getOrElse { HLog.e("$TAG 安装首页投影失败", it); false }

    /**
     * 上游同步（改写为 API 102 写法）。
     *
     * 原生增量更新会先在 `update.parameterTypes[0]` 类型上回调一次绑定通知，
     * 再走更新本身。只在 update 上挂后置回调时，刷新入口偶尔拿不到
     * （日志表现为「没有可用的刷新入口」）；把绑定通知也挂上就能稳定捕获。
     */
    private fun installModernBindingHook(update: Method, installation: Installation) {
        val types = update.parameterTypes
        if (types.size != 3 || types[0] == Integer.TYPE) return
        val bindings = KavaReflector.declaredMethods(update.declaringClass).filter {
            !Modifier.isStatic(it.modifiers) && !Modifier.isAbstract(it.modifiers) &&
                it.returnType == Void.TYPE && it.parameterTypes.contentEquals(arrayOf(types[0]))
        }
        val binding = bindings.singleOrNull() ?: run {
            HLog.e("$TAG 首页原生列表绑定通知候选数异常: ${bindings.size}")
            return
        }
        hook(binding, ModernBindingNoticeHook(installation, update, types[0]), installation)
    }

    private class ModernBindingNoticeHook(
        private val installation: Installation,
        private val update: Method,
        private val rowType: Class<*>
    ) : XposedInterface.Hooker {
        override fun intercept(chain: XposedInterface.Chain): Any? {
            val result = chain.proceed()
            runCatching {
                val argument = chain.args.firstOrNull()?.takeIf(rowType::isInstance) ?: return result
                captureRefresh(installation, chain.thisObject, Refresh(update, WeakReference(argument)))
            }
            return result
        }
    }

    private fun captureRefresh(installation: Installation, owner: Any?, refresh: Refresh): Boolean = synchronized(lifecycleLock) {
        if (!isActive(installation)) return false
        refreshers[owner] = refresh
        // 之前再等接口没拿到刷新入口：现在拿到了，立刻补一次刷新。
        val owner = owner ?: return false
        val retryReady = canInvokeRefresh(owner, refresh)
        val retry = retryReady &&
            (deferredRefreshers[owner] == installation || refreshOnNextCapture == installation)
        if (retryReady) deferredRefreshers.remove(owner, installation)
        if (retryReady && refreshOnNextCapture == installation) refreshOnNextCapture = null
        if (retry) refresh(installation)
        true
    }

    /** 检查当前捕获是否已有足够参数执行刷新，避免无效入口触发无限重试。 */
    private fun canInvokeRefresh(owner: Any, refresh: Refresh): Boolean {
        val types = refresh.method.parameterTypes
        return when {
            types.size == 2 -> true
            types[0] == Integer.TYPE -> legacyStorage?.get()?.let(types[1]::isInstance) == true
            else -> resolveModernRefreshArgument(owner, refresh) != null
        }
    }

    /** 登记"这次刷新还没入口，等下次捕获到再补"。 */
    private fun deferRefresh(installation: Installation, owner: Any) = synchronized(lifecycleLock) {
        if (isActive(installation)) deferredRefreshers[owner] = installation
    }

    private fun claimRefresh(installation: Installation, owner: Any): Boolean = synchronized(lifecycleLock) {
        if (!isActive(installation)) return@synchronized false
        deferredRefreshers.remove(owner)
        true
    }

    /**
     * 解析现代刷新入口需要的原生列表参数。
     *
     * 优先从持有者自身的字段里拿（这是原生真正使用的那份列表）；拿不到再退回捕获时
     * 记下的弱引用。都没有就返回 null，由调用方登记延迟重放。
     */
    private fun resolveModernRefreshArgument(owner: Any, refresh: Refresh): Any? {
        val expected = refresh.method.parameterTypes[0]
        var ownerHasField = false
        var nativeList: Any? = null
        var type: Class<*>? = owner.javaClass
        while (type != null) {
            KavaReflector.declaredFields(type).forEach { field ->
                if (!Modifier.isStatic(field.modifiers) && field.type == expected) {
                    ownerHasField = true
                    val value = KavaReflector.readField(field, owner) ?: return@forEach
                    check(nativeList == null || nativeList === value) { "首页对象存在多个不同的原生列表" }
                    nativeList = value
                }
            }
            type = type.superclass
        }
        // owner 可能声明了原生列表字段但当前字段值还没填充（例如容器刚创建时）。
        // 这种情况不能仅因为“字段存在”就放弃捕获时的参数：WeakReference 指向的正是
        // 微信刚传给 binding/update 的有效列表。优先用 owner 当前值，取不到或类型不符再退回捕获值。
        return nativeList?.takeIf(expected::isInstance)
            ?: refresh.argument?.get()?.takeIf(expected::isInstance)
    }

    private fun requestTabRefresh(installation: Installation): Unit = synchronized(lifecycleLock) {
        if (!isActive(installation) || !tabRefreshPending.compareAndSet(false, true)) return
        val task = object : Runnable {
            override fun run() {
                val needed = synchronized(lifecycleLock) {
                    if (delayedTabRefresh !== this || !isActive(installation)) return
                    delayedTabRefresh = null
                    tabRefreshPending.set(false)
                    tabFilter()?.active == true
                }
                if (needed) refresh(installation)
            }
        }
        delayedTabRefresh = task
        if (!main.postDelayed(task, 400L)) {
            delayedTabRefresh = null
            tabRefreshPending.set(false)
        }
    }

    private val refreshPending = AtomicBoolean(false)
    private var refreshTask: Runnable? = null

    fun refresh() {
        val installation = runCatching { installation() }.getOrNull() ?: return
        refresh(installation)
    }

    private fun refresh(installation: Installation): Unit = synchronized(lifecycleLock) {
        if (!isActive(installation) || !refreshPending.compareAndSet(false, true)) return
        val task = object : Runnable {
            override fun run() {
                val current = synchronized(lifecycleLock) {
                    if (refreshTask !== this || !isActive(installation)) return
                    refreshTask = null
                    refreshPending.set(false)
                    synchronized(refreshers) { refreshers.entries.map { it.key to it.value } }.also {
                        // 一个入口都没有：等下次捕获到再补，别再"打条日志就算了"。
                        if (it.isEmpty()) refreshOnNextCapture = installation
                    }
                }
                current.forEach { (owner, refresh) ->
                    if (!isActive(installation)) return
                    runCatching {
                        val types = refresh.method.parameterTypes
                        val arguments = when {
                            types.size == 2 -> arrayOf<Any>(5, "")
                            types[0] == Integer.TYPE -> {
                                val storage = legacyStorage?.get()?.takeIf(types[1]::isInstance)
                                if (storage == null) {
                                    deferRefresh(installation, owner)
                                    return@runCatching
                                }
                                arrayOf(5, storage, "")
                            }
                            else -> {
                                val argument = resolveModernRefreshArgument(owner, refresh)
                                if (argument == null) {
                                    deferRefresh(installation, owner)
                                    return@runCatching
                                }
                                arrayOf(argument, 5, "")
                            }
                        }
                        if (!claimRefresh(installation, owner)) return@runCatching
                        KavaReflector.invokeOrThrow(refresh.method, owner, *arguments)
                    }.onFailure { HLog.e("$TAG 刷新首页投影失败", it) }
                }
                if (current.isEmpty() && refreshLogs.incrementAndGet() <= 2) {
                    HLog.e("$TAG 暂未捕获到刷新入口，已登记延迟重放（下次原生刷新时立即生效）")
                }
            }
        }
        refreshTask = task
        if (!main.post(task)) {
            refreshTask = null
            refreshPending.set(false)
        }
    }

    fun resetAfterUnhookAll() = synchronized(lifecycleLock) {
        lifecycleGeneration++
        installed.clear()
        refreshers.clear()
        deferredRefreshers.clear()
        refreshOnNextCapture = null
        legacyStorage = null
        baseHidden = { emptySet() }
        extraHidden.clear()
        tabFilter = { null }
        refreshTask?.let(main::removeCallbacks)
        delayedTabRefresh?.let(main::removeCallbacks)
        refreshTask = null
        delayedTabRefresh = null
        refreshPending.set(false)
        tabRefreshPending.set(false)
        legacyDepth.remove()
        queryScopes.remove()
    }

    private fun isModernUpdate(method: Method): Boolean {
        val types = method.parameterTypes
        return method.returnType == Void.TYPE && types.size in 2..3 &&
            types[types.size - 2] == Integer.TYPE && types.last() == String::class.java
    }

    private fun hook(method: Member, callback: XposedInterface.Hooker, installation: Installation): Unit = synchronized(lifecycleLock) {
        if (!isActive(installation)) throw CancellationException("首页安装代次已失效")
        if (!installed.add(method)) return
        try { HookRegistry.get().withInstallationGeneration(installation.hooks) { HookRegistry.get().hook(method, callback) } }
        catch (error: Throwable) { installed.remove(method); throw error }
    }

    private class TabSelectConstructorHook(private val installation: Installation) : XposedInterface.Hooker {
        override fun intercept(chain: XposedInterface.Chain): Any? {
            if (!isActive(installation)) return chain.proceed()
            val scope = queryScopes.get()?.lastOrNull() ?: return chain.proceed()
            if (scope.installation != installation) return chain.proceed()
            val filter = scope.filter ?: return chain.proceed()
            if (!filter.active || scope.rootApplied) return chain.proceed()
            val original = chain.args.firstOrNull() as? String ?: return chain.proceed()
            val args = chain.args.toTypedArray()
            args[0] = filter.query(original)
            return chain.proceed(args)
        }
    }

    private class LegacyQueryHook(private val installation: Installation, private val notice: Method) : XposedInterface.Hooker {
        override fun intercept(chain: XposedInterface.Chain): Any? {
            if (!captureRefresh(installation, chain.thisObject, Refresh(notice))) return chain.proceed()
            enterQuery(installation)
            val previousDepth = legacyDepth.get() ?: 0
            legacyDepth.set(previousDepth + 1)
            try {
                return chain.proceed()
            } finally {
                if (queryScopes.get()?.lastOrNull()?.installation == installation) {
                    if (previousDepth == 0) legacyDepth.remove() else legacyDepth.set(previousDepth)
                    leaveQuery(installation)
                }
            }
        }
    }

    private class RootWhereHook(private val installation: Installation) : XposedInterface.Hooker {
        override fun intercept(chain: XposedInterface.Chain): Any? {
            var outcome = chain.proceed()

            if (!isActive(installation)) return outcome
            val original = outcome as? String ?: return outcome
            synchronized(lifecycleLock) {
                if (!isActive(installation)) return outcome
                legacyStorage = WeakReference(chain.thisObject)
            }
            // 这里**不能**再要求处于 queryScopes 作用域内。
            // 8.0.80 的首页查询并不保证在分页方法内部拼 SQL：实测根条件方法常在
            // 作用域外被调用，于是旧逻辑每次都直接 return，谓词永远进不了 SQL，
            // 标签过滤就只剩下"逐行隐藏"，公众号这类需要"主动保留"的分组必然空白。
            val filter = tabFilter()
            val hidden = currentHidden()
            if (filter?.active == true) {
                val rewritten = filter.rootWhere(original)
                outcome = rewritten
                markQueryFilterApplied()
                if (rootLogs.incrementAndGet() <= 3) {
                    HLog.e("$TAG 根条件已下推 tab=${filter.tab.kind} " +
                        "before=${original.take(140)} after=${rewritten.take(300)}")
                }
            } else if (hidden.isNotEmpty()) {
                outcome = ConversationGroupHomeVisibility.rootWhere(original, hidden)
                markQueryFilterApplied()
            }
            return outcome
        }
    }

    private class ModernPageHook(private val installation: Installation, private val updates: List<Method>, private val listField: Field, private val conversation: Field, private val contact: Field?, private val usernameOf: (Any?) -> String?) : XposedInterface.Hooker {
        override fun intercept(chain: XposedInterface.Chain): Any? {

            val entered = isActive(installation)
            if (entered) enterQuery(installation)
            try {
                val outcome = chain.proceed()
                if (!isActive(installation)) return outcome

                updates.firstOrNull { it.declaringClass.isInstance(chain.thisObject) }
                    ?.let { captureRefresh(installation, chain.thisObject, Refresh(it)) }
                // SQL 下推只是"尽力而为"：它能保证分页被填满，但一旦谓词没进 SQL，
                // 就只剩逐行隐藏，公众号这类需要"主动保留"的分组会整片空白。
                // 因此这里对分页结果再做一次投影，作为最终保底。
                val filter = tabFilter()
                val active = filter?.active == true
                val hidden = currentHidden()
                if (!active && hidden.isEmpty()) return outcome
                runCatching {
                    val result = outcome ?: return outcome
                    val rows = KavaReflector.readField(listField, result) as? List<*> ?: return outcome
                    if (rows.isEmpty()) return outcome
                    val logPage = pageLogs.incrementAndGet() <= SAMPLE_LOG_PAGES
                    // 这里是微信首页的绑定路径，逐行反射本身就是免费不了的开销。
                    // 与旧实现相比：
                    // 1) native 存储对象只读一次并直接交给 usernameOf，不再重复读 conversation；
                    // 2) unread / unreadMute / verifyFlag 走 Class 槽位缓存，不再每行拼字符串；
                    // 3) 样本 StringBuilder 只在前 SAMPLE_LOG_PAGES 页才分配。
                    val keep = ArrayList<Any?>(rows.size)
                    val sample = if (logPage) StringBuilder() else null
                    for (index in 0 until rows.size) {
                        val row = rows[index]
                        val native = KavaReflector.readField(conversation, row)
                        val name = usernameOf(native)
                        if (sample != null && index < SAMPLE_LIMIT) {
                            if (sample.isNotEmpty()) sample.append(',')
                            sample.append(name ?: "?")
                        }
                        // 读不到会话名时保留：宁可多显示一行，也不要把整页误判成某一类。
                        if (name.isNullOrEmpty()) {
                            keep += row
                            continue
                        }
                        if (name in hidden) continue
                        if (!active) {
                            keep += row
                            continue
                        }
                        // active 由 filter 推导，走到这里 filter 必然非空（K2 已智能转换）。
                        val current = filter
                        val verify = contact?.let { KavaReflector.readField(it, row) }
                        if (current.accepts(
                                name,
                                readSlotInt(native, SLOT_UNREAD),
                                readSlotInt(native, SLOT_UNREAD_MUTE),
                                readSlotInt(verify, SLOT_VERIFY)
                            )
                        ) {
                            keep += row
                        }
                    }
                    if (logPage) {
                        HLog.e("$TAG 分页投影 tab=${filter?.tab?.kind} rows=${rows.size} keep=${keep.size} " +
                            "sample=${sample?.toString().orEmpty()}")
                    }
                    if (keep.size != rows.size) {
                        if (rows is MutableList<*>) {
                            @Suppress("UNCHECKED_CAST")
                            val mutable = rows as MutableList<Any?>
                            mutable.clear()
                            mutable.addAll(keep)
                        } else {
                            check(KavaReflector.writeField(listField, result, ArrayList(keep)))
                        }
                    }
                    // Keep native hasMore and next flag unchanged, including completely hidden pages.
                }.onFailure { HLog.e("$TAG 过滤首页分页失败", it) }
                return outcome
            } finally {
                if (entered) leaveQuery(installation)
            }
        }
    }

    private class RowVisibilityHook(private val installation: Installation, private val conversation: Field, private val contact: Field?, private val username: (Any?) -> String?, private val usernameOf: (Any?) -> String?) : XposedInterface.Hooker {
        override fun intercept(chain: XposedInterface.Chain): Any? {
            var outcome = chain.proceed()
            val args = chain.args
            if (!isActive(installation)) return outcome
            if (outcome != true) return outcome
            val filter = tabFilter()
            if (filter?.active == true) {
                val row = args.firstOrNull()
                val native = KavaReflector.readField(conversation, row)
                val nativeContact = contact?.let { KavaReflector.readField(it, row) }
                val name = usernameOf(native)
                if (name.isNullOrEmpty()) {
                    // 拿不到会话名时不要隐藏：否则会被当成"不是群、不是公众号"，
                    // 整页都被归进私聊，其他分组就永远空白。
                    if (probeLogged.compareAndSet(false, true)) {
                        HLog.e("$TAG 首页行缺少 username(${row?.javaClass?.name})，本行不参与标签过滤")
                    }
                    return outcome
                }
                val unread = readSlotInt(native, SLOT_UNREAD)
                val muted = readSlotInt(native, SLOT_UNREAD_MUTE)
                val verify = readSlotInt(nativeContact, SLOT_VERIFY)
                if (probeLogged.compareAndSet(false, true)) {
                    HLog.e("$TAG 标签判定样本 user=$name unread=$unread muted=$muted verify=$verify tab=${filter.tab.kind}")
                }
                outcome = filter.accepts(name, unread, muted, verify)
                return outcome
            }
            val hidden = currentHidden()
            if (hidden.isNotEmpty() && username(args.firstOrNull()) in hidden) outcome = false
            return outcome
        }
    }

    private class ModernUpdateHook(private val installation: Installation, private val update: Method) : XposedInterface.Hooker {
        override fun intercept(chain: XposedInterface.Chain): Any? {
            val args = chain.args
            run {
                val argument = args.getOrNull(0)
                captureRefresh(installation, chain.thisObject, Refresh(
                    update,
                    if (update.parameterTypes.size == 3 && argument != null) {
                        WeakReference(argument)
                    } else null
                ))
            }
            val outcome = chain.proceed()
            if (!isActive(installation)) return outcome
            if (tabFilter()?.active != true) return outcome
            // Native incremental updates may reject folded children before the visibility test.
            // Reload at most once per burst; never recursively refresh our own type-5 reset.
            val type = args.getOrNull(update.parameterTypes.size - 2) as? Int
            if (type == 5) return outcome
            requestTabRefresh(installation)
            return outcome
        }
    }
}
