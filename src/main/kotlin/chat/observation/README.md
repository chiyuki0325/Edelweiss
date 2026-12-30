# 聊天观察与渲染

聊天客户端持续归档事件。每个 agent 独立决定何时观察，Chat 按 agent 和聊天保存观察进度。

```text
chat_events + chat_messages + chat_observations
                     ↓
              projectChat 纯函数
                ↙          ↘
        可见 ChatNode       已介绍的用户资料
               ↓                      ↓
          ChatRenderer                ↓
               ↓                      ↓
        session_entries     chat_observations
```

## 投影

投影的输入包含本批事件、还原引用所需的旧事件、消息 ID 映射、屏蔽策略、上次观察的游标和已介绍的用户资料。相同输入得到相同的可见记录和资料集合。投影函数不读写数据库。

首次观察一条消息前的编辑在原位置折叠，正文和附件一起指向提供内容的事件。已观察的消息在后续批次中发生变化时，新增独立的编辑或撤回记录。引用预览按收到引用时的版本生成。

先确定可见记录，再在发言前介绍用户。后续资料变化时只展示差异。压缩记录的 ID 改变后，从下次发言开始重新介绍用户。

## 提交

`ChatObservation` 在同一 SQLite 事务中追加 Session 条目、推进游标并保存资料集合。游标指向本批最后一个归档事件，即使整批都不可见也会推进。

## 渲染

ChatRenderer 将每条可见记录渲染为独立的 Responses Message。消息正文和它引用的附件位于同一条 Message 中。

```text
ChatNode → ChatRenderer → ResponseItem.Message
```

编辑和撤回不改变已有附件引用。回复和置顶预览使用收到引用时的消息版本，和 agent 的压缩进度无关。

正文按 Markdown 交给模型。普通文本只做 XML 转义，不额外转义 Markdown 语法（平台客户端已经把用户手打的格式解析成内容树）。消息包在`<message>`里，服务事件和反应用各自的标签，如 `<members-joined>` 和 `<reaction-added>`。时间戳保留本地时间到秒，省略时区。回复的 `<in-reply-to>` 优先显示选中的引用片段并标记 `quoted="true"`，没有选中片段时显示原消息预览。两种预览都截断到 100 个字符。

`BlockedMessage`渲染成带`id`和`t`、`deleted="true"`的空`<message/>`占位，不输出发送者、正文和附件。

附件输出携带类型、MIME、文件名、尺寸。有 `mediaId` 或平台引用的附件带 `file-id="eventId:index"` 供 `download_attachment` 取回原文件，两样都没有就不带。有 `altText` 的图片、贴纸、动图把描述放在 `<image>` / `<sticker>` / `<animation>` 标签正文里，未生成描述的附件只渲染 `<attachment .../>` 元数据，不再把缩略图直接交给主模型。

未读编辑只显示最新内容，未读撤回保留 `deleted="true"` 占位。已读的原消息保持不动，后续变更分别渲染成 `<message-edited>` 和 `<message-deleted>`。投影时找不到回复目标，只保留目标 ID。

### 时区

平台事件只有`Instant`，没有携带发送端时区。渲染器按构造参数里的`ZoneId`显示时间戳，默认使用系统时区。

### 昵称覆盖

构造参数里的`nicknameOverride`是平台用户ID -> 昵称的映射，启动时读取一次，只在渲染时覆盖发送者显示名。事件里保存的名字不变。映射覆盖消息发送者、回复预览、反应、服务事件，以及合并转发子消息里带`senderId`的发送者。每个 chat 的`ChatRenderer`由对应的`ChatConfig.nicknameOverride`构造，profile 的映射按用户ID合并。
