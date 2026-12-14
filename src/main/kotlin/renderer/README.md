# 渲染层

把投影器快照`IntermediateContext`渲染成外部世界时间线`RenderedContext`，供 AgentContext 和 step journal 归并。

渲染只读快照，不保存状态。`RenderedContextNode`实现`TimedEntry`：`at`取事件接收时间，`toMessages()`把内容包成一条 user message。连续的外部节点由 AgentContext 折叠成一条 user 消息。

## 输入和输出

输入是投影器按 chat 累积出的节点列表和`chatTitle`。输出保持节点顺序，每个节点渲染成纯文本 XML；主聊天模型只处理文本，不再附带图片内容。

`chatTitle`目前只随输出传下去，留给系统提示词合成时使用。

## 自己发送的消息

`isSelfSent`的消息不进入渲染结果。这类消息已经作为 send_message 工具结果进入 step journal，再按外部消息出现会让模型看到重复内容。`isMyself`但非`isSelfSent`的消息保留，并用`myself="true"`标出，因为可能是同一账号上的其他程序发送的。

同一个 messageId 的重复投递由投影器按消息 ID 合并，渲染层不再去重。

## XML 模板

正文按 Markdown 交给模型，普通文本里的 Markdown 语法会转义，避免用户原文被当成格式。消息包在`<message>`里，系统事件、反应和改名事件包在`<event>`里；回复引用渲染成`<in-reply-to>`，预览截断到 100 个字符。

附件输出携带类型、MIME、文件名、尺寸；有 `mediaId` 或平台引用的附件带 `file-id="messageId:index"` 供 `download_attachment` 取回原文件，两样都没有就不带；有 `altText` 的图片、贴纸、动图把描述放在 `<image>` / `<sticker>` / `<animation>` 标签正文里，未生成描述的附件只渲染 `<attachment .../>` 元数据，不再把缩略图直接交给主模型。

两种投影模式的编辑和撤回形状不同：

- 投影模式直接改原`Message`节点，渲染出`edited`属性或`deleted="true"`；
- append only 模式的编辑和撤回是独立节点，分别渲染成`<message-edited>`和`<message-deleted>`，原消息保持不动。

## 时区

平台事件只有`Instant`，没有携带发送端时区。渲染器按构造参数里的`ZoneId`显示时间戳，默认使用系统时区。

## 暂未处理

- compact 游标由投影器维护，渲染器拿到的快照已经是从游标开始的数据；投影器目前还没实现 compact。
- `mentionsMe`、`repliesToMe`、`isPassiveEvent`等调度用标记还没有放进`RenderedContextNode`。
