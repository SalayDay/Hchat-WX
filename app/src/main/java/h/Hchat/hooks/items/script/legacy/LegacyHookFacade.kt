package h.Hchat.hooks.items.script.legacy

import de.robv.android.xposed.XC_MethodHook
import h.Hchat.utils.HLog
import h.Hchat.utils.KavaReflector
import java.lang.reflect.Member
import java.util.concurrent.atomic.AtomicBoolean

/** Entry points for the script shims. The backend is only supplied by the injected host. */
object LegacyHookFacade {
    internal interface Backend {
        fun register(member: Member, pluginId: String, callback: XC_MethodHook): Long
        fun unregister(pluginId: String?, token: Long): Boolean
        fun unregister(pluginId: String, member: Member, callback: XC_MethodHook)
    }

    @Volatile internal var backend: Backend? = null
    private val pluginScope = ThreadLocal<String>()
    private val unavailableLogged = AtomicBoolean()

    private fun activeBackend(): Backend? = backend.also {
        if (it == null && unavailableLogged.compareAndSet(false, true)) {
            runCatching { android.util.Log.w("Hchat:ScriptLegacy", "未注入微信宿主，已跳过旧脚本 Hook") }
        }
    }

    internal inline fun <T> withPlugin(pluginId: String, block: () -> T): T {
        val previous = pluginScope.get()
        pluginScope.set(pluginId)
        return try {
            block()
        } finally {
            if (previous == null) pluginScope.remove() else pluginScope.set(previous)
        }
    }

    @JvmStatic
    fun log(message: String?, error: Throwable?) {
        runCatching { HLog.e("[Hchat:ScriptLegacy] ${message ?: error?.toString().orEmpty()}", error) }
    }

    @JvmStatic
    fun hookMethod(member: Member, callback: XC_MethodHook): XC_MethodHook.Unhook? {
        val host = activeBackend() ?: return null
        val owner = pluginScope.get() ?: return null
        val token = host.register(member, owner, callback)
        return XC_MethodHook.Unhook(member, callback) { host.unregister(owner, token) }
    }

    @JvmStatic
    fun unhookMethod(member: Member, callback: XC_MethodHook) {
        val host = activeBackend() ?: return
        val owner = pluginScope.get() ?: return
        host.unregister(owner, member, callback)
    }

    @JvmStatic
    fun findAndHookMethod(type: Class<*>, name: String, signature: Array<out Any?>): XC_MethodHook.Unhook? {
        if (activeBackend() == null || pluginScope.get() == null) return null
        val callback = signature.lastOrNull() as? XC_MethodHook
            ?: throw IllegalArgumentException("最后一个参数必须为 XC_MethodHook")
        val parameters = signature.dropLast(1).map { value ->
            when (value) {
                is Class<*> -> value
                is String -> resolveType(value, type.classLoader)
                else -> throw IllegalArgumentException("无效的参数类型: $value")
            }
        }
        val method = KavaReflector.findDeclaredMethod(type, name, *parameters.toTypedArray())
            ?: throw NoSuchMethodError("${type.name}#$name($parameters)")
        return hookMethod(method, callback)
    }

    @JvmStatic
    fun findAndHookMethod(
        className: String,
        loader: ClassLoader?,
        name: String,
        signature: Array<out Any?>
    ): XC_MethodHook.Unhook? {
        if (activeBackend() == null || pluginScope.get() == null) return null
        return findAndHookMethod(resolveType(className, loader), name, signature)
    }

    private fun resolveType(name: String, loader: ClassLoader?): Class<*> {
        return when (name) {
            "boolean" -> Boolean::class.javaPrimitiveType!!
            "byte" -> Byte::class.javaPrimitiveType!!
            "char" -> Char::class.javaPrimitiveType!!
            "double" -> Double::class.javaPrimitiveType!!
            "float" -> Float::class.javaPrimitiveType!!
            "int" -> Int::class.javaPrimitiveType!!
            "long" -> Long::class.javaPrimitiveType!!
            "short" -> Short::class.javaPrimitiveType!!
            else -> if (name.endsWith("[]")) {
                java.lang.reflect.Array.newInstance(resolveType(name.dropLast(2), loader), 0).javaClass
            } else {
                KavaReflector.loadClass(name, loader ?: LegacyHostProcessState.hostClassLoader())
                    ?: throw NoClassDefFoundError(name)
            }
        }
    }
}
