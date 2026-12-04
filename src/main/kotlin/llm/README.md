# 模型调用公共层

为不同模型API提供统一的请求、流式事件和完成结果。

## 调用边界

`LlmApi.execute(model, call)`返回`Flow<LlmEvent>`，消费流时执行请求。`LlmCall`表达系统提示、对话和工具定义；消息内容包含文本、图片、模型推理、工具调用和工具结果。增量事件用于实时显示，`Completed`携带聚合后的结果及用量。

`LlmOutputContent.Reasoning`保留来源格式、签名和不透明字段，供协议实现构造后续请求。它不只是可显示的推理文字。

`LlmConfiguration`注册共享HTTP客户端、SSE传输和三种协议Bean。调用方按模型的`apiFormat`选择实现；这里尚未提供agent调度循环，也不执行模型返回的工具调用。

## 公共策略

通过`execute`调用时，并发限制覆盖整个流消费周期。相同API格式、规范化地址、模型、密钥和并发上限共用信号量。协议类公开的`stream...`方法不经过这层并发限制。

模型配置中的本地强制工具调用及重试选项，尚不能视为完整的执行策略。

协议细节见[Chat Completions](chatcomp/README.md)、[Responses](responses/README.md)和[Anthropic Messages](messages/README.md)，HTTP分帧见[transport](transport/README.md)。
