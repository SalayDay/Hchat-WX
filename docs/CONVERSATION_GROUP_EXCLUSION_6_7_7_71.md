# 6.7.7.71：分组选择器排除「已属于其它分组」的会话

## 现象

创建分组 A → 把「群聊1」拉进 A → 再创建/编辑分组 B，在 B 的选择与搜索里**仍然能看到「群聊1」**。

## 根因

底层存储本来就是**独占归属**：

```kotlin
// ConversationGroupStore.setConversationGroups
val retained = group.conversationIds.filterNot(normalizedTalkers::contains)
// 目标分组追加，其它分组一律移除
```

也就是说：在 B 里选中「群聊1」后，它会**从 A 里被静默移除**。但选择器的候选列表只过滤了「当前分组的会话」，没有过滤「其它分组的会话」，于是用户能看到、能选，选完发现 A 里那条不见了——表现就是“分组串了/重复了”。

## 修复

新增纯判定对象 `ConversationGroupOwnership`（不引用 Android 类型，可 JVM 回归），规则：

| 分组 | 是否排除 |
| --- | --- |
| 目标分组自身 | 不排除 |
| 目标分组的**祖先**分组 | 不排除（子分组天然继承上级分组的会话） |
| 其它分组（兄弟、以及其它子分组） | **排除** |
| 虚拟会话（`wxid_hchat_group_*`）、空串 | 忽略 |

接入两处候选列表：

1. **首页长按菜单 → 添加到当前分组**（`ConversationGroupMenu.addConversations`）；
2. **设置页分组编辑 → 选择分组会话**（`loadConversationGroupOptions`，搜索与筛选都基于这份候选）。

顺带说明：设置页原本会给这类会话显示 `已在：A` 的提示；现在它们不再出现，这段提示自然失效（保留不报错）。

## 为什么单独建对象

最初把判定放进 `ConversationGroupRuntime`，JVM 测试直接抛 `ExceptionInInitializerError`——该 `object` 初始化会触碰 Android 依赖。抽成独立的纯对象后既能回归，也避免测试为了一个集合运算去初始化整个运行时。

## 验证

- 新增 6 项回归：其它分组被排除、本分组保留、祖先保留、兄弟仍排除、虚拟/空串忽略、空列表安全；
- 全量：**46 套件 / 260 用例 / 0 失败**；含 R8 的 Release 构建成功；
- `6.7.7.71 / 6070771`，签名与历史一致；APK SHA-256 `E10A9B5D7527928E78591E792F17AAFCB4B53710CD86384506559DF818B9B6DD`；
- **未真机验证**：需要按“建 A → 拉入群聊1 → 建 B → 在 B 里搜索群聊1”的路径确认它不再出现。
