# AgentLoop 与上下文组装

这里放长期存在的代理执行循环、外部世界时间线、step journal 和上下文组装。核心单位是 **AgentLoop** 和 **step**。

## 不再以 turn 为回合单位

旧 Edelweiss 用 turn 表示一次「收到消息、回复完成」的回合。Next 不再引入这个单位，AgentLoop 更像一个开关：

- `IDLE` 时什么都不跑，等待调度器把它摁开；
- `RUNNING` 时自己跑模型调用和工具执行的循环，自己 commit step；
- 跑完、模型不再要求继续，或者达到 `maxSteps` 后，自己回到 `IDLE`。

一个 `RUNNING` 期间可以连续跑多个 step。每个 step 结束后都可能读到新的外部消息，不需要等一个业务回合结束。

## AgentLoop

`AgentLoop` 是一个长期存在的代理执行循环，聊天、图片识别、后台任务都使用同一个类。差别只在它绑定的 `AgentContext`（外部时间线来源和 journal）和创建时装配的 `AgentTool`。

状态只有 `IDLE` / `RUNNING`。调度器只在 `IDLE` 时决定是否摁开；`RUNNING` 期间由 loop 自己推进，外部事件不需要打断或重新开局，直接等下一个 step 的 snapshot 即可。

`AgentLoop` 自己持有协程作用域和当前 Job，对外只暴露 `state`、`start()`、`interrupt()`。`AgentRegistry` 只保存和查找长期存在的 loop，不参与创建和调度判断。

### step 是什么

step 是一次**模型调用边界**，不是业务上的一轮对话：

1. 取 step 开始时间 `stepStartedAt`；
2. 组装上下文；
3. 调用模型；
4. 如果模型返回工具调用，先把 assistant 内容作为 `PENDING` step 落盘；
5. 串行执行工具；
6. 把工具结果补进同一个 step，标成 `COMPLETED`；
7. 如果任一工具返回 `stillWorking = true`，继续下一个 step，否则回到 `IDLE`。

assistant 和它触发的工具结果是一个原子单位。工具执行期间到达的外部消息时间戳更晚，会排在这个 step 之后。

## 外部世界

「外部世界」是概念，不是代码里的接口。IM 消息、后台任务结果、子代理回信、定时器都可以作为一条独立时间线参与上下文组装。每条时间线的货币就是 `List<TimedEntry>`：

```kotlin
interface TimedEntry {
    val at: Instant
    fun toMessages(): List<LlmMessage>
}
```

每个来源直接交出自己**最新**的时间线，没有 `until` 参数。实现要求：

- 自身按 `TimedEntry.at` 非降序排列；
- 同一平台消息的重复投递、当前 loop 自己发送产生的回声，由产出 `RenderedContextNode` 的渲染/投影层按消息 ID 和自身标记处理，不进 AgentContext；
- 多个来源和 journal 一起由 AgentContext 做一次 k 路归并，同 Instant 时来源下标小的排在前面。

聊天侧的具体时间线由 Renderer 产出的 RenderedContext 提供；Renderer 尚未实现，目前只确定了 `List<TimedEntry>` 这个交接形状。

## 内部世界：step journal

`StepJournal` 是每个 loop 的内部世界，持久化已完成和进行中的 step。状态：

- `PENDING`：模型已返回 assistant/toolCall，工具还没执行完；不参与上下文组装；
- `COMPLETED`：工具结果已补齐，参与上下文组装；
- `ABORTED`：被放弃，不参与上下文组装。

持久化顺序是**先写盘、再写内存**：内存里出现的 step 一定已经在盘上。运行期读取只读内存，冷启动时从盘重建内存，所以「下次读内存和读盘都是新的」。`StepId` 直接使用数据库自增 ID。

PENDING 行在工具执行前就存在，因此工具副作用有对应的意图记录。恢复时按工具类型回填失败结果或重跑的逻辑尚未实现；目前 PENDING 只保留在 journal 里，不参与上下文组装。

`AgentStep` 也实现 `TimedEntry`：`at` 取 `stepStartedAt`，`toMessages()` 按 journal 里的原始顺序输出 assistant 和工具结果。

## AgentContext

`AgentContext` 负责把外部时间线和内部 journal 拉在一起，拉链过程中只针对 `List<TimedEntry>`，不识别任何具体来源类型：

1. 先取 `stepStartedAt`；
2. 调每个外部来源拿最新时间线，过滤掉 `at > stepStartedAt` 的条目；
3. 把外部时间线和 journal 的 `COMPLETED` step 组成多条时间线；
4. 用一个小根堆做一次 k 路归并；
5. 对归并结果逐条调用 `toMessages()`，把连续的 user 内容折叠成一条 user message。

排序规则：

- 按 `at` 升序；
- 外部条目用接收时间 `receivedAt`，step 用 `stepStartedAt`；
- 同 Instant 时来源下标小的在前；外部时间线排在 journal 前面，保证用户消息出现在它触发的 assistant 回复之前；
- 同一个 step 的 assistant 和 toolResult 保持连续，共用 `stepStartedAt` 作为排序键；
- `committedAt` 只用于审计和恢复，不参与排序。

去重不放在拉链里：同一消息 ID 的重复投递和 self-sent 回声属于具体 `RenderedContextNode` 的知识，在渲染层交出时间线之前处理。

`AgentContext` 还负责合成系统提示词。目前先写死，后续从 chat 配置、当前时间、工具能力和外部世界标题合成。

## 已定与 TODO

已定：

- 没有 turn；只有 `IDLE` / `RUNNING` 和模型调用 step；
- 一个 step 内的 assistant + toolResult 原子提交；
- PENDING 落盘，恢复逻辑暂缓；
- 外部世界可多来源，只按 `TimedEntry` 拉链，来源不定义接口；
- k 路归并任意多条时间线；
- 工具先串行执行，结果顺序与 toolCall 顺序一致；
- 只做 `maxSteps`。

TODO：

- PENDING 恢复时按工具类型回填失败结果或重跑；
- 混合恢复策略：一个 step 里同时有可重试和不可重试工具时如何处理；
- 工具按 lane 并行化；
- `ToolChoice.LOCAL_FORCE` / `LOCAL_NONE` 的提示词约束与本地重试（协议层目前只处理 FORCE / NONE）；
- token 预算、上下文裁剪、超长工具结果截断、跨模型 reasoning 清理；
- compaction 游标与 summary；
- 达到 `maxSteps` 且仍有 `stillWorking` 时如何重新拉起。
