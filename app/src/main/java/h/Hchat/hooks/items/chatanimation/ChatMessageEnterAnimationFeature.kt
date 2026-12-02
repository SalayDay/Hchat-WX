package h.Hchat.hooks.items.chatanimation

import android.os.SystemClock
import android.view.View
import android.view.ViewParent
import android.view.animation.OvershootInterpolator
import io.github.libxposed.api.XposedInterface
import h.Hchat.R
import h.Hchat.event.Events
import h.Hchat.hooks.api.message.ChatAdapterBindLocator
import h.Hchat.hooks.api.message.ChatAdapterBinding
import h.Hchat.hooks.core.BaseFeature
import h.Hchat.hooks.core.DexInstallScheduler
import h.Hchat.hooks.core.FeatureContext
import h.Hchat.hooks.core.HookRegistry
import h.Hchat.utils.KavaReflector
import java.lang.ref.WeakReference
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.ArrayDeque
import java.util.Collections
import java.util.LinkedHashSet
import java.util.WeakHashMap

/**
 * 聊天消息入场动效。
 *
 * ## 只装一个绑定入口
 *
 * 8.0.80 的 `RecyclerView` 走 `onBindViewHolder(holder, position, payloads)` 虚分发，
 * 命中的是继承链上**最派生**的那个三参覆写（`SynchronizedAdapter`）。旧实现把
 * `qw5.n0#onBindViewHolder(2)`、`qw5.n0#onBindViewHolder(3)` 和
 * `SynchronizedAdapter#onBindViewHolder(3)` 三条全部挂上，同一次绑定会被层层回调，
 * 只能靠 ThreadLocal 深度计数去重——那本身也是一次次多余的回调。
 *
 * 现在只选**一个**入口：优先三参（payload）重载，取声明类在继承链上最深的那个；
 * 没有三参时退回两参。运行时不再需要深度计数。
 *
 * ## 只在“真正的新消息”上播放
 *
 * 同时满足以下条件才播放，任何一条不满足都只做复位：
 *
 * 1. **不在首屏批量绑定期**：进入聊天页后 [ENTER_WARMUP_MS] 内只对齐条目基线。
 * 2. **不是局部刷新**：payload 非空的绑定是 item 内容变更，不是新增。
 * 3. **条目数确实增长**：与上一次观测相比增加 1～`ChatAnimationBindGate.MAX_GROWTH_FOR_INSERT`
 *    条；加载历史 / 清空 / 重排都不算。
 * 4. **在列表底部**：`position >= itemCount - 2`。
 * 5. **列表已静止**：`RecyclerView.getScrollState() == SCROLL_STATE_IDLE`，
 *    拖动与惯性滚动期间一律不播。
 * 6. **同一批插入只播一次**：按「适配器身份 + 条目总数」记指纹，有界保留
 *    [PLAYED_CAPACITY] 条；同一个 View 在 [DEDUP_WINDOW_MS] 内也不重复开播。
 *
 * ## 动画实现
 *
 * 只改 `alpha` / `scaleX` / `scaleY` 三个纯 GPU 属性，不碰 translation、不触发
 * `requestLayout()`；`withLayer()` 让这一行在动画期间走硬件层。缓冲器与插值器
 * 都是进程内单例，动画过程零分配。
 *
 * ## 热路径约束
 *
 * `onBindViewHolder` 内不做反射查找、不读配置文件、不打日志：
 * - `itemView` 字段、`getItemCount()`、`getScrollState()` 都在安装期解析一次；
 * - 开关走共享偏好监听器缓存的 volatile 布尔；
 * - 滚动状态只在“疑似新增”时才查询，普通滚动绑定完全不走反射。
 */
class ChatMessageEnterAnimationFeature : BaseFeature() {
    private var runtime: ChatMessageEnterAnimationRuntime? = null

    override fun featureId(): String = ID

    override fun name(): String = "消息入场动效"

    override fun settingsProviders(): List<h.Hchat.ui.FeatureSettingsProvider> =
        listOf(ChatMessageEnterAnimationSettingsProvider())

    override fun isEnabled(context: FeatureContext): Boolean = context.configStore().getBoolean(
        ID,
        ChatMessageEnterAnimationSettings.KEY_ENABLED,
        ChatMessageEnterAnimationSettings.DEFAULT_ENABLED
    )

    override fun onFeatureInstall(context: FeatureContext) {
        // 安装结果走 boot 缓冲：功能在启动期安装，用户通常过几秒才打开日志采集。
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
    /** 每个适配器一份判定状态（一个聊天页一个适配器）。 */
    private val gates = Collections.synchronizedMap(WeakHashMap<Any, ChatAnimationBindGate>())

    /** 常见情况是连续同一个适配器，用一对 volatile 字段跳过 Map 查询。 */
    @Volatile private var hotAdapter: Any? = null
    @Volatile private var hotGate: ChatAnimationBindGate? = null

    /** 正在播放动画的 View，容量有限，仅用于关闭开关/销毁时强制复位。 */
    private val animating = ArrayDeque<WeakReference<View>>()

    /** 已播放指纹，有界 LinkedHashSet：只保留最近 [PLAYED_CAPACITY] 批插入。 */
    private val played = LinkedHashSet<Long>()

    /** View 上的三个标记位；用 generateViewId 保证不与宿主自身的 tag 冲突。 */
    private val tagAnimStart = R.id.hchat_chat_animation_start
    private val tagLastAnim = R.id.hchat_chat_animation_last
    private val tagRecycler = R.id.hchat_chat_animation_recycler

    private val interpolator = OvershootInterpolator(OVERSHOOT_TENSION)

    private val prefs = context.configStore().getFeaturePrefs(ChatMessageEnterAnimationFeature.ID)

    @Volatile private var enabled = prefs.getBoolean(
        ChatMessageEnterAnimationSettings.KEY_ENABLED,
        ChatMessageEnterAnimationSettings.DEFAULT_ENABLED
    )

    private val settingsListener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == null || key == ChatMessageEnterAnimationSettings.KEY_ENABLED) {
            enabled = prefs.getBoolean(
                ChatMessageEnterAnimationSettings.KEY_ENABLED,
                ChatMessageEnterAnimationSettings.DEFAULT_ENABLED
            )
            if (!enabled) restoreAll()
        }
    }

    /** 安装期解析一次，绑定期只做调用。 */
    @Volatile private var recyclerClass: Class<*>? = null
    @Volatile private var scrollStateMethod: Method? = null

    private var installed = false

    fun install(): Boolean {
        if (installed) return true
        val binding = ChatAdapterBindLocator.locate(context, logger) ?: run {
            logger("消息入场动效：未定位到聊天绑定方法", null)
            return false
        }
        val entry = selectEntry(binding.methods) ?: run {
            logger("消息入场动效：绑定方法列表为空", null)
            return false
        }
        val holderClass = entry.parameterTypes[0]
        val itemView = itemViewField(holderClass) ?: run {
            logger("消息入场动效：holder 上找不到 itemView 字段: ${holderClass.name}", null)
            return false
        }
        val countFn = resolveCountMethod(binding.adapterClass) ?: run {
            logger("消息入场动效：适配器上找不到 getItemCount: ${binding.adapterClass.name}", null)
            return false
        }
        val rvClass = KavaReflector.loadClass(RECYCLER_VIEW, context.hostClassLoader())
        val scrollMethod = rvClass?.let { clazz ->
            KavaReflector.findMethodRecursive(clazz, "getScrollState")
                ?.takeIf { it.parameterCount == 0 && it.returnType == Integer.TYPE && !Modifier.isStatic(it.modifiers) }
        }
        recyclerClass = rvClass
        scrollStateMethod = scrollMethod
        countRef = countFn

        val hooked = runCatching {
            HookRegistry.get().hook(entry, ChatBindHooker(this, binding, itemView))
            true
        }.getOrElse {
            logger("消息入场动效 Hook 安装失败: ${entry.toGenericString()}", it)
            false
        }
        if (!hooked) return false

        if (!prefsRegistered) {
            prefs.registerOnSharedPreferenceChangeListener(settingsListener)
            prefsRegistered = true
        }
        installed = true
        logger(
            "消息入场动效：已挂载唯一入口 ${entry.declaringClass.simpleName}#${entry.name}" +
                "(${entry.parameterCount})（适配器 ${binding.adapterClass.simpleName}）；" +
                "首屏静默 ${ENTER_WARMUP_MS}ms、仅底部新消息、滚动中不播、" +
                "滚动状态=${if (scrollMethod != null) "可读" else "不可读，按静止处理"}",
            null
        )
        return true
    }

    private var prefsRegistered = false

    private fun selectEntry(methods: List<Method>): Method? {
        if (methods.isEmpty()) return null
        // 三参 payload 版本才是 RecyclerView 真正虚分发的入口；没有它才退回两参。
        val payload = methods.filter { it.parameterCount == 3 }
        val pool = if (payload.isNotEmpty()) payload else methods
        return pool.maxByOrNull { classDepth(it.declaringClass) }
    }

    private fun classDepth(clazz: Class<*>): Int {
        var depth = 0
        var current: Class<*>? = clazz
        while (current != null) {
            depth++
            current = current.superclass
        }
        return depth
    }

    private fun resolveCountMethod(adapterClass: Class<*>): Method? =
        KavaReflector.findMethodRecursive(adapterClass, "getItemCount")
            ?.takeIf { it.parameterCount == 0 && it.returnType == Integer.TYPE && !Modifier.isStatic(it.modifiers) }

    private fun itemViewField(holderClass: Class<*>): Field? {
        KavaReflector.findFieldRecursive(holderClass, "itemView")
            ?.takeIf { View::class.java.isAssignableFrom(it.type) && !Modifier.isStatic(it.modifiers) }
            ?.let { return it }
        var current: Class<*>? = holderClass
        while (current != null && current != Any::class.java) {
            KavaReflector.declaredFields(current).singleOrNull {
                it.type == View::class.java && !Modifier.isStatic(it.modifiers)
            }?.let { return it }
            current = current.superclass
        }
        return null
    }

    fun destroy() {
        installed = false
        if (prefsRegistered) {
            prefs.unregisterOnSharedPreferenceChangeListener(settingsListener)
            prefsRegistered = false
        }
        restoreAll()
        synchronized(gates) { gates.clear() }
        synchronized(played) { played.clear() }
        hotAdapter = null
        hotGate = null
    }

    private class ChatBindHooker(
        private val runtime: ChatMessageEnterAnimationRuntime,
        private val binding: ChatAdapterBinding,
        private val itemView: Field
    ) : XposedInterface.Hooker {
        override fun intercept(chain: XposedInterface.Chain): Any? {
            if (!runtime.enabled) return chain.proceed()
            val adapter = chain.thisObject ?: return chain.proceed()
            if (!binding.matches(adapter)) return chain.proceed()
            val result = chain.proceed()
            val holder = chain.getArg(0) ?: return result
            val position = (chain.getArg(1) as? Number)?.toInt() ?: return result
            val view = KavaReflector.readField(itemView, holder) as? View ?: return result
            runtime.onBind(adapter, view, position, chain.getArg(2))
            return result
        }
    }

    /**
     * 绑定完成后的判定。这里必须保持零分配、零日志、零配置读取。
     */
    private fun onBind(adapter: Any, view: View, position: Int, payloads: Any?) {
        val now = SystemClock.elapsedRealtime()
        // 局部刷新的 payload 非空：内容变更，不是新消息。
        if (payloads is Collection<*> && payloads.isNotEmpty()) {
            settle(view, now)
            return
        }
        val gate = gateFor(adapter)
        // 拖动 / 惯性滚动期间一律不播，也不去求条目数（一次反射都省掉）。
        if (scrollState(view) != SCROLL_STATE_IDLE) {
            gate.markScrolling()
            settle(view, now)
            return
        }
        val count = itemCount(adapter)
        if (count <= 0) {
            settle(view, now)
            return
        }
        // 滚动停下后重新对齐基线：滚动期间到达的消息不再补播。
        if (gate.consumeScrollReset()) {
            gate.align(count, now)
            settle(view, now)
            return
        }
        val previous = gate.lastCount()
        if (previous < 0 || gate.firstSeenAt() == 0L || now - gate.firstSeenAt() < ENTER_WARMUP_MS) {
            // 首屏批量绑定：只记录基线，不播动画。
            gate.align(count, now)
            settle(view, now)
            return
        }
        if (gate.pendingExpired(now, PENDING_TTL_MS)) gate.expirePending()

        when (gate.onBind(position, count, now)) {
            ChatAnimationBindGate.Decision.ANIMATE -> Unit
            ChatAnimationBindGate.Decision.RESET -> {
                settle(view, now)
                return
            }
        }

        val lastAnimated = view.getTag(tagLastAnim) as? Long
        if (lastAnimated != null && now - lastAnimated < DEDUP_WINDOW_MS) {
            settle(view, now)
            return
        }
        val fingerprint = fingerprint(adapter, count)
        if (markPlayed(fingerprint)) {
            settle(view, now)
            return
        }
        view.setTag(tagLastAnim, now)
        play(view, now)
    }

    private fun itemCount(adapter: Any): Int {
        val method = countRef ?: return 0
        return runCatching { method.invoke(adapter) as? Int ?: 0 }.getOrDefault(0)
    }

    @Volatile private var countRef: Method? = null

    private fun gateFor(adapter: Any): ChatAnimationBindGate {
        val hot = hotGate
        if (hotAdapter === adapter && hot != null) return hot
        synchronized(gates) {
            gates[adapter]?.let { existing ->
                hotAdapter = adapter
                hotGate = existing
                return existing
            }
            val created = ChatAnimationBindGate()
            gates[adapter] = created
            hotAdapter = adapter
            hotGate = created
            return created
        }
    }

    /** 只留最近 [PLAYED_CAPACITY] 条；返回 true 表示这批插入已经播过。 */
    private fun markPlayed(fingerprint: Long): Boolean {
        synchronized(played) {
            if (!played.add(fingerprint)) return true
            while (played.size > PLAYED_CAPACITY) {
                val eldest = played.iterator()
                if (!eldest.hasNext()) break
                eldest.next()
                eldest.remove()
            }
            return false
        }
    }

    private fun fingerprint(adapter: Any, count: Int): Long =
        (System.identityHashCode(adapter).toLong() shl 21) xor count.toLong()

    private fun scrollState(view: View): Int {
        val method = scrollStateMethod ?: return SCROLL_STATE_IDLE
        val recycler = recyclerOf(view) ?: return SCROLL_STATE_IDLE
        return runCatching { (method.invoke(recycler) as? Int) ?: SCROLL_STATE_IDLE }
            .getOrDefault(SCROLL_STATE_IDLE)
    }

    private fun recyclerOf(view: View): Any? {
        view.getTag(tagRecycler)?.let { return it }
        val clazz = recyclerClass ?: return null
        var parent: ViewParent? = view.parent
        var guard = 0
        while (parent != null && guard < MAX_PARENT_DEPTH) {
            if (clazz.isInstance(parent)) {
                view.setTag(tagRecycler, parent)
                return parent
            }
            parent = parent.parent
            guard++
        }
        return null
    }

    /**
     * 不播动画的复用项强制复位；正在播放（未超时）的那一行不打断，避免闪一下。
     */
    private fun settle(view: View, now: Long) {
        val started = view.getTag(tagAnimStart) as? Long
        if (started != null) {
            if (now - started < DURATION_MS) return
            runCatching { view.animate().cancel() }
            view.setTag(tagAnimStart, null)
        }
        if (view.alpha != 1f) view.alpha = 1f
        if (view.scaleX != 1f) view.scaleX = 1f
        if (view.scaleY != 1f) view.scaleY = 1f
        if (view.translationY != 0f) view.translationY = 0f
    }

    private fun play(view: View, now: Long) {
        // 复用 View 可能刚播过一轮：先彻底收掉，避免旧动画回调写回中间值。
        runCatching { view.animate().cancel() }
        view.alpha = START_ALPHA
        view.scaleX = START_SCALE
        view.scaleY = START_SCALE
        view.translationY = 0f
        view.setTag(tagAnimStart, now)
        trackAnimating(view)
        view.animate()
            .alpha(1f)
            .scaleX(1f)
            .scaleY(1f)
            .setDuration(DURATION_MS)
            .setInterpolator(interpolator)
            .withLayer()
            .start()
    }

    private fun trackAnimating(view: View) {
        synchronized(animating) {
            while (animating.size >= MAX_TRACKED_VIEWS) animating.pollFirst()
            animating.addLast(WeakReference(view))
        }
    }

    /** 关闭开关 / 销毁时把残留的变换全部还原。 */
    private fun restoreAll() {
        val snapshot = synchronized(animating) {
            ArrayList(animating).also { animating.clear() }
        }
        for (reference in snapshot) {
            val view = reference.get() ?: continue
            runCatching { view.animate().cancel() }
            view.setTag(tagAnimStart, null)
            view.alpha = 1f
            view.scaleX = 1f
            view.scaleY = 1f
            view.translationY = 0f
        }
    }

    private companion object {
        const val RECYCLER_VIEW = "androidx.recyclerview.widget.RecyclerView"
        /** RecyclerView.SCROLL_STATE_IDLE */
        const val SCROLL_STATE_IDLE = 0
        const val MAX_PARENT_DEPTH = 4

        /** 进入聊天页后的首屏批量绑定静默窗口。 */
        const val ENTER_WARMUP_MS = 450L
        /** 同一 View 内两次入场动画的最小间隔。 */
        const val DEDUP_WINDOW_MS = 100L
        /** 待播入库资格的有效期：超时说明最新一行当时不在屏内，丢弃。 */
        const val PENDING_TTL_MS = 300L
        /** 已播放指纹的保留上限。 */
        const val PLAYED_CAPACITY = 50
        /** 参与强制复位的 View 上限。 */
        const val MAX_TRACKED_VIEWS = 32

        const val DURATION_MS = 200L
        const val START_SCALE = 0.92f
        const val START_ALPHA = 0f
        const val OVERSHOOT_TENSION = 0.8f
    }
}
