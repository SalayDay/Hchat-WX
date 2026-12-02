package h.Hchat.ui.miuix

import android.content.Context
import android.os.Build
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color as ComposeColor
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import h.Hchat.hooks.items.chatfooter.ChatFooterBeautifyFeature
import h.Hchat.hooks.items.chatfooter.ChatFooterBeautifySettings
import h.Hchat.hooks.items.homecard.HomeCardStyleFeature
import h.Hchat.hooks.items.homecard.HomeCardStyleSettings
import h.Hchat.hooks.items.inputhint.InputHintSettings
import h.Hchat.hooks.items.theme.GlobalAccentColorFeature
import h.Hchat.hooks.items.theme.GlobalAccentColorSettings
import h.Hchat.preferences.ConfigStore
import h.Hchat.preferences.HchatStorage
import h.Hchat.ui.FeatureSettingsProvider
import kotlin.math.roundToInt
import top.yukonga.miuix.kmp.basic.MiuixScrollBehavior
import top.yukonga.miuix.kmp.basic.Slider
import top.yukonga.miuix.kmp.basic.SmallTitle
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

/**
 * 三个美化功能的独立设置页。
 *
 * 之前它们只有 `settingsProviders()` 条目、没有 [FeatureSettingsPage] 的分支，
 * 点进去落到 `UnsupportedFeaturePage`，所以显示「暂时没有可配置项」。
 *
 * 所有读写键都直接引用 `*Settings` 里的常量，避免 UI 与运行时各写一套字符串。
 */

@Composable
internal fun GlobalAccentColorMiuixPage(
    context: Context,
    provider: FeatureSettingsProvider,
    onBack: () -> Unit
) {
    val prefs = remember(context) { ConfigStore(context).getFeaturePrefs(GlobalAccentColorFeature.ID) }
    var color by remember(prefs) {
        mutableStateOf(prefs.getString(GlobalAccentColorSettings.KEY_COLOR, null).orEmpty())
    }
    val scrollBehavior = MiuixScrollBehavior()

    fun applyColor(value: String) {
        color = value
        prefs.edit().putString(GlobalAccentColorSettings.KEY_COLOR, value).apply()
    }

    FeaturePageScaffold(provider, onBack, scrollBehavior) { padding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize().nestedScroll(scrollBehavior.nestedScrollConnection),
            contentPadding = PaddingValues(
                top = padding.calculateTopPadding() + 8.dp,
                bottom = padding.calculateBottomPadding() + 84.dp
            )
        ) {
            item { SmallTitle(text = "开关") }
            item {
                SettingsCard {
                    SwitchRow(
                        sp = prefs,
                        key = GlobalAccentColorSettings.KEY_ENABLE,
                        title = "启用全局主题强调色",
                        summary = "替换微信原生绿：发送按钮、开关、复选框、语音激活态、进度圈",
                        defaultValue = GlobalAccentColorSettings.DEFAULT_ENABLE
                    )
                }
            }
            item { SmallTitle(text = "预设色板") }
            item {
                SettingsCard {
                    AccentSwatchGrid(selected = color) { applyColor(it) }
                }
            }
            item { SmallTitle(text = "自定义颜色") }
            item {
                SettingsCard {
                    InputRow(
                        title = "HEX 颜色",
                        summary = "支持 #RRGGBB 或 #AARRGGBB；留空等同原生绿",
                        value = color,
                        onValueChange = { applyColor(it.trim().take(9)) }
                    )
                    if (Build.VERSION.SDK_INT >= 31) {
                        InsetDivider()
                        ActionRow(
                            title = "从系统取色",
                            summary = "读取 Android 12+ 莫奈主题色板（取系统强调色）"
                        ) {
                            systemAccentColor(context)?.let(::applyColor)
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun HomeCardStyleMiuixPage(
    context: Context,
    provider: FeatureSettingsProvider,
    onBack: () -> Unit
) {
    val prefs = remember(context) { ConfigStore(context).getFeaturePrefs(HomeCardStyleFeature.ID) }
    var marginH by remember(prefs) {
        mutableIntStateOf(prefs.getInt(HomeCardStyleSettings.KEY_MARGIN_H, HomeCardStyleSettings.DEFAULT_MARGIN_H))
    }
    var marginV by remember(prefs) {
        mutableIntStateOf(prefs.getInt(HomeCardStyleSettings.KEY_MARGIN_V, HomeCardStyleSettings.DEFAULT_MARGIN_V))
    }
    var corner by remember(prefs) {
        mutableIntStateOf(prefs.getInt(HomeCardStyleSettings.KEY_CORNER, HomeCardStyleSettings.DEFAULT_CORNER))
    }
    var alpha by remember(prefs) {
        mutableIntStateOf(prefs.getInt(HomeCardStyleSettings.KEY_ALPHA, HomeCardStyleSettings.DEFAULT_ALPHA))
    }
    var title by remember(prefs) {
        mutableStateOf(prefs.getString(HomeCardStyleSettings.KEY_TITLE, HomeCardStyleSettings.DEFAULT_TITLE).orEmpty())
    }
    val scrollBehavior = MiuixScrollBehavior()

    fun writeInt(key: String, value: Int) {
        prefs.edit().putInt(key, value).apply()
    }

    FeaturePageScaffold(provider, onBack, scrollBehavior) { padding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize().nestedScroll(scrollBehavior.nestedScrollConnection),
            contentPadding = PaddingValues(
                top = padding.calculateTopPadding() + 8.dp,
                bottom = padding.calculateBottomPadding() + 84.dp
            )
        ) {
            item { SmallTitle(text = "开关") }
            item {
                SettingsCard {
                    SwitchRow(
                        sp = prefs,
                        key = HomeCardStyleSettings.KEY_ENABLE,
                        title = "启用首页卡片化",
                        summary = "会话行改为圆角卡片，可透出背后的全局背景",
                        defaultValue = HomeCardStyleSettings.DEFAULT_ENABLE
                    )
                }
            }
            item { SmallTitle(text = "卡片尺寸") }
            item {
                SettingsCard {
                    BeautifySliderRow(
                        title = "左右边距",
                        value = marginH,
                        range = 0..24,
                        unit = "dp"
                    ) {
                        marginH = it
                        writeInt(HomeCardStyleSettings.KEY_MARGIN_H, it)
                    }
                    InsetDivider()
                    BeautifySliderRow(
                        title = "上下间距",
                        value = marginV,
                        range = 0..12,
                        unit = "dp"
                    ) {
                        marginV = it
                        writeInt(HomeCardStyleSettings.KEY_MARGIN_V, it)
                    }
                    InsetDivider()
                    BeautifySliderRow(
                        title = "卡片圆角",
                        value = corner,
                        range = 8..20,
                        unit = "dp"
                    ) {
                        corner = it
                        writeInt(HomeCardStyleSettings.KEY_CORNER, it)
                    }
                    InsetDivider()
                    BeautifySliderRow(
                        title = "卡片透明度",
                        value = alpha,
                        range = 0..100,
                        unit = "%"
                    ) {
                        alpha = it
                        writeInt(HomeCardStyleSettings.KEY_ALPHA, it)
                    }
                }
            }
            item { SmallTitle(text = "顶栏") }
            item {
                SettingsCard {
                    InputRow(
                        title = "自定义首页标题",
                        summary = "留空保持原生「微信」",
                        value = title,
                        onValueChange = {
                            title = it.take(12)
                            prefs.edit().putString(HomeCardStyleSettings.KEY_TITLE, title).apply()
                        }
                    )
                    InsetDivider()
                    SwitchRow(
                        sp = prefs,
                        key = HomeCardStyleSettings.KEY_HIDE_UNREAD,
                        title = "隐藏标题未读数字",
                        summary = "标题旁的未读数/红点不再显示",
                        defaultValue = HomeCardStyleSettings.DEFAULT_HIDE_UNREAD
                    )
                }
            }
        }
    }
}

@Composable
internal fun ChatFooterBeautifyMiuixPage(
    context: Context,
    provider: FeatureSettingsProvider,
    onBack: () -> Unit
) {
    val prefs = remember(context) { ConfigStore(context).getFeaturePrefs(ChatFooterBeautifyFeature.ID) }
    val hintPrefs = remember(context) {
        HchatStorage.preferences(context, InputHintSettings.PREFS_NAME)
    }
    var radius by remember(prefs) {
        mutableIntStateOf(prefs.getInt(ChatFooterBeautifySettings.KEY_RADIUS, ChatFooterBeautifySettings.DEFAULT_RADIUS))
    }
    var alpha by remember(prefs) {
        mutableIntStateOf(prefs.getInt(ChatFooterBeautifySettings.KEY_ALPHA, ChatFooterBeautifySettings.DEFAULT_ALPHA))
    }
    var customColor by remember(prefs) {
        mutableStateOf(
            prefs.getString(ChatFooterBeautifySettings.KEY_CUSTOM_COLOR, ChatFooterBeautifySettings.DEFAULT_CUSTOM_COLOR)
                .orEmpty()
        )
    }
    var hintTemplate by remember(hintPrefs) {
        mutableStateOf(
            hintPrefs.getString(InputHintSettings.KEY_TEMPLATE, InputHintSettings.DEFAULT_TEMPLATE).orEmpty()
        )
    }
    val scrollBehavior = MiuixScrollBehavior()

    FeaturePageScaffold(provider, onBack, scrollBehavior) { padding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize().nestedScroll(scrollBehavior.nestedScrollConnection),
            contentPadding = PaddingValues(
                top = padding.calculateTopPadding() + 8.dp,
                bottom = padding.calculateBottomPadding() + 84.dp
            )
        ) {
            item { SmallTitle(text = "开关") }
            item {
                SettingsCard {
                    SwitchRow(
                        sp = prefs,
                        key = ChatFooterBeautifySettings.KEY_ENABLE,
                        title = "启用聊天输入栏美化",
                        summary = "输入框胶囊化 + 功能图标染色，仅作用于聊天页底部输入栏",
                        defaultValue = ChatFooterBeautifySettings.DEFAULT_ENABLE
                    )
                }
            }
            item { SmallTitle(text = "输入框样式") }
            item {
                SettingsCard {
                    BeautifySliderRow(
                        title = "输入框圆角",
                        value = radius,
                        range = 8..28,
                        unit = "dp"
                    ) {
                        radius = it
                        prefs.edit().putInt(ChatFooterBeautifySettings.KEY_RADIUS, it).apply()
                    }
                    InsetDivider()
                    BeautifySliderRow(
                        title = "底色透明度",
                        value = alpha,
                        range = 0..100,
                        unit = "%"
                    ) {
                        alpha = it
                        prefs.edit().putInt(ChatFooterBeautifySettings.KEY_ALPHA, it).apply()
                    }
                    InsetDivider()
                    InputRow(
                        title = "自定义底色",
                        summary = "留空跟随深/浅色默认；支持 #RRGGBB 或 #AARRGGBB",
                        value = customColor,
                        onValueChange = {
                            customColor = it.trim().take(9)
                            prefs.edit()
                                .putString(ChatFooterBeautifySettings.KEY_CUSTOM_COLOR, customColor)
                                .apply()
                        }
                    )
                }
            }
            item { SmallTitle(text = "图标与按钮") }
            item {
                SettingsCard {
                    SwitchRow(
                        sp = prefs,
                        key = ChatFooterBeautifySettings.KEY_ICON_FOLLOW_ACCENT,
                        title = "图标跟随全局强调色",
                        summary = "语音、表情、加号图标使用「全局主题强调色」的配色",
                        defaultValue = ChatFooterBeautifySettings.DEFAULT_ICON_FOLLOW_ACCENT
                    )
                    InsetDivider()
                    SwitchRow(
                        sp = prefs,
                        key = ChatFooterBeautifySettings.KEY_HIDE_VOICE,
                        title = "隐藏语音切换按钮",
                        summary = "隐藏「按住说话」切换键；切换面板后会被微信改回，已自动复查",
                        defaultValue = ChatFooterBeautifySettings.DEFAULT_HIDE_VOICE
                    )
                }
            }
            item { SmallTitle(text = "输入框提示") }
            item {
                SettingsCard {
                    SwitchRow(
                        sp = hintPrefs,
                        key = InputHintSettings.KEY_ENABLE,
                        title = "启用自定义提示文字",
                        summary = "输入框为空时显示提示；由「输入框提示」功能实际生效",
                        defaultValue = InputHintSettings.DEFAULT_ENABLE
                    )
                    InsetDivider()
                    InputRow(
                        title = "提示文字模板",
                        summary = "可用变量：\${totalMsg} \${textMsg} \${textWord} \${emojiMsg} \${transferMsg} \${redBagMsg} \${fileMsg}",
                        value = hintTemplate,
                        minLines = 2,
                        onValueChange = {
                            hintTemplate = it
                            hintPrefs.edit().putString(InputHintSettings.KEY_TEMPLATE, it).apply()
                        }
                    )
                }
            }
        }
    }
}

// ------------------------------------------------------------------ 公共小部件

@Composable
internal fun FeaturePageScaffold(
    provider: FeatureSettingsProvider,
    onBack: () -> Unit,
    scrollBehavior: top.yukonga.miuix.kmp.basic.ScrollBehavior,
    content: @Composable (PaddingValues) -> Unit
) {
    PageScaffold(
        title = provider.title(),
        largeTitle = provider.title(),
        scrollBehavior = scrollBehavior,
        bottomBar = { BottomActionBar("返回", onBack) }
    ) { padding -> content(padding) }
}

@Composable
private fun BeautifySliderRow(
    title: String,
    value: Int,
    range: IntRange,
    unit: String,
    onValueChange: (Int) -> Unit
) {
    Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 18.dp, vertical = 12.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = title,
                color = MiuixTheme.colorScheme.onSurface,
                fontWeight = FontWeight.Medium,
                modifier = Modifier.weight(1f)
            )
            Text(
                text = "$value$unit",
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                fontSize = 13.sp
            )
        }
        Slider(
            value = value.coerceIn(range.first, range.last).toFloat(),
            onValueChange = { onValueChange(it.roundToInt().coerceIn(range.first, range.last)) },
            valueRange = range.first.toFloat()..range.last.toFloat(),
            steps = (range.last - range.first - 1).coerceAtLeast(0),
            modifier = Modifier.fillMaxWidth()
        )
    }
}

@Composable
private fun AccentSwatchGrid(selected: String, onSelect: (String) -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 18.dp, vertical = 14.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        GlobalAccentColorSettings.PRESET_COLORS.forEach { hex ->
            val swatch = runCatching { android.graphics.Color.parseColor(hex) }.getOrDefault(0)
            val isSelected = selected.equals(hex, ignoreCase = true)
            Box(
                modifier = Modifier
                    .size(if (isSelected) 34.dp else 28.dp)
                    .clip(CircleShape)
                    .background(ComposeColor(swatch))
                    .clickable { onSelect(hex) }
            )
        }
    }
}

/** 读取系统莫奈色板的主强调色；低于 Android 12 或资源缺失时返回 null。 */
private fun systemAccentColor(context: Context): String? {
    if (Build.VERSION.SDK_INT < 31) return null
    val candidates = intArrayOf(
        android.R.color.system_accent1_200,
        android.R.color.system_accent1_300,
        android.R.color.system_accent2_200,
        android.R.color.system_accent3_200
    )
    for (id in candidates) {
        val value = runCatching { context.getColor(id) }.getOrNull() ?: continue
        if (android.graphics.Color.alpha(value) == 0) continue
        return String.format("#%06X", value and 0xFFFFFF)
    }
    return null
}
