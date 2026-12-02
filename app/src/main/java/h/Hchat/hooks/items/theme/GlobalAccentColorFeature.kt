package h.Hchat.hooks.items.theme

import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.PorterDuff
import android.graphics.drawable.GradientDrawable
import android.widget.ImageView
import io.github.libxposed.api.XposedInterface
import h.Hchat.event.Events
import h.Hchat.hooks.core.BaseFeature
import h.Hchat.hooks.core.DexInstallScheduler
import h.Hchat.hooks.core.FeatureContext
import h.Hchat.hooks.core.HookRegistry
import h.Hchat.ui.FeatureSettingsProvider
import h.Hchat.ui.SimpleFeatureSettingsProvider
import h.Hchat.utils.KavaReflector
import java.lang.reflect.Method

/**
 * 全局主题强调色。
 *
 * ## 为什么不按微信类名挂 Hook
 *
 * 微信把「原生绿 #07C160」写进了大量 `r/p/` 下的 selector 资源，运行时最终都落在
 * 三个框架入口上：`GradientDrawable#setColor(int)`（形状底色）、
 * `ColorStateList#valueOf(int)`（开关/复选框/进度圈的着色表）、
 * `ImageView#setColorFilter(int, Mode)`（图标染色）。这三个都是 Android 公共 API，
 * 不随微信版本变化，也不存在混淆名风险。
 *
 * ## 缓存策略
 *
 * `ColorStateList` 只在配置变化时重建一次（[accentList]），命中时直接返回同一个
 * 实例；绝不在 draw / 绑定回调里 `new`。这里刻意**不用** `WeakHashMap<Int, ...>`：
 * 颜色是装箱的 `Int`，作为弱引用 key 会在下一次 GC 立即消失，缓存等于没有。
 *
 * ## 按需挂载
 *
 * 功能开关关闭时 [FeatureManager] 根本不会调用 [onFeatureInstall]，三条 Hook 一个都不装；
 * 运行中关掉开关时 Hooker 内的 [enabled] 判定会直接放行原参数。
 */
class GlobalAccentColorFeature : BaseFeature() {
    private var runtime: GlobalAccentColorRuntime? = null

    override fun featureId(): String = ID

    override fun name(): String = "全局主题强调色"

    override fun settingsProviders(): List<FeatureSettingsProvider> =
        listOf(GlobalAccentColorSettingsProvider())

    override fun isEnabled(context: FeatureContext): Boolean = context.configStore().getBoolean(
        ID,
        GlobalAccentColorSettings.KEY_ENABLE,
        GlobalAccentColorSettings.DEFAULT_ENABLE
    )

    override fun onFeatureInstall(context: FeatureContext) {
        val instance = GlobalAccentColorRuntime(context) { message, throwable ->
            if (throwable == null) logBoot(message) else logError(message, throwable)
        }
        runtime = instance
        if (!instance.install()) {
            // 框架方法解析失败属于确定性结果，重试一次即可收敛，避免调度器反复排队。
            DexInstallScheduler.schedule("$ID:retry", name()) { instance.install() }
        }
        subscribe(Events.DexReady::class.java) { instance.install() }
    }

    override fun onFeatureDestroy(context: FeatureContext) {
        runtime?.destroy()
        runtime = null
    }

    companion object {
        const val ID = "global_accent_color"
    }
}

class GlobalAccentColorSettingsProvider : SimpleFeatureSettingsProvider(
    GlobalAccentColorFeature.ID,
    "全局主题强调色",
    "统一替换微信原生绿：发送按钮、设置页开关、复选框、语音激活态、进度圈",
    FeatureSettingsProvider.CATEGORY_ENHANCE
)

object GlobalAccentColorSettings {
    const val PREFS_NAME = "Hchat_feature_global_accent_color"
    const val KEY_ENABLE = "enabled"
    const val KEY_COLOR = "accent_color"
    const val DEFAULT_ENABLE = false

    /** 微信原生绿；未配置强调色时等同于原样。 */
    const val NATIVE_GREEN = 0xFF07C160.toInt()

    val PRESET_COLORS = listOf("#07C160", "#FF6B6B", "#4A90E2", "#9B59B6", "#F5A623", "#16A085")

    /** 解析 `#RGB` / `#RRGGBB` / `#AARRGGBB`；非法输入回退原生绿。 */
    fun parse(value: String?, fallback: Int = NATIVE_GREEN): Int {
        val text = value?.trim().orEmpty()
        if (text.isEmpty()) return fallback
        val hex = text.removePrefix("#")
        val parsed = runCatching {
            when (hex.length) {
                6 -> (0xFF000000L or hex.toLong(16)).toInt()
                8 -> hex.toLong(16).toInt()
                else -> null
            }
        }.getOrNull() ?: return fallback
        return parsed
    }
}

private class GlobalAccentColorRuntime(
    private val context: FeatureContext,
    private val logger: (String, Throwable?) -> Unit
) {
    private val prefs = context.configStore().getFeaturePrefs(GlobalAccentColorFeature.ID)

    @Volatile private var enabled = readEnabled()

    /** 当前生效的强调色（含 alpha 位）。 */
    @Volatile private var accentArgb = GlobalAccentColorSettings.NATIVE_GREEN

    /**
     * 与 [accentArgb] 一一对应的着色表，只在配置变化时重建一次。
     *
     * 命中时返回**同一个实例**，因此不会在绘制路径上反复分配。
     */
    @Volatile private var accentList = ColorStateList.valueOf(GlobalAccentColorSettings.NATIVE_GREEN)

    /**
     * `ColorStateList.valueOf` 的重入保护。
     *
     * 值本身是线程局部的：同一个线程在 Hook 内又触发 valueOf（例如框架内部构造列表）
     * 时直接放行原方法，绝不再次套用强调色，也就不可能递归。
     */
    private val colorStateListDepth = ThreadLocal.withInitial { 0 }

    fun enterColorStateList(): Boolean {
        val depth = colorStateListDepth.get() ?: 0
        if (depth > 0) return false
        colorStateListDepth.set(1)
        return true
    }

    fun exitColorStateList() {
        colorStateListDepth.set(0)
    }

    @Volatile private var installed = false

    private val settingsListener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == null ||
            key == GlobalAccentColorSettings.KEY_ENABLE ||
            key == GlobalAccentColorSettings.KEY_COLOR
        ) {
            refresh()
        }
    }

    init {
        prefs.registerOnSharedPreferenceChangeListener(settingsListener)
        refresh()
    }

    private fun readEnabled(): Boolean = prefs.getBoolean(
        GlobalAccentColorSettings.KEY_ENABLE,
        GlobalAccentColorSettings.DEFAULT_ENABLE
    )

    private fun refresh() {
        enabled = readEnabled()
        val color = GlobalAccentColorSettings.parse(
            prefs.getString(GlobalAccentColorSettings.KEY_COLOR, null)
        )
        accentArgb = color
        // 只在这里创建一次；Hooker 里只做整数比较。
        accentList = ColorStateList.valueOf(color)
    }

    @Synchronized
    fun install(): Boolean {
        if (installed) return true
        val hooks = ArrayList<XposedInterface.HookHandle>(3)
        val gradient = KavaReflector.findMethod(
            GradientDrawable::class.java,
            "setColor",
            Integer.TYPE
        )
        val valueOf = KavaReflector.findMethod(
            ColorStateList::class.java,
            "valueOf",
            Integer.TYPE
        )
        val imageTint = KavaReflector.findMethod(
            ImageView::class.java,
            "setColorFilter",
            Integer.TYPE,
            PorterDuff.Mode::class.java
        )
        return runCatching {
            gradient?.let { hooks += HookRegistry.get().hook(it, GradientColorHooker(this)) }
            valueOf?.let { hooks += HookRegistry.get().hook(it, ColorStateListHooker(this)) }
            imageTint?.let { hooks += HookRegistry.get().hook(it, ImageTintHooker(this)) }
            if (hooks.isEmpty()) {
                logger("全局主题强调色：框架染色入口一个都没找到", null)
                return false
            }
            installed = true
            logger("全局主题强调色：已挂载 ${hooks.size} 个框架染色入口，当前色 #${"%08X".format(accentArgb)}", null)
            true
        }.getOrElse { failure ->
            hooks.forEach { runCatching { HookRegistry.get().unhook(it) } }
            logger("全局主题强调色 Hook 安装失败", failure)
            false
        }
    }

    fun destroy() {
        installed = false
        runCatching { prefs.unregisterOnSharedPreferenceChangeListener(settingsListener) }
    }

    /** 命中微信原生绿时返回强调色，并保留原始 alpha。 */
    private fun mapColor(color: Int): Int? {
        if (!enabled) return null
        if ((color and 0x00FFFFFF) != (GlobalAccentColorSettings.NATIVE_GREEN and 0x00FFFFFF)) return null
        val alpha = color and 0xFF000000.toInt()
        return (accentArgb and 0x00FFFFFF) or alpha
    }

    private class GradientColorHooker(
        private val runtime: GlobalAccentColorRuntime
    ) : XposedInterface.Hooker {
        override fun intercept(chain: XposedInterface.Chain): Any? {
            val original = (chain.getArg(0) as? Number)?.toInt() ?: return chain.proceed()
            val mapped = runtime.mapColor(original) ?: return chain.proceed()
            return chain.proceed(arrayOf<Any?>(mapped))
        }
    }

    private class ColorStateListHooker(
        private val runtime: GlobalAccentColorRuntime
    ) : XposedInterface.Hooker {
        override fun intercept(chain: XposedInterface.Chain): Any? {
            val original = (chain.getArg(0) as? Number)?.toInt() ?: return chain.proceed()
            val mapped = runtime.mapColor(original) ?: return chain.proceed()
            // 6.7.7.93 闪退根因：这里曾经调用 ColorStateList.valueOf(mapped) 去构造返回值，
            // 而本 Hooker 挂的正是 valueOf 本身 —— 每次构造都会重新进入本方法，
            // 递归到 ART 栈耗尽（tombstone 里几百帧同一 PC 的 stack overflow）。
            // 现在只允许通过 chain.proceed 调“原方法”来构造，并把结果缓存，
            // 任何时候都不会在本 Hook 内再次直接调用 valueOf。
            if (mapped == runtime.accentArgb) return runtime.accentList
            if (!runtime.enterColorStateList()) return chain.proceed()
            return try {
                val built = chain.proceed(arrayOf<Any?>(mapped)) as? ColorStateList
                if (built == null) {
                    chain.proceed()
                } else {
                    runtime.accentList = built
                    runtime.accentArgb = mapped
                    built
                }
            } catch (error: Throwable) {
                chain.proceed()
            } finally {
                runtime.exitColorStateList()
            }
        }
    }

    private class ImageTintHooker(
        private val runtime: GlobalAccentColorRuntime
    ) : XposedInterface.Hooker {
        override fun intercept(chain: XposedInterface.Chain): Any? {
            val original = (chain.getArg(0) as? Number)?.toInt() ?: return chain.proceed()
            val mapped = runtime.mapColor(original) ?: return chain.proceed()
            return chain.proceed(arrayOf<Any?>(mapped, chain.getArg(1)))
        }
    }
}
