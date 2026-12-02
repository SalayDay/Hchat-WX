package h.Hchat.hooks.items.homecard

import android.app.Activity
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import io.github.libxposed.api.XposedInterface
import h.Hchat.R
import h.Hchat.event.Events
import h.Hchat.hooks.api.core.WeChatApis
import h.Hchat.hooks.core.BaseFeature
import h.Hchat.hooks.core.DexInstallScheduler
import h.Hchat.hooks.core.FeatureContext
import h.Hchat.hooks.core.HookRegistry
import h.Hchat.ui.FeatureSettingsProvider
import h.Hchat.ui.SimpleFeatureSettingsProvider
import h.Hchat.utils.HLog
import h.Hchat.utils.KavaReflector
import java.lang.ref.WeakReference
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * 首页会话卡片化 + 顶栏定制。
 *
 * ## 行背景为什么每个 itemView 各持一份
 *
 * `GradientDrawable` 内部带 bounds / callback / alpha 状态。多个 itemView 共用同一个
 * 实例时，后绑定的那一行会覆盖前一行回调里的边界，滑动时出现圆角错位或残影。
 * 因此只保留一份**模板**（[template]），每个 itemView 首次装饰时用
 * `constantState?.newDrawable()` 分配独立实例，并把实例与「配置版本」一起挂在
 * `View.setTag` 上；后续复用直接命中 Tag，不再分配、不再 `new`。
 *
 * ## 为什么不 Hook 微信混淆名
 *
 * 会话列表实例在运行时就能拿到：`ConversationRecyclerView.getAdapter()`。适配器的
 * `onBindViewHolder` 声明在它的某个祖先类上，这里沿实例类的继承链取“最深的非抽象
 * 两参实现”挂 Hook——只影响这一条会话列表，不需要知道 `k`/`qw5.n0` 之类混淆名。
 *
 * ## 布局抖动
 *
 * 外边距只在 Tag 记录的版本与当前版本不一致时写入，且写入发生在 `onBindViewHolder`
 * 返回后、下一次测量之前，不会额外触发 `requestLayout()` 循环。
 */
class HomeCardStyleFeature : BaseFeature() {
    private var runtime: HomeCardStyleRuntime? = null

    override fun featureId(): String = ID

    override fun name(): String = "首页卡片化与顶栏定制"

    override fun settingsProviders(): List<FeatureSettingsProvider> =
        listOf(HomeCardStyleSettingsProvider())

    override fun isEnabled(context: FeatureContext): Boolean = context.configStore().getBoolean(
        ID,
        HomeCardStyleSettings.KEY_ENABLE,
        HomeCardStyleSettings.DEFAULT_ENABLE
    )

    override fun onFeatureInstall(context: FeatureContext) {
        val instance = HomeCardStyleRuntime(context) { message, throwable ->
            if (throwable == null) logBoot(message) else logError(message, throwable)
        }
        runtime = instance
        instance.install()
        DexInstallScheduler.schedule("$ID:retry", name()) { instance.install() }
        subscribe(Events.DexReady::class.java) { instance.install() }
    }

    override fun onFeatureDestroy(context: FeatureContext) {
        runtime?.destroy()
        runtime = null
    }

    companion object {
        const val ID = "home_card_style"
    }
}

class HomeCardStyleSettingsProvider : SimpleFeatureSettingsProvider(
    HomeCardStyleFeature.ID,
    "首页卡片化与顶栏定制",
    "会话行圆角卡片 + 自定义首页标题；列表可透出背后的全局背景",
    FeatureSettingsProvider.CATEGORY_PRACTICAL
)

object HomeCardStyleSettings {
    const val PREFS_NAME = "Hchat_feature_home_card_style"
    const val KEY_ENABLE = "enabled"
    const val KEY_MARGIN_H = "margin_h"
    const val KEY_MARGIN_V = "margin_v"
    const val KEY_CORNER = "corner"
    const val KEY_ALPHA = "alpha"
    const val KEY_TITLE = "home_title"
    const val KEY_HIDE_UNREAD = "hide_title_unread"

    const val DEFAULT_ENABLE = false
    const val DEFAULT_MARGIN_H = 12
    const val DEFAULT_MARGIN_V = 5
    const val DEFAULT_CORNER = 14
    const val DEFAULT_ALPHA = 70
    const val DEFAULT_TITLE = ""
    const val DEFAULT_HIDE_UNREAD = false

    fun clampMarginH(value: Int) = value.coerceIn(0, 24)
    fun clampMarginV(value: Int) = value.coerceIn(0, 12)
    fun clampCorner(value: Int) = value.coerceIn(8, 20)
    fun clampAlpha(value: Int) = value.coerceIn(0, 100)
}

private class HomeCardStyleRuntime(
    private val context: FeatureContext,
    private val logger: (String, Throwable?) -> Unit
) {
    private data class CardStyle(
        val version: Int,
        val marginH: Int,
        val marginV: Int,
        val corner: Int,
        val alpha: Int,
        val dark: Boolean
    )

    private val prefs = context.configStore().getFeaturePrefs(HomeCardStyleFeature.ID)
    private val density = context.hostContext().resources.displayMetrics.density

    @Volatile private var enabled = readEnabled()

    @Volatile private var card = readStyle(0)

    /** 配置版本：变化后已绑定的行会在下一次绑定时重建背景。 */
    private val version = AtomicInteger(1)

    /** 只有模板会被 `constantState.newDrawable()` 复制，模板本身不挂到任何 View 上。 */
    @Volatile private var template: GradientDrawable? = null

    @Volatile private var adapterInstalled = false
    @Volatile private var resumeInstalled = false
    @Volatile private var hookedAdapter: WeakReference<Any>? = null

    private val tagApplied = R.id.hchat_home_card_applied
    private val tagDrawable = R.id.hchat_home_card_drawable
    private val tagOriginal = R.id.hchat_home_card_original

    /** holder 类 → itemView 字段；绑定是热路径，只查一次。 */
    private val itemViewFields = Collections.synchronizedMap(WeakHashMap<Class<*>, Any>())

    /** Activity → 顶栏标题 TextView / 未读数字 TextView，弱引用避免钉住页面。 */
    private val titleRefs = Collections.synchronizedMap(
        WeakHashMap<Activity, Pair<WeakReference<TextView>, WeakReference<TextView>?>>()
    )

    private val settingsListener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == null || key in WATCHED_KEYS) refresh()
    }

    init {
        prefs.registerOnSharedPreferenceChangeListener(settingsListener)
    }

    private fun readEnabled() = prefs.getBoolean(
        HomeCardStyleSettings.KEY_ENABLE,
        HomeCardStyleSettings.DEFAULT_ENABLE
    )

    private fun readStyle(nextVersion: Int): CardStyle {
        val dark = (context.hostContext().resources.configuration.uiMode and
            Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
        return CardStyle(
            version = nextVersion,
            marginH = HomeCardStyleSettings.clampMarginH(
                prefs.getInt(HomeCardStyleSettings.KEY_MARGIN_H, HomeCardStyleSettings.DEFAULT_MARGIN_H)
            ),
            marginV = HomeCardStyleSettings.clampMarginV(
                prefs.getInt(HomeCardStyleSettings.KEY_MARGIN_V, HomeCardStyleSettings.DEFAULT_MARGIN_V)
            ),
            corner = HomeCardStyleSettings.clampCorner(
                prefs.getInt(HomeCardStyleSettings.KEY_CORNER, HomeCardStyleSettings.DEFAULT_CORNER)
            ),
            alpha = HomeCardStyleSettings.clampAlpha(
                prefs.getInt(HomeCardStyleSettings.KEY_ALPHA, HomeCardStyleSettings.DEFAULT_ALPHA)
            ),
            dark = dark
        )
    }

    private fun refresh() {
        enabled = readEnabled()
        val next = readStyle(version.incrementAndGet())
        card = next
        template = buildTemplate(next)
        applyTitleToResumedActivity()
        if (!enabled) return
        // 已绑定的行也要立即换成新样式，否则要等下次滑动。
        applyToAttachedRows()
    }

    private fun dp(value: Int): Int = (value * density + 0.5f).toInt()

    private fun buildTemplate(style: CardStyle): GradientDrawable {
        val alpha = style.alpha * 255 / 100
        val rgb = if (style.dark) Color.rgb(28, 28, 30) else Color.rgb(255, 255, 255)
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(style.corner).toFloat()
            setColor(Color.argb(alpha, Color.red(rgb), Color.green(rgb), Color.blue(rgb)))
        }
    }

    @Synchronized
    fun install(): Boolean {
        var ok = installedAdapterHook()
        if (!resumeInstalled) resumeInstalled = installResumeHook()
        ok = ok && resumeInstalled
        return ok
    }

    /** 会话列表适配器的绑定入口；实例可能在启动后才创建，因此允许重复尝试。 */
    @Synchronized
    private fun installedAdapterHook(): Boolean {
        if (adapterInstalled) return true
        val activity = WeChatApis.currentActivity()?.currentActivity() ?: return false
        val recycler = findConversationRecycler(activity.window?.decorView) ?: return false
        val adapter = KavaReflector.invokeMethod(recycler, "getAdapter") ?: return false
        if (hookedAdapter?.get() === adapter) return adapterInstalled
        val method = deepestBindMethod(adapter.javaClass) ?: run {
            logger("首页卡片化：适配器上找不到 onBindViewHolder(${adapter.javaClass.name})", null)
            return false
        }
        return runCatching {
            HookRegistry.get().hook(method, HomeBindHooker(this))
            hookedAdapter = WeakReference(adapter)
            adapterInstalled = true
            logger("首页卡片化：已挂载 ${method.declaringClass.name}#${method.name}(${method.parameterCount})", null)
            true
        }.getOrElse {
            logger("首页卡片化 Hook 安装失败: ${method.toGenericString()}", it)
            false
        }
    }

    private fun installResumeHook(): Boolean = runCatching {
        val resume = Activity::class.java.getDeclaredMethod("onResume")
        HookRegistry.get().hook(resume, ActivityResumeHooker(this))
        logger("首页卡片化：顶栏定制已挂载 Activity#onResume", null)
        true
    }.getOrElse {
        logger("首页卡片化：Activity#onResume 不可用", it)
        false
    }

    private fun findConversationRecycler(root: View?): Any? {
        if (root == null) return null
        if (root.javaClass.name == CONVERSATION_RECYCLER) return root
        if (root !is ViewGroup) return null
        for (index in 0 until root.childCount) {
            val found = findConversationRecycler(root.getChildAt(index))
            if (found != null) return found
        }
        return null
    }

    /** 取继承链上最深的“非抽象、非 android/AndroidX 基类”的两参绑定实现。 */
    private fun deepestBindMethod(adapterClass: Class<*>): Method? {
        var chosen: Method? = null
        var chosenDepth = -1
        var depth = 0
        var current: Class<*>? = adapterClass
        while (current != null && current != Any::class.java) {
            depth++
            val name = current.name
            val framework = name.startsWith("android.") || name.startsWith("androidx.") ||
                name.startsWith("java.") || name.startsWith("kotlin.")
            if (!framework) {
                KavaReflector.declaredMethods(current).forEach { method ->
                    if (method.name == "onBindViewHolder" &&
                        method.parameterCount == 2 &&
                        method.parameterTypes[1] == Integer.TYPE &&
                        method.returnType == Void.TYPE &&
                        !Modifier.isAbstract(method.modifiers) &&
                        depth > chosenDepth
                    ) {
                        chosen = method
                        chosenDepth = depth
                    }
                }
            }
            current = current.superclass
        }
        return chosen
    }

    private class HomeBindHooker(
        private val runtime: HomeCardStyleRuntime
    ) : XposedInterface.Hooker {
        override fun intercept(chain: XposedInterface.Chain): Any? {
            val result = chain.proceed()
            if (!runtime.enabled) return result
            val holder = chain.getArg(0) ?: return result
            val view = runtime.itemViewOf(holder) ?: return result
            runCatching { runtime.decorate(view) }
                .onFailure { HLog.e("[Hchat:HomeCard] 卡片装饰失败", it) }
            return result
        }
    }

    private class ActivityResumeHooker(
        private val runtime: HomeCardStyleRuntime
    ) : XposedInterface.Hooker {
        override fun intercept(chain: XposedInterface.Chain): Any? {
            val result = chain.proceed()
            val activity = chain.thisObject as? Activity ?: return result
            if (activity.javaClass.name != LAUNCHER_UI) return result
            runCatching {
                runtime.retryAdapterHook(activity)
                runtime.applyTitle(activity)
            }.onFailure { HLog.e("[Hchat:HomeCard] 首页装饰失败", it) }
            return result
        }
    }

    private fun itemViewOf(holder: Any): View? {
        val field = itemViewField(holder.javaClass) ?: return null
        return KavaReflector.readField(field, holder) as? View
    }

    private fun itemViewField(holderClass: Class<*>): Field? {
        when (val cached = itemViewFields[holderClass]) {
            is Field -> return cached
            null -> Unit
            else -> return null
        }
        val found = KavaReflector.findFieldRecursive(holderClass, "itemView")
            ?.takeIf { View::class.java.isAssignableFrom(it.type) && !Modifier.isStatic(it.modifiers) }
        itemViewFields[holderClass] = found ?: NONE
        return found
    }

    private fun retryAdapterHook(activity: Activity) {
        if (adapterInstalled && enabled) return
        if (!enabled) return
        val recycler = findConversationRecycler(activity.window?.decorView) ?: return
        val adapter = KavaReflector.invokeMethod(recycler, "getAdapter") ?: return
        if (hookedAdapter?.get() === adapter) {
            adapterInstalled = true
            return
        }
        adapterInstalled = false
        installedAdapterHook()
    }

    private fun decorate(view: View) {
        val style = card
        val applied = view.getTag(tagApplied) as? Int
        if (applied != null && applied == style.version) return
        applyMargins(view, style)
        applyBackground(view, style)
        view.setTag(tagApplied, style.version)
    }

    private fun applyMargins(view: View, style: CardStyle) {
        val params = view.layoutParams as? ViewGroup.MarginLayoutParams ?: return
        val h = dp(style.marginH)
        val v = dp(style.marginV)
        if (params.leftMargin == h && params.rightMargin == h &&
            params.topMargin == v && params.bottomMargin == v
        ) {
            return
        }
        params.setMargins(h, v, h, v)
        view.layoutParams = params
    }

    private fun applyBackground(view: View, style: CardStyle) {
        val cached = view.getTag(tagDrawable) as? GradientDrawable
        val drawable = cached ?: run {
            val created = template?.constantState?.newDrawable()?.mutate() as? GradientDrawable
            created?.let { view.setTag(tagDrawable, it) }
            created
        } ?: return
        val original = (view.getTag(tagOriginal) as? Drawable) ?: view.background?.also {
            view.setTag(tagOriginal, it)
        }
        // 保留宿主按下态：默认态用卡片，按下态回落到原生背景（没有就保持卡片）。
        val states = StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_pressed), original ?: drawable)
            addState(intArrayOf(), drawable)
        }
        view.background = states
    }

    private fun applyToAttachedRows() {
        val activity = WeChatApis.currentActivity()?.currentActivity() ?: return
        val recycler = findConversationRecycler(activity.window?.decorView) as? ViewGroup ?: return
        for (index in 0 until recycler.childCount) {
            runCatching { decorate(recycler.getChildAt(index)) }
        }
    }

    private fun applyTitleToResumedActivity() {
        val activity = WeChatApis.currentActivity()?.currentActivity() ?: return
        if (activity.javaClass.name != LAUNCHER_UI) return
        applyTitle(activity)
    }

    private fun applyTitle(activity: Activity) {
        if (!enabled) return
        val custom = prefs.getString(HomeCardStyleSettings.KEY_TITLE, HomeCardStyleSettings.DEFAULT_TITLE).orEmpty()
        val hideUnread = prefs.getBoolean(
            HomeCardStyleSettings.KEY_HIDE_UNREAD,
            HomeCardStyleSettings.DEFAULT_HIDE_UNREAD
        )
        val decor = activity.window?.decorView ?: return
        val cached = titleRefs[activity]
        var title = cached?.first?.get()
        if (title == null || title.text?.toString()?.startsWith(custom.ifEmpty { NATIVE_TITLE }) != true) {
            title = findTitleTextView(decor)
            if (title != null) {
                val unread = findUnreadSibling(title)
                titleRefs[activity] = WeakReference(title) to unread?.let { WeakReference(it) }
            }
        }
        val target = title ?: return
        if (custom.isNotEmpty() && target.text?.toString() != custom) target.text = custom
        val unread = titleRefs[activity]?.second?.get() ?: findUnreadSibling(target)
        unread?.let { badge ->
            val wanted = if (hideUnread) View.GONE else View.VISIBLE
            if (badge.visibility != wanted) badge.visibility = wanted
        }
    }

    /** 首页标题：优先 Toolbar 子树里文本为「微信」的 TextView。 */
    private fun findTitleTextView(root: View): TextView? {
        var fallback: TextView? = null
        fun visit(view: View) {
            if (view is TextView) {
                val text = view.text?.toString()
                if (text == NATIVE_TITLE) {
                    fallback = fallback ?: view
                    if (inToolbar(view)) {
                        fallback = view
                        return
                    }
                }
            }
            if (view is ViewGroup) {
                for (index in 0 until view.childCount) visit(view.getChildAt(index))
            }
        }
        visit(root)
        return fallback
    }

    private fun inToolbar(view: View): Boolean {
        var parent: View? = view.parent as? View
        var guard = 0
        while (parent != null && guard < 6) {
            if (parent.javaClass.name == APPCOMPAT_TOOLBAR) return true
            parent = parent.parent as? View
            guard++
        }
        return false
    }

    /** 标题后面紧跟的数字/红点：同一父容器里纯数字的 TextView。 */
    private fun findUnreadSibling(title: TextView): TextView? {
        val parent = title.parent as? ViewGroup ?: return null
        for (index in 0 until parent.childCount) {
            val child = parent.getChildAt(index)
            if (child === title || child !is TextView) continue
            val text = child.text?.toString().orEmpty()
            if (text.isNotEmpty() && text.all(Char::isDigit)) return child
        }
        return null
    }

    fun destroy() {
        adapterInstalled = false
        resumeInstalled = false
        hookedAdapter = null
        runCatching { prefs.unregisterOnSharedPreferenceChangeListener(settingsListener) }
        titleRefs.clear()
        itemViewFields.clear()
    }

    private companion object {
        const val LAUNCHER_UI = "com.tencent.mm.ui.LauncherUI"
        const val CONVERSATION_RECYCLER = "com.tencent.mm.ui.conversation.recycler.ConversationRecyclerView"
        const val APPCOMPAT_TOOLBAR = "androidx.appcompat.widget.Toolbar"
        const val NATIVE_TITLE = "微信"

        /** 字段扫描的负结果哨兵：WeakHashMap 能存 null 吗？不能，这里显式占位。 */
        val NONE = Any()

        val WATCHED_KEYS = setOf(
            HomeCardStyleSettings.KEY_ENABLE,
            HomeCardStyleSettings.KEY_MARGIN_H,
            HomeCardStyleSettings.KEY_MARGIN_V,
            HomeCardStyleSettings.KEY_CORNER,
            HomeCardStyleSettings.KEY_ALPHA,
            HomeCardStyleSettings.KEY_TITLE,
            HomeCardStyleSettings.KEY_HIDE_UNREAD
        )
    }
}
