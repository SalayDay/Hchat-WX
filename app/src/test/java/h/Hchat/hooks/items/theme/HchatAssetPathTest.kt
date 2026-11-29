package h.Hchat.hooks.items.theme

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * 素材路径解析回归：相对路径、跨设备绝对路径回退、越界与空文件。
 *
 * “导入主题包后背景/字体不显示”最常见的原因是配置里存的是别的设备/用户的绝对路径；
 * 这里保证同一文件名能在本机素材目录里重新对上。
 */
class HchatAssetPathTest {
    private lateinit var root: File

    @Before
    fun setUp() {
        root = Files.createTempDirectory("hchat-asset-test").toFile()
        write("beautify_assets/bg_1.jpg", 8)
        write("beautify_assets/font_1.ttf", 8)
        write("Hchat_feature_theme.kva", 4)
        write("beautify_assets/empty.jpg", 0)
    }

    @After
    fun tearDown() {
        root.deleteRecursively()
    }

    @Test
    fun relativePathResolvesUnderConfigRoot() {
        val resolved = HchatAssetStore.resolvePath(root, "beautify_assets/bg_1.jpg")
        assertEquals(File(root, "beautify_assets/bg_1.jpg").absolutePath, resolved?.absolutePath)
    }

    @Test
    fun bareFileNameFallsBackIntoAssetDirectory() {
        val resolved = HchatAssetStore.resolvePath(root, "bg_1.jpg")
        assertEquals(File(root, "beautify_assets/bg_1.jpg").absolutePath, resolved?.absolutePath)
    }

    @Test
    fun staleAbsolutePathFromAnotherDeviceFallsBackByFileName() {
        // 来自 Android 多用户 //data/user/10 或另一台设备的绝对路径：原样不存在。
        val stale = "/data/user/10/com.tencent.mm/Hchat/beautify_assets/bg_1.jpg"
        val resolved = HchatAssetStore.resolvePath(root, stale)
        assertEquals(File(root, "beautify_assets/bg_1.jpg").absolutePath, resolved?.absolutePath)
    }

    @Test
    fun existingAbsolutePathIsUsedAsIs() {
        val file = File(root, "beautify_assets/bg_1.jpg")
        val resolved = HchatAssetStore.resolvePath(root, file.absolutePath)
        assertEquals(file.absolutePath, resolved?.absolutePath)
    }

    @Test
    fun traversalRelativePathIsRejected() {
        assertNull(HchatAssetStore.resolvePath(root, "../bg_1.jpg"))
        assertNull(HchatAssetStore.resolvePath(root, "beautify_assets/../../bg_1.jpg"))
    }

    @Test
    fun blankAndMissingPathsResolveToNull() {
        assertNull(HchatAssetStore.resolvePath(root, null))
        assertNull(HchatAssetStore.resolvePath(root, "  "))
        assertNull(HchatAssetStore.resolvePath(root, "beautify_assets/nope.jpg"))
    }

    @Test
    fun emptyFileIsNotUsable() {
        assertNull(HchatAssetStore.resolvePath(root, "beautify_assets/empty.jpg"))
    }

    @Test
    fun windowsSeparatorsAreNormalized() {
        val resolved = HchatAssetStore.resolvePath(root, "beautify_assets\\font_1.ttf")
        assertTrue(resolved != null && resolved.isFile)
        assertEquals(File(root, "beautify_assets/font_1.ttf").absolutePath, resolved?.absolutePath)
    }

    private fun write(relative: String, size: Int) {
        val file = File(root, relative)
        file.parentFile?.mkdirs()
        file.writeBytes(ByteArray(size) { 1 })
    }
}
