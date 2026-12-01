# IM适配器

将平台连接和chat操作分开，向消费者提供可由Spring注入的适配器。

## 对象边界

`PlatformClient`持有连接级资源并发布统一事件；同平台的chat共享Client及其联系人缓存。`Adapter`绑定一个chat，提供发送、下载和获取标题等操作。历史查询、反应和输入状态通过能力接口组合，消费者按所需能力使用。

`AdapterBeanRegistrar`根据配置注册Client和每个chat的Adapter。Adapter的Bean名为`adapter:<完整chat ID>`，例如`adapter:telegram:-100123`，可通过`@Qualifier`定向注入。对象创建和启停交给Spring。

## 收发流程

入站事件由平台Client转换、持久化后发布，`ChatEventDispatcher`再按chat送入独立的有界队列，由对应消费者顺序处理。分发器先于Client启动订阅，关闭时Client先停，随后分发器尝试排空队列。

出站使用一个`OutgoingMessage`表达正文、回复目标和附件，保持一次`send_message`意图完整。附件通过`AttachmentSource`提供JVM输入流，上传层打开并关闭；发送返回平台消息ID，多条发送返回第一条ID。部分附件发送成功后发生失败，整体重试可能重复发送。

## 当前边界

`ChatEventHandler`及日志消费者仍是待设计的大模型生成骨架。消费队列满或处理失败时，事件留在数据库，但尚无消费游标和自动补投机制。队列中的顺序是发布顺序，不代表平台事件永远按发生时间到达。

平台细节见[Telegram](telegram/README.md)、[OneBot](onebot/README.md)；统一事件约定见[models](models/README.md)。
