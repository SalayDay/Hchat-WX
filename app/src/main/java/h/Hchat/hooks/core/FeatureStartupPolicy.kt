package h.Hchat.hooks.core

import android.content.Context
import h.Hchat.hooks.api.core.WechatApiFeature
import h.Hchat.hooks.items.articleads.RemoveArticleAdsFeature
import h.Hchat.hooks.items.custombottombar.CustomBottomBarSettings
import h.Hchat.hooks.items.custombottombar.FloatingBottomBarSettings
import h.Hchat.hooks.items.settings.SettingsFeature
import h.Hchat.hooks.items.hchatextra.HchatExtraSettings
import h.Hchat.hooks.items.payment.fakebalance.FakeWalletBalanceSettings
import h.Hchat.hooks.items.payment.core.RedPacketSettings
import h.Hchat.preferences.ConfigStore
import h.Hchat.preferences.HchatStorage

/** Maps persisted UI switches to the runtime that owns their hooks. */
internal object FeatureStartupPolicy {
    private val configEnableKeys = setOf(
        "anti_recall", "auto_original_image", "auto_view_original", "block_at_all_notification",
        "call_media_limit", "fake_location", "remove_forward_limit", "edit_message", "emoji_save",
        "fake_voice_duration", "fake_scan_camera", "wechat_keep_alive",
        "message_block", "message_affix", "input_hint", "message_bubble",
        "message_text_color", "hide_chat_menu", "disable_hot_update", "fake_mini_program_base_lib",
        "skip_mini_program_video_ads", "skip_global_mini_program_splash_ads", "multi_recall",
        "profile_id", "quick_contact_edit", "sns_anti_recall", "remove_moments_ads",
        "original_moments_upload", "quote_delete_clear", "moments_keyword_block", "moments_contact_filter",
        "quick_terminate", "moments_bottom_detail", "zombie_check", "status_text_limit", "voice_preview",
        "quick_moments", "text_speech", "sport_step", "block_typing_report",
        "round_avatar", "disable_pat", "scheduled_task", "auto_reply"
    )
    private val plainEnableKeys = setOf(
        "quick_group_chat_label", "custom_friend_avatar", "member_title", "link_parse",
        "moments_upload_tail", "moments_post_notification", "moments_auto_refresh", "moments_auto_like"
    )
    private val featureEnableKeys = setOf(
        "add_emoji_from_image", "menu_style", "emoji_collection_limit", "mini_program_force_share",
        "screenshot_forward_button"
    )
    private val defaultOnFeatureKeys = setOf("anti_detect_stack", "anti_detect_telemetry", "anti_detect_xposed_probe")

    fun isInfrastructure(id: String): Boolean = id == SettingsFeature.ID || id == WechatApiFeature.ID

    fun enabled(feature: Feature, context: FeatureContext, global: Map<String, *>): Boolean {
        val id = feature.featureId()
        if (isInfrastructure(id)) return true
        if (global["${id}_enabled"] == false) return false
        val host = context.hostContext()
        fun flag(file: String, key: String, default: Boolean = false): Boolean =
            HchatStorage.preferences(host, file).getBoolean(key, default)
        fun any(file: String, vararg keys: String): Boolean {
            val prefs = HchatStorage.preferences(host, file)
            return keys.any { prefs.getBoolean(it, false) }
        }
        val file = "Hchat_${id}_config"
        return when (id) {
            in configEnableKeys -> flag(file, "${id}_enable")
            in plainEnableKeys -> flag(file, "enable")
            in featureEnableKeys -> context.configStore().getFeaturePrefs(id).getBoolean("enabled", false)
            in defaultOnFeatureKeys -> context.configStore().getFeaturePrefs(id).getBoolean("enabled", true)
            RemoveArticleAdsFeature.ID -> context.configStore().getFeaturePrefs(id)
                .getBoolean(RemoveArticleAdsFeature.KEY_ENABLE, RemoveArticleAdsFeature.DEFAULT_ENABLE)
            "selected_messages" -> flag(file, "selected_messages_enable", true)
            "chat_time_style" -> flag(file, "chat_time_enable", true)
            "auto_message_forward" -> flag(file, "enabled")
            "custom_notification" -> flag("Hchat_custom_notification", "custom_notification_enable") ||
                flag("Hchat_block_at_all_notification_config", "block_at_all_notification_enable")
            "restore_legacy_chat_input" -> flag("Hchat_legacy_chat_input_config", "legacy_chat_input_enable")
            "keyword_notification" -> flag(file, "keyword_notify_enable")
            "qq_music_order" -> flag("Hchat_qq_music_order_config", "qq_music_order_enable")
            "moments_auto_comment" -> flag(file, "comment_enable")
            "moments_video_autoplay" -> flag(file, "moments_video_disable_autoplay")
            "game_emoji_result" -> any("Hchat_game_emoji_config", "game_emoji_fixed_result", "game_emoji_pick_before_send")
            "hide_chat_avatar" -> any(file, "hide_chat_avatar_self", "hide_chat_avatar_other")
            "call_ringtone_block" -> any("Hchat_call_media_limit_config", "call_block_incoming_ringtone", "call_block_outgoing_ringtone")
            "group_rename_monitor" -> any(file, "group_rename_notice_enable", "group_rename_send_enable")
            "moments_fake_interaction" -> any(file, "fake_like_enable", "fake_comment_enable", "fake_forward_enable")
            "text_voice" -> any(file, "text_voice_send_enable", "text_voice_play_enable")
            "group_leave_monitor" -> any(file, "group_leave_monitor_enable", "group_invite_detail_enable", "group_member_reply_enable")
            "swipe_quote" -> any(file, "swipe_quote_enable", "swipe_repeat_enable", "repeat_menu_enable")
            "message_forward" -> any(file, "message_forward_enable", "message_forward_multi_moments_enable",
                "message_forward_favorite_enable", "message_forward_sns_enable", "message_forward_gallery_limit")
            "real_name_tail" -> flag(file, "enable") || flag("Hchat_group_nickname_color_config", "enable")
            "moments_auto_forward" -> flag(file, "enable")
            "auto_redpacket" -> any(RedPacketSettings.PREFS_NAME, RedPacketSettings.KEY_ENABLE,
                RedPacketSettings.KEY_FAKE_PACKET_RECEIVE_ENABLE)
            "fake_wallet_balance" -> {
                val prefs = HchatStorage.preferences(host, FakeWalletBalanceSettings.PREFS_NAME)
                with(FakeWalletBalanceSettings) {
                    isAccountEnabled(prefs, KEY_BALANCE_ENABLE) || isAccountEnabled(prefs, KEY_LQT_ENABLE) ||
                        isAccountEnabled(prefs, KEY_BUSINESS_ENABLE)
                }
            }
            "hchat_extra" -> with(HchatExtraSettings) {
                migrateLegacyPreferences(host)
                any(PREFS_NAME, KEY_GROUP_MEMBER_HISTORY, KEY_MESSAGE_DETAILS, KEY_RED_PACKET_DETAILS, KEY_SKIP_WEB_RISK)
            }
            "auto_gift" -> flag("Hchat_gift_config", "gift_auto_enable")
            "auto_transfer" -> flag("Hchat_transfer_config", "transfer_auto_enable")
            // These own shared entry points or have action/row-level settings without a master switch.
            "audio_transform", "theme_pack", "group_chat_label", "chat_priority" -> true
            "quick_mark_read" -> any(file, "drag_read_enable", "plus_menu_read_enable")
            "protobuf_packet" -> flag(file, "protobuf_packet_enable") ||
                flag("Hchat_script_plugin_config", "script_plugin_enable")
            "voice_forward" -> {
                val prefs = HchatStorage.preferences(host, file)
                val legacy = prefs.getBoolean("voice_forward_enable", false)
                listOf("chat_forward", "chat_save", "chat_multi_forward", "favorite_forward", "favorite_save")
                    .any { prefs.getBoolean("voice_forward_${it}_enable", legacy) } ||
                    prefs.getBoolean("voice_forward_chat_multi_merge_enable", false) ||
                    flag("Hchat_message_forward_config", "message_forward_favorite_enable")
            }
            else -> feature.isEnabled(context)
        }
    }

    @JvmStatic
    fun customBottomBarEnabled(context: Context): Boolean {
        val native = HchatStorage.preferences(context, CustomBottomBarSettings.PREFS_NAME)
        if (native.getBoolean(CustomBottomBarSettings.KEY_ENABLE, CustomBottomBarSettings.DEFAULT_ENABLE)) return true
        val floating = HchatStorage.preferences(context, FloatingBottomBarSettings.PREFS_NAME)
        return floating.getBoolean(FloatingBottomBarSettings.KEY_ENABLE, FloatingBottomBarSettings.DEFAULT_ENABLE) &&
            floating.getString(FloatingBottomBarSettings.KEY_STYLE, FloatingBottomBarSettings.LEGACY_STYLE_FLOATING) ==
            FloatingBottomBarSettings.LEGACY_STYLE_FLOATING
    }

    @JvmStatic
    fun legacyEnabled(context: Context, featureId: String): Boolean =
        ConfigStore(context).getGlobalPrefs().getBoolean("${featureId}_enabled", true)
}
