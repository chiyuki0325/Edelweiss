# IM适配器

将平台连接和chat操作分开，向消费者提供统一接口的适配器。

## 对象边界

`PlatformClient`持有连接级资源并发布统一事件；同平台的chat共享Client及其联系人缓存。`Adapter`绑定一个chat，提供发送、下载和获取标题等操作。历史查询、反应和输入状态通过能力接口组合，消费者按所需能力使用。

`EdelweissApp`根据配置创建启用平台的`PlatformClient`并统一启停，同时为每个chat构造对应的`Adapter`并交给`ChatSessionRegistry`。

## 收发流程

入站事件由平台Client转换、持久化后发布，`chat`包的`ChatSessionRegistry`订阅事件流与typing信号并路由给对应`ChatSession`的有界队列。启动时先恢复数据库历史并订阅事件，再启动Client；关闭时Client先停，随后各会话尝试排空队列。

平台Client在媒体处理和入库前按该chat配置的`blockedUserIds`处理入站事件：被屏蔽发送者的普通消息转换为`BlockedMessage`占位，编辑和反应丢弃，媒体不归档也不转文字；历史查询返回的事件同样按名单脱敏。`ChatSession`重放已入库事件时按当前名单再次脱敏，并忽略被屏蔽用户的typing信号。

出站使用一个`OutgoingMessage`表达正文、回复目标和附件，保持一次`send_message`意图完整。附件通过`AttachmentSource`提供JVM输入流，上传层打开并关闭；发送返回平台消息ID，多条发送返回第一条ID。部分附件发送成功后发生失败，整体重试可能重复发送。

## 当前边界

消费队列满或更新失败时，事件留在数据库，下一次启动时重新投影；运行期间尚无消费游标和自动补投机制。队列中的顺序是发布顺序，启动重放按数据库的 `seq` 排序。

平台细节见[Telegram](telegram/README.md)、[OneBot](onebot/README.md)；统一事件约定见[models](models/README.md)。
