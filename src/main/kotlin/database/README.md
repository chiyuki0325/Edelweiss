# 持久化

初始化SQLite数据库，并提供统一事件的保存与检索基础。

## 存储边界

`clock`是全局逻辑时钟，只有 `id = 1` 一行，`last_seq` 是下一个序号的前一个值。所有持久化时间线的条目从它领号，排序、快照边界和压缩游标只看序号；纯内存 agent 使用自己的内存序号源，不访问这张表。

`chat_events`是追加式事件历史，原消息、编辑、删除和反应分别保存。事件载荷以JSON保留完整结构，同时独立保存`chat_id`、`message_id`、时间线序号、接收时间、发生时间和可搜索的`text`。序号在插入事件的同一事务里领取。

`chat_modes`是每个 chat 一行的运行模式表，保存离线开关，跨启动保留。

`agent_steps`是 agent step journal。每个 step 一行，保存 `agent_id`、开始这次 step 时快照预先占好的序号、step 开始时间、提交时间、状态、assistant/toolResult 的 JSON、token 用量和模型名。`PENDING` 行在工具执行前写入，工具结果补齐后更新为 `COMPLETED`；不参与上下文组装的状态由 `StepJournal` 过滤。

`background_tasks`保存转后台的任务及终态摘要；`completed_seq` 是任务进入终态时在同一事务里领取的排名序号，只对已完成任务有值。

`media_descriptions`是媒体转文字描述的永久表，不随原文件缓存 TTL 过期。主键`id`按媒体类型加前缀（`img_<sha256>`、`sticker_<sha256>`、`animation_<sha256>`、`emoji_<customEmojiId>`），保存文字描述、可选的贴纸包名与更新时间。媒体原文件本身存储在独立的文件系统缓存目录（见[media](../media/README.md)），不存进 SQLite。

`model_usage_hourly`按 `(chat_id, hour_start_ms, model_key)` 保存模型调用用量的 UTC 小时桶，只累加不保留明细：调用次数、总输入/输出 token、缓存命中量，以及参与缓存率计算的已上报输入量和调用数。每次 `LlmApi` 收到完整的 `Completed` 事件就向上层上报一次，仓库在单个事务里原子累加；中途取消或失败、没有 usage 的请求不产生记录。缓存率不落盘，读取时用命中量除以已上报输入量。

`text`从消息及编辑正文中提取，包含嵌套样式、提及和合并转发中的文本；它服务于文本查询，不能替代完整内容树。目前没有全文索引。

## 按消息检索

同一消息的事件可以直接通过组合索引检索：

```sql
SELECT *
FROM chat_events
WHERE chat_id = ? AND message_id = ?
ORDER BY seq;
```

结果可能有多行。要得到编辑后的内容和删除状态，可以重放相关事件；当前尚未实现通用的消息状态重放或消息状态表。仓库已提供按 `(chat_id, message_id)` 的用途查询：`isMessageFromMyself` 判定消息是否由当前账号发出，`loadMessageAttachments` 取最后一次消息或编辑事件上的附件列表；它们都不是完整的消息状态重建。

## 初始化与任务

`openDatabase`（位于`Database.kt`）打开SQLite连接并启用 WAL（写前日志），再用`SchemaUtils.create(...)`初始化全部业务表，并保证 `clock` 表存在那行初始记录（`id = 1, last_seq = 0`）。各仓库由`EdelweissApp`或调用方直接构造。

## 旧库迁移

`openDatabase` 在连接 Exposed 之前调用 `SchemaMigrator`，按 `PRAGMA user_version` 顺序升级：

1. **v0 → v1（引入全局序号）**：针对没有 `seq`（`background_tasks` 是 `completed_seq`，`agent_compactions` 是 `cutoff_seq`）的旧库，在一个事务里重建相关表：
   - 按旧归并顺序 `(at_ms, 来源下标, id)` 给聊天事件、后台任务完成通知和 step 重新编号，来源下标依次是聊天 0、后台任务 1、step 2；写入后把 `clock.last_seq` 设为最大序号。
   - 旧压缩游标的 `{ atMs, id }` 按 `(来源, id)` 查映射改成 `{ seq }`，并校验时间一致；`cutoff_seq` 取转换后游标的最大值。找不到对应行或遇到未知时间线 key 时整次迁移失败。
   - 仍在 `RUNNING` 的后台任务不分配完成序号，留给启动时的中断处理；迁移会保留原有 `id`、字段内容和自增序列值。
2. **v1 → v2（迁出 `media_cache` 表）**：若库中存在旧 `media_cache` 表，则逐行把原始字节原子导出到 `mediaCache.dir` 目录（保留 `last_accessed_at_ms` 作为文件 `mtime`），随后 `DROP TABLE media_cache` 并推进版本号；提交后执行 `VACUUM`（WAL 模式下再执行 `PRAGMA wal_checkpoint(TRUNCATE)`）真正归还磁盘空间。

全部完成后写入 `PRAGMA user_version = 2`，之后打开直接跳过。新结构与旧结构混合或版本号更高时直接报错，不会做部分迁移。

默认数据库路径为`./data/edelweiss.db`，可通过配置修改。OneBot待转换原始事件也保存在数据库中，转换完成后移除。

事务接口见[repos](repos/README.md)，表结构约定见[tables](tables/README.md)。
