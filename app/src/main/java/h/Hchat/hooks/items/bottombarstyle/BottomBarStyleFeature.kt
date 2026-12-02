package h.Hchat.hooks.items.bottombarstyle

import h.Hchat.hooks.core.BaseFeature
import h.Hchat.hooks.core.FeatureContext
import h.Hchat.ui.FeatureSettingsProvider
import h.Hchat.ui.SimpleFeatureSettingsProvider

/**
 * 悬浮底栏样式：Tab 果冻缩放、红点呼吸、红点颜色。
 *
 * 底栏由 `CustomBottomBarContent` 绘制，样式在绘制时直接读这里配置的偏好，
 * 所以本功能不需要安装任何 hook —— 也因此**只在开启悬浮底栏时生效**，
 * 微信原生底栏（`com.tencent.mm.ui.LauncherUIBottomTabView`）不会被这套样式影响。
 */
class BottomBarStyleFeature : BaseFeature() {
    override fun featureId(): String = ID

    override fun name(): String = "底栏动效与红点"

    override fun settingsProviders(): List<FeatureSettingsProvider> = listOf(BottomBarStyleSettingsProvider())

    override fun isEnabled(context: FeatureContext): Boolean {
        val prefs = h.Hchat.preferences.HchatStorage.preferences(
            context.hostContext(), h.Hchat.hooks.items.custombottombar.FloatingBottomBarSettings.PREFS_NAME
        )
        return prefs.getBoolean(
            h.Hchat.hooks.items.custombottombar.FloatingBottomBarSettings.KEY_ENABLE,
            h.Hchat.hooks.items.custombottombar.FloatingBottomBarSettings.DEFAULT_ENABLE
        ) && prefs.getString(
            h.Hchat.hooks.items.custombottombar.FloatingBottomBarSettings.KEY_STYLE,
            h.Hchat.hooks.items.custombottombar.FloatingBottomBarSettings.LEGACY_STYLE_FLOATING
        ) == h.Hchat.hooks.items.custombottombar.FloatingBottomBarSettings.LEGACY_STYLE_FLOATING
    }


    override fun onFeatureInstall(context: FeatureContext) {
        // 纯样式项：底栏绘制时自行读取配置，没有需要安装的 hook。
    }

    companion object {
        const val ID = BottomBarStyleStore.FEATURE_ID
    }
}

class BottomBarStyleSettingsProvider : SimpleFeatureSettingsProvider(
    BottomBarStyleFeature.ID,
    "底栏动效与红点",
    "Tab 果冻缩放、红点呼吸光晕与配色（仅模块悬浮底栏，需先开启悬浮底栏）",
    FeatureSettingsProvider.CATEGORY_PRACTICAL
)
