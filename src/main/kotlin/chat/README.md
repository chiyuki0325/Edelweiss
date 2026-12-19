# 聊天会话

每个聊天都有自己的 `ChatSession`。它持有平台适配器和聊天时间线，并为主 agent 装配提示词、工具和调度器。

```text
平台事件 → ChatSession.accept()
               ├─ 历史锁内 → 归档、投影、更新 ChatTimeline
               └─ 释放锁后 → 新增的外部消息进入 schedulingQueue → 处理命令或通知调度器

输入状态 → ChatSession.onTyping() → ChatAgentScheduler
```

| 包 | 职责 |
|---|---|
| [model](model/README.md) | 平台共用的事件、正文、用户和附件 |
| [timeline](timeline/README.md) | 计算投影，持有近期条目，渲染模型输入 |
| `persistence` | 事件归档、投影读写和离线状态 |
| `migration` | 用旧事件及其原有序号重建聊天投影 |
| `prompt` | 主聊天的系统提示词和尾部提示词。通用模板引擎在顶层 `prompt` 包 |
| `tools` | 发消息、表态、读取附件等聊天工具及发送前检查 |

[ChatTools.kt](ChatTools.kt) 在会话层组装工具。发送工具使用当前聊天的适配器，表态工具接收支持反应的适配器。发送前审查只在需要时通过 `reviewMessages()` 读取当前正文。指定回复时只查目标，其他情况按原消息顺序取最近三条仍可见的外部消息。文本整理和网络请求在历史锁外进行。

完整示例见[聊天时间线与已读回执](../../../../docs/chat-timeline.md)和[调度与防抖](../../../../docs/agent-scheduling.md)。
