package h.Hchat.hooks.items.script

import h.Hchat.event.Events
import h.Hchat.dexkit.SettingsDexFinder
import h.Hchat.hooks.core.BaseFeature
import h.Hchat.hooks.core.DexInstallScheduler
import h.Hchat.hooks.core.FeatureContext
import h.Hchat.hooks.items.quickread.QuickMarkReadRuntime
import h.Hchat.hooks.items.shortvideo.FinderMediaDownloadSupport

class ScriptPluginFeature : BaseFeature() {
    override fun featureId(): String = ID

    override fun name(): String = "脚本插件"

    override fun isEnabled(context: FeatureContext): Boolean = h.Hchat.preferences.HchatStorage
        .preferences(context.hostContext(), ScriptPluginSettings.PREFS_NAME)
        .getBoolean(ScriptPluginSettings.KEY_ENABLE, ScriptPluginSettings.DEFAULT_ENABLE)

    override fun settingsProviders(): List<h.Hchat.ui.FeatureSettingsProvider> = listOf(ScriptPluginSettingsProvider())

    override fun onFeatureInit(context: FeatureContext) {
        h.Hchat.hooks.items.script.engine.RustScriptLibrary.prepare(context.hostContext())
    }

    override fun onFeatureInstall(context: FeatureContext) {
        QuickMarkReadRuntime.install(context)
        ScriptPluginRuntime.install(context)
        scheduleDexHooks(context)
        subscribe(Events.DexReady::class.java) {
            scheduleDexHooks(context)
            // 插件加载会读配置文件、遍历插件目录并在后台线程等待脚本 API 就绪（最长数十秒），
            // 这里只负责“投递”到它自己的后台线程，不能在事件派发线程上同步等。
            ScriptPluginRuntime.loadEnabledPluginsWhenReady(context.hostContext())
        }
    }

    private fun scheduleDexHooks(context: FeatureContext) {
        DexInstallScheduler.schedule(
            "shared:finder_feed_detail",
            "视频号详情解析",
            stage = DexInstallScheduler.Stage.WARMUP
        ) {
            FinderMediaDownloadSupport.install(context)
        }
        DexInstallScheduler.schedule("$ID:menus", "${name()}-菜单", stage = DexInstallScheduler.Stage.WARMUP) {
            val finder = SettingsDexFinder(
                context.dexKitBridge(),
                context.hostClassLoader(),
                context.hostContext()
            )
            finder.resolveAll(true)
            ScriptMenuDispatcher.install(context, finder, ::logFeatureError)
        }
        DexInstallScheduler.schedule("shared:send_button", "聊天发送按钮", stage = DexInstallScheduler.Stage.WARMUP) {
            ScriptSendButtonHook.install(context)
        }
        DexInstallScheduler.schedule("$ID:message", "${name()}-消息监听", stage = DexInstallScheduler.Stage.WARMUP) {
            ScriptMessageHook.install(context)
        }
        DexInstallScheduler.schedule("$ID:new_friend", "${name()}-好友申请", stage = DexInstallScheduler.Stage.WARMUP) {
            ScriptNewFriendHook.install(context)
        }
        DexInstallScheduler.schedule("$ID:member_change", "${name()}-成员变动", stage = DexInstallScheduler.Stage.WARMUP) {
            ScriptMemberChangeHook.install(context)
        }
    }

    private fun logFeatureError(message: String, throwable: Throwable?) {
        logError(message, throwable)
    }

    companion object {
        const val ID = "script_plugin"
    }
}
