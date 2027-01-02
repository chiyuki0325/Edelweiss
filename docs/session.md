# 会话、执行循环与上下文压缩

每个 agent 持有一份独立的会话（`Session`），按追加顺序记录它已经观察到的输入、被采纳的模型输出、工具执行结果以及压缩记录。外部世界（聊天档案、子代理信箱、后台任务完成事件、运行时事件）各自保存在独立的表或内存结构中，由观察机制按顺序投影进 Session。

![外部事件档案、调度器、Session、压缩与历史导出总览](images/session-overview.svg)

本文从底层数据结构向上展开，依次说明 Session 保存什么、请求如何渲染与估算、执行循环如何运行与恢复工具、压缩如何在不破坏前缀与配对的前提下工作，以及压缩前的历史如何导出回查。关于外部事件如何归并进入 Session、调度器何时唤醒以及闲聊输出何时被丢弃，见[观察、调度与输出采纳](observation-and-scheduling.md)。

## 为什么由 agent 持有独立 Session

如果每次请求模型都从多条外部时间线重新拼装上下文，一旦某条来源被卸载、某条旧消息被编辑或被屏蔽，或者模型看到的某条临时提示在下一轮消失，模型先前针对它所做的推理就会失去前文依据。

将「外部档案」和「agent 经历」拆开后：

- **外部档案**保留客观发生的事件（消息、编辑、撤回、信件、任务终态），供索引、附件回取和多个观察者独立消费。
- **Session** 只做追加，记录某个 agent 在当时真实看到过的输入和已经成立的输出。外部资料更新、屏蔽名单调整或卸载观察源都不会改写 Session 中已写入的历史。

持久化 agent（主聊天、子代理）使用 `SqliteSession`，以 `agent_id` 定位 `session_entries` 中的记录；临时 agent（如视觉追问会话）使用 `InMemorySession`，随实例关闭释放。

## Session 保存什么

`session_entries` 按全局自增主键 `id` 排序，同一个 agent 的相邻条目 ID 可以不连续。每条记录属于以下三类之一（见 [Session.kt](../src/main/kotlin/agent/session/Session.kt) 与 [SqliteSession.kt](../src/main/kotlin/agent/persistence/SqliteSession.kt)）：

| 数据库 `type` | 领域类型 | 内容与用途 |
| --- | --- | --- |
| `response_item` | `SessionEntry.ModelItem` | 一条 Responses API 原生条目（`message`、`reasoning`、`function_call`、`function_call_output`）的原始 JSON 文本。模型输出额外记录 `source_model` |
| 应用自定义类型（如 `chat_item`） | `SessionEntry.ApplicationItem` | 应用层写入的结构化 JSON（例如聊天投影出的消息、编辑或用户资料），构造请求时再交由 `ItemRenderer` 渲染为 Responses 消息 |
| `compacted` | `SessionEntry.Compaction` | 压缩记录，包含被覆盖的最后一条条目 ID（`through`）和用于替代这段历史的有序条目列表（`replacement`） |

表中同时冗余存储了 `item_type`（条目 JSON 顶层的 `type` 字段，压缩记录留空）。回放、过滤推理项、校验工具配对和导出历史时可以直接按列筛选，不必反序列化整张表的 JSON。

### 原始 JSON、按需解码与标识边界

Session 的存储模型直接锚定在 Responses `item` 上：`SessionEntry` 属于 agent 层，`ResponseItem` 属于协议层，协议层不反向依赖 Session（见 [SessionEntry.kt](../src/main/kotlin/agent/session/SessionEntry.kt)）。

- **原样保存与直接回传**：`ModelItem.raw` 是写入边界校验过的不可变 JSON 文本。持久化和构造请求时直接读取 `raw`，通过 `JsonUnquotedLiteral` 嵌入 `input` 数组，不经过「反序列化再重新编码」，从而保留嵌套对象和数组中的未知字段（如消息阶段 `phase`、推理项的 opaque 字段）并区分字段缺失与显式 `null`。只有业务代码需要访问字段（如工具校验、提取 `call_id`）时才按需 `decode()`。
- **结构化应用项的 1:1 渲染**：聊天观察结果不直接存渲染后的 XML，而是作为 `ApplicationItem("chat_item")` 保存结构化 JSON，构造请求时再由 `ChatRenderer` 按 **1:1** 渲染为一条独立的 `user` 角色 `ResponseItem.Message`（每条可见聊天记录独占一个 Session 位置与一条输入消息的实测依据见文末[附录](#附录聊天条目粒度的实测依据)）。之所以存 JSON、发 XML，是因为 JSON 便于 `export_history` 导出检索和 Inspector 渲染聊天气泡，而直接把带大量转义的 JSON 喂给模型噪音偏高；延迟渲染同时让后续调整 XML 格式不必反解析旧历史。
- **三组独立标识**：表主键 `id`（会话内有序位置与压缩边界）、协议条目的 `payload.id`、工具调用的 `call_id` 含义彼此独立；工具调用与结果仅靠 `call_id` 配对，不假设两者相邻。

### 换模型时如何处理推理项

模型返回的每个输出项通过 `appendOutput(modelName, output)` 写入 Session，并保留原始字段（包括推理项的不透明字段和消息阶段）。切换模型配置时，不同模型家族的推理项往往彼此不兼容，但直接删除记录又会在切回原模型后丢失上下文。

因此 `Session.context(modelName)` 在读取有效尾部时按 `source_model` 做读时过滤：只排除 `type = response_item`、`item_type = reasoning` 且 `source_model` 非空且不等于当前 `modelName` 的条目；普通文本消息、工具调用和工具结果不受影响，切回原模型时原先的推理记录仍可复用。

### 有效上下文与压缩记录的位置

一次压缩产生的 `Compaction` 记录同样追加在表尾，拥有自己的条目 ID，但它通过 `through` 指向自己覆盖的最后一条原始记录，而不是在原处删除旧条目。读取当前有效上下文时：

1. 找到该 agent 最新一条 `compacted` 记录（若存在），取其 `replacement` 作为有效前缀；
2. 取所有 `id > compaction.through` 且非 `compacted` 的条目作为有效尾部 `tail`。

这种结构有三个直接推论：

- 压缩在后台生成摘要期间，新观察到的输入或新产生的输出可以照常追加在 `through` 之后，提交压缩记录时不会被覆盖；
- 压缩前的原始条目完整留在表中，可供 Inspector 分页回溯和 `export_history` 导出查询；
- 一条记录进入 Session 并不证明主模型曾读过其原文（可能在主模型读取前已被压缩覆盖），完整历史也不等同于某次模型请求的逐字段副本。

## 请求构造、渲染缓存与用量校准

`SessionRequests`（见 [SessionRequests.kt](../src/main/kotlin/agent/session/SessionRequests.kt)）负责把 `SessionContext` 组装成可发送的 `LlmCall`，同时为预算检查和压缩切点提供尽可能准确的 token 计数。

### 渲染与缓存

对 `ModelItem`，构造输入数组时直接按原始 JSON 放入；对 `ApplicationItem`，调用装配时提供的 `ItemRenderer`（例如聊天的 `ChatRenderer` 将 `chat_item` 渲染为带 XML 标签的 `user` 消息）。

同一 agent 的预算检查（`CompactionHook` / `DestroyOnOverflowHook`）和紧随其后的推理请求会共享 `SessionRequests` 缓存的已渲染条目与单条本地估算值。缓存只保留当前 `compaction.through` 对应的前缀和当前 `tail` 中的条目；一旦压缩切点推进，旧前缀和已被覆盖的旧条目立刻从内存缓存释放。

若 agent 配置了尾部临时提示词（如主聊天的当前时间与本步唤醒原因），它在每次 `snapshot(trailingPrompt)` 时作为一条 `developer` 消息附在 `input` 末尾，计入当次请求预算，但**不写入 Session**，也不进入压缩摘要。

### 上游用量校准

本地字符/结构估算对中文、代码和工具输出容易偏大或偏小。`SessionRequests` 在每次被采纳的模型请求结束后调用 `recordUsage` 记录一个校准锚点 `Measurement(through, tailSize, lastId, tokens)`：

- **只采纳一致的请求**：只有本次请求的输入未被 Hook 改写、且落盘输出与上游返回一致时，才用上游 `LlmUsage` 刷新锚点。
- **剥离临时尾部**：锚点记录的 `tokens` 为 `(usage.inputTokens - snapshot.trailingTokens) + outputTokens`（当上游未上报 `outputTokens` 时，只锚定到 `context.tail` 末尾，本次落盘输出留给本地估算）。`usage.inputTokens` 本身已包含命中缓存的部分。
- **下一步增量估算**：下次构造快照时，只要 `compaction.through` 未变、且 `tail` 在 `tailSize - 1` 位置仍是同一个 `lastId`，已计量前缀直接使用上游真实值，只对之后新增的工具结果与新观察条目叠加本地估算。
- **何时回退纯本地估算**：一旦压缩改变了 `through`，或者压缩器在评估切点时切进了已计量前缀内部（`count < measuredCount`），锚点不再覆盖该前缀，自动回退到系统提示 + 工具定义开销加各条本地估算。

## 执行循环与工具恢复

`AgentLoop`（见 [AgentLoop.kt](../src/main/kotlin/agent/AgentLoop.kt)）维护单个 agent 的状态机：`IDLE`、`REASONING`、`ACTING`。一轮运行（Run）可以包含多步（Step），最多执行 `maxSteps` 步。

![AgentLoop 单轮执行、未完成工具恢复与泳道调度](images/agent-loop.svg)

### 运行前的未完成工具恢复

模型输出和工具结果是分开落盘的：如果进程在 `appendOutput` 之后、工具全部写完结果之前崩溃或被强制退出，Session 尾部就会留下没有配对 `function_call_output` 的 `function_call`。Responses API 要求每个工具调用在后续请求前都有对应结果。

因此 `runLoop()` 在进入第一步观察之前，先扫描有效上下文 `unfinishedCalls()`：

- 工具已从当前装配列表移除：补一条 `Unknown tool` 错误结果；
- 工具声明了 `ToolRecoveryPolicy.FAIL_ON_RECOVERY`（例如发消息、执行不可幂等副作用的工具）：不重新执行，补一条明确说明「上一轮中断、无法确认是否生效、未重试」的错误结果；
- 工具声明了 `ToolRecoveryPolicy.RETRYABLE`（如只读查询、幂等导出）：重新按正常校验与泳道流程执行并写入结果。

只有全部未完成调用都补齐结果后，循环才进入第一步观察。

### 输出写入与工具泳道

模型返回且被 `afterLlmCall` 采纳后，循环先切入 `ACTING`（此时 `interrupt()` 不再允许打断），按模型返回的顺序将整批输出项一次性写入 Session，随后才开始执行工具。这样即使执行中途崩溃，工具调用记录和已产生的部分结果也能准确恢复。

本步的所有工具调用先按写出顺序批量校验参数；校验失败的调用直接写入错误结果并标记需要继续，不进入执行批次。通过校验的调用触发 `beforeTools` 后，按 `ToolExecutionLane` 拆成两组同时启动：

- **`SERIAL` 泳道**：组内按模型写出顺序逐个执行；
- **`PARALLEL` 泳道**：组内并发执行，受 `maxConcurrentCalls` 信号量限制。对可转后台的并行工具，先拿到信号量许可再开始计算前台等待窗口，转入后台后仍持有该许可直至任务真正结束。

两条泳道之间不保证先后顺序。每个工具一结束就立即将其 `FunctionCallOutput` 追加到 Session（因此并行调用的结果可以按完成顺序落盘），但整步必须等待本批所有工具（同步完成或已转后台）全部产出结果后，才进入下一步观察。

### 运行结束与延迟关闭

步末由调度器汇总本步 `stillWorking` 的工具以及此刻已经就绪的外部唤醒源。若没有继续原因，运行以 `COMPLETED` 结束；若仍有需要继续的工具但已达 `maxSteps`，以 `MAX_STEPS` 结束；若 `afterObserve` 返回 `STOP`，以 `STOPPED` 结束。

`Agent.requestClose()` 用于在不破坏当前结算的前提下请求关闭实例（如视觉会话超窗）：若 agent 空闲则立即关闭，否则标记 `closing = true` 阻止新运行，等当前运行回到 `IDLE` 并派发 `RunEnded` 后再执行关闭与注销。

## 上下文预算与压缩

每个 agent 最多配置一种上下文溢出策略，挂载在 `afterObserve` 链的末尾：

| 策略 | 适用对象 | 超过阈值时的行为 |
| --- | --- | --- |
| `CompactionHook` | 主聊天、子代理 | 超过逻辑窗口时异步压缩；超过安全上限时等待压缩完成并重检 |
| `DestroyOnOverflowHook` | 临时视觉 agent | 超过 `contextWindowTokens` 时调用 `requestClose()` 并返回 `STOP` |
| 无策略 | 其他简单 agent | 发请求前硬检查 `tokens <= inputLimit`，超限直接报错 |

### 两个窗口与异步/阻塞切换

配置了 `CompactionHook`（见 [CompactionHook.kt](../src/main/kotlin/agent/compaction/CompactionHook.kt)）的 agent 涉及两个输入阈值：

- **逻辑窗口** `compaction.maxContextTokens`：决定什么时候把历史整理得更紧凑，默认 200,000（示例配置常设为 128,000）。
- **物理安全上限** `inputLimit = contextWindowTokens × effectiveContextWindowPercent / 100`（默认取模型物理窗口的 80%），给本地估算误差和模型输出留出余量。主请求和摘要请求共用这一上限。

观察完成后，`CompactionHook.afterObserve` 检查当前请求快照（包含尾部提示词）的 token 估算：

1. 未超过 `maxContextTokens` 且未超过 `inputLimit`：直接放行。
2. 超过 `maxContextTokens` 但仍在 `inputLimit` 内：在后台协程启动一次压缩，主请求不等待，继续本次推理（如果已有压缩在进行，直接放行）。
3. 超过 `inputLimit`：若已有压缩在进行则等待它完成，否则启动一次压缩并等待它完成；完成后回到循环顶部重新评估新的有效上下文，直到降到安全上限以内或无法继续压缩。

如果同一轮运行（同一个 `runId`）内压缩已经失败过一次，本轮不会在同一预算下死循环重试；若输入仍未超过 `inputLimit` 则放行，若已超过 `inputLimit` 则报错中止。

### 切点约束与分段推进

选择压缩切点 `through` 时必须同时满足三个不变量（由 `completePrefixes` 与 `Compaction.validate` 强制保证）：

1. **只切在完整边界**：不能把 `function_call` 和它的 `function_call_output` 分到切点两侧，也不能覆盖尚未有结果的待恢复调用，也不能把一条 `reasoning` 和紧随其后的输出拆开。
2. **保留近期工作窗口**：在所有合法且能放进摘要请求安全上限的前缀中，优先选第一个使切点之后剩余原文 `<= workingWindowTokens` 的位置；如果历史积压过大，单次摘要请求连最早到工作窗口之前都装不下，就退而选择能放进摘要请求的最大合法前缀，先压掉最早一段，下一轮再从新摘要继续往后推进。
3. **摘要必须真正缩短前缀**：如果生成的替代前缀估算 token 数不小于被覆盖原文，本次压缩判定失败并按重试策略重试，避免越压越长。

### 摘要请求、前缀保留与强制工具调用

压缩请求复用与主请求相同的系统提示、工具定义和前半段 `input`，只在切点末尾追加一条 `developer` 摘要指令，从而尽量复用模型侧的 KV 前缀缓存。

替代前缀由 `spec.summaryPrefix(covered)` 加上 `<conversation-summary>` 用户消息组成——主聊天会在摘要之前保留最新的群元信息 `chat_meta`，让群名与时区始终位于有效上下文最前端（对抗长上下文中的 Lost in the Middle）。若模型配置了 `toolChoice = FORCE`（要求每次响应必须调用工具），压缩指令会指示模型调用预先声明的载体工具（主聊天借 `stay_silent.reason`，子代理借 `message_agent.message`）来承载纯文本摘要，提取后再组装为普通消息写入 `Compaction.replacement`。

### 手动压缩 `/compact`

群聊中可通过 `/compact`（或 `/compact@机器人用户名`）主动触发 `CompactionHook.manual`：

- 已有压缩在进行时返回忙碌提示（`BUSY`）；
- 当前未覆盖原文不超过 `workingWindowTokens` 时提示无需压缩（`NOTHING_TO_COMPACT`）；
- 否则对当前已写入 Session 的内容启动压缩；生成摘要期间新观察到的条目落盘在切点之后，不会被丢弃。

## 历史导出与回查

压缩只替换后续请求使用的前缀，原文仍完整保存在 `session_entries` 中。为了不把 SQLite 扩展和只读 SQL 视图耦合进模型提示词，当前版本采用**按需导出工作区 JSONL 分片 + 内置 Skill 指导用常规 Shell 工具检索**的方式（见 [ExportHistoryTool.kt](../src/main/kotlin/tools/ExportHistoryTool.kt) 与 [reading-session/SKILL.md](../skills/reading-session/SKILL.md)）。

### 目录布局与分片规则

主聊天和子代理都装配有 `export_history` 工具（`SERIAL` 泳道、`RETRYABLE`、允许转后台）。调用时按开始时刻的 Session 边界导出：

- 导出根目录由 `runtime.sessions` 指定（默认 `./sessions`），与 `scratchpad` 分离。
- 每个 agent 独占根目录下一层平级目录：将完整 `agent_id` 中的 `%` 和 `/` 编码为 `%25` 和 `%2F`；编码后超过 255 字节时使用 `%H` 加完整 ID 的 SHA-256。父级与子代理目录彼此平级，递归搜索父级目录不会误读子代理历史。
- 每片覆盖 10,000 个连续的 Session ID，文件名以分片起始 ID 补零命名（如 `0000000000000000.jsonl`）。导出包含压缩前的全部条目，但跳过独立的 `reasoning` 条目；不含可导出条目的分片不生成文件。
- 每行 JSON 包含 `id`、`type`、可选 `source_model` 以及原始 `payload`。工具返回 `{"path", "files", "through"}`。

### 校验、原子发布与修复

工作区里的导出文件只是可读缓存，agent 可以用 `rg`、`jq`、`python3` 自由检索，甚至无意改动文件，但绝不会影响 SQLite 中的真相源：

1. 工具调用工作区内的 `python3`（仅使用标准库，脚本内置于 [session_export.py](../src/main/resources/runtime/session_export.py)）以 `O_DIRECTORY | O_NOFOLLOW` 扫描目标目录，计算每个数字 `.jsonl` 分片的 SHA-256，并清理残留的 `.export-*.tmp` 临时文件。
2. 对比 `session_exports` 表中记录的上次导出校验值：未变化的分片直接复用；缺失、被篡改或包含新条目的分片通过 `runtime.writeFile` 写入临时文件，再由工作区脚本核对 SHA-256 并通过 `os.replace` 原子发布，随后更新 `session_exports`。
3. 不属于当前导出清单的多余数字分片会被移除。

共用同一个工作区的不同 agent 可以通过 Shell 读到彼此的导出目录；需要隔离时，应由部署者为不同聊天配置独立的工作区或目录权限。

## 一次完整流转

以主聊天处理一条消息并触发压缩和历史回查为例：

1. 调度器唤醒 `AgentLoop`；若上次退出前遗留了未完成的工具调用，先按恢复策略补齐结果。
2. 第 1 步进入 `REASONING`，在单个 SQLite 事务中归并各观察源的新增量写入 `session_entries`，并同步推进各来源游标。
3. 生成尾部临时提示词，依次执行 `afterObserve`：聊天的拟人化软反馈（若有）追加为 `developer` 消息；随后 `CompactionHook` 用 `SessionRequests` 校准后的预算检查是否需要后台或阻塞压缩。
4. 发起 Responses API 流式请求；返回并被 `afterLlmCall` 采纳后，切入 `ACTING`，整批追加模型输出并刷新上游用量锚点。
5. 若本步调用了工具，校验后分 `SERIAL` / `PARALLEL` 泳道执行，工具每完成一个就立即追加 `function_call_output`。如果某步调用了 `export_history`，工作区增量更新 JSONL 分片，模型随后通过 `bash` 检索压缩前的记录。
6. 步末汇总继续原因，决定进入下一步还是调用 `onRunEnd` 并回到 `IDLE`。

## 附录：聊天条目粒度的实测依据

聊天观察采用「每条可见记录独占一个 Session 位置，并在构造请求时渲染为一条独立 `user` 消息」（方案 A），而不是把多条聊天记录合并成单条包含多个 `input_text` 块的 `user` 消息（方案 B）。逐条独立使压缩切点可以在同一批观察的两条消息之间切开，也让历史定位与导出粒度更清晰。

2026-12-30 使用 DeepSeek 官方 `/v1/responses` 端点和 `deepseek-flash` 模型，对同一批合成 XML 群消息对比方案 A 与方案 B，记录服务端返回的 `usage.input_tokens`（含缓存命中部分）：

| 可见聊天记录数 | 方案 A（逐条独立 `user` 消息） | 方案 B（单条消息多 `input_text` 块） |
| ---: | ---: | ---: |
| 10 | 236 | 236 |
| 100 | 2,036 | 2,036 |
| 256（混合短消息） | 3,904 | 3,904 |
| 1,000 | 20,038 | 20,038 |

256 条样本先发 A 再发 B 时，缓存命中从 0 增至 3,712 token。该端点在这些样本上逐条提交没有增加输入 token 数，且两种形式可复用大段前缀（该结果仅基于本次实测样本，不直接外推到其他模型或端点）。
