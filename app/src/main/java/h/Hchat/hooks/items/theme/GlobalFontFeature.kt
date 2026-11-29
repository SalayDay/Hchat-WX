package h.Hchat.hooks.items.theme

import android.app.Activity
import android.content.SharedPreferences
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.fonts.Font
import android.graphics.fonts.FontFamily
import android.os.Build
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import io.github.libxposed.api.XposedInterface
import h.Hchat.event.Events
import h.Hchat.hooks.core.BaseFeature
import h.Hchat.hooks.core.DexInstallScheduler
import h.Hchat.hooks.core.FeatureContext
import h.Hchat.hooks.core.HookRegistry
import h.Hchat.preferences.HotConfig
import h.Hchat.utils.KavaReflector
import java.lang.ref.WeakReference
import java.util.Collections
import java.util.IdentityHashMap
import java.util.WeakHashMap
import java.util.concurrent.ConcurrentHashMap

/**
 * 全局字体与字重。
 *
 * 8.0.80 事实（dexsql 核对）：
 * - 245 处 `TextView#setTypeface(Typeface)`、61 处 `(Typeface,int)`；
 * - 另有 97 处直接 `Paint#setTypeface`，自绘文本完全绕过 TextView；
 * - `TextView#setTypeface(tf, style)` 内部会回调一次单参 `setTypeface(tf)`，
 *   因此必须做重入保护，否则刚拼好的字重/斜体又被内层裸字体覆盖。
 *
 * 因此这里同时挂 `TextView` 两个重载与 `Paint#setTypeface`，并在 Activity 恢复时
 * 刷新已经创建好的控件；缓存键同时包含“字体来源 / 字重 / style”，不会串字形。
 */
class GlobalFontFeature : BaseFeature() {
    private var runtime: GlobalFontRuntime? = null

    override fun featureId(): String = ID

    override fun name(): String = "全局字体"

    override fun onFeatureInit(context: FeatureContext) {
        registerSettingsProvider(GlobalFontSettingsProvider())
    }

    override fun onFeatureInstall(context: FeatureContext) {
        // 安装结果一律走 boot 缓冲：功能在启动期安装，而日志采集通常是之后才打开。
        runtime = GlobalFontRuntime(context) { message, throwable ->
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
        const val ID = "global_font"
        const val KEY_ENABLED = "enabled"
        const val KEY_FONT = "font_path"
        const val KEY_WEIGHT = "font_weight"
        const val DEFAULT_ENABLED = false
        const val DEFAULT_WEIGHT = 0
        const val PICK_REQUEST_CODE = 0x484302

        /** 字重档位：0 = 不调，其余直接给 Typeface 的 weight 值。 */
        val WEIGHTS = intArrayOf(0, 400, 500, 600, 700)

        /** 微信所有页面的公共基类，用于在页面恢复时刷新已存在的控件。 */
        internal const val HOST_ACTIVITY = "com.tencent.mm.ui.MMActivity"
    }
}

private class GlobalFontRuntime(
    private val context: FeatureContext,
    private val logger: (String, Throwable?) -> Unit
) {
    private val prefs = context.configStore().getFeaturePrefs(GlobalFontFeature.ID)
    private val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private val activeDecors = Collections.synchronizedMap(WeakHashMap<Activity, WeakReference<View>>())
    private val originalTextViewFonts = Collections.synchronizedMap(WeakHashMap<TextView, Typeface>())
    private val originalPaintFonts = Collections.synchronizedMap(WeakHashMap<Paint, Typeface>())
    private val settingsListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key !in setOf(GlobalFontFeature.KEY_ENABLED, GlobalFontFeature.KEY_FONT, GlobalFontFeature.KEY_WEIGHT)) {
            return@OnSharedPreferenceChangeListener
        }
        val roots = synchronized(activeDecors) {
            activeDecors.entries.mapNotNull { (activity, ref) -> ref.get()?.let { activity to it } }
        }
        roots.forEach { (activity, root) -> root.post {
            if (activity.isFinishing || activity.isDestroyed) return@post
            if (enabled()) refreshExisting(root) else restoreExisting()
        } }
    }
    private val cache = ConcurrentHashMap<Long, Typeface>()

    /** 由本功能生成的字体；刷新已有控件时跳过它们，避免反复包裹。 */
    private val ours: MutableSet<Typeface> =
        Collections.synchronizedSet(Collections.newSetFromMap(IdentityHashMap()))

    /** 单参 setTypeface 会被两参重载回调，这里的保护避免把字重/斜体覆盖掉。 */
    private val applying = ThreadLocal<Boolean>()

    @Volatile private var customTypeface: Typeface? = null
    @Volatile private var customPath = ""
    @Volatile private var installLogged = false
    private val replacedOnce = java.util.concurrent.atomic.AtomicBoolean(false)
    private var installed = false

    private val enabledFlag = HotConfig.flag(
        GlobalFontFeature.ID,
        GlobalFontFeature.KEY_ENABLED,
        GlobalFontFeature.DEFAULT_ENABLED
    ) {
        prefs.getBoolean(GlobalFontFeature.KEY_ENABLED, GlobalFontFeature.DEFAULT_ENABLED)
    }

    init { prefs.registerOnSharedPreferenceChangeListener(settingsListener) }

    fun install(): Boolean {
        if (installed) return true
        var hooked = 0
        val plain = KavaReflector.findMethodRecursive(
            TextView::class.java, "setTypeface", Typeface::class.java
        )
        val styled = KavaReflector.findMethodRecursive(
            TextView::class.java, "setTypeface", Typeface::class.java, Integer.TYPE
        )
        val paint = KavaReflector.findMethodRecursive(
            Paint::class.java, "setTypeface", Typeface::class.java
        )
        plain?.let { if (hook(it, TextTypefaceHooker(this))) hooked++ }
        styled?.let { if (hook(it, StyledTypefaceHooker(this))) hooked++ }
        paint?.let { if (hook(it, PaintTypefaceHooker(this))) hooked++ }
        // 页面恢复时刷新已存在的控件（微信在 setContentView 后才创建大量 TextView）。
        val resumeHooked = hookHostActivityResume()
        installed = hooked > 0
        if (installed) {
            logger(
                "全局字体：已挂载 TextView.setTypeface ×${if (plain != null) 1 else 0}" +
                    "+${if (styled != null) 1 else 0}、Paint.setTypeface ×${if (paint != null) 1 else 0}" +
                    "、页面刷新 ${if (resumeHooked) "已挂载" else "未命中"}，" +
                    "开关 ${if (enabledFlag()) "开" else "关"}，" +
                    "字体 ${prefs.getString(GlobalFontFeature.KEY_FONT, "").orEmpty().ifBlank { "未选择" }}，" +
                    "字重 ${currentWeight()}",
                null
            )
        } else {
            logger("全局字体 Hook 未安装", null)
        }
        return installed
    }

    private fun hook(method: java.lang.reflect.Method, hooker: XposedInterface.Hooker): Boolean {
        return runCatching {
            HookRegistry.get().hook(method, hooker)
            true
        }.getOrElse {
            logger("全局字体 Hook 安装失败: ${method.toGenericString()}", it)
            false
        }
    }

    private fun hookHostActivityResume(): Boolean {
        val clazz = KavaReflector.loadClass(GlobalFontFeature.HOST_ACTIVITY, context.hostClassLoader())
            ?: return false
        val onResume = KavaReflector.findMethodRecursive(clazz, "onResume") ?: return false
        return runCatching {
            HookRegistry.get().hook(onResume, ActivityResumeHooker(this))
            true
        }.getOrElse {
            logger("全局字体：页面刷新 Hook 安装失败", it)
            false
        }
    }

    fun destroy() {
        installed = false
        prefs.unregisterOnSharedPreferenceChangeListener(settingsListener)
        restoreExisting()
        activeDecors.clear()
        originalTextViewFonts.clear()
        originalPaintFonts.clear()
        cache.clear()
        ours.clear()
        customTypeface = null
        customPath = ""
        applying.remove()
    }

    private fun enabled(): Boolean = enabledFlag()

    private fun currentWeight(): Int = GlobalFontPolicy.normalizedWeight(
        prefs.getInt(GlobalFontFeature.KEY_WEIGHT, GlobalFontFeature.DEFAULT_WEIGHT),
        GlobalFontFeature.WEIGHTS
    )

    private fun currentFontPath(): String =
        prefs.getString(GlobalFontFeature.KEY_FONT, "").orEmpty()

    /** 返回要替换成的 Typeface；null 表示这次不动（未开启、未选字体且未调字重）。 */
    private fun resolve(original: Typeface?, style: Int): Typeface? {
        val weight = currentWeight()
        val custom = customTypeface()
        if (!GlobalFontPolicy.shouldReplace(custom != null, weight)) return null
        val base = custom ?: original ?: return null
        // 等宽/装饰字体（代码块、表情专用字体）在没导入自定义字体时不替换。
        if (custom == null && (original === Typeface.MONOSPACE || original === Typeface.SERIF)) {
            return null
        }
        val key = GlobalFontPolicy.cacheKey(
            // 不同导入文件必须分开缓存，避免同字重的两个字体串形。
            baseMarker = if (custom != null) currentFontPath().hashCode() else System.identityHashCode(original),
            weight = weight,
            style = style
        )
        cache[key]?.let { return it }
        if (GlobalFontPolicy.shouldEvictCache(cache.size)) cache.clear()
        val built = buildTypeface(base, weight, style)
        ours.add(built)
        cache[key] = built
        return built
    }

    private fun buildTypeface(base: Typeface, weight: Int, style: Int): Typeface {
        val italic = GlobalFontPolicy.targetStyle(style) and Typeface.ITALIC != 0
        if (weight <= 0) {
            // 只改了字体文件：保留原生 style，不再叠加字重。
            return if (italic || GlobalFontPolicy.hasStyle(style)) {
                runCatching { Typeface.create(base, style) }.getOrDefault(base)
            } else {
                base
            }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            runCatching { Typeface.create(base, weight, italic) }.getOrNull()?.let { return it }
        }
        return runCatching {
            Typeface.create(base, if (italic) Typeface.BOLD_ITALIC else Typeface.BOLD)
        }.getOrDefault(base)
    }

    /** 懒加载导入字体；路径变了就重建，并把回退链挂上系统字体。 */
    private fun customTypeface(): Typeface? {
        val path = currentFontPath()
        if (path.isBlank()) return null
        customTypeface?.let { if (customPath == path) return it }
        synchronized(this) {
            customTypeface?.let { if (customPath == path) return it }
            val file = HchatAssetStore.resolve(context.hostContext(), path) ?: run {
                logger("全局字体：素材不可用 $path", null)
                null
            } ?: return null
            val loaded = runCatching {
                val raw = Typeface.createFromFile(file)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    // CustomFallbackBuilder 只接受 FontFamily；把导入字体包成 family 后
                    // 再把系统字体挂成回退，缺字/emoji 才不会变成方块。
                    runCatching {
                        val family = FontFamily.Builder(Font.Builder(file).build()).build()
                        Typeface.CustomFallbackBuilder(family)
                            .setSystemFallback("sans-serif")
                            .build()
                    }.getOrDefault(raw)
                } else {
                    raw
                }
            }.getOrElse {
                logger("加载导入字体失败", it)
                null
            }
            customTypeface = loaded
            customPath = if (loaded != null) path else ""
            return loaded
        }
    }

    /** 页面恢复时记住 decor；设置页同 Activity 改配置也可主动刷新，不必切 Activity。 */
    fun refreshActivity(activity: Activity?) {
        val owner = activity ?: return
        val root = owner.window?.decorView ?: return
        activeDecors[owner] = WeakReference(root)
        if (enabled()) refreshExisting(root) else restoreExisting()
    }

    /** 刷新已有控件：沿用最初原生 Typeface，避免多次更换时把旧模块字体当作新基底。 */
    fun refreshExisting(root: View?) {
        if (root == null) return
        val isEnabled = enabled()
        val custom = if (isEnabled) customTypeface() else null
        val weight = currentWeight()
        val canReplace = isEnabled && GlobalFontPolicy.shouldReplace(custom != null, weight)
        val visited = HashSet<View>()
        val stack = ArrayDeque<View>()
        stack.addLast(root)
        var changed = 0
        while (stack.isNotEmpty() && visited.size < MAX_REFRESH_VIEWS) {
            val view = stack.removeLast()
            if (!visited.add(view)) continue
            if (view is ViewGroup) {
                for (index in 0 until view.childCount) stack.addLast(view.getChildAt(index))
            }
            if (view is TextView) {
                val current = view.typeface
                val original = originalTextViewFonts[view] ?: current
                if (original != null && (current == null || !ours.contains(current))) rememberOriginal(view, original)
                val base = originalTextViewFonts[view] ?: original
                val replacement = if (canReplace && base != null) {
                    runCatching { resolve(base, current?.style ?: base.style) }.getOrNull()
                } else null
                if (replacement != null && current !== replacement) {
                    if (applyToTextView(view, replacement)) changed++
                } else if (!canReplace && base != null && current != base) {
                    if (applyToTextView(view, base)) changed++
                    originalTextViewFonts.remove(view)
                }
            }
        }
        if (!canReplace) restorePaints()
        else if (changed > 0 && replacedOnce.compareAndSet(false, true)) {
            logger("全局字体：已应用到 $changed 个已有控件（首次）", null)
        }
    }

    private fun rememberOriginal(view: TextView, typeface: Typeface) {
        synchronized(originalTextViewFonts) {
            if (!originalTextViewFonts.containsKey(view)) originalTextViewFonts[view] = typeface
        }
    }

    private fun rememberOriginal(paint: Paint, typeface: Typeface) {
        synchronized(originalPaintFonts) {
            if (!originalPaintFonts.containsKey(paint)) originalPaintFonts[paint] = typeface
        }
    }

    /** 关闭或清空字体配置后还原本功能接触过的 TextView / Paint。 */
    private fun restoreExisting() {
        val views = synchronized(originalTextViewFonts) { originalTextViewFonts.entries.map { it.key to it.value } }
        views.forEach { (view, typeface) ->
            runCatching { applyToTextView(view, typeface) }
        }
        originalTextViewFonts.clear()
        restorePaints()
    }

    private fun restorePaints() {
        val paints = synchronized(originalPaintFonts) { originalPaintFonts.entries.map { it.key to it.value } }
        paints.forEach { (paint, typeface) ->
            runCatching { paint.typeface = typeface }
        }
        originalPaintFonts.clear()
    }

    private fun applyToTextView(view: TextView, typeface: Typeface): Boolean {
        val previous = applying.get()
        applying.set(true)
        try {
            view.setTypeface(typeface, view.typeface?.style ?: Typeface.NORMAL)
            return true
        } catch (error: Throwable) {
            logger("刷新控件字体失败", error)
            return false
        } finally {
            if (previous == null) applying.remove() else applying.set(previous)
        }
    }

    private fun isApplying(): Boolean = applying.get() == true

    private class TextTypefaceHooker(private val runtime: GlobalFontRuntime) : XposedInterface.Hooker {
        override fun intercept(chain: XposedInterface.Chain): Any? {
            if (!runtime.enabled() || runtime.isApplying()) return chain.proceed()
            val original = chain.args.getOrNull(0) as? Typeface
            if (original != null && runtime.oursContains(original)) return chain.proceed()
            val view = chain.thisObject as? TextView
            if (view != null && original != null) runtime.rememberOriginal(view, original)
            val replacement = runCatching { runtime.resolve(original, Typeface.NORMAL) }.getOrNull()
                ?: return chain.proceed()
            val args = chain.args.toTypedArray()
            args[0] = replacement
            val previous = runtime.beginApply()
            return try {
                chain.proceed(args)
            } finally {
                runtime.endApply(previous)
            }
        }
    }

    private class StyledTypefaceHooker(private val runtime: GlobalFontRuntime) : XposedInterface.Hooker {
        override fun intercept(chain: XposedInterface.Chain): Any? {
            if (!runtime.enabled() || runtime.isApplying()) return chain.proceed()
            val original = chain.args.getOrNull(0) as? Typeface
            if (original != null && runtime.oursContains(original)) return chain.proceed()
            val view = chain.thisObject as? TextView
            if (view != null && original != null) runtime.rememberOriginal(view, original)
            val style = (chain.args.getOrNull(1) as? Number)?.toInt() ?: Typeface.NORMAL
            val replacement = runCatching { runtime.resolve(original, style) }.getOrNull()
                ?: return chain.proceed()
            val args = chain.args.toTypedArray()
            args[0] = replacement
            // 两参重载内部还会回调单参 setTypeface；期间屏蔽替换，保住字重/斜体。
            val previous = runtime.beginApply()
            return try {
                chain.proceed(args)
            } finally {
                runtime.endApply(previous)
            }
        }
    }

    private class PaintTypefaceHooker(private val runtime: GlobalFontRuntime) : XposedInterface.Hooker {
        override fun intercept(chain: XposedInterface.Chain): Any? {
            if (!runtime.enabled() || runtime.isApplying()) return chain.proceed()
            val original = chain.args.getOrNull(0) as? Typeface
            if (original != null && runtime.oursContains(original)) return chain.proceed()
            val paint = chain.thisObject as? Paint
            if (paint != null && original != null) runtime.rememberOriginal(paint, original)
            val replacement = runCatching { runtime.resolve(original, Typeface.NORMAL) }.getOrNull()
                ?: return chain.proceed()
            val args = chain.args.toTypedArray()
            args[0] = replacement
            val previous = runtime.beginApply()
            return try {
                chain.proceed(args)
            } finally {
                runtime.endApply(previous)
            }
        }
    }

    private class ActivityResumeHooker(private val runtime: GlobalFontRuntime) : XposedInterface.Hooker {
        override fun intercept(chain: XposedInterface.Chain): Any? {
            val result = chain.proceed()
            runCatching {
                runtime.refreshActivity(chain.thisObject as? Activity)
            }.onFailure { runtime.logRefreshFailure(it) }
            return result
        }
    }

    fun oursContains(typeface: Typeface): Boolean = ours.contains(typeface)

    fun beginApply(): Boolean? {
        val previous = applying.get()
        applying.set(true)
        return previous
    }

    fun endApply(previous: Boolean?) {
        if (previous == null) applying.remove() else applying.set(previous)
    }

    fun logRefreshFailure(error: Throwable) {
        if (installLogged) return
        installLogged = true
        logger("全局字体：页面刷新异常", error)
    }

    private companion object {
        /** 单次刷新最多遍历的 View 数，避免超大布局在 onResume 卡顿。 */
        const val MAX_REFRESH_VIEWS = 600
    }
}
