# 静态切点与动态事件监听

`AgentLoop` 在执行过程中需要对外协作两类完全不同的扩展：一类需要**介入执行决策**（例如追加反馈、触发压缩、丢弃过时输出、回传子代理结果），另一类只需要**只读观测已经发生的事**（例如更新调度器、续发「正在输入」状态、向 Inspector 推送实时流）。

系统把这两类职责彻底分开：

![AgentHook 静态切点链与 AgentEvent 动态只读监听器](images/hooks-and-events.svg)

下文先讲静态切点 `AgentHook` 的调用顺序、异常处理与全部内置实现，再讲动态事件 `AgentEvent` 的完整事件集，最后说明 Inspector 如何组合 HTTP 与 WebSocket 订阅实时事件。

## 静态切点（`AgentHook`）

`AgentHook`（见 [AgentHook.kt](../src/main/kotlin/agent/AgentHook.kt)）在 `AgentRegistry` 装配 agent 时固定挂入 `AgentLoop`，整个实例生命周期内不再增删。

### 一轮运行中的切点顺序

按时间先后，8 个切点落在 `AgentLoop` 的精确位置如下：

| 切点 | 触发时机 | 返回值与控制力 |
| --- | --- | --- |
| `onRunStart(reasons)` | `startInternal` 持生命周期锁切入 `REASONING`、启动协程之前 | 无返回值；同步调用 |
| `onStepStart(reasons)` | 每步进入 `REASONING` 后、开始观察前 | 无返回值 |
| `afterObserve(session)` | 本步观察事务提交、尾部提示词生成之后，构造请求之前；**同步重试不重新触发** | `CONTINUE` 或 `STOP`；任一钩子返回 `STOP` 立即以 `RunEndReason.STOPPED` 结束本轮 |
| `beforeLlmCall(call, attempt)` | 每次发往模型的请求前（包括同步重试，`attempt` 从 0 递增） | 返回可改写后的 `LlmCall`，按顺序链式传递 |
| `onLlmEvent(call, event, attempt)` | 流式消费每个 `LlmEvent` 时（早于进入 `ACTING`） | `Continue` 或 `AbortAndRetry(nextCall)`；后者立刻取消当前流连接并在本步重试 |
| `afterLlmCall(call, result, attempt)` | 模型流正常返回完整 `LlmResult` 后、写入 Session 前 | `Accept(result)`、`Discard`（丢弃整批输出，不落盘、不执行工具）或 `Retry(nextCall)`（标记本次请求为已重试并在本步重发） |
| `beforeTools(calls)` | 本步所有工具调用参数校验通过后、`SERIAL`/`PARALLEL` 泳道启动前 | 无返回值；按模型写出顺序提供已校验调用及元数据 |
| `onRunEnd(result)` | 一轮运行收尾、状态切回 `IDLE` 之前；正常结束、`MAX_STEPS`、循环异常均调用，**被打断或外部取消不调用** | 无返回值 |

### 异常隔离与取消透传

除 `onStepStart` 和 `afterObserve` 的硬控制路径外，`AgentLoop` 通过 `runHook` 执行业务钩子：

- `CancellationException` 必须原样抛出，避免吞掉打断或关机取消信号；
- 其他异常会被记录到日志和 `agent_errors` 表后吞掉，不拖垮整个运行，也不阻塞链中后续钩子（对高频触发的 `onLlmEvent`，同一运行内每个钩子类最多记一次错误，避免刷爆错误表）。

### 内置 Hook 装配顺序与职责

在 [AgentRegistry.kt](../src/main/kotlin/agent/AgentRegistry.kt#L264-L268) 中，业务配方提供的钩子排在前面，其次是子代理回信钩子，最后是压缩钩子。各内置实现如下：

| Hook 类 | 装配对象 | 挂载切点 | 职责 |
| --- | --- | --- | --- |
| `AssignedWorkHook` | 主聊天 | `onStepStart`、`beforeTools` | 本步触发原因或工具元数据带有 `TaskBasis.ASSIGNED` 时，在 `tempStates` 置位 `ASSIGNED_WORK` |
| `HumanLikenessTracker` | 主聊天 | `afterObserve` | 若最近成功发送的消息触发了内置格式规则或 UserScript 软反馈，在观察末尾向 Session 追加 `<human-likeness>` `developer` 消息 |
| `StaleOutputHook` | 主聊天 | `onRunStart`、`afterLlmCall` | 运行开始时清理残留观察记录；模型返回后检查是否被新消息或本步消息编辑失效，失效时返回 `Discard` |
| `DestroyOnOverflowHook` | 视觉 agent | `afterObserve` | 检查输入估算是否超过 `contextWindowTokens`，超限时调用 `agent.requestClose()` 并返回 `STOP` |
| `SubagentResultHook` | 所有子代理 | `onRunEnd` | 将正常结束的文本回复以 `result`、将空回复/`MAX_STEPS`/`FAILED` 以 `error` 投递给父级信箱 |
| `CompactionHook` | 配置了压缩的 agent | `afterObserve` | 排在所有 `afterObserve` 钩子最后（确保已包含拟人化反馈），超过逻辑窗口时异步压缩，超过安全上限时等待压缩完成并重检 |

> 注：将拟人化软反馈挂在通用的 `afterObserve` 切点而非写进 `AgentLoop`，既让内核不反向耦合聊天业务，也把提醒以 `developer` 消息落盘在近期位置，避免旧版临时尾部提示在下一轮凭空消失。此外，聊天发送工具内部还另有独立的工具级扩展接口 `SendMessageHook`（见 [SendMessageHook.kt](../src/main/kotlin/chat/tools/sendmessage/SendMessageHook.kt)），用于 `send_message` 的发送前硬拦截和发送后记录，不属于 `AgentLoop` 生命周期切点。

## 动态事件监听（`AgentEvent`）

任何组件都可以通过 `agent.addEventListener { event -> ... }` 注册只读监听器，方法返回一个注销函数。监听器存储在 `CopyOnWriteArrayList` 中，回调抛出的异常只记日志，不影响 `AgentLoop` 或其他监听器。

之所以不使用 `StateFlow` 替代事件回调，是因为一次运行或一次工具调用可能在毫秒内完成，`StateFlow` 的值合并会吞掉瞬时状态转换；`Agent.state` 只用于查询当前瞬时状态，结算逻辑一律监听事件。

完整事件集（见 [AgentEvent.kt](../src/main/kotlin/agent/AgentEvent.kt)）：

- **运行边界**：`RunStarted(reasons, runId)`、`RunEnded(reason, error, runId)`。发出 `RunEnded` 时，状态已切回 `IDLE` 且生命周期锁已释放，监听器内部可以安全调用 `start()` 或 `interrupt()`（`AgentScheduler` 正依赖这一保证重评估下一轮）。
- **模型请求**：`RequestStarted(request, model)`、`RequestDelta(seq, attempt, delta)`、`RequestCompleted(seq, attempt, result, durationMs, cacheUsage)`、`RequestFailed(seq, attempt, error, durationMs, cancelled)`、`RequestRetried(runId, seq, attempt, aborted)`。其中 `seq` 是本轮运行内从 1 开始的步号，`attempt` 是同一步内从 0 开始的尝试次数；跨运行定位重试记录需结合 `runId`、`seq` 与 `attempt`。
- **工具与后台任务**：`ToolCallStarted(seq, call)`（校验通过并取得执行许可后发出）、`ToolCallEnded(seq, callId, toolName, outcome, durationMs, error, cancelled)`、`TaskStarted(seq, callId, task)`、`TaskCompleted(task)`。后台任务完成时原 step 可能早已结束。
- **信件、步骤与压缩**：`MessageArrived(message)`、`StepCompleted(stepNumber, willContinue, discarded)`、`CompactionStarted`、`CompactionCancelled`、`CompactionCompleted`、`CompactionFailed`。

聊天层除调度器外，还用 `addEventListener` 驱动 `WorkingTypingIndicator`（见 [WorkingTypingIndicator.kt](../src/main/kotlin/chat/WorkingTypingIndicator.kt)）：在第 1 步完成且还会继续后每 5 秒续发一次 `typing`，`send_message` 开始时暂停、带 `still_working` 结束时恢复，收到 `RunEnded` 时停止。

## Inspector 订阅协议

Inspector（页面功能与权限边界见 [Inspector 调试界面](inspector.md)）用 HTTP 读取打开面板时的初始快照和历史分页，用 WebSocket `/api/events` 接收后续增量变化。

建立连接后，服务端默认推送全局级事件（拓扑变更、状态摘要、生命周期与工具摘要）。打开单个 agent 或聊天详情页时，前端在同一条 WebSocket 连接上按需发送订阅消息：

```json
{"type":"subscribe","agentId":"sa-6"}
```

```json
{"type":"subscribe","chatId":"telegram:-123"}
```

订阅语义与边界：

- **订阅 `agentId`**：收到该 agent 的详细事件，包括携带结构化快照与改写后请求的 `requestStarted`、流式输出增量 `requestDelta`、重试与失败事件、完整工具起止结果以及后台任务的 `taskStarted` / `taskCompleted`。
- **订阅 `chatId`**：收到该聊天的 `schedulerChanged` 快照（防抖窗口、阻断原因、本轮与当前步触发原因、各唤醒源状态）。要看该聊天主 agent 的模型输入与工具明细，需另行订阅其 `agentId`。
- **对齐初始状态**：客户端收到 `subscribed` 确认后再发 HTTP 拉取详情初始状态，拉取期间经 WebSocket 到达的增量按顺序合入；关闭面板时将 `type` 改为 `unsubscribe`，服务端回复 `unsubscribed`。
- **不回放与断线重连**：事件流不保留历史缓冲，断线重连或会话刷新后需重新订阅并拉取初始状态。群访客会话到期或管理员注销时，服务端主动关闭 WebSocket。
