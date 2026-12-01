# 6.7.7.75：修复红包规则模板吞掉全局关键字/名单

## 现象

抢红包的「关键字过滤」不生效：设置了关键词（含「只在包含关键词时抢」/「包含关键词不抢」两种模式），实际仍按默认行为抢或不抢。

## 根因

过滤逻辑读的是**有效规则**（`RedPacketEffectiveRule`），而有效规则由规则模板转换而来：

```kotlin
// RedPacketRuleConfig.toEffective —— 修复前
skipSelf = skipSelf,
listMode = 0,          // ← 名单被硬编码清空
whitelist = "",
blacklist = "",
keywordMode = keywordMode,
keywords = keywords,
```

两个问题：

1. **名单被直接丢成 `0/空串`**：只要启用了模板（哪怕模板没配名单），白名单/黑名单整体失效。
2. **关键字只取模板自己的值**：设置页写的是**全局** `hb_kw_mode` / `hb_keywords`（`MiuixSettingsPageSections` 里保存），而模板里这两项通常是空的。于是 `keywordMode=0`，`RedPacketFilter` 的判定：

```kotlin
if (rule.keywordMode == 1 && !containsKeyword(...)) return "未包含指定关键词"
if (rule.keywordMode == 2 && containsKeyword(...)) return "包含屏蔽关键词"
```

两个分支都进不去 → 关键词形同未配置。这也解释了为什么"只有关键字不生效、其它（延迟、跳过自己）都正常"。

## 修复

`toEffective` 改成"**模板未配置的项继承全局设置**"：

```kotlin
listMode = if (listMode == 0 && whitelist.isBlank() && blacklist.isBlank()) legacy.listMode else listMode,
whitelist = whitelist.ifBlank { legacy.whitelist },
blacklist = blacklist.ifBlank { legacy.blacklist },
keywordMode = if (keywordMode == 0 && keywords.isBlank()) legacy.keywordMode else keywordMode,
keywords = keywords.ifBlank { legacy.keywords },
```

语义：模板里显式配了就用模板的；留空则回落到全局。这样两种入口（全局设置 / 规则模板）都不会互相吞掉配置。

## 验证

- 46 套件 / 260 用例通过；含 R8 的 Release 构建成功；
- `6.7.7.75 / 6070775`，签名与历史一致；
- APK SHA-256 `1058BE2052FEA3886E0E307B9D9AA0CA69A21E616BC3DA3CB3AC025FBDAFDF77`；
- **未真机验证**。验证方式：全局设「只在包含关键词时抢」+ 关键词，发一个不含关键词的红包，日志应出现
  `实时检查忽略: 未包含指定关键词` 或 `红包: … 忽略: 未包含指定关键词`。

## 需要你确认的一点

修复后，**模板留空 = 继承全局**。如果你希望"模板留空 = 明确关闭该过滤"（即模板完全独立），告诉我，我改成在模板里加一个显式「已配置」标记而不是靠空值推断——那样需要跟设置页一起改，改动面更大。

## 顺带说明

关键字匹配只比对红包 XML 里的文本字段（`wishing`、`memo`、`remark`、`sendertitle`、`description`、`des`），不是整段 XML；关键词之间用 `|`、`,`、`，` 或换行分隔。若你填的是空格分隔，会被当成一个整体关键词——这也是"看起来不生效"的常见原因之一，值得顺便确认。
