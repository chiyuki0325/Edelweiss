# Telegram Adapter

## 设计边界

```text
Telegram Bot API ←→ grammY ─┐
                           ├─ Node Telegram Bridge ←WS/HTTP→ Kotlin TelegramClient
Telegram MTProto ←→ GramJS ┘                                  ↓
                                                   ChatEventRepository
                                                             ↓
                                                        events Flow
                                                             ↓
                                         ChatEventDispatcher → ChatSession
```

Node统一维护Telegram客户端、登录会话、实体解析、双入口去重和平台调用。Kotlin主动连接Node，负责Telegram DTO到`ChatEvent`的转换、持久化和业务消费。

WS升级请求只校验`Authorization: Bearer <key>`，不维护协议版本、握手协议、能力协商或跨版本兼容。两端一起维护、一起升级。一个Node实例接一个Kotlin客户端；第二个连接返回409，不抢占现有连接。

`TelegramClient`管理平台连接和事件处理，多个chat共用一个Client。每个`TelegramAdapter`绑定一个chat，实现公共`Adapter`接口。`EdelweissApp`根据配置创建启用平台的Client与各chat的Adapter，并由`ChatSessionRegistry`管理各chat的`ChatSession`。`ChatSession`持有该聊天最新的`IntermediateContext`，启动时从SQLite恢复，运行时由`ChatSessionRegistry`顺序投递事件更新。

## 运行

Node.js要求22或以上，Kotlin使用项目现有JDK21。

```sh
cd telegram-bridge
pnpm install --frozen-lockfile
cp .env.example .env
```

编辑`.env`：

- `TELEGRAM_BOT_TOKEN`：Bot token，仅留在Node。
- `TELEGRAM_API_ID`、`TELEGRAM_API_HASH`：UserBot凭据，仅留在Node。
- `TELEGRAM_BRIDGE_KEY`：自行生成的随机key，两端一致。
- `TELEGRAM_CHAT_IDS`：允许接入的Telegram原始chat ID，逗号分隔，不能为空。未列出的聊天既不推送也不能通过RPC访问。
- `TELEGRAM_SESSION_FILE`：session文件位置，默认当前目录`session.txt`。
- `TELEGRAM_BRIDGE_HOST`、`TELEGRAM_BRIDGE_PORT`：默认`127.0.0.1:13002`。

`.env`由Node读取，已有环境变量优先。不要提交`.env`或session文件。更改session位置时，也要自行确保它位于版本控制之外。

```sh
pnpm login
pnpm start
```

登录命令会提示手机号、验证码和2FA密码，当前密码输入可见，勿在录屏或共享终端中操作。登录结果写入session文件，不打印session值。正常服务不进行交互登录。

Kotlin的`config.yaml`增加：

```yaml
telegram:
  wsUrl: "ws://127.0.0.1:13002/"
  key: "${TELEGRAM_BRIDGE_KEY}"
  requestTimeoutSec: 60
chats:
  "telegram:-1001234567890": {}
```

Kotlin进程需要单独设置`TELEGRAM_BRIDGE_KEY`环境变量；它不会读取Node的`.env`。

```sh
./gradlew run
```

只有`chats`中引用Telegram时才会启动TelegramClient，此时必须提供`telegram`配置；对应原始chat ID也需要列入Node的`TELEGRAM_CHAT_IDS`。`EdelweissApp`显式控制启停顺序：启动时先启动`ChatSessionRegistry`（恢复历史并订阅事件流），再启动各平台Client建立连接；关闭时先停止平台Client，再排空各会话消费队列并释放资源。Node进程独立启动和管理，不由Kotlin自动拉起。Node在客户端连接后才连接UserBot并开始Bot长轮询，客户端断开后停止二者。

跨机器运行时，在Node前配置支持WebSocket和HTTP上传的TLS反向代理，Kotlin使用`wss://`，附件上传使用同一地址对应的`https://`。代理的上传大小和超时配置也会影响文件发送。不要直接把明文WS、HTTP和key暴露到公网。

## 数据流与语义

- 对外chat ID采用现有`telegram:-100...`形式；Node DTO使用Telegram原始ID，所有ID为字符串。
- Node按聊天顺序处理入站消息，不同聊天互不阻塞。
- 新消息按`chatId + messageId`去重，保留最近10000条消息的有界内存索引。Bot迟到时补充索引中的文件ID，供下载使用。
- 首个到达的入口决定已发布消息的内容，不人为等待另一路。迟到的链接预览等元数据不回写已持久化的事件；`getMessages`可以重新查询完整的UserBot视图。
- Bot发送成功后，由Node发布带`isMyself`、`isSelfSent`的消息事件，再返回RPC结果。UserBot看到自身Bot的消息时不再次发布。调用方不要根据RPC结果再次写入消息事件。
- `isMyself`指Bot身份，不是用于旁观的UserBot账号。
- Kotlin在WS接收入口记录`receivedAt`，消息原始时间或编辑时间转换为`occurredAt`。转换（包括异步媒体处理）完成后先持久化，在 `INSERT INTO chat_events` 的同一事务里从全局时钟领取时间线序号，再发布带该序号的`events`；订阅者应利用`isMyself/isSelfSent`避免自我触发。
- `events`是实时Flow，不是历史回放接口。历史从事件仓库读取。
- 分发器按chat顺序更新会话，不同chat独立处理。队列默认容量为256，可通过chat配置的`eventQueueCapacity`调整。队列满或更新失败时，事件仍保存在数据库，下次启动会重放；运行期间不会自动补投。
- typing是实时临时信号，经`typing` Flow提供，不写事件表。
- 机器人运行期间，会话在第一个 step 之后若循环还会继续，就通过 `TypingAdapter.sendTyping` 每 5 秒续一次 `typing`；`send_message` 开始执行时暂停发送，带 `still_working` 结束时恢复，运行结束或会话关闭时停止。Telegram 服务端一次 typing 驻留 5 秒，桥接端只负责转发 `sendTyping`，无需高频调用。桥接端不把机器人自己的 typing 更新转发为入站 typing 信号，避免聊天防抖把机器人自己当成对方仍在输入。
- Bot私聊与UserBot私聊不是同一个对话，即使对方用户ID相同也不能合并。因此UserBot只接入群和频道，历史和按ID查询也只支持群和频道。Bot私聊可以独立收发。

### 富文本与附件

Telegram DTO携带文本和entities，Kotlin转换为现有的`ChatContent`树，使用UTF-16偏移处理嵌套样式、链接、提及和自定义emoji。未知entity保留原文。

附件保留类型、尺寸、时长、文件名、MIME、贴纸包标识与标题及剧透标记。桥接端会复用贴纸标题缓存，把普通贴纸的 `set_name` 解析成显示标题随附件下发（解析失败回退 `set_name`）；Custom Emoji 继续走自身的标题查询。`fileRef`是`{"chatId": …, "messageId": …}`，通过Adapter按消息回取，不存带token的下载URL或Node本地路径。

发送附件通过同一端口的HTTP multipart接口上传。Kotlin从附件来源按需读取文件流，Node将上传内容写入临时文件，再交给grammY上传；请求成功或失败后清理临时文件。两端无需共享文件系统，不设置统一的文件大小上限，平台自身的媒体限制仍然适用。

一次`sendMessage`可同时提交正文、回复目标和多个附件，正文作为第一个附件的caption。多附件目前按顺序发送，不支持媒体组；中途失败可能已有部分发送成功，不能自动重试整个请求。

读取附件时显式调用`Adapter.downloadMedia`。远端下载使用WS JSON中的base64，公共接口返回内存中的`ByteArray`，不写入本地文件。桥接端优先用缓存中的Bot文件ID，否则通过UserBot重新获取消息并下载。缓存不持久化；Bot私聊附件在索引丢失后可能无法读取。

OneBot原始事件先写入`onebot_inbox`，再按chat转换；保存统一事件与移除原始事件在同一事务中提交。每个chat严格按接收顺序处理队头，转换保留原有90秒重试预算，耗尽后保留原始事件，60秒后再试一次；两次都失败就降级转换入库（成员名查不到只留QQ号、合并转发写内容不可用、媒体不归档），降级也失败则丢弃并记日志。队头因此一定会前进，同一个chat内入库顺序等于接收顺序。重启会继续处理收件箱，转换结果写入失败不会移除已保存的原始事件。

### 编辑、删除、反应

- 处理Bot和UserBot编辑，过滤无编辑时间的MTProto元数据更新和已缓存的相同内容。
- 接收能明确定位频道／超级群的UserBot删除。没有明确chat ID的删除记录诊断并跳过，不猜测聊天。
- Bot和UserBot的服务消息都转换为现有加入、退出、改名、改头像、置顶等`ChatServiceAction`，其余服务动作丢弃。
- 普通emoji的实名反应更新按用户旧／新集合生成增减事件。`Reaction.count`在此Adapter中表示增量：添加`+1`、撤销`-1`，不是总量。
- 所有反应事件经过500ms防抖：同一聊天、消息、emoji、发送者在窗口内的添加和撤销互相抵消，都不发布。
- 频道匿名反应通过`message_reaction_count`收到计数更新，Node用UserBot分页拉取反应者名单，与上一份快照做差集后按同样的增减事件发布。快照只存在Node内存，没有上一份快照时只记录不出事件，名单拉取失败时跳过本次更新。
- `getAvailableReactions`通过UserBot查询全局及群／频道当前允许的普通emoji reaction，供`react_message`在发送前校验；自定义和付费reaction不暴露。
- 反应更新需要Bot具备管理员权限。
- 普通typing、录音、录像状态从UserBot推送。Kotlin在防抖等待期间调用`startTypingPoll`，结束后调用`stopTypingPoll`；Node用UserBot按pts轮询频道差集补上推送未到的typing，轮询期间保持账号在线，全部停止后恢复离线。基础群没有pts差集，只做在线心跳和已读标记。Kotlin客户端断开时Node停止全部轮询。

## WS接口

请求：

```json
{"type":"request","id":"request-id","method":"sendMessage","params":{"chatId":"-100123","text":"你好"}}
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
{"type":"event","name":"message","data":{}}
```

| 方法 | 用途 |
| --- | --- |
| `getMe` | 查询Bot身份 |
| `getChat` | 查询聊天名称 |
| `sendMessage` | 文本发送；可选回复目标和显式HTML |
| `sendReaction` | 设置普通emoji反应；空字符串表示移除 |
| `getAvailableReactions` | 查询群／频道当前允许的普通emoji reaction |
| `sendTyping` | Bot发送typing状态 |
| `startTypingPoll` | 开始主动轮询该聊天的typing；仅群／频道 |
| `stopTypingPoll` | 停止主动轮询该聊天的typing |
| `getHistory` | 最多100条；可用`beforeMessageId`分页 |
| `getMessages` | 按最多100个消息ID查询 |
| `downloadMedia` | 按chat ID和消息ID下载媒体 |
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
- WS心跳检测失效连接。Kotlin事件队列积压时断开。
- **没有离线消息队列、ACK、持久化游标或断线自动补拉。**Node没有客户端时停止Bot长轮询并断开UserBot。尚未确认的Bot更新留在Telegram服务端，客户端重连后恢复拉取；服务端只保留有限时间（约24小时），超时或Bot不可见的消息仍会缺失。UserBot离线期间没有服务端待投递队列，重连不会补发，也不会自动按chat调用`getHistory`。
- 需要历史恢复时显式调用`getHistory`。它无法还原期间的所有编辑、删除和反应变化。
- Node的去重索引和反应快照不跨进程重启保存，不承诺exactly-once。
- Kotlin持久化或事件转换失败时停止TelegramClient接收任务并记录错误，不静默跳过继续消费。`TelegramClient.isConnected`表示WS状态，`ChatEventDispatcher.isRunning`表示分发器已启动，不表示平台在线。
- 不支持自动切换为UserBot身份发送。Bot对目标消息的可操作性与UserBot可见性分别处理。

## 后续再做

需要旧版完整功能时，沿当前边界补充媒体组。图片描述、动画抽帧、Driver调度不应放进Node桥接。

当前按要求使用`telegram`（GramJS）；安装时该npm包已标记弃用。未自动迁移到其他实现，后续替换应单独评估。

参考：

- 旧版`src/telegram/message/`、`manager.ts`、`userbot.ts`、`bot.ts`、`driver-hooks.ts`。
- [Telegram Bot API](https://core.telegram.org/bots/api)
- [Ktor客户端WebSocket](https://ktor.io/docs/client-websockets.html)
