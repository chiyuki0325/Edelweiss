### 从 `next` 分支升级

当前分支使用 Session 架构和新的数据库表结构，启动时只接受空库或新版库，不会在线自动迁移 `next` 分支的旧库。原 `clearContext` Gradle 任务已移除。

#### 1. 核对并清理配置（严格校验）

`config.yaml` 采用严格校验，保留任何已移除的字段都会导致启动失败。升级前请逐项检查：

- **仅支持 Responses API**：`models.<key>.apiFormat` 不再支持 `CHAT_COMPLETIONS` 与 `ANTHROPIC_MESSAGES`；省略 `apiFormat` 时默认走 Responses API（请求 `apiBaseUrl` 下的 `/responses`）。请同步核对各模型端点和 `extraBody`。
- **删除已移除的键**（包括 `profiles` 和 `entries`）：
  - `models.*`：`useDeveloperRole`、`localForceMaxRetries`
  - `chats.*`：`interruptInFlight`、`projectionEnabled`、`trimStaleSteps`
  - `chats.*.humanLikeness`：`rejectQueshi`、`rejectConcession`、`rejectRigidContrast`（若仍需类似提醒，改用 [UserScripts](customizing-edelweiss.md#用-javascript-给近期发言提供软反馈)）
- **新增可选配置**：
  - `models.<key>.effectiveContextWindowPercent`：启用压缩时主请求与摘要请求共用的安全输入窗口比例（1–100，默认 `80`）。
  - `chats.<id>.runtime.sessions`：`export_history` 导出历史的工作区目录，默认 `./sessions`。
- **工作区依赖**：确保 agent 的工作区（本机或容器）有 `python3` 可执行文件，供 `export_history` 校验和发布分片。

#### 2. 离线迁移旧库快照

先停机并保留原库。在源码目录制作独立快照并执行迁移，路径以实际部署为准：

```sh
sqlite3 ./data/edelweiss.db ".backup './data/old-snapshot.db'"
./gradlew migrateV13 --args="./data/old-snapshot.db ./data/session.db"
```

迁移器只读打开独立快照（不接受带 `-wal` 的活跃库），目标文件必须尚未存在。它要求旧库的运行、请求和工具已经结束，信件、聊天、运行时事件和后台完成事件均已观察，且 `onebot_inbox` 为空。若检查失败，按报错核对原库的待处理工作，保留原始记录。

迁移会舍弃旧 Chat Completions 的推理内容和 opaque 字段，按旧顺序生成会话条目并恢复压缩切点。迁移器重新打开新库验证历史并通过完整性检查后才发布目标文件。确认成功后，将部署配置中的 `database.path` 指向新库；若运行目录不同，请使用绝对路径。