# Agent 调度与防抖（旧版）

> 本文保留多路时间线版本的设计与配图。当前分支的运行流程、数据归属和压缩规则见[会话、观察与调度](session.md)。

群友发来一句话，agent 可以等他把下一句说完。后台任务在这时完成，agent 又可以提前开始工作，把群友的话和任务结果一起读走。要不要再为群聊跑一轮，取决于这轮是否已经处理了那条消息。

每个常驻 agent 有一个调度器。`AgentScheduler` 管理运行请求、打断和阻断。`ChatAgentScheduler` 在此基础上处理聊天防抖、正在输入的信号和离线模式。子代理使用通用调度器。

## 对象包含与依赖关系

![Agent 调度与对象关系](images/agent-scheduling.svg)

## 通用调度器 AgentScheduler

`AgentContext` 的历史锁保护记录和快照。`AgentScheduler` 有自己的 `ReentrantLock`，只保护调度状态。写入方把变化应用到内存并释放历史锁，才通知调度器。调度器决定何时启动，启动后的第一份快照按 `seq` 归并当时的记录。

### 触发原因和阻断

一次运行可以包含多次模型调用，每次调用和它触发的工具结果合称一个 step。取得快照推进已读位置 `readUpToSeq`，正常完成一轮才推进已处理位置 `handledUpToSeq`。因此，调度器按已处理位置清理通知。若 agent 读完消息就被打断，已读位置仍然保留。详见[已读、已处理和唤醒](chat-timeline.md#6-已读已处理和唤醒)。

- 各业务包用 `RunTrigger` 表示一次唤醒的原因。带序号的请求满足 `seq <= agent.handledUpToSeq` 时已经处理过。没有序号的显式请求保留。
- `HoldReason` 表示暂时不能启动的原因。阻断期间仍可接收请求，解除全部阻断后重新判断是否启动。

### 对外入口

- **`requestRun(reason, interrupt = false)` / `wake(reason)`**：
  - `wake` 等价于 `requestRun(reason, interrupt = false)`；
  - 若 `reason` 带 `seq` 且不大于 agent 的已处理位置（说明早已被一次 `COMPLETED` 运行读完），直接忽略，防止异步事件流迟到引发空跑；
  - 若上一轮已经结算、agent 处于 `IDLE` 且无阻断，就启动新一轮；否则将 `reason` 记入 `pendingReasons`；
  - 若正在 `REASONING`、无阻断、`interrupt == true` 且 `canInterrupt()` 为 `true` → 掐断当前推理，待跑队列保留，结算后再拉起。
- **`interrupt(): Boolean`**：
  - 只在无阻断、`REASONING` 且 `canInterrupt()` 为 `true` 时调用 `agent.interrupt()`；
  - 成功后在锁内标记 `interruptedBySelf = true`（用于区分调度器主动打断与 `close()` / `onOverflow` 这类外部取消），**不**立刻重跑。
- **`wakeOn(flow, interrupt = false, toReason): Job`**：
  - 在调度器自己的 `CoroutineScope` 内以 `CoroutineStart.UNDISPATCHED` 收集外部热流并转发给 `requestRun`，`close()` 时随作用域自动取消；
  - **约定**：传入的流必须是 `replay = 0` 的热流，避免调度器重建时重放早已处理完的旧事件；
  - 初始化时自动订阅 `agent.backgroundTaskCompletions` 和 `agent.arrivals`。两者都绕过聊天防抖，且不打断正在进行的推理。
- **`hold(reason)` / `release(reason)` / `isHeld(reason)`**：叠加、解除与查询阻断原因。
- **`close()`**：在锁内置 `closed = true`、注销事件监听，随后取消 `scope`。必须在 `Agent.close()` 之前调用（与 `ChatSession.tearDown` 一致），防止关机后晚到的结束回调再次拉起运行。

### 一轮开始和结束时，哪些请求还有效

| 字段 | 保存的内容 |
|---|---|
| `pendingReasons` | 等待启动或结算的请求 |
| `startedRunReasons` | 启动这一轮时接受的原因 |
| `activeRunReasons` | 当前 step 尚未看过的本轮原因（启动原因以及运行中到达的新请求在对应 step 完成后即移出），供尾部提示词读取 |
| `carriedOverReasons` | 调度器主动打断上一轮后，留给下一轮的启动原因 |

启动前，调度器把上一轮带来的原因和待跑原因一起交给本轮。`agent.start()` 被拒绝时恢复原状。启动成功后才清空这两组待用原因，并调用 `onRunStarted()`。

运行结束时，调度器通过 [`RunEnded`](agent-hooks-and-events.md) 收到结果。自己发起的打断只把本轮启动原因带到下一轮，运行期间收到的请求仍在待跑列表里。正常结束时从待跑列表移除已经处理过的请求。其他结束原因保留待跑列表。

即使仍有阻断，调度器也会先调用 `onRunSettled()`，让聊天层收拾防抖状态。之后才重新判断是否有请求需要启动。

### `protected` 扩展点

所有扩展点均在持有调度器锁时同步调用，与提交、打断、结算严格串行：

- `canInterrupt(): Boolean`：此刻是否允许掐断正在推理的一轮，默认 `true`；
- `onRunStarted()`：`agent.start()` 成功后调用；
- `onRunSettled(interruptedBySelf: Boolean)`：结算后、重评估下一轮前调用；
- `onHeld(reason: HoldReason)`：新增阻断原因后调用；
- `onReleased(reason: HoldReason)`：解除阻断原因后、重评估前调用。

## 聊天调度器 ChatAgentScheduler

位于 `chat/`，继承 `AgentScheduler`，在同一把锁内扩展群聊专属的防抖、打断续防抖与离线控制。触发原因定义为 `sealed interface ChatTrigger : RunTrigger`（当前含 `ChatTrigger.Message(isMentioned, isReplied, isAssociatedChannelPost, seq)`）。

1. **普通消息与 `typing` 防抖**：
   - 首条普通消息定下 `batchDeadlineMs = now + maxDelayMs`，按 `initialDelayMs` 起等；
   - 后续消息或 `typing`（豁免用户除外）按 `typingExtendMs` 顺延，整批不超过 `batchDeadlineMs`；
   - 定时器到期时若最近 6 秒（`TYPING_VALIDITY_MS`）内有 `typing` 且未到上限，继续顺延；否则以这批消息的最大序号调用 `requestRun`；
   - 使用自增 `timerGeneration` 校验定时器代际，防止已取消但在途的旧协程拿锁后误触发。
2. **即时消息（`@mention` / 回复自己 / 关联频道帖）**：
   - 取消防抖定时器、停止等待，直接调用父类 `requestRun(trigger, interrupt = interruptInFlight)`；`batchDeadlineMs` 保留到这一轮结算，和普通消息属于同一批。
3. **运行中到达普通消息**：
   - **不调用 `requestRun()`**（避免结算时立刻重跑而跳过防抖），只记下待防抖标记和这批消息的最大 `seq`；仅在 `interruptInFlight && now < batchDeadlineMs` 时调用父类 `interrupt()`；
   - `canInterrupt()` 覆写为 `agent.tempStates[ASSIGNED_WORK] != true`，本轮有受托工作时不打断；
   - 若成功打断，结算时 `onRunSettled(true)` 保留 `batchDeadlineMs` 并按 `typingExtendMs` 重排防抖定时器，同时记录 `interruptedAfterStepId`（供尾部提示词通过 `isInterruptedAfterStep()` 提示未完成工具循环）；
   - 若正常结束，`onRunSettled(false)` 将待防抖批次的最大序号与已处理位置比较。已经处理过就撤掉等待，否则继续防抖。
4. **防抖期间被其他源（如后台任务）提前拉起**：
   - `onRunStarted()` 在同锁内取消未到期的防抖定时器并停止等待（消息已经进入历史，本轮快照会读到它们），且**不**把聊天原因混进该轮的 `activeRunReasons`；
   - 批次上限 `batchDeadlineMs` 不在运行启动时清空：一整批消息可能经历多轮被掐断的运行，上限只在一次未被掐断的结算后清零。
5. **阻断与离线**：
   - `goOffline()` / `goOnline()` 纯粹委托 `hold(HoldReason.OFFLINE)` / `release(HoldReason.OFFLINE)`；
   - 覆写 `onHeld()` 撤掉待命防抖定时器、覆写 `onReleased()` 在全部阻断解除后把攒下的普通消息重新接回防抖；`scheduleWaitLocked()` 与 `onTimer()` 均受 `hasAnyHold` 守卫，无论从 `goOffline()` 还是直接调父类 `hold()` 行为都一致。
