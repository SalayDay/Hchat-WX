package de.robv.android.xposed;

import h.Hchat.hooks.items.script.legacy.LegacyHookFacade;

/** Legacy script lookup and hook entry points. */
public final class XposedHelpers {
    private XposedHelpers() { }

    public static XC_MethodHook.Unhook findAndHookMethod(
            Class<?> type, String name, Object... signatureAndCallback) {
        return LegacyHookFacade.findAndHookMethod(type, name, signatureAndCallback);
    }

    public static XC_MethodHook.Unhook findAndHookMethod(
            String className, ClassLoader loader, String name, Object... signatureAndCallback) {
        return LegacyHookFacade.findAndHookMethod(className, loader, name, signatureAndCallback);
    }
}
