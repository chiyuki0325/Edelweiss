# 持久化仓库

封装事件与OneBot收件箱的读写，以及它们之间的事务交接。

## 统一事件

`ChatEventRepository.append`保存统一事件并返回记录ID。Client在提交完成后发布事件。

`load(chatId, since)`按接收时间、记录ID升序返回历史事件，`since`为包含边界的接收时间过滤。它没有把编辑、删除合并成当前消息，也尚未提供按消息ID查询的方法。

## OneBot收件箱

`OneBotInboxRepository`保存原始JSON、接收时间和重试状态。转换成功后，它在同一事务中保存统一事件并删除原始记录。转换或提交失败时，原始记录仍可用于恢复。

公开的挂起读写接口在`Dispatchers.IO`上执行JDBC事务。`ChatEventRepository.insert`只供已有事务的调用方使用，事务边界由调用方承担。

附件下载和平台RPC不放在这些提交事务中执行。完整的数据组织见[database](../README.md)。
