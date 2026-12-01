package h.Hchat.hooks.items.chatanimation

import android.view.View
import android.view.animation.OvershootInterpolator
import io.github.libxposed.api.XposedInterface
import h.Hchat.dexkit.DexMethodCache
import h.Hchat.event.Events
import h.Hchat.hooks.core.BaseFeature
import h.Hchat.hooks.core.DexInstallScheduler
import h.Hchat.hooks.core.FeatureContext
import h.Hchat.hooks.api.message.ChatAdapterBindLocator
import h.Hchat.hooks.api.message.ChatAdapterBinding
import h.Hchat.hooks.core.HookRegistry
import h.Hchat.preferences.HotConfig
import h.Hchat.utils.KavaReflector
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.lang.reflect.Method

/**
 * 聊天消息入场动效。
 *
 * 只对**新插入的最新一条消息**做动画：RecyclerView 复用 View 时不会误动，
 * 滚动、重排、局部刷新也不会误动。判定逻辑见 [ChatAnimationBindGate]。
 *
 * 8.0.80 事实（dexsql 核对）：
 * - 绑定入口是 `com.tencent.mm.ui.chatting.adapter.k#C0(qw5/s0,I)` →
 *   `WxRecyclerAdapter#C0` → `qw5/r#h(...)`，由 `qw5.n0`/`SynchronizedAdapter` 的
 *   `onBindViewHolder` 进入，两者都已在 [ChatAdapterBindLocator] 里覆盖。
 * - `MMChattingListView#m` 里显式 `setItemAnimator(null)` + `setRecycledViewPool(new qw5.a(0x32))`：
 *   没有 ItemAnimator 可用，且同类型 View 复用池有 50 个，所以「按 View 实例只动一次」
 *   必然让新消息全部失效。
 */
class ChatMessageEnterAnimationFeature : BaseFeature() {
    private var runtime: ChatMessageEnterAnimationRuntime? = null

    override fun featureId(): String = ID

    override fun name(): String = "消息入场动效"

    override fun onFeatureInit(context: FeatureContext) {
        registerSettingsProvider(ChatMessageEnterAnimationSettingsProvider())
    }

    override fun onFeatureInstall(context: FeatureContext) {
        // 安装结果一律走 boot 缓冲：功能在启动期安装，而日志采集通常是之后才打开。
        runtime = ChatMessageEnterAnimationRuntime(context) { message, throwable ->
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
        const val ID = "chat_message_enter_animation"
    }
}

private class ChatMessageEnterAnimationRuntime(
    private val context: FeatureContext,
    private val logger: (String, Throwable?) -> Unit
) {
    /** 每个适配器一份判定状态：不同聊天页的适配器互不影响。 */
    private val gates = Collections.synchronizedMap(WeakHashMap<Any, ChatAnimationBindGate>())

    /** 正在播放入场动画的 View → 开始时间（elapsedRealtime），用于兜底超时复位。 */
    private val animating = Collections.synchronizedMap(WeakHashMap<View, Long>())

    /** 同一轮绑定里两参/三参层层回调的深度，只在最外层播放动画。 */
    private val bindDepth = ThreadLocal<Int>()

    /** holder 类 → itemView 字段，避免每次绑定都遍历字段表。 */
    private val itemViewFields = ConcurrentHashMap<Class<*>, Any>()

    /** 适配器类 → `getItemCount()`，避免每次绑定都找方法。 */
    private val itemCountMethods = ConcurrentHashMap<Class<*>, Any>()

    private val bindHitLogged = AtomicBoolean(false)
    private var installed = false

    private val enabled = HotConfig.flag(
        ChatMessageEnterAnimationFeature.ID,
        ChatMessageEnterAnimationSettings.KEY_ENABLED,
        ChatMessageEnterAnimationSettings.DEFAULT_ENABLED
    ) {
        context.configStore().getBoolean(
            ChatMessageEnterAnimationFeature.ID,
            ChatMessageEnterAnimationSettings.KEY_ENABLED,
            ChatMessageEnterAnimationSettings.DEFAULT_ENABLED
        )
    }

    fun enterBind(): Boolean {
        val depth = bindDepth.get() ?: 0
        bindDepth.set(depth + 1)
        return depth == 0
    }

    fun exitBind() {
        val depth = (bindDepth.get() ?: 1) - 1
        if (depth <= 0) bindDepth.remove() else bindDepth.set(depth)
    }

    @Synchronized
    fun install(): Boolean {
        if (installed) return true
        // 聊天列表是 RecyclerView 架构（ChattingDataAdapterV3），没有 getView 调用点。
        // RecyclerView 走 onBindViewHolder(holder, position, payloads)，虚分发命中
        // 继承链上最派生的同步基类，所以定位器返回链上全部重载，运行时按适配器实例过滤。
        val binding = ChatAdapterBindLocator.locate(context, logger) ?: run {
            logger("消息入场动效：未定位到聊天绑定方法", null)
            return false
        }
        var hooked = 0
        val hookedNames = StringBuilder()
        binding.methods.forEach { method ->
            runCatching {
                HookRegistry.get().hook(method, ChatBindHooker(this, binding))
                hooked++
                if (hookedNames.isNotEmpty()) hookedNames.append('、')
                hookedNames.append(method.declaringClass.simpleName)
                hookedNames.append('#').append(method.name)
                hookedNames.append('(').append(method.parameterCount).append(')')
            }.onFailure {
                logger("消息入场动效 Hook 安装失败: ${method.toGenericString()}", it)
            }
        }
        installed = hooked > 0
        if (installed) {
            logger(
                "消息入场动效：已挂载 $hookedNames（适配器 ${binding.adapterClass.simpleName}），" +
                    "开关 ${if (enabled()) "开" else "关"}",
                null
            )
        }
        return installed
    }

    private class ChatBindHooker(
        private val runtime: ChatMessageEnterAnimationRuntime,
        private val binding: ChatAdapterBinding
    ) : XposedInterface.Hooker {
        override fun intercept(chain: XposedInterface.Chain): Any? {
            if (!binding.matches(chain.thisObject)) return chain.proceed()
            // 两参与 payload 三参会在同一轮绑定里层层回调，只在最外层处理，
            // 否则每条消息要跑好几遍反射。
            val outermost = runtime.enterBind()
            try {
                val result = chain.proceed()
                if (outermost) runtime.handleBind(chain.thisObject, chain.args)
                return result
            } finally {
                runtime.exitBind()
            }
        }
    }

    fun destroy() {
        installed = false
        restoreAll()
        gates.clear()
        animating.clear()
        bindDepth.remove()
    }

    /**
     * 绑定完成后的处理。
     *
     * 每次绑定都会走到这里（含复用与局部刷新），所以这里必须显式复位，
     * 否则复用的 View 会把上一次动画的 alpha / translationY 带到别的消息上。
     */
    fun handleBind(adapter: Any?, args: List<Any?>) {
        if (!enabled()) {
            restoreAll()
            return
        }
        val holder = args.getOrNull(0) ?: return
        val view = holderItemView(holder) ?: return
        val position = args.getOrNull(1) as? Int ?: return
        val owner = adapter ?: return
        val count = adapterItemCount(owner)
        if (count <= 0) {
            reset(view)
            return
        }
        val gate = gateFor(owner)
        val decision = gate.onBind(position, count)
        if (gate.hasPendingInsert()) expireAfterLayout(view, gate)
        if (decision == ChatAnimationBindGate.Decision.ANIMATE) {
            animate(view)
            if (bindHitLogged.compareAndSet(false, true)) {
                logger("消息入场动效：新消息已绑定并播放动画（首次）", null)
            }
        } else {
            reset(view)
        }
    }

    private fun gateFor(adapter: Any): ChatAnimationBindGate =
        gates[adapter] ?: ChatAnimationBindGate().also { gates[adapter] = it }

    /**
     * 本轮布局结束后丢弃未兑现的入场机会。
     *
     * 新消息插入时如果最新一行在屏幕外（用户正在翻旧消息），RecyclerView 不会绑定它；
     * 不设过期的话，之后某次普通滚动绑定到末位时会突然多出一个动画。
     */
    private fun expireAfterLayout(view: View, gate: ChatAnimationBindGate) {
        view.post { gate.expirePending() }
    }

    private fun adapterItemCount(adapter: Any): Int {
        val method = itemCountMethod(adapter.javaClass) ?: return -1
        return (KavaReflector.invoke(method, adapter) as? Number)?.toInt() ?: -1
    }

    private fun itemCountMethod(adapterClass: Class<*>): Method? {
        itemCountMethods[adapterClass]?.let { return it as? Method }
        val found = KavaReflector.findMethodRecursive(adapterClass, "getItemCount")
            ?.takeIf { it.parameterCount == 0 && it.returnType == Integer.TYPE }
        itemCountMethods[adapterClass] = found ?: NONE
        return found
    }

    private fun holderItemView(holder: Any): View? {
        val field = itemViewField(holder.javaClass) ?: return null
        return KavaReflector.readField(field, holder) as? View
    }

    private fun itemViewField(holderClass: Class<*>): java.lang.reflect.Field? {
        itemViewFields[holderClass]?.let { return it as? java.lang.reflect.Field }
        var found: java.lang.reflect.Field? = null
        var current: Class<*>? = holderClass
        while (current != null && current != Any::class.java) {
            // RecyclerView.ViewHolder.itemView 就是 View 字段，按类型找最稳。
            found = KavaReflector.declaredFields(current).firstOrNull { it.type == View::class.java }
            if (found != null) break
            current = current.superclass
        }
        itemViewFields[holderClass] = found ?: NONE
        return found
    }

    private fun animate(view: View) {
        val distance = view.resources.displayMetrics.density * START_OFFSET_DP
        // 同一 View 可能被连续复用（发消息后会重绑好几次）：先彻底收掉上一轮，
        // 否则旧动画的结束回调可能永远不来，把 0.90 的缩放永久留在行上。
        stopAnimating(view)
        animating[view] = android.os.SystemClock.elapsedRealtime()
        view.alpha = 0f
        view.scaleX = START_SCALE
        view.scaleY = START_SCALE
        view.translationY = distance
        view.animate()
            .alpha(1f)
            .scaleX(1f)
            .scaleY(1f)
            .translationY(0f)
            .setDuration(DURATION_MS)
            .setInterpolator(OvershootInterpolator(1.15f))
            // 必须用 listener 同时接管「结束」和「取消」：
            // withEndAction 在动画被取消时不会执行，那正是「发完消息自己那行变小」的成因。
            .setListener(object : android.animation.AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: android.animation.Animator) {
                    finishAnimating(view)
                }

                override fun onAnimationCancel(animation: android.animation.Animator) {
                    finishAnimating(view)
                }
            })
            .start()
    }

    /** 当前动画正常结束/被取消：清标记并复位。 */
    private fun finishAnimating(view: View) {
        animating.remove(view)
        applyDefault(view)
    }

    /** 取消并复位某个 View 上的动画（不看标记，无条件收尾）。 */
    private fun stopAnimating(view: View) {
        animating.remove(view)
        runCatching { view.animate().cancel() }
        applyDefault(view)
    }

    /**
     * 非入场行一律复位。
     *
     * 真正在播的那一轮不打断（否则每绑一次就闪一下），但这里加了**超时上限**：
     * 之前只要 View 还在 `animating` 里就无条件跳过复位，一旦结束回调因取消而丢失，
     * 该行会永久停在 0.90 的缩小状态——这就是「发消息后自己那行变小」的成因。
     */
    private fun reset(view: View) {
        val startedAt = synchronized(animating) { animating[view] }
        if (startedAt != null) {
            val elapsed = android.os.SystemClock.elapsedRealtime() - startedAt
            if (elapsed < DURATION_MS + STUCK_GUARD_MS) return
            // 超出正常时长仍在标记里：回调没来，强制收尾。
            stopAnimating(view)
            return
        }
        if (isDefault(view)) return
        runCatching { view.animate().cancel() }
        applyDefault(view)
    }

    private fun isDefault(view: View): Boolean =
        view.alpha == 1f && view.scaleX == 1f && view.scaleY == 1f && view.translationY == 0f

    private fun applyDefault(view: View) {
        view.alpha = 1f
        view.scaleX = 1f
        view.scaleY = 1f
        view.translationY = 0f
    }

    /** 关闭开关 / 功能销毁时，把还在动画或残留变换的 View 全部还原。 */
    private fun restoreAll() {
        val snapshot = synchronized(animating) { animating.keys.toList() }
        if (snapshot.isEmpty()) return
        for (view in snapshot) {
            runCatching { stopAnimating(view) }
        }
        animating.clear()
    }

    private companion object {
        /** 字段/方法扫描的负结果哨兵：ConcurrentHashMap 不能存 null。 */
        val NONE = Any()
        const val DURATION_MS = 200L
        const val START_SCALE = 0.90f
        const val START_OFFSET_DP = 8f
        /** 超过动画时长这么多毫秒仍在标记里，就认定结束回调已丢失并强制复位。 */
        const val STUCK_GUARD_MS = 400L
    }
}
