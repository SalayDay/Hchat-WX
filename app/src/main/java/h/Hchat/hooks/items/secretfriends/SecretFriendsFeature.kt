package h.Hchat.hooks.items.secretfriends

import h.Hchat.hooks.core.BaseFeature
import h.Hchat.hooks.core.FeatureContext
import h.Hchat.ui.FeatureSettingsProvider
import h.Hchat.ui.SimpleFeatureSettingsProvider

/**
 * 微信密友（SecretFriends）。
 *
 * 锁定态下把名单里的会话/联系人从首页、通讯录、搜索、通知与红点里隐藏；
 * 通过搜索框口令或长按首页标题解锁后才恢复正常显示。
 *
 * 开关关闭时 `FeatureManager` 不会调用 [onFeatureInstall]，本功能的 Hook 一个都不挂。
 */
class SecretFriendsFeature : BaseFeature() {
    private var runtime: SecretFriendsRuntime? = null

    override fun featureId(): String = ID

    override fun name(): String = "微信密友"

    override fun settingsProviders(): List<FeatureSettingsProvider> =
        listOf(SecretFriendsSettingsProvider())

    override fun isEnabled(context: FeatureContext): Boolean = context.configStore().getBoolean(
        ID,
        SecretFriendsSettings.KEY_ENABLE,
        SecretFriendsSettings.DEFAULT_ENABLE
    )

    override fun onFeatureInstall(context: FeatureContext) {
        val instance = SecretFriendsRuntime(context) { message, throwable ->
            if (throwable == null) logBoot(message) else logError(message, throwable)
        }
        runtime = instance
        instance.install()
        subscribe(h.Hchat.event.Events.DexReady::class.java) { instance.install() }
    }

    override fun onFeatureDestroy(context: FeatureContext) {
        runtime?.destroy()
        runtime = null
    }

    companion object {
        const val ID = "secret_friends"
    }
}

class SecretFriendsSettingsProvider : SimpleFeatureSettingsProvider(
    SecretFriendsFeature.ID,
    "微信密友",
    "锁定态下隐藏指定会话：首页、通讯录、搜索、通知与未读红点；口令/长按标题解锁",
    FeatureSettingsProvider.CATEGORY_PRACTICAL
)
