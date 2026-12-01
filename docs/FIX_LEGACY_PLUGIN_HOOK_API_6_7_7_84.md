# 6.7.7.84：旧脚本插件 Hook API 兼容层（仅插件，不写入开发文档）

## 需求边界

用户明确要求：

- **只增加插件侧适配**，让历史插件不必改写就能跑；
- **不写入插件开发文档**（不把它当推荐写法推广）；
- **模块自身与其它 API 继续使用 LibXposed API 102**。

## 为什么旧插件会失败

旧版 `ScriptPluginBridge` 直接 `import de.robv.android.xposed.XC_MethodHook` /
`XposedBridge` / `XposedHelpers`。这些是**外部 Xposed 框架**的类，本工程从未自带；
迁移到 API 102 后模块只 `compileOnly(io.github.libxposed:api:102.0.0)`，工程里没有任何
`de.robv` 包。脚本一旦写 `hookAfter(...)`，BeanShell 连名字都解析不到，报的正是：

```
Attempt to resolve method: hookAfter() on undefined variable or class name: hookAfter
```

## 实现（三层，全部只服务于脚本插件）

### 1. 兼容占位类型 `de.robv.android.xposed`

| 类 | 作用 |
| --- | --- |
| `XC_MethodHook` / `XC_MethodHook.MethodHookParam` | 旧脚本里的类型声明与强转目标；携带 `method` / `thisObject` / `args` / `getResult` / `setResult` / `hasThrowable` / `getThrowable` / `setThrowable` |
| `XposedBridge` | 只保留 `log(...)`，转发到脚本日志 |

`MethodHookParam` 内部用 `hasResult()` 区分「宿主返回值（`seedResult`）」与
「脚本显式覆盖（`setResult`）」，否则 `hookAfter` 会把原返回值误判成脚本改过。

### 2. 适配器 `ScriptLegacyHookCompat`

把旧三件套翻译到 API 102 拦截链：

| 旧 API | 适配方式 |
| --- | --- |
| `hookBefore(m, cb)` | 先跑脚本回调；脚本 `setResult` 过就短路，否则带（可能被改过的）`args` 放行 |
| `hookAfter(m, cb)` | 先 `chain.proceed()` 拿返回值（或捕获异常），再跑回调；脚本 `setResult` 可覆盖 |
| `hookReplace(m, fn)` | 只跑回调，用其返回值替换原方法，不 proceed |

句柄复用 `ScriptHookRegistry` 的按 pluginId 记账逻辑（新增 `installHooker`），
插件卸载/重载/加载失败时统一回收，不会泄漏原生 HookHandle。

**能力差异（如实标注）**：

- `setThrowable` 只记录、不注入——API 102 不允许主动注入异常，适配器会**一次性**写日志说明；
- 脚本回调抛异常按 PROTECTIVE 语义放行原方法，不让插件异常打断宿主。

### 3. 脚本前导声明与类解析

- 在脚本 preamble 里补 `import de.robv.android.xposed.XC_MethodHook;` /
  `XposedBridge;`，以及三个全局函数：
  ```java
  Object hookBefore(Member member, Consumer callback) { ... }
  Object hookAfter(Member member, Consumer callback) { ... }
  Object hookReplace(Member member, Function callback) { ... }
  ```
- `de.robv.*` 在**模块自己的包**里，宿主 ClassLoader 看不到，因此额外
  `addClassLoader(模块 ClassLoader)`（包在 `runCatching` 里，失败不影响插件加载）。
- `proguard-rules.pro` 加 `-keep class de.robv.android.xposed.** { *; }`。
  已用 mapping 验证未被改名：
  ```
  de.robv.android.xposed.XC_MethodHook -> de.robv.android.xposed.XC_MethodHook:
  de.robv.android.xposed.XC_MethodHook$MethodHookParam -> de.robv.android.xposed.XC_MethodHook$MethodHookParam:
  de.robv.android.xposed.XposedBridge -> de.robv.android.xposed.XposedBridge:
  ```

## 明确没做的事

- **没有**改 `SCRIPT_PLUGIN_API.md` / `script_plugin_agent_guide.md` / `ScriptPluginAgentPrompt`
  里的任何表述，新插件仍按 `hook + ScriptHookChain` 生成；
- **没有**把兼容层挂到模块自身的 Hook 路径上，模块代码依旧只走 `HookRegistry.hook(...)`；
- **没有**恢复 `XposedHelpers`（旧插件用 `findClass` 已能替代，且恢复它会扩大兼容面）。

## 验证

- 49 套件 / **277** 用例通过（新增 7 项 `LegacyHookParamTest`：seed/override 区分、
  null 覆盖、宿主异常可见、脚本 setThrowable 可区分、args 可改、method 字段可赋值）；
- 含 R8 的 Release 构建成功；`6.7.7.84 / 6070784`，签名与历史一致；
- APK SHA-256 `A144F36795F82162CA41E96FA7824583EFDBE918E34850A59F638E9B70F241F0`；
- **未真机验证**。验证点：重新加载「彩虹字体」「音乐播放器」，`Attempt to resolve method:
  hookAfter()` 应消失；对应 Hook 生效，日志出现 `[旧API]` 前缀的安装/异常记录。

## 已知边界

- 旧插件若用了 `XposedHelpers.*`（改字段、调方法、找类），仍需改用模块既有的
  `findClass` / `getField` / `invokeMethod`——这部分不在本轮兼容范围；
- `hookAllMethods` 之类的批量 Hook 未提供，需要时按 `firstMethod` 逐个安装。
