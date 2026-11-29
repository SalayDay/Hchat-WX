package h.Hchat.hooks.items.theme

import android.content.Context
import h.Hchat.event.Events
import h.Hchat.hooks.core.BaseFeature
import h.Hchat.hooks.core.FeatureContext
import h.Hchat.preferences.HchatStorage
import h.Hchat.utils.HLog
import org.json.JSONObject
import java.io.File
import java.io.InputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/**
 * 主题包导入导出。
 *
 * 直接打包整个 `Hchat` 配置目录（FastKV 的 .kva/.kvb/.kvc + `beautify_assets` 素材）：
 * 美化项分散在十几个 feature prefs 里，逐个字段挑出来维护成本太高，整目录打包
 * 既不会漏，也不需要每加一个美化开关就改一次导出逻辑。
 *
 * 导入有两个必须保留的约束：
 * 1. **每个条目都要“临时文件 + rename”落地**。FastKV 默认 mmap + A/B 双文件，进程内
 *    已经打开的文件会继续按内存快照增量写；直接截断覆盖同一个 inode，导入内容随时会被
 *    旧快照回写覆盖，重启后配置就变回导入前。rename 换的是目录项，旧实例写旧 inode，
 *    新文件保持导入内容，重启后生效。
 * 2. **导入后仍然必须重启微信**：当前进程里的 FastKV 实例不会重新读取文件。
 */
class ThemePackFeature : BaseFeature() {
    private var bridgeReady = false

    override fun featureId(): String = ID

    override fun name(): String = "主题包"

    override fun onFeatureInit(context: FeatureContext) {
        registerSettingsProvider(ThemePackSettingsProvider())
    }

    override fun onFeatureInstall(context: FeatureContext) {
        bridgeReady = ActivityResultBridge.install(context, ::logFeatureError)
        if (!bridgeReady) logError("主题包：文件选择通道不可用", null)
        subscribe(Events.DexReady::class.java) {
            if (!bridgeReady) bridgeReady = ActivityResultBridge.install(context, ::logFeatureError)
        }
    }

    private fun logFeatureError(message: String, throwable: Throwable?) {
        logError(message, throwable)
    }

    companion object {
        const val ID = "theme_pack"
        const val PICK_REQUEST_CODE = 0x484303
        internal const val MANIFEST = "manifest.json"
        internal const val THEMES_DIR = "themes"
    }
}

class ThemePackSettingsProvider : h.Hchat.ui.SimpleFeatureSettingsProvider(
    ThemePackFeature.ID,
    "主题包",
    "把当前全部模块配置与素材导出成 zip，或用别人的包一键套用",
    h.Hchat.ui.FeatureSettingsProvider.CATEGORY_PRACTICAL
)

object ThemePackManager {
    private const val TAG = "[Hchat:ThemePack]"
    private const val IMPORT_SUFFIX = ".importing"

    /** 导出当前配置；返回 zip 的绝对路径。 */
    fun export(context: Context): String? = runCatching {
        val root = HchatStorage.storageDir(context)
        val themesDir = HchatAssetStore.themeDir(context)
        val name = "HchatTheme_" +
            SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date()) + ".zip"
        val target = File(themesDir, name)
        ZipOutputStream(target.outputStream().buffered()).use { zip ->
            val manifest = JSONObject().apply {
                put("package", context.packageName)
                put("createdAt", System.currentTimeMillis())
                put("schema", 1)
            }
            zip.putNextEntry(ZipEntry(ThemePackFeature.MANIFEST))
            zip.write(manifest.toString().toByteArray())
            zip.closeEntry()
            root.listFiles()?.forEach { file ->
                if (file.isDirectory) {
                    if (file.name == ThemePackFeature.THEMES_DIR) return@forEach
                    addDirectory(zip, file, file.name)
                } else if (isExportableFile(file)) {
                    addFile(zip, file, file.name)
                }
            }
        }
        target.absolutePath
    }.getOrElse {
        HLog.e("$TAG 导出主题包失败: ${it.message}", it)
        null
    }

    /** 把主题包写回配置目录；返回成功写入的文件数。 */
    fun import(context: Context, uri: android.net.Uri): Int {
        val root = HchatStorage.storageDir(context)
        var written = 0
        runCatching {
            context.contentResolver.openInputStream(uri)?.use { input ->
                ZipInputStream(input.buffered()).use { zip ->
                    while (true) {
                        val entry = zip.nextEntry ?: break
                        val name = entry.name.replace('\\', '/')
                        if (entry.isDirectory || !acceptEntry(name)) {
                            zip.closeEntry()
                            continue
                        }
                        if (writeEntry(File(root, name), zip)) written++
                        zip.closeEntry()
                    }
                }
            } ?: HLog.e("$TAG 打不开主题包 Uri")
        }.onFailure {
            HLog.e("$TAG 导入主题包失败: ${it.message}", it)
        }
        return written
    }

    /**
     * 主题包条目白名单规则（纯字符串判断，便于 JVM 回归）。
     *
     * 只接受配置目录内的普通相对路径：拒绝绝对路径、`..` 越界、`themes/`（导出目录，
     * 避免把整包又塞回素材目录）以及导入过程自己的临时文件。
     */
    internal fun acceptEntry(entryName: String): Boolean {
        val name = entryName.replace('\\', '/')
        if (name.isEmpty() || name == ThemePackFeature.MANIFEST) return false
        if (name.startsWith("/") || name.startsWith(ThemePackFeature.THEMES_DIR + "/")) return false
        if (name == ThemePackFeature.THEMES_DIR) return false
        if (name.contains("..")) return false
        if (name.endsWith(IMPORT_SUFFIX) || name.endsWith(".zip")) return false
        return name.split('/').none { it.isEmpty() || it == "." }
    }

    private fun isExportableFile(file: File): Boolean =
        !file.name.endsWith(".zip") && !file.name.endsWith(IMPORT_SUFFIX)

    /**
     * 先写同目录临时文件再 rename。
     *
     * @return 是否成功落盘。
     */
    private fun writeEntry(target: File, input: InputStream): Boolean {
        val parent = target.parentFile
        if (parent != null && !parent.isDirectory) parent.mkdirs()
        val temp = File(parent, target.name + IMPORT_SUFFIX)
        return runCatching {
            temp.outputStream().use { output -> input.copyTo(output) }
            if (temp.renameTo(target)) return@runCatching true
            // 少数文件系统不允许 rename 覆盖已有文件：退化成删除后重命名。
            if (target.exists() && !target.delete()) error("无法替换已有文件")
            if (temp.renameTo(target)) return@runCatching true
            error("无法写入目标文件")
        }.getOrElse {
            HLog.e("$TAG 写入主题包条目失败: ${target.name} ${it.message}", it)
            runCatching { temp.delete() }
            false
        }
    }

    private fun addDirectory(zip: ZipOutputStream, dir: File, prefix: String) {
        dir.listFiles()?.forEach { child ->
            val path = "$prefix/${child.name}"
            if (child.isDirectory) addDirectory(zip, child, path) else addFile(zip, child, path)
        }
    }

    private fun addFile(zip: ZipOutputStream, file: File, entryName: String) {
        // 原样复制：素材本身由 HchatAssetStore 存成相对 Hchat 目录的路径，配置里的
        // 绝对路径（旧版本/其它设备）由 HchatAssetStore.resolve 在读取时按文件名回退。
        zip.putNextEntry(ZipEntry(entryName))
        zip.write(file.readBytes())
        zip.closeEntry()
    }
}
