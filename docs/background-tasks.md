# 后台任务

编译代码、抓大文件、跑耗时脚本等工具调用可能持续几分钟。如果 `AgentLoop` 在当前步一直同步等待，主聊天会被整段锁死，既无法回复群里的新消息，也无法响应其他事件。

后台任务机制把**「前台同步等待」**与**「后台继续执行」**无缝衔接在同一个协程里：可转后台的工具先在前台等满配置窗口，窗口内跑完就按普通工具直接返回；超时未完时原地升级为受管后台任务，先给模型返回一个带 `task_id` 的工具结果释放当前步，等任务真正结束时再通过观察源把最终结果送回 Session。

![后台任务前台升级、进度心跳与双序号完成流](images/background-tasks-flow.svg)

下文依次说明归属与协程结构、前台转后台与并发许可、进度探针与心跳、为什么需要双序号完成流、任务取消与关机约束，以及一次完整流转。

## 归属与协程结构

每个启用了后台任务（配置了 `AgentSpec.backgroundThreshold`，聊天对应 `tools.backgroundThresholdSec`）的 agent 持有自己独立的 `BackgroundTaskManager`（见 [BackgroundTaskManager.kt](../src/main/kotlin/agent/background/BackgroundTaskManager.kt)）。`AgentRegistry` 在装配该 agent 时会自动向其工具列表追加 `kill_task` 工具。

这种按 agent 隔离的归属带来三个直接性质：

- **权限天然隔离**：`kill_task` 的闭包只操作当前 agent 的 `BackgroundTaskManager`，无法查看或终止其他聊天或其他子代理的任务。
- **独立于 `AgentLoop` 生命周期**：管理器维护自己的 `CoroutineScope(SupervisorJob() + Dispatchers.IO)`，而不是挂在某一次运行（Run）的协程下。因此本步释放、本轮结束甚至下一轮被打断，后台任务都会继续执行。
- **阻止过早淘汰**：`Agent.closeIfIdle()` 在生命周期锁内检查 `backgroundTasks.hasActiveTasks`，只要还有后台任务在跑，注册表就不会因 LRU 淘汰关闭该 agent。

## 前台等待、后台升级与并发名额

任何声明了 `AgentTool.backgroundable = true` 的工具（例如 `bash`、`download_attachment`、`export_history`、`read_image`、`ask_about_image` 等）都会经过 `BackgroundTaskManager.runOrBackground`：

1. 工具闭包在管理器的 `scope.async(progress)` 中启动，并把新建的 `ToolTaskProgress` 放进协程上下文；工具自身不需要感知自己是在前台还是后台。
2. 调用方通过 `withTimeoutOrNull(foregroundWait) { execution.await() }` 等待。若窗口内结束（或超时边界瞬间恰好完成），直接返回 `Completed(outcome)`，不写入 `background_tasks`。
3. 超过前台窗口仍未结束，管理器调用 `store.recordStarted` 落盘获得 `taskId`，登记进 `activeTasks`，触发 `progress.markBackgrounded(taskId)` 和 `AgentEvent.TaskStarted`，并挂接独立的收尾协程和可选心跳协程。
4. `AgentLoop` 将其包装成纯文本 `ToolOutcome` 返回给模型（包含 `status: running_in_background`、`task_id`、可选 `output_file` 与实时摘要），且 **`stillWorking = false`**。如果同一步没有其他需要继续的工具，本轮运行就会自然回到 `IDLE`，等待完成事件、心跳或群聊新消息再次唤醒。

### 并行泳道的信号量名额

对位于 `ToolExecutionLane.PARALLEL` 的可转后台工具，`AgentLoop` **先获取 `toolCallLimiter` 许可，再进入 `runOrBackground`**，并且把许可释放挂在工具协程的 `finally` 里（见 [AgentLoop.kt](../src/main/kotlin/agent/AgentLoop.kt#L670-L690)）：

- 排队等待并发名额的时间不算进前台等待窗口，避免一波并发调用还没开始跑就被误判超时转后台；
- 工具转入后台后仍继续占住一个 `maxConcurrentCalls` 名额，直到它真正结束才归还，防止后台任务无限堆积打爆宿主机或容器资源。

## 进度探针与运行中心跳

长时工具可以在执行期间通过 `currentCoroutineContext()[ToolTaskProgress]` 注册三个回调：

- `setOutputPath { ... }`：提供日志或输出文件在工作区中的路径；
- `setLiveSummary { ... }`：提供转后台当下或被终止时可附带的实时摘要；
- `setOutputProbe(probe)`：暴露 `currentSizeBytes()` 与 `readRecentOutput(maxBytes)`，供心跳监控判断任务是否仍在产出输出。

当 agent 同时装配了 `RuntimeEventPublisher` 与 `BackgroundTaskHeartbeatConfig`（主聊天默认开启），且工具注册了 `ToolOutputProbe` 时，任务转后台后会启动 `monitorTaskProgress` 监控协程：

- **安静退避 vs 活跃退避**：定时轮询输出字节数。若持续没有新输出达到 `quietInitialDelay`，按较短间隔发出带 `noOutputSec` 的 `task_still_running` 运行时事件并指数退避（不超过 `maxInterval`）；若持续有新输出，按较长的 `activeInterval` 低频检查并退避；一旦输出字节再次增长，安静退避重置。
- **运行中跳过**：检查到 `owner.state != AgentState.IDLE` 时跳过本次心跳，避免在 agent 正在忙着处理别的事时堆积冗余唤醒。
- **防止心跳越过终态**：心跳写库和终态落盘共用同一把 `completionMutex`，收尾协程在拿到结果后的 `finally` 中第一时间取消监控协程，确保不会在任务完成之后又发出一条「仍在运行」的心跳。
- **重启不单独唤醒**：心跳事件属于 `runtime` 观察源（`restorePending = false`），进程重启后旧心跳不会单独拉起 agent，只会在下次观察时一并读入。

## 双序号完成流与压缩兼容性

假设 agent 先后把任务 1 和任务 2 转入后台，任务 2 跑得快先结束，任务 1 过了一分钟才结束。如果观察源按 `background_tasks.id` 记游标，看到任务 2 时把游标推进到 2，稍后完成的任务 1（ID = 1）就会被永远跳过。

因此持久化存储把「任务标识」和「完成顺序」拆成两张表、两个编号：

| 编号 | 所在表 | 产生时机 | 用途 |
| --- | --- | --- | --- |
| `id` | `background_tasks` | 工具超过前台窗口转入后台时 | 供模型、Inspector 和 `kill_task` 标识与终止任务 |
| `id`（`completionId`） | `background_task_completions` | 任务进入终态（`COMPLETED` / `FAILED` / `KILLED` / `INTERRUPTED`）时 | 严格按完成先后递增，供 `background` 观察源按序拉取增量 |

收尾协程在 `NonCancellable` 与 `completionMutex` 保护下，在同一事务中更新 `background_tasks` 的终态摘要并向 `background_task_completions` 追加一条完成事件。提交后发出 `AgentEvent.TaskCompleted` 并通知 `background` 观察源进入 `Ready`。

因为完成消息本身是作为新观察条目追加到 Session 尾部的，**即使启动该任务的原始 `function_call` 已经被早前的上下文压缩覆盖，后到达的完成消息依然会正常进入 Session**，不会破坏任何压缩切点不变量。

## 任务终止、重启恢复与关机顺序

### 主动终止（`kill_task`）

模型调用 `kill_task(task_id)` 时，管理器先对 `managed.killedByTool` 做原子置位，再取消工具协程 `managed.job`。工具取消完全依赖 Kotlin 协程的结构化取消（例如 `bash` 在 `finally` 中终止子进程树，HTTP 客户端中断请求），管理器本身不耦合任何具体工具实现。

取消目标只针对 `execution` 协程，不会取消负责落盘的收尾协程；收尾协程捕获取消后把终态记为 `KILLED` 并附带实时摘要，经正常完成流回送给模型。

### 关机与重启恢复

进程关闭时遵循严格的逆序：**先停止平台连接和调度器，再关闭 `Agent` 及其 `BackgroundTaskManager`**，防止关机期间晚到的完成回调再次拉起运行。

`BackgroundTaskManager.close()` 标记 `closed = true`、清空 `activeTasks` 并取消整个管理器作用域，随后最多等待 3 秒（`SHUTDOWN_WAIT_MS`）让工具协程的 `finally` 清理（如杀掉子进程树）排空。

因关机触发的取消不会把任务写成终态，数据库中仍保留 `RUNNING`；待下次启动时由持久化恢复将遗留的 `RUNNING` 任务统一标记为 `INTERRUPTED` 并生成完成事件。主聊天在平台启动后、子代理在加载时调用 `restoreNotifications` 恢复所有游标之后尚未观察的完成事件。

## 一次完整流转

1. 主聊天模型调用 `bash` 运行构建命令；`AgentLoop` 获取并行信号量许可后交给 `BackgroundTaskManager.runOrBackground`。
2. 命令执行超过 `backgroundThresholdSec`，管理器写入 `background_tasks` 拿到 `taskId = 12`，标记 `running_in_background` 并返回 `stillWorking = false`，本轮释放回到 `IDLE`。
3. 期间群友在群里闲聊，agent 照常被唤醒回复；如果构建长时间无输出且 agent 空闲，监控协程写入 `task_still_running` 心跳提醒模型决定继续等待或调用 `kill_task(12)`。
4. 构建完成，收尾协程先取消心跳监控，截断过长输出（超限时落盘 `scratchpad`），在单事务中把任务 12 标记为 `COMPLETED` 并在 `background_task_completions` 写入完成事件，随即归还并行信号量许可。
5. `background` 观察源变为 `Ready`，唤醒调度器；下一步观察按 `completionId` 读取完成事件、追加 `<background-task-completed>` 到 Session 并推进 `background` 游标，模型向群友汇报构建结果。
