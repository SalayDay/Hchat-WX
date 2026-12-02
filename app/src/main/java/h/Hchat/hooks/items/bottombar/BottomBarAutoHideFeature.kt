package h.Hchat.hooks.items.bottombar

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import io.github.libxposed.api.XposedInterface
import h.Hchat.dexkit.DexMethodCache
import h.Hchat.event.Events
import h.Hchat.hooks.core.BaseFeature
import h.Hchat.hooks.core.DexInstallScheduler
import h.Hchat.hooks.core.FeatureContext
import h.Hchat.hooks.core.HookRegistry
import h.Hchat.hooks.items.custombottombar.CustomBottomBarFeature
import h.Hchat.preferences.HotConfig
import h.Hchat.utils.KavaReflector
import java.lang.ref.WeakReference
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.Collections
import java.util.WeakHashMap

/**
 * 首页悬浮底栏的滑动收起。
 *
 * 只作用于模块自己加的悬浮底栏（`CustomBottomBarFeature.FLOATING_BOTTOM_BAR_TAG`），
 * 微信原生底栏和其它列表完全不受影响；用户没开悬浮底栏时整条链路空转。
 *
 * ## 为什么挂 `ConversationRecyclerView#dispatchTouchEvent`
 *
 * 8.0.80 的首页会话列表是
 * `com.tencent.mm.ui.conversation.recycler.ConversationRecyclerView`
 * （继承 `WxRecyclerView` → `X2CRecyclerView` → `RecyclerView`）。
 * 它**没有重写** `onTouchEvent`，只重写了 `dispatchTouchEvent(MotionEvent)`（187 opcode），
 * 而且自身有「顶部分组 / 任务栏」分支会吞掉一部分事件直接返回。
 *
 * 挂在 `RecyclerView#onTouchEvent` 上有两个硬伤：
 * 1. ACTION_DOWN 通常被子行消费，RecyclerView 只会在自己开始拦截后才收到 MOVE/UP，
 *    所以「按下时的滚动偏移基线」经常压根拿不到；
 * 2. 上面那些吞事件的业务分支不会走到 `onTouchEvent`。
 *
 * `dispatchTouchEvent` 是每次触摸的必经入口，能看到完整手势，因此改挂到这里，
 * 方向直接用手指的 Y 位移判断（见 [BottomBarScrollGesture]），不再读滚动偏移。
 */
class BottomBarAutoHideFeature : BaseFeature() {
    private var runtime: BottomBarAutoHideRuntime? = null

    override fun featureId(): String = ID

    override fun name(): String = "悬浮底栏滑动隐藏"

    override fun settingsProviders(): List<h.Hchat.ui.FeatureSettingsProvider> = listOf(BottomBarAutoHideSettingsProvider())

    override fun isEnabled(context: FeatureContext): Boolean = context.configStore().getBoolean(
        ID, BottomBarAutoHideSettings.KEY_ENABLED, BottomBarAutoHideSettings.DEFAULT_ENABLED
    )


    override fun onFeatureInstall(context: FeatureContext) {
        // 安装结果一律走 boot 缓冲：功能在启动期安装，而日志采集通常是之后才打开。
        runtime = BottomBarAutoHideRuntime(context) { message, throwable ->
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
        const val ID = "bottom_bar_auto_hide"
    }
}

private class BottomBarAutoHideRuntime(
    private val context: FeatureContext,
    private val logger: (String, Throwable?) -> Unit
) {
    /** 已收起的底栏：只在模块自己改过 translationY 时才记录，便于原样还原。 */
    private val hidden = Collections.synchronizedMap(WeakHashMap<View, Boolean>())

    /** 底栏 View 的 Context 会持有 Activity，因此缓存的值也必须是弱引用。 */
    private val bars = Collections.synchronizedMap(WeakHashMap<Activity, WeakReference<View>>())

    private val cachePrefs = DexMethodCache.prefs(
        context.hostContext(),
        "Hchat_bottom_bar_auto_hide_cache"
    )

    /** 阈值按屏幕密度换算，避免不同 dpi 下手感差异。 */
    private val gesture = BottomBarScrollGesture(
        hideThresholdPx = context.hostContext().resources.displayMetrics.density *
            BottomBarScrollGesture.DEFAULT_THRESHOLD_DP,
        showThresholdPx = context.hostContext().resources.displayMetrics.density *
            BottomBarScrollGesture.DEFAULT_THRESHOLD_DP
    )

    private val enabled = HotConfig.flag(
        BottomBarAutoHideFeature.ID,
        BottomBarAutoHideSettings.KEY_ENABLED,
        BottomBarAutoHideSettings.DEFAULT_ENABLED
    ) {
        context.configStore().getBoolean(
            BottomBarAutoHideFeature.ID,
            BottomBarAutoHideSettings.KEY_ENABLED,
            BottomBarAutoHideSettings.DEFAULT_ENABLED
        )
    }

    private var installed = false

    @Synchronized
    fun install(): Boolean {
        if (installed) return true
        val listClass = KavaReflector.loadClass(CONVERSATION_LIST_CLASS, context.hostClassLoader())
            ?: run {
                logger("悬浮底栏滑动隐藏：找不到 $CONVERSATION_LIST_CLASS", null)
                return false
            }
        val method = locateDispatchTouch(listClass) ?: run {
            logger("悬浮底栏滑动隐藏：找不到 dispatchTouchEvent", null)
            return false
        }
        return runCatching {
            HookRegistry.get().hook(method, ConversationTouchHooker(this))
            installed = true
            logger(
                "悬浮底栏滑动隐藏：已挂载 ${listClass.simpleName}#dispatchTouchEvent，" +
                    "开关 ${if (enabled()) "开" else "关"}",
                null
            )
            true
        }.getOrElse {
            logger("悬浮底栏滑动隐藏 Hook 安装失败", it)
            false
        }
    }

    private class ConversationTouchHooker(
        private val runtime: BottomBarAutoHideRuntime
    ) : XposedInterface.Hooker {
        override fun intercept(chain: XposedInterface.Chain): Any? {
            // 原方法会在某些分支里改写 MotionEvent（setAction(CANCEL)），
            // 所以先把方向和坐标取出来，再放行。
            val event = chain.getArg(0) as? MotionEvent ?: return chain.proceed()
            val action = event.actionMasked
            val y = if (action == MotionEvent.ACTION_DOWN || action == MotionEvent.ACTION_MOVE) event.y else 0f
            val list = chain.thisObject as? View ?: return chain.proceed()
            val result = chain.proceed()
            runtime.handleTouch(list, action, y)
            return result
        }
    }

    fun destroy() {
        installed = false
        restoreAll()
        gesture.reset()
        bars.clear()
        hidden.clear()
    }

    private fun locateDispatchTouch(listClass: Class<*>): Method? {
        val runtimeKey = DexMethodCache.runtimeKey(
            context.hostContext(),
            context.hostClassLoader()
        )
        DexMethodCache.load(cachePrefs, runtimeKey, context.hostClassLoader(), CACHE_KEY)
            ?.takeIf { isDispatchTouch(it, listClass) }
            ?.let { return it }
        val found = KavaReflector.findMethod(
            listClass,
            "dispatchTouchEvent",
            MotionEvent::class.java
        )?.takeIf { isDispatchTouch(it, listClass) }
        if (found == null) {
            DexMethodCache.clear(cachePrefs, runtimeKey, CACHE_KEY)
        } else {
            DexMethodCache.save(cachePrefs, runtimeKey, CACHE_KEY, found)
        }
        return found
    }

    private fun isDispatchTouch(method: Method, listClass: Class<*>): Boolean {
        if (Modifier.isStatic(method.modifiers) || Modifier.isAbstract(method.modifiers)) return false
        if (!listClass.isAssignableFrom(method.declaringClass)) return false
        return method.parameterTypes.size == 1 &&
            method.parameterTypes[0] == MotionEvent::class.java &&
            method.returnType == Boolean::class.javaPrimitiveType
    }

    /**
     * 一次触摸事件。
     *
     * @param action 已经在放行原方法前取好的 `MotionEvent.actionMasked`
     * @param y 放行前的手指纵坐标
     */
    fun handleTouch(list: View, action: Int, y: Float) {
        if (!enabled()) {
            gesture.reset()
            // 关闭开关后必须恢复原状：把还收着的底栏立即放回来。
            restoreAll()
            return
        }
        when (action) {
            MotionEvent.ACTION_DOWN -> {
                // 每次手势开始才解析一次底栏，MOVE 阶段零视图树扫描。
                resolveBar(list)
                gesture.onDown(y)
            }
            MotionEvent.ACTION_MOVE -> {
                when (gesture.onMove(y)) {
                    BottomBarScrollGesture.Action.HIDE -> applyHide(list, true)
                    BottomBarScrollGesture.Action.SHOW -> applyHide(list, false)
                    BottomBarScrollGesture.Action.NONE -> Unit
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                gesture.onUp()
                applyHide(list, false)
            }
            else -> Unit
        }
    }

    private fun applyHide(list: View, hide: Boolean) {
        val activity = findActivity(list.context) ?: return
        val bar = bars[activity]?.get() ?: return
        if (hide) hideBar(bar) else showBar(bar)
    }

    /** 解包 ContextWrapper 链：RecyclerView 的 context 不一定是 Activity。 */
    private fun findActivity(context: Context?): Activity? {
        var current: Context? = context
        var guard = 0
        while (current != null && guard < 8) {
            if (current is Activity) return current
            current = (current as? ContextWrapper)?.baseContext
            guard++
        }
        return null
    }

    /** 只在手势开始时调用；缓存命中就不再扫视图树。 */
    private fun resolveBar(list: View) {
        val activity = findActivity(list.context) ?: return
        val cached = bars[activity]?.get()
        if (cached != null && cached.isAttachedToWindow) return
        val decor = activity.window?.decorView as? ViewGroup ?: return
        val found = decor.findViewWithTag<View>(CustomBottomBarFeature.FLOATING_BOTTOM_BAR_TAG)
        if (found == null) {
            bars.remove(activity)
        } else if (found !== cached) {
            bars[activity] = WeakReference(found)
        }
    }

    private fun hideBar(bar: View) {
        if (bar.visibility != View.VISIBLE) return
        if (hidden[bar] == true) return
        if (bar.height <= 0) return
        hidden[bar] = true
        val offset = bar.height + bar.resources.displayMetrics.density * SLIDE_EXTRA_DP
        bar.animate()
            .translationY(offset)
            .setDuration(SLIDE_DURATION_MS)
            .start()
        // 让「置顶聊天」胶囊跟着一起收起。
        h.Hchat.hooks.items.custombottombar.FloatingBarVisibilityBus.notifyChanged(true)
    }

    private fun showBar(bar: View) {
        if (hidden[bar] != true) return
        hidden[bar] = false
        bar.animate()
            .translationY(0f)
            .setDuration(SLIDE_DURATION_MS)
            .start()
        h.Hchat.hooks.items.custombottombar.FloatingBarVisibilityBus.notifyChanged(false)
    }

    /** 关闭开关 / 功能销毁时原样还原，不留偏移。 */
    private fun restoreAll() {
        val snapshot = synchronized(hidden) {
            if (hidden.isEmpty()) return
            hidden.keys.toList()
        }
        for (bar in snapshot) {
            runCatching {
                bar.animate().cancel()
                bar.translationY = 0f
            }
        }
        hidden.clear()
        h.Hchat.hooks.items.custombottombar.FloatingBarVisibilityBus.notifyChanged(false)
    }

    private companion object {
        const val CONVERSATION_LIST_CLASS =
            "com.tencent.mm.ui.conversation.recycler.ConversationRecyclerView"
        /** v2：从 RecyclerView#onTouchEvent 换成会话列表 dispatchTouchEvent，旧缓存必须失效。 */
        val CACHE_KEY: String = "conversation_" + "dispatch_touch_v2"
        const val SLIDE_DURATION_MS = 180L
        const val SLIDE_EXTRA_DP = 8f
    }
}
