# 持久化

初始化SQLite数据库，并提供统一事件的保存与检索基础。

见[聊天时间线](../../../../docs/chat-timeline.md)和[压缩检查点](../../../../docs/context-and-compaction.md#检查点与恢复)。

## 存储边界

`clock`是全局逻辑时钟，只有 `id = 1` 一行，`last_seq` 是下一个序号的前一个值。所有持久化时间线的条目从它领号，排序、快照边界和压缩切点只看序号；纯内存 agent 使用自己的内存序号源，不访问这张表。

`chat_events` 按自增 ID 归档平台事件。`chat_timeline` 按全局序号保存投影结果（常用查询字段提取为实体列、其余字段以差集存进 `ext`，由 `ColumnMapping` 双向还原）和可搜索的派生 `text`，随事件一起提交。`chat_timeline_fts` 是 `text` 的 FTS5 索引，rowid 对应 `seq`，把每个 Unicode 码点转成 36 进制 ASCII token 后用 `ascii` 分词器保存，不重复存原文；`chat_key` 把群 ID 编成单个 ASCII token，搜索时先按群过滤。索引在写投影的同一个事务里维护。

`chats` 保存离线开关、最新群名和系统提示词用的稳定群名。`chat_users` 按聊天和用户 ID 保存成员信息。

`agent_progress` 保存每个 agent 的已读和已处理位置。`agent_compactions` 保存各来源共用的压缩切点和摘要。

`agent_steps`是 agent step journal。每个 step 一行，保存 `agent_id`、开始这次 step 时快照预先占好的序号、step 开始时间、提交时间、状态、assistant/toolResult 的 JSON（`entries`）、assistant 普通文本派生列（`text`）、token 用量和模型名。`PENDING` 行在工具执行前写入，工具结果补齐后更新为 `COMPLETED`；不参与上下文组装的状态由 `StepJournal` 过滤。

从 v13 起，`agent_steps.ext` 保存步骤的内部扩展 JSON。没有扩展数据时为 SQL `NULL`，升级前的历史行也保留空值。聊天 Agent 的 `query_history` 视图不提供此列。

- `userscript_hits` 按 `send_message` 的 `callId` 保存命中的脚本名数组。同一步内的多次发送独立记录。
- `userscript_feedback` 保存本步模型请求所带的脚本反馈名称。同一步内重试只计一次。两项都随步骤完成写入，未完成的请求没有这份记录。

在 SQLite 原库里按模型和脚本统计命中次数：

```sql
SELECT s.model_name, h.value AS script, count(*) AS hits
FROM agent_steps AS s,
     json_each(s.ext, '$.userscript_hits') AS c,
     json_each(c.value) AS h
WHERE s.ext IS NOT NULL
GROUP BY s.model_name, h.value
ORDER BY hits DESC;
```

`background_tasks`保存转后台的任务及终态摘要；`completed_seq` 是任务进入终态时在同一事务里领取的全局序号，只对已完成任务有值。

`media_descriptions`是媒体转文字描述的永久表，不随原文件缓存 TTL 过期。主键`id`按媒体类型加前缀（`img_<sha256>`、`sticker_<sha256>`、`animation_<sha256>`、`emoji_<customEmojiId>`），保存文字描述、可选的贴纸包名与更新时间。媒体原文件本身存储在独立的文件系统缓存目录（见[media](../media/README.md)），不存进 SQLite。

`model_requests` 保存每次实际模型请求的状态、归属、用量和异常。一个 Step 的多次尝试共用快照序号，各有一条请求记录。请求失败时即使没有生成 Step，也可以查询失败原因。模型用量按聊天、模型配置项和 UTC 小时从请求明细聚合。升级到 v9 会删除旧的 `model_usage_hourly` 表。

`text`从消息及编辑正文中提取，包含嵌套样式、提及和合并转发中的文本；它服务于文本查询，不能替代完整内容树。`chat_timeline_fts` 保存 36 进制编码后的 token，支持大小写不敏感的任意子串搜索，标点、空白和 Emoji 也会保留；索引只用于查询，展示仍取 `text` 原文。

## 按消息检索

查询一条消息时，先选定聊天 ID 和平台消息 ID。原始事件按入库 ID 排列，模型历史按逻辑序号排列。比如未读时从上海改成北京，第一条查询会列出原消息和编辑事件，第二条查询只返回北京这一版。

```sql
SELECT id, payload
FROM chat_events
WHERE chat_id = ? AND message_id = ?
ORDER BY id;

SELECT seq, kind, text
FROM chat_timeline
WHERE chat_id = ? AND message_id = ?
ORDER BY seq;
```

`chat_messages` 以聊天和平台消息 ID 定位一条消息。它保存原消息、当前正文和撤回事件的指针，以及从多路投递合并的身份标志。QQ Bot 的短 ID 使用该表主键。`isMessageFromMyself` 读取合并后的标志。附件按当前聊天、归档事件 ID 和附件下标从 `chat_events` 读取。

## `ColumnMapping` 与纳秒时间

[ColumnMapping.kt](ColumnMapping.kt) 负责复杂可序列化对象与「实体列 + `ext` JSON 差集」之间的双向无损映射，当前用于 `ChatNode`（[ChatNodeMapping.kt](../chat/persistence/ChatNodeMapping.kt)）。映射只声明一次，写入时抽出常用查询字段到实体列、将其余字段连同空对象 `{}` 骨架留在 `ext`，并先清空所有已注册的可空实体列避免 `UPDATE` 残留旧值；读取时回填并拒绝 `ext` 与实体列的同名冲突。

[EpochNanos.kt](EpochNanos.kt) 统一负责 `kotlin.time.Instant` 与有符号 64 位 Unix 纳秒整数之间的无损转换。全库所有持久化绝对时间列均以 `_ns` 结尾。

## 初始化与任务

`openDatabase`（位于`Database.kt`）打开SQLite连接并启用 WAL（写前日志），再用`SchemaUtils.create(...)`初始化全部业务表，创建 FTS5 索引表，并保证 `clock` 表存在那行初始记录（`id = 1, last_seq = 0`）。各仓库由`EdelweissApp`或调用方直接构造。

## 旧库迁移

`openDatabase` 按 `PRAGMA user_version` 顺序升级。

1. **v0 → v1（引入全局序号）**：针对没有 `seq`（`background_tasks` 是 `completed_seq`，`agent_compactions` 是 `cutoff_seq`）的旧库，在一个事务里重建相关表：
   - 按旧归并顺序 `(at_ms, 来源下标, id)` 给聊天事件、后台任务完成通知和 step 重新编号，来源下标依次是聊天 0、后台任务 1、step 2；写入后把 `clock.last_seq` 设为最大序号。
   - 旧压缩游标的 `{ atMs, id }` 按 `(来源, id)` 查映射改成 `{ seq }`，并校验时间一致；`cutoff_seq` 取转换后游标的最大值。找不到对应行或遇到未知时间线 key 时整次迁移失败。
   - 仍在 `RUNNING` 的后台任务不分配完成序号，留给启动时的中断处理；迁移会保留原有 `id`、字段内容和自增序列值。
2. **v1 → v2（迁出 `media_cache` 表）**：若库中存在旧 `media_cache` 表，则逐行把原始字节原子导出到 `mediaCache.dir` 目录（保留 `last_accessed_at_ms` 作为文件 `mtime`），随后 `DROP TABLE media_cache` 并推进版本号；提交后执行 `VACUUM`（WAL 模式下再执行 `PRAGMA wal_checkpoint(TRUNCATE)`）真正归还磁盘空间。
3. **v2 → v3（持久化投影）**：在事务里创建 v3 聊天投影表、还原存量投影、合并离线状态、冻结旧历史、保留摘要和统一切点，再移除旧表和旧列。旧配置的 `projectionEnabled` 只在这次还原中使用。成功后版本号为 3。
4. **v3 → v4（用户资料与角色）**：为 `chat_users` 补 `tag` / `role` 列，并将 `chat_timeline` 里的 `user_renamed` 迁为 `user_updated`。成功后版本号为 4。
5. **v4 → v5（查询友好持久化与纳秒时间）**：`chat_timeline` 拆分为常用实体列 + 派生 `text` + `ext` 差集并建立普通 B-tree 索引（含回复目标部分索引），`agent_steps` 补派生 `text` 列，全库持久化绝对时间统一迁移为有符号 64 位 Unix 纳秒（`chat_timeline` 优先从原 `ChatNode` JSON 恢复纳秒精度）。成功后版本号为 5。
6. **v5 → v6（聊天全文索引）**：为 `chat_timeline.text` 建立 FTS5 索引并回填存量记录；索引把每个 Unicode 码点转成 36 进制 ASCII token，用 `ascii` 分词器且不保存原文。成功后版本号为 6。

默认数据库路径为`./data/edelweiss.db`，可通过配置修改。OneBot待转换原始事件也保存在数据库中，转换完成后移除。

## 仓库归属

[表定义](tables/README.md)集中在 `database.tables`。各业务包负责从表中读写自己的数据。`openDatabase` 统一编排结构迁移，旧聊天事件的投影恢复由 [LegacyChatProjection.kt](../chat/migration/LegacyChatProjection.kt) 完成。

| 包 | 仓库与行为 |
|---|---|
| [agent.persistence](../agent/persistence) | `SequenceRepository` 发号，`AgentProgressRepository` 保存已读和已处理位置，`AgentCompactionRepository` 保存检查点。step、来信和后台任务结果也在这里持久化 |
| [chat.persistence](../chat/persistence) | `ChatEventRepository.write` 提供归档、领号和写入投影的事务。`ChatSession` 在事务内调用投影器，提交后更新内存。`ChatModeRepository` 读写离线开关 |
| [adapter.onebot.persistence](../adapter/onebot/persistence) | `OneBotInboxRepository` 保存待转换的原始事件。移除队头与提交投影共用一个事务，回滚后可以重试 |
| [adapter.telegram.persistence](../adapter/telegram/persistence) | `TelegramInstantViewImageRepository` 登记 Instant View 图片引用并回填媒体 ID |
| [media.persistence](../media/persistence) | `MediaDescriptionRepository` 按内容和详尽度读写媒体描述 |
| [llm.persistence](../llm/persistence) | `ModelRequestLog` 记录请求，`ModelRequestRepository` 查询请求与用量 |
