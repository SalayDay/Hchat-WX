# 6.7.7.72：聊天分组新增「首页长按快捷分组」开关（默认关闭）

## 需求

聊天分组设置页加一个按钮，对应「微信首页长按会话 → 快捷分组」这个功能，且**默认关闭**。

## 现状与原问题

分组长按菜单（`MENU_ITEM_ID = 0x48434752`，标题「聊天分组」）原本只受「聊天分组」总开关控制：

```kotlin
if (!ConversationGroupStore.isEnabled(activity)) return outcome
```

也就是说，只要开了聊天分组，每个会话的长按菜单里就**必然**多出一项。属于"默认改了原生菜单"，用户希望它可关、且默认关。

## 改动

1. **存储**（`ConversationGroupStore`）
   - 新增 `KEY_QUICK_MENU = "quick_menu_enabled"`、`DEFAULT_QUICK_MENU = false`；
   - 新增 `isQuickMenuEnabled(context)` / `setQuickMenuEnabled(context, Boolean)`。
2. **注入点**（`ConversationGroupRuntime.ConversationMenuHook`）
   - 在总开关之后追加一次快捷开关判断，关闭时**完全不往长按菜单里塞入口**（不是塞了再隐藏）。
3. **点击兜底**（`ConversationMenuClickHook`）
   - 打开快捷弹窗前再查一次开关：若弹窗还开着时被关掉，点击不再弹分组面板。
4. **设置页**（`ConversationGroupListPage`）
   - 新增「首页长按快捷分组」`SwitchRow`，紧随「聊天分组」开关；
   - 摘要随状态变化：开启=「长按首页会话可直接选择分组」，关闭=「长按首页会话不会弹出分组菜单」，总开关关闭时提示「先开启聊天分组后生效」；
   - `ConversationGroupSettingsUi.Page` 增加对应状态与写入。

## 验证

- 46 套件 / 260 用例通过（本次未新增用例，改动为开关接线）；
- 含 R8 的 Release 构建成功；`6.7.7.72 / 6070772`，签名与历史一致；
- APK SHA-256 `96DA25480E336DA0E38A7AD5B9B35E020730D0F8E7EEB5450C0B6910E476A546`；
- **未真机验证**：需要确认「默认关闭时长按会话没有『聊天分组』项」「打开后长按出现并可用」。

## 说明

默认值刻意取 `false`：这属于改动微信原生菜单的功能，遵循项目里"默认不动原生界面"的既有取向（与置顶胶囊化默认关闭一致）。老用户此前已习惯的那一项，需要手动打开。
