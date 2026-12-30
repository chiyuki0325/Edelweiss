# Responses 协议

`ResponsesApi` 向模型端点发送 `LlmCall.input`。当模型配置关闭 `useDeveloperRole` 时，仅在发出的请求中将 developer 消息改为 user。

文本、拒绝、推理和工具参数增量用于实时显示。终态事件中的 `response.output` 决定最终输出顺序。缺少该数组时，按 `output_index` 收集 `response.output_item.done` 中的完整条目。缺失终态或只有增量而无法恢复完整条目时，请求失败。

模型返回的 Item 以 JSON 对象交给调用方，包含消息的阶段、全部内容块、工具参数原文和推理项携带的不透明数据。工具由调用方执行。

HTTP 与分帧见 [transport](../transport/README.md)，公共调用约定见 [llm](../README.md)。
