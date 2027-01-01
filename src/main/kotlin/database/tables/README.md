# 表结构

声明Exposed表、主键和索引，供仓库使用。

## 数据约定

- `session_entries` 按自增主键保存每个 agent 的原生 Item、应用 Item 和压缩记录。`type` 区分记录种类，`item_type` 保存 payload 顶层的字符串 `type`，压缩记录留空。
- `session_exports` 按 agent 和分片起始 ID 保存上次成功导出的进度和 SHA-256 校验值。
- `chat_observations` 按 agent 和聊天保存已观察到的事件 ID、已介绍的用户资料和最近一次观察时的压缩记录 ID。
- `chat_messages` 保存平台消息身份、原始事件、当前正文事件和撤回事件的指针及回声标志。
- `agent_messages` 保存信件，`runtime_events` 保存运行时事件。
- `observation_cursors` 按 agent 和来源保存信件、运行时事件及后台任务完成事件各自的观察进度。
- `background_tasks` 保存后台任务的启动时间、运行状态和终态摘要。
- `background_task_completions` 在任务结算时追加，记录自增 ID、任务引用和完成时间。
- `chat_events` 按本地记录 ID 保存原始事件，同一消息可有多条事件。
- `chats` 按聊天保存离线开关、当前群名。`chat_users` 以自增主键为成员编号，聊天 ID 和平台用户 ID 的组合唯一，含可选 `tag` 与 `role`。
- `onebot_inbox`：尚未完成转换的原始事件。保存接收时间、下次重试时间、失败次数和最近异常类名，成功交接后删除。
- `media_descriptions`：媒体转文字描述永久表。`id`按类型带前缀（`img_`、`sticker_`、`animation_`、`emoji_`），保存`alt_text`、可选`sticker_set_name`和`updated_at_ns`。
- `agent_runs`：每次运行的唤醒原因、开始和结束时间、结束原因及未捕获的异常。通过 `run_id` 关联模型请求。
- `agent_errors`：运行期间的 Hook、工具及压缩异常。
- `model_requests`：每次模型请求一行，记录模型、所属聊天、Agent、状态、开始和结束时间、token 用量及错误。没有收到用量时对应列留空；缓存命中率按明确上报缓存读取量的请求计算。
- `telegram_instantview_images`：Telegram Instant View 图片引用。`id` 是模型看到的 `image_id`；`(page_url, photo_id)` 唯一，重复抓同一页复用同一行；`media_id` 是首次下载后原文件在 `MediaCache` 的 sha256，缓存过期后仍可按页面与照片重新下载。
