# 模型调用公共层

为不同模型API提供统一的请求、流式事件和完成结果。

## 调用边界

`LlmApi.execute(call)`返回`Flow<LlmEvent>`，消费流时执行请求。`LlmCall`表达系统提示、对话和工具定义；消息内容包含文本、图片、模型推理、工具调用和工具结果。增量事件用于实时显示，`Completed`携带聚合后的结果及用量。

`LlmOutputContent.Reasoning`保留来源格式、签名和不透明字段，供协议实现构造后续请求。它不只是可显示的推理文字。

`LlmOutputContent.Refusal`表示模型拒绝生成的内容；文本和拒绝内容都保留来源 message 的 id 与 `phase`，协议层据此把同一消息的多个内容块聚合成一个 item 回放。

每个`models`配置项对应一个`LlmApi`实例，实例持有该模型的配置和共享传输资源，不保存对话状态。`LlmApi`本身是协议实现的抽象基类，`ChatCompletionsApi`、`ResponsesApi`和`AnthropicMessagesApi`分别实现一种`apiFormat`。`LlmJson`、`llmHttpClient()`和`LlmApi.from(...)`提供共享JSON、HTTP客户端和协议实例构造；应用层按模型名组织为`Map<String, LlmApi>`交给`AgentRegistry`。调度循环和工具执行在[agent](../agent/README.md)包。

## 公共策略

通过`execute`调用时，并发限制覆盖整个流消费周期。并发上限按模型实例隔离：同一个配置项被多个chat复用时共享一个信号量，两个指向相同端点的配置项则各自限流。

`LOCAL_FORCE` / `LOCAL_NONE` 不写入协议请求，由 [agent](../agent/README.md) 的 `LocalToolChoiceHook` 在本地追加纠偏提示并重试；协议层只处理 `FORCE` / `NONE`。

## 请求记录与用量

应用为各模型配置绑定 `ModelRequestLog`。`LlmApi.execute` 在收集流时记录一次请求，普通推理、重试和上下文压缩都写入 `model_requests`。请求记录独立于 Agent 的 Step，失败的请求也能查询。请求明细不保存完整输入输出。

`LlmUsage.inputTokens` 包含命中缓存和写入缓存的输入。Chat Completions 和 Responses 的协议字段本身已包含；Anthropic Messages 会把普通输入、缓存读和缓存写相加。`cacheReadTokens == null` 表示提供方没有上报缓存命中，不等同于命中 0；`cacheCreationTokens` 只记提供方明确上报的缓存写入。收到完整响应后重试，已经产生的用量仍计入统计。

协议细节见[Chat Completions](chatcomp/README.md)、[Responses](responses/README.md)和[Anthropic Messages](messages/README.md)，HTTP分帧见[transport](transport/README.md)。独立的 System One 判别式打分客户端见 [SystemOneClient.kt](SystemOneClient.kt)。
