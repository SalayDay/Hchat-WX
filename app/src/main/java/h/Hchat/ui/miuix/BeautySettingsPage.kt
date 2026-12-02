package h.Hchat.ui.miuix

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.unit.dp
import h.Hchat.hooks.items.bottombar.BottomBarAutoHideFeature
import h.Hchat.hooks.items.bottombarstyle.BottomBarStyleFeature
import h.Hchat.hooks.items.chatfooter.ChatFooterBeautifyFeature
import h.Hchat.hooks.items.chatanimation.ChatMessageEnterAnimationFeature
import h.Hchat.hooks.items.chattime.ChatTimeStyleFeature
import h.Hchat.hooks.items.custombottombar.CustomBottomBarFeature
import h.Hchat.hooks.items.custombottombar.FloatingBottomBarSettings
import h.Hchat.hooks.items.custombottombar.PinnedBarPillFeature
import h.Hchat.hooks.items.customfriendavatar.CustomFriendAvatarFeature
import h.Hchat.hooks.items.hideavatar.HideChatAvatarFeature
import h.Hchat.hooks.items.homecard.HomeCardStyleFeature
import h.Hchat.hooks.items.hometextcolor.HomeTextColorFeature
import h.Hchat.hooks.items.menustyle.MenuStyleFeature
import h.Hchat.hooks.items.messagebubble.MessageBubbleFeature
import h.Hchat.hooks.items.messagetextcolor.MessageTextColorFeature
import h.Hchat.hooks.items.purify.ChatPurifyFeature
import h.Hchat.hooks.items.roundavatar.RoundAvatarFeature
import h.Hchat.hooks.items.theme.ChatImmersionFeature
import h.Hchat.hooks.items.theme.GlobalAccentColorFeature
import h.Hchat.hooks.items.theme.GlobalBackgroundFeature
import h.Hchat.hooks.items.theme.GlobalFontFeature
import h.Hchat.hooks.items.theme.ThemePackFeature
import h.Hchat.ui.FeatureSettingsProvider
import top.yukonga.miuix.kmp.basic.MiuixScrollBehavior
import top.yukonga.miuix.kmp.basic.SmallTitle

/**
 * 「美化」二级页：把原先平铺的 20 项按视觉域拆成 4 张卡片。
 *
 * 只负责导航与排版，不持有任何配置对象；每行点击仍回到 [DetailPage.Feature]，
 * 因此各功能页的返回、滚动位置与搜索行为完全不变。
 */
@Composable
internal fun BeautySettingsPage(
    group: FeatureGroupEntry,
    providers: List<FeatureSettingsProvider>,
    listState: LazyListState,
    onBack: () -> Unit,
    onOpenProvider: (FeatureSettingsProvider) -> Unit
) {
    val scrollBehavior = MiuixScrollBehavior()
    PageScaffold(
        title = group.title,
        largeTitle = group.title,
        scrollBehavior = scrollBehavior,
        bottomBar = { BottomActionBar("返回", onBack) }
    ) { padding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize().nestedScroll(scrollBehavior.nestedScrollConnection),
            state = listState,
            contentPadding = PaddingValues(
                top = padding.calculateTopPadding() + 8.dp,
                bottom = padding.calculateBottomPadding() + 84.dp
            )
        ) {
            beautySection(
                title = "全局视觉",
                providers = providers.filterByIds(
                    ThemePackFeature.ID,
                    GlobalBackgroundFeature.ID,
                    GlobalFontFeature.ID,
                    GlobalAccentColorFeature.ID
                ),
                onOpenProvider = onOpenProvider
            )
            beautySection(
                title = "首页与底栏",
                providers = providers.filterByIds(
                    FloatingBottomBarSettings.FEATURE_ID,
                    BottomBarAutoHideFeature.ID,
                    PinnedBarPillFeature.ID,
                    CustomBottomBarFeature.ID,
                    BottomBarStyleFeature.ID,
                    HomeTextColorFeature.ID,
                    HomeCardStyleFeature.ID
                ),
                onOpenProvider = onOpenProvider
            )
            beautySection(
                title = "聊天界面",
                providers = providers.filterByIds(
                    ChatImmersionFeature.ID,
                    MessageBubbleFeature.ID,
                    MessageTextColorFeature.ID,
                    ChatMessageEnterAnimationFeature.ID,
                    ChatFooterBeautifyFeature.ID,
                    MenuStyleFeature.ID,
                    ChatTimeStyleFeature.ID
                ),
                onOpenProvider = onOpenProvider
            )
            beautySection(
                title = "头像与净化",
                providers = providers.filterByIds(
                    RoundAvatarFeature.ID,
                    HideChatAvatarFeature.ID,
                    CustomFriendAvatarFeature.ID,
                    ChatPurifyFeature.ID
                ),
                onOpenProvider = onOpenProvider
            )
        }
    }
}

private fun androidx.compose.foundation.lazy.LazyListScope.beautySection(
    title: String,
    providers: List<FeatureSettingsProvider>,
    onOpenProvider: (FeatureSettingsProvider) -> Unit
) {
    if (providers.isEmpty()) return
    item { SmallTitle(modifier = Modifier.padding(top = 10.dp), text = title) }
    item { FeatureListCard(providers, "暂无可配项", onOpenProvider) }
}
