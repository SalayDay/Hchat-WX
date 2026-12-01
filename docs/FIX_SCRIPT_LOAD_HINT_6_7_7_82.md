# 6.7.7.82：插件加载失败给出可操作的迁移提示

## 背景

上一条日志里两类失败都是插件写法问题，但**报错信息完全无法指导修改**：

```
[Hchat:Script] [彩虹字体] 全局 TextView.setText Hook 失败: Attempt to resolve method: hookAfter() on undefined variable or class name: hookAfter
[Hchat:Script] 插件加载失败: 日历 EvalError: invalid unicode escape: line 497:39
```

前者看不出"旧 Hook API 在 API 102 迁移时已被移除"，后者看不出"该改写成真实字符"。
文档里虽然有迁移对照表（`SCRIPT_PLUGIN_API.md` 的「从旧脚本迁移」），但加载失败时用户
根本不会去翻文档，也未必知道该翻哪一节。

## 改动

`ScriptPluginRuntime` 新增 `migrationHint(throwable)`：把异常链上的消息拼起来做关键字匹配，
命中时补一条**修复提示**，追加在原有的加载失败日志后面：

| 命中关键字 | 提示 |
| --- | --- |
| `hookAfter` / `hookBefore` / `hookReplace` / `MethodHookParam` | 旧 Hook API 已移除：改用 `hook(member, "函数名")` + `Object 函数名(ScriptHookChain chain)`，before 逻辑写在 `chain.proceed()` 之前、after 写在之后 |
| `invalid unicode escape` / `illegal unicode escape` | 脚本里不要用 Unicode 转义写字符，直接写真实字符（如 emoji 本身） |

同时把这条提示写进插件目录的 `log.txt`（用户排查时看的是这个文件，不是 LSPosed 日志）。

原则：**只补充，不吞异常**——原始异常信息与堆栈照旧保留。

## 验证

- 48 套件 / 270 用例通过；含 R8 的 Release 构建成功；
- `6.7.7.82 / 6070782`，签名与历史一致；
- APK SHA-256 `BDFE98B999B94168A9235C95FFA569C279A79B30B07B29B395A1B8A08F213C67`；
- **未真机验证**。可验证点：重新加载「彩虹字体」/「音乐播放器」后，日志末尾应多出
  `| 修复提示：旧 Hook API 已移除…`。

## 仍需用户侧完成的部分

模块不会自动改写插件脚本——那是用户自己的文件，静默修改风险很高。这两类问题需要：

1. **`hookAfter` 类**：按 `SCRIPT_PLUGIN_API.md` 的对照表把插件改写成 `hook + ScriptHookChain`；
2. **`\uXXXX` 类**：6.7.7.80 起模块已能在预处理阶段自动转换，**无需改插件**。

也就是说：「日历」插件的 unicode 问题已由模块自动解决；`hookAfter` 那两个插件仍需改写脚本。
