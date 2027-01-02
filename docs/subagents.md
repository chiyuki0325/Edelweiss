# 子代理与信箱

当主聊天需要执行耗时较长、需要大量工具调用或会产生大量中间产物的任务时，把全部过程留在主会话里会迅速挤占聊天上下文。子代理（Subagent）就是为此创建的独立持久化 agent：它拥有自己的 Session、自己的工具集和独立的执行循环，看不到群聊记录，也没有对外发言的工具，仅通过信箱与创建它的父级交换任务、进度和结果。

![持有者、子代理、命名树与全局信箱表](images/subagents-architecture.svg)

下文按依赖关系依次说明角色与所有权、局部 ID 与命名树、信箱与持久化、装配与常驻池生命周期、结果回传机制，以及一次完整流转。

## 角色与所有权

先明确三个称呼：

- **持有者（Holder）**：配方中配置了 `subagents` 的 agent，能够创建直接子代理。顶层持有者就是聊天的 `chat:<chatId>` 主 agent。
- **子代理（Subagent）**：由持有者通过 `spawn_agent` 创建的持久化 agent。如果子代理自身的 `maxDepth > 1`，它也可以成为下一层子代理的持有者。
- **父代理（Parent）**：创建某个子代理的持有者。

每个持有者各持有一对私有协作对象（在 [AgentRegistry.kt](../src/main/kotlin/agent/AgentRegistry.kt) 装配）：

| 对象 | 归属 | 职责 |
| --- | --- | --- |
| `AgentMailboxStore` | 全局共享（SQLite 实现为 `AgentMessageRepository`） | 读写 `agent_messages` 表，检查重名并原子写入第一封 `TASK` 信 |
| `AgentMailbox` | 每个持有者一个 | 往该持有者收件箱投信的受控入口，维护该持有者名下的子代理 ID 集合；子代理拿到的是父级的 `AgentMailbox` 引用 |
| `SubagentManager` | 每个持有者一个 | 持有 `AgentMailbox`、常驻子代理的 `ChildRuntime`（`Agent` + `AgentScheduler`），负责创建、投信、按需重载以及级联关闭子树 |

子代理与父级之间形成一棵树，`AgentMailbox` 的引用树与 agent 树同形。达到深度上限的叶子子代理没有自己的 `SubagentManager`，但仍持有父级的 `AgentMailbox`，因此仍可向 `parent` 写信。

## 局部 ID 与命名树

每个持有者拥有独立的局部命名空间（见 [SubagentId.kt](../src/main/kotlin/agent/subagent/SubagentId.kt) 和上方架构图右侧的命名树），这样两个不同的群可以各自创建名为 `historian` 的子代理，而不会互相冲突。

命名与转换规则：

- **显式命名**：`spawn_agent` 的可选参数 `id` 允许字母、数字、汉字、连字符（`-`）和下划线（`_`），区分大小写；`parent` 和 `sa-<数字>` 为保留名称。落盘时拼接为 `<ownerId>/<localId>`，在同一数据库事务中查重并写入第一封任务信。
- **省略命名**：省略 `id` 时沿用第一封任务信的主键生成 `sa-<taskId>`，与旧版自动编号完全兼容。
- **视角分离**：数据库（`agent_messages`、`session_entries`）、导出目录和 Inspector 内部使用完整 ID；工具入参/返回值以及投递进持有者 Session 的 `<agent-message from="...">` 均自动剥离 `<ownerId>/` 前缀，呈现持有者视角的局部 ID。子代理向父级写信时固定填 `parent`。

同一持有者重复创建同名子代理会收到重名错误；要继续原任务，直接用 `message_agent` 给该局部 ID 写信即可。

## 信箱、通信工具与观察

所有 agent 的信件统一保存在 `agent_messages` 表中，每封信只有一位收件人（`to_agent`），类型包括 `task`、`message`、`result`、`error`。

装配规则如下：

- 只要 agent 是持有者，注册表自动追加 `spawn_agent` 工具；
- 只要 agent 是持有者**或**是子代理，注册表自动追加 `message_agent` 工具。

| 工具 | 参数与语义 | 行为与结果 |
| --- | --- | --- |
| `spawn_agent` | 必填 `task`，可选 `id`、`context`、`expected_output`（主聊天还需提供 `task_basis` 区分受托工作与闲聊） | 写入 `TASK` 信，登记子代理，加载并释放 `HoldReason.STARTING` 拉起第一轮，返回 `{"agent_id": "<局部ID>"}` |
| `message_agent` | `to` 填 `parent` 或自己的直接子代理局部 ID，`message` 填正文，可选 `still_working` | 发给子代理时经由 `SubagentManager.sendMessage` 写信并拉起子代理；发给父级时经由 `parentMailbox.post` 校验归属后投递给父级 |

信件送达并不直接塞进对方的内存队列，而是落盘后触发对方的 `mailbox` 观察源（见[观察、调度与输出采纳](observation-and-scheduling.md#数据面多源观察与保序归并)）：收件人按 `agent_messages.id` 增量读取，在观察事务中把信件渲染为 `<agent-message>` 条目追加进自己的 Session，并同步推进 `observation_cursors`。双方各自独立压缩自己的 Session，子代理的工具调用过程留在它自己的会话里。

## 配方、常驻池与跨重启恢复

子代理在 `SubagentManager.childSpec()` 中由持有者配方派生：

- `kind = AgentKind.SUBAGENT`，`persistent = true`，`evictable = true`，归属独立的 `subagent` 常驻池（默认上限 64，可通过顶层 `agentPoolSize.subagent` 调整）；
- 模型默认继承持有者模型，后台任务等待阈值默认继承持有者配置，压缩策略采用聊天配置的逻辑窗口与工作窗口，工具集取聊天的共享工具（不含发消息、表态、读图等聊天专属工具）；
- 若 `maxDepth > 1`，子代理获得 `maxDepth - 1` 的 `SubagentSpec`，否则为 `null`。

### 淘汰保护、按需重载与并发启动

子代理的 Session 和信件都持久化在 SQLite 中，因此常驻池中的子代理实例可以被 LRU 淘汰，也可以跨进程重启恢复：

1. **淘汰保护**：正在运行、有活跃后台任务、子树中还有活跃后代，或者正在被 `deliver()` 投信（通过 `pins` 引用计数挂载 `closeGuard`）的子代理，都会阻止注册表淘汰它。
2. **跨重启与淘汰后重载**：持有者的 `AgentMailbox.childIds()` 在首次访问时从 `agent_messages` 查询归属于该持有者的所有子代理完整 ID 并缓存。当持有者调用 `message_agent` 给一个已淘汰或重启前创建的子代理写信时，`SubagentManager.deliver()` 通过 `ensureResident` 重新装配该完整 ID 的 `Agent` 和 `AgentScheduler`（初始带 `HoldReason.STARTING` 阻断）。
3. **串行初始化与通知恢复**：在 `ChildRuntime.startup` 锁内，如果是重载旧子代理（`fresh = false`），先调用 `registry.restoreNotifications(agent)` 从数据库恢复该子代理尚未观察的信件和后台任务完成事件，再投递本次新消息，最后释放 `HoldReason.STARTING`。这样既不会丢弃重启前未读的旧通知，也不会在初始化完成前提前抢跑。

### 关闭顺序

当持有者被关闭（例如聊天停服或上级子代理被淘汰）时，`SubagentManager.close()` 先关闭所有直接子代理的 `AgentScheduler` 阻止新唤醒，再逐个从 `AgentRegistry` 移除并关闭子代理实例，递归级联回收整棵子树。

## 结果回传：`SubagentResultHook`

子代理在执行过程中可以随时调用 `message_agent(to="parent", ...)` 主动报告中间进度。一轮运行结束、状态切回 `IDLE` 之前，`SubagentResultHook.onRunEnd`（见 [SubagentManager.kt](../src/main/kotlin/agent/subagent/SubagentManager.kt#L256-L326)）检查本轮的 `RunResult` 并决定是否自动寄回终态信件：

| 结束原因与输出情况 | 自动投递给父级的信件 |
| --- | --- |
| `COMPLETED` 且最后输出不含工具调用、文本非空 | `result`（正文为最终输出文本） |
| `COMPLETED` 且最后输出包含工具调用（例如刚把工具转后台后自然停下等待） | 跳过自动回信，等待后续恢复 |
| `COMPLETED` 且最终输出文本为空 | `error`（说明子代理结束时未给出最终回复） |
| `MAX_STEPS` | `error`（说明达到步数上限仍未完成） |
| `FAILED` | `error`（携带异常类名与消息） |
| `INTERRUPTED` / `STOPPED` | 跳过自动回信 |

投信遇到数据库等瞬时异常时会在钩子内部最多重试 3 次（线性退避 100ms、200ms），重试耗尽后记录错误日志，不让钩子异常破坏运行收尾。

## 配置

在需要启用子代理的聊天配置下声明 `subagents`（与顶层常驻池大小配合）：

```yaml
agentPoolSize:
  default: 64
  subagent: 64

chats:
  "telegram:-1001234567890":
    model: primary
    subagents:
      enabled: true
      # model: primary  # 可选，省略时沿用聊天模型
      maxSteps: 32
      maxDepth: 1
```

## 一次完整流转

1. 主聊天 agent 调用 `spawn_agent(id="historian", task="查一下上周的讨论结论", task_basis="assigned")`。
2. `AgentMessageRepository.insertTask` 在同一事务内校验 `chat:<id>/historian` 未重名并插入第一封 `TASK` 信。
3. `SubagentManager` 登记子代理，创建 `ChildRuntime`（带 `HoldReason.STARTING`），通知 `mailbox` 观察源并释放 `STARTING`，拉起子代理第 1 轮。
4. 子代理观察到任务信，写入自己的 `SqliteSession`，随后用 `bash` / `web_search` / `export_history` 等工具完成工作；若中间某工具转后台，本轮因包含工具调用而跳过自动回信，等后台任务完成后再唤醒继续。
5. 子代理最终输出文本结论，本轮以 `COMPLETED` 收尾；`SubagentResultHook` 向父级 `AgentMailbox` 投递 `result` 信件。
6. 父级的 `mailbox` 观察源进入 `Ready`，唤醒主聊天在下一轮观察时读到 `<agent-message from="historian" type="result">`。
7. 即使进程重启后子代理已不在内存中，主聊天仍可调用 `message_agent(to="historian", message="再补查一个细节")`，`SubagentManager` 按原完整 ID 重载其 Session 和未读通知，带着原有历史继续工作。
