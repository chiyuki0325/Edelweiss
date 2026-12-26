# Telegram Adapter

## 设计边界

Node 端通过 grammY 接入 Bot API，通过 Teleproto 接入 MTProto。它负责登录、实体解析、双入口去重和平台调用。Kotlin 应用持有与 Node 之间的 JS Bridge 连接。Telegram 模块通过这条连接传递事件和 RPC。Kotlin 将入站事件转换为统一的 `ChatEvent`，交给对应会话。

会话提交投影、更新内存并释放历史锁后，只将新增的外部普通消息投到自己的队列。模型取快照时从同一份内存时间线读取聊天记录。详见[聊天时间线与已读回执](chat-timeline.md)。

WS升级请求只校验`Authorization: Bearer <key>`，不维护协议版本、握手协议、能力协商或跨版本兼容。两端一起维护、一起升级。一个Node实例接一个Kotlin客户端；第二个连接返回409，不抢占现有连接。

`TelegramClient`管理 Telegram 模块的启停和事件处理，多个chat共用一个Client。每个`TelegramAdapter`绑定一个chat，实现公共`Adapter`接口。`EdelweissApp`根据配置创建启用平台的Client与各chat的Adapter，并由`ChatSessionRegistry`管理各chat的`ChatSession`。`ChatSession` 在主 agent 的历史锁内更新 `ChatTimeline`，启动时从 SQLite 恢复。

## 运行

Node.js要求22或以上，Kotlin使用项目现有JDK21。

从旧版升级时，桥接目录已从 `telegram-bridge/` 改为 `js-bridge/`。将原有的 `.env` 和 `session.txt` 迁到新目录，使用自定义 session 路径时核对 `TELEGRAM_SESSION_FILE`。同步更新服务的工作目录和部署脚本中的路径。下方复制 `.env.example` 的命令仅用于首次配置。

```sh
cd js-bridge
pnpm install --frozen-lockfile
cp .env.example .env
```

只运行 JS Bridge 时，在 `.env` 设置 `JS_BRIDGE_KEY` 后即可运行 `pnpm start`。接入 Telegram 时还需配置 Bot 和 UserBot，并完成下方的登录步骤。

公共连接配置兼容旧的 `TELEGRAM_BRIDGE_KEY`、`TELEGRAM_BRIDGE_HOST`、`TELEGRAM_BRIDGE_PORT`。同一项同时设置时优先使用 `JS_BRIDGE_*`。Kotlin 侧原有的 `telegram` 连接配置在启用 Telegram 且未设置 `jsBridge` 时仍然生效。升级时需要同步更新两端程序。

`.env` 各项含义如下。

- `TELEGRAM_BOT_TOKEN`：Bot token，仅留在Node。
- `TELEGRAM_API_ID`、`TELEGRAM_API_HASH`：UserBot凭据，仅留在Node。
- `JS_BRIDGE_KEY`：自行生成的随机key，两端一致。
- `TELEGRAM_CHAT_IDS`：允许接入的Telegram原始chat ID，逗号分隔，不能为空。未列出的聊天既不推送也不能通过RPC访问。
- `TELEGRAM_SESSION_FILE`：session文件位置，默认当前目录`session.txt`。
- `JS_BRIDGE_HOST`、`JS_BRIDGE_PORT`：默认`127.0.0.1:13002`。

`.env`由Node读取，已有环境变量优先。不要提交`.env`或session文件。更改session位置时，也要自行确保它位于版本控制之外。

```sh
pnpm login
pnpm start
```

登录命令会提示手机号、验证码和2FA密码，当前密码输入可见，勿在录屏或共享终端中操作。登录结果写入session文件，不打印session值。正常服务不进行交互登录。

Kotlin的`config.yaml`增加：

```yaml
jsBridge:
  wsUrl: "ws://127.0.0.1:13002/"
  key: "${JS_BRIDGE_KEY}"
  requestTimeoutSec: 60
chats:
  "telegram:-1001234567890": {}
```

Kotlin进程需要单独设置`JS_BRIDGE_KEY`环境变量；它不会读取Node的`.env`。

```sh
./gradlew run
```

配置 `jsBridge` 后，应用会建立共享连接。只有 `chats` 中引用 Telegram 时，应用才会启动 TelegramClient，对应原始 chat ID 也需要列入 Node 的 `TELEGRAM_CHAT_IDS`。`EdelweissApp`显式控制启停顺序：启动时先启动`ChatSessionRegistry`（恢复历史并准备好会话队列），再启动各平台Client建立连接；关闭时先停止平台Client，再排空各会话消费队列并释放资源。Node进程独立启动和管理，不由Kotlin自动拉起。TelegramClient 在每次连接成功后调用 Telegram 模块的 `start`，此时 Node 才读取 Telegram 凭据、连接 UserBot 并开始 Bot 长轮询。调用 `stop` 或断开连接时，Node 停止二者。Telegram 启动失败时，其他模块仍可使用共享连接。

跨机器运行时，在Node前配置支持WebSocket和HTTP上传的TLS反向代理，Kotlin使用`wss://`，附件上传使用同一地址对应的`https://`。代理的上传大小和超时配置也会影响文件发送。不要直接把明文WS、HTTP和key暴露到公网。

## 数据流与语义

- 对外chat ID采用现有`telegram:-100...`形式；Node DTO使用Telegram原始ID，所有ID为字符串。
- Node按聊天顺序处理入站消息，不同聊天互不阻塞。
- 新消息按`chatId + messageId`去重，保留最近10000条消息的有界内存索引。Bot迟到时补充索引中的文件ID，供下载使用。
- 首个到达的入口立即发布消息。UserBot 后到并补全链接预览时，桥接端补发一条带预览的 `edit` 事件。网页仍在生成预览时，桥接端会回查原消息。
- Bot发送成功后，由Node发布带`isMyself`、`isSelfSent`的消息事件，再返回RPC结果。UserBot看到自身Bot的消息时不再次发布。调用方不要根据RPC结果再次写入消息事件。
- `isMyself`指Bot身份，不是用于旁观的UserBot账号。
- Kotlin在WS接收入口记录`receivedAt`，消息原始时间或编辑时间转换为`occurredAt`。转换和媒体处理完成后，由会话在同一个事务里保存事件和投影。每个新增条目单独领号。
- `EdelweissApp` 按 `chatId` 从 `ChatSessionRegistry` 找到会话，调用 `ChatSession.accept()`。会话启动时通过 `ChatEventRepository.loadHistory()` 读取投影，按当前屏蔽名单脱敏后恢复聊天时间线。
- 每个会话从调度队列 `schedulingQueue` 中按顺序取出 `ChatNode.Message`，处理命令和触发条件。编辑、撤回、反应、服务事件、屏蔽占位、已判重的投递和自身消息都跳过队列。队列默认容量为 256，可通过聊天配置的 `eventQueueCapacity` 调整。队列满可能丢失通知，历史仍然可见。
- `TelegramClient` 将 typing 信号经回调交给对应的 `ChatSession.onTyping()`。输入状态只影响防抖，跳过事件表和调度队列。
- 机器人运行期间，会话在第一个 step 之后若循环还会继续，就通过 `TypingAdapter.sendTyping` 每 5 秒续一次 `typing`；`send_message` 开始执行时暂停发送，带 `still_working` 结束时恢复，运行结束或会话关闭时停止。Telegram 服务端一次 typing 驻留 5 秒，桥接端只负责转发 `sendTyping`，无需高频调用。桥接端不把机器人自己的 typing 更新转发为入站 typing 信号，避免聊天防抖把机器人自己当成对方仍在输入。
- Bot私聊与UserBot私聊不是同一个对话，即使对方用户ID相同也不能合并。因此UserBot只接入群和频道，历史和按ID查询也只支持群和频道。Bot私聊可以独立收发。

### 富文本与附件

Telegram DTO携带文本和entities，Kotlin转换为现有的`ChatContent`树，使用UTF-16偏移处理嵌套样式、链接、提及和自定义emoji。未知entity保留原文。

Bot API 和 UserBot 收到的 Rich Message 在桥接端转换为 Markdown，行内和块级公式保留 LaTeX 源码。合并单元格的表格以 HTML 表达行列关系。内嵌媒体进入附件列表，正文通过 `AttachmentRef(index)` 保留媒体的位置，图注紧随媒体。

附件保留类型、尺寸、时长、文件名、MIME、贴纸包标识与标题及剧透标记。桥接端会复用贴纸标题缓存，把普通贴纸的 `set_name` 解析成显示标题随附件下发（解析失败回退 `set_name`）；Custom Emoji 继续走自身的标题查询。普通消息按聊天和消息 ID 回取附件。富消息中多个媒体共用同一条消息 ID，因此 `fileRef` 还保存 `mediaKey` 来区分它们。

照片的键为 `photo:<photoId>`，视频、音频和文件等使用 `document:<documentId>`。UserBot 直接读取媒体对象 ID，Bot API 入口从 `file_unique_id` 提取对应 ID。无法解析时使用 `bot:<file_unique_id>`，仅能通过 Bot 侧缓存的下载凭据回取。

发送附件通过同一端口的HTTP multipart接口上传。Kotlin从附件来源按需读取文件流，Node将上传内容写入临时文件，再交给grammY上传；请求成功或失败后清理临时文件。两端无需共享文件系统，不设置统一的文件大小上限，平台自身的媒体限制仍然适用。

出站正文使用 Markdown。Telegram 适配器根据解析结果选择发送方式。表格、标题、分隔线、行内公式 `$…$` 和块级公式 `$$…$$` 会触发富消息。单独的列表沿用普通消息排版，随富消息发送时使用原生列表。

一次`sendMessage`可同时提交正文、回复目标和多个附件，正文作为第一个附件的caption。多附件目前按顺序发送，不支持媒体组；中途失败可能已有部分发送成功，不能自动重试整个请求。

读取附件时显式调用`Adapter.downloadMedia`。远端下载使用WS JSON中的base64，公共接口返回内存中的`ByteArray`，不写入本地文件。桥接端优先用缓存中的Bot文件ID，否则通过UserBot重新获取消息并下载。缓存不持久化；Bot私聊附件在索引丢失后可能无法读取。

OneBot原始事件先写入`onebot_inbox`，再按chat转换；保存统一事件与移除原始事件在同一事务中提交。每个chat严格按接收顺序处理队头，转换保留原有90秒重试预算，耗尽后保留原始事件，60秒后再试一次；两次都失败就降级转换入库（成员名查不到只留QQ号、合并转发写内容不可用、媒体不归档），降级也失败则丢弃并记日志。队头因此一定会前进，同一个chat内入库顺序等于接收顺序。重启会继续处理收件箱，转换结果写入失败不会移除已保存的原始事件。

### 编辑、删除、反应

- 处理Bot和UserBot编辑，过滤已缓存的相同内容。没有编辑时间的MTProto更新只用于补全缺失的链接预览。
- 接收能明确定位频道／超级群的UserBot删除。没有明确chat ID的删除记录诊断并跳过，不猜测聊天。
- Bot和UserBot的服务消息都转换为现有加入、退出、改名、改头像、置顶等`ChatServiceAction`，其余服务动作丢弃。
- 普通emoji的实名反应更新按用户旧／新集合生成增减事件。`Reaction.count`在此Adapter中表示增量：添加`+1`、撤销`-1`，不是总量。
- 所有反应事件经过500ms防抖：同一聊天、消息、emoji、发送者在窗口内的添加和撤销互相抵消，都不发布。
- 频道匿名反应通过`message_reaction_count`收到计数更新，Node用UserBot分页拉取反应者名单，与上一份快照做差集后按同样的增减事件发布。快照只存在Node内存，没有上一份快照时只记录不出事件，名单拉取失败时跳过本次更新。
- `edit_message` 以当前聊天的 `message_id` 和完整 Markdown `text` 替换自己发过的正文或媒体说明。桥接端从缓存或 UserBot 核对原消息的作者，根据原消息类型调用 `editMessageText` 或 `editMessageCaption`。编辑结果进入现有的编辑事件流。内容未变化时工具返回 `unchanged: true`。
- `getAvailableReactions`通过UserBot查询全局及群／频道当前允许的普通emoji reaction，供`react_message`在发送前校验；自定义和付费reaction不暴露。
- 反应更新需要Bot具备管理员权限。
- 普通typing、录音、录像状态从UserBot推送。Kotlin在防抖等待期间调用`startTypingPoll`，结束后调用`stopTypingPoll`；Node用UserBot按pts轮询频道差集补上推送未到的typing，轮询期间保持账号在线，全部停止后恢复离线。基础群没有pts差集，只做在线心跳和已读标记。Kotlin客户端断开时Node停止全部轮询。

## WS接口

请求：

```json
{"type":"request","id":"request-id","module":"telegram","method":"sendMessage","params":{"chatId":"-100123","text":"你好"}}
```

成功：

```json
{"type":"response","id":"request-id","result":{}}
```

失败：

```json
{"type":"response","id":"request-id","error":{"code":"CHAT_NOT_ALLOWED","message":"Chat is not configured"}}
```

事件：

```json
{"type":"event","module":"telegram","name":"message","data":{}}
```

| 方法 | 用途 |
| --- | --- |
| `start` | 启动 Telegram，等待 UserBot 和 Bot 就绪 |
| `stop` | 停止 Telegram |
| `getMe` | 查询Bot身份 |
| `getChat` | 查询聊天名称 |
| `sendMessage` | 文本发送；可选回复目标和显式HTML |
| `sendRichMessage` | 发送富消息 HTML，可选回复目标 |
| `sendReaction` | 设置普通emoji反应；空字符串表示移除 |
| `getAvailableReactions` | 查询群／频道当前允许的普通emoji reaction |
| `sendTyping` | Bot发送typing状态 |
| `startTypingPoll` | 开始主动轮询该聊天的typing；仅群／频道 |
| `stopTypingPoll` | 停止主动轮询该聊天的typing |
| `getHistory` | 最多100条；可用`beforeMessageId`分页 |
| `getMessages` | 按最多100个消息ID查询 |
| `downloadMedia` | 按聊天和消息 ID 下载媒体，富消息另传 `mediaKey` 指定媒体 |
| `getInstantView` | 取指定 URL 的 Instant View 页面与图片引用 |
| `downloadInstantViewPhoto` | 按页面 URL 和照片 ID 重新取 Instant View 并下载照片 |

查询不会自动写入事件仓库，也不会触发实时消息Flow。Kotlin的`getHistory`按消息ID从旧到新返回。

### HTTP附件发送

`POST /media`沿用`Authorization: Bearer <key>`鉴权。请求为`multipart/form-data`：

- `params`：JSON对象，包含`chatId`、`mediaType`，以及可选的`fileName`、`caption`、`replyToMessageId`。
- `file`：原始文件流。`fileName`独立传递，上传文件名不会被用作Node本地路径。

媒体类型为`photo`、`document`、`video`、`video_note`、`audio`、`voice`、`animation`。chat仍须在Node白名单中。成功返回`{"result": TelegramMessage}`，失败返回`{"error":{"code":"...","message":"..."}}`。发送产生的事件仍经WS发布。

RPC和HTTP发送没有自动重试。发送超时、取消或断线，都可能意味着Telegram已经执行但响应没回来，不能把它们当作“肯定没发出去”。Kotlin超时不会撤销已经到达Node的操作。Bot API失败保留错误码与描述；其他异常不会把原始错误对象、请求或凭据返回。

## 可靠性范围

- Kotlin断线后每3秒重新连接，所有在途RPC立即失败，不跨连接重发。
- WS心跳检测失效连接。Telegram 启动失败或 Bot 长轮询异常停止后，Kotlin 每 3 秒重试启动 Telegram。
- **没有离线消息队列、ACK、持久化游标或断线自动补拉。**Node没有客户端时停止Bot长轮询并断开UserBot。尚未确认的Bot更新留在Telegram服务端，客户端重连后恢复拉取；服务端只保留有限时间（约24小时），超时或Bot不可见的消息仍会缺失。UserBot离线期间没有服务端待投递队列，重连不会补发，也不会自动按chat调用`getHistory`。
- 需要历史恢复时显式调用`getHistory`。它无法还原期间的所有编辑、删除和反应变化。
- Node的去重索引和反应快照不跨进程重启保存，不承诺exactly-once。
- Kotlin 的 Telegram 事件队列溢出、持久化或事件转换失败时，记录错误并重启 Telegram 模块。重启期间可能丢失事件。`TelegramClient.isConnected` 表示 Telegram 模块就绪状态，`ChatSessionRegistry.isRunning` 表示会话注册表的运行状态。
- 不支持自动切换为UserBot身份发送。Bot对目标消息的可操作性与UserBot可见性分别处理。

## 后续再做

需要旧版完整功能时，沿当前边界补充媒体组。图片描述、动画抽帧、Driver调度不应放进Node桥接。

参考：

- 旧版`src/telegram/message/`、`manager.ts`、`userbot.ts`、`bot.ts`、`driver-hooks.ts`。
- [Telegram Bot API](https://core.telegram.org/bots/api)
- [Ktor客户端WebSocket](https://ktor.io/docs/client-websockets.html)
