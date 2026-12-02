package h.Hchat.ui.miuix

import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import h.Hchat.hooks.items.secretfriends.SecretFriendsFeature
import h.Hchat.hooks.items.secretfriends.SecretFriendsSettings
import h.Hchat.hooks.items.secretfriends.SecretFriendsStore
import h.Hchat.preferences.ConfigStore
import h.Hchat.ui.FeatureSettingsProvider
import top.yukonga.miuix.kmp.basic.MiuixScrollBehavior
import top.yukonga.miuix.kmp.basic.SmallTitle
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.theme.MiuixTheme

/**
 * 「微信密友」设置页。
 *
 * 读写键全部引用 [SecretFriendsSettings] 常量；名单变更同时写 prefs 与内存快照，
 * 因此列表与隐藏判定不会出现「设置页已改、运行时还是旧值」的错位。
 */
@Composable
internal fun SecretFriendsMiuixPage(
    context: Context,
    provider: FeatureSettingsProvider,
    onBack: () -> Unit
) {
    val prefs = remember(context) { ConfigStore(context).getFeaturePrefs(SecretFriendsFeature.ID) }
    var enabled by remember(prefs) {
        mutableStateOf(prefs.getBoolean(SecretFriendsSettings.KEY_ENABLE, SecretFriendsSettings.DEFAULT_ENABLE))
    }
    var passcode by remember(prefs) {
        mutableStateOf(
            prefs.getString(SecretFriendsSettings.KEY_PASSCODE, SecretFriendsSettings.DEFAULT_PASSCODE)
                ?: SecretFriendsSettings.DEFAULT_PASSCODE
        )
    }
    var names by remember(prefs) {
        mutableStateOf(SecretFriendsSettings.decode(prefs.getString(SecretFriendsSettings.KEY_LIST, "")))
    }
    var input by remember { mutableStateOf("") }
    var inputError by remember { mutableStateOf("") }

    val scrollBehavior = MiuixScrollBehavior()

    fun writeList(next: Set<String>) {
        names = LinkedHashSet(next)
        prefs.edit()
            .putString(SecretFriendsSettings.KEY_LIST, SecretFriendsSettings.encode(next))
            .apply()
        SecretFriendsStore.reload()
    }

    FeaturePageScaffold(provider, onBack, scrollBehavior) { padding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize().nestedScroll(scrollBehavior.nestedScrollConnection),
            contentPadding = PaddingValues(
                top = padding.calculateTopPadding() + 8.dp,
                bottom = padding.calculateBottomPadding() + 84.dp
            )
        ) {
            item { SmallTitle(text = "总开关") }
            item {
                SettingsCard {
                    SwitchRow(
                        sp = prefs,
                        key = SecretFriendsSettings.KEY_ENABLE,
                        title = "启用微信密友",
                        summary = "关闭后不挂任何 Hook；开启后按锁定态隐藏名单内的会话",
                        defaultValue = SecretFriendsSettings.DEFAULT_ENABLE
                    )
                }
            }
            item { SmallTitle(text = "解锁") }
            item {
                SettingsCard {
                    InputRow(
                        title = "解锁口令",
                        summary = "在微信首页搜索框输入该口令即可解锁；默认 #6666",
                        value = passcode,
                        onValueChange = {
                            passcode = it.take(16)
                            prefs.edit().putString(SecretFriendsSettings.KEY_PASSCODE, passcode).apply()
                            SecretFriendsStore.reload()
                        }
                    )
                    InsetDivider()
                    SwitchRow(
                        sp = prefs,
                        key = SecretFriendsSettings.KEY_GESTURE,
                        title = "快捷手势解锁",
                        summary = "长按首页顶部标题 1.5 秒切换锁定状态",
                        defaultValue = SecretFriendsSettings.DEFAULT_GESTURE
                    )
                }
            }
            item { SmallTitle(text = "入口与提醒") }
            item {
                SettingsCard {
                    SwitchRow(
                        sp = prefs,
                        key = SecretFriendsSettings.KEY_MENU_ENTRY,
                        title = "首页长按菜单入口",
                        summary = "在会话长按菜单里显示「设为密友 / 移出密友」；关闭可隐藏入口防暴露",
                        defaultValue = SecretFriendsSettings.DEFAULT_MENU_ENTRY
                    )
                    InsetDivider()
                    SwitchRow(
                        sp = prefs,
                        key = SecretFriendsSettings.KEY_SUBTLE,
                        title = "密友隐蔽提醒",
                        summary = "锁定态收到密友消息时只轻微震动，不显示通知内容",
                        defaultValue = SecretFriendsSettings.DEFAULT_SUBTLE
                    )
                }
            }
            item { SmallTitle(text = "密友名单（${names.size}）") }
            item {
                SettingsCard {
                    InputRow(
                        title = "添加成员",
                        summary = "支持 wxid_ / gh_ / 数字@chatroom；留空不添加",
                        value = input,
                        onValueChange = {
                            input = it.trim()
                            inputError = ""
                        }
                    )
                    if (inputError.isNotEmpty()) {
                        Text(
                            text = inputError,
                            color = MiuixTheme.colorScheme.error,
                            fontSize = 12.sp,
                            modifier = Modifier.padding(horizontal = 18.dp, vertical = 4.dp)
                        )
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 18.dp, vertical = 8.dp),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        TextButton(text = "添加", onClick = {
                            val value = input.trim()
                            if (!SecretFriendsSettings.looksLikeUsername(value)) {
                                inputError = "请输入 wxid_ / gh_ / …@chatroom 形式的标识"
                                return@TextButton
                            }
                            writeList(LinkedHashSet(names).apply { add(value) })
                            input = ""
                            inputError = ""
                        })
                    }
                }
            }
            if (names.isEmpty()) {
                item {
                    SettingsCard {
                        Text(
                            text = "还没有密友。可在会话长按菜单里添加，或直接在上方输入 wxid。",
                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                            fontSize = 12.sp,
                            modifier = Modifier.padding(horizontal = 18.dp, vertical = 14.dp)
                        )
                    }
                }
            } else {
                names.forEach { name ->
                    item(key = name) {
                        SettingsCard {
                            Row(
                                modifier = Modifier.fillMaxWidth()
                                    .padding(horizontal = 18.dp, vertical = 12.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = name,
                                        color = MiuixTheme.colorScheme.onSurface,
                                        fontWeight = FontWeight.Medium
                                    )
                                    Text(
                                        text = if (name.endsWith("@chatroom")) "群聊" else "联系人",
                                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                                        fontSize = 12.sp
                                    )
                                }
                                TextButton(text = "移除", onClick = {
                                    writeList(LinkedHashSet(names).apply { remove(name) })
                                })
                            }
                        }
                    }
                }
            }
        }
    }
}
