# IM适配器

将平台连接和chat操作分开，向消费者提供可由Spring注入的适配器。

## 对象边界

`PlatformClient`持有连接级资源并发布统一事件；同平台的chat共享Client及其联系人缓存。`Adapter`绑定一个chat，提供发送、下载和获取标题等操作。历史查询、反应和输入状态通过能力接口组合，消费者按所需能力使用。

`AdapterBeanRegistrar`根据配置注册Client和每个chat的Adapter。Adapter的Bean名为`adapter:<完整chat ID>`，例如`adapter:telegram:-100123`，可通过`@Qualifier`定向注入。对象创建和启停交给Spring。

## 收发流程

入站事件由平台Client转换、持久化后发布，`ChatEventDispatcher`再按chat送入独立的有界队列，由对应`ChatSession`原地更新投影。会话Bean名为`chatSession:<完整chat ID>`，读取`current`时才生成快照。启动时先恢复数据库历史并订阅事件，再启动Client；关闭时Client先停，随后分发器尝试排空队列。

出站使用一个`OutgoingMessage`表达正文、回复目标和附件，保持一次`send_message`意图完整。附件通过`AttachmentSource`提供JVM输入流，上传层打开并关闭；发送返回平台消息ID，多条发送返回第一条ID。部分附件发送成功后发生失败，整体重试可能重复发送。

## 当前边界

会话上下文尚未接入渲染或AgentLoop。消费队列满或更新失败时，事件留在数据库，下一次启动时重新投影；运行期间尚无消费游标和自动补投机制。队列中的顺序是发布顺序，启动重放按数据库的接收时间和记录ID排序。

平台细节见[Telegram](telegram/README.md)、[OneBot](onebot/README.md)；统一事件约定见[models](models/README.md)。
