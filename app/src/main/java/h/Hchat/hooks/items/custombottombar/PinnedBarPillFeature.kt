package h.Hchat.hooks.items.custombottombar

import android.app.Activity
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RenderEffect
import android.graphics.RenderNode
import android.graphics.Shader
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.widget.LinearLayout
import android.widget.TextView
import androidx.annotation.RequiresApi
import androidx.compose.ui.graphics.toArgb
import h.Hchat.event.Events
import h.Hchat.hooks.core.BaseFeature
import h.Hchat.hooks.core.DexInstallScheduler
import h.Hchat.hooks.core.FeatureContext
import h.Hchat.hooks.core.HookRegistry
import h.Hchat.hooks.api.core.WeChatApis
import h.Hchat.preferences.HchatStorage
import h.Hchat.ui.FeatureSettingsProvider
import h.Hchat.ui.SimpleFeatureSettingsProvider
import h.Hchat.utils.KavaReflector
import io.github.libxposed.api.XposedInterface
import top.yukonga.miuix.kmp.theme.darkColorScheme
import top.yukonga.miuix.kmp.theme.lightColorScheme

class PinnedBarPillFeature : BaseFeature() {
    private var runtime: PinnedBarPillRuntime? = null

    override fun featureId(): String = ID

    override fun name(): String = "置顶聊天折叠条"

    override fun isEnabled(context: FeatureContext): Boolean {
        val prefs = h.Hchat.preferences.HchatStorage.preferences(context.hostContext(), "Hchat_feature_${ID}")
        val mode = readMode(prefs)
        return mode != PinnedPillPolicy.MODE_NATIVE
    }

    override fun settingsProviders(): List<FeatureSettingsProvider> = listOf(PinnedPillSettingsProvider())


    override fun onFeatureInstall(context: FeatureContext) {
        runtime = PinnedBarPillRuntime(context) { message, throwable ->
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
        const val ID = "pinned_bar_pill"
        const val KEY_ENABLED = "enabled"
        const val KEY_MODE = "display_mode"
        const val KEY_WIDTH_PERCENT = "width_percent"
        /** WRAP_CONTENT 或 45..90 的屏幕宽度百分比。 */
        const val DEFAULT_WIDTH_PERCENT = PinnedPillPolicy.WIDTH_WRAP_CONTENT
        /** 旧版关闭或未设置时，迁移到原生默认。 */
        const val DEFAULT_ENABLED = false
        const val HOST_ACTIVITY = "com.tencent.mm.ui.LauncherUI"
        fun readMode(prefs: android.content.SharedPreferences): Int {
            val legacyMode = if (prefs.getBoolean(KEY_ENABLED, DEFAULT_ENABLED)) {
                PinnedPillPolicy.MODE_FLOATING_PILL
            } else {
                PinnedPillPolicy.MODE_NATIVE
            }
            return when (val mode = prefs.getInt(KEY_MODE, legacyMode)) {
                PinnedPillPolicy.MODE_FLOATING_PILL, PinnedPillPolicy.MODE_FOLLOW_LIST -> mode
                else -> PinnedPillPolicy.MODE_NATIVE
            }
        }

        fun readWidth(prefs: android.content.SharedPreferences): Int {
            val width = prefs.getInt(KEY_WIDTH_PERCENT, DEFAULT_WIDTH_PERCENT)
            return if (width == PinnedPillPolicy.WIDTH_WRAP_CONTENT) width
            else width.coerceIn(PinnedPillPolicy.WIDTH_MIN_PERCENT, PinnedPillPolicy.WIDTH_MAX_PERCENT)
        }
    }
}

class PinnedPillSettingsProvider : SimpleFeatureSettingsProvider(
    PinnedBarPillFeature.ID,
    "置顶折叠条胶囊化",
    "设置「N个置顶聊天」的显示模式与胶囊宽度",
    FeatureSettingsProvider.CATEGORY_PRACTICAL
)

/** 悬浮底栏显隐广播：折叠条胶囊据此同步做收起/展开动画。 */
internal object FloatingBarVisibilityBus {
    fun interface Listener {
        fun onVisibilityChanged(hidden: Boolean)
    }

    private val listeners = java.util.concurrent.CopyOnWriteArrayList<Listener>()

    fun register(listener: Listener) {
        listeners.addIfAbsent(listener)
    }

    fun unregister(listener: Listener) {
        listeners.remove(listener)
    }

    fun notifyChanged(hidden: Boolean) {
        listeners.forEach { runCatching { it.onVisibilityChanged(hidden) } }
    }
}

private class PinnedBarPillRuntime(
    private val context: FeatureContext,
    private val logger: (String, Throwable?) -> Unit
) {
    private val prefs = context.configStore().getFeaturePrefs(PinnedBarPillFeature.ID)
    private val floatingPrefs = HchatStorage.preferences(context.hostContext(), FloatingBottomBarSettings.PREFS_NAME)
    private val lightSurface = lightColorScheme().surfaceContainer
    private val darkSurface = darkColorScheme().surfaceContainer
    private val handler = Handler(Looper.getMainLooper())
    private val logged = HashSet<String>()
    private var homeClass: Class<*>? = null
    private var hook: XposedInterface.HookHandle? = null
    private var home: HomeWindow? = null
    private val settingsListener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, _ ->
        handler.post { home?.requestScan() }
    }
    private val barListener = FloatingBarVisibilityBus.Listener { home?.requestScan() }

    fun install(): Boolean {
        if (hook != null) return true
        val launcher = KavaReflector.loadClass(PinnedBarPillFeature.HOST_ACTIVITY, context.hostClassLoader())
            ?: return false
        val resume = KavaReflector.findMethodRecursive(launcher, "onResume") ?: return false
        return runCatching {
            homeClass = launcher
            hook = HookRegistry.get().hook(resume, ResumeHooker(this))
            prefs.registerOnSharedPreferenceChangeListener(settingsListener)
            floatingPrefs.registerOnSharedPreferenceChangeListener(settingsListener)
            FloatingBarVisibilityBus.register(barListener)
            handler.post {
                if (hook != null) {
                    WeChatApis.currentActivity()?.currentActivity()?.takeIf(launcher::isInstance)?.let(::observe)
                }
            }
            true
        }.onFailure { logger("置顶折叠条：安装首页监听失败", it) }.getOrDefault(false)
    }

    private class ResumeHooker(private val runtime: PinnedBarPillRuntime) : XposedInterface.Hooker {
        override fun intercept(chain: XposedInterface.Chain): Any? {
            val result = chain.proceed()
            val activity = chain.thisObject as? Activity ?: return result
            if (runtime.homeClass?.isInstance(activity) == true) {
                runCatching { runtime.observe(activity) }
                    .onFailure { runtime.logger("置顶折叠条：注册首页观察器失败", it) }
            }
            return result
        }
    }

    private fun observe(activity: Activity) {
        val decor = activity.window.decorView as? ViewGroup ?: return
        if (home?.decor !== decor) {
            home?.close()
            home = HomeWindow(decor)
        }
        home?.requestScan()
    }

    fun destroy() {
        val handle = hook
        hook = null
        homeClass = null
        if (handle != null) runCatching { HookRegistry.get().unhook(handle) }
        prefs.unregisterOnSharedPreferenceChangeListener(settingsListener)
        floatingPrefs.unregisterOnSharedPreferenceChangeListener(settingsListener)
        FloatingBarVisibilityBus.unregister(barListener)
        handler.post {
            home?.close()
            home = null
        }
    }

    private inner class HomeWindow(val decor: ViewGroup) : View.OnAttachStateChangeListener {
        private var observer: ViewTreeObserver? = null
        private var target: FoldBanner? = null
        private var saved: OriginalStyle? = null
        private var bar: View? = null
        private var mode = PinnedPillPolicy.MODE_NATIVE
        private var scheduled = false
        private val barPosition = IntArray(2)
        private val rowPosition = IntArray(2)
        private val decorPosition = IntArray(2)
        private val scan = Runnable {
            scheduled = false
            runCatching { applyMode() }.onFailure { logger("置顶折叠条：更新首页失败", it) }
        }
        private val layout = ViewTreeObserver.OnGlobalLayoutListener { requestScan() }
        private val scroll = ViewTreeObserver.OnScrollChangedListener {
            if (mode == PinnedPillPolicy.MODE_FLOATING_PILL && saved?.blurred == true) {
                target?.host?.invalidate()
            }
            requestScan()
        }
        private val preDraw = ViewTreeObserver.OnPreDrawListener {
            val host = target?.host
            val anchor = bar
            if (mode != PinnedPillPolicy.MODE_NATIVE && target == null) requestScan()
            if (host?.isShown == true) {
                when (mode) {
                    PinnedPillPolicy.MODE_FOLLOW_LIST -> hideOverlay(host)
                    PinnedPillPolicy.MODE_FLOATING_PILL -> if (anchor?.isShown == true && saved?.pillBackground != null) {
                        position(host, anchor)
                    } else {
                        requestScan()
                    }
                }
            }
            true
        }

        init {
            decor.addOnAttachStateChangeListener(this)
            if (decor.isAttachedToWindow) onViewAttachedToWindow(decor)
        }

        override fun onViewAttachedToWindow(v: View) {
            val tree = decor.viewTreeObserver
            if (observer === tree) return
            observer = tree
            tree.addOnGlobalLayoutListener(layout)
            tree.addOnScrollChangedListener(scroll)
            tree.addOnPreDrawListener(preDraw)
            requestScan()
        }

        override fun onViewDetachedFromWindow(v: View) {
            close()
            if (home === this) home = null
        }

        fun requestScan() {
            if (scheduled || hook == null || !decor.isAttachedToWindow) return
            if (mode == PinnedPillPolicy.MODE_NATIVE && PinnedBarPillFeature.readMode(prefs) == mode) return
            scheduled = true
            decor.postOnAnimation(scan)
        }

        fun close() {
            decor.removeCallbacks(scan)
            decor.removeOnAttachStateChangeListener(this)
            observer?.takeIf { it.isAlive }?.let {
                it.removeOnGlobalLayoutListener(layout)
                it.removeOnScrollChangedListener(scroll)
                it.removeOnPreDrawListener(preDraw)
            }
            observer = null
            restore()
        }

        private fun applyMode() {
            val nextMode = PinnedBarPillFeature.readMode(prefs)
            if (mode != nextMode) {
                restore()
                mode = nextMode
            }
            if (mode == PinnedPillPolicy.MODE_NATIVE) {
                target = null
                bar = null
                return
            }
            val next = findOverlay()
            if (target != next) {
                restore()
                target = next
            }
            val banner = next ?: return
            if (mode == PinnedPillPolicy.MODE_FOLLOW_LIST) {
                if (banner.host.isShown) hideOverlay(banner.host)
                return
            }
            val anchor = decor.findViewWithTag<View>(CustomBottomBarFeature.FLOATING_BOTTOM_BAR_TAG)
                ?.takeIf { it.isShown && it.height > 0 }
            bar = anchor
            if (anchor == null) {
                restore()
            } else if (banner.host.isShown) {
                style(banner, anchor)
            }
        }

        private fun findOverlay(): FoldBanner? {
            // 8.0.80 MainUI#u0 给 native folder helper 传 j8f，j8g 是旁边的会话列表。
            val host = decor.findViewById<View>(OVERLAY_HOST_ID) as? LinearLayout ?: return null
            if (target?.host !== host && runCatching { host.resources.getResourceEntryName(host.id) }.getOrNull() != "j8f") {
                return null
            }
            val parent = host.parent as? ViewGroup ?: return null
            val list = parent.findViewById<View>(CONVERSATION_LIST_ID)?.takeIf { it.parent === parent } ?: return null
            val row = host.findViewById<View>(BANNER_ROW_ID) as? LinearLayout ?: return null
            val label = row.findViewById<View>(BANNER_LABEL_ID) as? TextView
                ?: (0 until row.childCount).asSequence().map { row.getChildAt(it) }
                    .filterIsInstance<TextView>().firstOrNull { PinnedPillPolicy.isPinnedBarText(it.text) }
                ?: return null
            if (label.text.isNullOrBlank()) return null
            val divider = host.findViewById<View>(BANNER_DIVIDER_ID)
            val key = "${host.javaClass.name}:${row.javaClass.name}:${label.javaClass.name}"
            if (host.isShown && logged.add(key)) {
                val path = generateSequence<View>(label) { it.parent as? View }
                    .takeWhile { it !== decor }.map { it.javaClass.name }.toList()
                logger("置顶折叠条：动态命中 label=${label.javaClass.name} root=${host.javaClass.name} " +
                    "id=0x${host.id.toString(16)} depth=${path.size} path=${path.joinToString(" → ")}", null)
            }
            return FoldBanner(host, row, label, divider, list)
        }

        private fun hideOverlay(host: View) {
            if (saved == null) saved = OriginalStyle(host)
            if (host.visibility != View.GONE) host.visibility = View.GONE
        }

        private fun style(banner: FoldBanner, anchor: View) {
            val host = banner.host
            val params = host.layoutParams ?: return
            val original = saved ?: OriginalStyle(host).also { saved = it }
            val density = host.resources.displayMetrics.density
            val percent = PinnedBarPillFeature.readWidth(prefs)
            val minWidth = (banner.label.paint.measureText(banner.label.text.toString()) +
                PinnedPillPolicy.HORIZONTAL_PADDING_DP * 2 * density).toInt()
            val fixedChildren = (0 until banner.row.childCount).sumOf { index ->
                val child = banner.row.getChildAt(index)
                val childParams = child.layoutParams as? LinearLayout.LayoutParams
                if (child === banner.label || childParams == null || childParams.weight > 0f) 0
                else child.measuredWidth + childParams.leftMargin + childParams.rightMargin
            }
            val width = PinnedPillPolicy.widthFor(decor.width, percent, minWidth + fixedChildren)
            if (params.width != width) {
                params.width = width
                host.layoutParams = params
            }
            val night = (host.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
                Configuration.UI_MODE_NIGHT_YES
            val surface = if (night) darkSurface else lightSurface
            val glass = floatingPrefs.getBoolean(FloatingBottomBarSettings.KEY_GLASS, FloatingBottomBarSettings.DEFAULT_GLASS)
            val radius = FloatingBottomBarSettings.normalizeBlurRadius(floatingPrefs.getInt(
                FloatingBottomBarSettings.KEY_BLUR_RADIUS, FloatingBottomBarSettings.DEFAULT_BLUR_RADIUS
            )) * density
            val blur = glass && Build.VERSION.SDK_INT >= 31 && radius > 0f && host.isHardwareAccelerated
            val fill = surface.copy(alpha = if (blur) 0.4f else if (glass) 0.88f else 1f).toArgb()
            if (original.pillBackground == null || original.fill != fill || original.blurRadius != radius ||
                original.blurred != blur
            ) {
                original.fill = fill
                original.blurRadius = radius
                original.blurred = blur
                val tint = GradientDrawable().apply {
                    cornerRadius = PinnedPillPolicy.RADIUS_DP * density
                    setColor(fill)
                    setStroke(density.toInt().coerceAtLeast(1), if (night) 0x33FFFFFF else 0x14000000)
                }
                original.pillBackground = if (blur && Build.VERSION.SDK_INT >= 31) {
                    FrostedPillDrawable(host, banner.list, tint, surface.copy(alpha = 0.88f).toArgb(), radius)
                } else tint
            }
            if (host.background !== original.pillBackground) host.background = original.pillBackground
            if (host.foreground != null) host.foreground = null
            original.clearBannerChrome(banner)
            if (host.width > 0) position(host, anchor)
        }

        private fun position(host: View, anchor: View) {
            anchor.getLocationInWindow(barPosition)
            host.getLocationInWindow(rowPosition)
            decor.getLocationInWindow(decorPosition)
            val gap = (PinnedPillPolicy.GAP_DP * host.resources.displayMetrics.density).toInt()
            val left = decorPosition[0] + (decor.width - host.width) / 2
            val top = PinnedPillPolicy.topAboveBar(barPosition[1], host.height, gap)
            if (left != rowPosition[0] || top != rowPosition[1]) {
                host.translationX += left - rowPosition[0]
                host.translationY += top - rowPosition[1]
                if (saved?.blurred == true) host.invalidate()
            }
        }

        private fun restore() {
            val original = saved ?: return
            saved = null
            val banner = target ?: return
            val host = banner.host
            if (original.pillBackground == null) {
                if (host.visibility == View.GONE) host.visibility = original.visibility
                return
            }
            val params = host.layoutParams
            if (params != null && params.width != original.width) {
                params.width = original.width
                host.layoutParams = params
            }
            if (host.background === original.pillBackground) host.background = original.hostBackground
            if (host.foreground == null) host.foreground = original.foreground
            host.translationX = original.translationX
            host.translationY = original.translationY
            original.restoreBannerChrome()
        }
    }

    private data class FoldBanner(
        val host: LinearLayout,
        val row: LinearLayout,
        val label: TextView,
        val divider: View?,
        val list: View
    )

    private class OriginalStyle(host: View) {
        val width = host.layoutParams?.width ?: ViewGroup.LayoutParams.MATCH_PARENT
        val translationX = host.translationX
        val translationY = host.translationY
        val hostBackground: Drawable? = host.background
        val foreground: Drawable? = host.foreground
        val visibility = host.visibility
        var fill = 0
        var blurRadius = 0f
        var blurred = false
        var pillBackground: Drawable? = null
        private val backgrounds = LinkedHashMap<View, Drawable>()
        private var visibleDivider: View? = null

        fun clearBannerChrome(banner: FoldBanner) {
            for (view in listOfNotNull(banner.row, banner.row.parent as? View).filter { it !== banner.host }) {
                val drawable = view.background ?: continue
                backgrounds.putIfAbsent(view, drawable)
                view.background = null
            }
            banner.divider?.takeIf { it.visibility == View.VISIBLE }?.let {
                visibleDivider = it
                it.visibility = View.INVISIBLE
            }
        }

        fun restoreBannerChrome() {
            backgrounds.forEach { (view, drawable) -> if (view.background == null) view.background = drawable }
            visibleDivider?.takeIf { it.visibility == View.INVISIBLE }?.visibility = View.VISIBLE
        }
    }

    @RequiresApi(31)
    private class FrostedPillDrawable(
        private val host: View,
        private val source: View,
        private val tint: GradientDrawable,
        private val fallbackFill: Int,
        radius: Float
    ) : Drawable() {
        private val blur = RenderNode("HchatPinnedPill").apply {
            setRenderEffect(RenderEffect.createBlurEffect(radius, radius, Shader.TileMode.CLAMP))
        }
        private val inset = kotlin.math.ceil(radius * 2f).toInt()
        private val clip = Path()
        private val hostLocation = IntArray(2)
        private val sourceLocation = IntArray(2)
        private var captureFailed = false

        override fun draw(canvas: Canvas) {
            if (!captureFailed && canvas.isHardwareAccelerated && source.isShown && !bounds.isEmpty) {
                val captured = runCatching { recordBackdrop() }.isSuccess
                if (captured) {
                    val save = canvas.save()
                    canvas.clipPath(clip)
                    canvas.translate((bounds.left - inset).toFloat(), (bounds.top - inset).toFloat())
                    canvas.drawRenderNode(blur)
                    canvas.restoreToCount(save)
                } else {
                    captureFailed = true
                    tint.setColor(fallbackFill)
                }
            }
            tint.draw(canvas)
        }

        private fun recordBackdrop() {
            host.getLocationInWindow(hostLocation)
            source.getLocationInWindow(sourceLocation)
            val w = bounds.width() + 2 * inset
            val h = bounds.height() + 2 * inset
            blur.setPosition(0, 0, w, h)
            val recording = blur.beginRecording(w, h)
            try {
                recording.translate(
                    (sourceLocation[0] - hostLocation[0] - bounds.left + inset - source.scrollX).toFloat(),
                    (sourceLocation[1] - hostLocation[1] - bounds.top + inset - source.scrollY).toFloat()
                )
                source.draw(recording)
            } finally {
                blur.endRecording()
            }
        }

        override fun onBoundsChange(bounds: android.graphics.Rect) {
            tint.bounds = bounds
            val radius = bounds.height() / 2f
            clip.reset()
            clip.addRoundRect(android.graphics.RectF(bounds), radius, radius, Path.Direction.CW)
        }

        override fun setAlpha(alpha: Int) { tint.alpha = alpha }
        override fun setColorFilter(colorFilter: ColorFilter?) { tint.colorFilter = colorFilter }
        @Suppress("DEPRECATION")
        override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
    }

    private companion object {
        const val OVERLAY_HOST_ID = 0x7f0a4646
        const val CONVERSATION_LIST_ID = 0x7f0a4647
        const val BANNER_ROW_ID = 0x7f0a4e54
        const val BANNER_LABEL_ID = 0x7f0a331a
        const val BANNER_DIVIDER_ID = 0x7f0a6a96
    }
}
