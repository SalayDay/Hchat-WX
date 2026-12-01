# 6.7.7.79：聊天页独立沉浸（不再依赖「全局背景」）

## 之前的限制

聊天页要等「全局背景」开着、且背景图存在，才会走沉浸分支：

```kotlin
val immersivePage = globalBackgroundActive()   // 需要开关 + 图片都存在
...
applyTitleScrim(activity, decor, pageColor)    // 无差别铺同色渐变
if (immersivePage) { hideChatWallpapers(...) }
```

两个后果：

1. 没开全局背景时，聊天页只是"顶栏被涂了页面底色"，没有真正的沉浸；
2. 铺的同色渐变会**盖在壁纸上方**，即使开了全局背景，顶部也是一条死板色带，而不是壁纸自然过渡。

## 改成独立沉浸

聊天页单独识别并走另一套处理：

```kotlin
val chatPage = isChattingPage(activity, decor)
applyStatusBar(activity, pageColor)       // 状态栏取壁纸/内容真实颜色
if (!chatPage) applyTitleScrim(...)       // 其它页面照旧铺遮罩
if (globalBackgroundActive()) {           // 全局背景只管“是否隐藏壁纸”
    if (chatPage) hideChatWallpapers(...)
    ThemeViewSurfaces.clearOpaqueBackdrops(...)
}
```

具体行为：

| 页面 | 状态栏 | 标题栏 | 壁纸 |
| --- | --- | --- | --- |
| 聊天页 | 取壁纸真实颜色（像素采样） | 清底、**不铺遮罩**，让壁纸透上来 | 保留；开「全局背景」才隐藏 |
| 首页/联系人/设置等 | 取内容真实颜色 | 清底 + 铺同色渐变 | 无壁纸 |

识别方式（`isChattingPage`）：Activity 类名以 `com.tencent.mm.ui.chatting.` 开头，或视图树里出现
`ChattingImageBGView` / 类名含 `ChattingUI`、`ChattingLayout`。

日志会写明走了哪套：

```
聊天沉浸式：ChattingUI 命中标题栏/输入面板 1/1 个；状态栏已按聊天页独立沉浸（#2b2b2b，取色=pixel@210）；标题遮罩=跳过（让壁纸透出）；页面背景层=保留（全局背景未开启）
```

## 验证

- 46 套件 / 260 用例通过；含 R8 的 Release 构建成功；
- `6.7.7.79 / 6070779`，签名与历史一致；
- APK SHA-256 `7843BF36A3E4A6D2E06A481257942F04F2031ACF4D7F4AD10D029BFBB0944AA6`；
- **未真机验证**。验证点：不开「全局背景」进聊天页，状态栏应与壁纸顶部同色、顶栏无死板色带；
  日志出现 `状态栏已按聊天页独立沉浸` 与 `标题遮罩=跳过`。

## 已知边界

- 状态栏取的是**标题栏下方 6px 处的壁纸像素**。如果壁纸在该处正好是浅色，而状态栏区域壁纸更深，仍会有轻微差异；要完全一致需要把状态栏区域也纳入渐变压暗，那会牺牲壁纸亮度，本轮按"取真实色"处理。
- 采样走软件渲染（4×1 位图）。壁纸若由硬件层绘制可能采不到，此时回退到旧启发式，日志会显示 `取色=content:…` / `theme` / `fallback`。
