# Edelweiss应用入口

这里是`ink.chyk.edelweiss`的源码入口，负责启动Spring上下文。

`Main.kt`扫描并装配应用Bean，注册关闭钩子；配置了chat时，主线程等待进程退出。平台连接和事件分发由各自的Spring生命周期Bean启停。

IM事件入库后由`ChatSession`更新会话上下文；[agent](agent/README.md)包已经提供 `AgentLoop`、`AgentContext` 和 step journal，但尚未接入事件分发和真实工具。[media](media/README.md)包提供按内容hash存取原文件的全局缓存，供入站识图和后续追问使用。启动成功、事件入库、上下文更新和真实平台发送成功，是不同的验收环节。
