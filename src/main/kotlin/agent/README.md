# AgentLoop 与上下文组装

这里放长期存在的 agent 执行循环、外部世界时间线、step journal 和上下文组装。核心单位是 **AgentLoop** 和 **step**。

| 子包 | 职责 |
|---|---|
| [timeline](timeline) | 时间线接口、逻辑时钟接口、step 与日志 |
| [compaction](compaction) | 上下文预算、摘要生成和压缩检查点 |
| [subagent](subagent) | 子代理管理、收件箱和通信工具 |
| [background](background) | 后台任务、进度和完成记录 |
| [tool](tool) | 工具契约、参数定义、输出限制和工具选择策略 |
| [persistence](persistence) | 各类仓库、持久化 step 日志和后台任务存储 |

## 一次运行和一次模型调用

旧 Edelweiss 用 turn 表示一次「收到消息、回复完成」的回合。Next 不再引入这个单位，AgentLoop 更像一个开关：

- `IDLE` 时什么都不跑，等待调度器把它摁开；
- 启动后每个 step 先进入 `REASONING` 调模型，收到首个工具调用开始后切到 `ACTING` 并持续到工具执行结束；如果还有后续 step 则切回 `REASONING`；
- 跑完、模型不再要求继续，或者达到 `maxSteps` 后，自己回到 `IDLE`。

一次运行期间可以连续跑多个 step。每个 step 结束后都可能读到新的外部消息，不需要等一个业务回合结束。

## Agent、AgentLoop 与 AgentRegistry

`Agent` 是对外的唯一句柄，内部包装 `AgentContext` 和 `AgentLoop`。调度器、适配器和工具都只持有 `Agent`，通过单例 `AgentRegistry` 获取和管理：

- `find(id)` 查找已存活的 agent；
- `getOrCreate(id) { spec }` 在存活时返回原对象，不存在时按配方 `AgentSpec` 装配；注册表不保存配方，也不负责自动重建；
- 标记 `AgentSpec.evictable = true` 的 agent 受所属池的容量上限约束，超出时按 `Agent.lastActiveAt` 淘汰最久未活跃的空闲 agent；常驻 agent 和运行中的 agent 不会被自动淘汰；
- `remove(id)` 移除并关闭指定 agent，`close()` 在应用关闭时统一关闭所有存活 agent。

聊天、视觉追问和后台任务通过 `Agent.withHistoryLock` 访问各自的历史。它们与模型快照共用 `AgentContext` 内的同一把锁。

装配从壳开始：先建出只有 id、`evictable` 和 `tempStates` 的 `Agent`，再依次建工具、`AgentContext`、`ContextCompactor`、hook 和 `AgentLoop`，最后用 `Agent.assemble()` 补进壳里。配方中的工具和提示词工厂接收 `Agent`（`tools`、`hooks`、`systemPrompt`、`leadingEntries`、`trailingPrompt`、`compaction.instructionPrompt`），所以工具和 hook 在被建出来的那一刻就拿得到 agent。

`AgentLoop` 是一个长期存在的 agent 执行循环，聊天、图片识别、后台任务都使用同一个类。差别只在它绑定的 `AgentContext`（外部时间线来源、系统提示词 provider 和 journal）和创建时装配的 `AgentTool`。

状态按声明顺序可比较：`IDLE < REASONING < ACTING < AFTER_STEP`。调度器只在 `IDLE` 时决定是否摁开；运行中只在 `REASONING` 时允许打断，进入 `ACTING` 或 `AFTER_STEP` 后 `interrupt()` 直接失败返回 `false`。`AFTER_STEP` 是每个 step 落盘后跑 hook 的阶段，上下文压缩就在这里，详见下文「上下文压缩」。

`AgentLoop` 自己持有协程作用域和当前 Job，对外通过 `Agent` 暴露 `state`、`start()`、`interrupt()`、`runAndAwait()` 和 `close()`。`runAndAwait()` 启动一次运行并等待结束，返回 `RunResult`：目前暂时取最后一轮的 assistant message 作为内容，出错或被打断时为 null，结束原因记在 `RunEndReason` 里。

### 静态切点与动态事件监听

`AgentHook` 在运行协程里执行，可改变请求、要求重取快照或终止一轮。`Agent.addEventListener` 注册只读事件监听器，调度器收到 `RunEnded` 后结算待跑请求。详见[静态切点与动态事件监听](../../../../docs/agent-hooks-and-events.md)。

每轮从 `IDLE` 启动时，`AgentLoop` 清空 `Agent.tempStates`。这里保存业务层的运行状态。一次工具调用另有独立的 `metadata`，随后台任务或子代理回信传递。

### step 是什么

一次运行可以包含多个 step。一次 step 从取快照开始。

1. 在历史锁内取得结构化快照，预留本步序号，推进已读位置。锁外渲染并检查预算。若前置压缩成功，重新取快照。
2. 请求模型。收到最终采纳的 assistant 内容后，先将本步保存为 `PENDING`。
3. `AgentTool.prepare` 校验并拆出执行参数和工作元数据。通过校验的调用整批交给 `beforeTools`，再按 `ToolExecutionLane` 调度。并发启动 `SERIAL`（按写出顺序执行）与 `PARALLEL`（并发数受 `maxConcurrentToolCalls` 限制）。结果按原始调用顺序整理。
4. 补齐结果并标记 `COMPLETED`。纯文本回复也会完成这一步，工具结果列表为空。
5. 进入 `AFTER_STEP`，运行钩子。若仍有工具要求跟进、钩子允许继续且还有步数预算，进入下一步。否则按结束原因收尾。

工具调用和结果在历史中始终作为一个单元出现。执行期间到达的外部记录在下一次快照里排在这个 step 之后。

## 时间线接口

聊天、收件箱、后台任务和 step 日志各自维护有序的近期历史。持久化 agent 共用数据库逻辑时钟，临时 agent 使用自己的内存时钟。

```kotlin
interface Timeline {
    fun entries(): List<TimelineEntry>
    fun compact(cutoffSeq: Long)
}
```

`entries()` 交出不会随后续修改变化的条目列表。`compact` 只释放内存中截至切点的记录。每条记录都提供 `seq` 和 `toMessages(renderMetadata)`，归并时无需识别具体来源。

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

每个 agent 有一把历史锁。领取序号、持久化并更新内存都在这把锁内完成。给其他 agent 投信时由收件方执行，锁内不调用调度器或模型。

`snapshot()` 在锁内取出各条时间线的结构化数据、摘要和稳定群名，为本步占号，并推进已读位置至 `seq - 1`。释放锁后，按序号归并，裁剪和渲染消息。连续的 user 内容会合并成一条消息。

一轮运行正常结束时，将已处理位置推进至最后完成的 step 所读到的位置。失败或打断不撤销已读，也不结算这一轮。完整例子见[聊天时间线与已读回执](../../../../docs/chat-timeline.md)。

## 历史 step 裁剪（trimStaleSteps）

`AgentSpec.trimStaleSteps`（聊天侧来自 `chat.trimStaleSteps`）为 true 时，journal 交给上下文和压缩切片的 step 先过一遍 `StepHistoryTrimmer`。两条规则移植自旧版 Edelweiss 的 `trimStaleNoToolCallTRs` 和 `trimToolResults`，单位是 step：

- 模型没有调用工具的 step 只留最近 5 个，更早的整步丢掉；
- 超长工具结果（文本超过 512 字符，或图片没降过精度）只留最近 5 个原样，更早的文本收成头尾各 200 字符、图片降成 `LOW`。

裁剪是只读视图：journal 里的原始记录不变，每次 `snapshot()` 和压缩切片都从原始记录重算，所以被丢掉的 step、被收短的结果不会回来，冷启动后看到的也是同一份视图。

默认关闭；为什么做成开关、开着要付什么代价，见 `ChatConfig.trimStaleSteps` 的注释。

## 跨模型 reasoning 清理

`AgentContext` 每次组装都按当前模型 id（`llm.config.model`）过一遍：step 的 `modelName` 和当前模型不一致时，整步剥掉 reasoning，剥完变空的 assistant 条目一并丢掉。原因是 reasoning 的签名只在本模型内有效，换模型后原样回放会带着对方模型的签名。这一步移植自旧版 Edelweiss 的 `stripReasoning`，始终生效，不受 `trimStaleSteps` 影响。

## 上下文压缩

`ContextBudgetHook` 在模型请求前和 step 落盘后检查预算。手动入口 `Agent.compact()` 与自动压缩共用一个任务。

`ContextCompactor` 通过 `readForCompaction()` 取得历史，按统一预算选择切点。生成摘要之后，`AgentContext.applyCompaction()` 在历史锁内保存检查点和稳定群名，再让各条时间线释放内存中的旧前缀。冷启动从同一切点之后恢复。详见[多路时间线与上下文压缩](../../../../docs/context-and-compaction.md)。

### 没有压缩策略的 agent

纯内存识图会话超过模型窗口时，`ContextBudgetHook` 通知注册表移除实例并停止运行。下次追问会从图片种子重新创建会话。

## 尚未实现的恢复行为

- PENDING 恢复时按工具 `recoveryPolicy` 回填失败结果或重跑；
- 混合恢复策略：一个 step 里同时有可重试和不可重试工具时如何处理；
- 达到 `maxSteps` 且仍有 `stillWorking` 时如何重新拉起。
