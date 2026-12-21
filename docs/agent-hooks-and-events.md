# 静态切点与动态事件监听

一次模型调用前，预算检查可能要求重取快照。一次运行结束后，调度器需要知道它是否正常完成。前者要改变执行流程，后者只需要收到结果。

`AgentLoop` 通过 `AgentHook` 在固定位置调用已装配的逻辑，通过 `AgentEvent` 让外部组件按需订阅已经发生的事。

| 维度 | 静态切点（`AgentHook`） | 动态事件监听（`AgentEvent` + `addEventListener`） |
| --- | --- | --- |
| **定位** | 拦截与改写执行流 | 只读事后观测，绝不干涉执行流 |
| **装配时机** | `AgentSpec` 构造期静态装配，顺序固定、不热插拔 | `Agent` 创建后随时注册，返回注销句柄 `() -> Unit` |
| **调用方式** | 运行协程内同步 / 挂起调用，返回控制决策 | 状态切换并释放锁后同步回调，异常仅记日志 |
| **典型使用者** | `ContextBudgetHook`、`LocalToolChoiceHook` | `AgentScheduler` |

## 静态切点（`AgentHook`）

通过 `AgentSpec.hooks` 装配给 `AgentLoop`，在运行协程里按装配顺序同步执行；抛出的异常记日志后忽略，取消信号原样上抛。

一次运行可经过以下七个切点。

- `onRunStart()`：运行启动后、第一个 step 之前；
- `beforeStep(snapshot)`：每次取完快照、发起模型请求前（仍处于可打断的 `REASONING`），可返回 `RefreshSnapshot` 要求重新取快照，或返回 `Stop` 直接结束本次运行；
- `beforeLlmCall(call, attempt)`：每次发起模型请求前，可以返回调整后的 `LlmCall`；
- `onLlmEvent(call, event, attempt)`：流式接收每个事件时（早于状态切到 `ACTING`），可返回 `AbortAndRetry` 立即掐断流并重试；
- `afterLlmCall(call, result, attempt)`：模型完整返回后、落 journal 和执行工具之前，可返回 `Retry` 丢弃本次输出并在当前 step 内重试；
- `onStepComplete(completion)`：每个 step 落盘后（处于不可打断的 `AFTER_STEP`），返回 `Stop` 时本次运行就此收尾。
- `onRunEnd(result)` 在运行收尾时调用。子代理在这里投递结果。被取消的运行不会经过这一步。

`AgentRegistry` 装配预算检查钩子 `ContextBudgetHook`，并按模型配置选择是否加入 `LocalToolChoiceHook`。

`onRunEnd` 返回后，只有正常完成的运行才推进已处理位置。随后执行循环回到空闲状态，发出 `RunEnded` 事件供调度器结算。

## 动态事件监听（`AgentEvent` + `addEventListener`）

外部组件通过 `Agent.addEventListener(listener: (AgentEvent) -> Unit): () -> Unit` 注册只读监听，并在自身关闭时调用返回的注销句柄摘除。

关键约束与特点：

- **不经 `StateFlow` 合并**：`Agent.state` 是 `StateFlow`，瞬时完成的运行（`IDLE -> REASONING -> IDLE`）可能被值合并吞掉。动态事件监听直接由 `AgentLoop` 内部维护的 `CopyOnWriteArrayList` 同步派发，每次事件必达。
- **锁外同步回调**：发出 `AgentEvent.RunEnded` 时，状态已经切回 `AgentState.IDLE` 且内部 `lifecycleLock` 已释放，监听器里可以直接调 `agent.start()` 或 `agent.interrupt()`；监听器抛出的异常只记日志，不影响其他监听者。
- **平滑扩展**：事件收敛在 `sealed interface AgentEvent` 下。当前包含 `RunEnded(reason)`、`StepCompleted(stepNumber, willContinue, readUpToSeq)`、`ToolCallStarted(callId, toolName)` 和 `ToolCallEnded(callId, toolName, stillWorking)`；`StepCompleted` 在 step 落盘并走完 `onStepComplete` 之后发出，`willContinue` 表示循环接下来真的还会再跑一个 step，`readUpToSeq` 是该步快照读到的最新外部序号。后续需要观测更多只读节点时，直接往 `AgentEvent` 追加不可变子类型即可，无需在 `Agent` 上平铺新的 `addXxxListener` 方法。
