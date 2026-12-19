# 持久化仓库

封装事件与OneBot收件箱的读写，以及它们之间的事务交接。

## 统一事件

`SequenceRepository`是 `clock` 表的发号器，`next()` 在独立事务里取号，`nextInTransaction()` 供已经持有事务的仓库使用。序号和业务写入同事务提交时，提交顺序与序号顺序一致。

`ChatEventRepository.append` 在主 agent 的历史锁内归档事件、投影并在提交后更新内存。返回值的 `messageSeq` 只指本次新增的普通消息。

`load(chatId, since)` 按事件 ID 读取原始记录。`restore` 直接恢复压缩切点之后的投影条目、群名和成员信息。

## OneBot收件箱

`OneBotInboxRepository` 在投影事务内删除已转换的原始记录。事务回滚时保留原始记录。

## Agent step journal

`AgentStepRepository`按行读写 `agent_steps`，不缓存、不决定可见性。`insertPending`保存快照预先占好的序号并返回数据库自增 ID，`complete`补齐工具结果，`abort`标记放弃；`load(agentId, after)`从统一切点之后加载。`StepJournal`负责“先写盘、再写内存”的顺序。

`BackgroundTaskRepository`在任务进入终态的同一事务里领取完成序号并写入 `background_tasks.completed_seq`，`loadCompletedAfter`按这个序号读取完成时间线。

`AgentCompactionRepository` 保存摘要和统一切点。`AgentProgressRepository` 在快照占号时原子推进已读位置，在运行正常结束时推进已处理位置。

## 媒体描述与引用

`MediaDescriptionRepository`按带前缀的描述主键读写`media_descriptions`，提供单条读取、批量查询和覆盖写入。

`TelegramInstantViewImageRepository`按 `image_id` 读 `telegram_instantview_images`，按 `(page_url, photo_id)` 幂等登记并返回稳定 `image_id`，首次下载后再把内容 `mediaId` 写回该行。

## 模型用量

`ModelUsageRepository.record(modelKey, chatId, usage)`把一次完成调用的用量并入 `model_usage_hourly` 的 `(chat_id, UTC整点, model_key)` 桶，单条 UPSERT 原子累加；`load` 可按 chat、模型键和 UTC 整点区间过滤，返回带 `cacheHitRate` 的原始桶。没有提供方缓存上报的调用只计入总量，不进入缓存率分母。

挂起读写接口在 `Dispatchers.IO` 上执行 JDBC 事务。

附件下载和平台RPC不放在这些提交事务中执行。完整的数据组织见[database](../README.md)。
