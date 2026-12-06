# Responses协议

将统一LLM请求映射到`responses`，处理按事件类型组织的流式输出。

实现将消息、工具调用和工具结果转换为Responses输入项，处理文本、推理和函数参数增量，再汇总完成结果及用量。完成响应中的输出项也参与最终结果解析。

Responses的推理项可能携带继续对话所需的不透明数据；本实现会保留这些字段，并在后续请求中处理对应推理内容，不能只把它当作普通文本。

流只有在收到`response.completed`、`response.incomplete`或`response.failed`后才会结束；拒绝文本会作为可见增量输出，并在下一轮请求中继续作为`refusal`内容块回放。

HTTP与分帧由[transport](../transport/README.md)负责，公共调用约定见[llm](../README.md)。这里返回工具调用，不执行工具，也不维护服务端会话生命周期。
