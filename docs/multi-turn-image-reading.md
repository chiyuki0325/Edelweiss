# 读图工具与多轮读图

> 本文记录 Edelweiss Next 中多轮读图的动机、架构取舍、工具契约与会话生命周期。关于附件归档与取回字节的底层细节，见 [download-attachment.md](download-attachment.md)；关于通用 `Agent` / `AgentRegistry` 与未配置压缩 agent 的摘除机制，见 [context-and-compaction.md](context-and-compaction.md)。

## 为什么需要多轮读图

### 纯文本主模型与视觉通路

直接把聊天记录里的图片塞进主对话上下文，会迅速拉爆请求体体积），还会撞上许多模型的最大图片数限制。并且，当时主流的 DeepSeek V4 模型没有多模态。因此 Edelweiss 从一开始就采取**「主模型只收文字 + 原文件单独缓存」**的设计：

- 图片、贴纸、动图在入站阶段先由视觉模型转成文字描述，随消息进入主上下文；
- 原始字节单独存入 `media_cache`（按内容 `sha256` 索引、按 TTL 清理），描述单独存入 `media_descriptions`（永久保存）；
- `download_attachment` 可以把原文件捞回工作区，但纯文本主模型手里拿了文件依然看不见。

这就必须有一条「把图片交给视觉模型、拿回文字」的工具通路。

### 为什么不是单次读图，而是多轮追问

最初的实现里，图片只能在入站时读一次，或者单次重新描述一次。

> （某群友）: 我很期待你能有时间实现我对小冰猫的一个愿望：多轮读取图片的功能。现在应该只能读一次，而不能追问。如果能追问的话，就能看清图片里的更多细节了。

这位群友认为，带上多轮追问之后，**视觉模型即使是 3B 的 Qwen，也能通过主模型的多次针对性追问很好地捞到图片里的细节**——实际运行效果也确实如此。

原因很简单：入站时生成的简要描述（`low`）只能覆盖画面主干，不可能把截图里的每一行报错、表格里的每一个数字都提前抄完。如果允许主模型围绕同一张图发起多轮追问，视觉模型侧保留着这张图和前面几轮的问答历史，主模型就可以像「和一位盯着原图的人对话」一样层层聚焦细节，而不必每轮都让视觉模型从头看一遍整张图、重新抄一遍文字。

### 架构基点：与媒体存储和通用 Agent 的一体设计

多轮读图不是外挂在框架上的独立子系统；Edelweiss Next 在设计媒体存储、通用 `Agent` 与附件坐标时就把它作为核心场景一并考虑，因此整套能力自然落在三个既有底座上：

1. **原图与描述解耦落盘**：原图字节按内容 `sha256` 存在 `media_cache`（带 TTL），文字描述按 `sha256` 永久存在 `media_descriptions`，既避免重复识图，也随时能为追问找回原图。
2. **通用可淘汰 `Agent`**：媒体识图本身就运行在普通 `Agent` 上，`AgentRegistry` 自带 `evictable = true` 的 LRU 淘汰与 `ContextBudgetHook` 的超窗摘除。以「原图 + 初次描述」作为初始种子，就能直接组成纯内存的多轮读图会话，无需额外维护独立的对话表。
3. **统一坐标体系**：聊天上下文里的 `<image>` 标签自带 `file-id="messageId:index"`（与 `download_attachment` 一致），`web_fetch` 的 Instant View 结果自带 `image-id`，工作区里的图片自带 `path`。两个读图工具统一接收 `file_id` / `image_id` / `path` 三选一，既不增加模型的认知负担，也避免在上下文里暴露 68 字符的 `sha256` 哈希。

### 唯一的视觉入口：`VisionAgentRunner`

所有跑视觉模型的地方——入站的静图、贴纸、Custom Emoji、动图，以及 `read_image` / `ask_about_image`——都走 `VisionAgentRunner` 这一个入口：调用方给出按内容派生的稳定 agent id，跑完决定留不留会话。

- **留会话**：普通静图的入站描述与首次 `read_image` 留着会话，后续追问接着原图和前面的问答继续。
- **跑完即扔**：贴纸、Custom Emoji、动图没有追问需求，跑完就从注册表摘掉。

会话 id 形如 `media:${chatId}:${cacheKey}`（`cacheKey` 即描述表里的键，如 `img_<sha256>`）。id 里带 `chatId` 是必须的：不做跨 chat 去重，两个群同时发同一张图会各跑一条会话，id 不带 `chatId` 就会在 `AgentRegistry` 里撞成同一条。

两个读图工具背后的策略（清晰度继承、必须先读过、种子怎么拼）是 `MediaDescriber` 的 `read` / `ask`，与入站识图同在一个类里，共用同一套描述缓存读写。

---

## 整体架构与身份归一

![身份归一、存储与按 chat 隔离的多轮读图会话](images/multi-turn-image-architecture.svg)

### 图片会话身份：`(chatId, sha256)`

- **同一张图的身份是字节 `sha256` 加 `chatId`**（在 `AgentRegistry` 中对应 `media:${chatId}:img_${sha256}`）。
- **入口归一**：在同一个 chat 内，从聊天附件 `file_id` 读和从工作区 `path` 读，只要落到相同字节（相同 `sha256`），就是**同一张图、同一条会话**。
  - `file_id`（`messageId:index`）指向不可变的历史消息附件：查 `chat_events` 拿到 `ChatAttachment`，有 `mediaId` 就直接知道 `sha256`；需要原图字节时优先查 `media_cache`，过期未命中再按 `fileRef` 回平台下载。
  - `image_id` 指向 `web_fetch` 抓到的 Instant View 图片：`telegram_instantview_images` 保存 `(page_url, photo_id)` 引用，第一次读图时经桥接端重新取 Instant View 并下载，写入 `media_cache`；之后与其他图片一样按 `sha256` 复用描述和会话。
  - `path` 指向可变的工作区文件：通过 `WorkspaceRuntime.readFile(path)` 读出字节并计算 `sha256`。这样既解决了工作区文件被覆盖重写后串到旧图的问题，也让 `out.png` / `./out.png` 等不同写法自然归一。
- **跨 chat 隔离**：不同 chat 里发了同一张图，虽然共享底层的 `media_cache` 与 `media_descriptions`，但在 `AgentRegistry` 里是**两条完全独立的会话**，避免把 A 群追问里的私密语境串到 B 群。
- **单图单会话**：同一个 chat 里的同一张图**只有一条读图会话**，不再区分 `low` 会话和 `high` 会话。

### 描述持久化：`low` 与 `high` 分行保存

`media_descriptions` 仍保持全局跨 chat 按 `sha256` 共享、永久保存：

- **`low` 描述行（`img_<sha256>`）**：供入站自动描述与 `read_image(detail="low")` 读写，用于聊天上下文里的简明展示。
- **`high` 描述行（单独一行持久化）**：`read_image(detail="high")` 产生的详尽精读描述同样永久落盘，但**单独占一行，绝不覆盖入站渲染用的 `low` 描述**。

---

## 一次具体例子的完整流转

假设群友在群里发了一张终端报错截图（`file-id="1024:0"`，内容 `sha256 = a1b2…`），主模型先问报错、发现太糊后升级精读、再继续追问，最后在很久以后（会话已被淘汰或超限）又问了一次：

![多轮读图完整流转示例](images/multi-turn-image-flow.svg)

1. **入站（①）**：`InboundMediaProcessor` 归档截图字节进 `media_cache`，按 `media:<chatId>:img_a1b2…` 创建 `evictable = true` 的读图 Agent 跑 `detail=low` 描述，**跑完后保留在 `AgentRegistry` 中待命**（由 LRU 自然管理淘汰，主模型随时可以直接追问），同时将描述写入 `media_descriptions` 的 `low` 行，并在事件里记下 `altText` 与 `mediaId`。聊天上下文渲染出 `<image file-id="1024:0">一张终端截图…</image>`。入站命中全局描述缓存时不跑模型，也就不建会话。
2. **初次追问（②）**：主模型调用 `ask_about_image(file_id="1024:0", question="第一行报错是啥")`。因为这张图已经有入站 `altText`，算作「已 read 过」；系统直接命中 `AgentRegistry` 里存活的 `media:<chatId>:a1b2…`（若入站命中过全局缓存未建会话、或中途已被淘汰，则按「原图 + 入站描述」重建），追加本轮 `question` 后调用视觉模型，返回 `{ answer, detail: "low", history_reset: false }`。
3. **单向升级精读（③）**：主模型发现字太小看不清，调用 `read_image(file_id="1024:0", detail="high")`。该会话**单向升级为 `high`**——移除旧的 `low` Agent，以 `ImageDetail.HIGH` 重建会话并跑精读，把详尽结果写入 `high` 持久化行（不覆盖 `low` 行），返回 `{ description, detail: "high" }`。此后主模型再调用 `ask_about_image(file_id="1024:0", question="第 3 行文件名？")`，自动继承 `high`，无需也不接受 `detail` 参数。
4. **淘汰 / 重启 / 超窗退化（④）**：之后如果这条会话因为 LRU 淘汰、进程重启或 `ContextBudgetHook` 判定超窗而被摘除，下一轮 `ask_about_image` 会按「原图（保持 `high`）+ 初次描述 + 当前问题」重建一条干净会话再回答，并返回 `history_reset: true`。

---

## 工具定义

两个工具均只在 chat 配置了 `imageToText` 时装配；**`ask_about_image` 仅装配给主 agent，子 agent 不装配**。

### `read_image`

```text
name      read_image
file_id   string  三选一  "The file-id of an image attachment in the chat."
image_id  string  三选一  "The image-id of an Instant View image from a web_fetch result."
path      string  三选一  "Path to an image file in the workspace."
detail    string  可选    "low"（默认）| "high"
```

- **入参校验**：`file_id`、`image_id`、`path` 必须恰好给出一个；`file_id` 须满足 `messageId:index`；`image_id` 是正整数；`detail` 非空时只能为 `low` 或 `high`。
- **返回**：`{ description, detail }`。
  - **不返回 `cached` 字段**：缓存是否命中依赖会话是否还在内存里，同一份文件两轮之间的值会变化，对模型没有稳定意义。
- **单向升级规则**：
  - `low`：若该图已升级过 `high`，不降级，直接返回现有 `high` 描述与 `detail: "high"`；否则优先命中已有 `low` 描述，未命中时调视觉模型生成并写入 `media_descriptions` 的 `low` 行。
  - `high`：将当前 `(chatId, sha256)` 会话单向升级为 `high`（移除旧 `low` 会话，以 `high` 重建并精读），精读结果写入 `media_descriptions` 的 `high` 持久化行（不覆盖 `low` 行）。若持久化行或当前会话已有 `high` 描述，直接复用。
- **拿不到字节时如实报错**：`read_image` 需要原图才能读，所以 `media_cache` 已按 TTL 清掉字节、`fileRef` 又取不回时，只能报错；重读同一张图同样过不去，模型该换一张图或接受更粗的描述。
- **失败如实报错**：参数不合法、消息不存在或附件越界、拿不到字节、不是能解码的图片、视觉模型报错或返回空，均如实返回错误。

### `ask_about_image`

```text
name      ask_about_image
file_id   string  三选一  "The file-id of an image attachment in the chat."
image_id  string  三选一  "The image-id of an Instant View image from a web_fetch result."
path      string  三选一  "Path to an image file in the workspace."
question  string  必填    "A focused follow-up question about the image."
```

- **清晰度继承**：不带 `detail` 参数，清晰度完全继承该图在当前 chat 里的会话状态（未升级过为 `low`，经 `read_image(detail="high")` 升级后为 `high`）。
- **必须先 read 一次**：这张图存在任何描述才算 read 过——包括入站自动生成的 `altText`，以及 `read_image` 生成的 `low` 或 `high` 描述。对从未描述过的图片（例如工作区里刚生成、尚未调过 `read_image` 的新图）直接调用 `ask_about_image`，**如实报错**，不静默代跑一次读图。
- **返回**：`{ answer, detail, history_reset }`。
  - `history_reset` 为布尔值，**只回答「这一答有没有见过此前的追问」**，不向模型解释触发重置的内部原因（是 LRU 淘汰、进程重启还是上下文超限）。

### 并发与后台执行策略

- 两个工具均为 `ToolExecutionLane.PARALLEL`、`ToolRecoveryPolicy.RETRYABLE`、`backgroundable = true`。
- 不同图片可以并发处理；**同一条会话（同一个 agent id）内部串行**（`VisionAgentRunner` 按 id 加锁），同一张图同时收到多个追问或读图请求时按序执行，不会互相踩踏对话历史。
- 不做跨 chat 的并发去重：两个群同时发同一张图且都没命中缓存时各跑一次，描述行后写的覆盖先写的。

### 当前的已知取舍

读图会话和其他可淘汰 agent 共用 [AgentRegistry] 的 `maxEvictable`（默认 64）预算，长会话里图片多了会频繁淘汰，追问退回「重建 + `history_reset: true`」。给读图会话单独配额是后续的权衡项，暂不实现。

---

## 会话生命周期与长对话退化

### 纯内存可淘汰 Agent

每条多轮读图会话对应 `AgentRegistry` 中的一个普通 `Agent`：

- `agentId`：`media:${chatId}:img_${sha256}`；
- `evictable = true`：受 `AgentRegistry.maxEvictable` LRU 上限管理，长时间不用的图片会话自动淘汰，不常驻占用内存；
- `persistJournal = false`：使用 `TemporaryStepJournal`，追问轮次不落盘；
- `maxSteps = 1`、`tools = { emptyList() }`、无 `compaction`；
- 外部时间线为极薄的内存 `ExternalTimeline`：首条放入种子（`[User(描述指令 + Image(dataUrl, detail)), Assistant(初次描述)]`），每次 `ask_about_image` 追加一条 `User(question)`，模型的回答自动记入 `TemporaryStepJournal`。种子、追问和 step 共用该会话自己的 `InMemorySequencer`，不访问数据库；下一次追问时由 `AgentContext` 按序号归并成完整多轮对话。

### 为什么不压缩，而是直接退化重建

多轮读图的价值在于视觉模型直接对照原图并记得前面问过什么。如果把视觉追问历史压成文字摘要，摘要本身是对图片的二次转述，追问精度会比只给原图更差。因此图片会话**不做上下文压缩**，在以下情况统一退化为**「原图 + 初次描述 + 当前问题」**的干净新会话：

1. **会话被 LRU 淘汰或进程重启**：追问历史本就不持久化，这是有意的取舍；下一问按当前清晰度重新拼出干净种子继续回答，并将 `history_reset` 置为 `true`。
2. **上下文超过窗口**：由现有的 `ContextBudgetHook` 处理——每个 step 完成后优先以模型返回的真实 `usage.inputTokens` 加上刚落盘 step 的估算（提供商未返回 `inputTokens` 时退回快照估算）对照 `contextWindowTokens`；超窗即触发 `Overflow` 回调将读图 Agent 从 `AgentRegistry` 摘除。下一问发现 Agent 已不在注册表中，自动按干净种子重建并置 `history_reset` 为 `true`。

跑不出文字的会话（模型报错、被打断、超窗被摘除）同样不留在册，下一次调用按种子重建。
