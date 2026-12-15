# 媒体缓存、描述持久化与 Custom Emoji 重构设计草案

> 本文档记录用户已确认的媒体缓存 / 描述分离与 Custom Emoji 复用设计，以及当前工作树的半成品状态，供下一轮会话直接接手落地。

---

## 一、已确认的核心设计

### 1. 两张表彻底分离职责

`MediaCache`（原始媒体字节缓存，带 TTL）与 `MediaDescriptions` + `ImageDescriber`/`AnimationDescriber`（转文字描述生成与永久缓存）完全解耦，互不依赖。

```text
InboundMediaEnricher（入站协调）
  ├── 存原文件 ──▶ MediaCache ──▶ media_cache（有 TTL，只管 bytes）
  └── 查/生成描述 ──▶ ImageDescriber / AnimationDescriber
                          └──▶ media_descriptions（永久，不随 TTL 清理）
```

#### 表 1：`media_cache`（源文件缓存，有 TTL）
- 主键列名直接叫 **`sha256`**（存纯 64 位十六进制 SHA-256，不再带 `img_` 前缀）
- 列：`sha256` (PK)、`mime_type` (nullable)、`bytes`、`last_accessed_at_ms` (indexed)
- **不存 `alt_text`**，按全局 `mediaCache.ttlDays` 定期清理
- `MediaId`（及 `ChatAttachment.imageId`）直接存纯 `sha256`
- 本地开发库 `data/edelweiss.db` 直接删除重建即可，不做旧列名迁移
- Custom Emoji 体积小且无原图追问需求，不写入 `media_cache`

#### 表 2：`media_descriptions`（永久描述表，不随 TTL 过期）
- 列：`id` (PK)、`alt_text`、`sticker_set_name` (nullable)、`updated_at_ms`
- 主键 `id` 按媒体类型分前缀：
  - `img_<sha256>`：普通静图（`PHOTO`）；同一 id 下 `low` / `high` 各占一行，互不覆盖，见 [multi-turn-image-reading.md](multi-turn-image-reading.md)
  - `sticker_<sha256>`：静态贴纸（`STICKER`）
  - `animation_<sha256>`：动图 / 视频 / 动态贴纸（`ANIMATION` / `VIDEO` / `VIDEO_NOTE` / `.tgs` / `.webm` / GIF）
  - `emoji_<customEmojiId>`：Telegram Custom Emoji（无需下载文件即可先查表命中，省掉 `getCustomEmojiStickers` + `downloadFile`；未命中再下载并走描述后写入）

### 2. Describer 与贴纸链路高度复用（不单独建 `CustomEmojiDescriber`）
- `ImageDescriber` 与 `AnimationDescriber` **彻底移除对 `MediaCache` 的依赖**（构造参数只留 `AgentRegistry`、`PromptRenderer`、`MediaDescriptionRepository`、以及 `FrameExtractor`）
- 静态图 / 静态贴纸 / 静态 Custom Emoji 统一走 `ImageDescriber`
- 动图 / 视频 / 动态贴纸 / 动态 Custom Emoji（`.tgs` / `.webm` / GIF）统一走 `AnimationDescriber`
- 给贴纸（`TelegramAttachment` / `ChatAttachment`）同步补上 `fallbackEmoji`（Bot API `sticker.emoji` + GramJS `DocumentAttributeSticker.alt`），与 Custom Emoji 共用相同的元数据入口（`stickerSetName`、`fallbackEmoji`）
- `ImageDescriber` / `AnimationDescriber` 内部根据调用方传入的 `cacheKey` 做 `media_descriptions` 持久化缓存 + 内存并发去重（`inflight`）
- 附带收益：`ImageToTextDemo` / `AnimationToTextDemo` 也不再依赖 `MediaCacheConfiguration`

### 3. 提示词共 6 份（全放 `src/main/resources/prompts/`）
1. `image-to-text-system.peb.md`：普通静图（代码按 `detail == 'high' / 'low'` 切换详略）
2. `animation-to-text-system.peb.md`：普通动图 / 视频（非贴纸、非 emoji）
3. `static-sticker-to-text-system.peb.md`：静态贴纸（带可选 `stickerSetName`、`fallbackEmoji`）
4. `animated-sticker-to-text-system.peb.md`：动态贴纸（带 `frameCount`、`duration`、`frameTimestamps`、可选 `stickerSetName`、`fallbackEmoji`）
5. `static-emoji-to-text-system.peb.md`：静态 Custom Emoji（30 字内简短行内描述，带可选 `stickerSetName`、`fallbackEmoji`）
6. `animated-emoji-to-text-system.peb.md`：动态 Custom Emoji（30 字内简短行内描述，带 `frameCount`、`frameTimestamps`、可选 `stickerSetName`、`fallbackEmoji`）

### 4. 配置项
- `ChatConfig.customEmojiToText: CustomEmojiToTextConfig? = null`（已加在 `AppConfigModel.kt`、`LlmConfiguration.kt` 启动校验、`config.example.yaml`）
- 规则与其他媒体配置一致：配置对象存在即启用，不配置时回退渲染消息自带的 fallback 普通 emoji

### 5. `telegram-bridge` 侧（已完成）
- `telegram-bridge/src/index.ts` 已新增 `getCustomEmojiStickers`（含贴纸包标题 `setTitle` 内存缓存）与 `downloadFile` 两个 RPC
- `telegram-bridge/src/types.ts` 与 `telegram-bridge/src/mapping.ts` 已为贴纸附件补上 `fallbackEmoji`

---

## 二、当前工作树状态（暂停点）

在设计收敛途中暂停，当前工作树存在**尚未完成的中间修改**，下一轮接手时需按上述方案一次收口：

- **已可直接保留的改动**：
  - `telegram-bridge/src/index.ts`、`types.ts`、`mapping.ts`（需再跑一次 `cd telegram-bridge && npm run typecheck`）
  - `src/main/kotlin/config/AppConfigModel.kt`（`CustomEmojiToTextConfig`）
  - `src/main/kotlin/llm/LlmConfiguration.kt`（`customEmojiToText.model` 启动校验）
  - `src/main/kotlin/adapter/models/ChatAttachment.kt`（`fallbackEmoji`）
  - `src/main/kotlin/adapter/telegram/TelegramModels.kt`（`TelegramAttachment.fallbackEmoji`、`TelegramCustomEmojiSticker`）
  - `src/main/kotlin/adapter/telegram/TelegramEventMapper.kt`（透传 `fallbackEmoji`）
  - `config.example.yaml`（`customEmojiToText` 示例，需微调注释去掉对旧表的引用）
- **需要回退 / 重写的中间改动**：
  - `MediaCacheTable.kt` / `MediaCacheRepository.kt` / `MediaCache.kt`：去掉之前试探加上的 `altText` 列和方法，主键列名从 `id` 改为 `sha256`，`MediaId` 存纯 64 位十六进制 `sha256`（不带 `img_` 前缀）
  - `DatabaseConfiguration.kt`：去掉 `PRAGMA table_info(media_cache)` 兼容代码，改为注册新的 `MediaDescriptionsTable` 与 `MediaDescriptionRepository`
  - `InboundMediaEnricher.kt` / `AdapterConfiguration.kt` / `TelegramClient.kt`：之前引用了已删除的 `CustomEmojiDescriber` / `CustomEmojiSource`，需重写为直接复用 `ImageDescriber` / `AnimationDescriber` + `MediaDescriptionRepository`（当前处于不可编译状态）
  - 临时测试文件 `src/test/kotlin/ink/chyk/edelweiss/media/CustomEmojiPipelineVerifyTest.kt`：引用了已删除类，需按新设计重写验证后删除
  - 本地旧库 `data/edelweiss.db`（及 demo 库）：用户已确认可直接删除重建

---

## 三、下一轮实施清单

1. 删除本地旧 `data/*.db` 开发库
2. 整理 `MediaCacheTable`（主键 `sha256`、无 `alt_text`）、`MediaCacheRepository`、`MediaCache`（纯 `sha256`）及 `media/README.md`
3. 新建 `MediaDescriptionsTable` + `MediaDescriptionRepository` 并接入 `DatabaseConfiguration`
4. 新增 4 份提示词模板（`static-sticker` / `animated-sticker` / `static-emoji` / `animated-emoji`），与现有 `image` / `animation` 组成 6 份
5. 改造 `ImageDescriber` / `AnimationDescriber`（移除 `MediaCache` 依赖，接入 `MediaDescriptionRepository` 缓存 + 并发去重，支持场景枚举选择对应提示词模板与 `stickerSetName`/`fallbackEmoji`），并同步更新 `MediaConfiguration`、`ImageToTextDemo`、`AnimationToTextDemo`
6. 重写 `InboundMediaEnricher`、`AdapterConfiguration`、`TelegramClient`，统一附件与 Custom Emoji 的描述与缓存协调
7. 跑 `cd telegram-bridge && npm run typecheck`、完整 Gradle 验证测试（静图/贴纸/动图/TGS Custom Emoji、两张表隔离与命中、`low`/`high` 分行、Spring 全量装配）后清理临时测试文件
