package h.Hchat.hooks.items.menustyle

import android.content.res.Configuration
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.view.View
import android.view.ViewGroup
import android.widget.PopupWindow
import h.Hchat.event.Events
import h.Hchat.hooks.api.message.ChatMenuPopupLocator
import h.Hchat.hooks.core.BaseFeature
import h.Hchat.hooks.core.DexInstallScheduler
import h.Hchat.hooks.core.FeatureContext
import h.Hchat.hooks.core.HookRegistry
import h.Hchat.utils.KavaReflector
import io.github.libxposed.api.XposedInterface
import java.lang.ref.WeakReference
import java.lang.reflect.Method
import java.util.Collections
import java.util.WeakHashMap

/** 聊天消息长按菜单的圆角半透明卡片样式。 */
class MenuStyleFeature : BaseFeature() {
    private var runtime: MenuStyleRuntime? = null

    override fun featureId(): String = ID
    override fun name(): String = "长按菜单磨砂卡片"

    override fun settingsProviders(): List<h.Hchat.ui.FeatureSettingsProvider> = listOf(
        MenuStyleSettingsProvider()
    )

    override fun onFeatureInstall(context: FeatureContext) {
        runtime = MenuStyleRuntime(context) { message, throwable ->
            if (throwable == null) logBoot(message) else logError(message, throwable)
        }
        scheduleInstall()
        subscribe(Events.DexReady::class.java) { scheduleInstall() }
    }

    override fun onFeatureDestroy(context: FeatureContext) {
        runtime?.destroy()
        runtime = null
    }

    private fun scheduleInstall() {
        DexInstallScheduler.schedule(ID, name()) { runtime?.install() == true }
    }

    companion object {
        const val ID = "menu_style"
        const val KEY_ENABLED = "enabled"
        const val DEFAULT_ENABLED = false
    }
}

/**
 * 微信 8.0.80 的聊天长按菜单由 `zu5.s0`（MMPopupMenu）在 `ak5.e5`（PopupWindow 子类）
 * 上显示：内容先被 `setContentView` 包进 `ak5.d5`（FrameLayout），真正的可见底色画在
 * 内容树里最外层的“有底色视图”上（宫格模式是 `layout/bij` 里带 4dp 圆角实心底的内层
 * LinearLayout，列表模式是带 setBackgroundColor 的根 LinearLayout）。
 *
 * 因此样式必须：先清掉 `ak5.e5` 重写过的弹窗背景（它把背景转发到内容包装层），再替换
 * 那个最外层的可见底。只改包装层或只改弹窗背景都不会有用户可见效果。
 */
private class MenuStyleRuntime(
    private val context: FeatureContext,
    private val logger: (String, Throwable?) -> Unit
) {
    private val prefs = context.configStore().getFeaturePrefs(MenuStyleFeature.ID)
    private val displayScope = ChatMenuDisplayScope<View>()
    private val registeredMethods = HashSet<Method>()
    private val styles = Collections.synchronizedMap(WeakHashMap<PopupWindow, AppliedStyle>())
    private val diagnostics = Collections.synchronizedSet(HashSet<String>())
    @Volatile private var installed = false
    @Volatile private var destroyed = false

    @Synchronized
    fun install(): Boolean {
        if (installed) return true
        val openMethods = ChatMenuPopupLocator.openMethods(context, logger)
        if (openMethods.isEmpty()) {
            logger("菜单美化：未找到已验证的聊天长按打开入口，未启用弹窗处理", null)
            return false
        }
        // 8.0.80 的 MMPopupMenu / MMListPopupWindow 都经 PopupWindow.showAtLocation 显示；
        // 同时保留 showAsDropDown 两个重载，覆盖将来改用下拉定位的版本。
        val showMethods = listOfNotNull(
            KavaReflector.findMethodRecursive(
                PopupWindow::class.java, "showAtLocation", View::class.java,
                Integer.TYPE, Integer.TYPE, Integer.TYPE
            ),
            KavaReflector.findMethodRecursive(
                PopupWindow::class.java, "showAsDropDown", View::class.java,
                Integer.TYPE, Integer.TYPE, Integer.TYPE
            ),
            KavaReflector.findMethodRecursive(
                PopupWindow::class.java, "showAsDropDown", View::class.java,
                Integer.TYPE, Integer.TYPE
            )
        ).distinct()
        if (showMethods.isEmpty()) {
            logger("菜单美化：找不到 PopupWindow 显示方法", null)
            return false
        }
        destroyed = false
        var openCount = 0
        var showCount = 0
        for (method in openMethods) {
            if (register(method, ChatMenuOpenHooker(this))) openCount++
        }
        for (method in showMethods) {
            if (register(method, PopupShowHooker(this))) showCount++
        }
        // 部分失败可以由安装调度器重试，已经注册的 Method 不重复挂载。
        installed = openCount == openMethods.size && showCount == showMethods.size
        if (installed) {
            logger("菜单美化：聊天菜单打开入口 ×$openCount，弹窗显示 ×$showCount，" +
                "开关 ${if (enabled()) "开" else "关"}", null)
        }
        return installed
    }

    private fun register(method: Method, hooker: XposedInterface.Hooker): Boolean {
        if (method in registeredMethods) return true
        return runCatching {
            HookRegistry.get().hook(method, hooker)
            registeredMethods.add(method)
            true
        }.getOrElse {
            logger("菜单美化：Hook 安装失败 ${method.toGenericString()}", it)
            false
        }
    }

    private class ChatMenuOpenHooker(private val runtime: MenuStyleRuntime) : XposedInterface.Hooker {
        override fun intercept(chain: XposedInterface.Chain): Any? {
            val anchor = chain.args.firstOrNull() as? View ?: return chain.proceed()
            if (runtime.destroyed || !runtime.enabled()) return chain.proceed()
            // 逆向已确认菜单在此调用内部同步显示。先建立上下文再执行，finally 清除；
            // 不 Hook View.performLongClick，不保留“任意长按后两秒”的广域窗口。
            return runtime.displayScope.during(anchor) { chain.proceed() }
        }
    }

    private class PopupShowHooker(private val runtime: MenuStyleRuntime) : XposedInterface.Hooker {
        override fun intercept(chain: XposedInterface.Chain): Any? {
            val popup = chain.thisObject as? PopupWindow ?: return chain.proceed()
            if (runtime.destroyed || !runtime.enabled()) {
                runtime.restore(popup)
                return chain.proceed()
            }
            val origin = runtime.displayScope.current() ?: return chain.proceed()
            val hostAnchor = chain.args.firstOrNull() as? View ?: return chain.proceed()
            // 仅处理当前聊天窗口中、已验证长按打开入口内部同步出现的弹窗。
            if (origin.rootView !== hostAnchor.rootView) return chain.proceed()
            runCatching { runtime.applyCard(popup) }.onFailure {
                runtime.logger("菜单美化：套用样式失败", it)
            }
            return chain.proceed()
        }
    }

    private class SurfaceStyle(
        val view: View,
        val background: Drawable?,
        val clipToOutline: Boolean
    )

    private class AppliedStyle(
        val content: WeakReference<View>,
        val popupBackground: Drawable?,
        val surfaces: List<SurfaceStyle>
    )

    /**
     * 把菜单换成圆角半透明卡片。
     *
     * 顺序不能反：`ak5.e5.setBackgroundDrawable` 的重写会把传入背景设置到内容包装层，
     * 如果先给内容设卡片、再调用它清原生底，卡片会被立刻覆盖成透明（旧实现的真实失效点）。
     */
    private fun applyCard(popup: PopupWindow) {
        // 同一弹窗重复显示时先还原上一次的视图，避免把卡片自己记成“原生底色”。
        styles.remove(popup)?.let(::restoreSurfaces)
        val originalPopupBackground = popup.background
        popup.setBackgroundDrawable(ColorDrawable(0x00000000))
        val content = popup.contentView ?: return
        val surface = findCardSurface(content) ?: content
        val density = content.resources.displayMetrics.density
        val dark = (content.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES
        val original = SurfaceStyle(surface, surface.background, surface.clipToOutline)
        val baseColor = solidColorOf(original.background)
        surface.background = GradientDrawable().apply {
            cornerRadius = MenuCardStyle.cornerRadiusPx(density)
            setColor(MenuCardStyle.cardColor(baseColor, dark))
            setStroke(MenuCardStyle.strokeWidthPx(density), MenuCardStyle.strokeColor(dark))
        }
        // 圆角裁剪必须落在真正有底色的那一层；包装层（ak5.d5）没有底色，设了也裁不出圆角。
        surface.clipToOutline = true
        styles[popup] = AppliedStyle(WeakReference(content), originalPopupBackground, listOf(original))
        val signature = popup.javaClass.name + "/" + content.javaClass.name + "/" + surface.javaClass.name
        if (diagnostics.add(signature)) {
            logger("菜单美化：已应用聊天菜单卡片 popup=${popup.javaClass.name} " +
                "content=${content.javaClass.name} surface=${surface.javaClass.name}", null)
        }
    }

    /**
     * 找内容树里最外层的“有底色视图”。
     *
     * 宫格模式和列表模式的可见底都画在根或根的第一层子视图上；条目自己的按下态 selector
     * 在更深的层级，只替换最外层就不会误伤原生的按压/选中反馈。
     */
    private fun findCardSurface(root: View): View? {
        val pending = ArrayList<View>()
        pending += root
        var index = 0
        while (index < pending.size) {
            val view = pending[index++]
            if (hasPaintedBackground(view)) return view
            if (view is ViewGroup) {
                for (child in 0 until view.childCount) pending += view.getChildAt(child)
            }
        }
        return null
    }

    /** 完全透明的 ColorDrawable 视为“没有底色”：它只是清掉原生弹窗背景后的占位。 */
    private fun hasPaintedBackground(view: View): Boolean {
        val background = view.background ?: return false
        return !(background is ColorDrawable && MenuCardStyle.alphaOf(background.color) == 0)
    }

    private fun solidColorOf(drawable: Drawable?): Int? = when (drawable) {
        is ColorDrawable -> drawable.color
        // 8.0.80 的菜单底是 shape drawable（GradientDrawable 的实心色），取出来保留原生色相。
        is GradientDrawable -> runCatching { drawable.getColor()?.defaultColor }.getOrNull()
        else -> null
    }

    private fun restoreSurfaces(applied: AppliedStyle) {
        for (surface in applied.surfaces) {
            runCatching {
                surface.view.background = surface.background
                surface.view.clipToOutline = surface.clipToOutline
            }.onFailure { logger("菜单美化：恢复内容样式失败", it) }
        }
    }

    private fun restore(popup: PopupWindow) {
        val applied = styles.remove(popup) ?: return
        restoreSurfaces(applied)
        runCatching { popup.setBackgroundDrawable(applied.popupBackground) }
            .onFailure { logger("菜单美化：恢复弹窗背景失败", it) }
    }

    fun destroy() {
        destroyed = true
        installed = false
        val popups = synchronized(styles) { styles.keys.toList() }
        for (popup in popups) {
            val content = popup.contentView
            if (content != null && android.os.Looper.myLooper() != android.os.Looper.getMainLooper()) {
                content.post { restore(popup) }
            } else restore(popup)
        }
        registeredMethods.clear()
        diagnostics.clear()
    }

    private fun enabled(): Boolean =
        prefs.getBoolean(MenuStyleFeature.KEY_ENABLED, MenuStyleFeature.DEFAULT_ENABLED)
}

class MenuStyleSettingsProvider : h.Hchat.ui.SimpleFeatureSettingsProvider(
    MenuStyleFeature.ID,
    "长按菜单磨砂卡片",
    "长按消息弹出的菜单改为圆角半透明卡片",
    h.Hchat.ui.FeatureSettingsProvider.CATEGORY_PRACTICAL
)
