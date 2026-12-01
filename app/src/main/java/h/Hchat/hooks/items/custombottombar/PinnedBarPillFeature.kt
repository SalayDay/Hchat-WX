package h.Hchat.hooks.items.custombottombar

import android.app.Activity
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.RelativeLayout
import android.widget.TextView
import h.Hchat.event.Events
import h.Hchat.hooks.core.BaseFeature
import h.Hchat.hooks.core.DexInstallScheduler
import h.Hchat.hooks.core.FeatureContext
import h.Hchat.hooks.core.HookRegistry
import h.Hchat.ui.FeatureSettingsProvider
import h.Hchat.ui.SimpleFeatureSettingsProvider
import h.Hchat.utils.KavaReflector
import io.github.libxposed.api.XposedInterface
import java.lang.ref.WeakReference
import java.util.Collections
import java.util.WeakHashMap

/**
 * 把微信首页的「N个置顶聊天」折叠条改造成与悬浮底栏风格一致的居中小胶囊。
 *
 * ## 为什么按文本定位
 *
 * 8.0.80 的折叠条在首页是现代列表/旧列表共用的悬停条，类名与 id 都随版本变化，
 * 但文案「…个置顶聊天」是用户可见且稳定的特征。因此遍历当前页面，找到
 * 含该文案的 TextView，再向上取其「接近满宽」的祖先作为折叠条根布局。
 *
 * ## 改造内容
 *
 * - 宽度 MATCH_PARENT → WRAP_CONTENT，水平居中；
 * - 高度 36dp、左右 16dp 内边距；
 * - 背景换成半透明全圆角胶囊 + 细描边（深浅色两套）；
 * - 位置上浮到悬浮底栏正上方 8dp（计算底栏当前 translationY，自动跟随滑动隐藏）；
 * - 只改布局参数、背景与文字颜色，点击展开/收起仍走原生逻辑。
 */
class PinnedBarPillFeature : BaseFeature() {
    private var runtime: PinnedBarPillRuntime? = null

    override fun featureId(): String = ID

    override fun name(): String = "置顶聊天折叠条"

    override fun onFeatureInit(context: FeatureContext) {
        registerSettingsProvider(PinnedPillSettingsProvider())
    }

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
        /** 默认关闭：胶囊化会改变首页观感，交给用户显式开启。 */
        const val DEFAULT_ENABLED = false
        const val HOST_ACTIVITY = "com.tencent.mm.ui.MMFragmentActivity"
    }
}

class PinnedPillSettingsProvider : SimpleFeatureSettingsProvider(
    PinnedBarPillFeature.ID,
    "置顶折叠条胶囊化",
    "把「N个置顶聊天」折叠条改成居中小胶囊，跟随悬浮底栏隐藏",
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

    /** 已改造的折叠条 → 原生样式快照。 */
    private val styled = Collections.synchronizedMap(WeakHashMap<View, StyleSnapshot>())

    /** 折叠条里的锚点 TextView → 原生文字颜色。 */
    private val labels = Collections.synchronizedMap(WeakHashMap<TextView, Int>())

    private val layoutListeners = Collections.synchronizedMap(
        WeakHashMap<View, WeakReference<ViewTreeObserver.OnGlobalLayoutListener>>()
    )
    private val reapplyFlags = Collections.synchronizedMap(WeakHashMap<View, java.util.concurrent.atomic.AtomicBoolean>())
    private val activeDecors = Collections.synchronizedMap(WeakHashMap<Activity, WeakReference<ViewGroup>>())
    private val diagnostics = Collections.synchronizedSet(HashSet<String>())
    private var installed = false

    private val visibilityListener = FloatingBarVisibilityBus.Listener { hidden ->
        animatePills(hidden)
    }

    fun install(): Boolean {
        if (installed) return true
        val base = KavaReflector.loadClass(
            PinnedBarPillFeature.HOST_ACTIVITY,
            context.hostClassLoader()
        ) ?: run {
            logger("置顶折叠条：找不到 ${PinnedBarPillFeature.HOST_ACTIVITY}", null)
            return false
        }
        val onResume = KavaReflector.findMethodRecursive(base, "onResume") ?: run {
            logger("置顶折叠条：找不到 onResume", null)
            return false
        }
        return runCatching {
            HookRegistry.get().hook(onResume, ResumeHooker(this))
            FloatingBarVisibilityBus.register(visibilityListener)
            installed = true
            logger(
                "置顶折叠条：已挂载 ${PinnedBarPillFeature.HOST_ACTIVITY}#onResume，开关 " +
                    "${if (enabled()) "开" else "关"}",
                null
            )
            true
        }.getOrElse {
            logger("置顶折叠条 Hook 安装失败", it)
            false
        }
    }

    private fun enabled(): Boolean = prefs.getBoolean(PinnedBarPillFeature.KEY_ENABLED, PinnedBarPillFeature.DEFAULT_ENABLED)

    private class ResumeHooker(private val runtime: PinnedBarPillRuntime) : XposedInterface.Hooker {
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
        decor.post { runCatching { apply(activity, decor) } }
    }

    fun destroy() {
        installed = false
        FloatingBarVisibilityBus.unregister(visibilityListener)
        restoreAll()
        layoutListeners.clear()
        reapplyFlags.clear()
        activeDecors.clear()
    }

    private fun apply(activity: Activity, decor: ViewGroup) {
        if (!enabled()) {
            restoreAll()
            return
        }
        // 先注册布局监听，再做其它判断：底栏和折叠条都是在页面加载后陆续 inflate
        // 出来的，第一次 apply 很可能还没它们；只有挂上监听才有"等下再来一次"的机会。
        // 之前把注册放在 height<=0 的 return 之后，导致第一次遇到未测量的底栏就永久放弃，
        // 胶囊化完全失效。
        ensureLayoutListener(activity, decor)
        val bar = decor.findViewWithTag<View>(CustomBottomBarFeature.FLOATING_BOTTOM_BAR_TAG)
        if (bar == null) {
            // 只有开启悬浮底栏时才需要胶囊化；否则保持微信原样。
            diagnoseOnce(activity, "未找到悬浮底栏（需要开启悬浮底栏）")
            restoreAll()
            return
        }
        // 底栏刚挂上还没测量（height=0）时算出的上浮偏移是错的，会顶到屏幕底部。
        // 这里直接返回即可——上面的布局监听会在测量完成后再次调用 apply。
        if (bar.height <= 0) return
        val label = findPinnedLabel(decor, bar) ?: run {
            diagnoseOnce(activity, "未找到「置顶聊天」折叠条文案")
            return
        }
        val container = findPillContainer(label, decor)
        stylePill(container, label, bar)
    }

    /** 胶囊化没生效时说明卡在哪一步（每个页面只记一次，避免刷屏）。 */
    private fun diagnoseOnce(activity: Activity, reason: String) {
        if (!diagnostics.add("skip:" + activity.javaClass.name)) return
        logger("置顶折叠条：${activity.javaClass.simpleName} 跳过胶囊化 —— $reason", null)
    }

    /** 找含「置顶聊天」文案的 TextView，跳过模块自己注入的悬浮底栏子树。 */
    private fun findPinnedLabel(root: View, floatingBar: View): TextView? {
        var found: TextView? = null
        val stack = ArrayDeque<View>()
        stack.addLast(root)
        val visited = HashSet<View>()
        while (stack.isNotEmpty() && visited.size < MAX_SCAN_VIEWS) {
            val view = stack.removeLast()
            if (!visited.add(view)) continue
            if (view === floatingBar) continue
            if ((view.tag as? String)?.startsWith("Hchat:") == true) continue
            if (view is TextView && PinnedPillPolicy.isPinnedBarText(view.text)) {
                found = view
                break
            }
            if (view is ViewGroup) {
                for (index in 0 until view.childCount) stack.addLast(view.getChildAt(index))
            }
        }
        return found
    }

    /** 从文案往上取「接近满宽」的祖先作为折叠条根布局；取不到就退回直接父容器。 */
    private fun findPillContainer(label: TextView, decor: ViewGroup): View {
        val screenWidth = decor.width.takeIf { it > 0 } ?: decor.resources.displayMetrics.widthPixels
        var current: View = label
        var candidate: View = (label.parent as? View) ?: label
        var depth = 0
        while (depth < MAX_CONTAINER_DEPTH) {
            val parent = current.parent as? View ?: break
            if (parent === decor) break
            val wide = parent.width >= screenWidth * 0.85f ||
                (parent.layoutParams?.width == ViewGroup.LayoutParams.MATCH_PARENT)
            if (wide) {
                candidate = parent
                break
            }
            current = parent
            depth++
        }
        return candidate
    }

    private fun stylePill(container: View, label: TextView, bar: View) {
        if (!styled.containsKey(container)) {
            synchronized(styled) { styled[container] = capture(container, label) }
        }
        val density = container.resources.displayMetrics.density
        val night = (container.resources.configuration.uiMode and
            Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
        val params = container.layoutParams
        runCatching {
            params.width = ViewGroup.LayoutParams.WRAP_CONTENT
            params.height = (PinnedPillPolicy.HEIGHT_DP * density).toInt()
            when (params) {
                is FrameLayout.LayoutParams -> params.gravity = android.view.Gravity.CENTER_HORIZONTAL
                is LinearLayout.LayoutParams -> params.gravity = android.view.Gravity.CENTER_HORIZONTAL
                is RelativeLayout.LayoutParams -> params.addRule(RelativeLayout.CENTER_HORIZONTAL)
                else -> Unit
            }
            if (params is ViewGroup.MarginLayoutParams) {
                params.bottomMargin = 0
                params.topMargin = 0
            }
            container.layoutParams = params
        }
        container.minimumHeight = (PinnedPillPolicy.HEIGHT_DP * density).toInt()
        val horizontal = (PinnedPillPolicy.HORIZONTAL_PADDING_DP * density).toInt()
        container.setPadding(horizontal, 0, horizontal, 0)
        container.background = pillBackground(night, density)
        if (!labels.containsKey(label)) labels[label] = label.currentTextColor
        label.setTextColor(if (night) 0xFFEDEDED.toInt() else 0xFF1A1A1A.toInt())
        container.translationY = PinnedPillPolicy.offsetFor(
            bar.height,
            (PinnedPillPolicy.GAP_DP * density).toInt(),
            bar.translationY
        )
        if (diagnostics.add(container.javaClass.name)) {
            logger(
                "置顶折叠条：已胶囊化 container=${container.javaClass.simpleName} " +
                    "label=「${label.text}」 底栏高=${bar.height} 深色=$night",
                null
            )
        }
    }

    private fun pillBackground(night: Boolean, density: Float): GradientDrawable {
        val radius = PinnedPillPolicy.RADIUS_DP * density
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = radius
            setColor(if (night) 0xE02B2B2B.toInt() else 0xF2FFFFFF.toInt())
            setStroke(
                (density).toInt().coerceAtLeast(1),
                if (night) 0x33FFFFFF else 0x14000000
            )
        }
    }

    private data class StyleSnapshot(
        val width: Int,
        val height: Int,
        val gravity: Int,
        val relativeCenter: Boolean,
        val bottomMargin: Int,
        val topMargin: Int,
        val background: Drawable?,
        val paddingLeft: Int,
        val paddingRight: Int,
        val minHeight: Int,
        val translationY: Float,
        val textColor: Int
    ) {
        val originalWidth: Int get() = width
    }

    private fun capture(container: View, label: TextView): StyleSnapshot {
        val params = container.layoutParams
        val gravity = when (params) {
            is FrameLayout.LayoutParams -> params.gravity
            is LinearLayout.LayoutParams -> params.gravity
            else -> -1
        }
        val relativeCenter = params is RelativeLayout.LayoutParams &&
            params.getRules().getOrNull(RelativeLayout.CENTER_HORIZONTAL) == RelativeLayout.TRUE
        return StyleSnapshot(
            width = params?.width ?: ViewGroup.LayoutParams.WRAP_CONTENT,
            height = params?.height ?: ViewGroup.LayoutParams.WRAP_CONTENT,
            gravity = gravity,
            relativeCenter = relativeCenter,
            bottomMargin = (params as? ViewGroup.MarginLayoutParams)?.bottomMargin ?: 0,
            topMargin = (params as? ViewGroup.MarginLayoutParams)?.topMargin ?: 0,
            background = container.background,
            paddingLeft = container.paddingLeft,
            paddingRight = container.paddingRight,
            minHeight = container.minimumHeight,
            translationY = container.translationY,
            textColor = label.currentTextColor
        )
    }

    private fun ensureLayoutListener(activity: Activity, decor: ViewGroup) {
        val existing = synchronized(layoutListeners) { layoutListeners[decor]?.get() }
        if (existing != null) return
        val listener = ViewTreeObserver.OnGlobalLayoutListener {
            if (!enabled()) return@OnGlobalLayoutListener
            val flag = synchronized(reapplyFlags) {
                reapplyFlags.getOrPut(decor) { java.util.concurrent.atomic.AtomicBoolean(false) }
            }
            if (!flag.compareAndSet(false, true)) return@OnGlobalLayoutListener
            decor.post {
                flag.set(false)
                if (activity.isFinishing || activity.isDestroyed) return@post
                runCatching { apply(activity, decor) }
            }
        }
        runCatching { decor.viewTreeObserver.addOnGlobalLayoutListener(listener) }
            .onSuccess { layoutListeners[decor] = WeakReference(listener) }
            .onFailure { logger("置顶折叠条：注册布局监听失败", it) }
    }

    /** 底栏隐藏/显示时，让所有胶囊同步做位移动画。 */
    private fun animatePills(hidden: Boolean) {
        val snapshot = synchronized(styled) { styled.keys.toList() }
        if (snapshot.isEmpty()) return
        for (pill in snapshot) {
            val root = pill.rootView as? ViewGroup ?: continue
            val bar = root.findViewWithTag<View>(CustomBottomBarFeature.FLOATING_BOTTOM_BAR_TAG) ?: continue
            val density = pill.resources.displayMetrics.density
            val target = PinnedPillPolicy.offsetFor(
                bar.height,
                (PinnedPillPolicy.GAP_DP * density).toInt(),
                if (hidden) bar.height + PinnedPillPolicy.GAP_DP * density else 0f
            )
            runCatching {
                pill.animate().cancel()
                pill.animate().translationY(target).setDuration(BAR_ANIMATION_MS).start()
            }
        }
    }

    private fun restoreAll() {
        val snapshot = synchronized(styled) { styled.entries.map { it.key to it.value } }
        if (snapshot.isEmpty()) return
        styled.clear()
        for ((container, style) in snapshot) {
            runCatching {
                val params = container.layoutParams
                params?.width = style.width
                params?.height = style.height
                when (params) {
                    is FrameLayout.LayoutParams -> if (style.gravity != -1) params.gravity = style.gravity
                    is LinearLayout.LayoutParams -> if (style.gravity != -1) params.gravity = style.gravity
                    is RelativeLayout.LayoutParams -> if (style.relativeCenter) {
                        params.addRule(RelativeLayout.CENTER_HORIZONTAL)
                    }
                    else -> Unit
                }
                if (params is ViewGroup.MarginLayoutParams) {
                    params.bottomMargin = style.bottomMargin
                    params.topMargin = style.topMargin
                }
                container.layoutParams = params
                container.background = style.background
                container.setPadding(style.paddingLeft, container.paddingTop, style.paddingRight, container.paddingBottom)
                container.minimumHeight = style.minHeight
                container.animate().cancel()
                container.translationY = style.translationY
            }
        }
        val labelsSnapshot = synchronized(labels) { labels.entries.map { it.key to it.value } }
        labels.clear()
        labelsSnapshot.forEach { (label, color) -> runCatching { label.setTextColor(color) } }
    }

    private companion object {
        const val MAX_SCAN_VIEWS = 800
        const val MAX_CONTAINER_DEPTH = 4
        const val BAR_ANIMATION_MS = 180L
    }
}
