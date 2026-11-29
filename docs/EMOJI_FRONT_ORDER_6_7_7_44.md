# 6.7.7.44：把新表情移到面板首位

## 6.7.7.43 日志的定性结果

```text
[AddEmoji] stage=plan ... existing=Snapshot(catalog=81, state=0, temp=0, order=1001, reserved4=0)
           file=FileSnapshot(exists=true, length=56516, md5=一致)
[AddEmoji] 表情重排序接口未定位，跳过移首位: 表情接口 emoji_reorder_v1 不能唯一定位(2):
           public boolean wh5.l.n4(int,java.util.List), public boolean wh5.l.v4(int,java.util.List)
[AddEmoji] stage=panel_cache_invalidate ok target=public void tr.u.l(boolean)
[AddEmoji] stage=panel_source total=951 contains=true position=948 row=Snapshot(...)
[AddEmoji] stage=panel_post type=1 hasListener=true
[AddEmoji] stage=verified ...
```

结论非常明确：

1. 面板数据源（`select * from EmojiInfo where catalog=81 ... order by reserved3 asc`）**包含这条表情**，`contains=true`；
2. 但它位于 `951` 条里的第 `948` 位——`reserved3 = max+1` 追加到末尾；
3. 面板只展示一定数量（原生 `if (i >= 展示上限) break`），排在末尾因此不可见；
4. 6.7.7.43 想调原生“移到首位”时被两个同签名方法（`n4` 与 `v4`）卡住，定位器拒绝歧义。

## 选择 n4 的证据

8.0.80 里两个 `(int, List)boolean` 候选：

- `n4` 被 `com.tencent.mm.plugin.emoji.ui.EmojiAddCustomDialogUI`（`x7`、`onSceneEnd`）在“添加自定义表情成功”后调用，正是“移到首位”；
- `v4` 被同步/网络链路（`ds.v0.call`、`j82.h.onGYNetEnd`）调用，属于服务端下发更新，不能用于本地新增。

因此定位规则改为：**只取“添加自定义表情界面”里调用的那个同签名方法**，而不是按签名全表扫描后接受歧义。

## 修复

1. 重排序方法按调用者定位：遍历 `EmojiAddCustomDialogUI` 的所有方法的 invokes，筛出声明类 == 当前存储类、实例、`(int, List)boolean` 的唯一目标；结果按 runtimeKey 缓存。
2. 保存并回读校验通过后执行 `n4(0, [md5])`，与原生一致地把新表情移到首位并重排 `reserved3`。
3. **兜底**：若该原生方法仍不可用或返回非 true，则把本行 `field_reserved3` 写成 `0` 并重新 `update`（原生字段写入 + 原生更新通知），`order by reserved3 asc` 下同样排到最前。
4. 顺序为：final 校验 → 移到首位 → 缓存失效 → 面板数据源自检 → 面板切标签；任何一步失败都只记录，不把已保存的表情判成失败。
5. `stage=panel_reorder ok native=true/false ...` 与 `stage=panel_source ... position=...` 会继续输出，便于下次日志直接确认位次。

## 真机验证结果（2026-11-29）

安装 6.7.7.44 后重测，同一张图（`md5 9f56e680…`）保存日志：

```text
[AddEmoji] stage=plan ... existing=Snapshot(catalog=65, state=0, temp=0, order=1001, ...)
           file=FileSnapshot(exists=true, length=56516, md5=一致, encrypted=false)
[AddEmoji] stage=panel_reorder ok native=true result=true md5=9f56e680...
[AddEmoji] stage=panel_cache_invalidate ok target=public void tr.u.l(boolean)
[AddEmoji] stage=panel_source total=892 contains=true position=0
           row=Snapshot(catalog=81, ..., order=1, reserved4=0)
[AddEmoji] stage=panel_post type=1 hasListener=true
[AddEmoji] stage=verified ...
```

用户确认：**收藏表情面板已能看到该表情，强停重启微信后依然存在。**

同时暴露出一个此前未注意的事实：保存前该行的 `catalog` 是 **65**（不是 81）。也就是说微信自己曾把这条自定义表情改成 65，而面板自定义列表只查 `catalog=81`，这解释了为什么它在数据库里存在却长期“消失”。本模块保存时会把 catalog 写回 81 并移到首位，因此重新保存即可恢复。

若后续再出现同类旧表情不可见，用长按该图片重新保存一次即可触发同样的修复（走 `AlreadyExists` 分支也会校正 catalog、移到首位并刷新缓存）。

## 边界

- 本次真机只验证了“重新保存后可见且重启仍在”；未验证其它版本、未删除/迁移用户既有表情数据、也未批量修复所有历史 catalog=65 的旧行。
- 展示上限的具体数值仍未从代码中取出；本版通过把新表情放到 `position=0` 规避了该限制。
- 重排会改写多行 `reserved3`，与原生新增行为一致；兜底写 `0` 的行为在真机这次未触发（native=true）。
- 6.7.7.40～43 的调试入口、日志导出、缓存失效、候选路径与红包/防撤回修复全部保留。
