# 持久化仓库

封装事件与OneBot收件箱的读写，以及它们之间的事务交接。

## 统一事件

`ChatEventRepository.append`保存统一事件并返回记录ID。Client在提交完成后发布事件。

`load(chatId, since)`按接收时间、记录ID升序返回历史事件，`since`为包含边界的接收时间过滤；`loadAfter(chatId, after)`按 `(receivedAt, id)` 复合游标加载之后的事件，供冷启动和压缩恢复使用。`load` 不把编辑、删除合并成当前消息。按消息ID的用途查询另有 `isMessageFromMyself`（回复自己判定）与 `loadMessageAttachments`（附件定位），都不是完整的消息状态重建。

## OneBot收件箱

`OneBotInboxRepository`保存原始JSON、接收时间和重试状态。转换成功后，它在同一事务中保存统一事件并删除原始记录。转换或提交失败时，原始记录仍可用于恢复。

## Agent step journal

`AgentStepRepository`按行读写 `agent_steps`，不缓存、不决定可见性。`insertPending`返回数据库自增 ID，`complete`补齐工具结果，`abort`标记放弃；`load(agentId)`按 step 开始时间和记录 ID 升序返回。`StepJournal`负责“先写盘、再写内存”的顺序。

## 媒体缓存与描述

`MediaCacheRepository`按内容 `sha256` 读写`media_cache`。`put`在行已存在时只刷新最近访问时间；`get`读取字节并刷新时间；`deleteAccessedBefore`按时间删除长期未访问的行。hash计算和TTL判断由`MediaCache`负责，仓库只接收已经算好的`sha256`和时间。

`MediaDescriptionRepository`按带前缀的描述主键读写`media_descriptions`，提供单条读取、批量查询和覆盖写入。

公开的挂起读写接口在`Dispatchers.IO`上执行JDBC事务。`ChatEventRepository.insert`只供已有事务的调用方使用，事务边界由调用方承担。

附件下载和平台RPC不放在这些提交事务中执行。完整的数据组织见[database](../README.md)。
