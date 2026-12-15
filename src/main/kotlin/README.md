# Edelweiss应用入口

这里是`ink.chyk.edelweiss`的源码入口，负责加载配置并手写装配运行期组件。

`Main.kt`读取配置、构造`EdelweissApp`并注册 JVM 关闭钩子；配置了chat时，主线程等待退出信号。`EdelweissApp.start()`按固定顺序执行过期媒体缓存清理、连接 MCP server、启动`ChatSessionRegistry`（历史恢复并订阅事件流）与启动各平台`PlatformClient`；`close()`按相反顺序停止平台连接、排空会话队列并释放 Agent、MCP 连接与 HTTP 资源。

IM事件入库后由`ChatSession`更新会话上下文并调度`Agent`；[agent](agent/README.md)包提供 `AgentLoop`、`AgentContext`、`AgentTool` 与 step journal。[media](media/README.md)包提供按内容hash存取原文件的全局缓存与永久文字描述表，供入站识图和后续追问使用。启动成功、事件入库、上下文更新和真实平台发送成功，是不同的验收环节。
