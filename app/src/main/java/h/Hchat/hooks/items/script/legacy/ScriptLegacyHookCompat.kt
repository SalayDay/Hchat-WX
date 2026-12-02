package h.Hchat.hooks.items.script.legacy

import de.robv.android.xposed.XC_MethodHook
import java.lang.reflect.Member
import java.util.function.Consumer
import java.util.function.Function

/** Adapts the script prelude's callback helpers to the shared legacy dispatcher. */
internal object ScriptLegacyHookCompat {
    fun hookBefore(pluginId: String?, member: Member?, callback: Consumer<Any?>?): Long {
        if (!LegacyHostProcessState.isWeChatHostProcess()) {
            LegacyHookFacade.log("未注入微信宿主进程，hookBefore 安全跳过", null)
            return 0L
        }
        if (callback == null) return 0L
        return register(pluginId, member, object : XC_MethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam) = callback.accept(param)
        })
    }

    fun hookAfter(pluginId: String?, member: Member?, callback: Consumer<Any?>?): Long {
        if (!LegacyHostProcessState.isWeChatHostProcess()) {
            LegacyHookFacade.log("未注入微信宿主进程，hookAfter 安全跳过", null)
            return 0L
        }
        if (callback == null) return 0L
        return register(pluginId, member, object : XC_MethodHook() {
            override fun afterHookedMethod(param: MethodHookParam) = callback.accept(param)
        })
    }

    fun hookReplace(pluginId: String?, member: Member?, callback: Function<Any?, Any?>?): Long {
        if (!LegacyHostProcessState.isWeChatHostProcess()) {
            LegacyHookFacade.log("未注入微信宿主进程，hookReplace 安全跳过", null)
            return 0L
        }
        if (callback == null) return 0L
        return register(pluginId, member, object : XC_MethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam) {
                param.setResult(callback.apply(param))
            }
        })
    }

    private fun register(pluginId: String?, member: Member?, callback: XC_MethodHook): Long {
        require(!pluginId.isNullOrBlank()) { "脚本 Hook 缺少插件 ID" }
        requireNotNull(member) { "脚本 Hook 缺少成员" }
        val backend = checkNotNull(LegacyHookFacade.backend) { "旧脚本 Hook 需要已注入的微信宿主进程" }
        return backend.register(member, pluginId, callback)
    }
}
