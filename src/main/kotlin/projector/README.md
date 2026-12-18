# 投影器

把一个聊天的`ChatEvent`累积成`IntermediateContext`，供render层渲染成外部世界的时间线。

这里只处理平台聊天事件；agent 自己产生的 assistant、工具调用和工具结果不进入投影器。

`ChatSession`为每个chat持有一个投影器实例：启动时从`chat_events`重放历史，运行期间由该chat的队列独占写入，读取`current`时才生成快照。两种实现产出的节点类型相同，下游只按`ContextNode`分派，不需要知道当前是哪种实现。`accept(event, seq)`把事件的序号带进它产生的每个节点，渲染层据此交出按序号排序的时间线条目。

## 两种模式

`Projector`有两个实现，由`ChatSession`按`chats.<chatId>.projectionEnabled`选择，恢复和运行期使用同一种。

`FragileProjector`（默认）把事件折叠成消息状态：一条消息只保留首次出现的节点，编辑更新原节点的正文并记`editedAt`，撤回只记`deletedAt`。它会改写已经产出的旧节点，破坏模型缓存的稳定前缀。

`AppendOnlyProjector`把每个事件追加为节点，编辑和撤回是跟在原消息后面的`MessageEdited`和`MessageDeleted`。已经产出的节点不会被改动，模型缓存的上下文前缀始终有效。

模式专用的部分：`MessageEdited`和`MessageDeleted`只在append only出现；`Message.editedAt`和`Message.deletedAt`只在投影模式有值。

## 重复消息

相同`messageId`的消息事件（本地产生加聊天平台回传）在两种模式下都会合并：保留首次出现的节点，把`isMyself`、`isSelfSent`、`isAssociatedChannelPost`并入，不追加新节点，也不重复计入`users`。`BlockedMessage`与消息共用一个ID空间，已存在就跳过；针对`BlockedMessage`的编辑和撤回不产生节点。

## 派生状态

- `users`：当前聊天的用户快照，记录首次和最近出现时间与消息数，用来在下一条消息到达时检测改名并追加`UserRenamed`节点。它不被外部消费。
- `chatTitle`：投影模式跟随最后一次`ChatRenamed`；append only只取第一次出现的值，后续改名只作为`Service`节点追加到`nodes`。
- `replyTarget`和`pinnedMessage`：回复和置顶引用事件到达当时看到的正文，之后目标消息被编辑或撤回也不变。

## 持久化与压缩

上下文不落盘。`chat_events`是事件历史，上下文是它的派生结果。冷启动时 `ChatSession.start()` 调用 `agent.restore()`：聊天时间线按压缩检查点重建投影器，先把 `chatTitle` 和 `users` 种子带入新实例，再从序号游标之后按 `seq` 升序加载事件重放；没有检查点时从事件历史开头重放。写入均摊O(1)，`snapshot()`是O(节点数加用户数)。

旧 TS 实现在内存里保存完整 IntermediateContext，压缩只是在渲染时截断游标之前的内容；Next 由 `ChatSession` 的聊天时间线维护压缩检查点，投影器本身不感知压缩。压缩完成后旧投影器被丢弃，切点之前的节点随它一起释放。
