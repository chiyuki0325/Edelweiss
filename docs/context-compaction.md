# 上下文压缩

一个群聊从早上聊到晚上，消息有几千条；一个 agent 连续跑几十个 step，每个 step 的工具输出几十 KB。模型的窗口就那么大，装不下的部分要么丢掉，要么换个办法留住。丢掉的话，模型会忘记自己十分钟前答应过什么；原样留着的话，请求直接被提供商拒掉。

上下文压缩的做法是：远期历史换成一份摘要，近期的原件原样留着。这份文档讲它在 Edelweiss Next 里怎么工作：什么时候压、压掉什么、怎么压、压完怎么恢复。

压缩是 `agent` 层的通用能力，不绑定聊天。任何 agent 都可以在配方里配一段 `AgentCompactionSpec`；不配的 agent 也有自己的归宿（见「没配压缩的 agent」）。

## 触发时机

压缩在每个 step 落盘之后触发，在后台执行。

![一次运行里的切点](images/compaction-cut-point.svg)

一次运行由若干 step 组成，每个 step 是「调一次模型，把 assistant 消息和工具结果作为一个整体写进 journal」。step 落盘后，`AgentLoop` 进入不可打断的 `AFTER_STEP` 状态，把这一步的结果交给 `ContextBudgetHook`。hook 估算上下文占用，到水位就把压缩派发到后台，本次运行不等它，直接回到推理跑下一个 step。压缩完成后的游标替换和取快照互斥，运行中的 step 看到的要么是替换前的上下文，要么是替换后的。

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
    ?: completion.snapshot.estimatedTokens
```

举个例子：这一步并行跑了三个 `bash`，带回 30 KB 输出，模型报的上一次输入是 100k token。按 100k 判「还很宽裕」就错了，下一次请求会直接撞上提供商的硬上限。加上这 30 KB 的估算之后，才知道该压了。模型没报数（报错、或者用量字段缺失）时退回快照自带的估算值。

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

聊天消息、`AgentStep`、后台任务完成通知在上下文里按时间交错咬合。每个来源各自算预算会出问题：用户的一句提问被压进了摘要，回复它的那个 step 却裸留在保留窗口里，模型看到的就是一段没有前因的回复。所以要把所有来源的候选条目合在一起，按 `(时间, 来源下标, id)` 排好序，从最新往前共用一个预算划一刀，再把这一刀映射回每个来源各自的游标。

举个例子。假设 `workingWindowTokens` 是 8k，未压缩的条目从旧到新是：

| 条目 | 来源 | 估算 |
| --- | --- | --- |
| 群友的三句闲聊 | 聊天事件 | 300 |
| 我回复其中一句 | step | 800 |
| `bash` 跑测试的输出 | step | 9k |
| 群友的新消息 | 聊天事件 | 200 |
| 我刚发的回复 | step | 700 |

从最新往前累加：700、900、9.9k，到这里已经超过 8k，停下。保留窗口是最后三条（200 + 700 + 9k），被压掉的是前面两条（300 + 800）。切点映射回来源：聊天事件的游标停在「群友的三句闲聊」，step journal 的游标停在「我回复其中一句」。

两个细节：

- **至少保留最新一条。** 哪怕最新那一条自己就超过了预算，也把它留在窗口里、只压前面的历史。否则刚跑完的工具结果会在下一步要消费它之前被压没。
- **全部条目都装得进窗口时不压。** 这时切点落在最前面，按 `NothingToCompact` 跳过，不算失败。

两个预算量的不是同一件事：`maxContextTokens` 量的是整次请求的总输入（system、上一轮摘要、所有消息和本步增量），`workingWindowTokens` 只量压完后尾部保留多少条原件。

## 两条时间线

![AgentContext 里的时间线](images/compaction-timelines.svg)

`AgentContext` 把外部世界、后台任务和 step journal 归并成一份上下文。这三条来源都要参与压缩，所以都实现 `CompactableTimeline`。它只有三个方法：`listCandidates` 列出还没压的条目和 token 估算，`prepareSlice` 在切点定好后切出前缀，`applyCheckpoint` 在检查点落盘或冷启动时推进游标。前两个只读数据，真正改内存状态只在第三个里做。

来源其实只有两种形态：

- **追加式。** 每条记录独立，切点定好后直接截取。step journal 和后台任务完成记录都是这种，用 `AppendOnlyTimeline` 包装一下就行，它们自己不需要知道压缩的存在。
- **带派生状态。** 聊天事件要经过投影器折叠成节点，后面的编辑、撤回会改写前面的节点，投影器还记着群名和成员表。切在某个游标时，要对被切走的前缀重放一遍投影，才能拿到切点那一刻准确的群名和成员表。

第二种是第一种在「状态为 null」时的特例，所以接口是同一个。

聊天事件这条时间线在 `ChatSession` 里，实现上有三处值得知道：

- `listCandidates` 用上一轮检查点里的群名和成员表起一个临时投影器，把事件依次喂进去，记下每条事件新增了哪些节点，全部喂完后只拍一次快照，再逐节点渲染、估算 token。这样估出来的数和 step、后台任务用的是同一把尺子。
- `prepareSlice` 对选定的前缀重放一遍，产出待摘要的条目和切点时刻的群名、成员表。
- `applyCheckpoint` 在会话还没启动时直接在当前协程重建投影；运行期则投递到会话自己的串行队列，先排空已入队的事件再重建，避免和实时写入并发。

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
    val cutoffAt: Instant,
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
| `ContextBudgetHook` | `ContextCompactor?`、模型窗口、`Agent.backgroundScope`、用满时的回调 |
| `ContextCompactor` | `AgentContext`、主模型的 `LlmApi`、工具 schema、`AgentCompactionSpec`、不带参数的提示词闭包、repository |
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
