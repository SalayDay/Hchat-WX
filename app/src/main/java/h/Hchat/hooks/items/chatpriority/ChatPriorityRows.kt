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
 * 使用微信首页数据源原生 builder 构造会话行。
 *
 * 8.0.80 证据：分页 owner 是 `cp5/e` 的子类，`cp5/e.h(String)` 按 username 和
 * `FILTER_ARRAY_MAIN` 查真实会话，再调 `d(l4,z3)` 构建完整 `cp5/a0`（标题、摘要、时间、
 * 状态与联系人字段都在 builder 中生成）。禁止用其它行模板替换 conversation 字段：
 * `cp5/a0` 还缓存了预计算标题/摘要，克隆模板会把别人的展示字段带给新会话。
 *
 * 查询和构造结果按 username 做 60 秒缓存（包括负缓存），避免频繁刷新重复查库。
 */
internal class ChatPriorityRows(
    private val context: FeatureContext,
    private val logger: (String, Throwable?) -> Unit
) {
    private val prefs = DexMethodCache.prefs(context.hostContext(), CACHE_PREFS)
    private val shapes = ConcurrentHashMap<Class<*>, RowShape>()
    private val builders = ConcurrentHashMap<String, Builders>()
    private val rowCache = ConcurrentHashMap<String, CachedRow>()
    @Volatile private var storageAccess: StorageAccess? = null
    @Volatile private var diagnosticLogged = false

    private data class RowShape(
        val conversationField: Field,
        val entityClass: Class<*>,
        val usernameField: Field
    )

    private data class Builders(val queryRow: Method?, val buildRow: Method?)
    private data class CachedRow(val row: Any?, val checkedAt: Long)
    private data class CachedEntity(val value: Any?, val checkedAt: Long)
    private data class StorageAccess(val query: Method, val storage: Any)
    private data class Lookup(val available: Boolean, val entity: Any?)

    fun username(row: Any?): String? {
        if (row == null) return null
        val shape = shape(row.javaClass) ?: return null
        return KavaReflector.readField(shape.usernameField, KavaReflector.readField(shape.conversationField, row)) as? String
    }

    fun rowClass(row: Any?): Class<*>? = row?.javaClass?.takeIf { shape(it) != null }

    /** 空列表时从数据源的 `(String) -> Row` 原生 builder 返回类型识别行类。 */
    fun rowClassFromSource(owner: Any?): Class<*>? {
        if (owner == null) return null
        return findMethods(owner.javaClass).firstOrNull { method ->
            method.parameterTypes.contentEquals(arrayOf(String::class.java)) && shape(method.returnType) != null
        }?.returnType
    }

    fun conversationOf(row: Any?): Any? {
        if (row == null) return null
        return KavaReflector.readField(shape(row.javaClass)?.conversationField, row)
    }

    fun conversationTime(row: Any?): Long {
        val shape = row?.let { shape(it.javaClass) } ?: return 0L
        val conversation = KavaReflector.readField(shape.conversationField, row) ?: return 0L
        return (KavaReflector.readField(conversation, "field_conversationTime") as? Number)?.toLong() ?: 0L
    }

    /** 页面已有的真实 row 可替换之前缓存的虚拟/查询 row，避免旧预计算文本滞留。 */
    fun observeRealRows(rows: List<Any?>, prioritized: Set<String>) {
        val now = System.currentTimeMillis()
        rows.forEach { row ->
            val username = username(row) ?: return@forEach
            if (username in prioritized && row != null) rowCache[username] = CachedRow(row, now)
        }
    }

    /**
     * 先调首页数据源的 `h(username)`；有真实记录且通过首页过滤时，它会用同一 owner 的
     * `d(l4,null)` 构建完整行。若无记录，再构造最小 l4 并交给相同原生 builder；
     * 若有记录但首页 builder 因原生过滤返回 null，则不绕过其资格过滤。
     */
    fun buildRow(owner: Any?, rowClass: Class<*>?, username: String): Any? {
        if (owner == null || rowClass == null || username.isBlank()) return null
        val now = System.currentTimeMillis()
        rowCache[username]?.let { if (now - it.checkedAt <= CACHE_TTL_MS) return it.row }
        val shape = shape(rowClass) ?: return null
        val row = runCatching {
            val builder = builders(owner.javaClass, rowClass, shape.entityClass)
            val existing = builder.queryRow?.let { KavaReflector.invokeOrThrow(it, owner, username) }
            if (existing != null) return@runCatching existing

            // h() 为空可能是首页过滤，也可能是数据库无记录；仅后者允许进入虚拟实体兜底。
            val lookup = lookupConversation(shape.entityClass, username)
            if (!lookup.available || lookup.entity != null) return@runCatching null

            // 用户要求无消息/无记录会话也可排序：用同一数据源的原生 d() builder 补齐展示字段。
            val virtual = createVirtualConversation(shape, username) ?: return@runCatching null
            builder.buildRow?.let { KavaReflector.invokeOrThrow(it, owner, virtual, null) }
        }.onFailure { logOnce("原生会话行构造失败 ($username)", it) }.getOrNull()
        // 原生 builder 对“库里没有记录”的会话不会产出标题，界面就是一条空白行；
        // 用联系人显示名回填标题字段，保证优先会话至少能看出是谁。
        fillDisplayFields(row, username)
        rowCache[username] = CachedRow(row, now)
        return row
    }

    /** 行对象的标题字段：`cp5/a0` 里第一个 CharSequence 就是列表标题。 */
    private fun titleField(rowClass: Class<*>): Field? {
        var current: Class<*>? = rowClass
        while (current != null && current != Any::class.java) {
            KavaReflector.declaredFields(current).firstOrNull {
                !Modifier.isStatic(it.modifiers) && it.type == CharSequence::class.java
            }?.let { return it }
            current = current.superclass
        }
        return null
    }

    private fun fillDisplayFields(row: Any?, username: String) {
        if (row == null) return
        val field = titleField(row.javaClass) ?: return
        val current = KavaReflector.readField(field, row) as? CharSequence
        if (!current.isNullOrBlank()) return
        val displayName = runCatching {
            h.Hchat.hooks.api.core.WeChatApis.contacts()?.getDisplayName(username)
        }.getOrNull()?.takeIf { it.isNotBlank() } ?: username
        KavaReflector.writeField(field, row, displayName)
        logOnce("已为无记录会话回填标题（$displayName）", null)
    }

    fun clearConversationCache() {
        rowCache.clear()
    }

    private fun createVirtualConversation(shape: RowShape, username: String): Any? = runCatching {
        val constructor: Constructor<*> = KavaReflector.declaredConstructors(shape.entityClass)
            .firstOrNull { it.parameterTypes.isEmpty() } ?: return null
        val entity = KavaReflector.newInstance(constructor) ?: return null
        KavaReflector.writeField(shape.usernameField, entity, username)
        KavaReflector.findFieldRecursive(shape.entityClass, "field_conversationTime")
            ?.let { KavaReflector.writeField(it, entity, 0L) }
        entity
    }.onFailure { logOnce("虚拟会话实体构造失败 ($username)", it) }.getOrNull()

    private fun shape(rowClass: Class<*>): RowShape? {
        shapes[rowClass]?.let { return it }
        var conversationField: Field? = null
        var current: Class<*>? = rowClass
        while (current != null && current != Any::class.java) {
            conversationField = KavaReflector.declaredFields(current).firstOrNull {
                !Modifier.isStatic(it.modifiers) && it.type.name.startsWith(STORAGE_PACKAGE)
            }
            if (conversationField != null) break
            current = current.superclass
        }
        val field = conversationField ?: return null
        val usernameField = KavaReflector.findFieldRecursive(field.type, "field_username") ?: return null
        return RowShape(field, field.type, usernameField).also { shapes[rowClass] = it }
    }

    private fun builders(ownerClass: Class<*>, rowClass: Class<*>, entityClass: Class<*>): Builders {
        val key = "${ownerClass.name}|${rowClass.name}|${entityClass.name}"
        return builders.computeIfAbsent(key) {
            val methods = findMethods(ownerClass)
            val queryRow = methods.firstOrNull { method ->
                method.returnType == rowClass && method.parameterTypes.contentEquals(arrayOf(String::class.java))
            }
            val buildRow = methods.firstOrNull { method ->
                method.returnType == rowClass && method.parameterTypes.size == 2 &&
                    method.parameterTypes[0] == entityClass && !method.parameterTypes[1].isPrimitive
            }
            Builders(queryRow, buildRow)
        }
    }

    private fun findMethods(clazz: Class<*>): List<Method> {
        val result = ArrayList<Method>()
        var current: Class<*>? = clazz
        while (current != null && current != Any::class.java) {
            result += KavaReflector.declaredMethods(current).filterNot {
                Modifier.isStatic(it.modifiers) || Modifier.isAbstract(it.modifiers)
            }
            current = current.superclass
        }
        return result
    }

    /** 真实数据库查询只用于区分“首页过滤掉的既有会话”和“库里完全无记录”。 */
    private fun lookupConversation(entityClass: Class<*>, username: String): Lookup {
        val now = System.currentTimeMillis()
        nativeCache[username]?.let { cached ->
            if (now - cached.checkedAt <= CACHE_TTL_MS) return Lookup(true, cached.value)
        }
        val access = storageAccess(entityClass) ?: return Lookup(false, null)
        val value = runCatching {
            KavaReflector.invokeOrThrow(access.query, access.storage, username)
        }.onFailure { logOnce("ConversationStorage 查询失败 ($username)", it) }.getOrNull()
        nativeCache[username] = CachedEntity(value, now)
        return Lookup(true, value)
    }

    private val nativeCache = ConcurrentHashMap<String, CachedEntity>()

    private fun storageAccess(entityClass: Class<*>): StorageAccess? {
        storageAccess?.let { if (it.query.returnType == entityClass) return it }
        return synchronized(this) {
            storageAccess?.let { if (it.query.returnType == entityClass) return it }
            val runtimeKey = DexMethodCache.runtimeKey(context.hostContext(), context.hostClassLoader())
            val cached = DexMethodCache.load(
                prefs, runtimeKey, context.hostClassLoader(), CACHE_STORAGE_QUERY
            )?.takeIf { isConversationQuery(it, entityClass) }
            val query = cached ?: locateConversationQuery(entityClass) ?: return null
            if (cached == null) DexMethodCache.save(prefs, runtimeKey, CACHE_STORAGE_QUERY, query)
            val storage = storageInstance(query.declaringClass) ?: run {
                logOnce("ConversationStorage 实例未就绪", null)
                return null
            }
            StorageAccess(query, storage).also { storageAccess = it }
        }
    }

    private fun locateConversationQuery(entityClass: Class<*>): Method? = runCatching {
        context.dexKitBridge().findMethod(FindMethod().apply {
            matcher(MethodMatcher().apply { usingEqStrings(QUERY_ANCHOR) })
        }).mapNotNull { data ->
            runCatching { data.getMethodInstance(context.hostClassLoader()) }.getOrNull()
        }.firstOrNull { isConversationQuery(it, entityClass) }
    }.onFailure { logOnce("ConversationStorage 查询入口定位失败", it) }.getOrNull()

    private fun isConversationQuery(method: Method, entityClass: Class<*>): Boolean =
        !Modifier.isStatic(method.modifiers) && !Modifier.isAbstract(method.modifiers) &&
            !method.declaringClass.isInterface && method.parameterTypes.contentEquals(arrayOf(String::class.java)) &&
            method.returnType == entityClass

    private fun storageInstance(storageClass: Class<*>): Any? {
        KavaReflector.staticInstance(storageClass)?.let { return it }
        val holder = runCatching {
            context.dexKitBridge().findMethod(FindMethod().apply {
                matcher(MethodMatcher().apply { paramCount(0); returnType(storageClass.name) })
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

    private fun logOnce(message: String, error: Throwable?) {
        if (diagnosticLogged) return
        diagnosticLogged = true
        logger("优先级：$message", error)
    }

    private companion object {
        const val CACHE_PREFS = "Hchat_chat_priority_rows"
        const val CACHE_STORAGE_QUERY = "conversation_query_v1"
        const val QUERY_ANCHOR = "get null with username:"
        const val STORAGE_PACKAGE = "com.tencent.mm.storage."
        const val CACHE_TTL_MS = 60_000L
    }
}
