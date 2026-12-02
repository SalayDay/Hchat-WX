package h.Hchat.hooks.items.script.legacy

import de.robv.android.xposed.XC_MethodHook
import h.Hchat.hooks.core.HookRegistry
import h.Hchat.hooks.core.HostRuntime
import h.Hchat.hooks.core.ModuleRuntime
import h.Hchat.hooks.items.script.ScriptHookRegistry
import io.github.libxposed.api.XposedInterface
import java.lang.reflect.Executable
import java.lang.reflect.Member
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean

/** One native interceptor per member, shared by all legacy script callbacks. */
internal object LegacyDispatchHooker : XposedInterface.Hooker, LegacyHookFacade.Backend {
    private class Registration(val token: Long, val owner: String, val callback: XC_MethodHook)
    private class MemberHooks(val handle: XposedInterface.HookHandle) {
        val callbacks = CopyOnWriteArrayList<Registration>()
    }

    private val lock = Any()
    private val members = ConcurrentHashMap<Member, MemberHooks>()
    private val tokens = HashMap<Long, Member>()
    private val throwableNotice = AtomicBoolean()

    @JvmStatic
    fun bindHost(runtime: HostRuntime) = synchronized(lock) {
        val packageName = runtime.packageName
        val process = runtime.processName
        if (!ModuleRuntime.isBound() || !packageName.startsWith("com.tencent.mm") ||
            (process.isNotEmpty() && process != packageName && !process.startsWith("$packageName:"))
        ) return@synchronized
        LegacyHostProcessState.bind(runtime.classLoader)
        LegacyHookFacade.backend = this
    }

    @JvmStatic
    fun clearHost() = synchronized(lock) {
        LegacyHookFacade.backend = null
        LegacyHostProcessState.clear()
        clearHooks()
    }

    override fun register(member: Member, pluginId: String, callback: XC_MethodHook): Long = synchronized(lock) {
        check(LegacyHookFacade.backend === this) { "旧脚本 Hook 只允许在已注入的微信宿主进程执行" }
        require(member is Executable) { "只能 Hook Method / Constructor：$member" }
        val hooks = members.getOrPut(member) { MemberHooks(HookRegistry.get().hook(member, this)) }
        hooks.callbacks.firstOrNull { it.owner == pluginId && it.callback === callback }?.let {
            return@synchronized it.token
        }
        val token = ScriptHookRegistry.allocateToken()
        hooks.callbacks.add(Registration(token, pluginId, callback))
        tokens[token] = member
        token
    }

    override fun unregister(pluginId: String?, token: Long): Boolean = synchronized(lock) {
        val member = tokens[token] ?: return@synchronized false
        val hooks = members[member] ?: return@synchronized false
        val entry = hooks.callbacks.firstOrNull { it.token == token } ?: return@synchronized false
        if (pluginId != null && pluginId != entry.owner) return@synchronized false
        remove(member, hooks, entry)
    }

    override fun unregister(pluginId: String, member: Member, callback: XC_MethodHook) {
        synchronized(lock) {
            val hooks = members[member] ?: return
            val entry = hooks.callbacks.firstOrNull { it.owner == pluginId && it.callback === callback } ?: return
            remove(member, hooks, entry)
        }
    }

    fun unregisterPlugin(pluginId: String) = synchronized(lock) {
        members.forEach { (member, hooks) ->
            hooks.callbacks.filter { it.owner == pluginId }.forEach { remove(member, hooks, it) }
        }
    }

    fun clearHooks() = synchronized(lock) {
        val previous = members.entries.map { it.key to it.value }
        members.clear()
        tokens.clear()
        previous.forEach { (member, hooks) -> unhook(member, hooks.handle) }
    }

    fun size(): Int = synchronized(lock) { tokens.size }

    private fun remove(member: Member, hooks: MemberHooks, entry: Registration): Boolean {
        tokens.remove(entry.token)
        hooks.callbacks.remove(entry)
        if (hooks.callbacks.isNotEmpty()) return true
        members.remove(member)
        return unhook(member, hooks.handle)
    }

    private fun unhook(member: Member, handle: XposedInterface.HookHandle): Boolean = runCatching {
        HookRegistry.get().unhook(handle)
    }.onFailure { LegacyHookFacade.log("旧 Hook 卸载失败: $member", it) }.isSuccess

    override fun intercept(chain: XposedInterface.Chain): Any? {
        val callbacks = members[chain.executable]?.callbacks?.toTypedArray() ?: return chain.proceed()
        if (callbacks.isEmpty()) return chain.proceed()
        val param = XC_MethodHook.MethodHookParam().apply {
            method = chain.executable
            thisObject = chain.thisObject
            args = chain.args.toTypedArray()
        }
        var called = 0
        for (entry in callbacks) {
            called++
            invoke(entry, param, before = true)
            if (param.hasResult()) break
        }
        if (!param.hasResult()) {
            try {
                val args = param.args
                param.seedResult(if (args == null) chain.proceed() else chain.proceed(args))
            } catch (failure: Throwable) {
                param.seedThrowable(failure)
            }
        }
        for (index in called - 1 downTo 0) invoke(callbacks[index], param, before = false)
        if (!param.hasResult()) param.getThrowable()?.let { throw it }
        return param.getResult()
    }

    private fun invoke(entry: Registration, param: XC_MethodHook.MethodHookParam, before: Boolean) {
        val result = param.getResult()
        val resultSet = param.hasResult()
        val throwable = param.getThrowable()
        val args = if (before) param.args?.clone() else null
        try {
            LegacyHookFacade.withPlugin(entry.owner) {
                if (before) entry.callback.beforeHookedMethod(param) else entry.callback.afterHookedMethod(param)
            }
        } catch (failure: Throwable) {
            if (before) param.args = args
            if (resultSet) param.setResult(result) else param.seedResult(result)
            LegacyHookFacade.log("旧 Hook 回调失败: plugin=${entry.owner} member=${param.method}", failure)
        } finally {
            if (param.getThrowable() !== throwable) {
                param.seedThrowable(throwable)
                if (throwableNotice.compareAndSet(false, true)) {
                    LegacyHookFacade.log("旧脚本 Hook 的 setThrowable 仅供兼容，API 102 保留宿主原始异常", null)
                }
            }
        }
    }
}
