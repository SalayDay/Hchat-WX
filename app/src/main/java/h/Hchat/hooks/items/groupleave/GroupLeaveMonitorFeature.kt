package h.Hchat.hooks.items.groupleave

import h.Hchat.event.Events
import h.Hchat.hooks.core.BaseFeature
import h.Hchat.hooks.core.FeatureContext

class GroupLeaveMonitorFeature : BaseFeature() {
    private var monitor: GroupLeaveMonitorRuntime? = null

    override fun featureId(): String = ID

    override fun name(): String = "进退群监控"

    override fun settingsProviders(): List<h.Hchat.ui.FeatureSettingsProvider> = listOf(
        GroupLeaveMonitorSettingsProvider()
    )

    override fun onFeatureInstall(context: FeatureContext) {
        GroupLeaveMonitorHighlighter.install(context, ::logError)
        val runtime = GroupLeaveMonitorRuntime(context, ::logError)
        monitor = runtime
        runtime.install { subscription ->
            trackSubscription(subscription)
        }
        subscribe(Events.DexReady::class.java) {
            runtime.preloadSnapshots()
        }
    }

    override fun onFeatureDestroy(context: FeatureContext) {
        // 释放后台线程与快照缓存：功能热重载会重新构造 Runtime，
        // 不释放就会累积空闲线程和各群成员集合。
        monitor?.release()
        monitor = null
    }

    companion object {
        const val ID = "group_leave_monitor"
    }
}
