# 聊天时间线、投影和渲染

聊天平台只告诉我们发生了什么。同一次编辑，agent 可能已经见过原文，也可能还没有打开聊天。`ChatProjector` 根据内存里的 `ChatTimeline` 和主 agent 的已读位置计算 `ChatMutation`，数据库和内存使用同一份变更。

```text
聊天事件 → ChatSession.accept → AgentContext 的历史锁
                              ├─ 事务内归档事件，投影并写入聊天历史
                              └─ 提交后把变更应用到 ChatTimeline
```

## 修改范围

原消息未读时，编辑原地替换正文和附件，撤回原地标记 deleted。已读时保留原文，移除同一消息先前未读的变更，再追加最新一次编辑或撤回。若找不到原消息，照常追加携带消息 ID 的变更。

图文混排时，正文中的 `AttachmentRef(index)` 指向附件数组中的一个位置。渲染器在指针处显示附件，只把正文没有引用的附件放到末尾。

模型用 `messageId:index` 引用附件。为避免编辑后取错图，投影器按 `fileRef.mediaKey` 匹配窗口内最近版本的媒体。保留的媒体沿用原下标，删除的位置留 `null`，新增媒体追加到末尾。比如原来是 A、B，在开头插入 X 后，数组为 `[A, B, X]`，正文依次引用 `2, 0, 1`。所有旧版本都离开上下文窗口后，再次编辑从零开始编号。

同一消息的重复投递只在近期历史里合并。即使已读，仍允许补全自身发送等标志。回复和置顶保存当时的预览，目标不在内存里时只留 ID。

## 恢复和压缩

`ChatTimeline` 持有按序号排列的节点、原消息与最新变更的索引，以及群名和成员信息。`entries()` 交出不可变的条目引用，渲染在锁外进行。`compact(cutoffSeq)` 释放切点及以前的节点及其索引。恢复时按统一切点加载持久化的投影结果。

节点类型见 [ChatNode.kt](ChatNode.kt)，变更结构见 [ChatMutation.kt](ChatMutation.kt)。例子和边界条件见[聊天时间线与已读回执](../../../../../docs/chat-timeline.md)。

## 渲染模型消息

`ChatTimeline.entries()` 给出按序号排列的聊天条目。`AgentContext` 取得快照后在锁外归并各来源，调用条目的 `toMessages()`。聊天条目通过 `ChatRenderer.render()` 把结构化内容渲染成文本 XML。相邻的外部内容由 `AgentContext` 合并成一条 user 消息。

系统提示词从快照捕获的稳定群名生成。群名更新规则见[聊天时间线与已读回执](../../../../../docs/chat-timeline.md#生成摘要期间群又改了名)。

### 自己发送的消息

`isSelfSent`的消息不进入渲染结果。这类消息已经作为 send_message 工具结果进入 step journal，再按外部消息出现会让模型看到重复内容。`isMyself`但非`isSelfSent`的消息保留，并用`myself="true"`标出，因为可能是同一账号上的其他程序发送的。

未压缩历史里同一个 messageId 的重复投递由投影器按消息 ID 合并，渲染层不再去重。

### XML 模板

正文按 Markdown 交给模型；普通文本只做 XML 转义，不额外转义 Markdown 语法（平台客户端已经把用户手打的格式解析成内容树）。消息包在`<message>`里，服务事件和反应用各自的标签，如 `<members-joined>` 和 `<reaction-added>`。时间戳保留本地时间到秒，省略时区。回复的 `<in-reply-to>` 优先显示选中的引用片段并标记 `quoted="true"`，没有选中片段时显示原消息预览。两种预览都截断到 100 个字符。

`BlockedMessage`渲染成带`id`和`t`、`deleted="true"`的空`<message/>`占位，不输出发送者、正文和附件。

附件输出携带类型、MIME、文件名、尺寸；有 `mediaId` 或平台引用的附件带 `file-id="messageId:index"` 供 `download_attachment` 取回原文件，两样都没有就不带；有 `altText` 的图片、贴纸、动图把描述放在 `<image>` / `<sticker>` / `<animation>` 标签正文里，未生成描述的附件只渲染 `<attachment .../>` 元数据，不再把缩略图直接交给主模型。

未读编辑只显示最新内容，未读撤回保留 `deleted="true"` 占位。已读的原消息保持不动，后续变更分别渲染成 `<message-edited>` 和 `<message-deleted>`。投影时找不到回复目标，只保留目标 ID。

### 时区

平台事件只有`Instant`，没有携带发送端时区。渲染器按构造参数里的`ZoneId`显示时间戳，默认使用系统时区。

### 昵称覆盖

构造参数里的`nicknameOverride`是平台用户ID -> 昵称的映射，启动时读取一次，只在渲染时覆盖发送者显示名；事件里保存的名字不变。映射覆盖消息发送者、回复预览、反应、服务事件，以及合并转发子消息里带`senderId`的发送者。每个 chat 的`ChatRenderer`由对应的`ChatConfig.nicknameOverride`构造，profile 的映射按用户ID合并。
