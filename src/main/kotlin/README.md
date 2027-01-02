# Edelweiss应用入口

这里是`ink.chyk.edelweiss`的源码入口，负责加载配置并手写装配运行期组件。

`Main.kt`读取配置、构造`EdelweissApp`并注册 JVM 关闭钩子；配置了chat时，主线程等待退出信号。`EdelweissApp.start()`按固定顺序执行过期媒体缓存清理、连接 MCP server、启动`ChatSessionRegistry`（加载聊天状态并启动各会话的调度队列）与启动各平台`PlatformClient`；`close()`按相反顺序停止平台连接、排空会话队列并释放 Agent、MCP 连接与 HTTP 资源。

## 包与职责

聊天客户端归档外部事件。每个 agent 独立持有自己的 Session，按追加顺序保存已经纳入上下文的经历。

```text
平台 → chat → chat_events       agent → Session → session_entries
             chat_messages
             chat_users
```

| 包 | 主要入口 |
|---|---|
| [agent](agent/README.md) | `AgentRegistry` 装配 agent，`AgentLoop` 执行，`Session` 管理历史，`AgentScheduler` 调度 |
| [chat](chat/README.md) | `ChatSession` 连接平台、聊天档案、提示词和工具 |
| [adapter](adapter/README.md) | Telegram、OneBot 和 QQ 官方 Bot 客户端、平台接口及出站格式转换 |
| [config](config/README.md) | 配置模型加载、profile 合并与装配契约 |
| [llm](llm/README.md) | Responses 协议、流式传输和用量记录 |
| [media](media/README.md) | 媒体缓存、描述和视觉会话 |
| [skills](skills/README.md) | 内置 Skill 打包物化与工作区 Skill 扫描 |
| [inspector](inspector/README.md) | 内嵌只读观测服务、鉴权、HTTP 查询与 WebSocket 事件推送 |
| `tools` | 命令执行、历史导出（`export_history`）、休眠和 Web 工具。聊天专用工具在 `chat.tools`，工具契约在 `agent.tool` |
| `runtime` | 隔离工作区命令执行与文件读写封装（`WorkspaceRuntime`） |
| [database](database/README.md) | SQLite 初始化和表定义。各业务的仓库在对应的 `persistence` 子包 |
| `cli` | 离线工具入口：QQ 官方 Bot OpenID 查询与 [旧库离线迁移](cli/migration/README.md) |
