# 6.7.7.43：面板排序与数据源自检

## 6.7.7.42 日志结论

```text
[AddEmoji] stage=plan md5=9f56e680... existing=Snapshot(catalog=81, state=0, temp=0,
           order=1001, reserved4=0) file=FileSnapshot(exists=false)
[AddEmoji] stage=panel_cache_invalidate ok target=public void tr.u.l(boolean)
[AddEmoji] stage=panel_post type=1 hasListener=true
[AddEmoji] stage=verified ...
```

- 缓存失效这次真的调到了（`tr.u.l(boolean)`），说明 6.7.7.42 的定位修复有效。
- 但该行的文件在本次保存前**不存在**（`exists=false`）：6.7.7.40 曾记录同一 md5 的文件存在且长度/MD5 一致，说明期间被清理或路径变化；本次已重新写入并通过校验。
- 排序位仍是 `order=1001`（`reserved3 = max+1`，即排在自定义列表最后）。原生新增后会调用重排接口把该 md5 **移到首位**，我们此前没有这一步。

## 本次改动

1. **移到首位**：保存并回读校验通过后，调用原生重排接口 `(int, List)boolean`（`n4(0, [md5])`，等价于“把该 md5 移到 position 0 并重排 `reserved3`”）。接口按“声明类 == 存储类、实例、参数 `(int, List)`、返回 boolean”定位，并按 runtimeKey 缓存；定位或调用失败只记录，不影响已保存结果。
2. **面板数据源自检**：保存后直接用面板同款查询 `select * from EmojiInfo where catalog = ? [and state != 4] order by reserved3 asc`（catalog=81、includeState4=true）取回列表，输出：

```text
[Hchat:AddEmoji] stage=panel_source total=... contains=true/false position=... row=Snapshot(...)
```

从此下一次真机日志可以明确区分三种情况：面板数据源里根本没有该行、行存在但面板渲染不出、或排序/上限导致不在可见区域。

3. 两次附带定位都是**可选步骤**：定位失败仅记录并继续，不把已落库的表情判成失败；缓存失效与面板事件的顺序保持“重排 → 失效 → 自检 → 切标签”。

## 边界

- 仍无真机显示成功的证据。若 `stage=panel_source contains=true` 但界面仍看不到，问题就落在面板渲染或可见数量上限，需要按 `position` 与总数进一步核对。
- 重排会改写多行的 `reserved3`，这是原生自身行为；本模块不再自行计算顺序。
- 文件“先存在后消失”的现象本版只是重新写入，尚未证明微信清理未加密自定义表情文件；若下次日志再次出现 `exists=false`，就应改为按原生 `EmojiFileEncryptMgr` 加密后落库。
- 6.7.7.40/41/42 的调试入口、日志导出、缓存失效、候选路径与红包/防撤回修复均保留。
