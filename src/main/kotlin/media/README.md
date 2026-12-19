# 媒体缓存与文字描述

本包负责媒体的原文件缓存与视觉转文字。

## 为什么在入站阶段转文字

直接把聊天记录里的图片塞进主对话上下文会导致请求体巨大，而且很多模型有最大图片数限制。因此 Edelweiss 采用「主模型只收文本描述 + 需要原文件时用 `download_attachment` 取回工作区」的设计：图片、贴纸、动图和自定义表情在入站阶段先转成文字进入聊天上下文，原文件单独缓存起来供后续按需回查。

## 为什么把原文件和描述拆开存储

原文件缓存（`MediaCache` -> 本地缓存目录）与文字描述持久化（`MediaDescriber` -> `media_descriptions` 表）彻底解耦，互不依赖，由 `InboundMediaProcessor` 在入站阶段分别协调：

- `MediaCache` 按内容哈希落盘原始媒体字节，按全局 `mediaCache.ttlDays` 定期删除过期文件，控制磁盘占用，同时不拖大 SQLite 主库；
- `media_descriptions` 永久保存转文字结果，不随原文件 TTL 过期，避免同一张图、贴纸或表情过期后重复调用视觉模型。

## 原文件缓存（`MediaCache`）

平台下载引用可能过期（尤其 OneBot），`MediaCache` 是 `download_attachment` 取回原文件时优先查的来源；缓存里已经没有这份字节时，工具再按平台引用回平台现取。

- `MediaId` 直接存储媒体字节的 64 位小写十六进制 SHA-256，跨 chat 共享，按前两位分桶存为 `<mediaCache.dir>/<sha256前2位>/<sha256>`，同一份字节只存一个文件。入站归档时把 `sha256` 写进 `ChatAttachment.mediaId` 随事件持久化；`mediaId` 是永久的，文件按 TTL 清理，有 `mediaId` 不等于字节还在。
- 缓存里只存原始字节，送往视觉模型前再按像素预算按需缩放，保留原图清晰度供后续精读。
- `MediaCache` 以文件 `mtime` 记录最近访问时间：`put` 计算 SHA-256 原子落盘（已存在时只刷新 `mtime`），`get` 读取字节并刷新 `mtime`，`cleanup` 扫描分桶目录删除长期未访问的文件；应用启动时由 `EdelweissApp.start()` 自动执行一次清理。
- Custom Emoji 体积小且没有原图追问需求，不写入 `MediaCache`。

## 视觉转文字与描述持久化（`MediaDescriber`）

`MediaDescriber` 统一承接普通静图、普通动图、静态/动态贴纸与静态/动态 Custom Emoji，共用同一套 `media_descriptions` 持久化缓存，视觉模型统一经 `VisionAgentRunner` 按稳定 agent id 跑：普通静图跑完留着会话供追问，其余跑完即摘。视频附件不转文字，模型要原文件时用 `download_attachment` 取回。

- `describeImage`：经 `ImagePreprocessor` 缩放并铺白底转 PNG 后识图，服务普通静图、静态贴纸与静态 Custom Emoji。
- `describeAnimation`：经 `FrameExtractor` 按实际播放时间抽帧，拼成一张图交给视觉模型描述，服务普通动图、动态贴纸与动态 Custom Emoji（`.tgs` / `.webm` / GIF）。`.tgs` 走 Skottie 离屏渲染，不需要 `ffmpeg`，因此 `FrameExtractor` 把 `ffmpeg`/`ffprobe` 可用性校验推迟到首次抽取视频/GIF 帧时执行。
- `read` / `ask`：`read_image` / `ask_about_image` 背后的多轮读图策略，与一次性识图共用描述缓存。

`media_descriptions` 的主键按媒体类型加前缀：

- `img_<sha256>`：普通静图。`low` 与 `high` 各占一行，互不覆盖，见 `docs/multi-turn-image-reading.md`。
- `sticker_<sha256>`：静态贴纸。
- `animation_<sha256>`：动图与动态贴纸。
- `emoji_<customEmojiId>`：Telegram Custom Emoji。按消息里自带的 `customEmojiId` 建键，入站时无需下载文件即可先批量查表，命中后直接省掉 `getCustomEmojiStickers` 和 `downloadFile`；未命中再拉取并生成描述。

## 边界

- 哪些附件写入 `MediaCache`、采用哪个 `cacheKey` 和场景，由 `InboundMediaProcessor` 协调决定。
- 归档失败不阻断入站：事件照常入库，附件没有 `mediaId`；入站当下没拿到字节的附件也不会有文字描述，之后要原文件时由 `download_attachment` 按平台引用现取。
