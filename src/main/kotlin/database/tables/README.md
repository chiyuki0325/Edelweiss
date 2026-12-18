# 表结构

声明Exposed表、主键和索引，供仓库使用。

## 数据约定

- `clock`：全局逻辑时钟，只有 `id = 1` 一行，`last_seq` 记录已经发放的最大序号。
- `chat_events`：追加式统一事件历史。`id`为本地记录ID；`seq`为进入时间线的序号，在插入事务里领取；`message_id`为平台消息ID，同一消息可以对应多条事件，因此`(chat_id, message_id)`索引不唯一。服务通知的消息ID为空。另有`(chat_id, seq)`索引支持chat历史读取和游标过滤。
- `chat_modes`：每个 chat 一行的运行模式。`chat_id`为主键，`offline`记录离线开关。
- `onebot_inbox`：尚未完成转换的原始事件。保存接收时间、下次重试时间、失败次数和最近异常类名，成功交接后删除。
- `agent_steps`：agent step journal。`id`是自增记录ID；`seq`是快照预先占好的时间线序号；`status`为`PENDING`、`COMPLETED`或`ABORTED`；`entries`保存assistant和toolResult的JSON。`(agent_id, seq)`索引支持按序号加载。
- `background_tasks`：后台任务记录。`completed_seq`在任务进入终态时与终态更新一起写入，`(agent_id, completed_seq)`索引支持完成时间线读取；运行中的任务该列为空。
- `media_cache`：全局媒体原文件缓存。`sha256`是内容 64 位十六进制 SHA-256；`bytes`保存原始媒体；`last_accessed_at_ms`索引支持按时间清理。
- `media_descriptions`：媒体转文字描述永久表。`id`按类型带前缀（`img_`、`sticker_`、`animation_`、`emoji_`），保存`alt_text`、可选`sticker_set_name`和`updated_at_ms`。
- `model_usage_hourly`：按 `(chat_id, hour_start_ms, model_key)` 聚合的模型用量小时桶。`input_tokens` 含缓存读写的总输入；`cache_read_tokens`、`cache_measured_input_tokens` 和 `cache_measured_calls` 只累计提供方明确上报了缓存字段的调用，缓存率由读取方计算。
- `telegram_instantview_images`：Telegram Instant View 图片引用。`id` 是模型看到的 `image_id`；`(page_url, photo_id)` 唯一，重复抓同一页复用同一行；`media_id` 是首次下载后原文件在 `media_cache` 的 sha256，缓存过期后仍可按页面与照片重新下载。

时间列中的`*_ms`使用Unix时间戳毫秒，只用于展示和审计。`seq`列决定时间线顺序，由`clock`表统一发放。`payload`是统一事件载荷JSON，`raw`是OneBot原始事件JSON。

这里声明数据形状，事务边界由[仓库](../repos/README.md)负责；表初始化位于父包的`Database.kt`（`openDatabase`）。
