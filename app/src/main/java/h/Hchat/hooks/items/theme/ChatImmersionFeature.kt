package h.Hchat.hooks.items.theme

import android.app.Activity
import android.content.SharedPreferences
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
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

    override fun onFeatureInit(context: FeatureContext) {
        registerSettingsProvider(ChatImmersionSettingsProvider())
    }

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
        val method = KavaReflector.findMethodRecursive(baseActivity, "onResume")
            ?: run {
                logger("聊天沉浸式：${ChatImmersionFeature.BASE_ACTIVITY} 没有 onResume", null)
                return false
            }
        return runCatching {
            HookRegistry.get().hook(method, ResumeHooker(this))
            installed = true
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

    private fun onActivityResumed(activity: Activity) {
        val decor = activity.window?.decorView as? ViewGroup ?: return
        activeDecors[activity] = WeakReference(decor)
        decor.post {
            runCatching { applyTo(activity, decor) }.onFailure {
                logger("聊天沉浸式：应用失败 (${activity.javaClass.name})", it)
            }
        }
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
        if (activity.isFinishing) return
        val hits = clearBars(activity, decor)
        // 真正的沉浸：状态栏与页面同色、标题栏加同色渐变遮罩，标题文字始终有底色，
        // 不是把栏清成透明让文字直接压在内容上。
        //
        // 取色优先"真采样"：把 decor 在标题栏正下方渲染一行像素出来读。
        // 之前的取色是"找面积最大的不透明背景视图"，但首页/联系人/设置页真正的可见底色
        // 往往在更深一层的列表容器上（或由父容器叠出来的效果），于是状态栏取到的
        // #ededed 与下面内容并不一致，表现为顶部一条明显不同的色带。
        val pageColor = synchronized(sampledColors) { sampledColors[activity] }
            ?: (sampleContentColor(activity, decor) ?: pageBackgroundColor(activity, decor))
                .also { color -> synchronized(sampledColors) { sampledColors[activity] = color } }
        val chatPage = isChattingPage(activity, decor)
        applyStatusBar(activity, pageColor)
        if (!chatPage) {
            applyTitleScrim(activity, decor, pageColor)
        }
        // 聊天页「独立沉浸」：不铺标题遮罩，标题栏与输入面板只做清底，
        // 让壁纸/内容直接透到状态栏，不需要先开「全局背景」。
        if (globalBackgroundActive()) {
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
                "（#${Integer.toHexString(pageColor and 0xFFFFFF)}，取色=$colorSource）；" +
                "标题遮罩=" + (if (chatPage) "跳过（让壁纸透出）" else "已应用") +
                "；页面背景层=" +
                (if (globalBackgroundActive()) "已透明（全局背景已开启）" else "保留（全局背景未开启）")
        )
    }

    /**
     * 是否为聊天页。
     *
     * 聊天页的沉浸与其它页面不同：它自带壁纸层（`ChattingImageBGView`），不能再铺
     * 同色渐变遮罩——铺了就把壁纸盖住，看起来像"顶部一条死板的色带"。所以这里识别
     * 聊天页，改为"只清底、不遮罩、状态栏取壁纸色"的独立沉浸。
     */
    private fun isChattingPage(activity: Activity, decor: ViewGroup): Boolean {
        if (activity.javaClass.name.startsWith("com.tencent.mm.ui.chatting.")) return true
        var found = false
        traverse(decor) { view ->
            if (found) return@traverse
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
     * 真采样：把 decor 在「标题栏底部下方几像素」处渲染成 1 行像素，直接读颜色。
     *
     * 为什么不用"面积最大的不透明背景视图"：首页/联系人/设置页的可见底色常常是
     * 列表容器叠在父容器上的效果，最大面积的那个视图取到的颜色与真正显示出来的
     * 颜色并不一致，结果状态栏/标题遮罩与下面内容之间出现一条色带。
     *
     * 成本控制：只画 4x1 的位图、并用 canvas.translate 把目标行移到 y=0，
     * 由 Skia 按 clip 丢弃大部分绘制；每次 onResume 只做一次，失败即回退旧逻辑。
     */
    private fun sampleContentColor(activity: Activity, decor: ViewGroup): Int? {
        return runCatching {
            if (decor.width <= 0 || decor.height <= 0) return null
            val decorLocation = IntArray(2)
            decor.getLocationOnScreen(decorLocation)
            val screenHeight = activity.resources.displayMetrics.heightPixels
            val probe = titleBarBottomOnScreen(decor, screenHeight)?.plus(6)
                ?: (decorLocation[1] + decor.statusBarHeightApprox() + 24)
            val localY = probe - decorLocation[1]
            if (localY <= 0 || localY >= decor.height) return null
            val bitmap = android.graphics.Bitmap.createBitmap(
                4, 1, android.graphics.Bitmap.Config.ARGB_8888
            )
            try {
                val canvas = android.graphics.Canvas(bitmap)
                canvas.translate(-(decor.width / 2f - 2f), -localY.toFloat())
                decor.draw(canvas)
                val color = bitmap.getPixel(2, 0)
                if (Color.alpha(color) < 0xF0) return null
                colorSource = "pixel@${localY}"
                color
            } finally {
                bitmap.recycle()
            }
        }.getOrNull()
    }

    /** 找到标题栏容器的屏幕底部 y；找不到返回 null。 */
    private fun titleBarBottomOnScreen(decor: ViewGroup, screenHeight: Int): Int? {
        if (screenHeight <= 0) return null
        val location = IntArray(2)
        var bottom: Int? = null
        traverse(decor) { view ->
            if (view.visibility != View.VISIBLE || view.width <= 0 || view.height <= 0) return@traverse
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
     * 给标题栏容器加一层「页面底色 → 透明」的竖向渐变。
     *
     * 上层保持不透明，保证状态栏区域与标题文字有稳定底色；向下渐隐，聊天内容再
     * 从底下透出来，形成滚动沉浸感，而不是整条透明导致标题突兀。
     */
    private fun applyTitleScrim(activity: Activity, decor: ViewGroup, pageColor: Int) {
        val screenHeight = activity.resources.displayMetrics.heightPixels
        if (screenHeight <= 0) return
        val location = IntArray(2)
        traverse(decor) { view ->
            if (view.visibility != View.VISIBLE || view.width <= 0 || view.height <= 0) return@traverse
            view.getLocationOnScreen(location)
            val top = location[1]
            val bottom = top + view.height
            if (ThemeSurfacePolicy.classifyChatBar(view.javaClass.name, top, bottom, screenHeight)
                != ThemeSurfacePolicy.KIND_TITLE_BAR
            ) return@traverse
            // 朋友圈/列表的「下拉刷新圈」通常就挂在这块顶栏容器里。给它铺一层不透明渐变，
            // 刷新指示器就会被自己的背景盖住（表现为“刷新的圈被顶栏遮挡”）。
            if (hostsRefreshIndicator(view)) {
                logOnce("聊天沉浸式：${activity.javaClass.simpleName} 顶栏含下拉刷新指示器，跳过标题遮罩")
                return@traverse
            }
            val opaque = Color.argb(0xFF, Color.red(pageColor), Color.green(pageColor), Color.blue(pageColor))
            val fading = Color.argb(0x8C, Color.red(pageColor), Color.green(pageColor), Color.blue(pageColor))
            val scrim = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, intArrayOf(opaque, fading))
            // 复用同一份 originals：还原时仍然写回微信原始背景。
            synchronized(originals) {
                if (!originals.containsKey(view)) originals[view] = view.background
            }
            runCatching { view.background = scrim }
        }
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
    private fun clearBars(activity: Activity, decor: ViewGroup): Pair<Int, Int> {
        val screenHeight = activity.resources.displayMetrics.heightPixels
        if (screenHeight <= 0) return 0 to 0
        var titleBars = 0
        var footers = 0
        val location = IntArray(2)
        traverse(decor) { view ->
            if (view.visibility != View.VISIBLE || view.width <= 0 || view.height <= 0) {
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
                    // 同 applyTitleScrim：顶栏里挂着下拉刷新指示器时不要动它的背景，
                    // 否则刷新圈会被清成与页面同色而看不见。
                    if (hostsRefreshIndicator(view)) return@traverse
                    ThemeViewSurfaces.clearOpaqueBarContainers(
                        view,
                        originals,
                        context.hostClassLoader()
                    )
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
    }
}

class ChatImmersionSettingsProvider : h.Hchat.ui.SimpleFeatureSettingsProvider(
    ChatImmersionFeature.ID,
    "聊天沉浸式",
    "状态栏与标题栏按页面底色沉浸（渐变过渡），标题文字不再悬空压在内容上",
    h.Hchat.ui.FeatureSettingsProvider.CATEGORY_PRACTICAL
)
