# Edelweiss

**⚠️ 注意：本项目仍在积极开发中。暂不推荐使用。**

---

Edelweiss 是使用 Kotlin 编写的，面向群聊的 AI agent 框架，支持 Telegram 与 QQ 平台。

它继承并演化了 [旧版 Cahciua v1](https://github.com/Menci/Cahciua/blob/0af799ee900add74b80e137146f513e54806abad/docs/dcp-design.md) 的 **DCP（Deterministic Context Pipeline）** 机制——不直接维护上下文，而是确定性地维护上下文的构造过程。在此基础上，Edelweiss 将其扩展为多路只读的 **Timeline**：群聊事件、agent 自身的 step 记录、后台任务通知与子代理信箱各自独立演进，在每次推理前按统一序号归并，并配合 append-only 投影与分离的尾部提示词保持前缀 KV Cache 稳定。

Edelweiss 的核心设计理念是**尊重模型天性**——顺应大模型在后训练与强化学习中熟悉的工作方式：外部消息与运行状态以贴近 chat template 的 XML 结构呈现、消息正文采用 Markdown；上下文压缩等采用极简提示词，不教模型做事；直接输出作为内部独白，发言、表态或保持沉默都交由原生 tool call 决定；参考 Codex 设计的 `bash` 落盘长输出、异步后台任务、子代理委派以及尾部软反馈等机制。Edelweiss 把群聊中的决策与执行留在模型最顺手的交互习惯里。