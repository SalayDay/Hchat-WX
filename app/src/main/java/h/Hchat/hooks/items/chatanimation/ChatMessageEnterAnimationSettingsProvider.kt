package h.Hchat.hooks.items.chatanimation

import h.Hchat.ui.FeatureSettingsProvider
import h.Hchat.ui.SimpleFeatureSettingsProvider

class ChatMessageEnterAnimationSettingsProvider : SimpleFeatureSettingsProvider(
    ChatMessageEnterAnimationFeature.ID,
    "消息入场动效",
    "仅对停在列表底部时新到的消息做 200ms 缩放淡入；首屏加载、滑动和局部刷新不播",
    FeatureSettingsProvider.CATEGORY_PRACTICAL
)