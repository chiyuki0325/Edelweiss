# ❄️ Edelweiss

Edelweiss 是使用 Kotlin 编写、面向群聊场景的 AI agent 框架。

### ✍️ 设计理念

Edelweiss 的核心设计理念是**尊重模型天性**——顺应大模型在后训练与强化学习中熟悉的工作方式：

- 外部消息与运行状态以贴近 chat template 的 XML 结构呈现，消息正文采用 Markdown；
- 上下文压缩等环节使用极简提示词，毕竟这些过程模型已经被训练过千万次；
- 模型的直接文本输出作为内部独白，发言、表态或保持沉默都交由原生 tool call 决定；
- 参考 Codex 设计了 `bash` 超长输出自动落盘、慢任务自动转异步后台任务、子代理委派等机制。

我们希望把群聊中的决策与执行，留在模型最顺手的交互习惯里。

### 📜 上下文构造

Edelweiss 继承并演化了 [旧版 Cahciua v1](https://github.com/Menci/Cahciua/blob/0af799ee900add74b80e137146f513e54806abad/docs/dcp-design.md) 的 **Deterministic Context Pipeline** 机制：不维护上下文，而是维护上下文的构造过程。群聊消息、子代理来信、后台任务和 agent 自己的工作记录各自维护一条时间线；每次调用模型前，agent 取得各条时间线的统一快照，按统一序号回放并归并这些记录。

![多路时间线按逻辑时钟归并](docs/images/dcp-overview.svg)

每次调用模型，还会更新「已读位置」。这样可以做到，未读消息的编辑直接更新原文，已读消息的编辑则作为新记录追加，从而在不破坏前缀缓存的前提下还原真实的阅读顺序。

### 🛠 功能特性

- **多平台按需接入**：支持 Telegram、QQ OneBot 11 与 QQ 官方 Bot。
- **主模型纯文字**：主模型输入采用纯文字，识图等采用其他模型的旁支对话，不强依赖多模态。
- **面向群聊的调度与拟人化**：支持入站消息防抖与「正在输入」顺延、推理阶段新消息打断、基于上下文预算的异步自动压缩，针对各个模型特调的预置提示词，以及拟人化风格提醒。
- **灵活的扩展与隔离工作区**：内置 `bash`、SQLite 历史回查、联网搜索 / 网页抓取、子代理委派，同时支持采用 Skills 与 MCP 集成更多能力。支持将工作区隔离到 Docker / LXC / SSH 等外部环境。支持按群覆盖人设与提示词模板。
- **Inspector Web UI**：以人性化的方式查看 agent 拓扑、聊天上下文、模型请求与用量、工具结果，以及管理员侧的宿主机 / 沙箱信息与文件浏览。

### 👀 快速开始

详细部署步骤（含各平台接入与 systemd 常驻配置）请阅读 [部署 Edelweiss](docs/deploying-edelweiss.md)，配置人设、提示词、工具与隔离工作区请阅读 [自定义 Edelweiss](docs/customizing-edelweiss.md)。

### 🌟 特别感谢

- Edelweiss 从 [Menci](https://github.com/Menci) 的 [Cahciua](https://github.com/Menci/Cahciua) 中获取了大量设计思路，包括 DCP、模型特调提示词、拟人化风格提醒等。Edelweiss 是 Cahciua 的伴生项目。
- [Star Brilliant](https://github.com/m13253)、[Yuu](https://github.com/tommy0103) 等同好提供的灵感和具体建议。

