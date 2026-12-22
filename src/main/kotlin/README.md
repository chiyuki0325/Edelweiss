# Edelweiss应用入口

这里是`ink.chyk.edelweiss`的源码入口，负责加载配置并手写装配运行期组件。

`Main.kt`读取配置、构造`EdelweissApp`并注册 JVM 关闭钩子；配置了chat时，主线程等待退出信号。`EdelweissApp.start()`按固定顺序执行过期媒体缓存清理、连接 MCP server、启动`ChatSessionRegistry`（恢复历史并启动各会话的调度队列）与启动各平台`PlatformClient`；`close()`按相反顺序停止平台连接、排空会话队列并释放 Agent、MCP 连接与 HTTP 资源。

## 包与职责

平台接入层把消息转换为统一的聊天事件，聊天会话把它投影到时间线。agent 取得快照后才将各条时间线合并成模型输入。下图的箭头指向各包使用的类型。

```text
adapter ────→ chat.model ←──── chat.timeline ────→ agent.timeline
                   ↑                 ↑
                   └── chat.persistence
                             ↓
                       database.tables
```

| 包 | 主要入口 |
|---|---|
| [agent](agent/README.md) | `AgentRegistry` 装配 agent，`AgentLoop` 执行，`AgentContext` 管理历史，`AgentScheduler` 调度 |
| [chat](chat/README.md) | `ChatSession` 连接平台、聊天时间线、提示词和工具 |
| [adapter](adapter/README.md) | Telegram、OneBot 和 QQ 官方 Bot 客户端、平台接口及出站格式转换 |
| [llm](llm/README.md) | 模型协议、流式传输和用量记录 |
| [media](media/README.md) | 媒体缓存、描述和视觉会话 |
| `tools` | 命令执行、休眠和 Web 工具。聊天专用工具在 `chat.tools`，工具契约在 `agent.tool` |
| [database](database/README.md) | SQLite 初始化、迁移和表定义。各业务的仓库在对应的 `persistence` 子包 |
