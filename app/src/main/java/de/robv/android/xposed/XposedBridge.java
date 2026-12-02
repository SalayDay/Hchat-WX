package de.robv.android.xposed;

import h.Hchat.hooks.items.script.legacy.LegacyHookFacade;
import java.lang.reflect.Member;

/** Legacy script entry points. */
public final class XposedBridge {
    private XposedBridge() { }

    public static void log(String message) {
        LegacyHookFacade.log(message, null);
    }

    public static void log(Throwable throwable) {
        LegacyHookFacade.log(null, throwable);
    }

    public static XC_MethodHook.Unhook hookMethod(Member method, XC_MethodHook callback) {
        return LegacyHookFacade.hookMethod(method, callback);
    }

    public static void unhookMethod(Member method, XC_MethodHook callback) {
        LegacyHookFacade.unhookMethod(method, callback);
    }
}
