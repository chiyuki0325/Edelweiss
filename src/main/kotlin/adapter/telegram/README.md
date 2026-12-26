# Telegram适配

通过独立的Node桥接进程接入Telegram，并将桥接事件转换为统一聊天模型。

## 连接与职责

Kotlin主动连接桥接进程的WebSocket，桥接进程需要单独启动。WebSocket承载RPC和事件，附件上传走HTTP multipart；Bot与旁观UserBot的接入逻辑位于桥接端。

应用持有的 `JsBridgeClient` 负责共享连接和 RPC 通信。`TelegramClient` 负责启停 Telegram 模块、按群过滤、转换事件并回调应用。chat级Adapter复用Client；群Adapter额外提供历史查询，基础Adapter提供反应（发送与可用列表查询）、输入状态和输入状态轮询能力。

## 主要流程

消息、编辑、删除和反应交给对应的 `ChatSession`。会话提交投影、更新内存并释放历史锁后，只将新增的外部普通消息入队。桥接端的批量删除通知在这里拆成多个单条删除事件，共用原通知的接收时间和发生时间。输入状态通过回调直接交给对应会话的 `onTyping()`。

反应的去抖、频道匿名反应的反应者差集和服务消息映射都在桥接端完成，Kotlin收到的仍是带发送者的增减事件。输入状态轮询由聊天调度器的防抖状态驱动：进入等待时开启，批次提交或会话关闭时停止。

`bot_command`实体转换为命令节点，bot和userbot两条路径都识别。

发送正文和附件使用同一个`OutgoingMessage`。有附件时正文作为第一个附件的caption，多附件按顺序发送并返回第一条消息ID。上传流的读取在`Dispatchers.IO`上执行。

平台历史查询返回转换后的事件列表，与本地事件仓库查询是两条不同路径。

## 当前边界

`Adapter.downloadMedia`通过桥接端按需读取附件字节。Telegram入站路径目前没有OneBot式的原始事件持久化收件箱；事件历史也尚未接上持久化消费确认。

桥接配置和启动方式见[接入说明](../../../../../docs/telegram-adapter.md)。
