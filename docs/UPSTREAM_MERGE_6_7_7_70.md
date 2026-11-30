# 上游同步与 fork 推送记录（6.7.7.70）

## 本次做了什么

1. `git fetch upstream`：上游为 `Hchat-dev/Hchat-alt-entry`，拉到新提交 `fed1f77 完善分组修复并补充MIT协议`；
2. 把上游合入本地 `alt-entry`（本地原有 60 个未推送提交）；
3. 解决 3 处冲突，并按本分支的 **LibXposed API 102** 写法移植上游逻辑；
4. 全量测试 + Release 构建通过；
5. 推送到 fork：`origin`（`SalayDay/Hchat-WX`），`96ab27e..71af015`，共 26 个提交。

远端校验：

```
$ git ls-remote origin refs/heads/alt-entry
71af01538413f81d94123d247f7bdfe4fa94093a  refs/heads/alt-entry
$ git rev-parse HEAD
71af01538413f81d94123d247f7bdfe4fa94093a
```

## 上游这次带来的内容

- 新增 `LICENSE`（MIT）；
- `README.md` 调整；
- `DexFinder.java`：`saveCache()` 增加「未完成全量定位就不写快照」的防线；
- `ConversationGroupHomeProjection.kt`：新增 `installModernBindingHook`，让首页增量更新能稳定捕获刷新入口；
- `ConversationGroupRuntime.kt`、`docs/FEATURE_FRAMEWORK.md` 相应更新。

## 冲突与处理

上游这两处代码用的是旧 `XC_MethodHook` 风格，本分支已迁到 API 102（`XposedInterface.Hooker` + `HookRegistry`），**不能原样接受**，否则编不过。处理方式：

| 文件 | 处理 |
| --- | --- |
| `DexFinder.java` | 保留本地 `synchronized` 与更新的缓存版本号（`CACHE_SNAPSHOT_VERSION=4`），把上游的 `!resolvedAll` 防线并入 `saveCache()` |
| `ConversationGroupHomeProjection.kt` | 保留本地 API 102 实现，并把上游的「绑定通知 Hook」改写成 `ModernBindingNoticeHook : XposedInterface.Hooker`，在 updates 循环里先装它再装 `ModernUpdateHook` |
| `docs/FEATURE_FRAMEWORK.md` | 保留本地版本（本地已累积 20+ 篇功能记录，上游仅 5 行改动）；MIT 协议以 `LICENSE` 文件为准 |
| `README.md` / `ConversationGroupRuntime.kt` | 自动合并成功 |

## 构建

- `6.7.7.70 / 6070770`，仅 `arm64-v8a`；
- 46 套件 / 254 用例通过；含 R8 的 Release 构建成功；
- 签名与历史一致；APK SHA-256 `D585AEBE1FBA12964D0BD530DBF61E7DCCACC9EBFB5F89616AFB99BDF80ADB75`。

## 备份

合并前打了本地备份分支 `backup/pre-upstream-merge`（指向 `4dc44fd`），需要回退时可直接切回；该分支未推送。
