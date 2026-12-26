# 表结构

声明Exposed表、主键和索引，供仓库使用。

## 数据约定

- `clock`：全局逻辑时钟，只有 `id = 1` 一行，`last_seq` 记录已经发放的最大序号。
- `chat_events` 按本地记录 ID 保存原始事件，同一消息可有多条事件。
- `chat_timeline` 以 `seq` 为主键，保存结构化投影：常用查询列（`kind`、`message_id`、`sender_*`、`reply_to_message_id`、时间列）提取为实体列，其余字段作为 JSON 差集存入 `ext`，另附可空的派生检索正文 `text`。索引覆盖按序号、消息 ID、发送者、发生时间以及非空回复目标查询。
- `chat_timeline_fts`：`chat_timeline.text` 的 FTS5 虚拟表，rowid 对应 `seq`，把每个 Unicode 码点转成 36 进制 ASCII token，`chat_key` 把群 ID 编成单个 token，用 `ascii` 分词器且不保存原文；由 `ChatEventRepository` 在写 `chat_timeline` 的同一事务里维护。
- `chats` 按聊天保存离线开关、稳定群名和最新群名。`chat_users` 以聊天 ID 和用户 ID 联合定位成员，含可选 `tag` 与 `role`。
- `agent_progress` 按 agent 保存已读和已处理位置，`agent_compactions` 保存摘要与 `cutoff_seq`。
- `onebot_inbox`：尚未完成转换的原始事件。保存接收时间、下次重试时间、失败次数和最近异常类名，成功交接后删除。
- `agent_steps`：agent step journal。`id`是自增记录ID；`seq`是快照预先占好的时间线序号；`status`为`PENDING`、`COMPLETED`或`ABORTED`；`entries`保存assistant和toolResult的JSON，`text`保存assistant普通文本的派生拼接。`ext` 保存可选的步骤扩展 JSON，无记录时为 SQL `NULL`。`(agent_id, seq)`索引支持按序号加载。
- `background_tasks`：后台任务记录。`completed_seq`在任务进入终态时与终态更新一起写入，`(agent_id, completed_seq)`索引支持完成时间线读取；运行中的任务该列为空。
- `media_descriptions`：媒体转文字描述永久表。`id`按类型带前缀（`img_`、`sticker_`、`animation_`、`emoji_`），保存`alt_text`、可选`sticker_set_name`和`updated_at_ns`。
- `agent_runs`：每次运行的唤醒原因、开始和结束时间、结束原因及未捕获的异常。通过 `run_id` 关联模型请求。
- `agent_errors`：运行期间的 Hook、工具及压缩异常。
- `model_requests`：每次模型请求一行，记录模型、所属聊天、Agent、状态、开始和结束时间、token 用量及错误。没有收到用量时对应列留空；缓存命中率按明确上报缓存读取量的请求计算。
- `telegram_instantview_images`：Telegram Instant View 图片引用。`id` 是模型看到的 `image_id`；`(page_url, photo_id)` 唯一，重复抓同一页复用同一行；`media_id` 是首次下载后原文件在 `MediaCache` 的 sha256，缓存过期后仍可按页面与照片重新下载。

时间列中的`*_ns`使用有符号64位Unix时间戳纳秒，只用于展示、查询和审计。`seq`列决定时间线顺序，由`clock`表统一发放。`payload`是统一事件载荷JSON，`ext`是`ColumnMapping`提取实体列后的JSON差集，`raw`是OneBot原始事件JSON。

表初始化由 [openDatabase](../Database.kt) 负责，各表的读写入口见[仓库归属](../README.md#仓库归属)。
