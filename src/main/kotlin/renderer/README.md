# 渲染层

把投影器快照`IntermediateContext`渲染成外部世界时间线`RenderedContext`，供 AgentContext 和 step journal 归并。

渲染只读快照，不保存状态。`RenderedContextNode`实现`TimelineEntry`：`seq`取产生它的聊天事件的序号，`toMessages()`把内容包成一条 user message。连续的外部节点由 AgentContext 折叠成一条 user 消息。

## 输入和输出

输入是投影器按 chat 累积出的节点列表和`chatTitle`。输出保持节点顺序，每个节点渲染成纯文本 XML；主聊天模型只处理文本，不再附带图片内容。

`chatTitle`目前只随输出传下去，留给系统提示词合成时使用。

## 自己发送的消息

`isSelfSent`的消息不进入渲染结果。这类消息已经作为 send_message 工具结果进入 step journal，再按外部消息出现会让模型看到重复内容。`isMyself`但非`isSelfSent`的消息保留，并用`myself="true"`标出，因为可能是同一账号上的其他程序发送的。

同一个 messageId 的重复投递由投影器按消息 ID 合并，渲染层不再去重。

## XML 模板

正文按 Markdown 交给模型；普通文本只做 XML 转义，不额外转义 Markdown 语法（平台客户端已经把用户手打的格式解析成内容树）。消息包在`<message>`里，系统事件、反应和改名事件包在`<event>`里；回复引用渲染成`<in-reply-to>`，预览截断到 100 个字符。

`BlockedMessage`渲染成带`id`和`t`、`deleted="true"`的空`<message/>`占位，不输出发送者、正文和附件。

附件输出携带类型、MIME、文件名、尺寸；有 `mediaId` 或平台引用的附件带 `file-id="messageId:index"` 供 `download_attachment` 取回原文件，两样都没有就不带；有 `altText` 的图片、贴纸、动图把描述放在 `<image>` / `<sticker>` / `<animation>` 标签正文里，未生成描述的附件只渲染 `<attachment .../>` 元数据，不再把缩略图直接交给主模型。

两种投影模式的编辑和撤回形状不同：

- 投影模式直接改原`Message`节点，渲染出`edited`属性或`deleted="true"`；
- append only 模式的编辑和撤回是独立节点，分别渲染成`<message-edited>`和`<message-deleted>`，原消息保持不动。

## 时区

平台事件只有`Instant`，没有携带发送端时区。渲染器按构造参数里的`ZoneId`显示时间戳，默认使用系统时区。

## 昵称覆盖

构造参数里的`nicknameOverride`是平台用户ID -> 昵称的映射，启动时读取一次，只在渲染时覆盖发送者显示名；事件里保存的名字不变。映射覆盖消息发送者、回复预览、反应、服务事件，以及合并转发子消息里带`senderId`的发送者。每个 chat 的`Renderer`由对应的`ChatConfig.nicknameOverride`构造，profile 的映射按用户ID合并。

## 压缩与调度边界

压缩后的起点由 `ChatSession` 在恢复压缩检查点时重建投影器处理，渲染器只渲染收到的快照，不维护压缩游标，也不按游标截断节点。

`RenderedContextNode` 只承载渲染内容和来源事件的序号，不再携带 `mentionsMe`、`repliesToMe`、`isPassiveEvent` 这类调度标记；触发判定由 `ChatSession` 在消费原始事件时完成。
