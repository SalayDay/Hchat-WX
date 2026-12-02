package h.Hchat.hooks.items.theme

import android.app.Activity
import android.content.SharedPreferences
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.view.Window
import android.widget.ProgressBar
import io.github.libxposed.api.XposedInterface
import h.Hchat.event.Events
import h.Hchat.hooks.core.BaseFeature
import h.Hchat.hooks.core.DexInstallScheduler
import h.Hchat.hooks.core.FeatureContext
import h.Hchat.hooks.core.HookRegistry
import h.Hchat.utils.KavaReflector
import java.lang.ref.WeakReference
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 聊天界面沉浸化。
 *
 * ## 8.0.80 旧实现为什么完全看不到变化
 *
 * 1. 旧实现挂的是 `ChattingUI#onResume`。8.0.80 的 `ChattingUI` 只是壳：
 *    它的 `onResume` 只有 141 个 opcode，全是埋点和插件回调，真正的聊天界面在
 *    `ChattingUIFragment` 里（`ChattingUI#onCreate` 先用 `r/p/y_.xml` 放一个透明占位，
 *    再挂 fragment），所以 onResume 不是“聊天气泡/标题栏已经就绪”的可靠时机。
 * 2. 标题栏识别错了层。8.0.80 聊天页标题栏来自资源 `r/p/bb.xml`：
 *    `androidx.appcompat.widget.ActionBarContainer`（id `0x7f0a00d2`）里再套一个
 *    `androidx.appcompat.widget.Toolbar`（id `0x7f0a00ce`，style `?7f0405d2`）。
 *    可见底色在 **Toolbar** 上，旧实现只把外层 ActionBarContainer 清透明，
 *    里面那层照样是实心，所以肉眼看不出变化。
 * 3. 输入面板 `com.tencent.mm.pluginsdk.ui.chat.ChatFooter`（`r/p/ss.xml`，
 *    id `0x7f0a4be6`）自己把背景打在内部子 View 上（`ChatFooter#W1/E/I2/X0/Y0/p2/y2`
 *    等共 26 处 `setBackground*`），只清最外层 ChatFooter 等于没清。
 * 4. 聊天页还有自己的壁纸层 `com.tencent.mm.ui.chatting.ChattingImageBGView`
 *    （`r/p/t2.xml`，id `0x7f0a0f6d`，fill_parent + centerCrop）。即便栏透明了，
 *    看到的也只是这层壁纸，和原来几乎一样，于是“开了没效果”。
 *
 * ## 现在的做法
 *
 * - 和全局背景共用稳定锚点：`com.tencent.mm.ui.MMFragmentActivity#onResume`
 *   （8.0.80 里 `ChattingUI#onResume` 会 `invoke-super MMFragmentActivity#onResume`，
 *   所有微信 Activity 都从它继承，类名未混淆）。
 * - 按“精确类名 + 位置”识别标题栏/输入面板（见 [ThemeSurfacePolicy.classifyChatBar]），
 *   不再用 `contains("ActionBar")` 这种会把 `ActionBarOverlayLayout` 也算进去的粗匹配。
 * - 命中后清理**栏内部**占一半面积以上的纯色 ViewGroup（Toolbar/面板底色），
 *   输入框、按钮这类叶子控件不动。
 * - 只有在「全局背景」开着且真的选了背景图时，才把聊天页壁纸层透明化、
 *   清掉聊天页满屏底色，让背景图透出来；否则保持微信原样，避免把页面变成纯色。
 * - 关闭开关后返回页面即还原，不需要重启微信；日志会明确写出来。
 */
class ChatImmersionFeature : BaseFeature() {
    private var runtime: ChatImmersionRuntime? = null

    override fun featureId(): String = ID

    override fun name(): String = "聊天沉浸式"

    override fun settingsProviders(): List<h.Hchat.ui.FeatureSettingsProvider> = listOf(ChatImmersionSettingsProvider())

    override fun isEnabled(context: FeatureContext): Boolean = context.configStore().getBoolean(
        ID, KEY_ENABLED, DEFAULT_ENABLED
    )


    override fun onFeatureInstall(context: FeatureContext) {
        // 安装结果一律走 boot 缓冲：功能在启动期安装，而日志采集通常是之后才打开。
        runtime = ChatImmersionRuntime(context) { message, throwable ->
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

    private fun logFeatureError(message: String, throwable: Throwable?) {
        logError(message, throwable)
    }

    companion object {
        const val ID = "chat_immersion"
        const val KEY_ENABLED = "enabled"
        const val DEFAULT_ENABLED = false

        /**
         * 8.0.80 所有页面的公共基类；`ChattingUI#onResume` 的第一条指令就是
         * `invoke-super Lcom/tencent/mm/ui/MMFragmentActivity;->onResume()V`。
         */
        const val BASE_ACTIVITY = "com.tencent.mm.ui.MMFragmentActivity"
    }
}

private class ChatImmersionRuntime(
    private val context: FeatureContext,
    private val logger: (String, Throwable?) -> Unit
) {
    private val prefs = context.configStore().getFeaturePrefs(ChatImmersionFeature.ID)
    private val globalBackgroundPrefs =
        context.configStore().getFeaturePrefs(GlobalBackgroundFeature.ID)

    private val originals = Collections.synchronizedMap(WeakHashMap<View, Drawable?>())
    private val originalAlphas = Collections.synchronizedMap(WeakHashMap<View, Float>())
    /** View 背景操作前的 elevation / visibility / stateListAnimator，关闭时原样恢复。 */
    private val originalViewStates = Collections.synchronizedMap(WeakHashMap<View, OriginalViewState>())
    private data class OriginalViewState(
        val elevation: Float,
        val translationZ: Float,
        val visibility: Int,
        val stateListAnimator: android.animation.StateListAnimator?,
        val outlineProvider: android.view.ViewOutlineProvider?,
        val foreground: Drawable?
    )
    /** 系统状态栏「对比度强制」原始值（API 29+）。 */
    private val originalContrastEnforced = Collections.synchronizedMap(WeakHashMap<Activity, Boolean>())
    /** 已输出的顶部占位 View 诊断，避免每帧刷屏。 */
    private val topPlaceholderLogged = Collections.synchronizedSet(HashSet<String>())
    private val layoutListeners = Collections.synchronizedMap(
        WeakHashMap<View, WeakReference<ViewTreeObserver.OnGlobalLayoutListener>>()
    )
    private val reapplyScheduled =
        Collections.synchronizedMap(WeakHashMap<View, AtomicBoolean>())
    private val logged = Collections.synchronizedSet(HashSet<String>())
    /** 本次取色的来源（theme/view/fallback），只用于日志定位。 */
    @Volatile private var colorSource = ""
    /** 原状态栏颜色 / 原图标亮色标记，关闭功能时逐项还原。 */
    private val originalStatusBarColors = Collections.synchronizedMap(WeakHashMap<Activity, Int>())
    private val originalLightStatusBar = Collections.synchronizedMap(WeakHashMap<Activity, Boolean>())
    /** 每个 Activity 的「内容底色」采样结果：onResume 采一次，布局回调复用，避免重复整树渲染。 */
    private val sampledColors = Collections.synchronizedMap(WeakHashMap<Activity, Int>())
    /** Activity decor 被记住后，设置页同 Activity 叠层的偏好变化可以立即应用/还原。 */
    private val activeDecors = Collections.synchronizedMap(WeakHashMap<Activity, WeakReference<ViewGroup>>())
    private val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private val settingsListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        val isImmersionKey = key == ChatImmersionFeature.KEY_ENABLED
        val isBackgroundKey = key == GlobalBackgroundFeature.KEY_ENABLED || key == GlobalBackgroundFeature.KEY_IMAGE
        if (!isImmersionKey && !isBackgroundKey) return@OnSharedPreferenceChangeListener
        val entries = synchronized(activeDecors) { activeDecors.entries.mapNotNull { (activity, ref) ->
            ref.get()?.let { activity to it }
        } }
        entries.forEach { (activity, decor) ->
            decor.post {
                if (activity.isFinishing || activity.isDestroyed) return@post
                runCatching {
                    if (enabled()) applyTo(activity, decor) else restore(activity, decor)
                }.onFailure { logger("聊天沉浸式：设置变化应用失败 (${activity.javaClass.simpleName})", it) }
            }
        }
    }
    private var installed = false

    init {
        prefs.registerOnSharedPreferenceChangeListener(settingsListener)
        globalBackgroundPrefs.registerOnSharedPreferenceChangeListener(settingsListener)
    }

    fun install(): Boolean {
        if (installed) return true
        val baseActivity = KavaReflector.loadClass(
            ChatImmersionFeature.BASE_ACTIVITY,
            context.hostClassLoader()
        ) ?: run {
            logger("聊天沉浸式：找不到 ${ChatImmersionFeature.BASE_ACTIVITY}", null)
            return false
        }
        val resume = KavaReflector.findMethodRecursive(baseActivity, "onResume")
            ?: run {
                logger("聊天沉浸式：${ChatImmersionFeature.BASE_ACTIVITY} 没有 onResume", null)
                return false
            }
        val focusChanged = KavaReflector.findMethodRecursive(baseActivity, "onWindowFocusChanged", java.lang.Boolean.TYPE)
        return runCatching {
            HookRegistry.get().hook(resume, ResumeHooker(this))
            installed = true
            if (focusChanged != null) {
                runCatching { HookRegistry.get().hook(focusChanged, WindowFocusHooker(this)) }
                    .onFailure { logger("聊天沉浸式：窗口焦点 Hook 安装失败", it) }
            }
            logger(
                "聊天沉浸式：已挂载 ${ChatImmersionFeature.BASE_ACTIVITY}#onResume，开关 " +
                    "${if (enabled()) "开" else "关"}；标题栏=ActionBarContainer→Toolbar，" +
                    "输入面板=ChatFooter（8.0.80 已核对，关闭开关后返回页面即恢复，无需重启微信）",
                null
            )
            true
        }.getOrElse {
            logger("聊天沉浸式 Hook 安装失败", it)
            false
        }
    }

    private class ResumeHooker(private val runtime: ChatImmersionRuntime) :
        XposedInterface.Hooker {
        override fun intercept(chain: XposedInterface.Chain): Any? {
            val result = chain.proceed()
            val activity = chain.thisObject as? Activity ?: return result
            runtime.onActivityResumed(activity)
            return result
        }
    }

    private class WindowFocusHooker(private val runtime: ChatImmersionRuntime) : XposedInterface.Hooker {
        override fun intercept(chain: XposedInterface.Chain): Any? {
            val result = chain.proceed()
            val activity = chain.thisObject as? Activity ?: return result
            if (chain.args.firstOrNull() == true) runtime.onWindowFocusChanged(activity)
            return result
        }
    }

    private fun onWindowFocusChanged(activity: Activity) {
        if (!installed || activity.isFinishing || activity.isDestroyed) return
        val decor = activeDecors[activity]?.get() ?: return
        decor.post {
            if (installed) runCatching { applyTo(activity, decor) }
                .onFailure { logger("聊天沉浸式：焦点恢复应用失败", it) }
        }
    }

    private fun onActivityResumed(activity: Activity) {
        val decor = activity.window?.decorView as? ViewGroup ?: return
        activeDecors[activity] = WeakReference(decor)
        decor.post {
            if (!installed) return@post
            runCatching { applyTo(activity, decor) }.onFailure {
                logger("聊天沉浸式：应用失败 (${activity.javaClass.name})", it)
            }
        }
    }

    /**
     * 立即写入窗口级沉浸参数：
     * - statusBarColor 与标题栏同色；
     * - API 29+ 关闭系统「状态栏对比度强制」，去掉自带半透明灰膜；
     * - 关闭开关时逐项还原。
     */
    private fun applyStatusBarImmediately(activity: Activity, window: Window, color: Int?) {
        if (color == null) return
        runCatching {
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
                synchronized(originalContrastEnforced) {
                    if (!originalContrastEnforced.containsKey(activity)) {
                        originalContrastEnforced[activity] = window.isStatusBarContrastEnforced
                    }
                }
                window.isStatusBarContrastEnforced = false
            }
            applyStatusBar(activity, color)
        }.onFailure { logger("聊天沉浸式：状态栏即时同步失败", it) }
    }

    fun destroy() {
        installed = false
        prefs.unregisterOnSharedPreferenceChangeListener(settingsListener)
        globalBackgroundPrefs.unregisterOnSharedPreferenceChangeListener(settingsListener)
        val snapshot = synchronized(activeDecors) {
            activeDecors.entries.mapNotNull { (activity, ref) -> ref.get()?.let { activity to it } }
        }
        val restoreAll = Runnable {
            snapshot.forEach { (activity, decor) -> runCatching { restore(activity, decor) } }
            activeDecors.clear()
            originals.clear()
            originalAlphas.clear()
            layoutListeners.clear()
            reapplyScheduled.clear()
            originalStatusBarColors.clear()
            originalLightStatusBar.clear()
            originalViewStates.clear()
            originalContrastEnforced.clear()
            topPlaceholderLogged.clear()
            sampledColors.clear()
        }
        if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) restoreAll.run()
        else mainHandler.post(restoreAll)
    }

    private fun enabled(): Boolean =
        prefs.getBoolean(ChatImmersionFeature.KEY_ENABLED, ChatImmersionFeature.DEFAULT_ENABLED)

    /** 只有全局背景真的可用时才把聊天页壁纸层也透明化掉。 */
    private fun globalBackgroundActive(): Boolean {
        val enabled = globalBackgroundPrefs.getBoolean(
            GlobalBackgroundFeature.KEY_ENABLED,
            GlobalBackgroundFeature.DEFAULT_ENABLED
        )
        if (!enabled) return false
        val path = globalBackgroundPrefs
            .getString(GlobalBackgroundFeature.KEY_IMAGE, "")
            .orEmpty()
        return HchatAssetStore.exists(context.hostContext(), path)
    }

    private fun applyTo(activity: Activity, decor: ViewGroup) {
        if (!enabled()) {
            restore(activity, decor)
            return
        }
        if (activity.isFinishing || activity.isDestroyed) return
        val window = activity.window ?: return
        val chatPage = isChattingPage(activity, decor)
        // 先在背景尚未被本模块改写前采样顶栏，避免拿到上次缓存的旧沉浸色。
        val titleColor = if (chatPage) sampleChatTitleBarColor(activity, decor) else null
        val pageColor = if (chatPage) {
            titleColor ?: window.statusBarColor.takeIf { Color.alpha(it) == 255 }
                ?: pageBackgroundColor(activity, decor)
        } else if (activity.javaClass.simpleName == "MainSettingsUI") {
            settingsPageColor(activity)
        } else {
            visibleBarColor(activity, decor) ?: pageBackgroundColor(activity, decor)
        }
        val opaqueColor = pageColor or 0xFF000000.toInt()
        if (!chatPage) sampledColors[activity] = opaqueColor
        val hits = applyBars(activity, decor, if (chatPage) titleColor else opaqueColor, flatPage = !chatPage)
        // WeChat owns a status-bar spacer at screen y=0 on both chat and normal pages.
        // Tint it after sampling but before applying window color to avoid the split strip.
        syncTopPlaceholder(activity, decor, opaqueColor)
        applyStatusBarImmediately(activity, window, opaqueColor)
        val backgroundActive = globalBackgroundActive()
        if (backgroundActive) {
            if (chatPage) hideChatWallpapers(activity, decor)
            ThemeViewSurfaces.clearOpaqueBackdrops(
                activity,
                decor,
                originals,
                context.hostClassLoader()
            )
        }
        ensureLayoutListener(activity, decor)
        logOnce(
            "聊天沉浸式：${activity.javaClass.simpleName} 命中标题栏/输入面板 " +
                "${hits.first}/${hits.second} 个；状态栏已按" +
                (if (chatPage) "聊天页独立沉浸" else "页面底色沉浸") +
                "（#${Integer.toHexString(opaqueColor and 0xFFFFFF)}，取色=$colorSource）；" +
                (if (chatPage) "聊天标题栏配色" else "标题栏采用纯色") +
                "；页面背景层=" +
                (if (backgroundActive) "已透明（全局背景已开启）" else "保留（全局背景未开启）")
        )
    }

    /** 聊天页以标题栏为取色基准，聊天壁纸仍由全局背景设置决定。 */
    private fun isChattingPage(activity: Activity, decor: ViewGroup): Boolean {
        if (activity.javaClass.name.startsWith("com.tencent.mm.ui.chatting.")) return true
        var found = false
        traverse(decor) { view ->
            if (found || !view.isShown) return@traverse
            val name = view.javaClass.name
            if (name == "com.tencent.mm.ui.chatting.ChattingImageBGView" ||
                name.contains("ChattingUI") ||
                name.contains("ChattingLayout")
            ) {
                found = true
            }
        }
        return found
    }

    /**
     * 微信自带的状态栏占位 View 位于屏幕坐标 y=0，高度通常等于系统 status bar inset。
     * 只命中高度接近状态栏、顶边精确位于 y=0 的视图，并保留原始状态供关闭时恢复。
     */
    private fun syncTopPlaceholder(activity: Activity, decor: ViewGroup, pageColor: Int) {
        val expected = if (android.os.Build.VERSION.SDK_INT >= 30) {
            decor.rootWindowInsets?.getInsets(android.view.WindowInsets.Type.statusBars())?.top
        } else {
            null
        } ?: decor.statusBarHeightApprox()
        if (expected <= 0) return
        val minHeight = (expected * 0.65f).toInt().coerceAtLeast(1)
        val maxHeight = (expected * 1.45f).toInt().coerceAtLeast(minHeight)
        val location = IntArray(2)
        traverse(decor) { view ->
            if (view === decor || !view.isShown || view.width <= 0 || view.height !in minHeight..maxHeight) {
                return@traverse
            }
            view.getLocationOnScreen(location)
            if (location[1] != 0) return@traverse
            val name = view.javaClass.name
            val simpleName = view.javaClass.simpleName
            val namedSpacer = simpleName.contains("StatusBar", true) ||
                simpleName.contains("FitSystemWindow", true) ||
                simpleName.contains("StatusBarHeight", true)
            val hasSolidBackground = (view.background as? ColorDrawable)?.let { Color.alpha(it.color) >= 0xF0 } == true
            // 类名优先；微信改名后的匿名占位可能既没有语义类名、背景也不是纯色
            // （渐变/半透明）。此时退化为「y=0 + 状态栏高度 + 满宽 + 非容器」的几何判定，
            // 否则占位 View 不会被染色，切 tab 后就会和 statusBarColor 出现色差断层。
            val geometryMatch = !(view is ViewGroup) &&
                view.width >= decor.width * 0.95f &&
                view.height <= maxHeight
            if (!namedSpacer && !hasSolidBackground && !geometryMatch) return@traverse
            if (view.width < decor.width * 0.8f || view.isClickable) return@traverse
            if (!namedSpacer && view is ViewGroup && view.childCount != 0) return@traverse
            tintTopSurface(view, pageColor)
            dropDividerBelow(view)
            if (topPlaceholderLogged.add(name)) {
                logger(
                    "聊天沉浸式：已同步顶部占位 View ${view.javaClass.name}（y=0 h=${view.height} " +
                        "statusBar=$expected 色=#${Integer.toHexString(pageColor and 0xFFFFFF)}）",
                    null
                )
            }
        }
    }

    /** Clear toolbar shadow/foreground divider; original outline and foreground are restored later. */
    private fun clearBarShadow(view: View) {
        rememberViewState(view)
        runCatching {
            view.elevation = 0f
            view.translationZ = 0f
            view.stateListAnimator = null
            view.outlineProvider = null
            view.foreground = null
        }.onFailure { logger("聊天沉浸式：清除顶栏阴影失败 (${view.javaClass.name})", it) }
    }

    private fun rememberViewState(view: View) {
        synchronized(originals) {
            if (!originals.containsKey(view)) originals[view] = view.background
        }
        synchronized(originalViewStates) {
            if (!originalViewStates.containsKey(view)) {
                originalViewStates[view] = OriginalViewState(
                    elevation = view.elevation,
                    translationZ = view.translationZ,
                    visibility = view.visibility,
                    stateListAnimator = view.stateListAnimator,
                    outlineProvider = view.outlineProvider,
                    foreground = view.foreground
                )
            }
        }
    }

    /** 把标题栏内部面积足够大的纯色容器同步成顶栏色，不清成透明留下子视图色块。 */
    private fun tintOpaqueBarContainers(root: View, color: Int) {
        val barWidth = root.width
        val barHeight = root.height
        if (barWidth <= 0 || barHeight <= 0) return
        fun visit(view: View) {
            if (view !is ViewGroup || view.visibility != View.VISIBLE) return
            val bg = view.background
            if (bg != null && bg.opacity == android.graphics.PixelFormat.OPAQUE &&
                view.width > 0 && view.height > 0 &&
                view.width.toLong() * view.height * 2 >= barWidth.toLong() * barHeight
            ) {
                tintTopSurface(view, color)
            }
            for (i in 0 until view.childCount) visit(view.getChildAt(i))
        }
        visit(root)
    }

    private fun tintTopSurface(view: View, color: Int) {
        rememberViewState(view)
        // Assign a new drawable so the cached original is never mutated in place.
        if ((view.background as? ColorDrawable)?.color != color) view.background = ColorDrawable(color)
        if (view.stateListAnimator != null) view.stateListAnimator = null
        if (view.elevation != 0f) view.elevation = 0f
        if (view.translationZ != 0f) view.translationZ = 0f
    }

    /** 隐藏紧贴栏底的纯色细线，保留其在布局里的空间。 */
    private fun dropDividerBelow(bar: View) {
        val parent = bar.parent as? ViewGroup ?: return
        val maxDivider = (2f * bar.resources.displayMetrics.density).toInt().coerceAtLeast(1)
        for (index in 0 until parent.childCount) {
            val child = parent.getChildAt(index)
            if (child.visibility != View.VISIBLE || child.isClickable || child is ViewGroup) continue
            if (child.height !in 1..maxDivider || child.width < bar.width * 0.8f) continue
            if (child.top !in bar.bottom - maxDivider..bar.bottom || child.background !is ColorDrawable) continue
            rememberViewState(child)
            child.visibility = View.INVISIBLE
        }
    }

    /**
     * 在聊天页标题栏容器上直接取可见像素；优先读纯色背景，否则软件渲染容器中心点。
     * 必须在 applyBars 之前执行，避免采到已替换的背景。
     */
    private fun sampleChatTitleBarColor(activity: Activity, decor: ViewGroup): Int? {
        val screenHeight = activity.resources.displayMetrics.heightPixels
        if (screenHeight <= 0) return null
        val location = IntArray(2)
        var result: Int? = null
        var toolbarFound = false
        traverse(decor) { view ->
            if (toolbarFound || !view.isShown || view.width <= 0 || view.height <= 0) return@traverse
            val toolbar = view.javaClass.name == ThemeSurfacePolicy.APPCOMPAT_TOOLBAR
            if (result != null && !toolbar) return@traverse
            view.getLocationOnScreen(location)
            val top = location[1]
            val bottom = top + view.height
            if (ThemeSurfacePolicy.classifyChatBar(view.javaClass.name, top, bottom, screenHeight)
                != ThemeSurfacePolicy.KIND_TITLE_BAR) return@traverse
            val direct = (view.background as? ColorDrawable)?.color
            if (direct != null && Color.alpha(direct) >= 0xF0) {
                colorSource = "chat-title:${view.javaClass.simpleName}"
                result = direct or 0xFF000000.toInt()
                toolbarFound = toolbar
            }
        }
        return result
    }

    /**
     * 读取当前**真正显示在最上层**的标题栏纯色，取代原来的 pixel@y 像素采样。
     *
     * 像素采样在深色模式下会读到过渡帧的 #d3d3d3，且每次 onResume 都要软件渲染一次
     * decor；这里改为只读 `ColorDrawable`：命中第一个可见的 `ActionBarContainer` /
     * `Toolbar` 即可，取不到就交给调用方按深浅色常量兜底，颜色绝对稳定、零闪烁。
     */
    private fun visibleBarColor(activity: Activity, decor: ViewGroup): Int? {
        val location = IntArray(2)
        var best: Int? = null
        var bestTop = Int.MAX_VALUE
        traverse(decor) { view ->
            if (view === decor || !view.isShown || view.visibility != View.VISIBLE) return@traverse
            if (view.width <= 0 || view.height <= 0) return@traverse
            val name = view.javaClass.name
            val isBar = name == ThemeSurfacePolicy.APPCOMPAT_TOOLBAR ||
                name.endsWith("ActionBarContainer")
            if (!isBar) return@traverse
            val color = (view.background as? ColorDrawable)?.color ?: return@traverse
            if (Color.alpha(color) < 0xF0) return@traverse
            view.getLocationOnScreen(location)
            if (location[1] < bestTop) {
                bestTop = location[1]
                best = color or 0xFF000000.toInt()
            }
        }
        val found = best
        if (found != null) {
            colorSource = "bar:${activity.javaClass.simpleName}"
            return found
        }
        val night = (activity.resources.configuration.uiMode and
            Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
        colorSource = "solid-fallback:${if (night) "dark" else "light"}"
        return if (night) DARK_BAR else LIGHT_PAGE
    }

    /** 找到标题栏容器的屏幕底部 y；找不到返回 null。 */
    private fun titleBarBottomOnScreen(decor: ViewGroup, screenHeight: Int): Int? {
        if (screenHeight <= 0) return null
        val location = IntArray(2)
        var bottom: Int? = null
        traverse(decor) { view ->
            if (!view.isShown || view.visibility != View.VISIBLE ||
                view.width <= 0 || view.height <= 0
            ) return@traverse
            view.getLocationOnScreen(location)
            val top = location[1]
            val viewBottom = top + view.height
            if (ThemeSurfacePolicy.classifyChatBar(view.javaClass.name, top, viewBottom, screenHeight)
                != ThemeSurfacePolicy.KIND_TITLE_BAR
            ) return@traverse
            if (bottom == null || viewBottom > bottom!!) bottom = viewBottom
        }
        return bottom
    }

    /** 状态栏高度（拿不到就按 0 处理）。 */
    private fun View.statusBarHeightApprox(): Int {
        val resources = context?.resources ?: return 0
        val id = resources.getIdentifier("status_bar_height", "dimen", "android")
        return if (id > 0) resources.getDimensionPixelSize(id) else 0
    }

    /**
     * 取“页面内容区”的底色，作为状态栏与标题遮罩的颜色。
     *
     * 关键点：要和**下方内容**同一个取色，而不是拿主题色另配一条。
     * 之前优先用主题 `windowBackground`，深色模式下它常常是 #303030，
     * 而内容区是更深的 #191919，于是顶部一条明显比内容亮，看着“没连成一片”。
     *
     * 现在的顺序：
     * 1. 遍历 DecorView，取“面积最大的不透明纯色背景视图”，跳过标题栏本身；
     * 2. 取不到再读主题 `windowBackground`；
     * 3. 最后按深色模式回退。
     */
    private fun settingsPageColor(activity: Activity): Int {
        val content = activity.findViewById<ViewGroup>(android.R.id.content)
        for (view in listOfNotNull(content?.getChildAt(0), content)) {
            val current = view.background as? ColorDrawable
            val saved = originals[view] as? ColorDrawable
            val color = current?.color?.takeIf { Color.alpha(it) == 255 }
                ?: saved?.color?.takeIf { Color.alpha(it) == 255 }
                ?: continue
            colorSource = "settings-root:${view.javaClass.simpleName}"
            return color
        }
        val nightMode = activity.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK
        colorSource = "settings-fallback"
        return if (nightMode == Configuration.UI_MODE_NIGHT_YES) 0xFF111111.toInt() else LIGHT_PAGE
    }

    private fun pageBackgroundColor(activity: Activity, decor: ViewGroup): Int {
        val screenHeight = activity.resources.displayMetrics.heightPixels
        val location = IntArray(2)
        var best: Int? = null
        var bestView: View? = null
        var bestArea = 0L
        traverse(decor) { view ->
            // 不把 decor 本身、隐藏页、透明过渡层或 Hchat 自己的全屏设置遮罩当作内容底色。
            if (view === decor || !view.isShown || view.alpha < 0.85f || isModuleOverlay(view)) return@traverse
            if (view.width <= 0 || view.height <= 0 || view.height < screenHeight * 0.3f) return@traverse
            val color = (view.background as? ColorDrawable)?.color ?: return@traverse
            if (Color.alpha(color) < 0xF0) return@traverse
            // 跳过标题栏自己：用标题栏的颜色去配标题栏，只会把原来的断层固化下来。
            view.getLocationOnScreen(location)
            val kind = ThemeSurfacePolicy.classifyChatBar(
                view.javaClass.name,
                location[1],
                location[1] + view.height,
                screenHeight
            )
            if (kind == ThemeSurfacePolicy.KIND_TITLE_BAR) return@traverse
            val area = view.width.toLong() * view.height
            if (area > bestArea) {
                bestArea = area
                best = color
                bestView = view
            }
        }
        best?.let {
            val sourceView = bestView
            colorSource = "content:${sourceView?.javaClass?.simpleName ?: "?"}" +
                ":id=${sourceView?.id ?: View.NO_ID}"
            return it
        }
        val themed = runCatching {
            val typed = activity.theme.obtainStyledAttributes(intArrayOf(android.R.attr.windowBackground))
            val drawable = typed.getDrawable(0)
            typed.recycle()
            (drawable as? ColorDrawable)?.color
        }.getOrNull()
        if (themed != null && Color.alpha(themed) >= 0xF0) {
            colorSource = "theme"
            return themed
        }
        val night = (activity.resources.configuration.uiMode and
            Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
        colorSource = "fallback"
        return if (night) DARK_PAGE else LIGHT_PAGE
    }

    /**
     * 判断这块「顶栏」里是否挂着下拉刷新指示器。
     *
     * 朋友圈（SnsTimelineUI）和若干列表页把刷新圈放在顶栏容器内部；沉浸式为了连通
     * 状态栏，会给顶栏铺一层不透明渐变、或把顶栏背景清透明。两种处理都会让刷新圈
     * 被盖住（用户看到的就是“刷新的圈被顶栏遮挡”）。这类容器直接跳过即可。
     */
    private fun hostsRefreshIndicator(root: View): Boolean {
        var found = false
        fun scan(view: View, depth: Int) {
            if (found || depth > 4) return
            if (view is ProgressBar) {
                found = true
                return
            }
            val name = view.javaClass.name
            if (name.contains("Refresh", ignoreCase = true) ||
                name.contains("PullDown", ignoreCase = true)
            ) {
                found = true
                return
            }
            if (view is ViewGroup) {
                for (index in 0 until view.childCount) {
                    scan(view.getChildAt(index), depth + 1)
                    if (found) return
                }
            }
        }
        scan(root, 0)
        return found
    }

    /** 状态栏跟页面同色，并按底色深浅切换图标亮暗，避免白底白字。 */
    private fun applyStatusBar(activity: Activity, pageColor: Int) {
        val window: Window = activity.window ?: return
        synchronized(originalStatusBarColors) {
            if (!originalStatusBarColors.containsKey(activity)) {
                originalStatusBarColors[activity] = window.statusBarColor
            }
        }
        runCatching { window.statusBarColor = pageColor }
        val light = isLightColor(pageColor)
        val decor = window.decorView ?: return
        val flag = View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR
        val current = decor.systemUiVisibility
        synchronized(originalLightStatusBar) {
            if (!originalLightStatusBar.containsKey(activity)) {
                originalLightStatusBar[activity] = current and flag != 0
            }
        }
        runCatching {
            decor.systemUiVisibility = if (light) current or flag else current and flag.inv()
        }
    }

    private fun restoreStatusBar(activity: Activity) {
        val window = activity.window ?: return
        val color = synchronized(originalStatusBarColors) { originalStatusBarColors.remove(activity) }
        if (color != null) runCatching { window.statusBarColor = color }
        val light = synchronized(originalLightStatusBar) { originalLightStatusBar.remove(activity) }
        if (light != null) {
            val decor = window.decorView ?: return
            val flag = View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR
            val current = decor.systemUiVisibility
            runCatching {
                decor.systemUiVisibility = if (light) current or flag else current and flag.inv()
            }
        }
    }

    private fun isLightColor(color: Int): Boolean {
        val gray = 0.299 * Color.red(color) + 0.587 * Color.green(color) + 0.114 * Color.blue(color)
        return gray > 160
    }

    /** @return 标题栏 / 输入面板 命中的栏数量。 */
    private fun applyBars(
        activity: Activity,
        decor: ViewGroup,
        titleColor: Int?,
        flatPage: Boolean
    ): Pair<Int, Int> {
        val screenHeight = activity.resources.displayMetrics.heightPixels
        if (screenHeight <= 0) return 0 to 0
        var titleBars = 0
        var footers = 0
        val location = IntArray(2)
        traverse(decor) { view ->
            // 只处理当前真正显示在最上层的标题栏：LauncherUI 会把首页与聊天页的
            // ActionBar 都留在树里（只是隐藏），不过滤就会出现「命中 4/1 个」的假计数，
            // 并把颜色写到用户看不见的那一条上。
            if (!view.isShown || view.visibility != View.VISIBLE ||
                view.width <= 0 || view.height <= 0 || view.alpha < 0.85f
            ) {
                return@traverse
            }
            view.getLocationOnScreen(location)
            val top = location[1]
            val bottom = top + view.height
            when (ThemeSurfacePolicy.classifyChatBar(
                view.javaClass.name,
                top,
                bottom,
                screenHeight
            )) {
                ThemeSurfacePolicy.KIND_TITLE_BAR -> {
                    if (titleColor == null || hostsRefreshIndicator(view)) return@traverse
                    tintOpaqueBarContainers(view, titleColor)
                    tintTopSurface(view, titleColor)
                    dropDividerBelow(view)
                    if (flatPage) {
                        clearBarShadow(view)
                        val parent = view.parent as? ViewGroup
                        if (parent != null && parent !== decor && parent.isShown &&
                            parent.id != android.R.id.content && !hostsRefreshIndicator(parent)
                        ) {
                            clearBarShadow(parent)
                            if (parent.height <= view.height * 2) {
                                tintTopSurface(parent, titleColor)
                                dropDividerBelow(parent)
                            }
                        }
                    }
                    titleBars++
                }
                ThemeSurfacePolicy.KIND_FOOTER -> {
                    ThemeViewSurfaces.clearOpaqueBarContainers(
                        view,
                        originals,
                        context.hostClassLoader()
                    )
                    footers++
                }
            }
        }
        return titleBars to footers
    }

    /**
     * 聊天页壁纸层是 `ImageView`（`ChattingImageBGView`），清背景没用，只能把
     * alpha 降到 0；关闭功能时按记录恢复原 alpha。
     */
    private fun hideChatWallpapers(activity: Activity, decor: ViewGroup) {
        traverse(decor) { view ->
            if (!ThemeSurfacePolicy.shouldHideChatWallpaper(view.javaClass.name)) return@traverse
            if (view.alpha == 0f) return@traverse
            synchronized(originalAlphas) {
                if (!originalAlphas.containsKey(view)) originalAlphas[view] = view.alpha
            }
            view.alpha = 0f
        }
    }

    private fun ensureLayoutListener(activity: Activity, decor: ViewGroup) {
        val existing = synchronized(layoutListeners) { layoutListeners[decor]?.get() }
        if (existing != null) return
        val listener = ViewTreeObserver.OnGlobalLayoutListener {
            if (!enabled()) return@OnGlobalLayoutListener
            scheduleReapply(activity, decor)
        }
        runCatching { decor.viewTreeObserver.addOnGlobalLayoutListener(listener) }
            .onSuccess { layoutListeners[decor] = WeakReference(listener) }
            .onFailure { logger("聊天沉浸式：注册布局监听失败", it) }
    }

    private fun scheduleReapply(activity: Activity, decor: ViewGroup) {
        val flag = synchronized(reapplyScheduled) {
            reapplyScheduled.getOrPut(decor) { AtomicBoolean(false) }
        }
        if (!flag.compareAndSet(false, true)) return
        decor.post {
            flag.set(false)
            if (!enabled() || activity.isFinishing) return@post
            runCatching { applyTo(activity, decor) }
        }
    }

    private fun restore(activity: Activity, decor: ViewGroup) {
        restoreStatusBar(activity)
        // 恢复系统状态栏「对比度强制」原值。
        val window = activity.window
        // 占位/分隔 View 的背景由 ThemeViewSurfaces.restoreFor 还原；此处恢复 elevation、
        // visibility 与 stateListAnimator，确保关闭开关后微信阴影/分割线行为也恢复原状。
        val viewStates = synchronized(originalViewStates) {
            originalViewStates.entries.mapNotNull { entry ->
                val view = entry.key
                val owned = runCatching { view === decor || view.rootView === decor }.getOrDefault(false)
                if (owned) (view to entry.value) else null
            }.also { entries -> entries.forEach { originalViewStates.remove(it.first) } }
        }
        for ((view, state) in viewStates) {
            runCatching {
                view.elevation = state.elevation
                view.translationZ = state.translationZ
                view.visibility = state.visibility
                view.stateListAnimator = state.stateListAnimator
                view.outlineProvider = state.outlineProvider
                view.foreground = state.foreground
            }
        }
        val contrast = synchronized(originalContrastEnforced) { originalContrastEnforced.remove(activity) }
        if (contrast != null && window != null && android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
            runCatching { window.isStatusBarContrastEnforced = contrast }
        }
        // 记住的采样色只在本次停留期间有效：页面可能换了主题/背景，下次进来要重新采。
        synchronized(sampledColors) { sampledColors.remove(activity) }
        val listener = synchronized(layoutListeners) { layoutListeners.remove(decor)?.get() }
        if (listener != null) {
            runCatching { decor.viewTreeObserver.removeOnGlobalLayoutListener(listener) }
        }
        synchronized(reapplyScheduled) { reapplyScheduled.remove(decor) }
        ThemeViewSurfaces.restoreFor(originals, decor)
        val alphas = synchronized(originalAlphas) { originalAlphas.keys.toList() }
        for (view in alphas) {
            val owned = try {
                view === decor || view.rootView === decor
            } catch (_: Throwable) {
                false
            }
            if (!owned) continue
            val alpha = synchronized(originalAlphas) { originalAlphas.remove(view) } ?: continue
            runCatching { view.alpha = alpha }
        }
    }

    private fun isModuleOverlay(view: View): Boolean =
        (view.tag as? String)?.startsWith("Hchat:") == true

    private fun traverse(root: View, visitor: (View) -> Unit) {
        // Hchat 设置页与切页 scrim 叠在微信 decor 上，不能参与微信内容取色或被清背景。
        if (isModuleOverlay(root)) return
        visitor(root)
        if (root is ViewGroup) {
            for (index in 0 until root.childCount) {
                traverse(root.getChildAt(index), visitor)
            }
        }
    }

    private fun logOnce(message: String) {
        if (logged.add(message)) logger(message, null)
    }

    private companion object {
        /** 微信浅色页面底色（#EDEDED）与深色页面底色（#191919）。 */
        const val LIGHT_PAGE = 0xFFEDEDED.toInt()
        const val DARK_PAGE = 0xFF191919.toInt()
    /** 深色顶栏兜底色：比内容更暗，避免状态栏出现亮灰断层。 */
    const val DARK_BAR = 0xFF111111.toInt()
    }
}

class ChatImmersionSettingsProvider : h.Hchat.ui.SimpleFeatureSettingsProvider(
    ChatImmersionFeature.ID,
    "聊天沉浸式",
    "状态栏和标题栏使用同一底色",
    h.Hchat.ui.FeatureSettingsProvider.CATEGORY_PRACTICAL
)
