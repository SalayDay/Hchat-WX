# 6.7.7.73：耗电与运行内存审计（本轮修复）

## 审计方法

按"谁会在后台周期性醒来 / 谁会长期持有对象"逐项排查：

| 检查项 | 结果 |
| --- | --- |
| WakeLock 持有 | 仅保活功能，默认关闭（`DEFAULT_ENABLE=false`），且带 12 小时兜底超时 |
| AlarmManager | 仅定时任务功能使用，按需设置并在完成/取消时撤销 |
| 传感器 / 前台服务 | 无模块自建传感器；前台服务只在保活开启时启动 |
| 周期任务 | 链接解析清理 30 分钟一次；碎片库轮询 1.2s/15s 自适应；朋友圈自动刷新默认关闭 |
| 线程创建 | 多为单线程执行器（首次任务才建线程），未见每事件新建线程 |
| 缓存上限 | 已在前几版收敛（头像/通知/群退/实名尾缀/AI 上下文） |

## 本轮修掉的两处

### 1. 卡顿采样线程：关掉异常捕获时仍每 10 秒唤醒主线程

`CrashReportRuntime.prepare()` 无条件安装 `MainThreadStallWatchdog`：

```kotlin
MainThreadStallWatchdog.install(crashDir)   // 与 captureEnabled 无关
```

它是一条常驻线程，每轮向主线程 post 一个空消息、再 `sleep(3000)` + `sleep(7000)`——**每秒级唤醒 → 省电模式下白白阻止 CPU 进入更深休眠**。而它的产物只在生成崩溃报告时被读取，报告本身又要求「异常捕获」打开。

**修复**：

- 只在 `captureEnabled` 为真时安装；
- `install()` 里补一次安装（覆盖"上次准备时关着、这次打开"的路径），否则先关后开的用户永远拿不到卡顿证据。

### 2. 进退群监控：每条 HandlerThread 的生命周期

6.7.7.64 把预加载挪到了 `Hchat-GroupLeave` 专用线程，但那是**在构造函数里**创建的：

```kotlin
private val worker = Handler(android.os.HandlerThread("Hchat-GroupLeave").apply { start() }.looper)
```

问题有二：

- 只要构造 Runtime 就起线程，哪怕预加载不跑（未开群退监控、或 DexReady 未到）；
- 功能热重载会重新构造 Runtime，**旧线程从不退出**——反复重载就是一条条泄漏的后台线程，各自还占着 Looper 的 MessageQueue。

**修复**：

- 改为懒创建（首次 `worker` 访问才起线程），并记录线程引用；
- 新增 `release()`：清空 `memberSnapshots` / `memberNameCache` / `observedMemberNames` / `pendingInviteDetails` / `recentInserts` / 预热标记，并 `quitSafely()`；
- `GroupLeaveMonitorFeature.onFeatureDestroy` 调用 `release()`，且 `preloadSnapshots()` 在已释放后直接返回。

## 验证

- 46 套件 / 260 用例通过；含 R8 的 Release 构建成功；
- `6.7.7.73 / 6070773`，签名与历史一致；
- APK SHA-256 `D50E564DEDBC69F364DB5768F9EA2FF321052E29B55F71DB9E7EAA5D5DAA609D`；
- **未真机验证**。建议对比：关闭「异常捕获」后静置，`dumpsys batterystats` 里微信的唤醒次数应下降；反复开关模块后线程数（`/proc/<pid>/task`）不应持续增长。

## 未做与已知边界

- **多个功能各自持有单线程执行器**（约 10 处）。它们是"首任务才建线程、之后常驻"，空闲线程开销很小；统一成一个共享池需要逐个确认任务隔离性与取消语义，风险高于收益，本轮不动。
- 保活功能（WakeLock / 前台服务 / 看门狗 / 根放行）默认全关，开启后本身就会显著增加耗电——这是功能语义，不是缺陷。
