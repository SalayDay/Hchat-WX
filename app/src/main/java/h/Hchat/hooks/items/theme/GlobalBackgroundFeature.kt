package h.Hchat.hooks.items.theme

import android.app.Activity
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.os.Handler
import android.os.Looper
import android.content.SharedPreferences
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.widget.FrameLayout
import android.widget.ImageView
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
 * 全局背景（含预模糊「毛玻璃」）。
 *
 * ## 8.0.80 为什么要改成 `MMFragmentActivity#onResume`
 *
 * 旧实现只挂 `LauncherUI#onResume`，一次性把图铺在 decor 背景上，并把
 * `android.R.id.content` 的直接子 View 清成透明。逆向 8.0.80 后确认这条路走不通：
 *
 * - `LauncherUI` 只是“主界面壳”，四个 tab 在 `MainTabUI`/`HomeUI`/`NewChattingTabUI`
 *   里；切 tab 时 `HomeUI#t(I)`、`MainUI#y0()`、`MoreTabUI#N0()` 会重新
 *   `setBackgroundColor`/`setBackground`，`NewChattingTabUI#h()` 还会
 *   `Window#setBackgroundDrawableResource`，把一次性铺好的图全部盖掉。
 * - `ChattingUI` 是独立 Activity（super=`MMSecDataFragmentActivity`），
 *   自己 `setContentView`，`LauncherUI` 的 decor 背景跟它没有任何关系。
 * - 只清 `content` 一层不够：微信页面普遍是
 *   `content → SwipeBackLayout → EdgeToEdgeWrapperLayout → 页面根布局 → 列表/输入区`
 *   的多层包装，真正的页面底色在第 2～4 层。
 *
 * `com.tencent.mm.ui.MMFragmentActivity` 是 8.0.80 所有页面的公共基类：
 * `LauncherUI#onResume` 直接 `invoke-super MMFragmentActivity#onResume`，
 * `ChattingUI`/`MMActivity` 家族也都从它继承；它自己声明并实现 `onResume`，
 * 类名没有混淆，所以一个 Hook 就能覆盖全部微信页面，不需要猜任何混淆名。
 *
 * ## 绘制方式
 *
 * 不再改窗口背景（那会被微信 `NewChattingTabUI#h()` 覆盖，且没法安全恢复），
 * 而是在 decor 的第 0 层插一张 `ImageView` 当背景层：DecorView 的窗口背景在
 * `onDraw` 阶段绘制，早于子 View，所以我们的背景层永远在它之上、又在内容之下。
 * 关闭开关时把这张 View 移除即可完全恢复。
 *
 * 内容层只清“接近满屏的纯色 ViewGroup”（见 [ThemeSurfacePolicy]），
 * 气泡、按钮、输入框这些叶子控件一律不碰；关开关时全部还原。
 */
class GlobalBackgroundFeature : BaseFeature() {
    private var runtime: GlobalBackgroundRuntime? = null

    override fun featureId(): String = ID

    override fun name(): String = "全局背景"

    override fun settingsProviders(): List<h.Hchat.ui.FeatureSettingsProvider> = listOf(GlobalBackgroundSettingsProvider())

    override fun isEnabled(context: FeatureContext): Boolean = context.configStore().getBoolean(
        ID, KEY_ENABLED, DEFAULT_ENABLED
    )


    override fun onFeatureInstall(context: FeatureContext) {
        // 安装结果一律走 boot 缓冲：功能在启动期安装，而日志采集通常是之后才打开。
        runtime = GlobalBackgroundRuntime(context) { message, throwable ->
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
        const val ID = "global_background"
        const val KEY_ENABLED = "enabled"
        const val KEY_IMAGE = "image_path"
        const val KEY_BLUR = "blur_level"
        const val KEY_DIM = "dim_level"
        const val DEFAULT_ENABLED = false
        const val DEFAULT_BLUR = 2
        const val DEFAULT_DIM = 0
        const val PICK_REQUEST_CODE = 0x484301

        /**
         * 8.0.80 所有页面的公共基类（未混淆）。
         *
         * `LauncherUI#onResume` 直接 `invoke-super MMFragmentActivity#onResume()`；
         * `ChattingUI`/`MMActivity` 家族同样从它继承，所以这里只挂一次就覆盖全部页面。
         */
        const val BASE_ACTIVITY = "com.tencent.mm.ui.MMFragmentActivity"

        /** 模糊档位 → 半径（px 以 dp 计，0 = 不模糊）。 */
        val BLUR_RADII = intArrayOf(0, 6, 14, 26)

        /** 暗化档位 → 黑色蒙版透明度。 */
        val DIM_ALPHAS = intArrayOf(0, 46, 92)
    }
}

private class GlobalBackgroundRuntime(
    private val context: FeatureContext,
    private val logger: (String, Throwable?) -> Unit
) {
    private val prefs = context.configStore().getFeaturePrefs(GlobalBackgroundFeature.ID)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val activeDecors = Collections.synchronizedMap(WeakHashMap<Activity, WeakReference<ViewGroup>>())
    /** 设置页是同 Activity 的 decor 叠层，不会触发 onResume；监听偏好变化直接更新现有页面。 */
    private val settingsListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key !in setOf(
                GlobalBackgroundFeature.KEY_ENABLED,
                GlobalBackgroundFeature.KEY_IMAGE,
                GlobalBackgroundFeature.KEY_BLUR,
                GlobalBackgroundFeature.KEY_DIM
            )
        ) return@OnSharedPreferenceChangeListener
        val current = synchronized(activeDecors) {
            activeDecors.entries.mapNotNull { (activity, ref) -> ref.get()?.let { activity to it } }
        }
        current.forEach { (activity, decor) -> decor.post {
            if (activity.isFinishing || activity.isDestroyed) return@post
            runCatching {
                if (enabled() && HchatAssetStore.exists(context.hostContext(), imagePath())) applyTo(activity, decor)
                else restore(decor, removeBackgroundView(decor))
            }.onFailure { logger("全局背景：设置变化应用失败 (${activity.javaClass.simpleName})", it) }
        } }
    }

    init { prefs.registerOnSharedPreferenceChangeListener(settingsListener) }

    /** 我们自己插进去的背景层；key 是 decor，value 用弱引用避免把 Activity 钉住。 */
    private val backgroundViews =
        Collections.synchronizedMap(WeakHashMap<View, WeakReference<ImageView>>())

    /** 页面容器原始背景：key 是 View，value 不反向引用 key，不会造成泄漏。 */
    private val originalBackgrounds =
        Collections.synchronizedMap(WeakHashMap<View, Drawable?>())

    /** decor → 全局布局监听，弱引用保存（监听器本身由 ViewTreeObserver 强持有）。 */
    private val layoutListeners = Collections.synchronizedMap(
        WeakHashMap<View, WeakReference<ViewTreeObserver.OnGlobalLayoutListener>>()
    )

    /** decor → 已排队一次复应用，避免布局风暴里重复遍历。 */
    private val reapplyScheduled =
        Collections.synchronizedMap(WeakHashMap<View, AtomicBoolean>())

    private var cachedBitmap: Bitmap? = null
    private var cachedKey = ""
    private var installed = false

    fun install(): Boolean {
        ActivityResultBridge.install(context, logger)
        if (installed) return true
        val baseActivity = KavaReflector.loadClass(
            GlobalBackgroundFeature.BASE_ACTIVITY,
            context.hostClassLoader()
        ) ?: run {
            logger("全局背景：找不到 ${GlobalBackgroundFeature.BASE_ACTIVITY}", null)
            return false
        }
        val method = KavaReflector.findMethodRecursive(baseActivity, "onResume")
            ?: run {
                logger("全局背景：${GlobalBackgroundFeature.BASE_ACTIVITY} 没有 onResume", null)
                return false
            }
        return runCatching {
            HookRegistry.get().hook(method, ResumeHooker(this))
            installed = true
            logger(
                "全局背景：已挂载 ${GlobalBackgroundFeature.BASE_ACTIVITY}#onResume，开关 " +
                    "${if (enabled()) "开" else "关"}，背景图=" +
                    (if (HchatAssetStore.exists(context.hostContext(), imagePath())) "已设置" else "未设置") +
                    "（8.0.80：所有页面共用该基类，不再只处理 LauncherUI）",
                null
            )
            true
        }.getOrElse {
            logger("全局背景 Hook 安装失败", it)
            false
        }
    }

    private class ResumeHooker(private val runtime: GlobalBackgroundRuntime) :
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
                logger("全局背景：应用失败 (${activity.javaClass.name})", it)
            }
        }
    }

    fun destroy() {
        installed = false
        prefs.unregisterOnSharedPreferenceChangeListener(settingsListener)
        val snapshot = synchronized(activeDecors) {
            activeDecors.entries.mapNotNull { (_, ref) -> ref.get() }
        }
        val cleanup = Runnable {
            snapshot.forEach { decor ->
                runCatching { restore(decor, removeBackgroundView(decor)) }
            }
            activeDecors.clear()
            cachedBitmap = null
            cachedKey = ""
            originalBackgrounds.clear()
            backgroundViews.clear()
            layoutListeners.clear()
            reapplyScheduled.clear()
        }
        if (Looper.myLooper() == Looper.getMainLooper()) cleanup.run() else mainHandler.post(cleanup)
    }

    private fun enabled(): Boolean =
        prefs.getBoolean(GlobalBackgroundFeature.KEY_ENABLED, GlobalBackgroundFeature.DEFAULT_ENABLED)

    private fun imagePath(): String =
        prefs.getString(GlobalBackgroundFeature.KEY_IMAGE, "").orEmpty()

    private fun applyTo(activity: Activity, decor: ViewGroup) {
        if (!enabled()) {
            restore(decor, removeBackgroundView(decor))
            return
        }
        if (activity.isFinishing) return
        val path = imagePath()
        if (!HchatAssetStore.exists(context.hostContext(), path)) {
            // 开关开着但没图：还原并只提示一次，避免用户以为功能坏了。
            restore(decor, removeBackgroundView(decor))
            logOnce("全局背景：开关已开但未选择背景图，本次不做任何改动")
            return
        }
        val bitmap = render(activity, path) ?: run {
            restore(decor, removeBackgroundView(decor))
            return
        }
        val background = ensureBackgroundView(activity, decor) ?: return
        if (background.tag !== bitmap) {
            background.tag = bitmap
            background.setImageBitmap(bitmap)
        }
        if (background.visibility != View.VISIBLE) background.visibility = View.VISIBLE
        ensureLayoutListener(activity, decor)
        val cleared = ThemeViewSurfaces.clearOpaqueBackdrops(
            activity,
            decor,
            originalBackgrounds,
            context.hostClassLoader()
        )
        logOnce(
            "全局背景：已在 ${activity.javaClass.simpleName} 上生效" +
                "（清理 $cleared 个页面底色容器；切 tab/换页会自动重刷）"
        )
    }

    /**
     * 微信切 tab 时会重新给页面根布局刷底色，所以必须在每次布局后复查一遍。
     *
     * 只在真的发现新的满屏纯色容器时才改 View（见 [ThemeViewSurfaces]），
     * 已经清过的不会重复 `setBackgroundColor`，不会形成“改背景 → 触发布局 → 再改”的循环。
     */
    private fun ensureLayoutListener(activity: Activity, decor: ViewGroup) {
        val existing = synchronized(layoutListeners) { layoutListeners[decor]?.get() }
        if (existing != null) return
        val listener = ViewTreeObserver.OnGlobalLayoutListener {
            if (!enabled()) return@OnGlobalLayoutListener
            scheduleReapply(activity, decor)
        }
        runCatching { decor.viewTreeObserver.addOnGlobalLayoutListener(listener) }
            .onSuccess { layoutListeners[decor] = WeakReference(listener) }
            .onFailure { logger("全局背景：注册布局监听失败", it) }
    }

    private fun scheduleReapply(activity: Activity, decor: ViewGroup) {
        val flag = synchronized(reapplyScheduled) {
            reapplyScheduled.getOrPut(decor) { AtomicBoolean(false) }
        }
        if (!flag.compareAndSet(false, true)) return
        decor.post {
            flag.set(false)
            if (!enabled() || activity.isFinishing) return@post
            runCatching {
                ThemeViewSurfaces.clearOpaqueBackdrops(
                    activity,
                    decor,
                    originalBackgrounds,
                    context.hostClassLoader()
                )
            }
        }
    }

    private fun ensureBackgroundView(activity: Activity, decor: ViewGroup): ImageView? {
        val existing = synchronized(backgroundViews) { backgroundViews[decor]?.get() }
        if (existing != null && existing.parent === decor) return existing
        val view = ImageView(activity).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            isClickable = false
            isFocusable = false
            isFocusableInTouchMode = false
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        return runCatching {
            decor.addView(
                view,
                0,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
            )
            backgroundViews[decor] = WeakReference(view)
            view
        }.getOrElse {
            logger("全局背景：插入背景层失败", it)
            null
        }
    }

    /** @return 是否有背景层被移除。 */
    private fun removeBackgroundView(decor: ViewGroup): Boolean {
        val view = synchronized(backgroundViews) { backgroundViews.remove(decor)?.get() } ?: return false
        if (view.parent === decor) decor.removeView(view)
        return true
    }

    private fun restore(decor: ViewGroup, removedBackground: Boolean) {
        val listener = synchronized(layoutListeners) { layoutListeners.remove(decor)?.get() }
        if (listener != null) {
            runCatching { decor.viewTreeObserver.removeOnGlobalLayoutListener(listener) }
        }
        synchronized(reapplyScheduled) { reapplyScheduled.remove(decor) }
        ThemeViewSurfaces.restoreFor(originalBackgrounds, decor)
        if (removedBackground) decor.requestLayout()
    }

    private val logged = Collections.synchronizedSet(HashSet<String>())

    private fun logOnce(message: String) {
        if (logged.add(message)) logger(message, null)
    }

    /**
     * 生成铺满屏幕的背景位图：先按短边放大裁剪到屏幕比例，再按档位模糊、暗化。
     *
     * 结果按「路径+档位+屏幕尺寸」缓存，切 tab、来回 resume 都不会重复解码。
     * 注意：**不主动 recycle 旧图**，旧图可能仍被某个 Activity 的背景层引用，
     * recycle 之后会抛 "trying to use a recycled bitmap"；交给 GC 回收。
     */
    private fun render(activity: Activity, storedPath: String): Bitmap? {
        val file = HchatAssetStore.resolve(context.hostContext(), storedPath) ?: return null
        val path = file.absolutePath
        val metrics = activity.resources.displayMetrics
        val screenWidth = metrics.widthPixels.coerceAtLeast(1)
        val screenHeight = metrics.heightPixels.coerceAtLeast(1)
        val blurRadius = GlobalBackgroundFeature.BLUR_RADII[
            prefs.getInt(GlobalBackgroundFeature.KEY_BLUR, GlobalBackgroundFeature.DEFAULT_BLUR)
                .coerceIn(0, GlobalBackgroundFeature.BLUR_RADII.size - 1)
        ]
        val dimAlpha = GlobalBackgroundFeature.DIM_ALPHAS[
            prefs.getInt(GlobalBackgroundFeature.KEY_DIM, GlobalBackgroundFeature.DEFAULT_DIM)
                .coerceIn(0, GlobalBackgroundFeature.DIM_ALPHAS.size - 1)
        ]
        val key = "$path|$blurRadius|$dimAlpha|$screenWidth|$screenHeight"
        cachedBitmap?.let { if (cachedKey == key && !it.isRecycled) return it }

        val bitmap = runCatching {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(path, bounds)
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
            var sample = 1
            while (bounds.outWidth / (sample * 2) >= screenWidth &&
                bounds.outHeight / (sample * 2) >= screenHeight
            ) {
                sample *= 2
            }
            val decoded = BitmapFactory.decodeFile(
                path,
                BitmapFactory.Options().apply { inSampleSize = sample }
            ) ?: return null
            var result = centerCrop(decoded, screenWidth, screenHeight)
            if (result !== decoded) decoded.recycle()
            if (blurRadius > 0) {
                val blurred = boxBlur(result, blurRadius)
                if (blurred !== result) result.recycle()
                result = blurred
            }
            if (dimAlpha > 0) {
                val canvas = Canvas(result)
                canvas.drawColor(Color.argb(dimAlpha, 0, 0, 0))
            }
            result
        }.getOrElse {
            logger("生成背景图失败", it)
            null
        } ?: return null

        cachedBitmap = bitmap
        cachedKey = key
        return bitmap
    }

    private fun centerCrop(source: Bitmap, width: Int, height: Int): Bitmap {
        val scale = maxOf(width.toFloat() / source.width, height.toFloat() / source.height)
        val scaledWidth = (source.width * scale).toInt().coerceAtLeast(width)
        val scaledHeight = (source.height * scale).toInt().coerceAtLeast(height)
        val scaled = Bitmap.createScaledBitmap(source, scaledWidth, scaledHeight, true)
        val left = ((scaledWidth - width) / 2).coerceAtLeast(0)
        val top = ((scaledHeight - height) / 2).coerceAtLeast(0)
        val cropped = Bitmap.createBitmap(scaled, left, top, width, height)
        if (cropped !== scaled && scaled !== source) scaled.recycle()
        return cropped
    }

    /** 三次方框模糊近似高斯；背景图只处理一次，用不着更高级的算法。 */
    private fun boxBlur(source: Bitmap, radius: Int): Bitmap {
        if (radius <= 0) return source
        val width = source.width
        val height = source.height
        val pixels = IntArray(width * height)
        source.getPixels(pixels, 0, width, 0, 0, width, height)
        val temp = IntArray(pixels.size)
        repeat(3) {
            blurHorizontal(pixels, temp, width, height, radius)
            blurVertical(temp, pixels, width, height, radius)
        }
        val result = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        result.setPixels(pixels, 0, width, 0, 0, width, height)
        return result
    }

    /** 横向滑动窗口平均，索引 = y * width + x。 */
    private fun blurHorizontal(
        input: IntArray,
        output: IntArray,
        width: Int,
        height: Int,
        radius: Int
    ) {
        val window = radius * 2 + 1
        for (y in 0 until height) {
            val rowStart = y * width
            var r = 0
            var g = 0
            var b = 0
            for (x in -radius..radius) {
                val px = input[rowStart + x.coerceIn(0, width - 1)]
                r += px shr 16 and 0xFF
                g += px shr 8 and 0xFF
                b += px and 0xFF
            }
            for (x in 0 until width) {
                output[rowStart + x] =
                    (0xFF shl 24) or ((r / window) shl 16) or ((g / window) shl 8) or (b / window)
                val out = input[rowStart + (x - radius).coerceIn(0, width - 1)]
                val into = input[rowStart + (x + radius + 1).coerceIn(0, width - 1)]
                r += (into shr 16 and 0xFF) - (out shr 16 and 0xFF)
                g += (into shr 8 and 0xFF) - (out shr 8 and 0xFF)
                b += (into and 0xFF) - (out and 0xFF)
            }
        }
    }

    /** 纵向滑动窗口平均，索引仍是 y * width + x，按列扫。 */
    private fun blurVertical(
        input: IntArray,
        output: IntArray,
        width: Int,
        height: Int,
        radius: Int
    ) {
        val window = radius * 2 + 1
        for (x in 0 until width) {
            var r = 0
            var g = 0
            var b = 0
            for (y in -radius..radius) {
                val px = input[y.coerceIn(0, height - 1) * width + x]
                r += px shr 16 and 0xFF
                g += px shr 8 and 0xFF
                b += px and 0xFF
            }
            for (y in 0 until height) {
                output[y * width + x] =
                    (0xFF shl 24) or ((r / window) shl 16) or ((g / window) shl 8) or (b / window)
                val out = input[(y - radius).coerceIn(0, height - 1) * width + x]
                val into = input[(y + radius + 1).coerceIn(0, height - 1) * width + x]
                r += (into shr 16 and 0xFF) - (out shr 16 and 0xFF)
                g += (into shr 8 and 0xFF) - (out shr 8 and 0xFF)
                b += (into and 0xFF) - (out and 0xFF)
            }
        }
    }
}

/**
 * 页面底色清理的公共实现（全局背景 / 聊天沉浸式共用）。
 *
 * 只处理 `ViewGroup`：气泡、按钮、输入框、壁纸都是叶子控件，清它们的背景会直接
 * 破坏微信界面。清理范围按 [ThemeSurfacePolicy] 的满屏/纯色/深度判定，并且跳过
 * 模块自己注入的 View（ClassLoader 不是宿主的那一份），避免把设置页的 Compose
 * 容器也变透明。
 */
internal object ThemeViewSurfaces {

    fun clearOpaqueBackdrops(
        activity: Activity,
        decor: ViewGroup,
        cleared: MutableMap<View, Drawable?>,
        hostClassLoader: ClassLoader?
    ): Int {
        val content = activity.findViewById<ViewGroup>(android.R.id.content) ?: return 0
        val decorWidth = decor.width
        val decorHeight = decor.height
        if (decorWidth <= 0 || decorHeight <= 0) return 0
        return walk(content, 0, decorWidth, decorHeight, cleared, hostClassLoader)
    }

    private fun walk(
        view: View,
        depth: Int,
        decorWidth: Int,
        decorHeight: Int,
        cleared: MutableMap<View, Drawable?>,
        hostClassLoader: ClassLoader?
    ): Int {
        if (view !is ViewGroup) return 0
        if (view.visibility != View.VISIBLE) return 0
        if (!isHostView(view, hostClassLoader)) return 0
        val background = view.background
        val shouldClear = ThemeSurfacePolicy.shouldClearPageBackground(
            isViewGroup = true,
            hasBackground = background != null,
            backgroundOpacity = background?.opacity ?: ThemeSurfacePolicy.DRAWABLE_TRANSPARENT,
            width = view.width,
            height = view.height,
            decorWidth = decorWidth,
            decorHeight = decorHeight,
            depth = depth,
            isHostClass = true
        )
        var count = 0
        if (shouldClear) {
            clearBackground(view, cleared)
            count++
        } else if (depth > 0 &&
            !ThemeSurfacePolicy.isFullBleed(view.width, view.height, decorWidth, decorHeight)
        ) {
            // 非满屏容器的子树只会更小，直接剪枝，避免每次布局遍历整棵树。
            return 0
        }
        if (depth >= ThemeSurfacePolicy.MAX_DEPTH) return count
        for (index in 0 until view.childCount) {
            count += walk(
                view.getChildAt(index),
                depth + 1,
                decorWidth,
                decorHeight,
                cleared,
                hostClassLoader
            )
        }
        return count
    }

    /** 聊天标题栏/输入面板内部：只清占栏一半面积以上的纯色 ViewGroup。 */
    fun clearOpaqueBarContainers(
        root: View,
        cleared: MutableMap<View, Drawable?>,
        hostClassLoader: ClassLoader?
    ): Int {
        val barWidth = root.width
        val barHeight = root.height
        if (barWidth <= 0 || barHeight <= 0) return 0
        return walkBar(root, barWidth, barHeight, cleared, hostClassLoader)
    }

    private fun walkBar(
        view: View,
        barWidth: Int,
        barHeight: Int,
        cleared: MutableMap<View, Drawable?>,
        hostClassLoader: ClassLoader?
    ): Int {
        if (view !is ViewGroup) return 0
        if (!isHostView(view, hostClassLoader)) return 0
        val background = view.background
        var count = 0
        if (ThemeSurfacePolicy.shouldClearBarContainer(
                isViewGroup = true,
                hasBackground = background != null,
                backgroundOpacity = background?.opacity ?: ThemeSurfacePolicy.DRAWABLE_TRANSPARENT,
                width = view.width,
                height = view.height,
                barWidth = barWidth,
                barHeight = barHeight
            )
        ) {
            clearBackground(view, cleared)
            count++
        }
        for (index in 0 until view.childCount) {
            count += walkBar(view.getChildAt(index), barWidth, barHeight, cleared, hostClassLoader)
        }
        return count
    }

    fun clearBackground(view: View, cleared: MutableMap<View, Drawable?>) {
        val current = view.background
        if (current == null) return
        synchronized(cleared) {
            if (!cleared.containsKey(view)) {
                // View.setBackgroundColor mutates an existing ColorDrawable in place;
                // saving the original reference would therefore save the transparent replacement too.
                val snapshot = runCatching {
                    current.constantState?.newDrawable(view.resources)?.mutate()
                }.getOrNull() ?: when (current) {
                    is ColorDrawable -> ColorDrawable(current.color)
                    else -> null
                }
                // Unknown mutable drawable without ConstantState: leave it untouched rather than corrupt
                // the only copy we would need to restore when the feature is turned off.
                if (snapshot == null) return
                cleared[view] = snapshot
            }
        }
        view.setBackgroundColor(Color.TRANSPARENT)
    }

    /** 只还原属于这个 decor 的 View，避免跨页面误改。 */
    fun restoreFor(cleared: MutableMap<View, Drawable?>, decor: View) {
        val snapshot = synchronized(cleared) { cleared.keys.toList() }
        for (view in snapshot) {
            val owned = try {
                view === decor || view.rootView === decor
            } catch (_: Throwable) {
                false
            }
            if (!owned) continue
            val original = synchronized(cleared) { cleared.remove(view) }
            runCatching { view.background = original }
        }
    }

    fun isHostView(view: View, hostClassLoader: ClassLoader?): Boolean {
        // Hchat 设置页/scrim 是用平台 FrameLayout/View 构建的，ClassLoader 本身无法区分，
        // 因此优先按模块专用 tag 排除，避免把自己的黑色全屏层当成微信内容背景。
        if ((view.tag as? String)?.startsWith("Hchat:") == true) return false
        val loader = view.javaClass.classLoader
        // 框架类没有 ClassLoader；只有模块自己注入的 View 才带着另一份 Loader。
        return loader == null || hostClassLoader == null || loader === hostClassLoader
    }
}
