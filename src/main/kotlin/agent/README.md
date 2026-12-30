# agent 与 Session

每个 agent 持有一份 Session，记录它已经接收的输入、模型输出和工具结果。
持久化时用 agent ID 定位 Session。临时 agent 使用内存实现。

```text
AgentRegistry ── Agent ── Session ─┬─ InMemorySession
                                  └─ SqliteSession → session_entries
```

## 记录与回放

`SessionEntry.ModelItem` 保存一条 Responses Item 的原始 JSON 文本。模型输出另记来源模型。
换模型只在构造输入时过滤异源 reasoning，切回原模型仍能使用先前的记录。

工具调用与结果各占一条记录，通过 `call_id` 关联。历史允许出现尚无结果的调用。
压缩不能覆盖待处理的调用，也不能把调用和结果分到切点两侧。

`SessionEntry.Compaction` 记录覆盖到哪个条目，以及替代前缀中的消息。
压缩记录有自己的追加位置，覆盖范围由 `through` 指定。模型输入由最近的替代前缀和未覆盖的模型条目组成。
回查历史仍能取得已覆盖的原文。

## 外部事件

聊天档案、子代理信件、运行时事件和后台任务各自独立保存。外部记录的 ID 只在来源内部使用。
观察时将可见信息渲染成 Item 并追加到 Session。外部资料变化不会改写已追加的经历。

## 运行记录

`agent_runs`、`agent_errors` 和 `model_requests` 独立记录运行、错误与请求用量。
请求明细中的序号用于关联请求和尝试次数，不参与 Session 排序。
