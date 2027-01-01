# 静态切点与动态事件监听

agent 通过 [AgentHook](../src/main/kotlin/agent/AgentHook.kt) 在执行过程中调用预先装配的逻辑。外部组件通过 [AgentEvent](../src/main/kotlin/agent/AgentEvent.kt) 监听已经发生的事。调度与观察的关系见[会话、观察与调度](session.md)。

```text
AgentRegistry ── 装配 Hook ──→ AgentLoop ── 派发事件 ──→ 监听器
```

## 静态切点

| 时机 | 切点 |
| --- | --- |
| 一轮运行开始 | `onRunStart` |
| 一步开始 | `onStepStart` |
| 观察完成，检查上下文预算 | `afterObserve` |
| 每次模型调用前 | `beforeLlmCall` |
| 接收流式事件 | `onLlmEvent` |
| 模型返回，采纳输出前 | `afterLlmCall` |
| 工具执行前 | `beforeTools` |
| 运行收尾 | `onRunEnd` |

同一步内的请求重试共用本次观察的结果。自动压缩由 `CompactionHook` 在观察完成后检查。

## 动态事件监听

通过 `Agent.addEventListener` 注册监听器，关闭时调用它返回的注销函数。`StepCompleted` 提供步号、是否继续运行和输出是否被丢弃。`RunEnded` 携带本轮运行 ID 和结束原因。

## Inspector 订阅

Inspector 用 HTTP 读取打开面板时的初始状态，用 WebSocket 接收后续变化。连接 `/api/events` 即可收到拓扑、全局状态、生命周期和工具摘要。打开 agent 或聊天详情时，在同一条连接上按需订阅。

```json
{"type":"subscribe","agentId":"sa-6"}
```

订阅 agent 后，`requestStarted` 携带这次尝试的结构化快照和经过 hook 改写的请求。`requestDelta` 携带模型输出增量。同一轮运行内，`seq` 和 `attempt` 标识一次推理请求。每轮重新计步，`requestRetried` 携带 `runId` 以便查回对应记录。并行工具可能以不同于调用的顺序结束，转后台后通过 `taskStarted` 中的 `taskId` 对应到 `taskCompleted`。

```json
{"type":"subscribe","chatId":"telegram:-123"}
```

订阅聊天后，`schedulerChanged` 携带调度器状态。需要查看群内某个 agent 的模型输入和工具详情时，单独订阅它的 `agentId`。

收到 `subscribed` 后读取详情初始状态，读取期间到达的增量按顺序应用到该状态上。关闭面板时将同一条订阅消息的 `type` 换成 `unsubscribe`，服务端回复 `unsubscribed`。事件流不回放，断线重连后需要重新订阅并读取初始状态。
