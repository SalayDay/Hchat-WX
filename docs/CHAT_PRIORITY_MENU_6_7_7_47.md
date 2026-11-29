# 6.7.7.47：优先级的长按菜单入口

## 回答

之前那版**只有设置页**，长按会话没有入口。本版补上：在微信首页会话列表里长按某个会话，菜单里会多一项 **「设为优先」**；已设置过的会话显示 **「取消优先」**。点选后立即写入模块本地配置并提示结果。

## 依据（8.0.80 / 8.0.76）

- 首页会话列表的长按菜单在 8.0.80 **仍是经典 `onCreateContextMenu(ContextMenu, View, ContextMenuInfo)` 路径**：RecyclerView 只是通过 `Lip5/j0` 把手势转发给同一个 `ConversationLongClickListener`，再交给 `MMPopupMenu` 回调 `onCreateContextMenu`。
- 被长按的会话用户名由长按方法写入 listener 的 public String 字段（8.0.80 是 `x3.g`，8.0.76 是 `r3.g`），菜单创建是**同步**调用的，所以在创建 Hook 里读到的就是当前这一条。
- 菜单项点击由同一 listener 字段里的回调对象分发（8.0.80 `v3.onMMMenuItemSelected`，8.0.76 `p3`）。自己加的 item id 必须自己接，原生默认分支什么都不做。
- 注意：RecyclerView 路径下长按回调的第 1 个参数（AdapterView）是 `null`，不能使用；菜单 `add()` 的 `order` 参数在微信实现里不参与排序。

8.0.76 的类名是另一套（`r3`/`p3`），所以实现只依赖 `"headercount:%d, postion:%d"` 这个稳定字符串锚点与方法形状，不写死混淆类名。

## 实现

- 复用仓库已有的 `ConversationMenuLocator`（与「快捷设置备注和标签」同一个入口）定位创建方法，在 `chain.proceed()` 之后向菜单追加自己的项；
- 会话用户名从 listener 的 String 字段里取，并用 `contacts.isFriend/isGroup` 双重校验，避免把别的字符串当成会话；
- 菜单项 → 用户名的绑定放在 `WeakHashMap`，另留一个“本次长按会话”兜底，点击时优先用绑定；
- 点击回调只认自己的 item id，其他 id 一律 `chain.proceed()`；切换成功后写配置、提示「已设为优先，返回首页刷新后生效」或「已取消优先」；
- 关闭功能开关时不注入菜单项，原生菜单保持原样。

## 已验证 / 未验证

- 静态证据：创建入口、点击分发、用户名来源、菜单容器（`ContextMenu`，`add` 返回 `MenuItem`）均已从 8.0.80 与 8.0.76 取证。
- 本版**尚未真机验证**长按菜单是否出现、点选是否切换。若长按看不到该项，请看日志：
  - `优先级：首页分页入口 N 个、长按菜单 已挂载/未命中` —— 未命中说明创建方法没定位到；
  - `[Hchat:ChatPriority] 会话长按菜单已加入「…」：<username>` —— 出现说明菜单注入成功；
  - `[Hchat:ChatPriority] 长按菜单切换成功：…` —— 出现说明点击生效。
- 设置页仍然保留，两条入口写的是同一份配置；设置页里仍可查看位次与移除。
