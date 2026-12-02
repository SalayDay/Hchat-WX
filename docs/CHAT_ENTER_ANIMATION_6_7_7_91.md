# 消息入场动效重构（6.7.7.91）

## 结论

`chat_message_enter_animation` 从「挂 3 个绑定入口 + 每次都重算」改为「只挂 1 个入口 + 只在
真正的新消息上播放」，动画本身只操作 3 个纯 GPU 属性。开关关闭时整条链路直接放行，不再
做任何判断。

## 变更前的实际开销

用户提供的 6.7.7.84 启动日志（`Hchat_runtime_log_20261201_193136.txt`）第 18 行：

```text
[Hchat:chat_message_enter_animation] 消息入场动效：已挂载
n0#onBindViewHolder(2)、n0#onBindViewHolder(3)、SynchronizedAdapter#onBindViewHolder(3)
（适配器 k），开关 开
```

同一轮绑定会被层层回调 2～3 次，只能靠 `ThreadLocal` 深度计数去重；每次回调还要：

- 通过 `WeakHashMap` 查适配器闸门；
- 反射调用 `getItemCount()`；
- 读 `holder.itemView` 字段；
- 在闸门里做条目数比较。

## 变更点

### 1. 只保留一个绑定入口

`ChatAdapterBindLocator` 仍然按继承链收集候选方法，但动效只用其中一个：

- 优先三参 payload 重载（`RecyclerView` 真正虚分发的入口）；
- 在同类候选里取**声明类继承链最深**的那个（8.0.80 上是
  `SynchronizedAdapter#onBindViewHolder(3)`）。

因此同一次绑定只进一次回调，运行时不再需要深度计数。

### 2. 触发条件

按代价从低到高依次判断，任何一条不满足都只做复位：

| 判据 | 常量 | 说明 |
| --- | --- | --- |
| payload 非空 | — | 局部刷新，不是新消息 |
| 列表不在滚动 | `SCROLL_STATE_IDLE` | 拖动/惯性期间一次反射都不做，只置「滚动脏」 |
| 首屏静默 | `ENTER_WARMUP_MS = 450ms` | 进入聊天页后的批量绑定只对齐基线 |
| 条目数增长 1～3 | `MAX_GROWTH_FOR_INSERT = 3` | 加载历史/清空/重排都不算 |
| 底部两行 | `position >= itemCount - 2` | 未见底不播 |
| 同批只播一次 | 指纹 = 适配器身份 + 条目总数 | 有界 `LinkedHashSet`，保留 50 条 |
| 同 View 防抖 | `DEDUP_WINDOW_MS = 100ms` | 复用 View 不会连播两次 |
| 待播过期 | `PENDING_TTL_MS = 300ms` | 最新一行当时不在屏内就作废 |

滚动停下后会先用 `align()` 重新对齐基线，所以滚动期间到达的消息不会被补播。

### 3. 动画实现

```kotlin
view.animate()
    .alpha(1f).scaleX(1f).scaleY(1f)
    .setDuration(200)
    .setInterpolator(interpolator)   // OvershootInterpolator(0.8f)，进程内单例
    .withLayer()
    .start()
```

起始值直接写在 View 上（`alpha=0`、`scale=0.92`），不碰 `translationY`，不做
`requestLayout()`。复位路径先 `animate().cancel()` 再把四个属性压回默认值。

### 4. 热路径零冗余

- `itemView` 字段、`getItemCount()`、`RecyclerView.getScrollState()` 全部在安装期解析一次，
  绑定期只调用；
- 开关是偏好监听器维护的 `@Volatile Boolean`，不读配置文件；
- 绑定路径没有任何日志、字符串拼接或集合分配；
- 已播放指纹有界（50 条），参与复位的 View 有界（32 个弱引用）。

## 改动文件

- `hooks/items/chatanimation/ChatMessageEnterAnimationFeature.kt`（重写）
- `hooks/items/chatanimation/ChatAnimationBindGate.kt`（新增时间戳、底部两行、滚动脏标记）
- `hooks/items/chatanimation/ChatMessageEnterAnimationSettingsProvider.kt`（说明文案）

## 验证边界

- `ChatAnimationBindGateTest` 的 8 个用例全部通过（底部两行判据是原「末位一行」的超集，
  用例断言不变）。
- 未在手机上实测帧率；`withLayer()` 的实际收益与开销仍需真机确认。
