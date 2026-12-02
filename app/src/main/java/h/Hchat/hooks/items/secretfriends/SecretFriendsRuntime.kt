package h.Hchat.hooks.items.secretfriends

import android.app.Activity
import android.app.Notification
import android.app.NotificationManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.text.Editable
import android.text.TextWatcher
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import io.github.libxposed.api.XposedInterface
import h.Hchat.dexkit.DexMethodCache
import h.Hchat.hooks.api.core.WeChatApis
import h.Hchat.hooks.core.FeatureContext
import h.Hchat.hooks.core.HookRegistry
import h.Hchat.hooks.items.conversationgroup.ConversationGroupHomeProjection
import h.Hchat.hooks.items.quickcontactedit.ConversationMenuLocator
import h.Hchat.preferences.HchatStorage
import h.Hchat.utils.HLog
import h.Hchat.utils.KavaReflector
import java.lang.ref.WeakReference
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 密友运行时：全部 Hook 只在功能开启时安装（`FeatureManager` 门禁）。
 *
 * 设计约束：
 * - 名单与解锁态都在 [SecretFriendsStore] 的内存快照里，热路径零磁盘、零反射；
 * - 首页隐藏复用 [ConversationGroupHomeProjection] 的 provider 组合 API，
 *   只追加、不覆盖聊天分组自己的隐藏规则；
 * - 通知拦截走 `NotificationManager#notify`（Android 公共 API），不依赖微信类名；
 * - 解锁监听挂在 Activity 生命周期上，不挂全局 `setText`。
 */
internal class SecretFriendsRuntime(
    private val context: FeatureContext,
    private val logger: (String, Throwable?) -> Unit
) {
    private val app: Context = context.hostContext().applicationContext ?: context.hostContext()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val installed = AtomicBoolean(false)
    private val hooked = HashSet<Method>()

    /** 已挂过口令监听的搜索页；弱引用，页面销毁自然回收。 */
    private val watchers = Collections.synchronizedMap(WeakHashMap<Activity, Boolean>())

    private val titleLongPressBound = Collections.synchronizedMap(WeakHashMap<View, Boolean>())

    @Volatile private var hiddenUnread = 0

    private val tagHiddenRow = h.Hchat.R.id.hchat_secret_friend_row
    @Volatile private var namesCache: Set<String> = emptySet()
    @Volatile private var namesCacheAt = 0L

    private val unreadExecutor = java.util.concurrent.Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "Hchat-SecretUnread").apply { isDaemon = true }
    }

    @Volatile private var hiddenHandle: AutoCloseable? = null

    @Volatile private var screenReceiver: BroadcastReceiver? = null

    /** 待确认的后台判定：onPause 后延迟检查当前活动是否为空。 */
    private val lockCheck = Runnable {
        val activity = runCatching { WeChatApis.currentActivity()?.currentActivity() }.getOrNull()
        if (activity == null || activity.isFinishing || activity.isDestroyed) lockAndRefresh()
    }

    fun install() {
        SecretFriendsStore.attach(app)
        if (!installed.compareAndSet(false, true)) return
        installHomeProvider()
        installActivityHooks()
        installNotificationHooks()
        installBadgeHook()
        installRowHiders()
        installMenuHook()
        scheduleUnreadRefresh()
        registerScreenReceiver()
        logger("微信密友：已安装（锁定态=${!SecretFriendsStore.unlocked()}，名单=${SecretFriendsStore.names().size}）", null)
    }

    // ------------------------------------------------------------ 首页过滤

    private fun installHomeProvider() {
        if (hiddenHandle != null) return
        runCatching {
            ConversationGroupHomeProjection.install(context)
            hiddenHandle = ConversationGroupHomeProjection.addHiddenProvider { SecretFriendsStore.hiddenSnapshot() }
        }.onFailure {
            logger("微信密友：首页过滤接入失败", it)
        }
    }

    private fun refreshHome() {
        runCatching { ConversationGroupHomeProjection.notifyHiddenChanged() }
            .onFailure { HLog.e("[Hchat:SecretFriends] 刷新首页失败", it) }
    }

    private fun lockAndRefresh() {
        if (!SecretFriendsStore.unlocked()) return
        SecretFriendsStore.lock()
        refreshHome()
        scheduleUnreadRefresh()
    }

    // ------------------------------------------------------------ 生命周期

    private fun installActivityHooks() {
        val resume = runCatching {
            Activity::class.java.getDeclaredMethod("onResume")
        }.getOrNull()
        val pause = runCatching {
            Activity::class.java.getDeclaredMethod("onPause")
        }.getOrNull()
        resume?.let { hook(it, ResumeHooker(this)) }
        pause?.let { hook(it, PauseHooker(this)) }
    }

    private fun onResume(activity: Activity) {
        if (!SecretFriendsStore.enabled()) return
        bindSearchUnlock(activity)
        bindTitleLongPress(activity)
        if (activity.javaClass.name == CONTACT_LIST_UI) bindContactRows(activity)
    }

    /**
     * 通讯录页的行隐藏。
     *
     * 8.0.80 已核对通讯录页是 `com.tencent.mm.ui.mvvm.MvvmContactListUI`，列表是
     * `WxRecyclerView`。这里不猜适配器混淆名：页面恢复后拿到真实 adapter 实例，
     * 沿继承链取最深的非框架两参绑定实现挂 Hook，复用搜索页同一套文本命中规则。
     */
    private fun bindContactRows(activity: Activity) {
        val decor = activity.window?.decorView as? ViewGroup ?: return
        val recyclers = ArrayList<View>(2)
        collectRecyclers(decor, recyclers, 0)
        recyclers.forEach { recycler ->
            val adapter = KavaReflector.invokeMethod(recycler, "getAdapter") ?: return@forEach
            val method = deepestBind(adapter.javaClass) ?: return@forEach
            if (!hooked.contains(method)) hook(method, RowBindHooker(this))
        }
    }

    private fun collectRecyclers(root: View, out: MutableList<View>, depth: Int) {
        if (depth > 6 || out.size >= 2) return
        if (root.javaClass.name == WX_RECYCLER_VIEW) {
            out.add(root)
            return
        }
        if (root !is ViewGroup) return
        for (index in 0 until root.childCount) collectRecyclers(root.getChildAt(index), out, depth + 1)
    }

    /** 继承链上最深的“非 android/androidx”两参 onBindViewHolder 实现。 */
    private fun deepestBind(adapterClass: Class<*>): Method? {
        var chosen: Method? = null
        var depth = 0
        var current: Class<*>? = adapterClass
        while (current != null && current != Any::class.java) {
            depth++
            val name = current.name
            if (!name.startsWith("android.") && !name.startsWith("androidx.") &&
                !name.startsWith("java.") && !name.startsWith("kotlin.")
            ) {
                KavaReflector.declaredMethods(current).forEach { method ->
                    if (method.name == "onBindViewHolder" && method.parameterCount == 2 &&
                        method.parameterTypes[1] == Integer.TYPE && !Modifier.isAbstract(method.modifiers)
                    ) {
                        chosen = method
                    }
                }
            }
            current = current.superclass
        }
        return chosen
    }

    private fun onPause(activity: Activity) {
        if (!SecretFriendsStore.enabled()) return
        if (activity.isFinishing) return
        mainHandler.removeCallbacks(lockCheck)
        mainHandler.postDelayed(lockCheck, BACKSTAGE_CHECK_MS)
    }

    /**
     * 搜索框口令解锁。
     *
     * 只对搜索类页面生效（类名含 Search / FTS），并且每个 Activity 只挂一次；
     * 命中口令后清空输入框、解锁并刷新首页。
     */
    private fun bindSearchUnlock(activity: Activity) {
        val name = activity.javaClass.name
        if (!name.contains("Search", true) && !name.contains("fts", true)) return
        if (watchers.containsKey(activity)) return
        val decor = activity.window?.decorView as? ViewGroup ?: return
        val edits = ArrayList<EditText>(2)
        collectEditTexts(decor, edits, 0)
        if (edits.isEmpty()) return
        watchers[activity] = true
        edits.forEach { edit ->
            edit.addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
                override fun afterTextChanged(s: Editable?) {
                    val text = s?.toString()?.trim().orEmpty()
                    if (text.isEmpty() || text.length > 24) return
                    if (!SecretFriendsStore.unlock(text)) return
                    runCatching { edit.setText("") }
                    logger("微信密友：口令解锁成功，已恢复密友显示", null)
                    refreshHome()
                }
            })
        }
    }

    private fun collectEditTexts(root: View, out: MutableList<EditText>, depth: Int) {
        if (depth > 6 || out.size >= 2) return
        if (root is EditText) {
            out.add(root)
            return
        }
        if (root !is ViewGroup) return
        for (index in 0 until root.childCount) collectEditTexts(root.getChildAt(index), out, depth + 1)
    }

    /** 长按首页标题 1.5 秒解锁（快捷手势，可在设置里关闭）。 */
    private fun bindTitleLongPress(activity: Activity) {
        if (!SecretFriendsStore.gestureEnabled()) return
        if (activity.javaClass.name != LAUNCHER_UI) return
        val decor = activity.window?.decorView as? ViewGroup ?: return
        val title = findTitle(decor) ?: return
        if (titleLongPressBound.containsKey(title)) return
        titleLongPressBound[title] = true
        title.setOnLongClickListener {
            if (!SecretFriendsStore.enabled()) return@setOnLongClickListener false
            if (SecretFriendsStore.unlocked()) {
                SecretFriendsStore.lock()
                refreshHome()
                logger("微信密友：已重新上锁", null)
            } else {
                SecretFriendsStore.unlockDirectly()
                refreshHome()
                logger("微信密友：手势解锁成功", null)
            }
            true
        }
    }

    private fun findTitle(decor: ViewGroup): View? {
        var found: View? = null
        fun visit(view: View) {
            if (found != null) return
            if (view is android.widget.TextView && view.isShown) {
                val text = view.text?.toString()
                if (text == "微信") {
                    found = view
                    return
                }
            }
            if (view is ViewGroup) {
                for (index in 0 until view.childCount) visit(view.getChildAt(index))
            }
        }
        visit(decor)
        return found
    }

    // ------------------------------------------------------------ 通知与振动

    private fun installNotificationHooks() {
        val manager = NotificationManager::class.java
        KavaReflector.declaredMethods(manager).forEach { method ->
            if (method.name != "notify") return@forEach
            val types = method.parameterTypes
            val notificationIndex = types.indexOfFirst { Notification::class.java.isAssignableFrom(it) }
            if (notificationIndex < 0) return@forEach
            hook(method, NotifyHooker(this, notificationIndex))
        }
    }

    private fun shouldSuppress(notification: Notification?): Boolean {
        if (notification == null) return false
        if (!SecretFriendsStore.enabled() || SecretFriendsStore.unlocked()) return false
        val extras = notification.extras ?: return false
        for (key in TALKER_EXTRA_KEYS) {
            val value = extras.getCharSequence(key)?.toString() ?: continue
            if (SecretFriendsStore.isHidden(value)) return true
        }
        return false
    }

    private fun vibrateSubtle() {
        if (!SecretFriendsStore.subtleNotifyEnabled()) return
        runCatching {
            val vibrator = app.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator ?: return
            if (!vibrator.hasVibrator()) return
            if (Build.VERSION.SDK_INT >= 26) {
                vibrator.vibrate(VibrationEffect.createOneShot(SUBTLE_VIBRATE_MS, 80))
            } else {
                @Suppress("DEPRECATION")
                vibrator.vibrate(SUBTLE_VIBRATE_MS)
            }
        }
    }

    // ------------------------------------------------------------ 长按菜单

    /**
     * 底栏「微信」未读数扣减。
     *
     * 8.0.80 已核对：`com.tencent.mm.ui.LauncherUIBottomTabView#getFriendTabUnread()I`
     * 是底栏好友页未读数的唯一读数入口（另有 getMainTabUnread/getContactTabUnread）。
     * 这里只接管好友页那一个，读数时用后台算好的缓存值做减法，绝不在主线程查库。
     */
    private fun installBadgeHook() {
        val clazz = KavaReflector.loadClass(BOTTOM_TAB_VIEW, context.hostClassLoader()) ?: return
        val getter = KavaReflector.findMethod(clazz, "getFriendTabUnread") ?: return
        hook(getter, FriendUnreadHooker(this))
    }

    /** 后台重算「被隐藏会员话的未读总数」，结果写入 volatile 缓存。 */
    private fun scheduleUnreadRefresh() {
        if (!SecretFriendsStore.enabled() || SecretFriendsStore.unlocked()) {
            hiddenUnread = 0
            return
        }
        val names = SecretFriendsStore.names()
        if (names.isEmpty()) {
            hiddenUnread = 0
            return
        }
        unreadExecutor.execute {
            val conversations = runCatching { WeChatApis.message()?.conversations() }.getOrNull()
            if (conversations == null) return@execute
            var total = 0
            names.forEach { name ->
                total += runCatching { conversations.getUnreadCount(name) }.getOrDefault(0)
            }
            hiddenUnread = total.coerceAtLeast(0)
        }
    }

    private fun subtractHiddenUnread(original: Int): Int {
        if (!SecretFriendsStore.enabled() || SecretFriendsStore.unlocked()) return original
        val hidden = hiddenUnread
        if (hidden <= 0) return original
        return (original - hidden).coerceAtLeast(0)
    }

    /**
     * 通讯录 / 全局搜索结果的行隐藏。
     *
     * 8.0.80 已核对：搜索结果适配器是 `com.tencent.mm.plugin.fts.ui.b2` 与 `h3`
     * （`onBindViewHolder(k3,int)`）；通讯录页是 `MvvmContactListUI`，内部为
     * `WxRecyclerView`。两者的列表项都只暴露昵称，不保证带 wxid，因此这里采用
     * 保守规则：绑定完成后扫描行内文本，只有**完全等于**密友 wxid 或其缓存昵称才隐藏。
     */
    private fun installRowHiders() {
        FTS_ADAPTER_CLASSES.forEach { descriptor ->
            val clazz = KavaReflector.loadClass(descriptor, context.hostClassLoader()) ?: return@forEach
            KavaReflector.declaredMethods(clazz)
                .firstOrNull { it.name == "onBindViewHolder" && it.parameterCount == 2 }
                ?.let { hook(it, RowBindHooker(this)) }
        }
    }

    private val holderFields = java.util.Collections.synchronizedMap(
        java.util.WeakHashMap<Class<*>, java.lang.reflect.Field>()
    )

    /** holder 上唯一的 itemView 字段；按类缓存，绑定期不再反射查找。 */
    private fun itemViewOf(holder: Any): View? {
        val clazz = holder.javaClass
        holderFields[clazz]?.let { return KavaReflector.readField(it, holder) as? View }
        val field = KavaReflector.findFieldRecursive(clazz, "itemView")
            ?.takeIf { View::class.java.isAssignableFrom(it.type) }
            ?: return null
        holderFields[clazz] = field
        return KavaReflector.readField(field, holder) as? View
    }

    /** 命中密友时把整行隐藏；恢复时还原 VISIBLE。使用 Tag 记录是否由本模块隐藏。 */
    private fun hideRowIfSecret(itemView: View) {
        if (!SecretFriendsStore.enabled() || SecretFriendsStore.unlocked()) {
            if (itemView.getTag(tagHiddenRow) == true) {
                itemView.visibility = View.VISIBLE
                itemView.setTag(tagHiddenRow, null)
            }
            return
        }
        val matched = rowMatchesSecret(itemView)
        if (matched && itemView.visibility != View.GONE) {
            itemView.visibility = View.GONE
            itemView.setTag(tagHiddenRow, true)
        } else if (!matched && itemView.getTag(tagHiddenRow) == true) {
            itemView.visibility = View.VISIBLE
            itemView.setTag(tagHiddenRow, null)
        }
    }

    /** 行内任意文本完全等于密友 id 或缓存昵称即视为命中。 */
    private fun rowMatchesSecret(root: View): Boolean {
        val targets = secretDisplayNames()
        if (targets.isEmpty()) return false
        var hit = false
        fun visit(view: View) {
            if (hit) return
            if (view is android.widget.TextView) {
                val text = view.text?.toString()?.trim().orEmpty()
                if (text.isNotEmpty() && targets.contains(text)) {
                    hit = true
                    return
                }
            }
            if (view is ViewGroup) {
                for (index in 0 until view.childCount) visit(view.getChildAt(index))
            }
        }
        visit(root)
        return hit
    }

    /** id + 昵称快照，缓存 30 秒，避免每次绑定都查联系人。 */
    private fun secretDisplayNames(): Set<String> {
        val names = SecretFriendsStore.names()
        if (names.isEmpty()) return emptySet()
        val cachedAt = namesCacheAt
        val now = SystemClock.elapsedRealtime()
        if (cachedAt != 0L && now - cachedAt < NAMES_CACHE_MS) return namesCache
        val contacts = runCatching { WeChatApis.contacts() }.getOrNull()
        val result = LinkedHashSet<String>(names.size * 2)
        names.forEach { id ->
            result.add(id)
            runCatching { contacts?.getContact(id)?.displayName() }
                .getOrNull()
                ?.trim()
                ?.takeIf { it.isNotEmpty() }
                ?.let(result::add)
        }
        namesCache = result
        namesCacheAt = now
        return result
    }

    private fun installMenuHook() {
        val create = runCatching { ConversationMenuLocator.menuCreateMethod(context, logger) }.getOrNull()
            ?: return
        hook(create, MenuCreateHooker(this))
        val selected = findMenuSelectedMethod(create.declaringClass) ?: return
        hook(selected, MenuSelectedHooker(this))
    }

    private fun findMenuSelectedMethod(owner: Class<*>): Method? {
        var current: Class<*>? = owner
        while (current != null && current != Any::class.java) {
            KavaReflector.declaredMethods(current).firstOrNull { method ->
                method.name == "onMMMenuItemSelected" &&
                    method.parameterCount == 2 &&
                    method.parameterTypes[0] == android.view.MenuItem::class.java
            }?.let { return it }
            current = current.superclass
        }
        return null
    }

    private fun decorateMenu(chain: XposedInterface.Chain) {
        if (!SecretFriendsStore.enabled() || !SecretFriendsStore.menuEntryEnabled()) return
        val menu = chain.getArg(0) as? android.view.ContextMenu ?: return
        val talker = resolveTalker(chain.thisObject) ?: return
        val isFriend = SecretFriendsStore.names().contains(talker)
        runCatching { menu.removeItem(MENU_ITEM_ID) }
        val groupId = runCatching { menu.getItem(0).groupId }.getOrDefault(0)
        menu.add(groupId, MENU_ITEM_ID, menu.size(), if (isFriend) "移出密友" else "设为密友")
        pendingTalker = talker
    }

    private fun handleMenuSelected(item: android.view.MenuItem?): Boolean {
        if (item == null || item.itemId != MENU_ITEM_ID) return false
        val talker = pendingTalker ?: return false
        val add = !SecretFriendsStore.names().contains(talker)
        SecretFriendsStore.toggleFriend(talker, add)
        pendingTalker = null
        refreshHome()
        logger("微信密友：${if (add) "已加入" else "已移出"}密友名单", null)
        return true
    }

    private fun resolveTalker(listener: Any?): String? {
        if (listener == null) return null
        val contacts = WeChatApis.contacts() ?: return null
        var current: Class<*>? = listener.javaClass
        while (current != null && current != Any::class.java) {
            for (field in KavaReflector.declaredFields(current)) {
                if (field.type != String::class.java || Modifier.isStatic(field.modifiers)) continue
                val value = (KavaReflector.readField(field, listener) as? String)?.trim().orEmpty()
                if (value.isEmpty()) continue
                val known = runCatching { contacts.isFriend(value) || contacts.isGroup(value) }
                    .getOrDefault(false)
                if (known) return value
            }
            current = current.superclass
        }
        return null
    }

    // ------------------------------------------------------------ 息屏

    private fun registerScreenReceiver() {
        if (screenReceiver != null) return
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context?, intent: Intent?) {
                if (intent?.action == Intent.ACTION_SCREEN_OFF) lockAndRefresh()
            }
        }
        runCatching {
            if (Build.VERSION.SDK_INT >= 33) {
                app.registerReceiver(receiver, IntentFilter(Intent.ACTION_SCREEN_OFF), Context.RECEIVER_NOT_EXPORTED)
            } else {
                @Suppress("UnspecifiedRegisterReceiverFlag")
                app.registerReceiver(receiver, IntentFilter(Intent.ACTION_SCREEN_OFF))
            }
            screenReceiver = receiver
        }.onFailure { logger("微信密友：息屏广播注册失败", it) }
    }

    // ------------------------------------------------------------ 收尾

    private fun hook(method: Method, hooker: XposedInterface.Hooker) {
        if (!hooked.add(method)) return
        runCatching { HookRegistry.get().hook(method, hooker) }
            .onFailure {
                hooked.remove(method)
                HLog.e("[Hchat:SecretFriends] Hook 安装失败: $method", it)
            }
    }

    fun destroy() {
        hiddenHandle?.let { runCatching { it.close() } }
        hiddenHandle = null
        screenReceiver?.let { runCatching { app.unregisterReceiver(it) } }
        screenReceiver = null
        mainHandler.removeCallbacks(lockCheck)
        unreadExecutor.shutdownNow()
        watchers.clear()
        titleLongPressBound.clear()
        SecretFriendsStore.lock()
        installed.set(false)
        hooked.clear()
    }

    private class ResumeHooker(private val runtime: SecretFriendsRuntime) : XposedInterface.Hooker {
        override fun intercept(chain: XposedInterface.Chain): Any? {
            val result = chain.proceed()
            (chain.thisObject as? Activity)?.let(runtime::onResume)
            return result
        }
    }

    private class PauseHooker(private val runtime: SecretFriendsRuntime) : XposedInterface.Hooker {
        override fun intercept(chain: XposedInterface.Chain): Any? {
            val result = chain.proceed()
            (chain.thisObject as? Activity)?.let(runtime::onPause)
            return result
        }
    }

    private class NotifyHooker(
        private val runtime: SecretFriendsRuntime,
        private val notificationIndex: Int
    ) : XposedInterface.Hooker {
        override fun intercept(chain: XposedInterface.Chain): Any? {
            val notification = chain.getArg(notificationIndex) as? Notification
            if (runtime.shouldSuppress(notification)) {
                runtime.vibrateSubtle()
                // 返回 null 等价于本次 notify 被丢弃：通知栏不出现，微信自身逻辑不受影响。
                return null
            }
            return chain.proceed()
        }
    }

    private class RowBindHooker(private val runtime: SecretFriendsRuntime) : XposedInterface.Hooker {
        override fun intercept(chain: XposedInterface.Chain): Any? {
            val result = chain.proceed()
            if (!SecretFriendsStore.enabled()) return result
            val holder = chain.getArg(0) ?: return result
            val itemView = runtime.itemViewOf(holder) ?: return result
            runCatching { runtime.hideRowIfSecret(itemView) }
            return result
        }
    }

    private class FriendUnreadHooker(private val runtime: SecretFriendsRuntime) : XposedInterface.Hooker {
        override fun intercept(chain: XposedInterface.Chain): Any? {
            val original = (chain.proceed() as? Int) ?: return chain.proceed()
            return runtime.subtractHiddenUnread(original)
        }
    }

    private class MenuCreateHooker(private val runtime: SecretFriendsRuntime) : XposedInterface.Hooker {
        override fun intercept(chain: XposedInterface.Chain): Any? {
            val result = chain.proceed()
            runCatching { runtime.decorateMenu(chain) }
                .onFailure { HLog.e("[Hchat:SecretFriends] 菜单注入失败", it) }
            return result
        }
    }

    private class MenuSelectedHooker(private val runtime: SecretFriendsRuntime) : XposedInterface.Hooker {
        override fun intercept(chain: XposedInterface.Chain): Any? {
            val item = chain.getArg(0) as? android.view.MenuItem
            if (runtime.handleMenuSelected(item)) return true
            return chain.proceed()
        }
    }

    @Volatile private var pendingTalker: String? = null

    private companion object {
        const val LAUNCHER_UI = "com.tencent.mm.ui.LauncherUI"
        const val BOTTOM_TAB_VIEW = "com.tencent.mm.ui.LauncherUIBottomTabView"
        const val CONTACT_LIST_UI = "com.tencent.mm.ui.mvvm.MvvmContactListUI"
        const val WX_RECYCLER_VIEW = "com.tencent.mm.view.recyclerview.WxRecyclerView"
        const val NAMES_CACHE_MS = 30_000L
        val FTS_ADAPTER_CLASSES = listOf(
            "com.tencent.mm.plugin.fts.ui.b2",
            "com.tencent.mm.plugin.fts.ui.h3"
        )
        const val MENU_ITEM_ID = 0x4843F1
        const val BACKSTAGE_CHECK_MS = 600L
        const val SUBTLE_VIBRATE_MS = 30L

        /** 微信通知 extras 里可能携带会话 ID 的键。 */
        val TALKER_EXTRA_KEYS = listOf(
            "conversationId", "talker", "username", "conversationTitle",
            "android.conversationId", "android.talker"
        )
    }
}
