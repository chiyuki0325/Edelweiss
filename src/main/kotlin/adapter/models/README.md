# 统一聊天模型

描述平台转换后的事件、正文内容和附件，作为持久化与消费的共同数据格式。

## 事件不是消息快照

`ChatEvent`包含chat、接收时间、发生时间和事件载荷。原消息、编辑、单条删除、反应、屏蔽消息和服务通知分别表示为事件；一条消息可以对应多条记录。平台批量撤回在适配入口拆成多个单条删除事件。

chat ID包含平台前缀，例如`telegram:-100123`、`onebot:123`和`onebot:private:456`。消息ID保留平台原始字符串，结合chat ID定位消息。`receivedAt`在平台数据到达时记录，`occurredAt`表达平台事件时间，二者可能不同。

`ChatEvent`本身不带时间线序号；持久化后包成带数据库`id`和`seq`的`StoredChatEvent`。`seq`在插入`chat_events`的事务里领取，与接收时间无关。

## 正文和附件

`ChatContent`是有序内容树，样式可以嵌套，例如粗体中的链接。合并转发包含子消息；它与整条消息的转发来源`ChatForwardInfo`含义不同。

`ChatAttachment`保存附件元数据和平台下载引用。调用对应聊天的`Adapter.downloadMedia`可以按需读取附件字节。

`isMyself`表示发送身份是否为当前适配器身份，`isSelfSent`表示是否由当前系统主动发送。两者不能互相替代，Telegram的旁观UserBot也不等于发送用的Bot。

SQL检索字段从这些模型派生，完整结构仍保存在事件载荷中，见[database](../../database/README.md)。
