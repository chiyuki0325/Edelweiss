# 聊天会话

每个聊天都有自己的 `ChatSession`。它持有平台适配器和聊天档案，并为主 agent 装配提示词、工具和调度器。

```text
平台事件 → ChatSession.accept()
               ├─ 数据库事务 → 更新用户资料、归档事件、更新消息指针
               └─ 提交后 → 新消息和编辑进入 schedulingQueue → 按顺序处理

输入状态 → ChatSession.onTyping() → ChatWakeSource → AgentScheduler

agent 发起观察 → ChatObservation → 投影为 chat_item → 追加 Session 并更新观察进度
```

聊天在数据面和控制面分别以 `chat` 挂载。Chat 在内存中按事件 ID 保留待处理通知。观察事务提交后，Chat 清除游标已覆盖的通知，用剩余通知推导唤醒原因。重启时恢复观察游标，旧聊天通知不重新触发唤醒。防抖可以与推理同时进行。

`ChatWakeSource` 用 `chat_messages.id` 匹配编辑目标。原消息仍在防抖时，编辑延长等待。观察事务提交后，聊天记下本步刚看到的外部消息。推理期间编辑其中一条，调度器在原截止时间内按编辑事件 ID 登记下一次观察，并让本次闲聊输出失效。编辑不会执行命令。

`ChatWakeSource` 在新消息登记时记录它能否使旧输出失效。`StaleOutputHook` 在请求完成后决定是否采纳整批输出。失效的输出不会追加到 Session，也不会执行工具。已标记的受托工作继续执行。详见[输出采纳与两种失效条件](../../../../docs/observation-and-scheduling.md#输出采纳与两种失效条件)。

| 包 | 职责 |
|---|---|
| [model](model/README.md) | 平台共用的事件、正文、用户和附件 |
| [observation](observation/README.md) | 观察时投影为 JSON，请求时序列化为 XML |
| `persistence` | 事件归档、消息索引和离线状态 |
| `prompt` | 主聊天的系统提示词和尾部提示词。通用模板引擎在顶层 `prompt` 包 |
| `tools` | 发消息、表态、读取附件等聊天工具及发送前检查 |

[ChatTools.kt](ChatTools.kt) 在会话层组装工具。发送工具使用当前聊天的适配器，表态工具接收支持反应的适配器。发送前审查只在需要时通过 `reviewMessages()` 读取当前正文。指定回复时只查目标，其他情况按原消息顺序取最近三条仍可见的外部消息。
