# 后台任务

慢工具（目前是 `bash`）在前台等不到结果时，会自动升级为后台任务，让 agent 回到空闲、先去处理别人的消息。本文记录这套机制的形状、生命周期和一次完整流转。

## 归属

`BackgroundTaskManager` 归属单个 `Agent`，与 `StepJournal` 平级，由 `AgentRegistry.createAgent` 在 `AgentSpec.backgroundThreshold != null` 时创建，随该 Agent 一起存活和关闭。

它不再是全局单例，因此：

- 任务天然按 Agent 隔离，`kill_task` 杀不到别的会话的任务；
- 关闭一个会话只回收该会话自己的进程树，不影响其他会话；
- 配置了 `backgroundThreshold` 的 Agent 会自动带上 `kill_task` 工具，模型总能终止自己启动的长时任务。

`backgroundThreshold` 为 null 的 Agent（识图、上下文压缩等一次性 agent）完全不创建这个管理器，也不会多出 `kill_task` 工具。

## 协程结构

`BackgroundTaskManager` 自己持有一个 `CoroutineScope(SupervisorJob() + Dispatchers.IO)`，和 `AgentLoop` 的作用域平级、互不嵌套：

```text
Agent
├── AgentLoop.scope      每次 start() 的 run 协程
└── BackgroundTaskManager.scope
    └─ 可转后台工具的协程（前台超时后原地升级，不随 run 结束或 interrupt 取消）
```

有一层 `agentScope` 包住两者没有意义：关 Agent 时本来就要按固定顺序显式关掉两个角色，多包一层只会让关闭路径重复取消。

`Agent.close()` 的顺序是 `loop.close()` → `backgroundTasks.close()`：先停执行循环，阻止新 run 和新的工具调用进来，再关后台任务，等 `bash` 等在 `finally` 里杀完进程树。

`Agent.closeIfIdle()` 只在「循环空闲 **且** 没有运行中后台任务」时允许淘汰。这个判定在 `loop` 的 `lifecycleLock` 内一次性求值，避免淘汰判定和后台任务启动撞车。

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
          ├─ 预分配输出文件 scratchpad/bash-a1b2c3d4.txt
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
                ├─ 更新 DB 第 42 行为 COMPLETED + completedAt + finalSummary + outputPath，并在同一事务里领取完成序号
                ├─ 从本 Agent 的 activeTasks 移除 #42
                └─ 向 agent.backgroundTaskCompletions 发出完成记录

t = 30.0s [ChatSession → 调度器 → AgentLoop]
          ├─ ChatSession 收到 agent.backgroundTaskCompletions，调 scheduler.wake()（绕过防抖、不打断推理）
          ├─ AgentLoop 启动新 run → AgentContext.snapshot() 拉取 backgroundTasks.completedTimeline()
          ├─ #42 作为 <runtime-event type="task_completed" task-id="42" ...> 按完成序号插入时间线
          └─ 模型看到结果，回复用户
```

落盘的粒度是整个 step：`executeTools` 要收齐本 step 所有泳道的 `ToolResult` 才调 `context.completeStep`，所以上图中 `t = 10.0s` 到 `10.1s` 之间不会为单独的 bash 调用插一次落盘。

完成通知在时间线上要等到下一次 `snapshot()` 才可见：`AgentContext` 只取 `seq < snapshotSeq` 的条目。

## 压缩游标

后台任务的完成顺序和启动 ID 顺序无关（任务 1 可能比任务 2 跑得久）。完成通知在进入终态的同一事务里从全局时钟领取 `seq`，写入 `background_tasks.completed_seq`；压缩游标就是这个完成序号。

`BackgroundTaskManager` 自己维护这个游标，对外的接口与 `StepJournal` 对称：`advanceCursor(...)` 单调推进，`completedTimeline()` 按当前游标取数据。`AgentContext` 用 `AppendOnlyTimeline` 把它适配成 `CompactableTimeline`（key 为 `background_tasks`），冷启动 `restore()` 与压缩完成后的 `applyCompaction` 都通过 `applyCheckpoint` 推进这个游标，`snapshot()` 把这条时间线并入归并列表。

## 关机顺序中的一条约束

`ChatSession.tearDown` 的顺序是 `scope.cancel()` → `scheduler.close()` → `agentRegistry.remove(agentId)`。先取消订阅、再移除 Agent，保证 `Agent.close()` 之后才到达的状态回写不会触发任何已关闭的监听者。

这个顺序是有意义的，改动时要留意：如果把 `agentRegistry.remove()` 提到 `scope.cancel()` 前面，Agent 关闭时取消回调的异步状态回写就会在订阅还活着的时候到达，让 `runSettledListeners` 和后台任务唤醒这些监听者多触发一次。

多会话关机是并发的：`ChatSessionRegistry.stop()` 和 `AgentRegistry.close()` 都在 `Dispatchers.IO` 上用 `supervisorScope` 并发关闭，使总耗时回到单个关闭窗口（每个会话队列排空最多 5s，每个 Agent 的后台任务 drain 最多 3s），不会随会话数线性增长。

这两处必须切到 IO 线程池：`runBlocking` 默认跑在单线程事件循环上，而 `session.stop()` 与 `agent.close()` 内部都是阻塞等待，不换线程的话第一个会话就会把事件循环堵死，其余协程排不上队，并发退化成串行。单个关闭失败也不该连累其余会话，所以每个关闭都包在 `runCatching` 里。
