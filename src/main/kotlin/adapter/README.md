# IM适配器

将平台连接和chat操作分开，向消费者提供统一接口的适配器。

## 对象边界

`PlatformClient`持有连接级资源；同平台的chat共享Client及其联系人缓存。`Adapter`绑定一个chat，提供发送、下载和获取标题等操作。历史查询、反应和输入状态通过能力接口组合，消费者按所需能力使用。

`EdelweissApp`根据配置创建启用平台的`PlatformClient`并统一启停，同时为每个chat构造对应的`Adapter`并交给`ChatSessionRegistry`。

## 收发流程

平台 Client 转换入站事件后，`EdelweissApp` 按 `chatId` 查找会话。`ChatSession.accept()` 归档事件并更新索引，事务提交后将新增的外部普通消息和编辑事件投到本会话的有界队列。Telegram 的输入状态通过单独的回调交给 `ChatSession.onTyping()`。

启动时先加载各会话的聊天资料，再建立平台连接。关闭时先停止平台客户端，再排空各会话的调度队列。

平台Client在媒体处理和入库前按该chat配置的`blockedUserIds`处理入站事件：被屏蔽发送者的普通消息转换为`BlockedMessage`占位，编辑和反应丢弃，媒体不归档也不转文字；历史查询返回的事件同样按名单脱敏。后续观察按当前名单脱敏，已写入 Session 的记录保持原样。被屏蔽用户的输入状态不参与防抖。

出站使用一个`OutgoingMessage`表达正文、回复目标和附件，保持一次`send_message`意图完整。附件通过`AttachmentSource`提供JVM输入流，上传层打开并关闭；发送返回平台消息ID，多条发送返回第一条ID。部分附件发送成功后发生失败，整体重试可能重复发送。

## 当前边界

调度队列满时，事件已经归档，下次观察仍可接收。通知不会自动补投。

各平台将消息转换成[统一聊天模型](../chat/model/README.md)。平台细节见 [Telegram](telegram/README.md)、[OneBot](onebot/README.md) 和 [QQ 官方 Bot](qqbot/README.md)。
