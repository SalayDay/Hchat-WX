package h.Hchat.hooks.items.theme

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 主题包条目白名单回归。
 *
 * 导入是“把别人给的 zip 写进模块配置目录”，越界路径、导出目录和临时文件都必须拒绝；
 * 同时不能误伤 FastKV 的 .kva/.kvb/.kvc 与 beautify_assets 素材。
 */
class ThemePackEntryPolicyTest {
    @Test
    fun acceptsFastKvConfigAndAssetEntries() {
        assertTrue(ThemePackManager.acceptEntry("Hchat_feature_menu_style.kva"))
        assertTrue(ThemePackManager.acceptEntry("Hchat_global_config.kvb"))
        assertTrue(ThemePackManager.acceptEntry("Hchat_custom_bottom_bar_config.kvc"))
        assertTrue(ThemePackManager.acceptEntry("beautify_assets/bg_1700000000.jpg"))
        assertTrue(ThemePackManager.acceptEntry("beautify_assets/font_1700000000.ttf"))
    }

    @Test
    fun normalizesWindowsSeparators() {
        assertTrue(ThemePackManager.acceptEntry("beautify_assets\\bg_1.png"))
        assertFalse(ThemePackManager.acceptEntry("..\\escape.kva"))
    }

    @Test
    fun rejectsEscapesAbsolutePathsAndThemesDirectory() {
        assertFalse(ThemePackManager.acceptEntry("../escape.kva"))
        assertFalse(ThemePackManager.acceptEntry("a/../../escape.kva"))
        assertFalse(ThemePackManager.acceptEntry("/data/data/com.tencent.mm/Hchat/x.kva"))
        assertFalse(ThemePackManager.acceptEntry("themes/old_pack.zip"))
        assertFalse(ThemePackManager.acceptEntry("themes"))
    }

    @Test
    fun rejectsManifestEmptyAndNestedEmptySegments() {
        assertFalse(ThemePackManager.acceptEntry("manifest.json"))
        assertFalse(ThemePackManager.acceptEntry(""))
        assertFalse(ThemePackManager.acceptEntry("a//b.kva"))
        assertFalse(ThemePackManager.acceptEntry("./a.kva"))
    }

    @Test
    fun rejectsImportTempAndNestedZip() {
        assertFalse(ThemePackManager.acceptEntry("Hchat_feature_menu_style.kva.importing"))
        assertFalse(ThemePackManager.acceptEntry("beautify_assets/theme.zip"))
    }
}
