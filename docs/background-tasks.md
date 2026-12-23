# 后台任务

慢工具（目前是 `bash`）在前台等不到结果时，会自动升级为后台任务，让 agent 回到空闲、先去处理别人的消息。本文记录这套机制的形状、生命周期和一次完整流转。

## 归属

`BackgroundTaskManager` 归属单个 `Agent`，与 `StepJournal` 平级，由 `AgentRegistry.createAgent` 在 `AgentSpec.backgroundThreshold != null` 时创建，随该 Agent 一起存活和关闭。

任务归属决定了以下行为。

- 任务天然按 Agent 隔离，`kill_task` 杀不到别的会话的任务；
- 关闭一个会话只回收该会话自己的进程树，不影响其他会话；
- 配置了 `backgroundThreshold` 的 Agent 会自动带上 `kill_task` 工具，模型总能终止自己启动的长时任务。

`backgroundThreshold` 为 null 的 Agent（例如识图 agent）完全不创建这个管理器，也不会多出 `kill_task` 工具。

## 协程结构

`BackgroundTaskManager` 自己持有一个 `CoroutineScope(SupervisorJob() + Dispatchers.IO)`，和 `AgentLoop` 的作用域平级、互不嵌套：

```text
Agent
├── AgentLoop.scope      每次 start() 的 run 协程
└── BackgroundTaskManager.scope
    └─ 可转后台工具的协程（前台超时后原地升级，不随 run 结束或 interrupt 取消）
```

关闭 agent 时，先阻止启动新运行，再取消执行循环和压缩等后台工作，随后关闭后台任务管理器及子代理管理器。仍有后台任务时，`Agent.closeIfIdle()` 会拒绝淘汰该 agent。

## ToolTaskProgress 的传递方式

工具不再接收运行时上下文对象，`AgentTool.execute` 就是 `suspend fun execute(arguments: JsonElement): ToolOutcome`。需要上报实时摘要和输出文件路径的长时工具，用协程上下文元素取：

```kotlin
currentCoroutineContext()[ToolTaskProgress]?.let { progress ->
    progress.setOutputPath { outputPath }
    progress.setLiveSummary { "Command: ..." }
}
```

`runOrBackground` 启动协程时注入这个元素，所以直接在 `AgentLoop` 前台执行的调用取到 null，`bash` 也就不上报进度。

工具的其它运行时参数（如输出字节上限）同样经由构造参数传入，`bashTool(workspaceRuntime, outputLimiter, maxOutputBytes)` 由 `chatTools` 从 `chatConfig.tools.maxOutputBytes` 提供。

## 一次完整流转

以 `bash` 为例，前台等待窗口 10s：

```text
t = 0.0s  [AgentLoop.executePrepared]
          发现 bash 声明了 ToolBackgroundPolicy.Enabled 且本 Agent 启用了后台任务，
          于是调用 backgroundTasks.runOrBackground(foregroundWait = 10s) { item.tool.execute(item.arguments) }
            ├─ 创建 ToolTaskProgress（CoroutineContext.Element）
            ├─ 在 BackgroundTaskManager.scope 启动 [协程 B]: val execution = scope.async(progress) { ... }
            └─ [协程 A] 挂起等待: withTimeoutOrNull(10s) { execution.await() }

t = 0.0s  [协程 B: BashTool.execute]
          ├─ 预分配输出文件 scratchpad/output-2026-12/23/bash-a1b2c3d4.txt
          ├─ 通过 currentCoroutineContext()[ToolTaskProgress] 注册 outputPath 与 liveSummary
          └─ workspaceRuntime.startProcess(...) 启动子进程并阻塞等待退出

t = 10.0s [协程 A: 等待超时，单方决定升级为后台任务]
          ├─ withTimeoutOrNull(10s) 返回 null，且 execution.isCompleted 仍为 false
          ├─ 往 DB 表 background_tasks 插一条 RUNNING 记录，拿到 taskId = 42
          ├─ 把 ManagedTask(id = 42, job = execution, progress) 写入本 Agent 的 activeTasks
          ├─ 启动独立收尾协程 [协程 C] 等待 execution.await()
          └─ runOrBackground 返回 Backgrounded(taskId = 42, outputPath, liveSummary)
          [协程 A] 把它格式化成纯文本 ToolResult（status: running_in_background, task_id: 42 ...）
          → 本 step 落盘 COMPLETED，当前 step 结束！

t = 10.1s [协程 A: 下一个 step]
          ├─ context.snapshot() 拼尾部提示词，从 agent.activeBackgroundTasks 实时读出 #42
          ├─ 模型看到 <active-background-tasks>，给用户回一句「正在后台跑，好了告诉你」
          └─ AgentLoop 回到 IDLE，本次 run 结束（协程 B 在 BackgroundTaskManager.scope 里继续跑）

t = 30.0s [协程 B: 子进程退出 → 协程 C: 收尾落盘]
          ├─ BashTool 回读 bash-a1b2c3d4.txt，返回 ToolOutcome("exit_code: 0\ndone")，execution 完成
          └─ [协程 C] 从 execution.await() 醒来，进入 finalizeBackgroundTask（NonCancellable）：
                ├─ 用 outputLimiter 截断摘要
                ├─ 在所属 agent 的历史锁内提交终态和完成序号
                ├─ 把同一条结果追加到内存，再释放锁
                ├─ 从 activeTasks 移除 #42
                └─ 向 agent.backgroundTaskCompletions 发出完成记录

t = 30.0s [AgentScheduler → AgentLoop]
          ├─ 调度器收到任务 ID 和完成序号，提交运行请求
          ├─ 空闲且无阻断时开始运行
          ├─ 快照将任务结果按完成序号归并到上下文中
          └─ 模型看到 <runtime-event type="task_completed" task-id="42" ...>
```

落盘的粒度是整个 step：`executeTools` 要收齐本 step 所有泳道的 `ToolResult` 才调 `context.completeStep`，所以上图中 `t = 10.0s` 到 `10.1s` 之间不会为单独的 bash 调用插一次落盘。

完成记录在发出通知前已经进入 `BackgroundTaskManager` 的内存时间线。纯内存 agent 只在这里保留完成记录。持久化 agent 恢复时从数据库加载压缩切点之后的记录。若当前运行的后续快照读到了它，并且本轮正常结束，调度器会按[已处理位置](chat-timeline.md#6-已读已处理和唤醒)消除这次唤醒。

## 后台任务的压缩切点

任务 1 可能比任务 2 更晚结束。完成通知在任务进入终态的同一事务里领取全局序号，写入 `background_tasks.completed_seq`。

按[统一切点规则](context-and-compaction.md#为什么一个切点就够了)，后台任务结果和所属 agent 的其他时间线共用 `cutoffSeq`。假设切点是 3，本次快照占号 8，就读取该 agent 中满足 `3 < completed_seq < 8` 的结果。任务即使在压缩前就已启动，只要后来才完成，它的结果仍会获得新序号。

## 关机顺序中的一条约束

`ChatSession.tearDown` 先取消会话协程并关闭调度器，再从注册表移除 agent。这样关闭后台任务时，即使完成事件迟到，已经关闭的调度器也不会再次启动运行。

多会话关机是并发的：`ChatSessionRegistry.stop()` 和 `AgentRegistry.close()` 都在 `Dispatchers.IO` 上用 `supervisorScope` 并发关闭，使总耗时回到单个关闭窗口（每个会话队列排空最多 5s，每个 Agent 的后台任务 drain 最多 3s），不会随会话数线性增长。

这两处必须切到 IO 线程池：`runBlocking` 默认跑在单线程事件循环上，而 `session.stop()` 与 `agent.close()` 内部都是阻塞等待，不换线程的话第一个会话就会把事件循环堵死，其余协程排不上队，并发退化成串行。单个关闭失败也不该连累其余会话，所以每个关闭都包在 `runCatching` 里。
