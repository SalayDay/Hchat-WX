package h.Hchat.hooks.items.theme

/**
 * 全局背景 / 聊天沉浸式的纯判定逻辑。
 *
 * 这里刻意不引用任何 Android 类型，方便在 JVM 单测里锁死边界：
 * 判宽了会把气泡、按钮、输入框的背景一起清掉；判窄了页面底色就会盖住背景图。
 *
 * 微信 8.0.80 的实测依据（APK 逆向）：
 * - 主界面四个 tab 挂在 `LauncherUI` 里，但切 tab 时 `HomeUI#t(I)`、`MainUI#y0()`、
 *   `MoreTabUI#N0()` 会重新 `setBackgroundColor`，`NewChattingTabUI#h()` 还会
 *   `Window#setBackgroundDrawableResource`，所以“一次性上色”必然被盖掉；
 * - 聊天页标题栏来自资源 `r/p/bb.xml`（`ActionBarContainer` → `Toolbar`），
 *   输入面板是 `com.tencent.mm.pluginsdk.ui.chat.ChatFooter`，
 *   它把背景打在内部子 View 上（`ChatFooter#W1/E/I2/X0/Y0/p2/y2` 等共 26 处
 *   `setBackground*`），只清最外层等于没清。
 */
internal object ThemeSurfacePolicy {

    /** 页面级底色只清“接近满屏”的容器，避免误伤卡片/横幅/按钮。 */
    const val MIN_WIDTH_PERCENT = 80
    const val MIN_HEIGHT_PERCENT = 40

    /** 只在前 8 层里找页面容器；再深的都是业务控件。 */
    const val MAX_DEPTH = 8

    /** android.graphics.PixelFormat 的常量值，这里内联避免纯逻辑文件依赖 Android。 */
    const val DRAWABLE_OPAQUE = -1
    const val DRAWABLE_TRANSPARENT = -3

    const val KIND_NONE = 0
    const val KIND_TITLE_BAR = 1
    const val KIND_FOOTER = 2

    /** 8.0.80 聊天页标题栏（`r/p/bb.xml`）与 AppCompat 工具栏。 */
    const val APPCOMPAT_ACTION_BAR_CONTAINER = "androidx.appcompat.widget.ActionBarContainer"
    const val APPCOMPAT_TOOLBAR = "androidx.appcompat.widget.Toolbar"

    /** 8.0.80 聊天页输入面板（`r/p/ss.xml` 中 id 0x7f0a4be6）。 */
    const val CHAT_FOOTER = "com.tencent.mm.pluginsdk.ui.chat.ChatFooter"

    /** 聊天页自己的壁纸层（`r/p/t2.xml` 的 `7f0a0f6d`）。 */
    const val CHAT_IMAGE_BG = "com.tencent.mm.ui.chatting.ChattingImageBGView"

    fun isFullBleed(width: Int, height: Int, decorWidth: Int, decorHeight: Int): Boolean {
        if (width <= 0 || height <= 0 || decorWidth <= 0 || decorHeight <= 0) return false
        return width * 100 >= decorWidth * MIN_WIDTH_PERCENT &&
            height * 100 >= decorHeight * MIN_HEIGHT_PERCENT
    }

    /**
     * 页面级底色判定。
     *
     * `depth == 0` 是 `android.R.id.content` 本身：它只承担窗口内容容器角色，
     * 有底色就一定是页面底色，必须清。更深的只清满屏容器。
     */
    fun shouldClearPageBackground(
        isViewGroup: Boolean,
        hasBackground: Boolean,
        backgroundOpacity: Int,
        width: Int,
        height: Int,
        decorWidth: Int,
        decorHeight: Int,
        depth: Int,
        isHostClass: Boolean
    ): Boolean {
        if (!isViewGroup || !hasBackground || !isHostClass) return false
        if (depth < 0 || depth > MAX_DEPTH) return false
        // 半透明/渐变蒙版留着：清掉会把页面变成纯背景图，文字对比度也没了。
        if (backgroundOpacity != DRAWABLE_OPAQUE) return false
        if (depth == 0) return true
        return isFullBleed(width, height, decorWidth, decorHeight)
    }

    /** 栏内部只清“占栏一半面积以上”的纯色容器，输入框/按钮这类叶子控件不碰。 */
    fun shouldClearBarContainer(
        isViewGroup: Boolean,
        hasBackground: Boolean,
        backgroundOpacity: Int,
        width: Int,
        height: Int,
        barWidth: Int,
        barHeight: Int
    ): Boolean {
        if (!isViewGroup || !hasBackground) return false
        if (backgroundOpacity != DRAWABLE_OPAQUE) return false
        if (width <= 0 || height <= 0 || barWidth <= 0 || barHeight <= 0) return false
        return width.toLong() * height * 2 >= barWidth.toLong() * barHeight
    }

    /**
     * 识别聊天页的标题栏/输入面板。
     *
     * 8.0.80 里没有 `MMTitle*` 类，标题栏是 AppCompat 的 `ActionBarContainer`；
     * 旧的纯类名子串匹配会把整个 `ActionBarOverlayLayout`（DecorView 内容根）也算成
     * 标题栏，所以这里用精确类名 + 位置双重约束。
     */
    fun classifyChatBar(className: String, top: Int, bottom: Int, screenHeight: Int): Int {
        if (screenHeight <= 0) return KIND_NONE
        if (className == APPCOMPAT_ACTION_BAR_CONTAINER || className == APPCOMPAT_TOOLBAR) {
            return if (top < screenHeight / 5) KIND_TITLE_BAR else KIND_NONE
        }
        if (className == CHAT_FOOTER || className.endsWith("ChatFooterBottom")) {
            return if (bottom > screenHeight * 2 / 3) KIND_FOOTER else KIND_NONE
        }
        return KIND_NONE
    }

    /** 页面背景图需要在聊天页透出时，壁纸层（ImageView，不是 ViewGroup）直接隐藏。 */
    fun shouldHideChatWallpaper(className: String): Boolean = className == CHAT_IMAGE_BG
}
