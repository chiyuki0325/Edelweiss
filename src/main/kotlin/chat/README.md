# 聊天会话

每个聊天都有自己的 `ChatSession`。它持有平台适配器和聊天时间线，并为主 agent 装配提示词、工具和调度器。

```text
平台客户端 → ChatSession.accept() → 归档事件并更新聊天时间线
    │                                      │
    └─ 提交后发布通知                       │
             ↓                             ↓
    ChatAgentScheduler ── 启动运行 → AgentContext.snapshot()
```

| 包 | 职责 |
|---|---|
| [model](model/README.md) | 平台共用的事件、正文、用户和附件 |
| [timeline](timeline/README.md) | 计算投影，持有近期条目，渲染模型输入 |
| `persistence` | 事件归档、投影读写和离线状态 |
| `migration` | 用旧事件及其原有序号重建聊天投影 |
| `prompt` | 主聊天的系统提示词和尾部提示词。通用模板引擎在顶层 `prompt` 包 |
| `tools` | 发消息、表态、读取附件等聊天工具及发送前检查 |

[ChatTools.kt](ChatTools.kt) 在会话层组装工具。发送工具使用当前聊天的适配器，表态工具接收支持反应的适配器。发送前检查只在需要时调用只读的历史查询，不推进已读位置。

完整示例见[聊天时间线与已读回执](../../../../docs/chat-timeline.md)和[调度与防抖](../../../../docs/agent-scheduling.md)。
