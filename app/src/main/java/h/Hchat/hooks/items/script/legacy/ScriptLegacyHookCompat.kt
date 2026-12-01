package h.Hchat.hooks.items.script.legacy

import de.robv.android.xposed.XC_MethodHook
import h.Hchat.hooks.core.HookRegistry
import h.Hchat.hooks.items.script.ScriptHookRegistry
import h.Hchat.utils.HLog
import io.github.libxposed.api.XposedInterface
import java.lang.reflect.Executable
import java.lang.reflect.Member
import java.util.function.Consumer
import java.util.function.Function
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 旧脚本插件的 Hook API 兼容层（**仅供脚本插件**，模块自身不使用）。
 *
 * 模块已迁移到 LibXposed API 102，模块代码一律走 `HookRegistry.hook(member, Interceptor)`。
 * 但历史插件脚本里普遍写的是 `hookBefore` / `hookAfter` / `hookReplace` 加
 * `XC_MethodHook.MethodHookParam`，这些名字在迁移时被移除，插件会在加载阶段直接报
 * `Attempt to resolve method: hookAfter() on undefined variable or class name`。
 *
 * 这里把旧三件套重新翻译到 API 102 的拦截链上：
 *
 * - `hookBefore`：先执行脚本回调，脚本调用过 `setResult` 就不再执行原方法（短路）；
 * - `hookAfter`：先执行原方法拿到返回值，再执行脚本回调，脚本 `setResult` 可覆盖返回值；
 * - `hookReplace`：只执行脚本回调，用它的返回值替换原方法（不 proceed）。
 *
 * 明确的能力差异：
 * - API 102 不允许主动注入新异常，`param.setThrowable(...)` 只记录并提示一次，不生效；
 * - 脚本回调抛异常时按 PROTECTIVE 语义放行原方法，不让插件异常打断宿主。
 */
internal object ScriptLegacyHookCompat {
    private const val TAG = "[Hchat:Script]"
    private val throwableNoticeLogged = AtomicBoolean(false)

    fun hookBefore(
        pluginId: String?,
        member: Member?,
        callback: Consumer<Any?>?
    ): Long = install(pluginId, member, callback, Mode.BEFORE)

    fun hookAfter(
        pluginId: String?,
        member: Member?,
        callback: Consumer<Any?>?
    ): Long = install(pluginId, member, callback, Mode.AFTER)

    fun hookReplace(
        pluginId: String?,
        member: Member?,
        callback: Function<Any?, Any?>?
    ): Long = install(pluginId, member, callback, Mode.REPLACE)

    private enum class Mode { BEFORE, AFTER, REPLACE }

    private fun install(pluginId: String?, member: Member?, callback: Any?, mode: Mode): Long {
        val owner = pluginId?.takeIf { it.isNotBlank() }
            ?: throw IllegalArgumentException("脚本 Hook 缺少插件 ID")
        val executable = member as? Executable
            ?: throw IllegalArgumentException("只能 Hook Method / Constructor：$member")
        if (callback == null) throw IllegalArgumentException("脚本 Hook 缺少回调")
        val hooker = LegacyHooker(owner, callback, mode)
        return ScriptHookRegistry.installHooker(owner, executable, hooker, "legacy:" + mode.name.lowercase())
    }

    /** 旧 `XposedBridge.log(...)` 的落点。 */
    fun logFromScript(message: String?, throwable: Throwable?) {
        try {
            val text = message ?: throwable?.toString().orEmpty()
            HLog.e("$TAG [旧API] $text", throwable)
        } catch (_: Throwable) {
            // 日志失败不能影响插件。
        }
    }

    private fun buildParam(
        chain: XposedInterface.Chain,
        seedResult: Any?,
        seedThrowable: Throwable?
    ): XC_MethodHook.MethodHookParam {
        val param = XC_MethodHook.MethodHookParam()
        param.method = chain.executable
        param.thisObject = chain.thisObject
        param.args = chain.args.toTypedArray()
        param.seedResult(seedResult)
        param.seedThrowable(seedThrowable)
        return param
    }

    private fun noticeThrowableOnce() {
        if (!throwableNoticeLogged.compareAndSet(false, true)) return
        HLog.e(
            "$TAG 旧插件调用了 param.setThrowable(...)：API 102 不支持主动注入异常，" +
                "该调用已被忽略（原方法会正常执行）"
        )
    }

    private class LegacyHooker(
        private val pluginId: String,
        private val callback: Any,
        private val mode: Mode
    ) : XposedInterface.Hooker {

        override fun intercept(chain: XposedInterface.Chain): Any? {
            return when (mode) {
                Mode.REPLACE -> runReplace(chain)
                Mode.BEFORE -> runBefore(chain)
                Mode.AFTER -> runAfter(chain)
            }
        }

        private fun runBefore(chain: XposedInterface.Chain): Any? {
            val param = buildParam(chain, null, null)
            if (!invoke(param)) return chain.proceed()
            if (param.hasThrowable() && !param.hasResult()) noticeThrowableOnce()
            // 脚本显式设了返回值：短路，不执行原方法。
            if (param.hasResult()) return param.getResult()
            // 脚本可能改了 args，带上新参数放行。
            val args = param.args
            return if (args == null) chain.proceed() else chain.proceed(args)
        }

        private fun runAfter(chain: XposedInterface.Chain): Any? {
            var original: Any? = null
            var failure: Throwable? = null
            try {
                original = chain.proceed()
            } catch (error: Throwable) {
                failure = error
            }
            val param = buildParam(chain, original, failure)
            invoke(param)
            if (param.hasThrowable() && failure == null) noticeThrowableOnce()
            if (failure != null && !param.hasResult()) throw failure
            // 脚本改过就覆盖，否则沿用原返回值。
            return if (param.hasResult()) param.getResult() else original
        }

        private fun runReplace(chain: XposedInterface.Chain): Any? {
            val param = buildParam(chain, null, null)
            val result = try {
                val fn = callback as? Function<Any?, Any?>
                    ?: throw IllegalArgumentException("hookReplace 需要 Function 回调")
                fn.apply(param)
            } catch (error: Throwable) {
                HLog.e("$TAG [旧API] 插件 $pluginId 的 hookReplace 回调失败，放行原方法", error)
                return chain.proceed()
            }
            return result
        }

        /** 执行脚本回调；插件抛异常时返回 false，由调用方放行宿主方法。 */
        private fun invoke(param: XC_MethodHook.MethodHookParam): Boolean {
            return try {
                @Suppress("UNCHECKED_CAST")
                val consumer = callback as? Consumer<Any?>
                    ?: throw IllegalArgumentException("hookBefore/hookAfter 需要 Consumer 回调")
                consumer.accept(param)
                true
            } catch (error: Throwable) {
                HLog.e("$TAG [旧API] 插件 $pluginId 的回调失败，放行原方法", error)
                false
            }
        }
    }

    /** 便于调试：当前已安装的旧 API 句柄数。 */
    fun size(): Int = ScriptHookRegistry.size()
}