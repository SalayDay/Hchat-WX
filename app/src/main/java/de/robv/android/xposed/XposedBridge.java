package de.robv.android.xposed;

/**
 * 仅供**旧脚本插件**兼容使用的占位类。
 *
 * <p>旧插件常写 {@code XposedBridge.log(...)}。模块自身已迁移到 LibXposed API 102，
 * 不使用这个类；这里只把它转发到脚本日志，避免旧插件因为类名不存在而整体加载失败。
 */
public final class XposedBridge {

    private XposedBridge() {
    }

    public static void log(String message) {
        h.Hchat.hooks.items.script.legacy.ScriptLegacyHookCompat.INSTANCE.logFromScript(message, null);
    }

    public static void log(Throwable throwable) {
        h.Hchat.hooks.items.script.legacy.ScriptLegacyHookCompat.INSTANCE.logFromScript(null, throwable);
    }
}