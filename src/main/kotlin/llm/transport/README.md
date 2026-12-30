# LLM流式HTTP传输

发送JSON POST请求，并将SSE响应解析成协议层可消费的帧。

`SseHttpTransport`基于共享Ktor客户端，在收集Flow时打开请求。调用方提供地址、鉴权头、请求体和可选超时；非2xx响应转换为带状态码和响应正文的`LlmHttpException`。

SSE解析保留`event`、`data`和`id`，合并同一帧的多行`data`，跳过注释，并在空行或流结束时提交帧。配置的超时覆盖请求与响应流的消费过程。

这里负责HTTP和分帧，具体JSON事件含义、`[DONE]`标记和模型错误由 Responses 协议实现解释。当前传输层没有自动重试。
