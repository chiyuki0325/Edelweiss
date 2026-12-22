# QQ 官方 Bot 适配

通过 QQ 官方机器人 API v2 的 WebSocket 网关接入单聊和群聊。实现独立于 OneBot，不经过 NapCat，也不支持频道（guild）。

## 范围

只覆盖当前 API v2 的事件与消息协议：

- 单聊：`C2C_MESSAGE_CREATE`
- 群聊：`GROUP_AT_MESSAGE_CREATE`（只接收 @机器人 的消息）
- 群聊全量：`GROUP_MESSAGE_CREATE`（机器人在开放平台开启“接收所有消息”后，同一 intent 会推送全部群消息）

`GROUP_AT_MESSAGE_CREATE` 的 `content` 已经去掉了 @机器人 前缀。适配器会补一个指向机器人自己的 `Mention` 节点，让会话能把它识别为直接触发的消息。全量群消息里的 `<@openid>` 则按 `mentions` 数组还原成提及节点。

不支持频道（guild / channel）、频道私信和旧版机器人协议；当前也没有接入历史消息查询、反应、编辑、撤回、输入状态和主动消息的定时投递能力。

## 配置

```yaml
qqbot:
  appId: "${QQBOT_APP_ID}"
  appSecret: "${QQBOT_APP_SECRET}"
  apiBaseUrl: "https://api.bot.qq.com"
  requestTimeoutSec: 30

chats:
  "qqbot:group:GROUP_OPENID": {}
  "qqbot:c2c:USER_OPENID": {}
```

`qqbot:group:` 后是群 OpenID，`qqbot:c2c:` 后是用户 OpenID。两者都不是 QQ 号。只有 `chats` 里列出的会话会收到事件；Client 按 `chatId` 为每个会话维护独立的事件队列。

## 对象与职责

| 对象 | 职责 |
| --- | --- |
| `QQBotClient` | 持有平台连接、token 和 HTTP 客户端；管理每个 chat 的事件队列、被动回复额度和发送 |
| `QQBotGateway` | WebSocket 连接、IDENTIFY / RESUME、心跳、断线重连 |
| `QQBotApi` | access_token、消息、群信息、用户信息和富媒体上传 |
| `QQBotEventMapper` | 把平台事件转换为统一的 `ChatEvent` |
| `QQBotAdapter` | 绑定单个 chat 的 `Adapter` 实现 |

`QQBotAdapter` 只暴露基础收发和媒体下载；没有 `HistoryAdapter`、`ReactionAdapter`、`TypingAdapter` 或 `PlatformApiAdapter`。

## 鉴权与连接

`QQBotApi` 用 AppID 和 AppSecret 请求 `POST /app/getAppAccessToken`，缓存 `access_token` 和过期时间，并在到期前 60 秒刷新。所有 OpenAPI 调用带 `Authorization: QQBot <access_token>`。token 不会写日志或拼进错误信息。

网关只订阅 `GROUP_AND_C2C_EVENT`（`1 << 25`）。连接顺序是：

1. 用当前 token 请求 `GET /gateway` 取得 WSS 地址。
2. 建立 WebSocket，等待 `op=10` 的 HELLO，按 `heartbeat_interval` 发送 `op=1` 心跳。
3. 没有可用 session 时发送 `op=2` IDENTIFY；收到 READY 后保存 `session_id` 和最新 `s`。
4. 重连时如果 `session_id` 和 `s` 都在，发送 `op=6` RESUME；服务端返回 `op=9` 且 `d=false`、或关闭码为 4006 / 4007 时清空 session 并重新 IDENTIFY。
5. 心跳一个周期内没有收到 ACK 时主动断开，按 4009 处理，保留 session 以便恢复。

关闭码 4004 会先刷新 token 再重连；4008 等待 60 秒；4914 / 4915 表示当前应用没有这些 intents 的权限，直接停止并记录为 fatal 错误。其他断开按 1s、2s、5s、10s、30s、60s 退避重连。session 只保存在内存里，进程重启后从 IDENTIFY 开始。

## 入站

`QQBotEventMapper` 将消息转换为 `ChatEventPayload.Message`：

- 发送者优先使用 `member_openid` / `user_openid`，显示名优先使用群昵称 `member_nickname`，其次 `username`。`member_role` 的 owner / admin 会进入 `ChatUser.role`。
- `content` 解析 `<@openid>`、`<@all>` 和 `<faceType=...>`。`@all` 不带用户 ID；`mentions` 中的 `is_you` 会映射到机器人自己的 `ChatUser.id`，供会话的 @ 判定使用。
- 引用消息（`message_type=103`）的 `msg_elements[0].content` 写入 `replyQuoteText`；平台给的是引用索引而不是消息 ID，所以不伪造 `replyToMessageId`。
- 附件保留类型、MIME、文件名、宽高和大小。`fileRef` 保存平台签发的下载 URL（语音优先保存 `voice_wav_url`），以及消息 ID 和文件大小。QQ 官方没有历史消息接口，URL 过期后无法按消息重新获取，因此入站时会尽量把 20 MiB 以内的附件归档到媒体缓存。
- `occurredAt` 取事件的 RFC3339 `timestamp`，缺失或无法解析时回退到接收时间。

同一 `message_id` 的重复推送在进入队列前用有界内存集合去重；去重集合不跨重启保存。

## 出站

文本使用自定义 Markdown（`msg_type=2`，`markdown.content`）。按 4500 字符切块，优先按行断开，尽量保持围栏代码块和 GFM 表格完整。

被动回复需要 `msg_id`。Client 记住每个 chat 最近一条入站消息，以及每条入站消息的 60 分钟回复窗口和额度：单聊 4 次、群聊 5 次。发送时按 `msg_id + msg_seq` 组合，`msg_seq` 从 1 递增。显式 `replyToMessageId` 在缓存里时优先用它；额度用完或窗口过期后改用不带 `msg_id` 的主动消息。平台返回 `304103`、`40034005`、`40034024`、`40034128` 时，也会用主动消息重试一次。

附件通过 `/v2/users/{openid}/files` 或 `/v2/groups/{group_openid}/files` 上传，拿到 `file_info` 后用 `msg_type=7` 发送。5 MiB 以内走 `file_data` Base64；更大的文件走 `upload_prepare`、预签名 URL PUT、`upload_part_finish` 和 `upload_id` 合并。单聊和群聊的上传接口不互通，上传与发送始终使用同一个 chat。

一次 `OutgoingMessage` 的正文和多个附件按“正文块 → 附件”顺序发送，返回第一条平台消息 ID。中途失败可能已经发出部分消息，整体重试会重复发送。

## 可靠性边界

- 入站事件队列只在内存里，容量 256；队列满时记录错误并丢弃，没有持久化收件箱或 ACK。
- 进程重启会丢失未处理事件和网关 session；没有离线补拉。
- 发送不做自动重试，超时或断线可能意味着平台已经执行但响应没有回来。
- 不支持群/频道之间的历史回放，也不支持把旧消息重新转换为当前消息。
- 媒体下载使用平台签发的临时 URL；归档失败时附件元数据仍会入站，之后按需下载可能因 URL 过期失败。

## 参考

- [QQ 机器人官方文档：事件订阅与通知](https://bot.q.qq.com/wiki/develop/api-v2/dev-prepare/interface-framework/event-emit.html)
- [QQ 机器人官方文档：消息收发概述](https://bot.q.qq.com/wiki/develop/api-v2/server-inter/message/overview.html)
- [QQ 机器人官方文档：获取访问凭证](https://bot.q.qq.com/wiki/develop/api-v2/dev-prepare/access-token.html)
- [QQ 机器人官方文档：Markdown 消息](https://bot.q.qq.com/wiki/develop/api-v2/server-inter/message/type/markdown.html)
- [QQ 机器人官方文档：富媒体消息](https://bot.q.qq.com/wiki/develop/api-v2/server-inter/message/rich-media.html)
- [QQ 机器人官方文档：群消息（全量模式）](https://bot.q.qq.com/wiki/develop/api-v2/autogen/event/group_message_create.html)
- [腾讯官方 DSH QQ Bot 插件](https://github.com/tencent-connect/dsh-qqbot) 和 [qqbot-nodejs](https://github.com/tencent-connect/qqbot-nodejs)
- [AstrBot 的 qq_official 适配器](https://github.com/AstrBotDevs/AstrBot/blob/master/astrbot/core/platform/sources/qqofficial/qqofficial_platform_adapter.py)
- [大肥鱼一键包的 QQ 官方机器人模式](https://github.com/Jack-Cherish/DSQQ)
