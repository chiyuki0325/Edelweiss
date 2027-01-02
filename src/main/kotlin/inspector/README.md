# Inspector 后端

内嵌于主进程的只读观测服务，将 `inspector/` 前端静态资源、HTTP 查询接口和 `/api/events` WebSocket 事件流暴露在 `127.0.0.1:<port>`。主要模块包括：`InspectorServer`（HTTP/WS 路由装配）、`InspectorAuth` / `InspectorSessions`（登录与票据鉴权）、`InspectorQueries`（运行态与 SQLite 只读查询）、`InspectorEvents` / `InspectorConnection`（按需订阅推送）、`InspectorReports`（周期状态汇总）以及 `SandboxQueries`（工作区只读浏览）。架构图见 [Inspector 调试界面](../../../../docs/inspector.md)。

## 权限与会话边界

- 管理员通过 `inspector.password` 登录，可访问全部接口。
- 群成员通过 `/inspect` 获取一次性票据链接（5 分钟内有效，兑换后会话有效 30 分钟），`InspectorSession.chatId` 固定到目标聊天。
- 群访客访问 `/api/topology` 时只返回该聊天子图；访问 `/api/agents/{id}/history` 和 `/api/agents/{id}/runs` 时允许查看该聊天的活跃 agent 及 `agent_messages.childIds("chat:<chatId>")` 中的历史子代理，即使子代理已不在常驻池中。
- `/api/models`、`/api/requests`、`/api/clients/{id}` 以及工作区文件接口仅限管理员。

## HTTP 与 WebSocket 分工

- **HTTP** 提供打开面板时的初始状态与历史分页：`/api/topology`、`/api/models`、`/api/requests`、`/api/clients/{id}`、`/api/adapters/{id}`、`/api/chats/{id}`、`/api/agents/{id}`（含 `/context`、`/tasks`、`/mailbox`、`/history`、`/runs`）及工作区浏览路由。
- **WebSocket `/api/events`** 推送拓扑变更、状态摘要，并按客户端发送的 `subscribe` / `unsubscribe` 消息定向下发单个 `agentId` 的实时请求与增量输出，或单个 `chatId` 的调度器状态变化。会话到期或注销时主动关闭连接。

前端源码位于仓库根目录的 `inspector/`，构建时由 Gradle 的 `buildInspector` 任务打包进 JAR 的 `inspector/` 资源目录。详细订阅协议见[静态切点与动态事件监听](../../../../docs/agent-hooks-and-events.md#inspector-订阅协议)，页面功能见 [Inspector 调试界面](../../../../docs/inspector.md)。
