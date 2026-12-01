# 持久化仓库

封装统一事件的读写。

## 统一事件

`ChatEventRepository.append`保存统一事件并返回记录ID。Client在提交完成后发布事件。

`load(chatId, since)`按接收时间、记录ID升序返回历史事件，`since`为包含边界的接收时间过滤。它没有把编辑、删除合并成当前消息，也尚未提供按消息ID查询的方法。

公开的挂起读写接口在`Dispatchers.IO`上执行JDBC事务。

附件下载和平台RPC不放在这些提交事务中执行。完整的数据组织见[database](../README.md)。
