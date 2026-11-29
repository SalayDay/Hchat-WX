# 6.7.7.45：美化功能不生效的定位与修复

## 排查方式

三项并行做 APK 逆向（8.0.80，必要时 8.0.76）+ 源码比对，全部以“Hook 是否真的落在运行路径上”为准，不靠面板日志“已挂载”判断成功。

## 1. 消息入场动效

- **根因**：绑定入口本身是对的（`com.tencent.mm.ui.chatting.adapter.k#C0` → `WxRecyclerAdapter#C0` → `qw5/r#h`，`onBindViewHolder` 每次绑定都走），但旧实现用 `WeakHashMap<View,Boolean>` 做了**按 View 实例的永久闩锁**。
- 8.0.80 的 `MMChattingListView#m` 显式 `setItemAnimator(null)` 且 `setRecycledViewPool(new qw5.a(0x32))`，同类型 View 复用池 50 个：新消息几乎必然落在复用过的 View 上，于是被永久跳过，只有首屏第一次绑定会动。
- **修复**：改为“数据语义”判定（`ChatAnimationBindGate`）——只有条目总数增加（≤3 条，单条/连发）且绑定位置是最新一行时才动画；滚动复用、加载历史、撤回/删除一律复位残留的 alpha/translationY/scale，顺带修掉复用残留。一次布局结束会丢弃未兑现的动画机会，避免滚动时才补播。

## 2. 悬浮底栏滑动隐藏

- **根因**：旧实现挂 `androidx.recyclerview.widget.RecyclerView#onTouchEvent`；8.0.80 会话列表 `com.tencent.mm.ui.conversation.recycler.ConversationRecyclerView` **没有重写 `onTouchEvent`**，只重写 `dispatchTouchEvent`，且 DOWN 常被子行消费，拿不到手势起点；另外旧逻辑 `ACTION_UP` 只清状态、从不恢复显隐，一旦隐藏就再也回不来。
- **修复**：改挂该业务类自己的 `dispatchTouchEvent(MotionEvent)`，按手指 Y 位移（`BottomBarScrollGesture`）做收/放，UP/CANCEL 立即弹回；关闭开关或销毁时复位 translationY。

## 3. 全局背景

- **根因**：只挂 `LauncherUI.onResume` 一次性刷 decor，且只清 `android.R.id.content` 一层。8.0.80 切 tab 时 `HomeUI.t(I)`、`MainUI.y0()`、`MoreTabUI.N0()` 会重新 `setBackgroundColor/setBackground` 盖掉，`NewChattingTabUI.h()` 还会 `Window.setBackgroundDrawableResource`；`ChattingUI` 是独立 Activity，进聊天必然丢背景。
- **修复**：改挂微信公共基类 `com.tencent.mm.ui.MMActivity#onResume`（该类在 8.0.80 声明 onResume，584 个直接子类，LauncherUI/ChattingUI 家族都在其下），在页面恢复时应用窗口 + 内容容器背景，并用 `OnGlobalLayout` 复应用；关闭开关恢复原值。遍历有尺寸/深度/宿主 ClassLoader 三重限制。

## 4. 全局字体

- **根因**：只挂 `TextView.setTypeface`。8.0.80 另有 97 处直接 `Paint.setTypeface`（自绘文本完全绕过）；且 `TextView#setTypeface(tf, style)` 内部会再回调单参 `setTypeface(tf)`，把刚拼好的字重/斜体覆盖回裸字体；缓存键只有 `weight*4+style`，不含字体来源，两个 base 会串字形；未导入字体且字重=不调整时直接返回 null（开关开着也无动作）。
- **修复**：挂 `TextView` 两个重载 + `Paint.setTypeface`；加重入保护（两参内部回调不再覆盖）；缓存键改为“字体来源 + 字重 + style”（`GlobalFontPolicy`）；在 `MMActivity#onResume` 时刷新已存在控件（只动不是本功能生成的字体，带遍历上限）；安装日志输出开关/字体/字重，便于区分“没开”和“没生效”。

## 5. 长按菜单磨砂卡片

- **根因**：8.0.80 聊天长按菜单 `ak5.e5` 的 `setBackgroundDrawable` 被重写为“把背景设到内容包装 `ak5.d5`”，旧代码先给 `d5` 设渐变、再 `setBackgroundDrawable(透明)`，渐变当场被擦掉；且真正可见的底是内层 `LinearLayout(0x7f0a5220)` 的 shape（4dp 圆角、`#ff4c4c4c` 实心），外层本来就被它盖住。
- **修复**：先把 popup 自身背景清成透明，再给“最外层有底色的内容视图”换成同色相半透明卡片（16dp 圆角 + 细描边），保存原背景以便关闭时恢复；配色只降不透明度、保留原生色相，避免白底白字（`MenuCardStyle`）。

## 6. 底栏动效与红点（条件生效）

- 结论：**只在“自定义悬浮底栏”开启且样式为悬浮时生效**。它读取的是模块自己的 Compose 底栏配置；原生底栏 `LauncherUIBottomTabView` 的红点走 `x8.g/x8.h`，本功能不作用于原生底栏。
- 另外修掉一个真实缺陷：`CustomBottomBarContent` 里 `remember { ... }` 没有 key，改完设置必须重进页面/重启才刷新；现改为订阅该功能偏好文件，改动即时重建。

## 7. 主题包

- **已定位的确定性断点**：导入直接截断覆盖 FastKV 正在 mmap 的 `.kva/.kvb` 文件；导入后进程内任意一次配置写入都会用旧内存值重写该文件，重启后导入内容也会被冲掉。
- **修复**：导入改为“写临时文件 + 原子 rename”，让旧 mmap 实例写回旧 inode，不再破坏新文件；素材解析增加按 basename 的回退，跨设备路径不同也能找到素材。

## 回归与验证状态

- 新增纯 JVM 回归：入场动画判定（首屏/单条/连发/加载历史/撤回/过期）、滑动收放手势（阈值/抖动/DOWN 丢失/抬手指回位）、菜单卡片配色与圆角、字体策略（字重档位/style 位/缓存键/替换条件/淘汰）、主题包条目与路径策略。
- 全量：**44 套件 / 237 用例 / 0 失败 / 0 错误**；含 R8 的 Release 构建成功。
- 本版仍**未经真机确认**：全局背景/字体、入场动效、悬浮底栏、菜单卡片、主题包的实际观感都需要安装后逐项验证；底栏动效与红点只会在自定义悬浮底栏下可见。
