# 静态切点与动态事件监听

`AgentLoop` 对外提供两套扩展机制，服务于两类完全不同的需求：**改写执行流的拦截**与**只读的事后观测**。两者职责分明，不混在一起。

## 为什么分成两套

- **拦截执行流**（如本地工具选择重试、上下文预算与压缩）属于 `Agent` 自身配方的一部分，需要在运行前静态配好、按固定顺序执行，并且允许改写请求、打断流或提前结束循环。如果做成运行期热插拔，只会引入不必要的并发与顺序复杂度，与我一开始想做一个「宏内核」的设想不符。
- **只读观测**（如 `AgentScheduler` 在运行结束后做结算）往往属于 `Agent` 创建之后才挂载上来的外部组件。它们不干涉执行流，也不该被绑死在构造期的 `AgentSpec` 里，而是需要按自己的生命周期随时挂上、关机时摘除。

| 维度 | 静态切点（`AgentHook`） | 动态事件监听（`AgentEvent` + `addEventListener`） |
| --- | --- | --- |
| **定位** | 拦截与改写执行流 | 只读事后观测，绝不干涉执行流 |
| **装配时机** | `AgentSpec` 构造期静态装配，顺序固定、不热插拔 | `Agent` 创建后随时注册，返回注销句柄 `() -> Unit` |
| **调用方式** | 运行协程内同步 / 挂起调用，返回控制决策 | 状态切换并释放锁后同步回调，异常仅记日志 |
| **典型使用者** | `ContextBudgetHook`、`LocalToolChoiceHook` | `AgentScheduler` |

## 静态切点（`AgentHook`）

通过 `AgentSpec.hooks` 装配给 `AgentLoop`，在运行协程里按装配顺序同步执行；抛出的异常记日志后忽略，取消信号原样上抛。

当前六个切点：

- `onRunStart()`：运行启动后、第一个 step 之前；
- `beforeStep(snapshot)`：每次取完快照、发起模型请求前（仍处于可打断的 `REASONING`），可返回 `RefreshSnapshot` 要求重新取快照，或返回 `Stop` 直接结束本次运行；
- `beforeLlmCall(call, attempt)`：每次发起模型请求前，可以返回调整后的 `LlmCall`；
- `onLlmEvent(call, event, attempt)`：流式接收每个事件时（早于状态切到 `ACTING`），可返回 `AbortAndRetry` 立即掐断流并重试；
- `afterLlmCall(call, result, attempt)`：模型完整返回后、落 journal 和执行工具之前，可返回 `Retry` 丢弃本次输出并在当前 step 内重试；
- `onStepComplete(completion)`：每个 step 落盘后（处于不可打断的 `AFTER_STEP`），返回 `Stop` 时本次运行就此收尾。

`AgentRegistry` 在装配时会自动接上两个内部 hook：`ContextBudgetHook` 与 `LocalToolChoiceHook`。

## 动态事件监听（`AgentEvent` + `addEventListener`）

外部组件通过 `Agent.addEventListener(listener: (AgentEvent) -> Unit): () -> Unit` 注册只读监听，并在自身关闭时调用返回的注销句柄摘除。

关键约束与特点：

- **不经 `StateFlow` 合并**：`Agent.state` 是 `StateFlow`，瞬时完成的运行（`IDLE -> REASONING -> IDLE`）可能被值合并吞掉。动态事件监听直接由 `AgentLoop` 内部维护的 `CopyOnWriteArrayList` 同步派发，每次事件必达。
- **锁外同步回调**：发出 `AgentEvent.RunEnded` 时，状态已经切回 `AgentState.IDLE` 且内部 `lifecycleLock` 已释放，监听器里可以直接调 `agent.start()` 或 `agent.interrupt()`；监听器抛出的异常只记日志，不影响其他监听者。
- **平滑扩展**：事件收敛在 `sealed interface AgentEvent` 下。当前包含 `RunEnded(reason)`、`StepCompleted(stepNumber, willContinue, seenWatermarks)`、`ToolCallStarted(callId, toolName)` 和 `ToolCallEnded(callId, toolName, stillWorking)`；`StepCompleted` 在 step 落盘并走完 `onStepComplete` 之后发出，`willContinue` 表示循环接下来真的还会再跑一个 step，`seenWatermarks` 记录该 step 快照在各 `CompactableTimeline` 上实际可见的最大序号（闭区间）。后续需要观测更多只读节点时，直接往 `AgentEvent` 追加不可变子类型即可，无需在 `Agent` 上平铺新的 `addXxxListener` 方法。
