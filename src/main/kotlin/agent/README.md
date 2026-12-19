# AgentLoop 与上下文组装

这里放长期存在的 agent 执行循环、外部世界时间线、step journal 和上下文组装。核心单位是 **AgentLoop** 和 **step**。

## 不再以 turn 为回合单位

旧 Edelweiss 用 turn 表示一次「收到消息、回复完成」的回合。Next 不再引入这个单位，AgentLoop 更像一个开关：

- `IDLE` 时什么都不跑，等待调度器把它摁开；
- 启动后每个 step 先进入 `REASONING` 调模型，收到首个工具调用开始后切到 `ACTING` 并持续到工具执行结束；如果还有后续 step 则切回 `REASONING`；
- 跑完、模型不再要求继续，或者达到 `maxSteps` 后，自己回到 `IDLE`。

一次运行期间可以连续跑多个 step。每个 step 结束后都可能读到新的外部消息，不需要等一个业务回合结束。

## Agent、AgentLoop 与 AgentRegistry

`Agent` 是对外的唯一句柄，内部包装 `AgentContext` 和 `AgentLoop`。调度器、适配器和工具都只持有 `Agent`，通过单例 `AgentRegistry` 获取和管理：

- `find(id)` 查找已存活的 agent；
- `getOrCreate(id) { spec }` 在存活时返回原对象，不存在时按配方 `AgentSpec` 装配；注册表不保存配方，也不负责自动重建；
- 标记 `AgentSpec.evictable = true` 的 agent 受 `AgentRegistry.maxEvictable` 上限约束，超出时按 `Agent.lastActiveAt` 淘汰最久未活跃的空闲 agent；常驻 agent 和运行中的 agent 不会被自动淘汰；
- `remove(id)` 移除并关闭指定 agent，`close()` 在应用关闭时统一关闭所有存活 agent。

装配从壳开始：先建出只有 id、`evictable` 和 `tempStates` 的 `Agent`，再依次建工具、`AgentContext`、`ContextCompactor`、hook 和 `AgentLoop`，最后用 `Agent.assemble()` 补进壳里。配方里交给 agent 的每个回调都收 `Agent`（`tools`、`hooks`、`systemPrompt`、`trailingPrompt`、`compaction.instructionPrompt`），所以工具和 hook 在被建出来的那一刻就拿得到 agent。

`AgentLoop` 是一个长期存在的 agent 执行循环，聊天、图片识别、后台任务都使用同一个类。差别只在它绑定的 `AgentContext`（外部时间线来源、系统提示词 provider 和 journal）和创建时装配的 `AgentTool`。

状态按声明顺序可比较：`IDLE < REASONING < ACTING < AFTER_STEP`。调度器只在 `IDLE` 时决定是否摁开；运行中只在 `REASONING` 时允许打断，进入 `ACTING` 或 `AFTER_STEP` 后 `interrupt()` 直接失败返回 `false`。`AFTER_STEP` 是每个 step 落盘后跑 hook 的阶段，上下文压缩就在这里，详见下文「上下文压缩」。

`AgentLoop` 自己持有协程作用域和当前 Job，对外通过 `Agent` 暴露 `state`、`start()`、`interrupt()`、`runAndAwait()` 和 `close()`。`runAndAwait()` 启动一次运行并等待结束，返回 `RunResult`：目前暂时取最后一轮的 assistant message 作为内容，出错或被打断时为 null，结束原因记在 `RunEndReason` 里。

### 静态切点与动态事件监听

`AgentLoop` 将「改写执行流的拦截」和「只读的事后通知」拆成两套机制：

1. **静态切点（`AgentHook`）**：通过 `AgentSpec.hooks` 在构造期静态装配，顺序固定、不热插拔，在运行协程里同步执行，抛出的异常只记日志、不中断运行（取消信号例外）。切点有六个：
   - `onRunStart()`：运行启动后、第一个 step 之前；
   - `beforeStep(snapshot)`：每次取完快照、发模型请求之前（仍处于可打断的 `REASONING`），可返回 `RefreshSnapshot` 要求重取快照或 `Stop` 直接停下；
   - `beforeLlmCall(call, attempt)`：每次发起模型请求前，可以改写请求；
   - `onLlmEvent(call, event, attempt)`：流式接收每个事件时，早于状态切到 `ACTING`，可以要求中断并重试；
   - `afterLlmCall(call, result, attempt)`：模型完整返回后、落 journal 和执行工具之前，可以丢弃本次输出在当前 step 内重试；
   - `onStepComplete(completion)`：每个 step 落盘后，状态处于 `AFTER_STEP`，返回 `Stop` 时本次运行就此收尾。

   `AgentRegistry` 会额外挂上两个内部 hook：`ContextBudgetHook` 负责上下文压缩和用满判定，`LocalToolChoiceHook` 负责 `LOCAL_FORCE` / `LOCAL_NONE` 的本地重试。

2. **动态事件监听（只读）**：面向 `Agent` 建好之后才挂载的外部组件（如 `AgentScheduler`、聊天会话的 typing 指示器），只读不干涉执行流，通过 `Agent.addEventListener(listener: (AgentEvent) -> Unit): () -> Unit` 注册并按调用方生命周期摘除。事件不经 `StateFlow` 合并，每次必达；当前有 `RunEnded`（状态切回 `IDLE`、释放生命周期锁后同步回调）、`StepCompleted`（step 落盘并走完 `onStepComplete` 后，带上是否还会继续下一个 step 及各 `CompactableTimeline` 的可见水位 `seenWatermarks`）、`ToolCallStarted` 和 `ToolCallEnded`（通过参数校验的工具开始执行与执行结束，带 `stillWorking`）。未来需要观测更多只读节点时直接往 `AgentEvent` 追加子类型即可。

`Agent.tempStates` 是 run 级临时状态，`AgentLoop` 每次从 `IDLE` 启动时清空。`enter_focus` 设的 focus 模式、`send_message` 各 guard 的单次拦截标记都记在这里；工具在建出来时拿到 agent，执行时读写这个袋子。

### step 是什么

step 是一次**模型调用边界**，不是业务上的一轮对话：

1. 从所属 agent 的序号源占一个序号作为这次 step 的排序键，同时记下墙上时间 `stepStartedAt` 供审计；
2. 组装上下文，只取序号小于占号的条目；
3. 调用模型；
4. 如果模型返回工具调用，先把 assistant 内容作为 `PENDING` step 落盘；
5. 批量校验入参并按 `ToolExecutionLane` 调度执行工具（`SERIAL` 按模型写出的顺序逐个执行，`PARALLEL` 并发执行并受 `maxConcurrentToolCalls` 限制），最终按原始顺序整理结果并按 `toolOutputMaxBytes` 统一做 50%/50% 头尾截断与完整结果落盘；
6. 把工具结果补进同一个 step，标成 `COMPLETED`；
7. 如果任一工具返回 `stillWorking = true`，继续下一个 step，否则回到 `IDLE`。

assistant 和它触发的工具结果是一个原子单位。工具执行期间落盘的外部消息序号更大，会排在这个 step 之后。

## 外部世界

「外部世界」是概念，不是代码里的接口。IM 消息、后台任务结果、子代理回信、定时器都可以作为一条独立时间线参与上下文组装。每条时间线的货币就是 `List<TimelineEntry>`：

```kotlin
interface TimelineEntry {
    val seq: Long
    fun toMessages(): List<LlmMessage>
}
```

持久化 agent 的 `seq` 来自数据库中的 `clock` 表，由查询同一张表的 `Sequencer` 发放。表里只有一行 `last_seq`，每次取号在事务里把它加一，所有持久化时间线共享同一条序号线。纯内存 agent（`persistJournal = false`，如视觉会话）使用自己的 `InMemorySequencer`，不访问数据库；同一个 agent 的外部时间线和 step 必须共用这个内存序号源。取号时刻是条目进入自己时间线的时刻：

- 聊天事件在 `INSERT INTO chat_events` 的同一事务里取号，异步识图或成员信息补全完成后才落盘，不会提前占号；
- 后台任务完成通知在更新终态的同一事务里取号；
- agent step 在 `snapshot()` 时预先占号，`beginStep` 落盘时直接使用它。

序号允许有空洞，例如占号后模型调用失败、没有 step 落盘。墙上时间仍保留在各个记录上，只用于展示和审计。

每个来源直接交出自己**最新**的时间线，没有 `until` 参数。实现要求：

- 自身按 `TimelineEntry.seq` 升序排列；
- 同一平台消息的重复投递、当前 loop 自己发送产生的回声，由产出 `RenderedContextNode` 的渲染/投影层按消息 ID 和自身标记处理，不进 AgentContext；
- 多个来源和 journal 一起由 AgentContext 做一次 k 路归并，排序键为 `(seq, 来源下标)`。同一个 agent 各时间线的 `seq` 来自同一个序号源；同一条聊天事件渲染出的多个节点共用该事件的序号，在同一条时间线内保持原顺序。

代码里的接口是 `ExternalTimeline { suspend fun currentEntries(): List<TimelineEntry> }`；默认空操作的 `withSnapshotBarrier` 包住快照占号和读取，会原地改写旧节点的来源覆盖它来挡住写入。一次性临时来源（如媒体识图）用 SAM lambda 即可。需要参与压缩的来源额外实现 `CompactableTimeline`（见下文）。

聊天侧的具体时间线由 [Renderer](../renderer/README.md) 产出的 RenderedContext 提供。

## 内部世界：step journal

`StepJournal` 是每个 loop 的内部世界接口，提供两种实现（由 `AgentSpec.persistJournal` 选择）：

- `PersistentStepJournal`：持久化到 `agent_steps` 表，供聊天等长期 agent 使用；
- `TemporaryStepJournal`：纯内存实现，不落盘也不恢复，供媒体识别等临时 agent 使用。

step 状态：

- `PENDING`：模型已返回 assistant/toolCall，工具还没执行完；不参与上下文组装；
- `COMPLETED`：工具结果已补齐，参与上下文组装；
- `ABORTED`：被放弃，不参与上下文组装。

持久化实现的写入顺序是**先写盘、再写内存**：内存里出现的 step 一定已经在盘上。运行期读取只读内存，冷启动时从盘重建内存，所以「下次读内存和读盘都是新的」。`StepId` 在持久化实现中使用数据库自增 ID，在纯内存实现中使用进程内递增计数。

PENDING 行在工具执行前就存在，因此工具副作用有对应的意图记录。恢复时按工具类型回填失败结果或重跑的逻辑尚未实现；目前 PENDING 只保留在 journal 里，不参与上下文组装。

`AgentStep` 也实现 `TimelineEntry`：`seq` 取开始这次 step 时快照预先占的号，`stepStartedAt` 只用于审计；`toMessages()` 按 journal 里的原始顺序输出 assistant 和工具结果。

## AgentContext

`AgentContext` 负责把外部时间线和内部 journal 拉在一起，拉链过程中只针对 `List<TimelineEntry>`，不识别任何具体来源类型：

1. 先占号 `snapshotSeq = sequencer.next()`，再记 `startedAt = clock.now()` 供审计；
2. 调每个外部来源拿最新时间线，过滤掉 `seq >= snapshotSeq` 的条目；
3. 把外部时间线和 journal 的 `COMPLETED` step 组成多条时间线；
4. 用一个小根堆做一次 k 路归并；
5. 对归并结果逐条调用 `toMessages()`，把连续的 user 内容折叠成一条 user message。

排序规则：

- 按 `seq` 升序；
- 外部条目和 step 都用进入时间线时领取的序号；step 用快照占号，所以推理和工具执行期间落盘的条目都排在它后面；
- 同一个 agent 跨时间线的 `seq` 来自同一个序号源，仍以来源下标兜底，保证比较器是全序；
- 同一个 step 的 assistant 和 toolResult 保持连续，共用 `step.seq` 作为排序键；
- `committedAt` 只用于审计和恢复，不参与排序。

去重不放在拉链里：同一消息 ID 的重复投递和 self-sent 回声属于具体 `RenderedContextNode` 的知识，在渲染层交出时间线之前处理。

`snapshot()` 在外部时间线的同步栅栏内先占号再读时间线，是这套顺序成立的关键：占号前落盘的条目序号更小，会被本次看到；占号后落盘的条目序号更大，会落到下一次快照。会原地改写旧节点的来源（聊天投影）在栅栏内挡住写入和投影器切换，避免读取与串行循环交错。序号只保证已记录条目的先后，不保证落盘后立即进入某个内存投影，`ChatSession` 的串行队列延迟仍会让一份快照暂时漏看它。

`AgentContext` 的系统提示词通过创建时传入的 provider 在每次 `snapshot()` 时动态生成，默认退回到内置提示词。

## 历史 step 裁剪（trimStaleSteps）

`AgentSpec.trimStaleSteps`（聊天侧来自 `chat.trimStaleSteps`）为 true 时，journal 交给上下文和压缩切片的 step 先过一遍 `StepHistoryTrimmer`。两条规则移植自旧版 Edelweiss 的 `trimStaleNoToolCallTRs` 和 `trimToolResults`，单位是 step：

- 模型没有调用工具的 step 只留最近 5 个，更早的整步丢掉；
- 超长工具结果（文本超过 512 字符，或图片没降过精度）只留最近 5 个原样，更早的文本收成头尾各 200 字符、图片降成 `LOW`。

裁剪是只读视图：journal 里的原始记录不变，每次 `snapshot()` 和压缩切片都从原始记录重算，所以被丢掉的 step、被收短的结果不会回来，冷启动后看到的也是同一份视图。

默认关闭；为什么做成开关、开着要付什么代价，见 `ChatConfig.trimStaleSteps` 的注释。

## 跨模型 reasoning 清理

`AgentContext` 每次组装都按当前模型 id（`llm.config.model`）过一遍：step 的 `modelName` 和当前模型不一致时，整步剥掉 reasoning，剥完变空的 assistant 条目一并丢掉。原因是 reasoning 的签名只在本模型内有效，换模型后原样回放会带着对方模型的签名。这一步移植自旧版 Edelweiss 的 `stripReasoning`，始终生效，不受 `trimStaleSteps` 影响。

## 上下文压缩

压缩是 `agent` 层的通用能力，不再绑定聊天。`AgentSpec.compaction` 非 null 时，`AgentRegistry` 为这个 agent 装配一个 `ContextCompactor`（持有同一个 `AgentContext`、主模型的 `LlmApi`、工具 schema 与 `AgentCompactionRepository`），由 `ContextBudgetHook` 在每个 step 落盘之后的 `AFTER_STEP` 阶段调用它。

每个 step 落盘后由 `decideContextBudget` 给出结论：有压缩策略的只有 `WithinBudget` / `Compact` 两档，没有的只有 `WithinBudget` / `Overflow` 两档。占用按本步增量算——`usage.inputTokens`（提供商未返回时用本地估算）加上刚落盘 step 的 `TokenEstimator.estimateEntry`。

`ContextBudgetHook` 分两条线工作：日常在每个 step 落盘后超过 `maxContextTokens` 时把压缩派发到 `Agent.backgroundScope` 后台执行，本次运行不等它；当估算超过模型物理窗口的 80%（安全窗口）时，在 `beforeStep` 发请求前同步等压缩完成并要求刷新快照，或在 `onStepComplete` 里等它跑完。同一时间只有一个压缩任务，压缩失败后本轮剩余的 step 不再发起压缩，等下一轮 run 重新判断；`beforeStep` 同步压缩失败时直接停止本轮运行，避免向提供商发出超窗请求。

`Agent.compact()` 是手动压缩入口，和自动压缩共用同一个在飞任务，等它跑完再返回结果。

切片规则不在 hook 里，而在 `ContextCompactor`：

1. 对每条 `CompactableTimeline` 调 `prepareCompaction` 打开只读会话（数据只加载一次），各会话的 `candidates` 各自按游标有序；
2. 各线末尾各放一个指针，每轮取序号最大的一条划进保留窗口，累计超过 `workingWindowTokens` 就停，至少保留最新一条；从第 2 条起若纳入该条会超过模型物理窗口的 80%（扣掉 system 和 tools）则在此之前停住；覆盖住全部条目时按 `NothingToCompact` 跳过；
3. 指针停在哪儿，这条线就压到哪儿；若待压前缀整体超过模型物理窗口的 80%（扣掉 system、tools schema、上一轮摘要和压缩指令），从保留窗口起点往前倒推只保留装得进预算的最新一段，更早的条目通过 `slice(upTo, skipUpTo)` 跳过并保住时间线状态；
4. 用与 `snapshot()` 相同的归并/渲染组装前缀（跳过旧历史时附带 `<history-trimmed>` 提示），末尾独立追加 `instructionPrompt()`（默认是 Codex 那份「交接摘要」提示词，聊天覆盖成群聊摘要模板），直接发一次 `LlmCall`；
5. 摘要落盘到 `agent_compactions` 后调 `AgentContext.applyCompaction`，只推进 `(cursor, state)` 变化了的源。

摘要始终由主模型写，`system`、`tools` 与 `tool_choice` 保持与刚才的 step 一致以命中前缀 KV 缓存。主模型配了 `ToolChoice.FORCE` 时提供商不允许纯文本，压缩器改为借用调用方在 `AgentCompactionSpec.forcedSummaryTool` 里指定的工具与参数承载摘要（聊天指定 `stay_silent` 的 `reason`）。两种情况下都不经过工具执行循环，工具调用没有副作用。

时间线适配：

- 追加式无状态来源（`StepJournal`、`BackgroundTaskManager`）用 `AppendOnlyTimeline` 适配，`state` 恒为 null，接口本身不变；
- 聊天来源是 `ChatSession` 里的 `ChatEventTimeline`，候选估算逐条 `accept` 并按返回的改动节点计算 token 增量：投影模式下编辑原地改写原消息，差值记到编辑事件上；
- 纯内存 agent（`persistJournal = false`）不支持压缩，`AgentSpec.init` 会直接拒绝。

兜底：没有压缩策略的 agent 超过模型窗口时直接摘除（见上文「没有压缩策略的 agent：用满即摘除」）。

冷启动恢复统一为 `AgentContext.restore()`（`Agent.restore()` 转发）：先读出检查点并把 `(cursor, state)` 分发给所有可压缩时间线，再让 journal 从新游标之后加载。`ChatSession.start()` 在进入运行态前显式调用一次，保证首批实时消息进入投影前 `Projector` 已就绪。

### 没有压缩策略的 agent：用满即摘除

有没有压缩策略，决定超过窗口之后怎么办，两类互不影响：

- **有压缩策略**（聊天 agent）：只看 `maxContextTokens`，到水位就压，压不动也继续尝试，永远不会用满、也不会被摘除。真装不下时请求会被提供商拒绝，那是 provider 的事。
- **没有压缩策略**（媒体识图这类一次性 agent）：它们的历史本来就不需要保留，超过模型窗口（`AgentSpec.contextWindowTokens`，默认取模型配置里的 `contextWindowTokens`，128k）就通过 `ContextBudgetHook` 的用满回调通知 `AgentRegistry`，并结束本次 run，不再调模型。

摘除由 `AgentRegistry` 完成：用满回调进来，先把 agent 从注册表摘出再关闭。同一个 id 的下一次调用会按调用方的配方重新装配，历史不会带回来。

## 已定与 TODO

已定：

- 没有 turn；状态为 `IDLE < REASONING < ACTING < AFTER_STEP` 和模型调用 step，仅 `REASONING` 允许打断；
- 压缩由 hook 在 step 边界触发、在后台执行；游标替换与 `snapshot()` 互斥；切片按全局保留窗口跨源计算，压缩请求走内部单次 `LlmCall`；
- 一个 step 内的 assistant + toolResult 原子提交；
- PENDING 落盘，恢复逻辑暂缓；
- 外部世界可多来源，只按 `TimelineEntry.seq` 拉链，来源不定义接口；
- 排序、快照边界和压缩游标统一使用所属 agent 的序号源发放的 `seq`；持久化 agent 用数据库全局时钟，纯内存 agent 用内存计数器。墙上时间只用于展示和审计；
- k 路归并任意多条时间线；
- 工具按 `ToolExecutionLane` 调度：`SERIAL` 按模型写出的顺序逐个执行，`PARALLEL` 并发执行并受 `maxConcurrentToolCalls` 限制；两组之间不保证先后，结果顺序始终与 toolCall 顺序一致；
- `AgentTool` 定义策略字段（`lane`、`recoveryPolicy`）、参数校验、`typedTool`/`agentTool` 工厂与 Schema DSL；工具输出上限由 per-chat `tools.maxOutputBytes`（经 `AgentSpec` -> `AgentLoop`）统一做 50%/50% 头尾截断并保存完整结果；
- 历史 step 裁剪由 `trimStaleSteps` 开关控制，只作用于视图，压缩切片用同一个视图；
- 其他模型留下的 reasoning 在进上下文前剥掉；
- 只做 `maxSteps`。

TODO：

- PENDING 恢复时按工具 `recoveryPolicy` 回填失败结果或重跑；
- 混合恢复策略：一个 step 里同时有可重试和不可重试工具时如何处理；
- token 预算；
- 达到 `maxSteps` 且仍有 `stillWorking` 时如何重新拉起。
