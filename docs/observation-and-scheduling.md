# 观察、调度与输出采纳

一个群聊 agent 同时面对多路外部事件：群里的消息、编辑和表态，子代理寄回的信件，后台任务的完成通知，以及运行时的进度心跳。这些事件不是每一条都值得立刻叫醒 agent，但一旦 agent 醒来，它应当按正确顺序看到自上次以来发生的全部变化。

为此，系统把**「读什么」**和**「何时跑」**拆成两条独立的挂载通路：

![数据面多源观察归并与控制面防抖、调度及输出采纳](images/observation-and-scheduling.svg)

- **数据面**通过 `agent.mountObservation(name, source)` 挂载 `ObservationSource`，负责把外部增量投影成 Session 条目并在同一事务中保存观察游标。
- **控制面**通过 `scheduler.mountWakeSource(name, source)` 挂载 `WakeSource`，只暴露 `Idle` / `Waiting` / `Ready` 三种唤醒状态，由 `AgentScheduler` 统一决定何时启动或延续运行。

下文按依赖从底层抽象讲起：先讲多源观察与事务提交，再讲通用调度器，接着讲聊天层的归档投影、防抖与输出采纳，最后串起一次完整流转。Session 内部的存储、压缩和执行循环见[会话、执行循环与上下文压缩](session.md)。

## 数据面：多源观察与保序归并

外部事件不再共享全局逻辑时钟。聊天档案、信箱、后台任务和运行时事件各自使用自己的自增主键，每路只记住自己观察到了哪个 ID。

### 独立游标与组内保序

`ObservationSource.observe(context)` 按来源内部顺序返回一批 `Observation(at, items)`。每个 `Observation` 携带一个时间戳 `at` 和一组必须相邻的条目 `items`——例如聊天的「新用户资料介绍」与「这条用户的发言」落在同一组里，归并时不会被另一路来源插队拆开，落盘到 `session_entries` 后仍各占一条记录。

`ObservationSources.observe(session)`（见 [ObservationSources.kt](../src/main/kotlin/agent/ObservationSources.kt)）在每步观察开始时取一份当前挂载列表的快照（调用外部来源时不持锁），把各路增量交给 `mergeObservations` 归并：

- 每一路只有**队首**参加优先队列比较：先按 `at` 从早到晚取，时间相同时按挂载顺序取。
- 即使系统时钟发生回拨，同一路来源内部的先后顺序也绝不会被颠倒，因为队后元素只有等队首出队后才进入比较。

卸载某个观察源只影响后续步骤，不会修改已经写入 Session 的记录。

### 观察、游标与内存通知的事务边界

持久化 agent 调用 `SqliteSession.appendObservation` 时，整个「读取各来源增量 → 归并 → 写入 `session_entries` → 更新各来源游标」都在**同一个 SQLite 事务**内完成：

- `mailbox`、`background`、`runtime` 三个内置来源通过 `EventObservation`（见 [EventObservation.kt](../src/main/kotlin/agent/persistence/EventObservation.kt)）把游标写入 `observation_cursors` 表；
- 聊天来源通过 `ChatObservation`（见 [ChatObservation.kt](../src/main/kotlin/chat/persistence/ChatObservation.kt)）把游标、已介绍用户集合和最近压缩记录 ID 写入 `chat_observations` 表。

各来源都在 `ObservationContext.afterCommit` 里登记内存确认回调。只有 SQLite 事务真正提交之后，`committed()` 才通知各来源清掉游标覆盖的待处理唤醒记录。如果事务回滚，游标不推进，内存中的唤醒状态也原样保留，不会丢事件。

### 重启后的通知恢复

不同来源在重启后是否需要自动唤醒 agent，语义并不相同，由 `EventObservation.restorePending` 控制（装配见 [AgentRegistry.kt](../src/main/kotlin/agent/AgentRegistry.kt)）：

| 来源 | 游标列 | 重启后是否自动恢复唤醒 | 原因 |
| --- | --- | --- | --- |
| `mailbox` | `agent_messages.id` | 是 | 未读的子代理任务信或结果信必须继续推进 |
| `background` | `background_task_completions.id` | 是 | 已结算但尚未看到的后台任务结果需要交给 agent 处理 |
| `runtime` | `runtime_events.id` | 否 | 主要是过往的后台任务心跳，留到下次观察一并读入即可，不单独唤醒 |
| `chat` | `chat_events.id` | 否 | 恢复游标以防重读，但离线或重启前的旧群聊消息不自动重新唤醒 |

主聊天在平台启动完成后调用 `restoreNotifications` 恢复未观察的信件和后台任务完成事件（仍受离线阻断约束）；子代理在首次加载进入常驻池时恢复。

## 控制面：通用调度器 `AgentScheduler`

`AgentScheduler`（见 [AgentScheduler.kt](../src/main/kotlin/agent/AgentScheduler.kt)）只管三件事：汇总唤醒源、维护阻断状态、在空闲时启动运行或在步末决定是否继续。它不解释具体业务的 `RunTrigger` 含义。

### `WakeState` 与单次派发约束

每个 `WakeSource` 暴露 `StateFlow<WakeState>`：

- `Idle`：没有待处理事件；
- `Waiting(reasons, sinceMs, untilMs)`：已收到事件但仍在等待窗口内（例如聊天防抖），供 Inspector 展示等待倒计时，此时不拉起运行；
- `Ready(reasons)`：已就绪，可以启动或延续运行。

数据面与控制面可以独立挂载，因此调度器不能假设某个 `Ready` 状态一定会在本步被立刻清空。`AgentScheduler` 记住每个挂载源上次已派发的 `WakeState.Ready` 引用：只要对象未变化，同一个 `Ready` 只派发一次，避免持续就绪的来源引发空转。只有当来源切出 `Ready` 或发布新的 `Ready` 实例时，才会再次参与调度。

### 阻断、启动与步末延续

`HoldReason` 用来阻止调度器拉起新运行（`OFFLINE` 表示聊天离线模式，`STARTING` 表示子代理或会话尚在初始化装配）。阻断可以叠加，解除全部阻断后调度器立即重新评估。

调度器在两个时刻汇总触发原因：

1. **空闲启动（`evaluate`）**：当无阻断、当前没有在跑的运行且 `agent.state == IDLE` 时，收集直接提交的 `requestRun` 原因和所有尚未派发的 `Ready` 源，调用 `agent.start(reasons, ::nextStep)`，同时记为本轮的 `runTriggers` 与首步的 `stepTriggers`。
2. **步末延续（`nextStep`）**：每步工具执行完成后，`AgentLoop` 把本步 `stillWorking` 的工具列表交给调度器。如果未关闭、未请求关闭且无阻断，调度器把工具延续原因与此时新就绪的外部唤醒源合并作为下一步的 `stepTriggers`；若两者皆空（或达到 `maxSteps`），本轮运行结束。

运行结束发出 `AgentEvent.RunEnded` 时（此时 `AgentLoop` 已切回 `IDLE` 并释放生命周期锁），调度器清空 `runReasons` 和 `stepReasons` 并再次调用 `evaluate()`，让运行期间刚就绪的来源拉起下一轮。

## 聊天层：归档、投影与用户资料

聊天事件经过三段清晰分离的链路：平台事件先由 `ChatSession.accept()` 在单个事务内写入 `chat_events`、更新 `chat_users` 与 `chat_messages` 版本指针（以及确认 OneBot 收件箱）；事务提交后，只有外部普通消息和编辑事件进入 `schedulingQueue` 交给 `ChatWakeSource`；观察阶段再由 `ChatObservation` 投影入 Session。消息正文已经分别保存在 `chat_events`（客观档案）和 `session_entries`（观察经历）中，因此 `chat_messages` 只保留指向原始事件、当前正文事件与撤回事件的指针，不复制第三份正文。

撤回、表态、服务消息、屏蔽占位、重复投递和机器人自身发送的消息照常归档，但跳过调度队列——它们不负责叫醒 agent，留到下次观察时一并进入 Session。

### 纯函数投影与历史版本

`ChatObservation` 观察本聊天时，从 `chat_events` 读取大于当前游标的新事件，并通过 `chat_messages` 捞出本批引用（回复目标、置顶目标、编辑/撤回目标）所涉及的游标前旧事件，一并交给纯函数 `projectChat`（见 [ChatProjection.kt](../src/main/kotlin/chat/observation/ChatProjection.kt)）：

- **首次观察前的折叠**：如果一条消息发送后很快被编辑，且两次事件都在本次观察之前发生，投影直接把正文和附件折叠到原消息上，附件句柄 `eventId:index` 指向提供这版正文的归档事件。未读撤回保留 `deleted="true"` 占位。
- **已观察消息的后续变更**：一旦消息已经进入 Session，后续批次中的编辑或撤回不再改写旧条目，而是投影为独立的 `<message-edited>` 或 `<message-deleted>` 记录。
- **引用预览的稳定性**：回复预览和置顶预览按收到引用时的消息版本生成，与 agent 是否压缩无关。
- **用户资料介绍**：群头衔与身份信息不适合在每条发言中重复携带，因此投影先确定本批可见记录，仅在用户首次发言前插入资料介绍，后续资料变化时只输出差异。当 Session 的最新 `compacted` 记录 ID 发生变化后，`ChatObservation` 清空已介绍集合，从下次发言开始重新介绍成员。
- **首次观察写入群元信息**：`chat_observations` 尚无记录时，投影会在 `Instant.DISTANT_PAST` 附带一条 `chat_meta`（群 ID、群名、时区）排在最前面。

因此，多个观察者可以共享同一份客观的 `chat_events` 档案，同时各自持有自洽、互不相同的主观 Session。例如（见 [ChatObservationTest.kt](../src/test/kotlin/ink/chyk/edelweiss/chat/ChatObservationTest.kt#L175)）：Alice 先发出 `original`，Agent A 观察了一次；随后 Alice 改为 `middle`，Bob 引用 `middle` 回复并置顶；随后 Alice 又改为 `final`，此时 A 和 B 各自观察——A 看到的是 `original` 加后续编辑，B 首次观察直接看到 `final`，而两者看到的 Bob 引用预览都稳定停在 `middle`。

每个可见事件对应的资料与正文由 `ChatItemProjection` 投影为 `chat_item` JSON，归并后写入 `session_entries`；发请求时 `ChatRenderer` 仅根据已存 JSON 渲染为 XML（细节见[聊天观察与渲染](../src/main/kotlin/chat/observation/README.md)）。

## 聊天防抖、编辑延长与输出采纳

在群聊场景里，**一次模型调用的成功，并不意味着它产生的行为在当前时刻依然合适**：别人可能已经答完了问题、群友分几条还没说完、话题已经转走，或者发言者刚把错别字改掉。如果把模型基于旧局面生成的回复或 `stay_silent` 写进 Session，不仅发出去会显得突兀，也会在上下文里夹杂无意义的过时记录。

`ChatWakeSource`（见 [ChatAgentScheduler.kt](../src/main/kotlin/chat/ChatAgentScheduler.kt)）与 `StaleOutputHook`（见 [StaleOutputHook.kt](../src/main/kotlin/chat/StaleOutputHook.kt)）在**不强行掐断在途 HTTP 请求**的前提下解决这一问题：让本次请求自然跑完并记账用量，在输出写入 Session 和执行工具之前统一判定采纳或整批丢弃；同时用 `TaskBasis.ASSIGNED` 豁免已经承接的受托工作，确保明确委派的任务不会被闲聊新消息误丢。

### 防抖窗口与并行等待

防抖配置包含 `initialDelayMs`（默认 5 秒）、`typingExtendMs`（默认 5 秒）、`maxDelayMs`（默认 30 秒）和 `typingExemptUsers`。

- **直接就绪**：提及机器人（`isMentioned`）、回复机器人（`isReplied`）或关联频道帖（`isAssociatedChannelPost`）跳过防抖，立刻进入 `Ready`。
- **普通消息防抖**：首条普通消息到达时确定本批最晚截止时间 `deadline = arrived + maxDelayMs`，启动 `initialDelayMs` 定时器并进入 `Waiting`。等待期间：
  - 再来普通消息：按 `typingExtendMs` 顺延，不超过 `deadline`；
  - 收到非豁免用户的输入状态（`onTyping`）：记录最近输入时间并顺延；定时器到期时若 6 秒内仍有输入活动且未到 `deadline`，继续顺延；
  - 本批仍在等待的消息被编辑（按 `chat_messages.id` 匹配）：同样按 `typingExtendMs` 顺延，不超过 `deadline`，观察时自动折叠为最新正文。
- **与推理并行**：防抖定时器独立于 `AgentLoop` 运行。agent 正在推理第 1 批消息时，第 2 批消息可以同时进入防抖等待。进入 `Waiting` 时还会通过 `TypingPollAdapter` 触发 Telegram 的输入状态轮询。
- **离线模式**：`goOffline()` 为调度器加上 `HoldReason.OFFLINE` 并通知 `ChatWakeSource` 暂停等待；若当前正在运行的触发原因包含聊天消息，还会调用 `agent.interrupt()` 中断尚未进入工具阶段的推理。

### 输出采纳与两种失效条件

每次新消息或符合条件的编辑进入 `ChatWakeSource.pending` 时，会在**登记当下**记录一个布尔标记 `invalidatesOutput`：

1. **新消息到达**：只要是直接就绪消息，或者普通消息登记时刻早于当前批次的 `deadline`，即标记 `invalidatesOutput = true`。因为判定发生在消息登记时刻，即使模型返回很慢、返回时已超过 `deadline`，该消息依然能让这次过时输出失效。
2. **编辑本步刚观察到的消息**：每次观察事务提交后，`ChatWakeSource.observedThrough` 记录本步刚观察到的外部消息 `chat_messages.id`（以及上次失效重读的编辑目标）。如果 agent 正在 `REASONING`、本轮尚未标记为受托工作且聊天仍处于挂载状态，群友此时编辑了其中一条消息，且编辑到达时间早于原批次 `deadline`，`onEdit` 会以该编辑事件的 `eventId` 登记一条 `invalidatesOutput = true` 的待观察项（因为编辑拥有新的归档事件 ID，原消息游标不会把它吞掉）。

模型返回完整结果后，`StaleOutputHook.afterLlmCall` 调用 `chat.tryAcceptOutput(discardable)`：

- **何时可丢弃（`discardable`）**：本轮 `tempStates[ASSIGNED_WORK] != true`（即不是已确认的受托工作；`AssignedWorkHook` 在步初触发原因或 `beforeTools` 命中 `TaskBasis.ASSIGNED` 时置位），且聊天挂载仍有效。
- **判定失效（返回 `LlmCallDecision.Discard`）**：当 `discardable` 为真且 `pending` 中存在任一条 `invalidatesOutput == true` 的记录时，整批输出被丢弃——模型请求照常记账用量，但推理、文本和工具调用**均不写入 Session**，工具也不会执行。随后步末重新调度：若新消息或编辑已 `Ready`，紧接着进入下一步重新观察；若仍在 `Waiting`，本轮结束，等防抖到期后再拉起。
- **判定采纳（返回 `LlmCallDecision.Accept`）**：清空本步记录的 `observedMessages`，若 `pending` 为空则重置 `deadline`（不为空则开启新一轮 `maxDelayMs` 窗口），允许输出落盘并执行工具。一旦输出被采纳，之后再修改旧消息不再触发失效，留待下次观察。

## 尾部临时提示词

主聊天在每步观察完成、`afterObserve` 之前，通过 `renderPrimaryTrailingPrompt`（见 [PrimaryTrailingPrompt.kt](../src/main/kotlin/chat/prompt/PrimaryTrailingPrompt.kt)）渲染 `primary-trailing.peb.md`，作为临时 `developer` 消息附在当次模型请求的 `input` 末尾：

- 包含带时区偏移的当前时间 `timeNow`（格式 `uuuu-MM-dd HH:mm:ss xxx`）；
- 包含四类布尔唤醒标记：`isMentioned`、`isReplied`、`taskCompleted`、`mailReceived`，均由本步 `reasons` 推导，每类只提示一次且不带具体 ID。

这条尾部消息参与当次请求的 token 预算检查，但在 `SessionRequests.recordUsage` 记录上游用量时会被扣减，不写入 Session，也不参与压缩摘要。

## 一次完整流转

假设群友先发了一句「你又用这个技能吗」，随后发现打错字，在模型推理期间把它改成「你有这个技能吗」：

1. 原消息入库后进入 `schedulingQueue`，经 `ChatWakeSource` 防抖到期进入 `Ready`，`AgentScheduler` 拉起 `AgentLoop`。
2. 第 1 步观察在单事务中投影该消息、写入 `session_entries` 并更新 `chat_observations.cursor`；事务提交后的 `afterCommit` 回调清空已覆盖的 `pending`，同时把原消息的 `chat_messages.id` 记入 `observedMessages`。
3. 生成尾部提示词，通过 `afterObserve` 检查预算，发起 Responses 请求（agent 处于 `REASONING`）。
4. 请求尚未返回时，编辑事件到达并归档（获得更大的 `chat_events.id`）。`ChatAgentScheduler.onEdit` 发现目标命中 `observedMessages`、本轮无受托工作且未超过原 `deadline`，将编辑事件登记进 `pending` 并标记 `invalidatesOutput = true`。
5. 模型返回原句对应的回复；`StaleOutputHook.afterLlmCall` 检测到 `invalidatesOutput`，返回 `Discard`，该次输出不写入 Session，工具不执行。
6. 等编辑事件防抖就绪后，下一步（或新一轮）观察读入该编辑事件（投影为 `<message-edited>`），模型基于原消息和修订后的正文重新作答并被正常采纳。
