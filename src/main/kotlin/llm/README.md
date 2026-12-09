# 模型调用公共层

为不同模型API提供统一的请求、流式事件和完成结果。

## 调用边界

`LlmApi.execute(call)`返回`Flow<LlmEvent>`，消费流时执行请求。`LlmCall`表达系统提示、对话和工具定义；消息内容包含文本、图片、模型推理、工具调用和工具结果。增量事件用于实时显示，`Completed`携带聚合后的结果及用量。

`LlmOutputContent.Reasoning`保留来源格式、签名和不透明字段，供协议实现构造后续请求。它不只是可显示的推理文字。

`LlmOutputContent.Refusal`表示模型拒绝生成的内容；文本和拒绝内容都保留来源 message 的 id 与 `phase`，协议层据此把同一消息的多个内容块聚合成一个 item 回放。

每个`models`配置项对应一个`LlmApi`实例，实例持有该模型的配置和共享传输资源，不保存对话状态。`LlmApi`本身是协议实现的抽象基类，`ChatCompletionsApi`、`ResponsesApi`和`AnthropicMessagesApi`分别实现一种`apiFormat`。`LlmConfiguration`注册共享HTTP客户端、SSE传输以及单例`LlmRegistry`，按`models`配置构建实例并校验chat引用的模型名；Agent层通过`LlmRegistry.resolve(name)`按模型名取用。调度循环和工具执行在[agent](../agent/README.md)包。

## 公共策略

通过`execute`调用时，并发限制覆盖整个流消费周期。并发上限按模型实例隔离：同一个配置项被多个chat复用时共享一个信号量，两个指向相同端点的配置项则各自限流。

模型配置中的本地强制工具调用及重试选项，尚不能视为完整的执行策略。

协议细节见[Chat Completions](chatcomp/README.md)、[Responses](responses/README.md)和[Anthropic Messages](messages/README.md)，HTTP分帧见[transport](transport/README.md)。独立的 System One 判别式打分客户端见 [SystemOneClient.kt](SystemOneClient.kt)。
