# Chat Completions协议

将统一LLM请求映射到`chat/completions`，并将流式响应转换为公共事件。

这里处理角色消息、图片、工具定义与工具结果的协议形状，并按工具调用索引拼接参数增量。文本、推理和工具调用既产生增量事件，也聚合到完成结果中；推理相关兼容字段在本实现中转换。

HTTP请求与SSE分帧交给[transport](../transport/README.md)，通过`execute`进入的调用按模型实例的并发上限限流。模型生成的工具调用只作为结果返回，实际执行由上层负责。

当前源码目录名为`chatcomp`，Kotlin包名为`ink.chyk.edelweiss.llm.chatcomp`。
