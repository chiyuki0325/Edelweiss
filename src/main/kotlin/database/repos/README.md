# 持久化仓库

封装事件与OneBot收件箱的读写，以及它们之间的事务交接。

## 统一事件

`SequenceRepository`是 `clock` 表的发号器，`next()` 在独立事务里取号，`nextInTransaction()` 供已经持有事务的仓库使用。序号和业务写入同事务提交时，提交顺序与序号顺序一致。

`ChatEventRepository.append`保存统一事件并返回带 `id` 和 `seq` 的 `StoredChatEvent`。`seq` 与 `INSERT INTO chat_events` 在同一个事务里领取，Client在提交完成后发布事件。

`load(chatId, since)`按 `seq` 升序返回历史事件，`since`为包含边界的接收时间过滤（只用于按时间筛选，不参与排序）；`loadAfter(chatId, after)`按单值序号游标加载之后的事件，供冷启动和压缩恢复使用。`load` 不把编辑、删除合并成当前消息。按消息ID的用途查询另有 `isMessageFromMyself`（回复自己判定）与 `loadMessageAttachments`（附件定位），都不是完整的消息状态重建。

## OneBot收件箱

`OneBotInboxRepository`保存原始JSON、接收时间和重试状态。转换成功后，它在同一事务中为统一事件领取序号、保存事件并删除原始记录，返回带序号的 `StoredChatEvent`。转换或提交失败时，原始记录仍可用于恢复。

## Agent step journal

`AgentStepRepository`按行读写 `agent_steps`，不缓存、不决定可见性。`insertPending`保存快照预先占好的序号并返回数据库自增 ID，`complete`补齐工具结果，`abort`标记放弃；`load(agentId, after)`按序号游标加载。`StepJournal`负责“先写盘、再写内存”的顺序。

`BackgroundTaskRepository`在任务进入终态的同一事务里领取完成序号并写入 `background_tasks.completed_seq`，`loadCompletedAfter`按这个序号读取完成时间线。

`AgentCompactionRepository`保存每个 agent 一条压缩检查点；检查点里的 `cutoffSeq` 和各时间线游标都是序号。

## 媒体缓存与描述

`MediaCacheRepository`按内容 `sha256` 读写`media_cache`。`put`在行已存在时只刷新最近访问时间；`get`读取字节并刷新时间；`deleteAccessedBefore`按时间删除长期未访问的行。hash计算和TTL判断由`MediaCache`负责，仓库只接收已经算好的`sha256`和时间。

`MediaDescriptionRepository`按带前缀的描述主键读写`media_descriptions`，提供单条读取、批量查询和覆盖写入。

`TelegramInstantViewImageRepository`按 `image_id` 读 `telegram_instantview_images`，按 `(page_url, photo_id)` 幂等登记并返回稳定 `image_id`，首次下载后再把内容 `mediaId` 写回该行。

## 模型用量

`ModelUsageRepository.record(modelKey, chatId, usage)`把一次完成调用的用量并入 `model_usage_hourly` 的 `(chat_id, UTC整点, model_key)` 桶，单条 UPSERT 原子累加；`load` 可按 chat、模型键和 UTC 整点区间过滤，返回带 `cacheHitRate` 的原始桶。没有提供方缓存上报的调用只计入总量，不进入缓存率分母。

公开的挂起读写接口在`Dispatchers.IO`上执行JDBC事务。`ChatEventRepository.insert`只供已有事务的调用方使用，事务边界由调用方承担。

附件下载和平台RPC不放在这些提交事务中执行。完整的数据组织见[database](../README.md)。
