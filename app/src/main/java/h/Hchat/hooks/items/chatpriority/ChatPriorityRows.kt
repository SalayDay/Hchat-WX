package h.Hchat.hooks.items.chatpriority

import h.Hchat.dexkit.DexMethodCache
import h.Hchat.hooks.core.FeatureContext
import h.Hchat.utils.KavaReflector
import org.luckypray.dexkit.query.FindMethod
import org.luckypray.dexkit.query.matchers.MethodMatcher
import java.lang.reflect.Constructor
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.concurrent.ConcurrentHashMap

/**
 * 把「优先级配置里的用户名」变成首页列表能直接插入的行对象。
 *
 * 8.0.80 证据：
 * - `com.tencent.mm.storage.m4#p(String)` 是 ConversationStorage 按 username 查询
 *   （SQL `username=?`，查不到时打 `get null with username:` 并返回 null）；
 * - 存储实例由 `com.tencent.mm.plugin.messenger.foundation.h2#Hj()` 提供；
 * - 会话实体 `com.tencent.mm.storage.l4` 有无参构造，字段名 `field_username` 等是稳定的；
 * - 首页行对象由「分页类里的两参转换方法」生成（`(会话实体, 联系人) -> 行`）。
 *
 * 所有步骤都做了失败隔离：拿不到就返回 null，由调用方跳过该用户名，
 * 绝不让一个查不到的会话把首页拖崩。
 */
internal class ChatPriorityRows(
    private val context: FeatureContext,
    private val logger: (String, Throwable?) -> Unit
) {
    private val prefs = DexMethodCache.prefs(context.hostContext(), CACHE_PREFS)
    private val entityCache = ConcurrentHashMap<Class<*>, RowShape>()
    /** 按 username 的查询结果缓存（含“查不到”的负缓存），避免滑动/频繁刷新重复查库。 */
    private val conversationCache = ConcurrentHashMap<String, CacheEntry>()
    @Volatile private var storageAccess: StorageAccess? = null
    @Volatile private var storageLogged = false

    private data class CacheEntry(val entity: Any?, val at: Long)

    /** 行的结构：会话字段、联系人字段、以及生成行对象的转换方法。 */
    private data class RowShape(
        val conversationField: Field,
        val contactField: Field?,
        val conversion: Method?
    )

    private data class StorageAccess(val query: Method, val storage: Any)

    /**
     * 按 username 取原生会话实体；查不到返回 null。
     *
     * 结果按 username 做内存缓存（默认 60 秒）：一次滑动会多次重建同一页，
     * 没有缓存就会反复查库，直接把首页拖卡。负缓存（查不到）也一起缓存，
     * 避免反复为一个已删除的会话查库。
     */
    fun nativeConversation(row: Any?, username: String): Any? {
        val now = System.currentTimeMillis()
        conversationCache[username]?.let { cached ->
            if (now - cached.at <= CACHE_TTL_MS) return cached.entity
        }
        val shape = row?.let { shapeOf(it.javaClass, null) }
        val entityField = shape?.conversationField
        val access = storageAccess(entityField?.type) ?: return null
        val entity = runCatching {
            KavaReflector.invokeOrThrow(access.query, access.storage, username)
        }.onFailure { logOnce("查询会话失败 $username", it) }.getOrNull()
        conversationCache[username] = CacheEntry(entity, now)
        return entity
    }

    /** 配置变化时清掉缓存，保证新设置的会话能被重新查到。 */
    fun clearConversationCache() {
        conversationCache.clear()
    }

    /** 连数据库记录都没有时的兜底：新造一个只填 username 的空会话实体。 */
    fun virtualConversation(entityClass: Class<*>?, username: String): Any? {
        val clazz = entityClass ?: return null
        return runCatching {
            val constructor: Constructor<*> = KavaReflector.declaredConstructors(clazz)
                .firstOrNull { it.parameterTypes.isEmpty() } ?: return null
            val entity = KavaReflector.newInstance(constructor) ?: return null
            val field = KavaReflector.findFieldRecursive(clazz, "field_username") ?: return null
            KavaReflector.writeField(field, entity, username)
            // 会话时间置 0：让它在“按时间”的次级排序里也不会冒充新消息。
            KavaReflector.findFieldRecursive(clazz, "field_conversationTime")
                ?.let { KavaReflector.writeField(it, entity, 0L) }
            entity
        }.onFailure { logOnce("创建虚拟会话失败 $username", it) }.getOrNull()
    }

    /** 用原生行做模板，克隆出一条指向目标会话的行对象（字段整体复制，避免缺字段崩溃）。 */
    fun cloneRowFor(template: Any?, conversation: Any?, username: String): Any? {
        if (template == null || conversation == null) return null
        val shape = shapeOf(template.javaClass, null) ?: return null
        return runCatching {
            val rowClass = template.javaClass
            val empty = KavaReflector.declaredConstructors(rowClass)
                .firstOrNull { it.parameterTypes.isEmpty() }
                ?.let { KavaReflector.newInstance(it) }
            val row = empty ?: allocate(rowClass) ?: return null
            copyFields(template, row, rowClass)
            KavaReflector.writeField(shape.conversationField, row, conversation)
            // 联系人字段保持模板值：微信的行渲染会用会话实体里的 username 取头像与标题，
            // 这里不猜原生联系人类型，避免写入错误对象导致渲染崩溃。
            row
        }.onFailure { logOnce("克隆会话行失败 $username", it) }.getOrNull()
    }

    /** 行对象里会话实体的类型，用于“连会话记录都没有”时创建空实体。 */
    fun entityClass(row: Any?): Class<*>? = row?.let { shapeOf(it.javaClass, null)?.conversationField?.type }

    /** 行类 → 结构；缓存键按类，与版本无关（类本身已经属于当前 runtime）。 */
    private fun shapeOf(rowClass: Class<*>, conversion: Method?): RowShape? {
        entityCache[rowClass]?.let { if (conversion == null || it.conversion != null) return it }
        var conversation: Field? = null
        var contact: Field? = null
        var current: Class<*>? = rowClass
        while (current != null && current != Any::class.java) {
            for (field in KavaReflector.declaredFields(current)) {
                if (Modifier.isStatic(field.modifiers) || field.type.isPrimitive) continue
                if (conversation == null && field.type.name.startsWith(STORAGE_PACKAGE)) {
                    conversation = field
                    continue
                }
                if (conversation != null && contact == null && field.type.name.startsWith(STORAGE_PACKAGE)) {
                    contact = field
                }
            }
            current = current.superclass
        }
        val found = conversation ?: return null
        val shape = RowShape(found, contact, conversion ?: entityCache[rowClass]?.conversion)
        entityCache[rowClass] = shape
        return shape
    }

    /** 定位 ConversationStorage：查询方法 + 存储实例。 */
    private fun storageAccess(entityClass: Class<*>?): StorageAccess? {
        storageAccess?.let { if (entityClass == null || it.query.returnType == entityClass) return it }
        return synchronized(this) {
            storageAccess?.let { return it }
            val runtimeKey = DexMethodCache.runtimeKey(context.hostContext(), context.hostClassLoader())
            val cached = DexMethodCache.load(
                prefs, runtimeKey, context.hostClassLoader(), CACHE_STORAGE_QUERY
            )?.takeIf(::isConversationQuery)
            val query = cached ?: locateConversationQuery() ?: return null
            if (cached == null) {
                DexMethodCache.save(prefs, runtimeKey, CACHE_STORAGE_QUERY, query)
            }
            val storage = storageInstance(query.declaringClass) ?: run {
                logOnce("会话存储实例未就绪", null)
                return null
            }
            StorageAccess(query, storage).also { storageAccess = it }
        }
    }

    /**
     * 按 `get null with username:` 锚点定位“按用户名字符串查会话实体”的方法，
     * 再校验形状：实例方法、单 String 参数、返回 `com.tencent.mm.storage.*` 实体。
     */
    private fun locateConversationQuery(): Method? = runCatching {
        val loader = context.hostClassLoader()
        context.dexKitBridge().findMethod(FindMethod().apply {
            matcher(MethodMatcher().apply { usingEqStrings(QUERY_ANCHOR) })
        }).mapNotNull { data ->
            runCatching { data.getMethodInstance(loader) }.getOrNull()
        }.firstOrNull(::isConversationQuery)
    }.onFailure { logOnce("定位会话查询入口失败", it) }.getOrNull()

    private fun isConversationQuery(method: Method): Boolean {
        if (Modifier.isStatic(method.modifiers) || Modifier.isAbstract(method.modifiers)) return false
        if (method.declaringClass.isInterface) return false
        val types = method.parameterTypes
        return types.size == 1 && types[0] == String::class.java &&
            method.returnType.name.startsWith(STORAGE_PACKAGE)
    }

    /** 取持有该存储的实例：优先静态单例，其次插件服务容器。 */
    private fun storageInstance(storageClass: Class<*>): Any? {
        KavaReflector.staticInstance(storageClass)?.let { return it }
        val holder = runCatching {
            context.dexKitBridge().findMethod(FindMethod().apply {
                matcher(MethodMatcher().apply {
                    paramCount(0)
                    returnType(storageClass.name)
                })
            }).mapNotNull { data ->
                runCatching { data.getMethodInstance(context.hostClassLoader()) }.getOrNull()
            }.firstOrNull { it.declaringClass != storageClass }
        }.getOrNull() ?: return null
        val service = runCatching {
            h.Hchat.hooks.api.media.WeChatInternalServices.getService(
                context.dexFinder(), holder.declaringClass
            )
        }.getOrNull() ?: return null
        return runCatching { KavaReflector.invoke(holder, service) }.getOrNull()
    }

    private fun copyFields(source: Any, target: Any, rowClass: Class<*>) {
        var current: Class<*>? = rowClass
        while (current != null && current != Any::class.java) {
            for (field in KavaReflector.declaredFields(current)) {
                if (Modifier.isStatic(field.modifiers)) continue
                runCatching {
                    val value = KavaReflector.readField(field, source)
                    KavaReflector.writeField(field, target, value)
                }
            }
            current = current.superclass
        }
    }

    private fun allocate(clazz: Class<*>): Any? = runCatching {
        val unsafeClass = Class.forName("sun.misc.Unsafe")
        val instance = unsafeClass.getDeclaredField("theUnsafe").let { field ->
            field.isAccessible = true
            field.get(null)
        }
        unsafeClass.getMethod("allocateInstance", Class::class.java).invoke(instance, clazz)
    }.getOrNull()

    private fun logOnce(message: String, error: Throwable?) {
        if (storageLogged) return
        storageLogged = true
        logger("优先级：$message", error)
    }

    private companion object {
        const val CACHE_PREFS = "Hchat_chat_priority_rows"
        const val CACHE_STORAGE_QUERY = "conversation_query_v1"
        const val QUERY_ANCHOR = "get null with username:"
        const val STORAGE_PACKAGE = "com.tencent.mm.storage."
        /** 会话查询结果缓存时长：一分钟内滑动/刷新不再查库。 */
        const val CACHE_TTL_MS = 60_000L
    }
}
