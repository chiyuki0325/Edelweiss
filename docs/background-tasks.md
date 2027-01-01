# 后台任务

长时间运行的工具可以在前台等待超时后继续工作。agent 先收到带任务 ID 的工具结果，任务结束后再通过观察收到完成消息。

```text
工具调用 ── 前台完成 ───────────────→ 工具结果
    └──── 超过前台等待时间 ────────→ 带任务 ID 的工具结果
              └─ 后台继续执行 → 完成事件 → 观察 → 完成消息
```

## 任务归属

启用后台任务的 agent 持有自己的 `BackgroundTaskManager` 和 `kill_task` 工具。聊天通过 `tools.backgroundThresholdSec` 配置允许转后台的工具在前台等待多久。任务转入后台时，原协程继续执行，运行结束后仍可工作。

`kill_task` 只能终止当前 agent 的任务。后台任务仍在执行时，注册表会保留该 agent。关闭聊天时先停止调度，再关闭 agent 和它管理的任务。

## 进度与心跳

长时工具可以通过协程上下文中的 `ToolTaskProgress` 提供输出路径、实时摘要和输出探针。

```kotlin
currentCoroutineContext()[ToolTaskProgress]?.let { progress ->
    progress.setOutputPath { outputPath }
    progress.setLiveSummary { "正在生成报告" }
}
```

Inspector 可以查询当前活跃任务。启用心跳后，任务长时间没有输出或仍在持续输出时，管理器按相应间隔发送 `task_still_running` 运行时事件。重启后，旧心跳会在下次观察时进入会话，不会单独唤醒 agent。

## 完成顺序与恢复

假设先启动任务 1 和任务 2，任务 2 先结束。若按任务 ID 记录进度，看到任务 2 就可能跳过稍后完成的任务 1。因此持久化任务使用两个编号。

| 编号 | 产生时机 | 用途 |
| --- | --- | --- |
| `background_tasks.id` | 工具转入后台 | 查询和终止任务 |
| `background_task_completions.id` | 任务进入终态 | 按完成顺序接收通知 |

任务终态和指向该任务的完成事件在同一事务中写入。提交后，管理器通知唤醒源。下次观察按完成事件 ID 读取增量，追加完成消息并推进 `background` 游标。即使任务启动时的工具调用已被压缩，稍后到达的完成消息仍会进入会话。

主聊天在平台启动后恢复未观察的完成事件，子代理在加载时恢复。更多细节见[会话、观察与调度](session.md)和[后台任务管理器](../src/main/kotlin/agent/background/BackgroundTaskManager.kt)。
