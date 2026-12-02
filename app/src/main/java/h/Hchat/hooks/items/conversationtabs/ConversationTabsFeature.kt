package h.Hchat.hooks.items.conversationtabs

import h.Hchat.hooks.core.BaseFeature
import h.Hchat.hooks.core.FeatureContext

class ConversationTabsFeature : BaseFeature() {
    override fun featureId() = ID
    override fun name() = "标签分组"
    override fun isEnabled(context: FeatureContext) = ConversationTabsStore.hasEnabledAccount(context.hostContext())
    override fun settingsProviders(): List<h.Hchat.ui.FeatureSettingsProvider> = listOf(ConversationTabsSettingsProvider())
    override fun onFeatureInstall(context: FeatureContext) {
        h.Hchat.hooks.core.DexInstallScheduler.schedule(ID, name(), stage = h.Hchat.hooks.core.DexInstallScheduler.Stage.WARMUP) {
            val account = ConversationTabsStore.accountKey()
            if (account.isBlank()) return@schedule false
            if (ConversationTabsStore.load(context.hostContext()).enabled) ConversationTabsRuntime.initialize(context)
            true
        }
    }
    override fun onFeatureDestroy(context: FeatureContext) { ConversationTabsRuntime.destroy(context) }
    companion object {
        const val ID = "conversation_tabs"

        /** 首页构建前调用：只装 MainUI 生命周期，不读账号、不需要 DexKit。 */
        @JvmStatic
        fun installEarly(classLoader: ClassLoader) = ConversationTabsRuntime.installUiHooks(classLoader)
    }
}
