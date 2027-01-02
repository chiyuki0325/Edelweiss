# 子代理与信箱

子代理是接受另一个 agent 委托的 agent。创建它的 agent 称为持有者。双方各有自己的 Session，通过信件交换任务、进度和结果。

```text
持有者 ─── task / message ──→ 子代理
       ←─ message / result / error ─┘
             │
       agent_messages
             ↓
       收件人的观察增量 → 收件人的 Session
```

## 启用子代理

在需要派发任务的聊天中启用 `subagents`。下面的配置允许主聊天创建一层子代理，每轮最多执行 32 步。省略子代理的 `model` 时沿用聊天模型。

```yaml
agentPoolSize:
  default: 64
  subagent: 64

chats:
  "telegram:-1001234567890":
    model: primary
    subagents:
      enabled: true
      maxSteps: 32
      maxDepth: 1
```

持有者和子代理都使用持久化会话。子代理使用单独的 `subagent` 常驻池。达到深度上限的子代理仍可给父级写信。

## 局部 ID

每个持有者独立给直接子代理起名。两个群可以各自创建 `historian`，它们拥有不同的会话。父级给自己的子代理写信用局部 ID，子代理给父级写信用 `parent`。

```text
chat:room-a
├── historian             → chat:room-a/historian
│   └── reader            → chat:room-a/historian/reader
└── sa-127                → sa-127
    └── reader            → sa-127/reader
chat:room-b
└── historian             → chat:room-b/historian
```

`spawn_agent` 的可选参数 `id` 可以使用字母、数字、汉字、连字符和下划线，区分大小写。`parent` 和 `sa-数字` 为保留名称。省略时，系统沿用任务信主键生成 `sa-数字`。旧的自动编号仍可直接使用。

同一持有者再次创建同名子代理会收到重名错误。要继续原任务，可以用 `message_agent` 给原来的局部 ID 写信。子代理被淘汰或进程重启后，管理器会按任务信中的完整 ID 重新加载它的会话。

## 派发和通信

| 工具 | 接收方和参数 | 结果 |
| --- | --- | --- |
| `spawn_agent` | 用 `task` 说明任务，可附带 `id`、`context` 和 `expected_output`。主聊天还要提供 `task_basis` | 返回局部 ID，例如 `{"agent_id":"historian"}` |
| `message_agent` | `to` 填 `parent` 或自己的直接子代理 ID，`message` 填正文 | 成功后返回 `ok`，`still_working` 控制发送方是否要求继续运行 |

信箱在同一事务中检查重名并写入第一封任务信。`agent_messages`、Session 和 Inspector 使用完整 ID。来自 `historian` 的信在持有者的会话中显示为 `<agent-message from="historian" ...>`。

每封信只有一位收件人。收件人的信箱按信件 ID 拉取增量，观察时将信件渲染为消息，和其他来源一起追加到 Session。双方独立压缩各自的会话。子代理的工具执行过程保留在它自己的会话中。

## 结果何时送达

子代理可以用 `message_agent` 主动报告进度。运行结束时，`SubagentResultHook` 检查最后一次输出。

- 正常结束且最终输出为文本时，父级收到 `result`。最终输出包含工具调用时，钩子跳过自动回信。
- 最终文本为空、达到步数上限或运行失败时，父级收到 `error`。
- 运行被中断或停止时，钩子跳过自动回信。

信件落盘后通知收件人的唤醒源。主聊天在平台启动后恢复未观察的信件，子代理在加载时恢复。具体流程见[会话、观察与调度](session.md)和[子代理管理器](../src/main/kotlin/agent/subagent/SubagentManager.kt)。
