package h.Hchat.hooks.items.purify

import android.content.SharedPreferences
import android.os.Handler
import android.os.Looper
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import h.Hchat.event.Events
import h.Hchat.hooks.api.core.WeChatApis
import h.Hchat.hooks.api.message.ChatAdapterBindLocator
import h.Hchat.hooks.api.message.ChatAdapterBinding
import h.Hchat.hooks.api.message.LocalNoticeProtection
import h.Hchat.hooks.api.message.LocalNoticeProtectionStore
import h.Hchat.hooks.api.message.NativeSystemMessageAccess
import h.Hchat.hooks.core.BaseFeature
import h.Hchat.hooks.core.DexInstallScheduler
import h.Hchat.hooks.core.FeatureContext
import h.Hchat.hooks.core.HookRegistry
import h.Hchat.utils.HLog
import h.Hchat.utils.KavaReflector
import h.Hchat.utils.SlowPathLog
import io.github.libxposed.api.XposedInterface
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.util.Collections
import java.util.WeakHashMap

/**
 * 界面净化：隐藏首页会话行内的分割线，以及聊天里 type=10000 的系统灰字。
 * 保留精确登记的防撤回及原生红包领取提示，未识别的目标不处理。
 */
class ChatPurifyFeature : BaseFeature() {
    private var runtime: ChatPurifyRuntime? = null

    override fun featureId(): String = ID

    override fun name(): String = "界面净化"

    override fun settingsProviders(): List<h.Hchat.ui.FeatureSettingsProvider> = listOf(ChatPurifySettingsProvider())

    override fun isEnabled(context: FeatureContext): Boolean {
        val prefs = context.configStore().getFeaturePrefs(ID)
        return prefs.getBoolean(KEY_HIDE_DIVIDER, DEFAULT_HIDE_DIVIDER) ||
            prefs.getBoolean(KEY_HIDE_SYSTEM_TIP, DEFAULT_HIDE_SYSTEM_TIP)
    }

    override fun onFeatureInstall(context: FeatureContext) {
        // 安装结果走 boot 缓冲，日志采集可以在安装之后开启。
        runtime = ChatPurifyRuntime(context) { message, throwable ->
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
        val active = runtime ?: return
        if (active.installDivider) {
            DexInstallScheduler.schedule("$ID:$KEY_HIDE_DIVIDER", "${name()} · 分割线") {
                active.installDividerHook()
            }
        }
        if (active.installSystemTip) {
            DexInstallScheduler.schedule("$ID:$KEY_HIDE_SYSTEM_TIP", "${name()} · 系统灰字") {
                active.installSystemTipHook()
            }
        }
    }

    companion object {
        const val ID = "chat_purify"
        const val KEY_HIDE_DIVIDER = "hide_divider"
        const val KEY_HIDE_SYSTEM_TIP = "hide_system_tip"
        const val DEFAULT_HIDE_DIVIDER = false
        const val DEFAULT_HIDE_SYSTEM_TIP = false

        /** 微信的系统提示消息类型。 */
        const val MESSAGE_TYPE_SYSTEM = 10000
    }
}

private class ChatPurifyRuntime(
    private val context: FeatureContext,
    private val logger: (String, Throwable?) -> Unit
) {
    private val prefs = context.configStore().getFeaturePrefs(ChatPurifyFeature.ID)
    val installDivider = prefs.getBoolean(ChatPurifyFeature.KEY_HIDE_DIVIDER, ChatPurifyFeature.DEFAULT_HIDE_DIVIDER)
    val installSystemTip = prefs.getBoolean(ChatPurifyFeature.KEY_HIDE_SYSTEM_TIP, ChatPurifyFeature.DEFAULT_HIDE_SYSTEM_TIP)
    @Volatile private var hideDivider = installDivider
    @Volatile private var hideSystemTip = installSystemTip

    private val mainHandler = Handler(Looper.getMainLooper())
    private val hiddenItems = OwnedVisibilityState<View>({ it.visibility }, { item, state -> item.visibility = state })
    private val hiddenDividers = OwnedVisibilityState<View>({ it.visibility }, { item, state -> item.visibility = state })
    private val knownDividers = Collections.synchronizedMap(WeakHashMap<View, Boolean>())
    private val diagnostics = Collections.synchronizedSet(HashSet<String>())

    /** 同一轮两参/三参绑定只在最外层读写可见性。 */
    private val binding = ThreadLocal<Boolean>()

    private val settingsListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (installSystemTip && (key == null || key == ChatPurifyFeature.KEY_HIDE_SYSTEM_TIP)) {
            hideSystemTip = prefs.getBoolean(ChatPurifyFeature.KEY_HIDE_SYSTEM_TIP, ChatPurifyFeature.DEFAULT_HIDE_SYSTEM_TIP)
            if (!hideSystemTip) mainHandler.post { if (!hideSystemTip) hiddenItems.restoreAll() }
        }
        if (installDivider && (key == null || key == ChatPurifyFeature.KEY_HIDE_DIVIDER)) {
            hideDivider = prefs.getBoolean(ChatPurifyFeature.KEY_HIDE_DIVIDER, ChatPurifyFeature.DEFAULT_HIDE_DIVIDER)
            mainHandler.post {
                if (hideDivider) hideKnownDividers() else hiddenDividers.restoreAll()
            }
        }
    }

    init { prefs.registerOnSharedPreferenceChangeListener(settingsListener) }

    fun destroy() {
        prefs.unregisterOnSharedPreferenceChangeListener(settingsListener)
        hideDivider = false
        hideSystemTip = false
        if (Looper.myLooper() == Looper.getMainLooper()) {
            hiddenItems.restoreAll()
            hiddenDividers.restoreAll()
        } else mainHandler.post {
            hiddenItems.restoreAll()
            hiddenDividers.restoreAll()
        }
        knownDividers.clear()
    }

    fun installDividerHook(): Boolean {
        // 8.0.80：首页分割线是 layout/e54 中 id/d0v 的普通 View。
        val resources = context.hostContext().resources
        val layoutId = resources.getIdentifier(DIVIDER_ROW_LAYOUT, "layout", WECHAT_PACKAGE)
        val dividerId = resources.getIdentifier(DIVIDER_VIEW_ID, "id", WECHAT_PACKAGE)
        if (layoutId == 0 || dividerId == 0) {
            logger("界面净化：找不到首页行布局/分割线资源名（layout/e54 或 id/d0v）", null)
            return false
        }
        val method = KavaReflector.findMethodRecursive(
            LayoutInflater::class.java,
            "inflate",
            Integer.TYPE,
            ViewGroup::class.java,
            java.lang.Boolean.TYPE
        ) ?: run {
            logger("界面净化：找不到 LayoutInflater.inflate(int,ViewGroup,boolean)", null)
            return false
        }
        return runCatching {
            HookRegistry.get().hook(method, DividerRowInflateHooker(this, layoutId, dividerId))
            logger("界面净化：首页行内分割线 inflate Hook 已挂载（layout/e54 → id/d0v）", null)
            true
        }.onFailure { logger("界面净化：首页行分割线 inflate Hook 安装失败", it) }
            .getOrDefault(false)
    }

    private class DividerRowInflateHooker(
        private val runtime: ChatPurifyRuntime,
        private val targetLayoutId: Int,
        private val targetDividerId: Int
    ) : XposedInterface.Hooker {
        override fun intercept(chain: XposedInterface.Chain): Any? {
            val layoutId = chain.args.getOrNull(0) as? Int
            val result = chain.proceed()
            if (layoutId == targetLayoutId) {
                (result as? View)?.let { runtime.onHomeConversationRowInflated(it, targetDividerId) }
            }
            return result
        }
    }

    private fun onHomeConversationRowInflated(root: View, dividerId: Int) {
        val divider = runCatching { root.findViewById<View>(dividerId) }.getOrNull() ?: return
        knownDividers[divider] = true
        if (hideDivider) {
            hiddenDividers.hide(divider)
            if (diagnosing()) recordHit("row-divider", "界面净化：已隐藏首页行内分割线（首次）")
        }
    }

    private fun hideKnownDividers() {
        val snapshot = synchronized(knownDividers) { knownDividers.keys.toList() }
        snapshot.forEach(hiddenDividers::hide)
    }

    fun installSystemTipHook(): Boolean {
        val chatBinding = ChatAdapterBindLocator.locate(context, logger)
        if (chatBinding == null) {
            logger("界面净化：未定位到聊天绑定方法", null)
            return false
        }
        val adapterMessage = resolveAdapterMessage(chatBinding.adapterClass)
        val hooks = chatBinding.methods.mapNotNull { method ->
            val holderClass = method.parameterTypes[0]
            val itemView = KavaReflector.findFieldRecursive(holderClass, "itemView")?.takeIf {
                it.type == View::class.java && !KavaReflector.isStatic(it)
            } ?: return@mapNotNull null
            val messageField = resolveHolderMessage(holderClass)
            if (messageField == null && adapterMessage == null) return@mapNotNull null
            method to SystemTipAccess(itemView, messageField, adapterMessage)
        }
        if (hooks.isEmpty()) {
            logger("界面净化：未找到可验证的聊天行和原生消息访问入口", null)
            return false
        }

        // 安装在 DexInstallScheduler 后台运行。绑定只读内存登记和已缓存的账号。
        val protectedNotices = LocalNoticeProtectionStore.get(context.hostContext())
        if (protectedNotices.hasEntries()) WeChatApis.account()?.selfWxId()
        var hooked = 0
        for ((method, access) in hooks) {
            runCatching {
                HookRegistry.get().hook(method, SystemTipBindHooker(this, chatBinding, access, protectedNotices))
                hooked++
            }.onFailure {
                logger("界面净化：系统提示 Hook 安装失败 ${method.toGenericString()}", it)
            }
        }
        if (hooked > 0) logger("界面净化：系统提示 Hook 已挂载 ×$hooked（${chatBinding.adapterClass.simpleName}）", null)
        return hooked > 0
    }

    private class SystemTipBindHooker(
        private val runtime: ChatPurifyRuntime,
        private val binding: ChatAdapterBinding,
        private val access: SystemTipAccess,
        private val protectedNotices: LocalNoticeProtection
    ) : XposedInterface.Hooker {
        override fun intercept(chain: XposedInterface.Chain): Any? {
            val adapter = chain.thisObject ?: return chain.proceed()
            if (!binding.matches(adapter) || runtime.binding.get() == true) return chain.proceed()
            val holder = chain.args.getOrNull(0) ?: return chain.proceed()
            val view = KavaReflector.readField(access.itemView, holder) as? View ?: return chain.proceed()
            runtime.binding.set(true)
            try {
                // 必须在原生绑定前还原旧行，原生仍可决定新行的可见性。
                runtime.hiddenItems.restore(view)
                val result = chain.proceed()
                if (runtime.hideSystemTip) {
                    val position = chain.args.getOrNull(1) as? Int ?: return result
                    runtime.applySystemTip(access, protectedNotices, holder, adapter, position, view)
                }
                return result
            } finally {
                runtime.binding.remove()
            }
        }
    }

    private fun applySystemTip(
        access: SystemTipAccess,
        protectedNotices: LocalNoticeProtection,
        holder: Any,
        adapter: Any,
        position: Int,
        view: View
    ) {
        val diagnosticsEnabled = diagnosing()
        val started = if (diagnosticsEnabled) SlowPathLog.now() else 0L
        val snapshot = access.message(holder, adapter, position)?.let(NativeSystemMessageAccess::snapshot) ?: return
        if (snapshot.type == ChatPurifyFeature.MESSAGE_TYPE_SYSTEM) {
            if (preserveNotice(protectedNotices, snapshot)) {
                if (diagnosticsEnabled) recordHit("protected-notice", "界面净化：已保留本地系统提示")
            } else {
                hiddenItems.hide(view)
                if (diagnosticsEnabled) recordHit("tip-hit", "界面净化：已命中并隐藏普通系统提示消息（首次）")
            }
        }
        if (diagnosticsEnabled) {
            val elapsed = SlowPathLog.elapsedSince(started)
            if (elapsed >= SLOW_BIND_MS) {
                SlowPathLog.report("purify.bind", elapsed, SLOW_BIND_MS, "界面净化绑定处理", holder.javaClass.simpleName)
            }
        }
    }

    private fun preserveNotice(protectedNotices: LocalNoticeProtection, snapshot: NativeSystemMessageAccess.Snapshot): Boolean {
        if (snapshot.serverId != 0L || !protectedNotices.hasEntries()) return false
        val account = WeChatApis.account()?.cachedSelfWxId().orEmpty()
        // 账号暂不可用时保留可能受保护的本地提示，绑定线程不查询账号。
        if (account.isBlank()) return true
        return protectedNotices.preserve(
            account, snapshot.talker, snapshot.createTime, snapshot.content, snapshot.localId, snapshot.serverId
        )
    }

    private fun resolveHolderMessage(holderClass: Class<*>): Field? {
        var current: Class<*>? = holderClass
        while (current != null && current != Any::class.java) {
            val candidates = KavaReflector.declaredFields(current).filter {
                !KavaReflector.isStatic(it) && isNativeMessageType(it.type)
            }
            if (candidates.isNotEmpty()) return candidates.singleOrNull()
            current = current.superclass
        }
        return null
    }

    private fun resolveAdapterMessage(adapterClass: Class<*>): AdapterMessage? {
        val getItem = KavaReflector.findMethodRecursive(adapterClass, "getItem", Integer.TYPE)?.takeIf {
            KavaReflector.isPublic(it) && !KavaReflector.isAbstract(it) && !KavaReflector.isStatic(it)
        } ?: return null
        if (isNativeMessageType(getItem.returnType)) return AdapterMessage(getItem, getItem.returnType)
        if (!getItem.isBridge || getItem.returnType != Any::class.java || getItem.declaringClass.name != CHAT_ADAPTER) return null

        // 两个已核实的 bridge 目标都从 MvvmList 的内存列表返回当前消息。
        val messageType = verifiedMessageType(adapterClass, "W0", "com.tencent.mm.storage.f9")
            ?: verifiedMessageType(adapterClass, "J0", "com.tencent.mm.storage.e9")
            ?: return null
        return AdapterMessage(getItem, messageType)
    }

    private fun verifiedMessageType(adapterClass: Class<*>, name: String, returnType: String): Class<*>? {
        val method = KavaReflector.findDeclaredMethod(adapterClass, name, Integer.TYPE)?.takeIf {
            KavaReflector.isPublic(it) && !KavaReflector.isAbstract(it) && !KavaReflector.isStatic(it)
        } ?: return null
        return method.returnType.takeIf { it.name == returnType && isNativeMessageType(it) }
    }

    /** 在安装线程校验并填充 NativeSystemMessageAccess 的字段缓存。 */
    private fun isNativeMessageType(type: Class<*>): Boolean =
        type.name.startsWith("com.tencent.mm.storage.") && NativeSystemMessageAccess.isMessageClass(type)

    private class AdapterMessage(val method: Method, val messageType: Class<*>)

    private class SystemTipAccess(
        val itemView: Field,
        private val holderMessage: Field?,
        private val adapterMessage: AdapterMessage?
    ) {
        fun message(holder: Any, adapter: Any, position: Int): Any? {
            // 只把已预热的精确消息类型交给 snapshot，避免绑定时查找字段。
            holderMessage?.let { field ->
                KavaReflector.readField(field, holder)?.takeIf { it.javaClass == field.type }?.let { return it }
            }
            val source = adapterMessage ?: return null
            if (position < 0 || !source.method.declaringClass.isInstance(adapter)) return null
            return KavaReflector.invoke(source.method, adapter, position)?.takeIf { it.javaClass == source.messageType }
        }
    }

    private fun diagnosing(): Boolean = HLog.isCaptureEnabled() || HLog.isStackTraceEnabled()

    private fun recordHit(key: String, message: String) {
        if (diagnostics.add(key)) HLog.e(message)
    }

    private companion object {
        const val WECHAT_PACKAGE = "com.tencent.mm"
        const val CHAT_ADAPTER = "com.tencent.mm.ui.chatting.adapter.k"
        const val DIVIDER_ROW_LAYOUT = "e54"
        const val DIVIDER_VIEW_ID = "d0v"
        const val SLOW_BIND_MS = 8L
    }
}

class ChatPurifySettingsProvider : h.Hchat.ui.SimpleFeatureSettingsProvider(
    ChatPurifyFeature.ID,
    "界面净化",
    "隐藏首页列表分割线、聊天里的系统灰字提示",
    h.Hchat.ui.FeatureSettingsProvider.CATEGORY_PRACTICAL
)
