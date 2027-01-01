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

`SessionEntry.ApplicationItem` 保存应用定义的类型和 JSON。Session 可以直接追加和回查这些记录。
构造请求时，agent 使用应用提供的 `ItemRenderer` 把每条应用记录转换成一条 Responses 消息。原生 Item 直接进入请求。

工具调用与结果各占一条记录，通过 `call_id` 关联。历史允许出现尚无结果的调用。
压缩不能覆盖待处理的调用，也不能把调用和结果分到切点两侧。

`SessionEntry.Compaction` 记录覆盖到哪个条目，以及替代前缀中的消息。
压缩记录有自己的追加位置，覆盖范围由 `through` 指定。模型输入由最近的替代前缀和未覆盖的条目组成。
回查历史仍能取得已覆盖的原文。

## 工具调用和恢复

运行开始时，先按 `call_id` 找出有效历史中尚无结果的调用。可重试的工具重新执行。不能重试的工具补一条说明执行结果未知的记录，已移除的工具补一条不可用的记录。处理完这些调用再接收新输入。

```text
补齐缺失结果 → 观察 → afterObserve → 请求模型 → 接受输出并追加到 Session
                ↑                                      ↓
                └──────── 需要继续时 ← 工具各自完成并追加结果
```

放弃的输出不进入 Session，也不执行其中的调用。接受的输出按模型给出的顺序整批写入，写入完成后才开始执行工具。并行调用各自完成后立即写入结果，允许后发的调用先返回。本批结果齐全后才能开始下一次观察。

观察完成后，`afterObserve` 按注册顺序运行。聊天的拟人化反馈在这个阶段作为 developer 消息写入，位于新接收的聊天记录之后。

## 观察后的上下文预算

`afterObserve` 返回 `CONTINUE` 时继续，返回 `STOP` 时结束本轮运行。`requestClose()` 单独控制实例的生命周期。它禁止新运行，等当前运行完成结算后由注册表移除该实例。空闲实例立即关闭。

配置压缩的 agent 在其他观察钩子之后执行 `CompactionHook`。预算包括系统提示、工具定义和渲染后的有效历史。超过逻辑窗口时在后台压缩，超过物理窗口的安全输入上限时等待压缩完成，再检查新的有效历史。等待期间不重复观察。聊天的替代前缀先放群信息，再放摘要。

模型配置中的 `effectiveContextWindowPercent` 决定启用压缩时的安全输入上限，默认取物理窗口的 80%。主请求和摘要请求使用同一个上限。

上游用量只用于校准当前实例已采纳的请求。输入已包含缓存命中的部分。输出落盘后，下一步沿用这次的输入和输出用量，另加工具结果与新观察的本地估算。只上报输入时，输出也由本地估算。压缩改变了前缀，或请求与写入的历史不一致时，重新按有效历史估算。

视觉 agent 使用 `DestroyOnOverflowHook`。超窗时结束运行并请求关闭，下一次追问从原始种子重建。没有装配这两种策略的 agent 超窗时报告错误。

## 观察与唤醒

数据面通过 `agent.mountObservation(name, source)` 挂载观察来源。每个 Step 开始观察时取得一份挂载列表，依次调用来源。控制面通过 `scheduler.mountWakeSource(name, source)` 订阅唤醒状态。两边都可以关闭返回的句柄或调用对应的 `unmountObservation`、`unmountWakeSource`。卸载不修改已经进入 Session 的记录。

运行原因在启动时确定。每步结束时，调度器汇总要求继续的工具和已经就绪的外部来源，作为下一步的原因。只有等待中的来源时，当前运行可以结束，等来源就绪后再启动。Inspector 分开展示初始原因、当前步骤原因和各来源的实时状态。

## 外部事件

聊天档案、子代理信件、运行时事件和后台任务各自独立保存。外部记录的 ID 只在来源内部使用。
观察时将可见信息投影成 Item 并追加到 Session。外部资料变化不会改写已追加的经历。

## 运行记录

`agent_runs`、`agent_errors` 和 `model_requests` 独立记录运行、错误与请求用量。
请求明细中的序号用于关联请求和尝试次数，不参与 Session 排序。
