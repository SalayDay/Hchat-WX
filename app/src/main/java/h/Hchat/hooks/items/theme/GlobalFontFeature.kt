package h.Hchat.hooks.items.theme

import android.app.Activity
import android.content.SharedPreferences
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.fonts.Font
import android.graphics.fonts.FontFamily
import android.os.Build
import android.util.SparseArray
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import io.github.libxposed.api.XposedInterface
import h.Hchat.event.Events
import h.Hchat.hooks.core.BaseFeature
import h.Hchat.hooks.core.DexInstallScheduler
import h.Hchat.hooks.core.FeatureContext
import h.Hchat.hooks.core.HookRegistry
import h.Hchat.utils.KavaReflector
import java.lang.ref.ReferenceQueue
import java.lang.ref.WeakReference
import java.util.Collections
import java.util.IdentityHashMap
import java.util.WeakHashMap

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

    override fun settingsProviders(): List<h.Hchat.ui.FeatureSettingsProvider> = listOf(GlobalFontSettingsProvider())

    override fun isEnabled(context: FeatureContext): Boolean = context.configStore().getBoolean(
        ID, KEY_ENABLED, DEFAULT_ENABLED
    )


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
    private val activeDecors = Collections.synchronizedMap(WeakHashMap<Activity, WeakReference<View>>())
    private val originalTextViewFonts = Collections.synchronizedMap(WeakHashMap<TextView, Typeface>())
    private val originalPaintFonts = Collections.synchronizedMap(WeakHashMap<Paint, Typeface>())

    private val ours = GeneratedFonts()
    private val applying = ThreadLocal<Boolean>()

    /** 按实例识别仍在使用的旧字体；回收后移除记录，查找时无需创建弱引用。 */
    private class GeneratedFonts {
        private class Entry(typeface: Typeface, queue: ReferenceQueue<Typeface>, val hash: Int) :
            WeakReference<Typeface>(typeface, queue)

        private val collected = ReferenceQueue<Typeface>()
        private val entries = SparseArray<MutableList<Entry>>()

        @Synchronized
        fun contains(typeface: Typeface): Boolean =
            contains(entries[System.identityHashCode(typeface)], typeface)

        @Synchronized
        fun add(typeface: Typeface) {
            while (true) {
                val entry = collected.poll() as? Entry ?: break
                val bucket = entries[entry.hash] ?: continue
                bucket.remove(entry)
                if (bucket.isEmpty()) entries.remove(entry.hash)
            }
            val hash = System.identityHashCode(typeface)
            val bucket = entries[hash] ?: ArrayList<Entry>(1).also { entries.put(hash, it) }
            if (!contains(bucket, typeface)) bucket.add(Entry(typeface, collected, hash))
        }

        @Synchronized
        fun clear() = entries.clear()

        private fun contains(bucket: List<Entry>?, typeface: Typeface): Boolean {
            if (bucket == null) return false
            for (index in bucket.indices) {
                if (bucket[index].get() === typeface) return true
            }
            return false
        }
    }

    private class PreparedFont(
        val enabled: Boolean,
        val path: String,
        val weight: Int,
        val custom: Typeface?,
        val customStyles: Array<Typeface>?
    ) {
        val canReplace = enabled && GlobalFontPolicy.shouldReplace(custom != null, weight)
        val hostFonts = IdentityHashMap<Typeface, Array<Typeface?>>()
        var hostVariantCount = 0
    }

    @Volatile private var prepared = PreparedFont(false, "", 0, null, null)
    @Volatile private var installLogged = false
    private val replacedOnce = java.util.concurrent.atomic.AtomicBoolean(false)
    private var installed = false
    private var destroyed = false

    private val settingsListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        when (key) {
            null, GlobalFontFeature.KEY_ENABLED, GlobalFontFeature.KEY_FONT, GlobalFontFeature.KEY_WEIGHT -> Unit
            else -> return@OnSharedPreferenceChangeListener
        }
        prepareFont(retryUnavailable = key == GlobalFontFeature.KEY_FONT)
        val roots = synchronized(activeDecors) {
            activeDecors.entries.mapNotNull { (activity, ref) -> ref.get()?.let { activity to it } }
        }
        roots.forEach { (activity, root) -> root.post {
            if (activity.isFinishing || activity.isDestroyed) return@post
            val font = prepared
            if (font.enabled) refreshExisting(root, font) else restoreExisting()
        } }
    }

    init { prefs.registerOnSharedPreferenceChangeListener(settingsListener) }

    fun install(): Boolean {
        if (installed) return true
        val font = prepareFont()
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
        val plainHooker = TypefaceHooker(this, styled = false)
        plain?.let { if (hook(it, plainHooker)) hooked++ }
        styled?.let { if (hook(it, TypefaceHooker(this, styled = true))) hooked++ }
        paint?.let { if (hook(it, plainHooker)) hooked++ }
        // 页面恢复时刷新已存在的控件（微信在 setContentView 后才创建大量 TextView）。
        val resumeHooked = hookHostActivityResume()
        installed = hooked > 0
        if (installed) {
            logger(
                "全局字体：已挂载 TextView.setTypeface ×${if (plain != null) 1 else 0}" +
                    "+${if (styled != null) 1 else 0}、Paint.setTypeface ×${if (paint != null) 1 else 0}" +
                    "、页面刷新 ${if (resumeHooked) "已挂载" else "未命中"}，" +
                    "开关 ${if (font.enabled) "开" else "关"}，" +
                    "字体 ${font.path.ifBlank { "未选择" }}，" +
                    "字重 ${font.weight}",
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
        synchronized(this) {
            installed = false
            destroyed = true
            prepared = PreparedFont(false, "", 0, null, null)
        }
        prefs.unregisterOnSharedPreferenceChangeListener(settingsListener)
        restoreExisting()
        activeDecors.clear()
        ours.clear()
        applying.remove()
    }

    /** 设置更新与页面恢复负责准备素材，setTypeface 只读取已经发布的快照。 */
    @Synchronized
    private fun prepareFont(retryUnavailable: Boolean = false): PreparedFont {
        val previous = prepared
        if (destroyed) return previous
        val enabled = prefs.getBoolean(GlobalFontFeature.KEY_ENABLED, GlobalFontFeature.DEFAULT_ENABLED)
        val path = prefs.getString(GlobalFontFeature.KEY_FONT, "").orEmpty()
        val weight = GlobalFontPolicy.normalizedWeight(
            prefs.getInt(GlobalFontFeature.KEY_WEIGHT, GlobalFontFeature.DEFAULT_WEIGHT),
            GlobalFontFeature.WEIGHTS
        )
        val samePath = previous.path == path
        val shouldLoad = enabled && path.isNotBlank() &&
            (!samePath || (previous.custom == null && (!previous.enabled || retryUnavailable)))
        if (!shouldLoad && previous.enabled == enabled && samePath && previous.weight == weight) return previous

        val custom = if (shouldLoad) loadCustomTypeface(path) else if (samePath) previous.custom else null
        val styles = if (custom != null && enabled) {
            if (custom === previous.custom && weight == previous.weight && previous.customStyles != null) {
                previous.customStyles
            } else {
                Array(GlobalFontPolicy.STYLE_MASK + 1) { style ->
                    buildTypeface(custom, weight, style).also { ours.add(it) }
                }
            }
        } else null
        return PreparedFont(enabled, path, weight, custom, styles).also { prepared = it }
    }

    private fun resolve(font: PreparedFont, original: Typeface?, style: Int): Typeface? {
        val targetStyle = GlobalFontPolicy.targetStyle(style)
        font.customStyles?.let { return it[targetStyle] }
        val base = original ?: return null
        // 等宽/装饰字体（代码块、表情专用字体）在没导入自定义字体时不替换。
        if (base === Typeface.MONOSPACE || base === Typeface.SERIF) return null
        val cache = font.hostFonts
        return synchronized(cache) {
            var variants = cache[base]
            variants?.get(targetStyle)?.let { return it }
            if (GlobalFontPolicy.shouldEvictCache(font.hostVariantCount)) {
                cache.clear()
                font.hostVariantCount = 0
                variants = null
            }
            if (variants == null) {
                variants = arrayOfNulls<Typeface>(GlobalFontPolicy.STYLE_MASK + 1)
                cache[base] = variants
            }
            val replacement = buildTypeface(base, font.weight, targetStyle)
            if (replacement !== base) ours.add(replacement)
            variants[targetStyle] = replacement
            font.hostVariantCount++
            replacement
        }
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

    /** 在准备阶段加载导入字体，并把系统字体挂成缺字与 emoji 的回退。 */
    private fun loadCustomTypeface(path: String): Typeface? = runCatching {
        val file = HchatAssetStore.resolve(context.hostContext(), path)
        if (file == null) {
            logger("全局字体：素材不可用 $path", null)
            return null
        }
        val raw = Typeface.createFromFile(file)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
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

    /** 页面恢复时记住 decor；设置页同 Activity 改配置也可主动刷新，不必切 Activity。 */
    fun refreshActivity(activity: Activity?) {
        val owner = activity ?: return
        val root = owner.window?.decorView ?: return
        activeDecors[owner] = WeakReference(root)
        val font = prepareFont()
        if (font.enabled) refreshExisting(root, font) else restoreExisting()
    }

    /** 刷新已有控件：沿用最初原生 Typeface，避免多次更换时把旧模块字体当作新基底。 */
    private fun refreshExisting(root: View, font: PreparedFont) {
        val canReplace = font.canReplace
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
                val remembered = originalTextViewFonts[view]
                val base = remembered ?: current
                val replacement = if (canReplace && base != null) {
                    resolve(font, base, current?.style ?: base.style)
                } else null
                if (replacement != null && current !== replacement) {
                    if (remembered == null && current != null && !ours.contains(current)) {
                        rememberOriginal(view, current)
                    }
                    if (applyToTextView(view, replacement)) changed++
                } else if (!canReplace && remembered != null) {
                    if (current != remembered && applyToTextView(view, remembered)) changed++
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
            applying.set(previous)
        }
    }

    private class TypefaceHooker(
        private val runtime: GlobalFontRuntime,
        private val styled: Boolean
    ) : XposedInterface.Hooker {
        override fun intercept(chain: XposedInterface.Chain): Any? {
            val font = runtime.prepared
            if (!font.canReplace || runtime.applying.get() == true) return chain.proceed()
            val original = chain.getArg(0) as? Typeface
            if (original != null && runtime.ours.contains(original)) return chain.proceed()
            val styleArg = if (styled) chain.getArg(1) else null
            val style = (styleArg as? Number)?.toInt() ?: Typeface.NORMAL
            val replacement = runtime.resolve(font, original, style) ?: return chain.proceed()
            if (replacement === original) return chain.proceed()
            if (original != null) {
                when (val owner = chain.thisObject) {
                    is TextView -> runtime.rememberOriginal(owner, original)
                    is Paint -> runtime.rememberOriginal(owner, original)
                }
            }
            // 两参重载会再调用单参 setTypeface，期间屏蔽替换以保留字重与斜体。
            runtime.applying.set(true)
            return try {
                if (styled) chain.proceed(arrayOf(replacement, styleArg))
                else chain.proceed(arrayOf(replacement))
            } finally {
                runtime.applying.set(false)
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
