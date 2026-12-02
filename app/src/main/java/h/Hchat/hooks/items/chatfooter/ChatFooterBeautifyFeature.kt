package h.Hchat.hooks.items.chatfooter

import android.content.Context
import android.content.SharedPreferences
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.PorterDuff
import android.graphics.drawable.GradientDrawable
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.widget.ImageView
import io.github.libxposed.api.XposedInterface
import h.Hchat.event.Events
import h.Hchat.hooks.core.BaseFeature
import h.Hchat.hooks.core.DexInstallScheduler
import h.Hchat.hooks.core.FeatureContext
import h.Hchat.hooks.core.HookRegistry
import h.Hchat.hooks.items.inputhint.InputHintSettings
import h.Hchat.hooks.items.script.ScriptSendButtonHook
import h.Hchat.hooks.items.theme.GlobalAccentColorSettings
import h.Hchat.preferences.HchatStorage
import h.Hchat.ui.FeatureSettingsProvider
import h.Hchat.ui.SimpleFeatureSettingsProvider
import h.Hchat.utils.KavaReflector
import java.lang.ref.WeakReference
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * 聊天底部输入栏美化。
 *
 * ## 挂载点
 *
 * `com.tencent.mm.pluginsdk.ui.chat.ChatFooter#onAttachedToWindow`（8.0.80 已核对，
 * 与「输入框提示」共用同一锚点）。这是输入栏进入窗口的唯一时机，不需要高频回调。
 *
 * ## 为什么装饰放在 post 里
 *
 * 该回调正处于 View 树 attach 期间；项目里已有「在 attach 里做全量反射扫描，导致
 * MotionEvent 等待 8001ms」的 ANR 记录。这里 attach 内只登记，查找与绘制参数写入
 * 全部推迟到下一帧的 `View.post`。
 *
 * ## 语音按钮隐藏的兜底
 *
 * 微信在「按住说话 / 文字输入」切换和表情面板切换时会重新 `setVisibility(VISIBLE)`。
 * 隐藏之后加三层兜底：
 * 1. `ChatFooter` 的 `OnGlobalLayoutListener`：每次布局后复查，被改回 VISIBLE 就压回 GONE；
 * 2. 两次 `post`（当帧 + 80ms）覆盖面板切换后的延迟 setVisibility；
 * 3. `addOnAttachStateChangeListener`：脱离窗口时移除布局监听，避免泄漏。
 *
 * ## 输入框提示
 *
 * 原 `InputHintFeature` 的提示配置（开关 / 模板 / 统计）完整保留：本功能的设置页直接
 * 读写 `Hchat_input_hint_config`，提示的实际应用仍由 `InputHintFeature` 负责，避免两处
 * 同时改写 hint 造成回滚冲突。
 */
class ChatFooterBeautifyFeature : BaseFeature() {
    private var runtime: ChatFooterBeautifyRuntime? = null

    override fun featureId(): String = ID

    override fun name(): String = "聊天输入栏美化"

    override fun settingsProviders(): List<FeatureSettingsProvider> =
        listOf(ChatFooterBeautifySettingsProvider())

    override fun isEnabled(context: FeatureContext): Boolean = context.configStore().getBoolean(
        ID,
        ChatFooterBeautifySettings.KEY_ENABLE,
        ChatFooterBeautifySettings.DEFAULT_ENABLE
    )

    override fun onFeatureInstall(context: FeatureContext) {
        val instance = ChatFooterBeautifyRuntime(context) { message, throwable ->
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
        const val ID = "chat_footer_beautify"
    }
}

class ChatFooterBeautifySettingsProvider : SimpleFeatureSettingsProvider(
    ChatFooterBeautifyFeature.ID,
    "聊天输入栏美化",
    "输入框胶囊化 + 图标染色 + 隐藏语音切换；并合并原「输入框提示」配置",
    FeatureSettingsProvider.CATEGORY_PRACTICAL
)

object ChatFooterBeautifySettings {
    const val PREFS_NAME = "Hchat_feature_chat_footer_beautify"
    const val KEY_ENABLE = "enabled"
    const val KEY_RADIUS = "radius"
    const val KEY_ALPHA = "alpha"
    const val KEY_CUSTOM_COLOR = "custom_color"
    const val KEY_ICON_FOLLOW_ACCENT = "icon_follow_accent"
    const val KEY_HIDE_VOICE = "hide_voice_button"

    const val DEFAULT_ENABLE = false
    const val DEFAULT_RADIUS = 22
    const val DEFAULT_ALPHA = 80
    const val DEFAULT_CUSTOM_COLOR = ""
    const val DEFAULT_ICON_FOLLOW_ACCENT = true
    const val DEFAULT_HIDE_VOICE = false

    fun clampRadius(value: Int) = value.coerceIn(8, 28)

    fun clampAlpha(value: Int) = value.coerceIn(0, 100)

    /** 解析 `#RRGGBB` / `#AARRGGBB`；空或非法返回 0，表示沿用深/浅色默认底色。 */
    fun parseColor(value: String?): Int {
        val hex = value?.trim()?.removePrefix("#").orEmpty()
        if (hex.length != 6 && hex.length != 8) return 0
        return runCatching {
            if (hex.length == 6) (0xFF000000L or hex.toLong(16)).toInt() else hex.toLong(16).toInt()
        }.getOrDefault(0)
    }

    /** 输入框提示的配置仍在原文件里，这里只是把入口合并进美化页。 */
    fun hintPreferences(context: Context): SharedPreferences =
        HchatStorage.preferences(context, InputHintSettings.PREFS_NAME)
}

private class ChatFooterBeautifyRuntime(
    private val context: FeatureContext,
    private val logger: (String, Throwable?) -> Unit
) {
    private data class Style(
        val version: Int,
        val radius: Int,
        val alpha: Int,
        val customColor: Int,
        val accentColor: Int,
        val followAccent: Boolean,
        val hideVoice: Boolean
    )

    private val prefs = context.configStore().getFeaturePrefs(ChatFooterBeautifyFeature.ID)
    private val accentPrefs = HchatStorage.preferences(
        context.hostContext(),
        GlobalAccentColorSettings.PREFS_NAME
    )
    private val density = context.hostContext().resources.displayMetrics.density

    @Volatile private var enabled = readEnabled()

    @Volatile private var style = readStyle(0)

    private val version = AtomicInteger(1)

    /** 模板只用于 `constantState.newDrawable()` 复制，本身不挂到任何 View。 */
    @Volatile private var template: GradientDrawable? = null

    @Volatile private var hookInstalled = false

    private val tagDrawable = View.generateViewId()
    private val tagApplied = View.generateViewId()
    private val tagTinted = View.generateViewId()
    private val tagVoice = View.generateViewId()

    /** 已隐藏的语音按钮 → 所在 footer；用于统一恢复与复查。 */
    private val voiceButtons = Collections.synchronizedMap(WeakHashMap<View, WeakReference<View>>())

    private val settingsListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == null || key in WATCHED_KEYS) refresh()
    }

    init {
        template = buildTemplate(style)
        prefs.registerOnSharedPreferenceChangeListener(settingsListener)
        accentPrefs.registerOnSharedPreferenceChangeListener(settingsListener)
    }

    private fun readEnabled() = prefs.getBoolean(
        ChatFooterBeautifySettings.KEY_ENABLE,
        ChatFooterBeautifySettings.DEFAULT_ENABLE
    )

    private fun readStyle(nextVersion: Int): Style {
        val accent = GlobalAccentColorSettings.parse(accentPrefs.getString(GlobalAccentColorSettings.KEY_COLOR, null))
        return Style(
            version = nextVersion,
            radius = ChatFooterBeautifySettings.clampRadius(
                prefs.getInt(ChatFooterBeautifySettings.KEY_RADIUS, ChatFooterBeautifySettings.DEFAULT_RADIUS)
            ),
            alpha = ChatFooterBeautifySettings.clampAlpha(
                prefs.getInt(ChatFooterBeautifySettings.KEY_ALPHA, ChatFooterBeautifySettings.DEFAULT_ALPHA)
            ),
            customColor = ChatFooterBeautifySettings.parseColor(
                prefs.getString(ChatFooterBeautifySettings.KEY_CUSTOM_COLOR, ChatFooterBeautifySettings.DEFAULT_CUSTOM_COLOR)
            ),
            accentColor = accent,
            followAccent = prefs.getBoolean(
                ChatFooterBeautifySettings.KEY_ICON_FOLLOW_ACCENT,
                ChatFooterBeautifySettings.DEFAULT_ICON_FOLLOW_ACCENT
            ),
            hideVoice = prefs.getBoolean(
                ChatFooterBeautifySettings.KEY_HIDE_VOICE,
                ChatFooterBeautifySettings.DEFAULT_HIDE_VOICE
            )
        )
    }

    private fun refresh() {
        enabled = readEnabled()
        val next = readStyle(version.incrementAndGet())
        style = next
        template = buildTemplate(next)
        if (!enabled) {
            restoreVoiceButtons()
            return
        }
        applyToAttachedFooters()
    }

    private fun dp(value: Int): Int = (value * density + 0.5f).toInt()

    private fun buildTemplate(current: Style): GradientDrawable {
        val dark = (context.hostContext().resources.configuration.uiMode and
            Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
        val base = when {
            current.customColor != 0 -> current.customColor
            dark -> Color.rgb(28, 28, 30)
            else -> Color.rgb(255, 255, 255)
        }
        val alpha = current.alpha * 255 / 100
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(current.radius).toFloat()
            setColor(Color.argb(alpha, Color.red(base), Color.green(base), Color.blue(base)))
        }
    }

    @Synchronized
    fun install(): Boolean {
        if (hookInstalled) return true
        val footerClass = KavaReflector.loadClass(CHAT_FOOTER_CLASS, context.hostClassLoader()) ?: run {
            logger("聊天输入栏美化：找不到 $CHAT_FOOTER_CLASS", null)
            return false
        }
        val attach = KavaReflector.declaredMethods(footerClass).firstOrNull { method ->
            method.name == "onAttachedToWindow" &&
                method.returnType == Void.TYPE &&
                method.parameterTypes.isEmpty()
        } ?: run {
            logger("聊天输入栏美化：找不到 ChatFooter#onAttachedToWindow", null)
            return false
        }
        return runCatching {
            HookRegistry.get().hook(attach, FooterAttachHooker(this))
            hookInstalled = true
            logger("聊天输入栏美化：已挂载 ChatFooter#onAttachedToWindow", null)
            true
        }.getOrElse {
            logger("聊天输入栏美化 Hook 安装失败", it)
            false
        }
    }

    private class FooterAttachHooker(
        private val runtime: ChatFooterBeautifyRuntime
    ) : XposedInterface.Hooker {
        override fun intercept(chain: XposedInterface.Chain): Any? {
            val result = chain.proceed()
            if (!runtime.enabled) return result
            val footer = chain.thisObject as? View ?: return result
            // attach 期间只排队：装饰放到下一帧，避免顶住输入分发。
            footer.post { runCatching { runtime.decorateFooter(footer) } }
            footer.postDelayed({ runCatching { runtime.recheckVoice(footer) } }, VOICE_RECHECK_MS)
            return result
        }
    }

    private fun decorateFooter(footer: View) {
        if (!enabled) return
        val input = ScriptSendButtonHook.findInputViewCached(footer) as? View
        if (input != null) {
            applyCapsule(input)
        } else {
            footer.post { runCatching { (ScriptSendButtonHook.findInputView(footer) as? View)?.let(::applyCapsule) } }
        }
        applyIconTint(footer)
        if (style.hideVoice) enforceVoiceHidden(footer)
    }

    private fun applyCapsule(input: View) {
        val current = style
        if (input.getTag(tagApplied) == current.version) return
        val drawable = (input.getTag(tagDrawable) as? GradientDrawable) ?: run {
            val created = template?.constantState?.newDrawable()?.mutate() as? GradientDrawable
            created?.let { input.setTag(tagDrawable, it) }
            created
        } ?: return
        input.background = drawable
        input.setTag(tagApplied, current.version)
        // 胶囊需要左右留白，否则文字贴边；只改 padding，不动布局参数。
        val padH = dp(CAPSULE_PADDING_H)
        if (input.paddingLeft != padH || input.paddingRight != padH) {
            input.setPadding(padH, input.paddingTop, padH, input.paddingBottom)
        }
    }

    private fun applyIconTint(footer: View) {
        val current = style
        if (!current.followAccent) return
        if (footer.getTag(tagTinted) == current.version) return
        val tint = if (current.accentColor != 0) current.accentColor else ACCENT_FALLBACK
        forEachImage(footer) { image ->
            if (image.colorFilter == null) image.setColorFilter(tint, PorterDuff.Mode.SRC_IN)
        }
        footer.setTag(tagTinted, current.version)
    }

    private fun forEachImage(root: View, visit: (ImageView) -> Unit) {
        if (root is ImageView) visit(root)
        if (root !is ViewGroup) return
        for (index in 0 until root.childCount) forEachImage(root.getChildAt(index), visit)
    }

    /** 隐藏语音按钮并挂上布局兜底；识别不到按钮就跳过并只记一次日志。 */
    private fun enforceVoiceHidden(footer: View) {
        val button = findVoiceButton(footer)
        if (button == null) {
            if (VOICE_MISS_LOGGED.compareAndSet(false, true)) {
                logger("聊天输入栏美化：未识别到语音按钮，已跳过隐藏", null)
            }
            return
        }
        button.setTag(tagVoice, true)
        if (button.visibility != View.GONE) button.visibility = View.GONE
        if (voiceButtons.containsKey(button)) return
        val listener = ViewTreeObserver.OnGlobalLayoutListener {
            if (button.visibility != View.GONE) button.visibility = View.GONE
        }
        runCatching { footer.viewTreeObserver?.addOnGlobalLayoutListener(listener) }
        voiceButtons[button] = WeakReference(footer)
        button.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(view: View) = Unit

            override fun onViewDetachedFromWindow(view: View) {
                runCatching { footer.viewTreeObserver?.removeOnGlobalLayoutListener(listener) }
                voiceButtons.remove(button)
            }
        })
    }

    private fun recheckVoice(footer: View) {
        if (!enabled || !style.hideVoice) return
        val button = findVoiceButton(footer) ?: return
        if (button.visibility != View.GONE) button.visibility = View.GONE
    }

    private fun restoreVoiceButtons() {
        val snapshot = synchronized(voiceButtons) { voiceButtons.keys.toList() }
        snapshot.forEach { button ->
            button.visibility = View.VISIBLE
            button.setTag(tagVoice, null)
        }
        voiceButtons.clear()
    }

    /** 优先按 contentDescription / 资源名匹配；都取不到就放弃，不做位置猜测。 */
    private fun findVoiceButton(footer: View): View? {
        var found: View? = null
        fun visit(view: View) {
            if (found != null) return
            if (view is ImageView) {
                val desc = view.contentDescription?.toString().orEmpty()
                if (desc.contains("语音") || desc.contains("按住") ||
                    desc.contains("voice", ignoreCase = true)
                ) {
                    found = view
                    return
                }
                val name = runCatching { view.resources.getResourceEntryName(view.id) }
                    .getOrNull().orEmpty()
                if (name.contains("voice", ignoreCase = true) ||
                    name.contains("audio", ignoreCase = true)
                ) {
                    found = view
                    return
                }
            }
            if (view is ViewGroup) {
                for (index in 0 until view.childCount) visit(view.getChildAt(index))
            }
        }
        visit(footer)
        return found
    }

    private fun applyToAttachedFooters() {
        val activity = h.Hchat.hooks.api.core.WeChatApis.currentActivity()?.currentActivity() ?: return
        val decor = activity.window?.decorView ?: return
        fun visit(view: View) {
            if (view.javaClass.name == CHAT_FOOTER_CLASS) decorateFooter(view)
            if (view is ViewGroup) {
                for (index in 0 until view.childCount) visit(view.getChildAt(index))
            }
        }
        runCatching { visit(decor) }
    }

    fun destroy() {
        hookInstalled = false
        restoreVoiceButtons()
        runCatching { prefs.unregisterOnSharedPreferenceChangeListener(settingsListener) }
        runCatching { accentPrefs.unregisterOnSharedPreferenceChangeListener(settingsListener) }
        voiceButtons.clear()
    }

    private companion object {
        const val CHAT_FOOTER_CLASS = "com.tencent.mm.pluginsdk.ui.chat.ChatFooter"
        const val CAPSULE_PADDING_H = 16
        const val VOICE_RECHECK_MS = 80L

        /** 强调色未配置时的中性色，避免把图标染成原生绿。 */
        const val ACCENT_FALLBACK = 0xFF576B95.toInt()

        val VOICE_MISS_LOGGED = AtomicBoolean(false)

        val WATCHED_KEYS = setOf(
            ChatFooterBeautifySettings.KEY_ENABLE,
            ChatFooterBeautifySettings.KEY_RADIUS,
            ChatFooterBeautifySettings.KEY_ALPHA,
            ChatFooterBeautifySettings.KEY_CUSTOM_COLOR,
            ChatFooterBeautifySettings.KEY_ICON_FOLLOW_ACCENT,
            ChatFooterBeautifySettings.KEY_HIDE_VOICE,
            GlobalAccentColorSettings.KEY_COLOR
        )
    }
}
