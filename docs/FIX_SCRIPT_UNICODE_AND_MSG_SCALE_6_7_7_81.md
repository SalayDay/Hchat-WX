# 6.7.7.80／6.7.7.81：脚本 unicode 转义与「发消息后自己那行变小」

## 一、6.7.7.80：插件里的 Unicode 转义导致加载失败

### 现象

```
[Hchat:Script] 插件加载失败: 日历 EvalError: invalid unicode escape: line 497:39
        if (tag.indexOf("雪") >= 0) return "\uD83C\uDF08";
```

### 原因

Java 编译器在**词法分析之前**就处理了 Unicode 转义，所以用四位十六进制写的 emoji 在
javac 眼里就是真实字符。BeanShell 的解析器没有这一步，遇到该写法直接报
`invalid unicode escape`，导致**整个插件**加载失败（不是某一行失效）。

### 修复

新增 `UnicodeEscapePreprocess`，在预处理管线**最前面**把字面量内的 Unicode 转义换成真实字符：

```java
String unescaped = UnicodeEscapePreprocess.rewrite(source);
String annotations = AnnotationIgnorePreprocess.rewrite(unescaped);
...
```

细节：

- 只处理字符串/字符字面量内部；注释、转义反斜杠（`\\u0041` 这种字面反斜杠）保持原样；
- 支持 Java 允许的重复 `u` 写法；
- 非法十六进制原样保留，不误改；
- 该预处理被 `evalValue`、文件加载、`compileAst` 三条路径共用（都走 `RustScriptSyntaxValidator.preprocess`）。

新增 10 项 JVM 回归（含代理对、多转义、注释、未闭合字面量、非法十六进制等）。

> 踩坑记录：第一版把 `\uXXXX` 写进 Java 注释里，javac 连注释都按转义解析，直接
> "非法的 Unicode 逃逸"编译失败——这恰好证明了这个 bug 的本质。

## 二、6.7.7.81：发消息后右侧自己的头像和气泡变小

### 现象

发出消息后，右侧（自己发的）那一行的头像与内容整体缩小，而且**不会自行恢复**。

### 原因（两处缺陷叠加）

入场动效一开始把整行 `scale` 设成 **0.90**，再动画回到 1.0：

```kotlin
view.scaleX = START_SCALE   // 0.90
view.animate().scaleX(1f)...withEndAction { applyDefault(view) }
```

**缺陷 1：取消时不回调。** `withEndAction` 只在动画**正常结束**时执行，动画一旦被取消
（`animate().cancel()`）就不会跑。发出消息后这一行会被反复重绑/刷新，动画极易被打断，
于是 0.90 就永久留在 View 上。

**缺陷 2：`reset()` 无条件跳过。**

```kotlin
private fun reset(view: View) {
    if (animating.containsKey(view)) return   // ← 一旦回调丢失，这里永远跳过复位
```

标记只在结束回调里清除，回调没来 → 标记永远在 → 之后每次绑定都跳过复位 → **永久缩小**。
右侧自己的消息最容易中招，因为发消息触发的重绑最多。

### 修复

1. `animate()` 开头先 `stopAnimating(view)`，彻底收掉上一轮再开始新的；
2. 结束/取消统一用 `AnimatorListenerAdapter` 接管（`onAnimationEnd` + `onAnimationCancel`），
   不再依赖 `withEndAction`；
3. `animating` 从 `WeakHashMap<View, Boolean>` 改成 `WeakHashMap<View, Long>`（记录开始时间
   `elapsedRealtime`）；
4. `reset()` 增加**兜底超时**：仍在动画中且未超过 `DURATION_MS + STUCK_GUARD_MS`（200+400ms）
   才跳过；超时说明回调已丢失，强制 `stopAnimating` 复位；
5. `restoreAll()` 复用 `stopAnimating`。

这样即使回调因任何原因丢失，最迟 600ms 后也会被下一次绑定纠正回 1.0。

## 验证

- 6.7.7.80：48 套件 / 270 用例通过；APK SHA-256 `ADEA25F06E74B310FB1B42C7E498CA0847EFE2F9207E5C298165CCD7F1E5C7A4`
- 6.7.7.81：48 套件 / 270 用例通过；APK SHA-256 `D0F9BD65E0FFC994B6D305161ACCEF40B78F2A4EE1B4C94B0F05EE04D8991371`
- 两个包签名均与历史一致，**均未真机验证**。

验证点：

- 「日历」插件应能正常加载（不再报 invalid unicode escape），emoji 正常显示；
- 连续发多条消息，右侧头像与气泡应始终保持原始大小；快速上下滚动也不应出现缩小的行。
