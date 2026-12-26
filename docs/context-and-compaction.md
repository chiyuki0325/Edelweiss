# 多路时间线与上下文压缩

群友请 agent 查一个问题，子代理发来线索，agent 调用工具，后台测试又跑出了结果。下一次调用模型时，这几件事要按顺序出现在同一份上下文里。历史太长时，也要知道这四个来源各自从哪里接着读。

每种来源把自己的记录排成一条时间线。每条记录都有一个序号 `seq`，`AgentContext` 据此把各条时间线归并起来。压缩器把开头的一段历史换成摘要，留下近期原文。**每个 agent 只记一个压缩切点 `cutoffSeq`，表示摘要替代的历史截至哪个位置。**

![聊天、来信、工作记录和后台任务共享序号，切点为 3 时，摘要后面接着第 4 至 7 条原文](images/multi-timeline-merge.svg)

第 3 条是 agent 自己的一步工作。聊天记录从 1 跳到 4，来信从 2 跳到 6，后台任务甚至直到 7 才第一次出现。它们都可以用 `seq > 3` 找到下一次要读的原文。

## 为什么一个切点就够了

早期设计用系统时间排列记录，依赖系统时钟足够可靠。假设聊天消息和后台任务都记在 10:03:00，摘要只写到了聊天消息。单凭 10:03:00 无法表示后台任务还要保留。时钟回拨时，新写入的记录甚至可能排到切点之前。当时需要分别记录每条时间线读到了哪里。

现在持久化 agent 共用一只逻辑时钟。它每次都发放一个更大的序号，系统时间只用于展示和审计。每个 agent 按自己的历史选择切点，父子两个 agent 的切点可以不同。

### 各种记录在什么时候进入历史

一次模型调用连同它产生的工具调用和结果称为一个 step。step 开始时，agent 通过 `snapshot()` 取得这一步使用的历史，称为快照。

| 来源 | 排序字段 | 领号时机 |
|---|---|---|
| 聊天历史 | `chat_timeline.seq` | 投影器追加条目时。原地修改保留原号 |
| 收件箱 | `agent_messages.seq` | 信件写给收件人时 |
| 后台任务 | `background_tasks.completed_seq` | 任务进入终态时 |
| step 日志 | `agent_steps.seq` | 快照预留位置，step 完成后沿用 |

只有完成的 step 才进入后续上下文。工具调用和工具结果共用这个位置，压缩时也整步取舍。比如模型还在推理时有一封信到达，信件先落盘，归并后仍然排在这一步之后。快照占号后如果没有 step 落盘，序号就留空。

### 切点为什么不能越过已读位置

快照占到序号 `S` 时，已读位置 `readUpToSeq` 推进到 `S - 1`。在这个位置以内，聊天消息的后续编辑或撤回会产生新的记录。在它之后，未读消息的正文还可能被原地替换。

假如压缩器把一条未读的「上海」写进摘要，生成摘要期间它又被原地换成「北京」，下一次快照就可能只剩下过时的上海。为避免这种情况，**压缩只能覆盖取出压缩材料时已经读过的历史**。这也让压缩器不会越过尚未完成的 step。

```text
旧 cutoffSeq < 新 cutoffSeq <= 取出压缩材料时的 readUpToSeq
```

已处理位置 `handledUpToSeq` 供调度器结算通知，选切点时不使用它。聊天的冻结规则、重复投递的例外和快照的提交时刻见[聊天时间线与已读回执](chat-timeline.md)。

## 模型和压缩器怎样读取同一份历史

时间线在内存里保留切点之后的记录。每个来源只负责交出按序号排列的条目，并在新摘要生效时释放旧前缀。

```kotlin
interface Timeline {
    fun entries(): List<TimelineEntry>
    fun compact(cutoffSeq: Long)
}

interface TimelineEntry {
    val seq: Long
    fun toMessages(renderMetadata: WorkMetadataRenderer = { "" }): List<LlmMessage>
}
```

`AgentContext` 在历史锁内复制条目引用，连同摘要、切点和渲染系统提示词所需的稳定状态一起取走。之后时间线用新对象替换条目，已经取走的那份仍然可用。调用方释放锁后才裁剪、归并和渲染。

| 读取方式 | 是否占号并推进已读 | 拿到的记录如何使用 |
|---|---|---|
| `snapshot()` | 是 | 把摘要放在开头，后接 `cutoffSeq < seq < S` 的原文 |
| `readForCompaction()` | 否 | 对近期记录估算体积，按已有的已读位置限制摘要范围 |

`StepJournal` 只交出 `COMPLETED` 的 step。两种读取都先去掉其他模型留下的 reasoning，再按 `trimStaleSteps` 裁剪旧 step。聊天时间线过滤自己发送的回声。原始日志和聊天历史仍在数据库中。

`mergeTimelines` 用小根堆按 `seq` 合并各来源的有序列表。共有 K 个来源、N 个条目时，归并开销为 O(N log K)。`AgentSpec.renderWorkMetadata` 是装配方提供的函数，决定工作元数据中哪些内容可以展示给模型，默认返回空字符串。估算压缩切片大小和渲染模型输入时都调用各条目的 `toMessages(renderMetadata)`，将相邻的外部内容折叠成一条 `LlmMessage.User`。正常模型请求的尾部提示词单独追加，压缩请求则在末尾放压缩指令。

## 什么时候压缩

`AgentRegistry` 为启用了压缩的 agent 创建 `ContextCompactor`。它负责选择要压缩的记录并请求模型写摘要。`ContextBudgetHook` 负责检查上下文体积，决定何时调用压缩器。

![AgentRegistry 装配 AgentContext、AgentLoop 和压缩器](images/agent-assembly.svg)

### 三个预算分别管什么

| 配置 | 衡量什么 | 用途 |
|---|---|---|
| `contextWindowTokens` | 模型的物理窗口 | 启用压缩时取 80% 作为安全上限 |
| `maxContextTokens` | 整次请求及刚完成一步的估算体积 | 决定是否启动日常压缩 |
| `workingWindowTokens` | 压缩后希望保留的近期原文体积 | 决定从哪里开始保留原文 |

`AgentCompactionSpec` 要求保留预算非负且小于日常压缩阈值。工具定义、系统提示词和已有摘要都占请求空间，但不计入近期原文预算。

### step 完成后

![一步完成后进入 AFTER_STEP，由 ContextBudgetHook 检查预算](images/compaction-cut-point.svg)

模型报告的 `usage.inputTokens` 只反映这一步开始时的输入。假如三个工具刚返回了几十 KB 的日志，这些内容要到下一步才会被算成模型输入。因此 step 完成后要加上刚产生的 assistant 消息和工具结果。

```kotlin
val estimated = completion.usage.inputTokens.takeIf { it > 0L }
    ?.plus(TokenEstimator.estimateEntry(completion.step))
    ?: (completion.snapshot.estimatedTokens + toolsTokens)
```

有压缩策略时，超过 `maxContextTokens` 就在 agent 的后台作用域启动压缩。通常下一步可以继续。如果这次估算还超过了安全上限，当前运行会等待压缩结束。刚完成的 step 可以触发压缩，但它的位置仍在已读边界之外，下一次快照读到它之后才可能把它写进摘要。

### 发出模型请求前

长时间离线后，首次快照就可能超过安全上限。每次取得快照后，`beforeStep` 都会把快照估算和工具定义的体积加起来复查。超出上限时，先等压缩任务返回。

| 结果 | 本步如何继续 |
|---|---|
| `Compacted` | 重新取快照，再检查一次。最多连续刷新 3 次 |
| `NothingToCompact` | 没有可压缩的前缀，保留当前快照继续请求 |
| `Failed` | 停止本轮运行，结束原因为 `STOPPED` |

刷新次数用尽仍要求刷新时，本轮也以 `STOPPED` 结束。安全上限是触发检查的阈值。若最新一条记录本身就过大，单靠压缩旧历史无法保证请求一定装得下。

### 手动压缩和并发请求

在线聊天收到 `/compact` 时，`ChatSession` 调用 `Agent.compact()`。手动和自动压缩共用同一个正在执行的任务。同一个 agent 在等待期间再次触发压缩，会等同一份结果。运行被打断时，已经在 `Agent.backgroundScope` 上启动的压缩可以继续。

### 未配置压缩的 agent

纯内存 agent 使用自己的 `InMemorySequencer`，不支持持久化压缩。没有配置压缩的 agent 直接按物理窗口检查输入。超窗时，`ContextBudgetHook` 通知注册表移除这个实例并停止本轮。例如[多轮读图](multi-turn-image-reading.md)下次收到追问时，会从图片种子重新建立会话。

## 切点与保留窗口

近期的命令输出和群友原话里，可能有下一步就要用到的报错行号、文件名和措辞。压缩时留下的这一段原文称为保留窗口。

![压缩前后的请求，早期历史由新摘要替代，近期原文继续保留](images/compaction-window.svg)

### 跨来源的统一切点

沿用开头的七条记录。假设全部已读，保留预算是 8,000 token，模型窗口足够大。

| seq | 来源 | 内容 | 估算 token | 从末尾累计 |
|---:|---|---|---:|---:|
| 1 | 聊天 | 群友请 agent 排查问题 | 200 | |
| 2 | 来信 | 子代理发来线索 | 100 | |
| 3 | step | agent 回复排查计划 | 800 | |
| 4 | 聊天 | 群友补充日志 | 7,500 | 8,900 |
| 5 | step | 调用工具并取得测试输出 | 700 | 1,400 |
| 6 | 来信 | 子代理补充说明 | 300 | 700 |
| 7 | 后台任务 | 检查完成 | 400 | 400 |

从第 7 条往回数，数到第 4 条时首次超过 8,000。第 4 条整条保留。第 1 至 3 条进入摘要，新切点是 3。即使下一次快照占到 12，也只需将同一个范围 `3 < seq < 12` 用于各个来源。

选择切点时还有三条边界。

1. 至少保留最新一条。从第二条起，如果再保留一条会超过安全上限扣除系统提示词和工具定义后的余额，就停止向前扩展。
2. 未读记录也计入保留预算。若剩余前缀的末尾还有未读记录，把这些记录全部退回保留区。切点取剩余前缀中最后一个条目的序号。
3. 如果前缀为空，返回 `NothingToCompact`。原摘要、切点和内存历史都保持原样。

### 待压缩的历史也装不下时

写摘要本身也要占用模型窗口。从安全上限里扣除系统提示词、工具定义、上一轮摘要和压缩指令，就得到这次能送去写摘要的原文预算。

如果前缀仍然太长，压缩器再为一条 `<history-trimmed>` 提示预留空间，从新切点向前选取能装下的最近一段。更早的条目跳过，提示放在上一轮摘要和这段原文之间。切点仍然推进到原先选好的位置。因而切点表示下次从哪里继续读原文，不能据此推断摘要里一定提到了某条旧消息。

## 压缩请求与前缀缓存

压缩器复用主模型及其工具定义、系统提示词和工具选择配置，让两次请求尽量共享前缀。它在上一轮摘要和待压缩的记录之后追加一条独立的压缩指令。保留窗口里的原文留给后续快照。

![模型请求与压缩请求共享前缀，末尾分别放近期原文和压缩指令](images/compaction-kv-prefix.svg)

压缩器根据实际调用的模型选择摘要格式。只有 `ToolChoice.FORCE` 要求提供商强制调用工具。未设置 `toolChoice` 或配置为 `NONE`、`LOCAL_FORCE`、`LOCAL_NONE` 时，压缩器要求非空的纯文本摘要。压缩请求直接调用模型，跳过普通 step 的本地工具选择钩子。

在 `FORCE` 下，`forcedSummaryTool` 指定一个已有工具和一个字符串参数来承载摘要。主聊天使用 `stay_silent.reason`，子代理使用 `message_agent.message`。压缩器在组装时校验实际工具定义，缺少工具或字符串参数就报错。因此主聊天配置 `FORCE` 时须开启 `tools.staySilent.recordReason`。这个开关只决定工具是否提供 `reason` 字段。

强制工具模式下，模型必须恰好调用一次指定工具，且指定参数内容非空。压缩器只提取摘要，不执行工具，也不往 step 日志里写记录。

## 检查点与恢复

成功写入的一份摘要和对应的切点称为检查点。每个 agent 在 `agent_compactions` 中保存一份。

```kotlin
data class CompactionCheckpoint(
    val agentId: String,
    val cutoffSeq: Long,
    val summary: String,
    val updatedAt: Instant,
)
```

![压缩在读历史和应用结果时持锁，选择切点和生成摘要都在锁外](images/compaction-timelines.svg)

1. **持锁读取。** `AgentContext.readForCompaction()` 取出同一时刻的历史和已读位置，随后释放锁。
2. **锁外生成。** 压缩器选切点，渲染并请求摘要。取材或生成失败时，默认最多尝试 3 次，间隔 10 秒。无可压缩内容时直接跳过。
3. **持锁提交。** `AgentContext.applyCompaction()` 在同一事务中保存摘要、切点和聊天的[稳定群名](chat-timeline.md#生成摘要期间群又改了名)。提交成功后，逐条时间线调用 `compact(cutoffSeq)`，只释放截至新切点的内存记录。期间新到达的消息仍在切点之后。

保存或应用检查点失败时，这次任务返回 `Failed`，不重新调用模型。若数据库已提交而内存更新失败，下一次访问历史前先从数据库恢复。自动压缩失败后，本轮不再发起新的自动压缩，下一轮重新判断。

冷启动时，`AgentContext.restore()` 按 agent ID 加载检查点和读回执，各来源与 step 日志从同一个切点之后恢复。没有检查点时，切点按 0 计算。已读、已处理和压缩位置分别恢复。即使迁移旧库时将存量消息全部标为已读，尚未压缩的历史也会读回内存。
