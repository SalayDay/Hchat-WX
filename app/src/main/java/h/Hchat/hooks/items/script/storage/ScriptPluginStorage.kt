package h.Hchat.hooks.items.script.storage

import android.content.Context
import android.util.Log
import h.Hchat.hooks.items.script.ScriptPluginRuntime.ScriptPlugin
import h.Hchat.hooks.items.script.ScriptPluginSettings
import h.Hchat.hooks.items.script.legacy.LegacyHostProcessState
import h.Hchat.preferences.HchatStorage
import h.Hchat.utils.HLog
import java.io.File
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.Properties

/**
 * 插件文件/轻量元数据的进程安全存储层。
 *
 * 安装和导入只读写文件与 SharedPreferences。目录列表复用独立的 ScriptPlugin 数据类型，
 * 调用时无需初始化脚本运行时或 Hook 框架。
 */
object ScriptPluginStorage {
    private const val MAIN_FILE = "main.java"
    private const val TAG = "[Hchat:Script]"
    private const val PROCESS_MAIN = "main"
    private const val PROCESS_APPBRAND = "appbrand"
    private val AGENT_TRANSACTION_DIRECTORY = Regex(
        "^\\..+\\.agent-(?:new|old|copy)-[A-Za-z0-9]+$"
    )
    private val invalidProcessWarnings = ConcurrentHashMap.newKeySet<String>()

    internal fun logFailure(tag: String, message: String, error: Throwable) {
        if (LegacyHostProcessState.isWeChatHostProcess()) HLog.e("[$tag] $message", error)
        else Log.e(tag, message, error)
    }

    @JvmStatic
    fun scriptDir(context: Context): File {
        val app = context.applicationContext ?: context
        val mediaRoot = try {
            app.externalMediaDirs?.firstOrNull { it != null }
        } catch (_: Throwable) {
            null
        }
        val root = mediaRoot ?: File("/storage/emulated/0/Android/media/${app.packageName}")
        return File(root, "Hchat/脚本插件")
    }

    @JvmStatic
    fun ensureDirs(context: Context): File = scriptDir(context).apply {
        if (!isDirectory && !mkdirs() && !isDirectory) {
            throw IllegalStateException("创建插件目录失败: $absolutePath")
        }
    }

    @JvmStatic
    fun isPluginEnabled(context: Context, pluginId: String): Boolean =
        HchatStorage.preferences(context, ScriptPluginSettings.PREFS_NAME)
            .getBoolean(ScriptPluginSettings.pluginEnableKey(pluginId), ScriptPluginSettings.DEFAULT_PLUGIN_ENABLE)

    @JvmStatic
    fun listPlugins(context: Context): List<ScriptPlugin> = scriptDir(context).listFiles().orEmpty()
        .asSequence()
        .filter(::isPluginDirectory)
        .mapNotNull { dir ->
            val main = File(dir, MAIN_FILE)
            if (!main.isFile) return@mapNotNull null
            val properties = readPluginMeta(dir)
            val name = properties.getProperty("name")?.takeIf(String::isNotBlank)
            ScriptPlugin(
                id = dir.name,
                dir = dir,
                mainFile = main,
                name = name ?: dir.name,
                author = properties.getProperty("author").orEmpty(),
                version = properties.getProperty("version").orEmpty(),
                updateTime = properties.getProperty("updateTime").orEmpty(),
                displayName = name,
                processScope = parseProcessScope(dir.name, properties.getProperty("process"))
            )
        }
        .sortedBy { it.id.lowercase(Locale.US) }
        .toList()

    internal fun isPluginDirectory(file: File): Boolean {
        return file.isDirectory && !AGENT_TRANSACTION_DIRECTORY.matches(file.name)
    }

    private fun readPluginMeta(pluginDir: File): Properties {
        val properties = Properties()
        val info = File(pluginDir, "info.prop")
        if (!info.isFile) return properties
        runCatching {
            info.reader(Charsets.UTF_8).use { properties.load(it) }
        }.onFailure {
            HLog.e("$TAG 读取插件信息失败: ${pluginDir.name} ${it.message}", it)
        }
        return properties
    }

    private fun parseProcessScope(pluginId: String, rawValue: String?): Set<String> {
        if (rawValue.isNullOrBlank()) return setOf(PROCESS_MAIN)
        val result = LinkedHashSet<String>()
        val values = rawValue.lowercase(Locale.US)
            .split(Regex("[,;|\\s]+"))
            .filter { it.isNotBlank() }
        val invalid = values.filterNot {
            it == PROCESS_MAIN || it == PROCESS_APPBRAND || it == "all"
        }
        if (invalid.isNotEmpty()) {
            val warningKey = "$pluginId:${rawValue.trim()}"
            if (invalidProcessWarnings.add(warningKey)) {
                HLog.e(
                    "$TAG 插件进程配置无效，已拒绝加载: plugin=$pluginId process=${rawValue.trim()}"
                )
            }
            return emptySet()
        }
        values.forEach { value ->
            when (value) {
                PROCESS_MAIN -> result += PROCESS_MAIN
                PROCESS_APPBRAND -> result += PROCESS_APPBRAND
                "all" -> {
                    result += PROCESS_MAIN
                    result += PROCESS_APPBRAND
                }
            }
        }
        if (result.isEmpty()) return setOf(PROCESS_MAIN)
        return result
    }

}
