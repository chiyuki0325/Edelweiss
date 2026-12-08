# 全局媒体缓存

按媒体内容存取原文件，供入站识图、`ask_for_image` 和 `read_image` 共用。

## 键与存储

`MediaId` 是 `img_` 加媒体内容 SHA-256 的十六进制。它不包含平台、chat 或消息信息，同一份字节在 `media_cache` 表里只存一行。入站流程把下载到的字节写入缓存，再把 id 写进 `ChatAttachment.imageId` 随事件一起持久化；之后任何拿到这个 id 的地方都能取回原文件。

`MediaCache` 是 Spring 单例，不保存对话状态。`put` 计算 hash 并写库，`get` 按 id 读取并刷新 `last_accessed_at_ms`，`cleanup` 按这个时间删除长期未使用的条目；应用启动时由 `SmartLifecycle` 自动执行一次清理。TTL 来自全局 `mediaCache.ttlDays` 配置，跨 chat 一致。

## 边界

- 缓存的是原始字节，不是缩略图；需要低分辨率时由视觉模型按需缩放。
- 缓存本身只是通用的字节存取，哪些附件写入由入站流程决定。
- 缓存 miss 不代表消息不可用：入站已有内存字节时仍能完成本次描述，只是之后无法再按 id 取回。
- 平台引用仍可能过期，尤其 OneBot；缓存是重新取回媒体的稳定来源。
