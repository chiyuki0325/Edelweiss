# Edelweiss

**⚠️ 注意：本项目仍在积极开发中。暂不推荐使用。**

---

Edelweiss 是使用 Kotlin 编写的，面向群聊的 AI agent 框架，支持 Telegram 与 QQ 平台。

它继承并演化了 [旧版 Cahciua v1](https://github.com/Menci/Cahciua/blob/0af799ee900add74b80e137146f513e54806abad/docs/dcp-design.md) 的 **DCP（Deterministic Context Pipeline）** 机制。群聊、子代理来信、后台任务和 agent 自己的工作记录各有一条时间线。每次推理前，agent 从内存中取得快照，按统一序号归并这些记录。未读消息的编辑直接更新原文，已读消息的编辑作为新记录追加。

[聊天时间线与已读回执](docs/chat-timeline.md)介绍消息如何随读取发生变化。[多路时间线与上下文压缩](docs/context-and-compaction.md)介绍模型输入的组装、摘要和重启恢复。[历史回查](docs/history-query.md)介绍 `query_history` 的视图、权限和原生扩展。

Edelweiss 的核心设计理念是**尊重模型天性**——顺应大模型在后训练与强化学习中熟悉的工作方式：外部消息与运行状态以贴近 chat template 的 XML 结构呈现、消息正文采用 Markdown；上下文压缩等采用极简提示词，不教模型做事；直接输出作为内部独白，发言、表态或保持沉默都交由原生 tool call 决定；参考 Codex 设计的 `bash` 落盘长输出、异步后台任务、子代理委派以及尾部软反馈等机制。Edelweiss 把群聊中的决策与执行留在模型最顺手的交互习惯里。

## Inspector

在 `config.example.yaml` 中查看 `inspector` 和各聊天的 `inspector.enabledUsers` 配置。启用后必须提供管理员密码。反向代理部署时将 `publicUrl` 指向浏览器访问的公开地址，转发 HTTP 与 WebSocket。

允许的用户发送 `/inspect` 可以获取当前聊天的访问链接。管理员可以查看宿主机与沙箱信息、浏览沙箱文件。系统信息和文件浏览使用宿主机与沙箱内的 `python3` 标准库。使用本机运行时时，管理员可读取服务账号可访问的本机文件。

## 构建 Linux 发行包

构建时需要 Node.js 和 pnpm。Gradle 会从 `inspector/` 构建 Inspector 前端，并将静态资源打进应用 JAR。运行发行包时无需单独启动前端。

按部署机器的架构选择 `-Ptarget`。每个发行包包含启动脚本、应用 JAR 和运行时依赖，Skiko 和 [SQLite 扩展](docs/history-query.md#原生扩展构建)只打包目标架构的版本。

```bash
./gradlew distTar -Ptarget=linux-x64
./gradlew distTar -Ptarget=linux-arm64
```

将 `build/distributions/` 下文件名带对应平台的 TAR 包解压到装有 Java 21 的 Linux 机器上，在解压后的应用目录中放好 `config.yaml`，运行 `./bin/edelweiss`。需要 ZIP 包时用 `distZip`，需要展开的目录时用 `installDist`，后者输出到 `build/install/edelweiss-<平台>/`。

不传 `-Ptarget` 时默认使用本机平台。本地运行和测试时省略这个参数，避免加载其他架构的原生库。
