# 多路时间线与上下文压缩

在 Edelweiss Next 里，一个 agent 看到的不是一条单线的「对话历史」，而是多条彼此独立的时间线：外部世界里随时发生的事（聊天消息、后台任务结果、一次性识图输入等），以及内部世界里 agent 自己跑过的 step。

`AgentContext` 负责在每次调用模型前把这些时间线拉成一份有序的上下文；当时间线越积越长、逼近模型窗口上限时，上下文压缩负责把远期历史折成一份摘要、只留近期原件，并同步推进每条时间线的游标。这份文档从多路时间线的设计讲起，一路讲到上下文怎么组装、什么时候压、压掉什么、怎么压、压完怎么恢复。

## 多路时间线

### 为什么是多路时间线

早期雪绒花是菜花（Cahciua）的 fork，多路时间线是在菜花设计基础上的延续与扩展，围绕三条原则展开：

- **不维护上下文，而是维护上下文的构造过程。** 这条原则继承自菜花：聊天时间线本身不持久化最终渲染好的文本，而是从事件流确定性回放出来的；冷启动重放与实时运行产生完全一致的上下文序列，每一段都能独立测试与评测。它天然和 agent 内部的工具调用记录形态不同。
- **一类事件、一条时间线、一张表。** 菜花原本是聊天事件与内部 turn 记录的 2 路归并，后台任务只能通过 hack 伪装成聊天事件塞进同一套渲染里（拿聊天当总线用）。底层既然是关系型数据库，干脆扩展成「一类事件一条时间线一张表」：各自建表维护，送给模型前按序号顺序「编织」成一份上下文——能被编织的自然是线，这就是叫时间线（Timeline）而不是收件箱（Inbox）的由来（同时「信箱」一词已用于 agent 间通信）。
- **时间线是只读的，与触发运行的调度器彻底解耦。** 早期基于菜花时，agent 会被时间线的写入副作用自动唤起；现在外部时间线只管变化，只有外部调度器决定调度时，agent 才启动并读取所有外部时间线编织成输入。这样每一次 LLM 请求都有明确原因，能自然支持两个群聊里的现实需求：
  - **防抖**：群聊不同于单人对话框，需要等人类把话说完；
  - **弱事件不触发**：例如消息被点了 reaction，它照常进入外部时间线，但不应该触发一次 LLM 请求。

![多路时间线归并示例](images/multi-timeline-merge.svg)

### 统一条目与统一序号

不管是群聊里的消息、后台命令的完成通知，还是 agent 自己刚跑完的一个 step，进到 `AgentContext` 时都统一成 `TimelineEntry`，并带一个序号：

```kotlin
interface TimelineEntry {
    val seq: Long
    fun toMessages(): List<LlmMessage>
}
```

持久化 agent 的 `seq` 由数据库里的 `clock` 表发放。表只有一行，`last_seq` 是计数器；`Sequencer.next()` 在一个事务里把它加一并返回新值，所有持久化 agent 共用这一条序号线。纯内存 agent（`persistJournal = false`，如视觉会话）使用自己的 `InMemorySequencer`，只在内存里递增，不访问数据库；同一个 agent 的外部时间线和 step 共用这个内存序号源。每个来源在条目进入自己的时间线的那一刻取号：

- 聊天事件在 `INSERT INTO chat_events` 的同一事务里取号。识图、补全成员信息这类异步处理期间消息还没有进入时间线，也就不占号。
- 后台任务的完成通知在更新终态的同一事务里取号；任务启动时只分配任务 ID。
- agent step 是唯一的例外：它在 `snapshot()` 时先占一个号，等 `beginStep` 落盘时直接用这个号，因为 step 的逻辑位置是开始这次 step 的那一刻。

序号允许有空洞，比如快照占号后模型调用失败、最终没有 step 落盘；空洞不影响先后关系。墙上时间 `receivedAt`、`occurredAt`、`stepStartedAt`、`completedAt` 继续保留，只用于展示和审计。

`AgentContext` 只认 `List<TimelineEntry>`，不识别任何具体来源类型。同一平台消息的重复投递、当前 loop 自己发送产生的回声，都由产出时间线的具体层（例如聊天渲染/投影层）在交出条目之前处理干净，不进归并逻辑。

### 外部时间线与内部时间线

时间线按来源分成两侧：

- **外部时间线（`ExternalTimeline`）。** 定义为一个函数式接口 `ExternalTimeline { suspend fun currentEntries(): List<TimelineEntry> }`。每个来源直接交出自己**最新**的、按 `seq` 升序排好的条目；默认不加锁的 `withSnapshotBarrier` 包住本次快照的占号和读取，会原地改写旧节点的来源覆盖它来和写入互斥：
  - 长期来源：例如 `ChatSession` 提供的聊天事件时间线、`AgentRegistry` 为启用后台任务的 agent 装配的已完成任务时间线；
  - 一次性临时来源：例如媒体识图这类临时 agent，直接传一个 `ExternalTimeline { listOf(entry) }` 即可。
- **内部时间线（`StepJournal`）。** 记录当前 agent 自己跑过的 step。`AgentStep` 本身实现 `TimelineEntry`：`seq` 取开始这次 step 时快照预先占的号，`stepStartedAt` 只用于审计；`toMessages()` 按原始顺序输出这一步的 assistant 内容和工具结果，因此同一个 step 的 tool call 和 tool result 始终绑定在一起。
  - 由 `AgentSpec.persistJournal` 决定用持久化实现（`PersistentStepJournal`）还是纯内存实现（`TemporaryStepJournal`）；只有状态为 `COMPLETED` 的 step 才会进入上下文。
  - 进入上下文前会经过 `visibleSteps`：始终剥离其他模型留下的 reasoning（避免换模型后回放不兼容的签名），并按 `trimStaleSteps` 决定是否裁剪过旧的 step 内容。

### 归并与渲染：`AgentContext.snapshot()`

每次 step 开始前，`AgentContext.snapshot()` 按固定顺序把多路时间线组装成发给模型的 `messages`：

1. **恢复检查点。** 调用幂等的 `restore()`，确保冷启动时各时间线已同步到上次落盘的游标，并拿到当前生效的 `CompactionCheckpoint`。
2. **在同步栅栏内先占号，再读外部时间线。** 先依次进入每条 `externalTimelines` 的 `withSnapshotBarrier`，在其内取 `snapshotSeq = sequencer.next()`，再记 `startedAt = clock.now()` 供审计，然后依次读取每条时间线的 `currentEntries()`，只保留 `seq < snapshotSeq` 的条目。模型调用和工具执行期间落盘的新外部消息会拿到更大的序号，自然落入下一次快照，不会夹进当前 step；会原地改写旧节点的来源在栅栏内挡住写入，占号后的新编辑不会在读取前改掉旧节点。
3. **读内部 journal。** 取 `journal.completedSteps()` 并经过 `visibleSteps` 处理。
4. **多路归并（`mergeTimelines`）。** 把所有外部时间线排在前面、`stepJournal` 放在最后，用小根堆做一次 K 路归并（复杂度 $O(N \log K)$）：
   - 排序键为 `(seq, 来源下标)`；同一个 agent 各时间线的序号来自同一个序号源，来源下标只用于保证比较器全序。
   - **快照占号保住因果顺序。** 这次 step 用 `snapshotSeq`，它看到的外部条目都更小，之后落盘的条目都更大；所以一条消息触发的 assistant 回复一定排在它后面。
   - 同一条聊天事件渲染出的多个节点共用该事件的 `seq`，由同一条时间线保持原来的节点顺序。
   - 如果存在上一轮压缩摘要，以 `SummaryTimelineEntry` 固定置顶。
5. **渲染与折叠。** 对归并后的条目逐条调用 `toMessages()`，把连续的 `User` 消息内容折叠成一条 `LlmMessage.User`。如果配置了 `trailingPrompt`，单独追加在末尾成为一条独立 `User` 消息，避免改写前一条 `User` 消息的结构而破坏前缀 KV 缓存。

### 时间模型与前提

- **顺序由序号决定。** 持久化 agent 的序号来自数据库全局时钟，纯内存 agent 的序号来自自己的内存计数器。墙上时间只用于展示和审计；模型看到的 XML 里的 `t` 仍按系统时钟渲染，系统时钟不准时显示的时间仍可能错。排序、快照边界和压缩游标都不再读取墙上时间。
- **取号时刻是条目进入时间线的时刻。** 聊天事件在 `INSERT` 事务里取号，后台任务完成通知在写成终态的同一事务里取号。异步处理拖得再久，消息也只是晚一点进入时间线并拿到更靠后的号，不会带着旧序号插到已经发生过的 step 中间。
- **快照先占号。** `snapshot()` 占到的号同时是这次 step 的排序键；快照只收序号更小的外部条目，推理期间落盘的消息序号更大。占号后没有落盘 step 时序号留下空洞，不影响语义。
- **快照栅栏隔离内存投影。** 聊天时间线的投影器由串行循环原地改写，快照在栅栏内占号并读取，串行循环应用事件和压缩换投影器也取这把锁，所以读写不会交错，占号后落库的新编辑也不会提前改写旧节点。事件先落盘再经传输缓冲和串行队列喂进投影器，已落盘但还没进入投影的事件仍可能赶不上本次快照，下一份快照才看到；这段队列延迟仍是已知边界。
- **压缩游标就是一个序号。** `TimelineCursor` 只有 `seq` 一个值；数据库按 `seq > cursor ORDER BY seq` 读取，判断游标过期和单调推进都只比较这个数。
- **不做归并缓存。** 因为有上下文压缩原子掐头，各条时间线的未压缩长度被窗口封顶（通常几十到几百条），来源数 $K$ 又是很小的常数（目前 3～4 条），每次直接做 $O(N \log K)$ 归并足够快，不必为了不存在的瓶颈引入缓存与增量解析复杂度。

## 上下文压缩

长期运行的 agent 会不断往时间线里追加内容，模型的上下文窗口总有装不下的一天。压缩是 `agent` 层的通用能力，不绑定聊天：把远期历史换成一份摘要，近期原件原样留着。任何 agent 都可以在配方里配一段 `AgentCompactionSpec`；不配的 agent 也有自己的归宿（见「未配置压缩的 agent」）。

## 触发时机

压缩分两条线：日常在每个 step 落盘之后后台异步触发，物理窗口红线在发请求之前同步兜底。

![一次运行里的切点](images/compaction-cut-point.svg)

一次运行由若干 step 组成，每个 step 是「调一次模型，把 assistant 消息和工具结果作为一个整体写进 journal」。日常对话中，step 落盘后 `AgentLoop` 进入不可打断的 `AFTER_STEP` 状态，把这一步的结果交给 `ContextBudgetHook`。hook 估算上下文占用，超过 `maxContextTokens` 就把压缩派发到后台，本次运行不等它，直接回到推理跑下一个 step；只有估算已经超过模型物理窗口的安全上限（`contextWindowTokens` 的 80%）时才同步等它跑完。压缩完成后的游标替换和取快照互斥，运行中的 step 看到的要么是替换前的上下文，要么是替换后的。

当 bot 离线很久或程序停机重启后一次性涌进大量积压事件时，第一轮还没来得及跑到 `AFTER_STEP` 就可能直接撞穿模型窗口。因此每次 `snapshot()` 之后、发模型请求之前，`AgentLoop` 还会经过 `AgentHook.beforeStep`（此时仍处于可打断的 `REASONING`，不新增状态）：如果快照加上工具 schema 已经超过模型物理窗口的 80%，`ContextBudgetHook` 会先同步等待压缩完成，再让 `AgentLoop` 重新取一次快照并循环复查（最多连续刷新 3 次，防止压缩期间持续涌入新消息导致死循环）；若压缩失败或超过刷新上限，本次运行直接以 `STOPPED` 收尾，不向提供商发出注定超窗的请求。压缩任务跑在 `Agent.backgroundScope` 上且全局去重，等待期间就算收到新消息打断了 `AgentLoop`，后台压缩本身不会被取消，下一轮拉起会直接复用到同一个在飞任务。

切点选在这里有三个原因：

- **tool call 和 tool result 不会拆散。** 压缩只切完整落盘的 step，无论切点落在哪里，消息序列在协议上始终合法。
- **用户收到回复不因此变慢。** 最后一轮 `send_message` 在工具执行阶段就发出去了，之后的压缩不和用户抢时间。
- **压缩期间不会被新消息掐断。** `AFTER_STEP` 状态下 `interrupt()` 返回 `false`，群里这时来的新消息照常进上下文，压缩完的下一次快照一起看到。

旧版的自动压缩也是后台跑的：跑完写回游标，下一轮请求直接读到瘦身后的上下文。区别是旧版没处理交错，压缩和取快照可以撞在一起。

手动压缩：聊天会话收到 `/compact` 时调用 `Agent.compact()`，它和自动压缩共用同一个在飞任务，等它跑完再按结果回一条群消息。游标替换和取快照互斥，所以不需要等 agent 空闲，也不 hold 调度器；离线期间不响应。

### 水位的计算

模型返回的 `usage.inputTokens` 是调模型之前那份快照的体积，不包含这一步刚产出的 assistant 消息和工具结果。所以判定水位时用这个数加上刚落盘的 step 的本地估算：

```kotlin
val estimated = completion.usage.inputTokens.takeIf { it > 0L }
    ?.plus(TokenEstimator.estimateEntry(completion.step))
    ?: (completion.snapshot.estimatedTokens + toolsTokens)
```

举个例子：这一步并行跑了三个 `bash`，带回 30 KB 输出，模型报的上一次输入是 100k token。按 100k 判「还很宽裕」就错了，下一次请求会直接撞上提供商的硬上限。加上这 30 KB 的估算之后，才知道该压了。模型没报数（报错、或者用量字段缺失）时退回快照自带的估算值并补上工具 schema。

### 三档结论

`decideContextBudget` 给出三档结论，两类 agent 走的是互斥的两条判断：

| 结论 | 什么时候出现 | 接下来 |
| --- | --- | --- |
| `WithinBudget` | 还没到水位 | 继续下一个 step |
| `Compact` | 配了压缩，超过 `maxContextTokens` | 压一次，然后继续 |
| `Overflow` | 没配压缩，超过模型窗口 | 通知注册表摘除这个 agent，本次运行停下 |

配了压缩的 agent 只会得到前两档，压不下来也不会被拆；没配压缩的 agent 只会得到第一档和第三档，历史本来就不需要保留，超过窗口就该丢掉了。

## 切点与保留窗口

![压缩前后的上下文](images/compaction-window.svg)

`workingWindowTokens` 是保留窗口的预算：从最新的记录往回数出这么多 token 的近期原件，留在游标之后不进摘要。远期历史看纪要，眼门前正在干的活和刚聊的话看原件。

为什么不全部压掉？因为摘要会丢细节。step 刚跑出来的报错行号、命令输出，压成一句概括之后，下一步的工具循环就接不上了；群聊最近几十句话的原话语气和接话现场，压成摘要之后也找不回来。

### 跨来源的统一切点

聊天消息、`AgentStep`、后台任务完成通知在上下文里按序号交错咬合。每个来源各自算预算会出问题：用户的一句提问被压进了摘要，回复它的那个 step 却裸留在保留窗口里，模型看到的就是一段没有前因的回复。

所以所有来源共用一个保留预算。因为每条时间线自己的候选已经按游标排好序，实现上不必归并成一条全局序列：各来源末尾各放一个指针，从新往旧数，每轮在各来源当前的末尾候选里取序号最大的一条划进保留窗口，直到累计超过预算。每个来源的指针停在哪儿，它前面的那一段就是要压掉的前缀。

举个例子。假设 `workingWindowTokens` 是 8k，未压缩的条目从旧到新是：

| 条目 | 来源 | 估算 |
| --- | --- | --- |
| 群友的三句闲聊 | 聊天事件 | 300 |
| 我回复其中一句 | step | 800 |
| `bash` 跑测试的输出 | step | 9k |
| 群友的新消息 | 聊天事件 | 200 |
| 我刚发的回复 | step | 700 |

从最新往前累加：700、900、9.9k，到这里已经超过 8k，停下。保留窗口是最后三条（200 + 700 + 9k），被压掉的是前面两条（300 + 800）。切点映射回来源：聊天事件的游标停在「群友的三句闲聊」，step journal 的游标停在「我回复其中一句」。

三个细节：

- **至少保留最新一条。** 哪怕最新那一条自己就超过了预算，也把它留在窗口里、只压前面的历史。否则刚跑完的工具结果会在下一步要消费它之前被压没。
- **保留窗口不撑破模型安全上限。** 从第 2 条起，如果把下一条划进保留窗口会让累计体积超过模型物理窗口的 80%（扣掉 system 和 tools），就在它之前停住，把它划进待压前缀，避免保留窗口自身超窗而压不下来。
- **全部条目都装得进窗口时不压。** 这时切点落在最前面，按 `NothingToCompact` 跳过，不算失败。

两个预算量的不是同一件事：`maxContextTokens` 量的是整次请求的总输入（system、上一轮摘要、所有消息和本步增量），`workingWindowTokens` 只量压完后尾部保留多少条原件。

### 超出模型物理窗口时的掐头裁剪

`ContextCompactor` 切出保留窗口之前的所有待压前缀后，会按模型物理窗口的 80%（`safeWindow`，扣掉 system、tools schema、上一轮摘要与压缩指令的固定开销）核算本次压缩能装下的前缀预算：

- 积压量没超过预算时一字不丢，一次全部压进摘要（例如 `maxContextTokens = 128k` 但模型实际窗口是 1M，离线积压 400k 时一次就能完整压完）；
- 积压量连模型物理窗口的 80% 都装不下时，从保留窗口起点往前倒推，划出能装进预算的最新一段前缀，更早的远古条目被跳过（通过 `CompactionSession.slice(upTo, skipUpTo)` 推进各时间线游标；聊天时间线会先把跳过段重放一遍投影，保住最新的群名与成员表，再从该状态重放保留段）。压缩请求的上一轮摘要与保留段之间会插一条 `<history-trimmed>` 断层提示，随后发一次模型请求生成新摘要并原子落盘检查点。

## 可压缩时间线

![AgentContext 里的时间线](images/compaction-timelines.svg)

要参与压缩的时间线在 `ExternalTimeline` 之上实现 `CompactableTimeline`；外部世界里的来源由调用方提供，`stepJournal` 由 `AgentContext` 自己包成一条。接口多出两个方法：`prepareCompaction` 打开一次压缩的只读会话 `CompactionSession`，会话持有还没压的条目和 token 估算（`candidates`），切点定好之后在同一份快照上切出前缀（`slice(upTo)`）；`applyCheckpoint` 在检查点落盘或冷启动时推进游标。会话只读数据，真正改内存状态只在 `applyCheckpoint` 里做。每条时间线每次压缩只加载一次数据，候选估算和切片看到的是同一份快照。

来源其实只有两种形态：

- **追加式。** 每条记录独立，切点定好后直接截取。step journal 和后台任务完成记录都是这种，用 `AppendOnlyTimeline` 包装一下就行，它们自己不需要知道压缩的存在。后台任务这条由 `AgentRegistry` 装配好，和配方里的 `externalTimelines` 并在一起交出去。
- **带派生状态。** 聊天事件要经过投影器折叠成节点，后面的编辑、撤回会改写前面的节点，投影器还记着群名和成员表。切在某个游标时，要对被切走的前缀重放一遍投影，才能拿到切点那一刻准确的群名和成员表。

第二种是第一种在「状态为 null」时的特例，所以接口是同一个。

聊天事件这条时间线在 `ChatSession` 里，实现上有三处值得知道：

- `prepareCompaction` 只查一次库，把事件读进会话。`candidates` 用上一轮检查点里的群名和成员表起一个临时投影器，把事件依次喂进去，记下每条事件创建或改写了哪些节点，并按这些节点相对上一次写入的 token 差归因到当前事件。投影模式下编辑会原地改写原消息，扩写出来的 token 因此记在编辑事件上，切在原消息与编辑之间时前缀估算仍按原消息当时的内容算。这样估出来的数和 step、后台任务用的是同一把尺子。
- `slice(upTo)` 在内存里对选定的前缀重放一遍投影，产出待摘要的条目和切点时刻的群名、成员表。
- `applyCheckpoint` 在当前协程读库重放出新投影器：会话还没启动时直接换上；运行期只把「换投影器」投给会话自己的串行队列，队列换上之后再消费已入队的事件。读库重放因此不占事件消费；读库之后才提交的事件 ID 更大，换完照常喂进新投影器。
- 运行时快照在聊天时间线的栅栏（与串行循环共享的投影锁）内读取 `currentEntries()`；串行循环应用事件和换投影器也取同一把锁，读取期间不会撞上原地改写或投影器切换。

### 已知的边界

切点存下来的聊天状态只有群名和成员表，没有消息快照。临时投影器从这份状态起步时，不认识游标之前的消息。所以：

- 新消息如果回复了已经被压进摘要的消息，渲染出来的引用只有 id 和平台自带的引用文本，没有本地预览，token 会少估一点。
- 对游标之前消息的编辑和撤回，在临时投影器里是空操作，不会写进新摘要。

这是压缩后重建投影时本来就有的行为，不是压缩引入的。这是暂时的取舍：以后会做查消息工具，模型能根据 reply to 的 message id 自己把被引用的消息查回来。

## 压缩请求与前缀缓存

![两次请求的前缀](images/compaction-kv-prefix.svg)

`ContextCompactor` 把上一轮摘要和各来源切出的前缀按归并顺序渲染成消息，在末尾单独追加一条压缩提示词，然后直接发一次 `LlmCall`。这次调用不经过工具执行循环，也不往 journal 里写 step。

摘要始终由主模型来写，`tools`、`system` 和 `tool_choice` 与几秒前刚跑完的那个 step 完全一致。`tool_choice` 不在 `LlmCall` 里，是三个协议适配器各自从模型配置写进请求的，压缩请求走同一个 `LlmApi` 实例，所以自然一致。模型可能刚把这段前缀的 KV 缓存算热，压缩请求直接命中，省一次全量预填充。

提示词单独成一条 `User` 消息，不并进前一条消息的内容里。合并会改写最后一条前缀消息的结构，缓存就匹配不上了。保留窗口也不喂进这次请求，否则它会被提前写进摘要，压完之后上下文里出现两份。

### 主模型强制工具调用时

主模型配了 `ToolChoice.FORCE` 时，提供商强制工具调用、不允许纯文本，而摘要默认从纯文本里提取，所以这条路走不通。压缩请求既不能改 `tool_choice`，也不能换 tools 列表：Anthropic 把 tools、system、messages 和 `tool_choice` 一起算作缓存键，改了其中任何一项，前面已经算热的缓存就失效了。所以只能借用工具列表里现成的某个工具，把完整摘要写进它的某个字符串参数，再从 `ToolCall` 的参数里取出来。提示词末尾会追加一段说明告诉模型这么做。这个调用不经过工具执行循环，没有副作用。

借哪个工具由调用方在 `AgentCompactionSpec.forcedSummaryTool` 里声明，`agent` 层不认识任何具体工具名。聊天声明成 `stay_silent` 的 `reason` 参数，前提是它按 `tools.staySilent.recordReason` 装配出了这个参数，否则不声明。声明了工具但工具列表里没有它、或者它没有这个参数，`ContextCompactor` 在装配时会打一条 error；FORCE 下没有可用的声明，压缩会一直失败。

### 结果校验与重试

默认从纯文本提取：模型返回的内容里有工具调用，或者提取出来的文本是空的，这次尝试就算无效。借工具承载时则是：工具调用不止一个、调用的不是声明的那个工具、或者承载参数是空的，算无效。无效的尝试按 `maxAttempts`（默认 3 次）和 `retryDelay`（默认 10 秒）重试。重试只覆盖「切片、生成摘要、保存检查点」这一段；检查点已经写盘、只是应用到内存失败时不重试，因为盘上已经是新检查点，重启恢复会以它为准。

某一步压缩用完重试次数之后，hook 记下「本次运行已失败」，剩下的 step 不再发起压缩。否则还剩十几步时每一步都连续重试，容易触发某些提供商的风控。下一次运行开始时重新判断。同一时间只有一个压缩任务：上一个还没跑完时再触发就直接跳过。

## 检查点与恢复

一次压缩落盘一个 `CompactionCheckpoint`，每个 agent 一条，后面的压缩原地覆写：

```kotlin
data class CompactionCheckpoint(
    val agentId: String,
    val cutoffSeq: Long,
    val cursors: Map<String, TimelineCursor>,
    val states: Map<String, JsonElement>,
    val summary: String,
    val updatedAt: Instant,
)
```

`cursors` 和 `states` 都按时间线的 `key` 索引（`agent_steps`、`background_tasks`、`chat_events`），所以以后加新的来源不用改表结构。聊天投影的群名和成员表就是 `chat_events` 对应的那份状态，`agent` 层看不到任何聊天字段。

### 冷启动

`AgentContext.restore()` 是幂等的，内部按这个顺序走：

1. 读出检查点，把 `(游标, 状态)` 分发给每条时间线。从没压缩过时也要分发一份 `null`，聊天时间线借此从头回放事件建好投影。
2. 再让 journal 从推进后的游标之后加载 step。

顺序不能反：journal 要先知道游标，才知道该从哪一条 step 开始加载。

`ChatSession.start()` 在进入运行态之前显式调一次 `agent.restore()`，保证第一批实时消息进入投影之前它已经就绪；失败就直接把 agent 从注册表摘掉并抛错。其余持久化 agent 没显式调过也没关系，第一次取快照时会自动走一遍。

### 检查点的应用

检查点写盘之后 `applyCompaction` 把它应用到内存：只对 `(游标, 状态)` 相对上一轮有变化的时间线调 `applyCheckpoint`。它和 `snapshot()` 抢同一把锁，替换过程中不会有请求读到半新半旧的上下文。写盘和应用这两步不可取消，中途取消会让盘上的检查点比内存里的新。比如这次只压了 step、聊天事件全在保留窗口里，就不重建聊天投影。全部时间线推进成功之后才切换内存里的检查点，中途失败时保持上一份，重试还能切到同一段历史。

## 装配

![Agent 的装配](images/agent-assembly.svg)

`AgentRegistry` 在 `getOrCreate` 命中未存活实例时按配方装配一个 agent，从壳开始：先建出只有 `id` 和 `tempStates` 的 `Agent`，把壳交给配方里的工具工厂和 hook 工厂，再建上下文、压缩器和执行循环，最后补进壳里。这样工具和 hook 在被建出来的那一刻就拿得到 agent。

压缩这条链是 `Agent → AgentLoop → hooks → ContextBudgetHook → ContextCompactor`，每一层只拿自己用得到的东西：

| 部件 | 拿到什么 |
| --- | --- |
| `ContextBudgetHook` | `ContextCompactor?`、模型窗口、工具 schema 估算、`Agent.backgroundScope`、用满时的回调 |
| `ContextCompactor` | `AgentContext`、主模型的 `LlmApi`、工具 schema、`AgentCompactionSpec`、模型窗口、不带参数的提示词闭包、repository |
| `AgentContext` | 外部时间线、journal、提示词 provider、repository |

配方里和压缩有关的字段：

```kotlin
val compaction: AgentCompactionSpec? = null

data class AgentCompactionSpec(
    val maxContextTokens: Long,        // 触发压缩的水位，按整次请求的输入算
    val workingWindowTokens: Long,     // 压完后保留多少近期原件
    val instructionPrompt: suspend (Agent) -> String = { HANDOFF_INSTRUCTION_PROMPT },
    val forcedSummaryTool: ForcedSummaryTool? = null,  // FORCE 下借来承载摘要的工具与参数名
    val maxAttempts: Int = 3,
    val retryDelay: Duration = 10.seconds,
)
```

`AgentSpec` 在构造时检查两件事：纯内存 agent（`persistJournal = false`）不支持压缩；启用压缩的 agent，它的每一条外部时间线都必须实现 `CompactableTimeline`，防止以后新增来源时忘了接游标，静悄悄地漏在上下文里。

聊天在配方里把 `chatConfig.compaction` 映射成 `AgentCompactionSpec`，提示词换成自己的群聊摘要模板，`agent` 层不认识任何聊天提示词。

## 未配置压缩的 agent

媒体识图这类一次性的 agent 不配压缩，历史本来就不需要保留。它们照样挂 `ContextBudgetHook`，只是 `ContextCompactor` 为 `null`，`decideContextBudget` 只看模型窗口：超过就返回 `Overflow`，hook 通知 `AgentRegistry` 把这个 agent 摘出注册表并关闭，本次运行停下。同一个 id 的下一次调用会按配方重新装配。
