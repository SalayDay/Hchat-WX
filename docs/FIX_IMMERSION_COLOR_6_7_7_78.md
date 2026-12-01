# 6.7.7.78：沉浸式取色改为真采样，修「顶栏与下面不是一个色」

## 现象

只有首页、联系人页、设置页的顶栏被沉浸，且**顶栏与下方内容颜色不一致**（顶部一条明显色带）。

## 原因：取色方式本身不可靠

原实现是"找面积最大的不透明背景视图"：

```kotlin
val color = (view.background as? ColorDrawable)?.color ?: return@traverse
if (area > bestArea) { bestArea = area; best = color }
```

日志也印证了这一点：

```
状态栏与标题栏已按页面底色沉浸（#ededed，取色=content:FirstScreenFrameLayout:id=2131374643）
```

它取到的是 `FirstScreenFrameLayout` 的 `#ededed`，而用户真正看到的列表底色往往由**更内层的列表容器**决定，或者是多层的叠加效果。于是状态栏/标题遮罩画的是 `#ededed`，下方内容是另一个颜色 —— 中间必然出现断层。

"最大面积 + ColorDrawable"这个启发式永远只是猜测，猜错就出断层。

## 修复：直接采样真实像素

新增 `sampleContentColor()`：

1. 先找标题栏容器的屏幕底部（复用 `ThemeSurfacePolicy.classifyChatBar`）；
2. 在它下方 6px 处，把 `decor` 渲染成 **4×1 位图**（`canvas.translate` 把目标行移到 y=0，由 Skia 按 clip 丢弃大部分绘制）；
3. 读该行像素作为页面底色；读不到不透明色就回退原启发式。

日志会变成 `取色=pixel@<y>`，一眼能看出是真采样还是回退。

### 成本控制

- 每个 Activity **每次停留只采一次**（`sampledColors`，`WeakHashMap<Activity, Int>` 缓存），后续布局回调直接复用；
- `restore()` 时清除该缓存，页面换主题/背景后下次进来会重新采；
- 采样失败（`runCatching`）自动回退旧逻辑，不会因绘制异常影响沉浸本身。

## 验证

- 46 套件 / 260 用例通过；含 R8 的 Release 构建成功；
- `6.7.7.78 / 6070778`，签名与历史一致；
- APK SHA-256 `EE2E799AB87701800693F8008137D95C96C2AED8044387F7E8F7CCF4CA66FEC5`；
- **未真机验证**。验证方式：进首页/联系人/设置页，日志应出现 `取色=pixel@…`，且顶部不再有色带。

## 已知边界

- 若页面在硬件层（`SurfaceView`/纹理）上绘制内容，软件渲染采样可能读到空白，此时会回退到旧启发式（日志显示 `取色=content:…` / `theme` / `fallback`）。看到回退字样就说明该页仍是猜色，需要另行处理。
- 采样发生在 `onResume` 的那次 `applyTo`；页面在停留期间动态换色（如切换深色模式）不会自动重采，重新进入页面才会。
