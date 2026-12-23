# 附件机制与 download_attachment 工具设计

模型要拿到聊天里的附件原文件时，调用 `download_attachment` 把附件写到工作区。图片要「看」而不是「拿」时走 `read_image`，见 [multi-turn-image-reading.md](multi-turn-image-reading.md)。附件字节有两条时间线：入站当下把字节拿到手，事后按 file-id 取回。本文按这两条时间线记录每一步的字段结构，以及各平台为什么不一样。

## 一次完整流转

![入站归档与事后取回](images/download-attachment-sequence.svg)

上半段是入站当下：平台 client 按自己的归档范围下载附件字节并写进 `MediaCache`，再把带 `mediaId` 的事件入库；不归档的附件保留平台引用。下半段是模型事后调用 `download_attachment`：先按 `(chatId, messageId)` 从事件库取出附件记录，先按 `mediaId` 从缓存捞原始 blob，捞不回再按 `fileRef` 去平台现取。

## 术语

**FileId**

模型看到的附件标识，也是 `download_attachment` 的 `file_id` 入参。形态是 `messageId:index`，指向消息当前投影中下标为 `index` 的附件。它不带 chatId，只在当前会话的 chat 内有意义。

**messageId**

平台给的消息 ID，入库后作为我们事件库里定位消息的键。它跨 chat 可能重复，所以查询必须带 chatId。

**fileRef**

平台下载引用，随附件记录一起持久化。它是一个 `JsonObject`，平台适配器负责解析下载坐标。投影器只比较可选的 `mediaKey`，用它识别编辑前后保留的媒体。为 null 表示没有可用的平台引用。

**mediaId**

附件内容的 sha256，`MediaCache` 的键，入站归档时写入附件记录。事件里的 `mediaId` 是永久的，`media_cache` 里的字节按 TTL 清理，所以附件有 `mediaId` 不等于字节还在。

**归档**

入站当下下载附件字节、存进 `MediaCache`、并把 sha256 记到 `mediaId` 上的过程。QQ 的平台回退依赖 NapCat 进程内的状态，重启后多数类型没有路，所以要先拿到手，理由见「归档」一节。

归档本质上是临时的：字节按 TTL 清理，`fileRef` 才是长期的平台坐标，所以归档成功后不清 `fileRef`。

## 时间线一：入站

### 1. 平台事件转成 ChatAttachment

平台 Client 收到消息事件，把媒体段转成 `ChatAttachment`。和取回字节有关的字段：

| 字段 | 类型 | 含义 |
|---|---|---|
| `type` | `ChatAttachmentType` | 图片、贴纸、动图、视频、语音、文件 |
| `fileName`、`mimeType` | `String?` | 平台给的元数据 |
| `fileRef` | `JsonObject?` | 平台下载坐标；具体格式见下文。为 null 表示这个附件没有可用的平台引用 |
| `mediaId` | `String?` | 归档后填入，附件内容的 sha256 |

`fileRef` 由各平台的 mapper 构造：

```json
// Telegram，chatId 是不带 telegram: 前缀的原始值
{"chatId": "-100123", "messageId": "456", "fileSize": 12345}
// Telegram 富消息中的照片
{"chatId": "-100123", "messageId": "789", "mediaKey": "photo:123456", "fileSize": 12345}
// OneBot
{"file": "…", "url": "…", "messageId": "…", "fileSize": "…"}
```

Telegram 普通消息按聊天和消息 ID 回取。富消息中图片的位置可以变化，回取时还要匹配媒体本身的 ID。`fileSize` 是桥接端从 Bot API 的 `file_size` 或 Teleproto 的 `size` 带过来的，只用来判断入站要不要归档。OneBot 的四个字段各有用处：`file` 是 NapCat 进程内的句柄，`url` 是入站解析消息时当场签的地址，两者都留着，句柄在 NapCat 没重启时能让 QQ 内核重新下载，url 在没过期时能直接下；`messageId` 用来在句柄失效后重新解析这条消息，`fileSize` 用来在重新解析出来的段里认出这个附件，也用来判断入站要不要归档。所有类型共用这一个形状。

群里发的文件除了 `group_upload` notice，还会作为普通 message 事件到达，所以照样有 `messageId:index` 句柄。

`ChatAttachment` 因此不需要为每个平台加一列。代价是 `fileRef` 没有编译期结构，形状不对时到下载那一刻才报错。

### 2. 归档

模型经常要事后取回附件，Telegram 做得到，QQ 只能部分做到。

QQ 的平台回退全都压在 NapCat 进程内的两张表上。一张管消息：`message_id` 是 `md5(msgId|chatType|peerUid)` 前 4 字节的确定性哈希，但哈希反查（shortId → msgId + peer）存在内存里，5000 条上限、按插入顺序淘汰、重启即失，`get_msg` 查不到就直接报「消息不存在」，没有回退。另一张管文件句柄：`file` / `file_id` 要在内存里解出 (peer, msgId, elementId) 才能让 QQ 内核重新下载，这张表 5000 条、24 小时滑动过期、重启即失。消息段里的 `url` 是解析时当场签的：图片带 `rkey`（有效期由服务端给的 `ttl` 决定，`get_rkey` 的示例是 3600 秒），非 NT v2 图片是按 md5 拼的不带令牌的地址，语音、视频、文件按 fileUuid 现签，源码没写时效。原始 NT msgId 在普通消息事件里不外露，入站时存不下一个跨重启的消息坐标。

所以入站当下把字节拿到手是唯一不依赖 NapCat 进程内状态的办法，这就是「归档」：入站当下下载附件字节，按内容 sha256 存进本地缓存目录 `MediaCache`，并把 sha256 记到附件的 `mediaId` 上。事后先读本地缓存，捞不回再按 `fileRef` 回平台试那几条路。

`MediaCache` 的落盘结构：

- 文件路径：`<mediaCache.dir>/<sha256前2位>/<sha256>`，内容为原始字节；
- 最近访问时间：直接用文件 `mtime` 记录，命中时刷新，按 `mediaCache.ttlDays` 清理过期文件。

归档的规则：

- 归档由 `InboundMediaProcessor` 承担，与识图解耦：不依赖 chat 的识图配置，也不限图片和动图。`ChatAttachment.imageId` 改名 `mediaId`，因为归档范围不再只有图片。
- 归档范围由各平台 client 声明的 `archive` 谓词决定，因为「事后还取不取得到」是平台性质：
  - OneBot 归档全部类型：图片、贴纸、动图、语音、视频、文件，含群文件。群文件的平台回退同样依赖 NapCat 进程内的句柄，重启后没有路。入站只归档不超过 20M 的附件：归档要等 NapCat 把文件下到它自己的机器上再分块推回来，而入站是同步等着的，更大的留到模型要的时候按需取。拿不到大小的附件照常归档。归档整段回退最多等 5 分钟，超时按归档失败处理，不阻塞入站。
  - Telegram 归档图片系（`PHOTO` / `STICKER` / `ANIMATION`），同样不超过 20M，拿不到大小的照常归档；视频、语音和附件在服务端持久保存，事后按消息回取即可，入站不再下载一遍。
- 视频入站不抽帧描述：抽帧只服务动图和动态贴纸，视频要原文件时由 `download_attachment` 取回。
- 归档成功后不清 `fileRef`：归档本质上是临时的，字节按 TTL 清理，`fileRef` 是长期的平台坐标，缓存被清理后还要靠它回平台再取一次。
- 归档失败不阻塞入站：事件照常入库，附件没有 `mediaId`，`fileRef` 保留。归档影响的是将来的可取回性，不是模型现在读到的内容，不值得为它丢掉整条消息；保留引用是因为之后 `download_attachment` 还能拿它再试一次。

### 3. 入库与渲染

归档完成后事件入库，附件记录随 `ChatEventPayload` 一起存在 `chat_events.payload` 里。`ChatEventsTable` 已有 `chat_id` 列和 `(chat_id, message_id)` 复合索引。

`ChatRenderer` 只在 `mediaId != null || fileRef != null` 时渲染 `file-id="messageId:index"`，`index` 是该消息附件列表里的下标。两者都为空说明这个附件入站时既没归档成功、也没有可用的平台引用（比如 OneBot 只给了 `base64://`），模型看到附件存在但拿不到句柄，不会去下载一个注定失败的东西。

`fileRef` 本身不进上下文：它体积不可控（OneBot 的 `base64://…` 是整段），可能带凭据（带 `rkey` 的 URL），而且 OneBot 的引用本身不可靠。

## 时间线二：事后取回

### 1. 工具调用

```text
name      download_attachment
file_id   string  必填  "The file-id of an attachment in the chat."
path      string  必填  "Destination file path in the workspace."
```

校验：按最后一个 `:` 切分，`messageId` 非空，`index` 是不小于 0 的整数。

### 2. 解析

`ChatEventRepository.loadMessageAttachments(chatId, messageId)`：读取该消息最新投影的附件列表。工具按 `index` 取附件，消息已撤回、下标越界或该位置已清空时返回错误。

查询带 chatId，因为 `messageId` 跨 chat 可能重复。

解析只查我们自己的事件库，不向平台按 id 重取消息，原因见「归档」一节。平台回退里的「重解析消息」是取字节那一步的事，不影响这里。

### 3. 取字节

```text
ChatAttachment
├─ mediaId == null → 按 fileRef 去平台现取        入站时没归档（失败，或超过 20M）
└─ mediaId != null → MediaCache.get(mediaId)
     ├─ 命中 → 直接用
     └─ 未命中 → 字节已被 TTL 清理，按 fileRef 去平台现取
```

附件记录上有 `mediaId`，只说明这份内容当年归档过、sha256 是多少。`media_cache` 里的字节按 TTL 清理，事件里的 `mediaId` 是永久的，两者生命周期不一样。所以这里判断的是「用 `mediaId` 能不能捞回原始 blob」，不是「有没有 `mediaId`」。

两级不互斥：归档成功时 `fileRef` 仍在，所以缓存被 TTL 清理后照样能回平台再取一次。

对模型的报错只说这个附件取不到了，不区分是本地没归档、缓存已清理还是平台取不回，也不带平台的原始报错。试过哪条路线、原始报错是什么，只进日志。平台一侧的失败细节会引着模型去试探 NapCat 那台机器，而这件事没有路可绕。

清理是常态：`media_cache` 按 `mediaCache.ttlDays` 清理是存储策略，缓存被清理后能不能取回，取决于 `fileRef` 那几条路通不通。

缓存捞不回时按 `fileRef` 去平台现取：

- **Telegram**：取 `chatId` 和 `messageId` 调桥接端。桥接端先试 Bot fileId，再回退 userbot 按消息回取。富消息的两条路径都按 `mediaKey` 匹配，找不到目标就报错。
- **OneBot**，三步，按顺序试：
  1. **句柄**。用 `fileRef` 里的 `file` 调 `download_file_stream`；语音用 `download_file_record_stream` 并带 `out_format=mp3`，不在 Edelweiss 里解析 silk。流式 action（`download_file_stream` / `_record_stream` / `_image_stream`）的解析逻辑和 `get_file` 一样，只是把 NapCat 下到的文件按 base64 分块推回来。NapCat 和 Edelweiss 默认不在同一台机器，所以不走它返回的本机路径。传输层按 echo 收集分片：`data.type` 是 `stream` 时先攒着，是 `response` 时才结案，并核对分片总字节数。
  2. **重解析消息**。调 `get_msg(message_id)` 把消息捞回来重新解析，拿到新的句柄和 url，回到第 1 步。图片和文件按 `file` 认出是哪一段，语音和视频按段类型和 `file_size` 认，命中 0 段或多段都放弃这一步。句柄被挤掉或过期时它还能救；NapCat 重启后它和第 1 步一起断。
  3. **rkey 重签 / url 直下**。图片专用，不依赖 NapCat 的进程内状态，跨重启可用。带 rkey 的地址取 `appid` 和 `fileid`，调 `get_rkey` 换新 rkey 重拼；不带 rkey 的 md5 地址直接下。

  语音、视频、文件只有前两步。群文件不靠重新列群文件来找：文件夹有层级，列根目录找不到子目录里的文件，所以群文件在 NapCat 重启后只靠入站归档。

HTTP 下载逻辑抽成 `downloadUrl(url)`，各路线共用。失败的异常里不带 URL：媒体 URL 可能带凭据。

### 4. 写文件

`workspaceRuntime.writeFile(path, bytes)`，父目录由 `writeFile` 命令按需创建。

- 成功返回 `{"path":…,"size":…}`；失败用 `ToolOutcome.error`，只说这个附件取不到了。
- 位于 `ToolExecutionLane.PARALLEL`，同 step 内可与别的调用并发，同时在跑的数量受 `chat.tools.maxConcurrentCalls` 限制。
- 不设大小上限。旧花的 `writeFileSizeLimit` 是下完才检查，那时内存已经花了；真要限，限在 adapter 下载处。入站归档的体积上限另见「归档」一节。
- 允许前台超时后转后台：几 GB 的附件下载会超过 `chat.tools.backgroundThresholdSec`。转后台后这一轮 step 不等它写完，模型要等后台完成通知再发起依赖该文件的调用。按需下载不设总时限，超过前台窗口后一直跑到结束。
- 装配：`chatTools` 需要 `ChatEventRepository` 和 `MediaCache`，从 `ChatSessionRegistry` 往下传。`Adapter.downloadMedia` 是基类能力，所以无条件加入。

## 与旧花的差异

| 旧花 | 本设计 |
|---|---|
| file-id 三种形态：Telegram `messageId:index`、OneBot `ob:`+base64、`telegram://` Instant View 图片 | 统一 `messageId:index` |
| 平台引用是字符串，靠前缀约定和正则解析 | 平台引用是 `JsonObject`，结构由 adapter 定义 |
| 查库拿附件后直接向平台下载 | 先向 `MediaCache` 捞，捞不回再向平台现取 |
| OneBot 引用过期后彻底失败 | 入站归档；事后先读本地缓存，捞不回再按 `fileRef` 回平台 |
| `telegram://` Instant View 图片可下载 | `download_file` 不再提供；Instant View 图片改由 `web_fetch` 发 `image_id`，经 `read_image` / `ask_about_image` 读取 |
| 超 `writeFileSizeLimit` 拒绝 | 不设上限 |

## 事实来源

- QQ 侧事实来自 `NapCatQQ` 的源码，主要在 `packages/napcat-common/src/message-unique.ts`、`file-uuid.ts`，`packages/napcat-onebot/action/msg/GetMsg.ts`、`action/file/`、`action/stream/`、`api/msg.ts`、`api/group.ts`，以及 `packages/napcat-core/apis/file.ts`、`apis/msg.ts`、`packet/context/operationContext.ts`。
