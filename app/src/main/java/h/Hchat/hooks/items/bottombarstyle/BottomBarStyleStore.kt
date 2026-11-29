package h.Hchat.hooks.items.bottombarstyle

import android.content.Context
import androidx.compose.ui.graphics.Color
import h.Hchat.preferences.ConfigStore

/**
 * 悬浮底栏的动效与红点样式。
 *
 * 底栏是模块自己的 Compose 内容（`CustomBottomBarContent.FloatingNavigationBar`），所以这些
 * 样式直接改源码里的绘制参数，不需要 hook 微信任何东西，也不会和其它功能抢属性。
 *
 * **生效条件**：必须先开启悬浮底栏（`FloatingBottomBarSettings.KEY_ENABLE`，且
 * `KEY_STYLE == "floating"`）。微信原生底栏完全不读取这里：
 * 8.0.80 的原生角标/红点是 `com.tencent.mm.ui.LauncherUIBottomTabView` 里每个 tab 的
 * `com.tencent.mm.ui.x8.g`（角标 TextView）与 `x8.h`（红点 ImageView），由
 * `LauncherUIBottomTabView.i/j/k/l(I)` 更新；图标是 `com.tencent.mm.ui.TabIconView`。
 * 要在原生底栏生效，得单独 hook 这些入口，本功能不做。
 */
object BottomBarStyleStore {
    const val FEATURE_ID = "bottom_bar_style"
    const val KEY_JELLY = "jelly"
    const val KEY_BADGE_BREATH = "badge_breath"
    const val KEY_BADGE_COLOR = "badge_color"

    val COLORS = intArrayOf(0xFFFF3B30.toInt(), 0xFF8E9AAF.toInt(), 0xFFD98CA0.toInt(), 0xFF6E8B74.toInt())
    val COLOR_LABELS = arrayOf("微信红", "莫兰迪灰蓝", "柔粉", "雾绿")

    fun jellyEnabled(context: Context): Boolean = read(context).getBoolean(KEY_JELLY, false)

    fun breathEnabled(context: Context): Boolean = read(context).getBoolean(KEY_BADGE_BREATH, false)

    fun badgeColor(context: Context): Color = Color(colorAt(badgeColorIndex(context)))

    fun badgeColorIndex(context: Context): Int =
        read(context).getInt(KEY_BADGE_COLOR, 0).coerceIn(0, COLORS.size - 1)

    fun setBadgeColorIndex(context: Context, index: Int) {
        read(context).edit().putInt(KEY_BADGE_COLOR, index.coerceIn(0, COLORS.size - 1)).apply()
    }

    /** 调色板取值（纯函数，越界索引按两端夹取），便于纯 JVM 回归。 */
    fun colorAt(index: Int): Int = COLORS[index.coerceIn(0, COLORS.size - 1)]

    private fun read(context: Context) =
        ConfigStore(context).getFeaturePrefs(FEATURE_ID)
}
