# DexKit
-keep class org.luckypray.dexkit.DexKitBridge { *; }

# 事件类名会出现在「事件处理偏慢」等运行时诊断里。混淆后只能看到 rb1/mb1 这类名字，
# 排查时无法判断是哪个事件；-keepnames 只保留名字、不阻止裁剪与优化，体积代价可忽略。
-keepnames class h.Hchat.event.Events$* { *; }

# 旧脚本插件兼容类型：脚本会按这两个完整类名做类型声明与强转
# （(XC_MethodHook.MethodHookParam) value、XposedBridge.log(...)），
# 被 R8 改名或裁掉就会变回 "undefined variable or class name"。
-keep class de.robv.android.xposed.** { *; }

# 日志与配置核心：HLog 是 Java 类，Kotlin 侧（设置页/日志页/各 Feature）通过静态方法
# 读写 captureEnabled / CAPTURE 等静态字段。整类 keep，保证字段与方法不被 R8 改名/删除，
# 多线程读写语义不被优化破坏（否则表现为「抓不到日志」「开关不生效」）。
-keep class h.Hchat.utils.HLog { *; }

# Miuix Nav/Compose resolves this composition local from library bytecode.
-keep class androidx.lifecycle.viewmodel.compose.** { *; }

# Rust BeanShell 的 JNI、反射桥与插件可见接口
-keep class me.yun.bsh.rust.** { *; }
-keep class bshrs.** { *; }
-keep class h.Hchat.hooks.items.script.engine.RustScriptInterpreter { *; }
-keep class h.Hchat.hooks.items.script.engine.RustScriptInterpreter$* { *; }

# Android Xml API 返回系统 XmlPullParser 实现，接口 ABI 不能重命名或收窄
-keep class org.xmlpull.v1.** { *; }

-keep class h.Hchat.hooks.items.script.ScriptPluginRuntime { *; }
-keep class h.Hchat.hooks.items.script.ScriptPluginBridge { *; }
-keep class h.Hchat.hooks.items.script.ScriptFloatingGlassBarHandle { *; }
-keep class h.Hchat.hooks.items.script.ScriptDexKitBridge { *; }
-keep class h.Hchat.hooks.items.script.ScriptWaBridge { *; }
-keep class h.Hchat.hooks.items.script.ScriptAudioBridge { *; }
-keep class h.Hchat.hooks.items.script.ScriptMessageBean { *; }
-keep class h.Hchat.hooks.items.script.ScriptQuoteMsgBean { *; }
# 脚本 Hook ABI：脚本按类名声明拦截参数、并按名字调用 chain 的方法，
# R8 改名或裁剪后 import 解析不到，Hook 会静默不触发。
-keep class h.Hchat.hooks.items.script.ScriptHookChain { *; }
-keep class h.Hchat.hooks.items.script.ScriptPluginRuntime$SendResult { *; }
-keep class h.Hchat.hooks.items.protobuf.ProtobufPacketRuntime$Packet { *; }
-keep class h.Hchat.hooks.api.model.ContactLabelBean { *; }
-keep class h.Hchat.hooks.api.model.WeChatContact { *; }
-keep class h.Hchat.hooks.api.model.WeChatChatroom { *; }
-keep class h.Hchat.hooks.api.model.WeChatMessage { *; }
-keep class h.Hchat.hooks.api.model.WeChatQuoteMsg { *; }
-keep class h.Hchat.hooks.api.model.WeChatImageMsg { *; }
-keep class h.Hchat.hooks.api.model.WeChatVideoMsg { *; }
-keep class h.Hchat.hooks.api.model.WeChatFileMsg { *; }
-keep class h.Hchat.hooks.api.model.WeChatTransferMsg { *; }
-keep class h.Hchat.hooks.api.model.WeChatPatMsg { *; }
-keep class h.Hchat.hooks.api.model.WeChatSnsMedia { *; }
-keep class h.Hchat.hooks.api.model.WeChatSnsPost { *; }
-keep class h.Hchat.hooks.api.model.WeChatSnsLivePhoto { *; }
-keep class h.Hchat.hooks.api.model.WeChatSnsPrepareResult { *; }
-keep class h.Hchat.hooks.api.core.WeChatApis { *; }
-keep class h.Hchat.hooks.api.runtime.WeChatDatabaseApi { *; }
-keep class h.Hchat.dexkit.DexBridgeHolder { *; }
-keep class h.Hchat.dexkit.DexFinder { *; }
-keep class h.Hchat.utils.KavaReflector { *; }
-keep class okhttp3.** { *; }
-keep class okio.** { *; }
-keep class com.alibaba.fastjson2.** { *; }
-keep class me.hd.wauxv.plugin.api.callback.** { *; }
-keep class me.hd.wauxv.data.bean.** { *; }
-keep class me.hd.wauxv.data.bean.info.** { *; }
-keep class me.yun.silk.** { *; }
-keep class me.yun.silk.utils.** { *; }

# Xposed（LibXposed API 102）
-dontwarn io.github.libxposed.annotation.**
-adaptresourcefilecontents META-INF/xposed/java_init.list
-keep,allowoptimization,allowobfuscation public class * extends io.github.libxposed.api.XposedModule {
    public <init>();
}
# 原生 Hooker 由框架反射实例化/调用 intercept；类与签名必须稳定，
# 否则 R8 改名后运行时 Hook 静默失效。
-keep class * implements io.github.libxposed.api.XposedInterface$Hooker {
    <init>(...);
    public java.lang.Object intercept(io.github.libxposed.api.XposedInterface$Chain);
}
-keep class h.Hchat.hooks.core.ModuleRuntime { *; }
-keep class h.Hchat.hooks.core.HostRuntime { *; }
-keep class h.Hchat.ModuleEntry { *; }
-keep class h.Hchat.crash.NativeCrashBridge { *; }
-keep class h.Hchat.crash.CrashExitInfoApi30 { *; }

# Termux 终端：JNI 类的 native 方法按 Java_com_termux_terminal_JNI_* 符号绑定 libtermux.so，
# 类名/方法名一旦被 R8 改名，动态绑定就找不到符号。整包 keep 最稳。
-keep class com.termux.terminal.** { *; }
-keep class com.termux.view.** { *; }
-keepclasseswithmembernames class com.termux.terminal.JNI {
    native <methods>;
}
# 反射注入 native 库搜索路径用到的加载器
-keep class h.Hchat.loader.utils.NativeLibraryLoader { *; }
-keep class h.Hchat.hooks.items.script.agent.ProotTerminalView { *; }
-keep class h.Hchat.hooks.items.script.agent.ProotEnvironment { *; }

# 保留反射访问的微信内部类字段名
-keepclassmembers class * {
    java.lang.String e;
    java.lang.String f;
    java.lang.String h;
    java.lang.String i;
    java.lang.String m;
    java.lang.String d;
}
