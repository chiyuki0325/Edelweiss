# 渲染层

`ChatTimeline.entries()` 给出按序号排列的聊天条目。`AgentContext` 取得快照后在锁外归并各来源，调用条目的 `toMessages()`。聊天条目通过 `Renderer.renderNode()` 把结构化内容渲染成文本 XML。相邻的外部内容由 `AgentContext` 合并成一条 user 消息。

系统提示词从快照捕获的稳定群名生成。群名更新规则见[聊天时间线与已读回执](../../../../docs/chat-timeline.md#生成摘要期间群又改了名)。

## 自己发送的消息

`isSelfSent`的消息不进入渲染结果。这类消息已经作为 send_message 工具结果进入 step journal，再按外部消息出现会让模型看到重复内容。`isMyself`但非`isSelfSent`的消息保留，并用`myself="true"`标出，因为可能是同一账号上的其他程序发送的。

未压缩历史里同一个 messageId 的重复投递由投影器按消息 ID 合并，渲染层不再去重。

## XML 模板

正文按 Markdown 交给模型；普通文本只做 XML 转义，不额外转义 Markdown 语法（平台客户端已经把用户手打的格式解析成内容树）。消息包在`<message>`里，系统事件、反应和改名事件包在`<event>`里；回复引用渲染成`<in-reply-to>`，预览截断到 100 个字符。

`BlockedMessage`渲染成带`id`和`t`、`deleted="true"`的空`<message/>`占位，不输出发送者、正文和附件。

附件输出携带类型、MIME、文件名、尺寸；有 `mediaId` 或平台引用的附件带 `file-id="messageId:index"` 供 `download_attachment` 取回原文件，两样都没有就不带；有 `altText` 的图片、贴纸、动图把描述放在 `<image>` / `<sticker>` / `<animation>` 标签正文里，未生成描述的附件只渲染 `<attachment .../>` 元数据，不再把缩略图直接交给主模型。

未读编辑只显示最新内容，未读撤回保留 `deleted="true"` 占位。已读的原消息保持不动，后续变更分别渲染成 `<message-edited>` 和 `<message-deleted>`。投影时找不到回复目标，只保留目标 ID。

## 时区

平台事件只有`Instant`，没有携带发送端时区。渲染器按构造参数里的`ZoneId`显示时间戳，默认使用系统时区。

## 昵称覆盖

构造参数里的`nicknameOverride`是平台用户ID -> 昵称的映射，启动时读取一次，只在渲染时覆盖发送者显示名；事件里保存的名字不变。映射覆盖消息发送者、回复预览、反应、服务事件，以及合并转发子消息里带`senderId`的发送者。每个 chat 的`Renderer`由对应的`ChatConfig.nicknameOverride`构造，profile 的映射按用户ID合并。

## 压缩与调度边界

渲染器只处理取出的条目。压缩和恢复由 `AgentContext` 协调。

`RenderedContextNode` 只承载渲染内容和投影条目的序号，不再携带 `mentionsMe`、`repliesToMe`、`isPassiveEvent` 这类调度标记；触发判定由 `ChatSession` 在消费原始事件时完成。
