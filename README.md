# ❄️ Edelweiss Next

Edelweiss（雪绒花）是使用 Kotlin 编写、面向群聊场景的 AI agent 框架。

![Edelweiss 外部世界和内部世界](docs/images/readme-overview.svg)

### ✍️ 设计理念

Edelweiss 的核心设计理念是**尊重模型天性** —— 顺应大模型在后训练与强化学习中熟悉的工作方式：

- 消息与运行状态以贴近 chat template 的 XML 结构呈现，消息正文采用 Markdown；
- 上下文采用 append-only session，防止模型「左右脑互搏」；
- 模型的直接文本输出作为内部独白，发言、表态或保持沉默都交由 tool call 决定；
- 上下文压缩、历史记录回查等环节保持极简，毕竟这些过程模型已经被训练过千万次；
- 后台任务 / 超长输出自动落盘、子代理委派等机制，允许模型充分利用 `bash` 的潜能。

我们希望把群聊中的决策与执行，留在模型最顺手的交互习惯里。

### 🛠 功能特性

- **多平台按需接入**：支持 Telegram、QQ OneBot 11 与 QQ 官方 Bot。
- **主模型输入仅纯文本**：识图等采用其他模型的旁支对话，不强依赖多模态，防止请求体积爆炸。
- **面向群聊的调度与拟人化**：支持入站消息防抖与「正在输入」顺延、推理阶段新消息打断、基于上下文预算的异步自动压缩，针对各个模型特调的预置提示词，以及可用 UserScript 自定义规则的拟人化风格提醒。
- **灵活的扩展与隔离工作区**：内置 `bash`、SQLite 历史回查、联网搜索 / 网页抓取、子代理委派，同时支持采用 Skills 与 MCP 集成更多能力。支持将工作区隔离到 Docker / LXC / SSH 等外部环境。支持按群覆盖人设与提示词模板。
- **Inspector Web UI**：以人性化的方式查看 agent 拓扑、聊天上下文、模型请求与用量、工具结果，以及管理员侧的宿主机 / 沙箱信息与文件浏览。

### 👀 快速开始

详细部署步骤（含各平台接入与 systemd 常驻配置）请阅读 [部署 Edelweiss](docs/deploying-edelweiss.md)，配置人设、提示词、工具与隔离工作区请阅读 [自定义 Edelweiss](docs/customizing-edelweiss.md)。


### 🌟 特别感谢

- Edelweiss 从 [Menci](https://github.com/Menci) 的 [Cahciua](https://github.com/Menci/Cahciua) 中获取了大量设计思路，包括消息投影、模型特调提示词、拟人化风格提醒等。Edelweiss 是 Cahciua 的伴生项目。
- Edelweiss 采用了 OpenAI [Codex](https://github.com/openai/codex) 的 append-only session、Responses `item` as session item 设计、JSONL 搜索格式、子代理、后台任务等机制。我在[另一个分支](https://github.com/chiyuki0325/Edelweiss/tree/next)踩过不用这些设计的坑，并明白了这些成熟设计为什么存在。
- 感谢 [Star Brilliant](https://github.com/m13253)、[Yuu](https://github.com/tommy0103) 等同好提供的灵感和具体建议。