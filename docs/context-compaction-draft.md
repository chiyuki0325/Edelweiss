# 上下文压缩通用化重构设计草案

把上下文压缩从“写死在 `ChatSession` 三条数据源上的外部协调器”，抽成 `agent` 层的通用能力：

1. 数据源侧通过 `CompactableTimeline` 统一「追加式无状态时间线」与「带派生种子的折叠投影时间线」；
2. 执行侧把 **run 内 step 间压缩** 与 **run 尾事后压缩** 统一收进 `AgentLoop` 每次 `completeStep` 之后；
3. **不再在 `AgentRegistry` 里创建独立的临时压缩 `Agent`（也不再需要 `NoOpCompactionTool`）**，而是在当前 `Agent` 处于 `COMPACTING` 状态时，直接对切出的前缀消息拼上业务压缩提示词发一次内部 `LlmCall`。

前置约束：**纯内存 agent（`persistJournal = false`）不支持压缩**，所有可压缩 agent 都是持久化 agent，共用 `agent_compactions` 表，不拆 `InMemoryCompactionStore`。

---

## 1. 两种时间线形态与 `CompactableTimeline`

之所以不能直接对着 `AgentContext` 归并完的 `List<TimedEntry>` 一刀切，唯一的原因是 `FragileProjector` 是有状态的折叠投影：后面的编辑/撤回事件会改写早期节点，且投影器维护着跨压缩边界的 `chatTitle` 和 `users`（改名检测种子）。切在某个游标时，必须对被切走的前缀重放一次投影，才能拿到**切点那一刻准确的新种子**（如果直接拿当前最新投影器的 `users` 当种子，保留窗口内的改名会被提前写进种子，重放保留窗口时就会漏掉 `UserRenamed` 节点）。

所有时间线数据源其实只有两种形态：

1. **追加式无状态时间线**（90% 的来源：`StepJournal`、`BackgroundTaskStore`、未来的子代理信箱、定时器）：每条记录本身就是 `(cursor, TimedEntry)`，切点确定后直接截取 `<= upTo` 的条目、推进游标即可，没有附加状态种子。
2. **带派生状态种子的事件流时间线**（`ChatEvent -> Projector -> Renderer`）：底层按事件游标参与窗口切分；切点 `upTo` 确定后，重放 `[after, upTo]` 前缀，同时交出渲染后的 `List<TimedEntry>` 和切点时刻的新种子 `stateJson`。

**第 1 种正好是第 2 种在 `state = null` 时的平凡特例。**

### 接口切法

在 `agent` 包定义统一的外部时间线与可压缩子接口，让 `agent` 包彻底解除对 `adapter`、`projector`、`renderer`、`ChatEventRepository` 的反向依赖：

```kotlin
fun interface ExternalTimeline {
    suspend fun currentEntries(): List<TimedEntry>
}

data class TimelineSliceCandidate(
    val cursor: TimelineCursor,
    val estimatedTokens: Long,
)

data class PreparedTimelineSlice(
    val newCursor: TimelineCursor,
    val entries: List<TimedEntry>,
    /** 该时间线在 newCursor 时刻的派生状态种子；追加式来源为 null。 */
    val state: JsonElement? = null,
)

interface CompactableTimeline : ExternalTimeline {
    /** 对应 checkpoint.cursors 与 checkpoint.states 中的键，如 "agent_steps"、"chat_events"。 */
    val key: String

    /** 列出当前游标之后的压缩候选条目（按 cursor 升序，纯只读，不改运行态）。 */
    suspend fun listCandidates(
        after: TimelineCursor?,
        previousState: JsonElement? = null,
    ): List<TimelineSliceCandidate>

    /** 切点选定后，产出截至 upTo（含）的待摘要条目与新状态种子（纯只读）。 */
    suspend fun prepareSlice(
        after: TimelineCursor?,
        upTo: TimelineCursor,
        previousState: JsonElement?,
    ): PreparedTimelineSlice

    /** 检查点落盘或冷启动恢复后，推进内存游标 / 重建内存投影。 */
    suspend fun applyCheckpoint(cursor: TimelineCursor?, state: JsonElement?)
}
```

- **追加式来源零样板，且不改 `StepJournal` / `BackgroundTaskManager` 的现有接口**：在 `agent` 包提供 `AppendOnlyTimeline` 适配器，把「读当前条目」和「推进游标」两个动作适配成 `CompactableTimeline`。`StepJournal`、`BackgroundTaskManager` 继续只负责自己的持久化/内存游标，完全不需要知道压缩的存在：

  ```kotlin
  data class CursorEntry(val cursor: TimelineCursor, val entry: TimedEntry)

  /** 追加式无状态时间线的通用适配器：候选与条目 1:1，state 恒为 null。 */
  class AppendOnlyTimeline(
      override val key: String,
      private val read: suspend () -> List<CursorEntry>,
      private val advance: suspend (TimelineCursor) -> Unit,
  ) : CompactableTimeline {
      override suspend fun currentEntries(): List<TimedEntry> = read().map { it.entry }

      override suspend fun listCandidates(
          after: TimelineCursor?,
          previousState: JsonElement?,
      ): List<TimelineSliceCandidate> = read()
          .filter { it.cursor.isAfter(after) }
          .map { TimelineSliceCandidate(it.cursor, TokenEstimator.estimateEntry(it.entry)) }

      override suspend fun prepareSlice(
          after: TimelineCursor?,
          upTo: TimelineCursor,
          previousState: JsonElement?,
      ): PreparedTimelineSlice {
          val slice = read().filter { it.cursor.isAfter(after) && it.cursor <= upTo }
          return PreparedTimelineSlice(newCursor = upTo, entries = slice.map { it.entry })
      }

      override suspend fun applyCheckpoint(cursor: TimelineCursor?, state: JsonElement?) {
          if (cursor != null) advance(cursor)
      }
  }
  ```

  装配时由 `AgentContext` 固定顺序（与 `snapshot()` 完全一致），`StepJournal` / 后台任务各自复用现成方法：

  ```kotlin
  AppendOnlyTimeline(
      key = "agent_steps",
      read = { journal.completedSteps().map { CursorEntry(TimelineCursor.of(it.at, it.id), it) } },
      advance = journal::advanceCursor,
  )
  ```

  **不把 `StepJournal` / `BackgroundTaskManager` 直接做成 `CompactableTimeline`**：`StepJournal` 是持久化抽象，`CompactableTimeline` 是压缩抽象，混在一起会让两个接口都变胖；而且 `advanceCursor` 与 `applyCheckpoint` 会变成两套语义相同的方法（只保留一套就要改名，`BackgroundTaskManagerTest` 里 4 处 `advanceCursor` 调用跟着动；两套都留则会漂移）。适配器只有 30 行，零连带改动。
- **聊天事件源留在 `chat` 包（作为 `ChatSession` 的 `private inner class`）**：
  - **`projector` 继续留在 `ChatSession`**，`ChatSession` 持有一个成员实例 `private val chatEventTimeline = ChatEventTimeline()`（在 `start()` 前即存在，`currentEntries()` 直接读 `renderer.render(current).nodes`）。
  - **`listCandidates` 的精确 $O(N)$ 估算（单遍有状态 `Projector` + `Renderer.renderNode`）**：
    为了和 `AgentStep`、`BackgroundTaskRecord` 严格站在同一把尺子（最终喂给模型的渲染后消息 → `TokenEstimator.estimateEntry`）上，同时不漏算 XML 外壳、纯图片 `altText`、`Reaction`/`Service`，也不把机器人回声算两遍：
    1. 用 `previousState` 里的 `{ chatTitle, users }` 种子构造 **1 个** 当前聊天模式的临时 `Projector`；
    2. 给 `Projector` 接口补一个只读属性 `val nodeCount: Int`（返回内部 `nodes.size`）。顺序遍历 `storedEvents` 调 `projector.accept(stored.event)`，通过前后的 `nodeCount` 记下每条事件新增的节点下标区间 `[start, end)`——利用两种 `Projector` 现有的结构不变式（`nodes` 列表永远只往末尾追加或按原下标原地替换元素，从不删除或移动已有下标，其内部 `messagePositions` 本身即依赖该性质）。**注意：循环中只读 `nodeCount`，不要每次 `accept` 都调 `snapshot()` 拷贝列表，保证总复杂度严格 $O(N)$**；
    3. 全部事件喂完后**只调 1 次 `projector.snapshot().nodes`**（此时同 `messageId` 的本地 `isSelfSent` 与平台回推 `isMyself` 已完成合并、`Fragile` 模式的编辑/撤回已原地折叠、`<in-reply-to>` 预览和 `UserRenamed` 均处于真实终态）；
    4. 把 `Renderer.render` 循环体里的单节点分支抽成 `fun renderNode(node: ContextNode): RenderedContextNode?`（`isSelfSent` 消息返回 `null`），对每条事件对应的 `[start, end)` 节点求和 `TokenEstimator.estimateEntry`（`[k, k)` 空区间或 `isSelfSent` 自然得 `0L` token，避免和 `AgentStep` 里的 `send_message` 工具调用双倍占预算）。
    5. **注释要求**：实现 agent 在写这段代码和 `Projector.nodeCount` 时，需按仓库注释规范把“为什么依赖 `nodes` 只追加/原地替换的下标不变式”以及“为什么循环外只拍一次 `snapshot()` 保持 $O(N)$”写进注释。
  - `prepareSlice`：确定切点 `upTo` 后，只对选定的前缀重放 **1 次** `Projector` + `Renderer`，产出 `entries` 和切点时刻准确的 `{ chatTitle, users }` JSON 种子；
  - `applyCheckpoint`：看 `this@ChatSession.state`——冷启动未运行（`state == null`）时直接在当前协程调 `rebuildProjector`；运行期（`state != null`）投递到 `ChatSession` 的串行 `compactionCommands` 队列排空待处理事件后重建 `Projector`。
- **一次性短生命周期 agent**（如媒体识图）继续用 `ExternalTimeline { ... }` lambda 即可。

**已知边界：切点种子只有 `{ chatTitle, users }`，不包含消息快照。** 临时 `Projector` 从 `previousState` 起步时 `messagePositions` 是空的，因此重放 `[after, upTo]` 时：

- 若某条新消息回复/置顶了 `after` 之前（已进摘要）的消息，渲染出的 `<in-reply-to>` / `<message-pinned>` 只有 id 和平台自带的 `quote` 文本，没有本地预览正文；`listCandidates` 会因此低估少量 token（预览最多 100 字符）。
- 对 `after` 之前消息的编辑/撤回在临时投影器里是 no-op；这与压缩后的真实上下文一致（那些节点本来就不在活跃窗口里），只是这些事件不会被写进新摘要。

这是现有 `rebuildProjector` 已经存在的行为（压缩后从新游标重建同样会丢预览），不是本设计引入的。实现时把它作为注释写进 `ChatEventTimeline`，**不要**试图在临时投影器里补全历史节点。要彻底消除只能把 `messageId -> MessageSnapshot` 写进种子，体积随历史增长，不做。

### 保留窗口的业务目的与跨源切分算法

**保留窗口（`workingWindowTokens`）的目的与用法**：一句话——“远期历史看纪要（`<conversation-summary>`），眼门前正在干的活和刚聊的话看原件”。压缩时从最新记录往回数出约 `workingWindowTokens` 的近期原始条目留在游标之后不进摘要（既防止 step 间压缩把刚跑出的报错行号/命令输出压成概括句导致下一步工具循环“断片”，也保留群聊最近几十句话的原话语气和接话现场感）；压完后下一次 `snapshot()` 拼出来的上下文就是 `System + 新摘要 + 这段保留窗口原件 + 后续新记录 + Trailing`。实现 agent 在相关配置/切分入口注释中应交代清楚这一业务意图。

保留窗口必须**跨所有源合在一起全局算一个切点**，再映射回每个源各自的 `upTo` 游标，不能每个源独立算预算——因为聊天消息、`AgentStep`、后台任务完成通知在上下文里按时间交错咬合，分源独立切会导致「提问被压进摘要、回复它的 `AgentStep` 却裸留在保留窗口（或反过来）」的因果撕裂。

具体分 4 步：

1. **汇总全局候选并按归并同序排列**：
   - 按与 `AgentContext.snapshot()` 完全一致的时间线顺序（`externalTimelines` 在前，`BackgroundTaskManager` 次之，`StepJournal` 最后）收集各 `CompactableTimeline.listCandidates(prevCursor, prevState)`，每条带上 `(timelineIndex, timelineKey, cursor, estimatedTokens)`；
   - 按 **`(cursor.atMs, timelineIndex, cursor.id)` 升序**排列，与 `AgentContext.mergeTimelines` 的 `compareBy { it.entry.at }.thenBy { it.timeline }` 同序，保证“外部消息在前、它触发的 step 在后”。`mergeTimelines` 没有第三键，这里补 `id` 只是给跨源同毫秒、同下标的情况一个确定顺序。
2. **倒序共享同一个 `workingWindowTokens` 预算划一刀**：
   - 从末尾（最新）往前累加 `estimatedTokens`，直到再加下一条就会超过 `workingWindowTokens` 时停下，得到切分下标 `splitIndex`；
   - 口径区分：第 3 节触发压缩的 `maxContextTokens` 量的是**整次请求总输入水位**（含 `system`、上一轮 `<conversation-summary>`、所有消息与本步增量）；而这里的 `workingWindowTokens` 量的是**压完后尾部保留多少近期原始时间线条目的预算**，因此只累加各候选条目自身的 `estimatedTokens`（不含 `system`、上一轮摘要和 `trailingPrompt`）；
   - **保底保留最新 1 条**（`if (retainedTokens + itemTokens > budget && splitIndex < items.size) break`）：哪怕刚完成的 Step k 单步工具输出就超过了窗口预算，也把最新这一条留在原始窗口里、只压前面的历史，避免 Step k+1 刚要消费上一步的 `ToolResult` 就被压没了；
   - 若 `splitIndex <= 0`，说明全部未压缩历史都能装进工作窗口，按 `NothingToCompact` 跳过。
3. **把全局前缀 `items.subList(0, splitIndex)` 映射回每个源的 `upTo`**：
   - 同一个源内部 `timelineIndex` 相同，全局排序保持了单源内按 `TimelineCursor(atMs, id)` 的严格相对顺序；因此全局前缀投影到任意单源上，必然也是该源的一段严格前缀，不会有条目跨切点乱序。
   - 对每个 `timeline` 取它在 `toCompact` 中的最大游标 `upTo = toCompact.filter { it.timelineKey == timeline.key }.maxOfOrNull { it.cursor }`：
     - **`upTo != null`（该源有条目落入本次压缩范围）**：调 `timeline.prepareSlice(after = prevCursor, upTo = upTo, previousState = prevState)`，拿到待摘要的 `entries`、新游标和新 `state`；
     - **`upTo == null`（该源所有未压缩条目都落在尾部保留窗口内）**：**不调** `prepareSlice`，该源在 `checkpoint.cursors` 和 `checkpoint.states` 中原样继承上一轮检查点的值。
4. **全局 `cutoffAt`**：
   - 至少有一个源的游标比上一轮向前推进时切片才有效，`checkpoint.cutoffAt` 取 `toCompact.last().cursor.at`。

---

## 2. 检查点与表结构去聊天化

当前工作树已经把游标通用化成了 `cursors: Map<String, TimelineCursor>`（`cursors_json`）。在此基础上，把 `AgentCompactionsTable` 里的 `chat_title` 和 `users_json` 两列也收拢为一列通用的 `states_json`（`Map<String, JsonElement>`，与 `cursors` 对称，按 `timeline.key` 索引）：

```kotlin
data class CompactionCheckpoint(
    val agentId: String,
    val cutoffAt: Instant,
    val cursors: Map<String, TimelineCursor> = emptyMap(),
    val states: Map<String, JsonElement> = emptyMap(),
    val summary: String,
    val updatedAt: Instant,
)
```

聊天投影的 `{ chatTitle, users }` 作为 `"chat_events"` 这个 key 对应的 `JsonElement` 存在 `states` 里，`agent` 层不再感知聊天字段。

> **表结构迁移**：`openDatabase` 目前只调 `SchemaUtils.create`，不会修改已存在的表，仓库也没有迁移框架。本轮直接把 `chat_title` / `users_json` 换成 `states_json`；已有运行库需要删掉 `agent_compactions` 表（或整库）重建，不新增迁移机制。

---

## 3. `AgentLoop` 在 step 边界的统一自动压缩

「run 内 step 间压缩」和现有的「run 尾事后压缩」其实是同一个切点——**每次 `context.completeStep(...)` 落盘完成之后**。

### 触发切点与单步时间线

在 `AgentLoop.runLoop` 中，每个 step 的生命周期如下：

```text
Step k:
  1. enterReasoning()          ── 允许被外部新消息 interrupt()
  2. snapshot = context.snapshot()
  3. result = requestCompletion(snapshot)
  4. 若 toolCalls 非空：
       enterActing()           ── 禁止 interrupt()
       step = context.beginStep(...)
       toolResults = executeTools(...)
     若 toolCalls 为空（纯文本直接结束，不早退，与工具分支合流）：
       step = context.beginStep(...)
       toolResults = emptyList()
  5. completed = context.completeStep(step, toolResults)   // 两条分支统一落盘为 COMPLETED
  ──── ★ maybeCompactAfterStep(snapshot, completed, result.usage) ★ ────
     若超限且本轮未标记失败闩锁：
       enterCompacting()       ── 状态切为 COMPACTING，禁止 interrupt()
       内部切片组装前缀 + 业务压缩提示词 -> 单次 LlmCall -> 落盘 agent_compactions -> context.applyCompaction(checkpoint)
  ──────────────────────────────────────────────────────────────────────
  6. 若 toolResults.any { it.stillWorking } && stepCount < maxSteps：
       继续下一轮循环 -> Step k+1 回到 REASONING，snapshot() 直接读到瘦身后的新上下文
     否则（含 toolCalls 为空、stillWorking 全为 false、或已达 maxSteps）：
       退出循环 -> invokeOnCompletion 把状态切回 IDLE
```

这样设计有三个直接收益：

1. **绝不拆散 tool call / tool result 配对**：压缩一定发生在 `completeStep` 原子落盘之后，无论切点落在哪里，消息序列在协议上始终合法。
2. **用户回复零额外延迟**：在最后一轮调 `send_message`（`stillWorking = false`）结束时，消息在 `executeTools` 阶段已经发出去了，`completeStep` 之后的压缩不会拖慢用户收到回复的时间。
3. **消除外层竞态并删掉调度器胶水**：压缩在回到 `IDLE` 之前完成，天然互斥。`AgentLoop.runCompletions` / `StepCompletion`、`ChatSession.maybeCompact`、以及 `ChatAgentScheduler` 里的 `HoldReason.COMPACTING` 全部删掉（顺手消除了原先“先回 `IDLE` 唤醒调度器、后异步 `hold(COMPACTING)`”之间的竞态窗口）。**hold 机制本身保留**（`SchedulingCause.Hold/Release`、`SchedulingSnapshot.holds`、`ScheduleState.holds`、`evaluateScheduling` 的 holds 分支、`ChatAgentScheduler.hold()/release()`），`HoldReason` 暂时是空枚举；将来有真实的外部阻断需求（手动暂停、维护等）时再补具体原因。

### Step 结束后的水位计算（计入本步工具输出增量）

`result.usage.inputTokens` 只包含调用模型前那份 `snapshot` 的输入体积，不包含 Step k 刚产出的 `assistant` 和刚跑完的 `toolResults`（比如本步并行跑几个 `bash` 带回 30KB 输出）。因此在 `completeStep` 之后按增量判定水位：

```kotlin
val estimated = usage.inputTokens.takeIf { it > 0L }
    ?.plus(TokenEstimator.estimateEntry(completedStep))
    ?: snapshot.estimatedTokens
val decision = decideContextBudget(estimated, compaction?.maxContextTokens, contextWindowTokens)
// WithinBudget -> 继续；Compact -> 压一次；Overflow -> 停止并摘除
```

`usage.inputTokens` 优先用提供商返回的精确输入值，只对刚落盘的 `completedStep` 做本地增量估算，避免下一步请求直接撞上提供商硬上限（HTTP 400）；提供商没给数时才退回快照自带的估算。

两类 agent 走互斥的两条判断：传了 `compactAt` 的只会得到「继续」或「压一次」，永远不会用满；没传 `compactAt`（没有压缩策略）的才看模型窗口，超过就返回 `Overflow`，`AgentLoop` 记下体积与窗口后结束本次 run，由 `AgentRegistry` 把 agent 摘出注册表。

### 状态机：`AgentState.COMPACTING`

把 `AgentState` 扩为四态，保持全序递增：

```kotlin
enum class AgentState {
    IDLE,
    REASONING,
    ACTING,
    COMPACTING,
}
```

现有代码所有基于顺序的判断（`state > AgentState.IDLE`、`state == AgentState.REASONING`、`state == AgentState.IDLE`）语义全部自然成立：

- **外部消息照常入队，不打断压缩**：压缩期间群里来新消息时，`ChatSession` 照常写入实时 `Projector` 并调 `scheduler.onContextUpdated()`；因状态是 `COMPACTING`（`!= REASONING`），`agent.interrupt()` 返回 `false`，不会掐死跑到一半的压缩请求。
- **压缩完成后的衔接**：
  - **step 间压缩**：`applyCompaction` 推进各时间线游标并重建 `Projector` 后，循环切回 `REASONING` 跑 Step k+1，`snapshot()` 同时看到新摘要、保留窗口和压缩期间刚到的新消息；
  - **run 尾压缩**：压缩完成后循环退出、`COMPACTING -> IDLE`，调度器 `onAgentSettled()` 立即在瘦身后的上下文上拉起下一轮。
- **关机取消不受阻**：`Agent.close()` 直接取消 `AgentLoop.scope`，正在执行的压缩 `LlmApi.execute` 流收到 `CancellationException` 立即中止退出；盘上的上一份有效检查点与已完成的 step 保持一致。

---

## 4. 内部单次 `LlmCall` 压缩与前缀 KV 缓存对齐

既然 `COMPACTING` 已经是当前 `Agent` 自己的内部状态，**不再去 `AgentRegistry` 注册 `compact:<id>:<uuid>` 临时 `Agent`，也不再保留 `NoOpCompactionTool`**，而是直接由当前 `Agent` 组装一次内部 `LlmCall`：

1. **由同一个 `AgentContext` 组装待压缩消息序列（不包含尾部保留窗口）**：
   - 复用 `AgentContext` 自己的 `mergeTimelines` 和 `render`：把「置顶的上一轮 `<conversation-summary>`（若有）+ 各 `CompactableTimeline` 切出的 `PreparedTimelineSlice.entries`（按与 `snapshot()` 完全一致的来源下标顺序）」渲染出前缀 `messages`；
   - 在末尾**独立追加一条** `LlmMessage.User(listOf(LlmInputContent.Text(instructionPrompt())))`（同 `trailingPrompt` 一样独立成条，绝不并入前一条 `User` 消息的 `content` 数组，否则会改写最后一条前缀消息的 JSON 结构击穿缓存）。
   - 注意：不能把尾部保留窗口喂进这次 `LlmCall`，否则保留窗口会被提前写进摘要，压完后在上下文里出现双份。
2. **直接调用 `compactionLlm.execute(LlmCall(messages, system, tools))`**：
   - **当复用主模型**（`compaction.model == null || compaction.model == spec.model`）：
     - `system` 取 `context.systemPrompt()`；
     - `tools` 直接传 `loop.tools.map { it.toLlmTool() }`（含 `AgentRegistry` 自动附带的 `kill_task`）。因为这里直接调 `LlmApi` 而不经过工具执行循环，物理上不可能跑出任何工具副作用，同时 `tools -> system -> messages` 前缀与几秒前刚跑完的 Step k 字节级一致，直接命中正热的 KV 缓存。
   - **当配置了独立压缩模型**：
     - `system` 传 `"You are a conversation context compressor."`，`tools` 传 `emptyList()`。
   - 模型侧并发上限原本就在 `LlmApi` 内部的 `Semaphore` 上，直接调 `LlmApi.execute` 同样受限流保护。
3. **结果提取与落盘（不进 `StepJournal`）**：
   - 若返回内容包含任何 `LlmOutputContent.ToolCall` 或提取出的纯文本为空，视为本次尝试无效并进入重试；
   - 拿到有效纯文本摘要后，构造 `CompactionCheckpoint` 写入 `AgentCompactionRepository` 并调用 `context.applyCompaction(checkpoint)`，**不往 `StepJournal` 里写任何 step**。

---

## 5. 单次长 run 内的退避与校验

1. **`NothingToCompact`（工作窗口已覆盖全部条目）**：不重试，直接跳过本次压缩继续跑下一步。
2. **单次 run 内的失败闩锁（`compactionFailedInThisRun`）**：
   - 某一步自动压缩连续重试 `AgentCompactionSpec.maxAttempts`（默认 3）次全部失败（接口报错或模型违规输出 `ToolCall`）后，在本次 `runLoop` 局部变量置 `compactionFailedInThisRun = true`；
   - **本轮 run 剩余 step 不再重复触发压缩重试**，让模型尽力把当前工具循环收尾，避免还剩 N 步时每步都重试 `3 × 10s` 把会话硬卡几分钟；下一轮新 run 启动时自然恢复检测。
3. **`AgentSpec` 构造期强校验**：
   - `require(compaction == null || persistJournal)`：纯内存 agent 不支持压缩；
   - `require(compaction == null || externalTimelines.all { it is CompactableTimeline })`：启用压缩的 agent 所有外部时间线都必须接入游标推进（动态瞬时状态统一走 `trailingPrompt`），防止以后新增外部时间线忘了实现 `CompactableTimeline` 而静默漏在上下文里。

---

## 6. 单向无环装配与 `Agent.restore()` 恢复路径收拢

### 装配关系（无环，`AgentRegistry` 不存配方）

`AgentRegistry` 保持“不保存 `AgentSpec`”的职责不变。就像 `createAgent(id, spec)` 在创建当下根据 `spec.backgroundThreshold` 为该 agent 装配私有的 `BackgroundTaskManager` 一样：

- `AgentSpec` 把 `externalTimelines` 的类型从 `List<suspend () -> List<TimedEntry>>` 换成 `List<ExternalTimeline>`，并新增 `compaction`：
  ```kotlin
  val externalTimelines: List<ExternalTimeline> = emptyList(),
  val compaction: AgentCompactionSpec? = null,

  data class AgentCompactionSpec(
      val maxContextTokens: Long,
      val workingWindowTokens: Long,
      /** 为 null 时复用 AgentSpec.model，并保持 tools + systemPrompt 一致以命中前缀 KV 缓存。 */
      val model: String? = null,
      /** 拼在待压缩前缀末尾的业务压缩提示词（聊天传群聊摘要模板，子代理可传任务摘要模板）。 */
      val instructionPrompt: suspend () -> String,
      /** 单次切片失败后的重试上限与间隔；全部失败后本次 run 不再重试。 */
      val maxAttempts: Int = 3,
      val retryDelay: Duration = 10.seconds,
  )
  ```
  - `AgentSpec.init` 补三条校验：`require(compaction == null || persistJournal)`、`require(compaction == null || externalTimelines.all { it is CompactableTimeline })`、`require(compaction == null || (compaction.maxAttempts > 0 && !compaction.retryDelay.isNegative()))`；
  - `AgentContext.init` 校验 `compactableTimelines` 的 `key` 互不重复（`cursors` / `states` 都按 key 索引，重复会静默覆盖）；`CompactionCheckpoint.CHAT_EVENTS_CURSOR` 等常量随之删掉，key 由各 timeline 自己声明。
- `AgentRegistry.createAgent(id, spec)` 在创建该 `Agent` 的那一刻手里就有完整的 `spec`：
  - 解析 `mainLlm = requireNotNull(llms[spec.model])`；
  - 若 `spec.compaction != null`，校验 `compactionRepository != null`，直接从 `llms` 解析 `compactionLlm = requireNotNull(llms[spec.compaction.model ?: spec.model])`、算出 `reuseMainModel = (spec.compaction.model == null || spec.compaction.model == spec.model)`；
  - 构造归属该 `Agent` 的 `ContextCompactor`（持有 `context`、`compactionLlm`、`reuseMainModel`、`tools.map { it.toLlmTool() }`、`spec.compaction`、`compactionRepository`），传给 `AgentLoop`。
- 依赖完全单向：`AgentRegistry.createAgent -> ContextCompactor -> LlmApi / AgentContext / AgentCompactionRepository`。`ContextCompactor` 不反向持有 `AgentRegistry`，`EdelweissApp`、`ChatSessionRegistry`、`ChatSession` 也不再单独构造或传递 `ContextCompactor`。
- **聊天模板的归属**：`compaction-trailing.peb.md` 是聊天业务模板，`COMPACTION_PROMPT_TEMPLATE` 常量从 `ContextCompactor` 移到 `ChatSession` companion；`ChatSession.createRunningState()` 把 `chatConfig.compaction` 映射成 `AgentCompactionSpec`，`instructionPrompt = { PromptRenderer.render(COMPACTION_PROMPT_TEMPLATE) }`。`agent` 包不再认识任何聊天提示词。
- **`ContextCompactor` 与 `AgentContext` 的包内协作接口（零额外查库）**：
  - 未超限的普通 step 在 `AgentLoop.maybeCompactAfterStep` 里做完两行内存加法判断即直接返回，不触碰 `checkpoint` 也不查库；
  - 真正进入压缩时，`AgentContext` 本就是当前生效 `CompactionCheckpoint` 的唯一内存持有者（`snapshot()` 开头已通过 `restore()` 载入内存，`applyCompaction` 时原地更新），且与 `ContextCompactor` 同在 `agent` 包内：直接在 `AgentContext` 上提供 `internal fun currentCheckpoint(): CompactionCheckpoint?`（纯内存读取）以及复用自身 `mergeTimelines` / `render` / `systemPrompt` 组装压缩请求的 `internal` 方法。
  - `applyCompaction(checkpoint)` 只对 `(cursor, state)` 相对上一轮发生变化的 timeline 调 `applyCheckpoint`；没推进的源（例如本次只压了 step、聊天事件全在保留窗口）保持原样，避免无谓重建聊天 `Projector`。

### `restore()` 与现有三条恢复路径的合并约定

把原先散在 `AgentContext.ensureCheckpointLoaded()`、`journal.restore()`、`ChatSession.start()` 三处的恢复逻辑，统一收拢为幂等的 **`AgentContext.restore()`**（对外由 `Agent.restore()` 转发）：

1. **`AgentContext` 保留 `compactionRepository: AgentCompactionRepository?`**：
   - `persistJournal = true` 时由 `AgentRegistry` 传入，`persistJournal = false`（临时 agent）时传 `null`。
2. **删掉 `ensureCheckpointLoaded()`，统一为 `AgentContext.restore()`**：
   用一把 `Mutex` + `restored: Boolean` 保护，只执行一次，内部严格按以下两步顺序执行：
   ```kotlin
   suspend fun restore() = restoreMutex.withLock {
       if (restored) return@withLock
       val loaded = compactionRepository?.load(agentId)
       checkpoint = loaded
       // 第一步：先把 (cursor, state) 分发给所有 CompactableTimeline（外部时间线 + 后台任务适配器 + StepJournal 适配器）。
       // 注意：loaded == null（从未压缩过）时也必须调用 applyCheckpoint(null, null)，
       // 这样 ChatEventTimeline 在无检查点冷启动时也会从头回放 chat_events 建好 Projector。
       for (timeline in compactableTimelines) {
           timeline.applyCheckpoint(
               cursor = loaded?.cursors?.get(timeline.key),
               state = loaded?.states?.get(timeline.key),
           )
       }
       // 第二步：再调 journal.restore()。
       // 此时 PersistentStepJournal 已经在第一步拿到了初始 cursor，只从 DB 加载游标之后的 step。
       journal.restore()
       restored = true
   }
   ```
3. **`snapshot()` 里的调用关系**：
   - `snapshot()` 开头不再分别调 `ensureCheckpointLoaded()` 和 `journal.restore()`，**只保留一行 `restore()`** 作为幂等兜底：
     - 外层已显式调过 `agent.restore()` 时，看到 `restored == true` 直接 O(1) 跳过；
     - 外层未显式调过的持久化 agent（如未来的子代理，或被 LRU 淘汰后重新 `getOrCreate` 的持久化 agent），在首次 `snapshot()` 时自动完成懒恢复。
4. **`ChatSession.start()` 的线性三步接法（拆开原 `createRunningState()`，无环）**：
   - `ChatSession` 移除对 `AgentCompactionRepository` 和 `ContextCompactor` 的直接依赖，也不再在 `start()` 里自己查库调 `rebuildProjector`；
   - 原 `createRunningState()` 拆为“注册并恢复 agent”与“启动运行态协程”两段，在 `lifecycleMutex` 内严格按三步走：
     1. **注册 `Agent`**（此时 `this.state` 仍为 `null`，尚无任何后台协程或队列）：构造 `activeTools`，调用 `agentRegistry.getOrCreate(agentId)` 将成员字段 `chatEventTimeline` 传入 `AgentSpec`；
     2. **同步恢复**：调用 `agent.restore()`——内部触发 `chatEventTimeline.applyCheckpoint`，因 `this.state == null` 直接在当前协程同步跑完 `rebuildProjector`，随后恢复 `journal`（确保首批实时消息进入投影和 `@mention` / 回复判定前 `Projector` 已就绪）。若 `agent.restore()` 抛错，立刻调 `agentRegistry.remove(agentId)` 回滚并向上抛错，保持“历史恢复失败不注册 agent、不启动后台协程”的原契约；
     3. **启动运行态**：投影与 journal 均恢复完毕后，再创建 `scheduler`、`scope`、`eventQueue`、`compactionCommands` 与 `consumerJob`，封装为 `RunningState` 赋给 `this.state` 并启动协程（此后运行期的 `applyCheckpoint` 看到 `this.state != null`，自动走 `compactionCommands` 串行队列）。
   - **清理顺序**：`runSettledListeners.clear()` / `humanLikenessTracker.clear()` / `resetTriggerState()` 必须放在第 1 步 `createTools(this)` 之前——`createTools` 会通过 `session.onRunSettled(...)` 注册工具回调，晚清会把刚注册的回调清掉。
5. **临时 agent（`persistJournal = false`，如媒体识图）**：
   - 外层不调 `agent.restore()`；
   - 首次 `snapshot()` 顺带走 `restore()` 时，`compactionRepository` 为 `null`；由 `AppendOnlyTimeline` 适配的 `TemporaryStepJournal` 在 `applyCheckpoint(null, null)` 时不会调 `advanceCursor`，`restore()` 本身也是空操作，置 `restored = true` 立即返回，零 DB 访问。
6. **`lastCompletedStep` 的活跃窗口语义**：
    - `AgentContext.lastCompletedStep`（供 `hasUnfinishedToolLoop` 与 `ChatSession.interruptedAfterStepId` 读取）只代表**当前活跃（未压缩）窗口内**的最后一条已完成 step；
    - `restore()` 和 `applyCompaction(checkpoint)` 推进游标后，同步将 `lastCompletedStep` 刷新为 `journal.completedSteps().lastOrNull()`：若连最后一条 step 都已被后续海量新消息挤出保留窗口、折进了 `<conversation-summary>`，其原始工具调用循环已不在活跃消息中，返回 `null`（不再注入“继续上一轮原始工具循环”的被打断提示）即为预期行为。

---

## 7. 实现顺序（建议）

1. `agent` 包新增 `ExternalTimeline` / `CompactableTimeline` / `CursorEntry` / `AppendOnlyTimeline`；
2. `CompactionCheckpoint.states` 与表 / repository 改造（`states_json`）；
3. `AgentContext.restore()` / `applyCompaction` / `compactableTimelines` 与 key 校验；
4. `ContextCompactor` 改为持有 `context` / `compactionLlm` / `tools`，内部组装前缀并单次 `LlmCall`；
5. `AgentLoop` 的 `COMPACTING` 状态与 `maybeCompactAfterStep`；
6. `ChatSession` 的 `ChatEventTimeline`、`start()` 三步化；
7. 删除 `runCompletions` / `StepCompletion` / `maybeCompact` / `ContextCompactor` 旧参数（hold 机制保留）；
8. 更新 `MediaDescriber`、demos、`BackgroundTaskManagerTest` 的调用点，跑一次编译与现有测试。
