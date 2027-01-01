# 子代理（旧版）

> 本文保留多路时间线版本的设计与配图。当前分支的运行流程、数据归属和压缩规则见[会话、观察与调度](session.md)。

> 本文记录 Edelweiss Next 子代理的设计：子代理是什么、谁持有信箱、两边各自看到什么、子代理住在哪里、怎么结束。通用 `Agent` / `AgentRegistry` / `AgentScheduler` 见 [agent-scheduling.md](agent-scheduling.md) 与 `agent` 包 README；上下文压缩见 [context-and-compaction.md](context-and-compaction.md)；同构的能力「后台任务」见 [background-tasks.md](background-tasks.md)。

## 子代理是什么

主 agent 有时要把一件活交给别人做：任务要调很多次工具、中间产物很占上下文，留在主对话里会把聊天记录挤掉。子代理就是替它干这件事的独立 agent：有自己的上下文、自己的工具、自己的执行循环，看不到聊天记录，也没有任何对外发言的工具。

它和主 agent 跑的是同一个 `AgentLoop`，区别只在配方：不同的 agent id、不同的工具列表、不同的系统提示词。它从被唤醒到回到空闲叫一轮；一轮里可以跑很多个 step。

一个 agent 通过配方中的 `subagents` 获得创建子代理的能力。子代理本轮完成后把结果寄回，仍可带着原有历史接受后续消息。

## 组成

先约定三个称呼。**持有者**是配方里配了子代理能力的 agent，它拥有自己的信箱和子代理管理器。**父代理**是一个子代理的创建者。**子代理**是被创建出来的 agent。顶层 agent 是持有者但没有父代理；聊天里它就是主 agent。

这三个对象负责通信和管理。

- **收件箱的读写 `AgentMailboxStore`**：每个 agent 一个收件箱，就是 `agent_messages` 表里 `to_agent` 等于它 id 的那些行；收件箱时间线按 agent id 从这里取。
- **信箱 `AgentMailbox`**：一个持有者一个，是往持有者收件箱投信的入口。子代理拿到的是这个对象的引用；持有者手里是子代理的 id。子代理自己也能开子代理时，它就成为持有者，有自己的信箱。信箱的树和 agent 的树同形。
- **子代理管理器 `SubagentManager`**：一个持有者一个。持有信箱、子代理的 id、每个常驻子代理的调度器；装配通信工具；创建子代理；持有者被关闭时连同子树一起收。

![持有者与子代理的对象归属和数据流](images/subagent-architecture.svg)

## 配方与装配

持有者通过 `AgentSpec.subagents` 声明子代理使用的模型、工具、步数上限和压缩策略。

```kotlin
data class AgentSpec(
    // ...
    /**
     * 子代理能力；null 时这个 agent 不能开子代理。
     * 非 null 时内核为它创建私有的 AgentMailbox 和 SubagentManager，自动附带 `spawn_agent` 与 `message_agent`。
     */
    val subagents: SubagentSpec? = null,
) {
    init {
        // ...
        require(subagents == null || persistJournal) {
            "Only persistent agents can spawn subagents"
        }
    }
}

data class SubagentSpec(
    /** 子代理用的模型；null 时用持有者配方的 model。 */
    val model: String? = null,
    /** 子代理的系统提示词。 */
    val systemPrompt: suspend (Agent) -> String,
    /** 子代理的工具，不含通信工具。 */
    val tools: (Agent) -> List<AgentTool>,
    val maxSteps: Int = 32,
    /** 这棵子树最多有几层子代理；1 表示只有直接子代理。 */
    val maxDepth: Int = 1,
    /** 子代理的上下文压缩策略，必填。 */
    val compaction: AgentCompactionSpec,
    /** 允许转后台的工具的前台等待阈值；null 时用持有者的。 */
    val backgroundThreshold: Duration? = null,
    val toolOutputMaxBytes: Int = ToolOutputLimiter.DEFAULT_MAX_BYTES,
    val maxConcurrentToolCalls: Int = DEFAULT_MAX_CONCURRENT_TOOL_CALLS,
)
```

- **持有者必须持久化**。收件箱的 `seq` 来自数据库的全局时钟；纯内存 agent 的时间线用进程内的序号源。两者混进同一个 `AgentContext`，归并顺序会乱。
- **子代理的压缩策略必填**。没有压缩策略的 agent 超过模型窗口会被 `ContextBudgetHook` 摘掉，父代理收不到任何消息。
- **省略的字段从持有者来**。管理器创建时记下持有者配方的 `model` 和 `backgroundThreshold`，子代理配方里这两项为 null 时用记下的值。`backgroundThreshold` 为 null 就没有后台任务，也不会附 `kill_task`。
- **聊天侧怎么拼**。`ChatSession` 按 `chat.subagents` 配置拼出 `SubagentSpec`：阈值和保留窗口取 `chat.compaction`，摘要提示词用默认的交接摘要，`forcedSummaryTool` 固定借 `message_agent` 的 `message` 参数。子代理的工具表里一定有 `message_agent`，模型配了 `ToolChoice.FORCE` 时摘要才有地方放。

**`Agent` 持有它们，并负责关闭和淘汰判定。**

```kotlin
class Agent internal constructor(
    val id: String,
    val evictable: Boolean = false,
    val pool: String = DEFAULT_POOL,
    /** 父代理的信箱；顶层 agent 为 null。 */
    val parentMailbox: AgentMailbox? = null,
) {
    /** 子代理能力；没配时为 null。 */
    var subagents: SubagentManager? = null
        private set

    /** 自己的收件箱时间线；既没有父代理也没有子代理时为 null。 */
    var inbox: AgentInboxTimeline? = null
        private set

    /** 子代理发来的新消息，replay = 0；没有子代理时为空。 */
    var arrivals: Flow<AgentMessage> = emptyFlow()
        private set

    /** 登记关闭回调；agent 第一次被关闭时调一次，先于循环关闭。 */
    fun addCloseListener(listener: () -> Unit): () -> Unit

    /** 登记淘汰否决条件：有人要淘汰这个空闲 agent 时先问它，返回 false 就拒绝。 */
    fun addCloseGuard(guard: () -> Boolean): () -> Unit
}
```

- `close()` 的顺序是先调关闭回调，再关循环和后台任务，最后关 `subagents`。回调先调，是因为持有调度器的外部组件要在循环关闭之前收到通知。
- 关闭是幂等的：`close()` 和 `closeIfIdle()` 用同一把锁串行化，重复关闭等第一次完成后再返回，回调只触发一次。注册表的关机、淘汰和级联关闭可能同时关到同一个 agent。
- `closeIfIdle()` 的判定是「循环空闲、没有后台任务、`subagents?.hasActiveChildren != true`、没有否决条件反对」；成功后和 `close()` 一样调关闭回调、关 `subagents`。否决条件只在淘汰时问，`close()` 不问。
- `hasActiveChildren` 为 true 的情形：常驻的子代理还在跑、有后台任务、它的子树里有人活动，或者自己的信箱里还有未处理的来信。
- 关闭回调的用处：注册表淘汰或移除一个 agent 时，持有它调度器的管理器从这里得知，然后关掉那个调度器，并注销它在这个 agent 上登记的回调。
- `subagents.close()` 收子树：先关每个常驻子代理的调度器，再 `registry.remove(childId)`，由注册表摘除并关闭它，它自己的管理器接着收它的子树。注册表只有 `remove(id)` 会摘掉条目；只关不摘的话，已关闭的实例会留在映射里，下一次 `getOrCreate` 拿到它，池子计数也不降。
- 管理器不用锁。`closed` 是原子标记，常驻子代理放在并发映射里；创建和投递结束时复查 `closed`，期间被关闭就自己收拾：关调度器、`registry.remove(childId)`。关闭回调也不取锁。注册表的 `getOrCreate` 和 `remove` 会同步触发别的 agent 的关闭回调，持锁调用注册表会把两把管理器的锁按相反顺序叠起来。
- 这些属性由注册表在 `createAgent` 里设置；信箱和管理器在调用配方的 `tools(agent)` 之前就位，工具工厂因此拿得到 `agent.subagents`。

### 哪些 agent 拥有收件箱

`AgentRegistry.createAgent` 先装配收件箱和管理器，再调用 `tools(agent)`。有父代理或能创建子代理的 agent 都挂载一条 `AgentInboxTimeline`。两种身份可以同时存在，收件箱只需一条。

| 身份 | 创建或取得的对象 | 附加工具 |
|---|---|---|
| 持有者 | 自己的 `AgentMailbox` 和 `SubagentManager` | `spawn_agent`、`message_agent` |
| 子代理 | 指向父代理信箱的 `parentMailbox` 和收尾钩子 | `message_agent` |

`AgentScheduler` 订阅 `agent.arrivals` 接收子代理的来信通知，也订阅 `agent.backgroundTaskCompletions` 接收任务完成通知。父代理写给子代理的信由父管理器显式请求运行。

子代理通过 [`onRunEnd`](agent-hooks-and-events.md) 在回到空闲状态之前寄回结果。投递最多尝试三次，两次重试前分别等待 100 毫秒和 200 毫秒。取消信号会继续向上抛出。

## 消息与信箱表

消息只有四种类型：

| 类型 | 谁写 | 什么时候 |
| --- | --- | --- |
| `task` | 父代理的管理器 | 创建子代理时，把任务交下去 |
| `message` | 任意一方 | 通信工具被调用时 |
| `result` | 子代理 | 一轮正常结束，把最终答复交回父代理 |
| `error` | 子代理 | 一轮异常结束（跑满 `maxSteps`、循环出错），把运行时事实交回父代理 |

`task` 的内容是 `Task: …`、`Context: …`、`Expected output: …` 三段，后两段非空才带。任务只出现在这条消息里，系统提示词不含任务字段。

消息落在一张表里：

```kotlin
object AgentMessagesTable : Table("agent_messages") {
    val id = long("id").autoIncrement()
    val seq = long("seq")
    val fromAgent = text("from_agent")
    val toAgent = text("to_agent")
    val type = text("type")
    val content = text("content")
    val atNs = long("at_ns")

    override val primaryKey = PrimaryKey(id)

    init {
        index(false, toAgent, seq)
        index(false, fromAgent, type)
    }
}
```

- `from_agent` / `to_agent` 存 agent id：根持有者是 `chat:{chatId}`，子代理是 `sa-{n}`。主键全局自增，子代理 id 本身就唯一，归属由 `task` 行表达，消息表不需要 `chat_id` 列。
- `insert` 在写入消息的同一事务里从全局时钟领取 `seq`，并返回自增主键。`seq` 是唯一的排序键。
- 按[统一切点规则](context-and-compaction.md#为什么一个切点就够了)，收件箱和收件人的其他时间线共用该 agent 的 `cutoffSeq`。父子两个 agent 各有自己的切点。子代理压缩了自己的历史，不会改变持有者能读到哪些来信。
- `at_ns` 是写入时的墙上时间（Unix 纳秒），不参与排序和切点判断，只用于渲染和排查。`agent_steps` 和 `background_tasks` 也是序号和纳秒时间都留。
- `(from_agent, type)` 索引给「持有者名下的子代理 id」查询用。

子代理的 id 是 `sa-{task 消息的主键}`。写入时 `to_agent` 还写不出来（号就在这一行上），所以先插占位行，拿到主键后回填 `to_agent`，两步在同一个事务里，这就是 `AgentMailboxStore.insertTask`。占位行里 `to_agent` 写空串，同一事务里回填，外面读不到占位值。号来自持久化的自增主键，所以重启后不会撞上旧任务：journal 按 agent id 落盘，同一个 id 会直接继承旧任务的历史。

消息进入上下文时渲染成一条 user 消息：

```text
<agent-message from="sa-417" type="result" at="2026-12-17T19:22:48+08:00">…</agent-message>
```

`from` 是 `parent`（发送方是收信人的父代理）或发送方的 id（`sa-417`）；`at` 是消息的墙上时间，按系统时区写成绝对时间。内容走 `escapeXmlText`，属性走 `escapeXmlAttr`。收件箱时间线要拿到收信人的 `parentId` 才能做这个判断，见「信箱」。

`at` 不用相对时间（「3 分钟前」）：那会让历史消息的文本每次 `snapshot()` 都变，前缀缓存从那条消息往后全部失效。

## 信箱

`AgentMailboxStore` 负责读写信件。`AgentInboxTimeline` 保存收件人近期的来信，冷启动按 `to_agent` 和统一切点恢复。创建子代理时，第一封任务信在分配子代理 ID 时写入。子代理首次恢复就能读到这封信。

后续来信通过收件人的 `Agent.receive()` 进入历史。收件方在自己的历史锁内领号、保存信件并更新内存，释放锁后再通知调度器。投递方无需拿着自己的历史锁等收件人。

| 方向 | 谁能写信 | 谁请求运行 |
|---|---|---|
| 子代理给持有者 | `parentMailbox.post()` 检查发送者属于持有者的子代理集合 | 持有者的调度器订阅 `arrivals`，绕过聊天防抖，不打断当前推理 |
| 持有者给子代理 | `SubagentManager.sendMessage()` 核对子代理 ID，投递期间阻止收件人被淘汰 | 管理器确认写入成功后显式调用收件人的 `requestRun()` |

持有者的子代理集合首次从任务信读出，此后每次创建子代理时追加。若最新一封子代理来信的序号超过持有者的 `handledUpToSeq`，这封信还没有被正常结束的一轮处理完，持有者暂时不能被淘汰。

`arrivals` 只发布新通知。重启后，持有者下一次取快照时可以读到未压缩的来信。休眠的子代理在持有者再次给它发消息时重建，旧通知不会自动触发运行。

## 两边各自看到什么

子代理的上下文只有它自己的世界：

| 来源 | 表 | 说明 |
| --- | --- | --- |
| 收件箱 | `agent_messages` | `to_agent` 是自己的那些行 |
| step journal | `agent_steps` | 自己的 step |
| 后台任务完成记录 | `background_tasks` | 基类调度器自动 `wakeOn` |
| 压缩摘要 | `agent_compactions` | 子代理必配压缩 |

持有者的快照包含自己的收件箱、工作记录以及挂载的业务时间线。主聊天 agent 在启动时从 `chat_timeline` 恢复[聊天历史](chat-timeline.md)，运行时从内存读取。子代理没有这条聊天时间线。

收件箱内部按 `seq` 升序，满足 `Timeline` 的排序要求；跨时间线的序号由全局时钟统一发放。

子代理的来信在持有者眼里是一次性进入历史的消息，不是每轮重新渲染的提示。模型要知道「有哪些子代理、现在什么状态」，靠的是 `spawn_agent` 返回的 `agent_id` 和来往信件。

## 子代理池

子代理和识图会话使用不同的池。子代理的配方声明 `pool = "subagent"`、`evictable = true`、`persistJournal = true`，压缩配置取 `SubagentSpec.compaction`。池子上限取顶层配置 `agentPoolSize.subagent`。

池子超出上限时，按 `lastActiveAt` 淘汰最久未活跃的、空闲的子代理。还在跑、有后台任务、或者正被管理器投递（钉住）的子代理不会被淘汰；子树里还有东西可能跑、或者有信未处理的持有者也不会，它被淘汰时子树一起收。被淘汰的子代理只是从注册表摘出，持有者的子代理 id 集合里仍然留着它的 id。

重建时，各条时间线按子代理自己的切点加载后续记录。

| 状态 | 落在哪 | 重建时 |
| --- | --- | --- |
| step journal | `agent_steps` | `PersistentStepJournal.restore()` 按 agentId 读回 |
| 压缩检查点 | `agent_compactions` | 按 agent ID 恢复摘要和压缩位置 |
| 后台任务记录 | `background_tasks` | `PersistentBackgroundTaskStore` 按 agentId 读回 |
| 收件箱 | `agent_messages` | `AgentInboxTimeline.restore()` 按收件人加载 |
| 已读、已处理位置 | `agent_progress` | 按 agent ID 恢复 |
| 父子关系 | `agent_messages` 的 `task` 行 | 子代理 id 由持有者的管理器查回；父信箱引用由重建它的管理器传进去 |
| 运行期状态（`tempStates`、调度器、协程作用域） | 不落盘 | 重建时为空 |

配方是静态的（模型、工具、`maxSteps` 取当前配置），所以重建时管理器不用记住任何任务字段；持有者再给这个子代理发消息时，`getOrCreate` 按同一配方重新装配就行。

子代理没有结束状态，`agent_steps` 和 `agent_messages` 里的历史只增不减，不做清理。

两个要注意的语义：

- **上限是软的**。`getOrCreate` 先建后淘汰；池子满了而没有空闲的子代理可淘汰时，新子代理照样建出来，池子暂时超出上限，等下一次创建或 `evictIdle()` 再收。
- **id 不能复用**。发号必须来自持久化的自增主键，理由见「消息与信箱表」。

## 工具

持有者有两个工具。深度用尽的子代理只保留 `message_agent`。

| 工具 | 装配给 | 入参 | 返回 | `stillWorking` |
| --- | --- | --- | --- | --- |
| `spawn_agent` | 持有者 | `task_basis`（仅主聊天 agent 必填，子代理不含此参数）、`task`（必填）、`context`、`expected_output` | `{ agent_id }` | 恒为 `true`，持有者继续本回合 |
| `message_agent` | 持有者与子代理 | `to`、`message`、`still_working` | `{ ok }` | 取模型的 `still_working`，默认 `false`：不需要对方回信 |

- `to` 写 `parent`，或持有者某个子代理的 id。顶层 agent 写 `parent` 会报错。
- 两个工具都是 `ToolExecutionLane.SERIAL`，默认不转后台。
- `spawn_agent` 在持有者正在关闭时报错；`message_agent` 在 `to` 不是自己的父代理或子代理、或写库失败时报错。报错时 `stillWorking` 为 `true`：信没送到，这一轮不能当作已经交出去。
- 持有者调 `message_agent(to = 子代理 id)` 时，管理器确保子代理常驻、投信、显式拉起；工具返回 `{ ok }` 时信已经写进表里。
- 没有列出子代理的工具。持有者靠 `spawn_agent` 返回的 `agent_id` 和来往信件记住自己有哪些子代理。
- `still_working = false` 只表示不需要对方回信。循环在同一步的所有工具结果都不要求继续时才收尾，所以同一步里还有 `bash` 这类恒为 true 的工具时，这一轮会接着跑。
- 通信工具不叫 `send_message`：聊天 agent 的工具表里已经有往平台发消息的 `send_message`，而工具按名字索引，重名会互相覆盖。
- 工具描述只写契约：做什么、返回什么。不写「什么时候该委派」这类用法建议（见 AGENTS.md）。
- 子代理的最终答复不经过工具：一轮最后一个 step 的文本自动交回父代理。

### 工具列表拆分

聊天 agent 的 `chatTools` 拆成两组，`SubagentSpec.tools` 只给第一组：

- **共享工具**：`bash`（可转后台，框架自动附带 `kill_task`）、`web_search`、`web_fetch`、MCP 工具。
- **聊天专属工具**：`send_message`、`react_message`、`stay_silent`、`sleep`、`download_attachment`、`read_image`、`ask_about_image`。

子代理拿不到聊天记录，也拿不到任何能对外发言的工具。

- 子代理的工具表里只有 `message_agent` 可以返回 `stillWorking = false`；共享工具和 `kill_task` 恒为 true。回合结算按「最后一条 assistant 有没有工具调用」判断要不要回 result，靠的就是这条不变量：将来给子代理加一个会返回 false 的工具，要先让结算认识它。

## 生命周期

现在把上面的零件串起来。子代理没有「已结束」这个状态，只有三种处境：正在跑、空闲常驻、被淘汰出内存。

**创建**。持有者调 `spawn_agent`。管理器确认自己没有在关闭，`insertTask` 写下任务并拿到新子代理的 id，`addChild` 登记它，在 `subagent` 池里按配方装配子代理（`parentMailbox` 填自己的信箱）和一个基类 `AgentScheduler`，登记关闭回调和否决条件，然后显式拉起第一轮。工具返回 `{ agent_id }`，持有者继续自己的回合。

**运行**。与持有者走同一个 `AgentLoop`。工具、模型、`maxSteps`、后台任务、上下文压缩都是通用机制，没有子代理专用分支。

**一轮结束**。内核给每个带 `parentMailbox` 的 agent 挂了一个 `onRunEnd` 钩子，按运行结果往父代理的信箱投信：`parentMailbox.post(...)`。钩子在运行协程里跑，写完才回到 IDLE。

- `COMPLETED`，最后一条 assistant 没有工具调用：它的文本就是最终答复，投成 `result`。
- `COMPLETED`，最后一条 assistant 没有工具调用、文本为空：投 `error`。
- `COMPLETED`，最后一条 assistant 有工具调用（例如 `message_agent(to = "parent", still_working = false)`）：不投，子代理在等回信。
- `MAX_STEPS`：投 `error`，内容是跑满的步数。
- `FAILED`：投 `error`，内容是循环里抛出的异常（类名与消息）。
- `INTERRUPTED`：只有持有者被关闭会打断子代理，钩子不调，不投。
- `STOPPED` 时不投递。比如发出模型请求前压缩失败或快照刷新次数用尽。

**再唤醒**。持有者调 `message_agent(to = 子代理 id)`。管理器确认这个 id 在自己的子代理集合里，给子代理上钉，确保它常驻（不在就按配方重建），写表，显式拉起，拔钉。子代理在下一个 `snapshot()` 里看到消息，接着原有上下文继续。

**淘汰与重建**。池子满了就淘汰空闲的；持有者被淘汰时子树一起收；持有者再发消息时按同一配方重建，见「子代理池」。

**再开子代理**。子代理的配方里 `subagents` 取持有者的 `SubagentSpec` 减一层深度；深度用完就是 null，它只有 `message_agent`。于是子代理成为持有者时，信箱和管理器由内核照常装配，它自己的子代理往它的信箱里投信。

## 一次完整流转

![创建、回信与再唤醒](images/subagent-message-flow.svg)

```text
t0    [持有者 step N] 模型调用 spawn_agent(task_basis = "assigned", task = "查一下 X 的定价")
      ├─ SubagentManager：持有者正在关闭 → 工具返回错误，结束
      ├─ insertTask(from = chat:C, content = …) → AgentMessage(to = sa-417, …)；mailbox.addChild(sa-417)
      ├─ registry.getOrCreate("sa-417", parentMailbox = 持有者的信箱) { 子代理配方 }
      │     装配 Agent + 基类 AgentScheduler；登记关闭回调
      ├─ scheduler.requestRun(Started)
      └─ 工具返回 { agent_id: "sa-417" }，stillWorking = true → 持有者继续本回合

t0+   [子代理 run #1] snapshot()：收件箱里只有那条 task → 模型调 bash / web_search …

t0+   [持有者] 模型调用 message_agent(to = "sa-417", message = "顺便看下 Y")
      ├─ sa-417 在历史锁内保存信件并更新内存
      ├─ scheduler.requestRun(MessageArrived(id, seq))；子代理正在跑：原因进待跑队列
      │     （若 run #1 后续 step 的 snapshot 已读到它并 COMPLETED 结算，则按已处理位置去重，不再跑 run #2；
      │       若 run #1 最后一个 step 没读到它，则结算后自动拉起 run #2）
      └─ 工具返回 { ok: true }

t1    [子代理 run #2] snapshot() 里多出那条 message → 继续 → 模型不再调用工具，输出最终答复
      ├─ step 落盘
      ├─ onRunEnd(COMPLETED)：parentMailbox.post(from = sa-417, type = result, …)
      └─ 子代理回到 IDLE，留在池子里；持有者的调度器被 arrivals 热流唤醒

t1+   [持有者] 空闲中被唤醒（或本回合结算后续跑）→ snapshot() 把 result 按序号归并进上下文
      └─ 模型调用 message_agent(to = "sa-417", message = "再查下 Z", still_working = false)
           → 持有者本回合收尾；子代理带着原上下文跑下一轮
```

## 配置

```yaml
# 顶层：各池子的常驻上限
agentPoolSize:
  default: 64
  subagent: 64

chats:
  profiles:
    default:
      subagents:
        enabled: true
        # 不写时用 chat 自己的 model
        model: primary
        maxSteps: 32
        # 这棵子树最多有几层子代理；1 表示只有直接子代理
        maxDepth: 1
```

## 提示词

`src/main/resources/prompts/subagent-system.peb.md`，静态模板，不含任务字段（任务作为第一条 `task` 消息进入上下文）。要点：

- 身份：替父 agent 完成一件任务的内部协作者。
- 通道：父 agent 只收到 `message_agent(to = "parent")` 发出的消息，以及一轮结束时的最终答复。
- 不向模型提及聊天平台、群友或外部会话。
