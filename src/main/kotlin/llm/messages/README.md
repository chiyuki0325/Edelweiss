# Anthropic Messages协议

将统一LLM请求映射到`messages`，按内容块解析文本、思考和工具调用。

这里处理系统提示、对话角色和内容块，将工具调用与结果转换为`tool_use`、`tool_result`。流式解析按块索引累计文本、思考、签名和工具参数，最终生成统一完成结果。

思考签名和`redacted_thinking`内容需要保留，后续请求构造会使用这些协议数据。它们与展示给用户的文本分开建模。

HTTP与SSE分帧交给[transport](../transport/README.md)；`execute`入口按模型实例的并发上限限流。工具执行及agent循环属于上层职责。

当前源码目录名为`messages`，Kotlin包名为`ink.chyk.edelweiss.llm.anthropic`。
