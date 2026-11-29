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
            installFinished = true
            logger(
                "优先级：已挂载 ${hookedMethods.size} 个首页分页入口，开关 ${if (enabled()) "开" else "关"}，" +
                    "已设置 $entryCount 个会话",
                null
            )
            hookedMethods.isNotEmpty()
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
    }
}
