# Agent 调度与防抖

本文档说明 Edelweiss Next 中常驻 agent 的调度架构：只读 Timeline 与外部触发源的分离、通用基类 `AgentScheduler` 的职责与并发约定，以及聊天防抖子类 `ChatAgentScheduler` 的扩展方式。

## 设计原则

1. **宏内核 + `agent` 与 `chat` 解耦**：`agent/` 不反向依赖 `chat` 及其他业务包，各层边界直白。
2. **`Agent` 保持被动**：只负责单次运行（`start` / `interrupt` / `runAndAwait` / `state` / `addEventListener`）。一次性 agent（如媒体识图、上下文压缩）直接 `runAndAwait()`；常驻 agent 由外部 per-agent 调度器驱动，触发原因完全不进 `Agent` 实体内部。
3. **Timeline（只读数据）与调度（外部触发）彻底分离**：
   - Timeline 只读、无副作用，表与投影如何更新都不会隐式唤起 agent；
   - 外部调度源独立决策，让每一次 LLM 请求都有明确原因；
   - 调度器拉起 agent 后，`AgentContext.snapshot()` 再拉取所有只读 timeline 按 `at` 做 k 路归并。
4. **防抖是聊天专属机制**：群聊防抖属于 `chat/` 层逻辑，通过子类继承扩展，不混进通用的 `AgentScheduler`。
5. **基础 `AgentScheduler` 可独立驱动非聊天常驻 agent**：例如 codex-like 子代理，仅靠基类就能跑通「初始任务 → 慢命令转后台 → 后台完成自动续跑 → 收件箱追加指示排队或打断」的完整生命周期。

## 对象包含与依赖关系

![Agent 调度与对象关系](images/agent-scheduling.svg)

## 通用基类：`AgentScheduler`

位于 `agent/`，每个常驻 `Agent` 对应一个独立实例（per-agent，`open class`）。它没有时间概念，不知道防抖、`typing` 或 `FOCUS_MODE`，所有调度状态由同一把 `ReentrantLock` 保护。

### 触发原因与阻断

- `interface RunTrigger`：开放接口（非 `sealed`），各业务包定义自己的子类型，避免跨组件按 `agentId` 查调度器调用 `wake(...)` 时遇到泛型限制。`agent/` 自带 `BackgroundTaskCompleted(val taskId: Long)`。
- `enum class HoldReason`：阻断调度器拉起新运行的原因（如 `OFFLINE`）。存在任一阻断时不启动新运行，期间到达的请求照常进入待跑队列，全部解除后自动拉起。

### 对外入口

- **`requestRun(reason, interrupt = false)` / `wake(reason)`**：
  - `wake` 等价于 `requestRun(reason, interrupt = false)`；
  - 若 `IDLE` 且无阻断 → 立刻启动；否则将 `reason` 记入 `pendingReasons`；
  - 若正在 `REASONING`、无阻断、`interrupt == true` 且 `canInterrupt()` 为 `true` → 掐断当前推理，待跑队列保留，结算后再拉起。
- **`interrupt(): Boolean`**：
  - 只在无阻断、`REASONING` 且 `canInterrupt()` 为 `true` 时调用 `agent.interrupt()`；
  - 成功后在锁内标记 `interruptedBySelf = true`（用于区分调度器主动打断与 `close()` / `onOverflow` 这类外部取消），**不**立刻重跑。
- **`wakeOn(flow, interrupt = false, toReason): Job`**：
  - 在调度器自己的 `CoroutineScope` 内以 `CoroutineStart.UNDISPATCHED` 收集外部热流并转发给 `requestRun`，`close()` 时随作用域自动取消；
  - **约定**：传入的流必须是 `replay = 0` 的热流，避免调度器重建时重放早已处理完的旧事件；
  - 初始化时自动接入 `agent.backgroundTaskCompletions`（`interrupt = false`），`BackgroundTaskManager` 与 `Agent` 均不依赖调度器。
- **`hold(reason)` / `release(reason)` / `isHeld(reason)`**：叠加、解除与查询阻断原因。
- **`close()`**：在锁内置 `closed = true`、注销事件监听，随后取消 `scope`。必须在 `Agent.close()` 之前调用（与 `ChatSession.tearDown` 一致），防止关机后晚到的结束回调再次拉起运行。

### 原因交割与结束结算

触发原因全部保存在 `AgentScheduler` 内部的三个字段里：`pendingReasons`（待跑）、`activeRunReasons`（当前运行，`@Volatile`）、`carriedOverReasons`（上一轮被自己打断留给下一轮的）。

- **启动交割**：在锁内**先写入 `activeRunReasons = carriedOverReasons + pendingReasons`，再调用 `agent.start()`**；启动成功则清空 `pendingReasons` / `carriedOverReasons` 并同步调用 `onRunStarted()`；失败则回滚 `activeRunReasons`。新启动的运行协程读取 `activeRunReasons` 时一定已经可见，无需 `AgentHook.onRunStart()` 搬运。
- **不丢事件的结算**：结算通过 `Agent.addEventListener` 监听 `AgentEvent.RunEnded` 同步触发，不依赖会合并瞬时变化的 `StateFlow`（详见 [静态切点与动态事件监听](agent-hooks-and-events.md)）：
  - 若 `closed` 或非本调度器在飞运行，直接返回；
  - 若 `interruptedBySelf == true`：将 `activeRunReasons` 移入 `carriedOverReasons`；否则全部清空；
  - 无条件调用 `onRunSettled(interruptedBySelf)`（即使此刻处于 hold 状态，子类也必须收到结算以清理自身状态），再调用 `evaluateLocked()`（内部会在无阻断且 `pendingReasons` 非空时拉起下一轮）。

### `protected` 扩展点

所有扩展点均在持有调度器锁时同步调用，与提交、打断、结算严格串行：

- `canInterrupt(): Boolean`：此刻是否允许掐断正在推理的一轮，默认 `true`；
- `onRunStarted()`：`agent.start()` 成功后调用；
- `onRunSettled(interruptedBySelf: Boolean)`：结算后、重评估下一轮前调用；
- `onHeld(reason: HoldReason)`：新增阻断原因后调用；
- `onReleased(reason: HoldReason)`：解除阻断原因后、重评估前调用。

## 聊天子类：`ChatAgentScheduler`

位于 `chat/`，继承 `AgentScheduler`，在同一把锁内扩展群聊专属的防抖、打断续防抖与离线控制。触发原因定义为 `sealed interface ChatTrigger : RunTrigger`（当前含 `ChatTrigger.Message(isMentioned, isReplied, isAssociatedChannelPost)`）。

1. **普通消息与 `typing` 防抖**：
   - 首条普通消息定下 `batchDeadlineMs = now + maxDelayMs`，按 `initialDelayMs` 起等；
   - 后续消息或 `typing`（豁免用户除外）按 `typingExtendMs` 顺延，整批不超过 `batchDeadlineMs`；
   - 定时器到期时若最近 6 秒（`TYPING_VALIDITY_MS`）内有 `typing` 且未到上限，继续顺延；否则调用父类 `requestRun(ChatTrigger.Message())`；
   - 使用自增 `timerGeneration` 校验定时器代际，防止已取消但在途的旧协程拿锁后误触发。
2. **即时消息（`@mention` / 回复自己 / 关联频道帖）**：
   - 取消防抖定时器、停止等待，直接调用父类 `requestRun(trigger, interrupt = interruptInFlight)`；`batchDeadlineMs` 保留到这一轮结算，和普通消息属于同一批。
3. **运行中到达普通消息**：
   - **不调用 `requestRun()`**（避免结算时立刻重跑而跳过防抖）；仅在 `interruptInFlight && now < batchDeadlineMs` 时调用父类 `interrupt()`；
   - `canInterrupt()` 覆写为 `agent.tempStates[FOCUS_MODE] != true`，focus 模式下不打断；
   - 若成功打断，结算时 `onRunSettled(true)` 保留 `batchDeadlineMs` 并按 `typingExtendMs` 重排防抖定时器，同时记录 `interruptedAfterStepId`（供尾部提示词通过 `isInterruptedAfterStep()` 提示未完成工具循环）；正常结束则清空 `batchDeadlineMs` 与 `interruptedAfterStepId`。
4. **防抖期间被其他源（如后台任务）提前拉起**：
   - `onRunStarted()` 在同锁内取消未到期的防抖定时器并停止等待（这些消息已随 `snapshot()` 进入本轮），且**不**把聊天原因混进该轮的 `activeRunReasons`；
   - 批次上限 `batchDeadlineMs` 不在运行启动时清空：一整批消息可能经历多轮被掐断的运行，上限只在一次未被掐断的结算后清零。
5. **阻断与离线**：
   - `goOffline()` / `goOnline()` 纯粹委托 `hold(HoldReason.OFFLINE)` / `release(HoldReason.OFFLINE)`；
   - 覆写 `onHeld()` 撤掉待命防抖定时器、覆写 `onReleased()` 在全部阻断解除后把攒下的普通消息重新接回防抖；`scheduleWaitLocked()` 与 `onTimer()` 均受 `hasAnyHold` 守卫，无论从 `goOffline()` 还是直接调父类 `hold()` 行为都一致。
