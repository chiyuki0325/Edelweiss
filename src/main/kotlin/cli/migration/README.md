# 旧库离线迁移

将 `next` 分支的数据库快照离线转换为当前 Session 架构的独立新库，通过 Gradle 任务 `migrateV13` 运行。整体按「只读 `ATTACH` 旧快照 → 前置检查 → 重放归档与索引 → 复制业务表 → 重建 Session 与压缩切点 → 重开校验 → 原子发布」七步顺序执行。

## 前置检查

迁移器只接受不带 `-wal` 的独立 SQLite 快照，且目标文件尚不存在。执行前检查：

- 旧库版本与 `PRAGMA integrity_check` 正常。
- 所有运行、模型请求、Step 和后台任务均已结束，`agent_progress` 的读写位置一致，`onebot_inbox` 为空。
- 所有聊天时间线、信件、运行时事件和后台任务完成事件都已被对应 agent 观察。

任意一项不满足时立即失败退出，不改动源快照，也不会发布目标文件。

## 迁移内容

- **聊天归档与索引**（`MigrateV13.kt` / `LegacyChat.kt`）：按 `chat_events.id` 顺序重放事件并保留原始 `payload` 与用户资料；同时按旧 `chat_timeline.seq` 重建 `chat_messages.id`，保证历史记录中形如 `m123` 的消息短 ID 仍指向原消息。
- **业务表与游标**：复制聊天配置、运行/错误/请求记录、媒体描述、Instant View 图片引用、后台任务、信件和运行时事件，并按旧顺序生成 `background_task_completions` 与各来源的 `observation_cursors`。
- **Session 与压缩切点**（`LegacySession.kt`）：按旧逻辑序号归并聊天投影、Step 输出、信件、后台任务完成和运行时事件，按顺序写入 `session_entries` 并恢复最近的压缩记录。旧 Chat Completions 的推理项会被舍弃。

## 发布前校验

迁移写入临时目录后，迁移器会重新调用 `openDatabase` 打开新库，逐个 agent 验证有效历史条数，并执行 `PRAGMA integrity_check`、`PRAGMA foreign_key_check` 与 `PRAGMA wal_checkpoint(TRUNCATE)`，全部通过后才移动到目标路径。使用方式见[从 `next` 分支升级](../../../../../docs/upgrade-from-next-branch.md)。
