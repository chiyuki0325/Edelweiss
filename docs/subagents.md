# 子代理

> 本文记录 Edelweiss Next 子代理的设计：子代理是什么、谁持有信箱、两边各自看到什么、子代理住在哪里、怎么结束。通用 `Agent` / `AgentRegistry` / `AgentScheduler` 见 [agent-scheduling.md](agent-scheduling.md) 与 `agent` 包 README；上下文压缩见 [context-and-compaction.md](context-and-compaction.md)；同构的能力「后台任务」见 [background-tasks.md](background-tasks.md)。

## 子代理是什么

主 agent 有时要把一件活交给别人做：任务要调很多次工具、中间产物很占上下文，留在主对话里会把聊天记录挤掉。子代理就是替它干这件事的独立 agent：有自己的上下文、自己的工具、自己的执行循环，看不到聊天记录，也没有任何对外发言的工具。

它和主 agent 跑的是同一个 `AgentLoop`，区别只在配方：不同的 agent id、不同的工具列表、不同的系统提示词。它从被唤醒到回到空闲叫一轮；一轮里可以跑很多个 step。

旧版 Edelweiss 的子代理要显式调用 `finalize_subagent` 才算结束，没调就一直占着名额。Codex multi-agent v2 不是这样：一轮跑完就算交回了结果，线程继续留在后台，之后还能接着给它派活。这里照 v2 的做法。

**「能开子代理」是一种能力。** 它和「能跑后台任务」一样写在配方里，由内核装配。配方里配了它的 agent，内核给它一个私有的信箱和子代理管理器，并自动附上通信工具。所以子代理不专属于聊天：今天只有聊天 agent 配了它，以后任何 agent 都能配，包括子代理自己。

## 组成

先约定三个称呼。**持有者**是配方里配了子代理能力的 agent，它拥有自己的信箱和子代理管理器。**父代理**是一个子代理的创建者。**子代理**是被创建出来的 agent。顶层 agent 是持有者但没有父代理；聊天里它就是主 agent。

`agent` 包里新增三样东西：

- **收件箱的读写 `AgentMailboxStore`**：每个 agent 一个收件箱，就是 `agent_messages` 表里 `to_agent` 等于它 id 的那些行；收件箱时间线按 agent id 从这里取。
- **信箱 `AgentMailbox`**：一个持有者一个，是往持有者收件箱投信的入口。子代理拿到的是这个对象的引用；持有者手里是子代理的 id。子代理自己也能开子代理时，它就成为持有者，有自己的信箱。信箱的树和 agent 的树同形。
- **子代理管理器 `SubagentManager`**：一个持有者一个。持有信箱、子代理的 id、每个常驻子代理的调度器；装配通信工具；创建子代理；持有者被关闭时连同子树一起收。

![持有者与子代理的对象归属和数据流](images/subagent-architecture.svg)

## `agent` 包要改的地方

**配方里的能力字段。** 参照 `backgroundThreshold`：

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
    var inbox: CompactableTimeline? = null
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
- `hasActiveChildren` 为 true 的情形：常驻的子代理还在跑、有后台任务、它的子树里有人活动，或者自己的信箱里还有没被读过的信。
- 关闭回调的用处：注册表淘汰或移除一个 agent 时，持有它调度器的管理器从这里得知，然后关掉那个调度器，并注销它在这个 agent 上登记的回调。
- `subagents.close()` 收子树：先关每个常驻子代理的调度器，再 `registry.remove(childId)`，由注册表摘除并关闭它，它自己的管理器接着收它的子树。注册表只有 `remove(id)` 会摘掉条目；只关不摘的话，已关闭的实例会留在映射里，下一次 `getOrCreate` 拿到它，池子计数也不降。
- 管理器不用锁。`closed` 是原子标记，常驻子代理放在并发映射里；创建和投递结束时复查 `closed`，期间被关闭就自己收拾：关调度器、`registry.remove(childId)`。关闭回调也不取锁。注册表的 `getOrCreate` 和 `remove` 会同步触发别的 agent 的关闭回调，持锁调用注册表会把两把管理器的锁按相反顺序叠起来。
- 这些属性由注册表在 `createAgent` 里设置；信箱和管理器在调用配方的 `tools(agent)` 之前就位，工具工厂因此拿得到 `agent.subagents`。

**`AgentRegistry` 按配方装配。** `createAgent` 里做这几件事：

- 构造参数多一个 `mailboxStore: AgentMailboxStore?`。
- `parentMailbox != null` 或 `spec.subagents != null`：外部时间线加 `mailboxStore.inbox(id, parentMailbox?.ownerId)`。
- `spec.subagents` 非空：创建信箱和管理器，工具附 `spawn_agent` 和 `message_agent`，`arrivals` 取 `subagents.mailbox.arrivals`。
- `parentMailbox != null`：工具附 `message_agent`，挂上回合结算的 `onRunEnd` 钩子（见「生命周期」）。
- 子代理由管理器调 `getOrCreate(id, parentMailbox) { 子代理配方 }` 创建，落在 `subagent` 池里。

**基类调度器自动订阅来信。** `AgentScheduler` 初始化时已经 `wakeOn(agent.backgroundTaskCompletions)`，再加一句 `wakeOn(agent.arrivals)`。`arrivals` 是持有者自己的信箱收到的信，来自它的子代理；没有子代理时为空。父代理发给子代理的信由父管理器显式拉起（见「信箱」）。

**`AgentHook` 多一个收尾切点。** `suspend fun onRunEnd(result: RunResult) {}`：运行收尾时、状态切回 IDLE 之前，在运行协程里调用。正常收尾、跑满 `maxSteps`、循环出错都会调；被打断或取消时不调。`RunResult` 多一个 `error`，`FAILED` 时是循环里抛出的异常；`AgentLoop` 的 catch 分支把异常放进 `RunResult` 再调钩子。

回合结算挂在这个切点上，写完信才回到 IDLE。同一轮的结果因此先于下一轮的消息进父信箱；结算期间子代理也不空闲，持有者不会在这个间隙里淘汰它。

钩子抛出的异常由 `AgentLoop` 记日志后忽略。所以结算的写库失败要在钩子里自己重试（3 次，间隔递增）；仍失败就记 error 日志，日志里带上最终答复原文。

**池子。** 现在所有 `evictable` 的 agent 共用一个 `maxEvictable`；改成按池子分别设上限，agent 在配方里声明自己属于哪个池子：

```kotlin
class AgentRegistry(
    // ...
    /** 池子名 -> 可淘汰 agent 的常驻上限。 */
    private val pools: Map<String, Int> = mapOf(DEFAULT_POOL to DEFAULT_MAX_EVICTABLE),
)

data class AgentSpec(
    // ...
    val evictable: Boolean = false,
    /** 所属池子；evictable = true 时受该池子的上限约束。 */
    val pool: String = DEFAULT_POOL,
)
```

淘汰按池子算：`evictOverflow` 只数同一个池子里的可淘汰 agent。识图会话留在默认池，子代理用 `subagent` 池。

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
    val atMs = long("at_ms")

    override val primaryKey = PrimaryKey(id)

    init {
        index(false, toAgent, seq)
        index(false, fromAgent, type)
    }
}
```

- `from_agent` / `to_agent` 存 agent id：根持有者是 `chat:{chatId}`，子代理是 `sa-{n}`。主键全局自增，子代理 id 本身就唯一，归属由 `task` 行表达，消息表不需要 `chat_id` 列。
- 仓库层与 `BackgroundTaskRepository` 对称：`insert` 在同一事务里从全局时钟领取 `seq` 并返回自增主键，`loadAfter(toAgent, cursor)` 按序号游标读。游标不进表：按 `to_agent` 存在内存里，压缩检查点落盘或冷启动恢复时推进，和 `PersistentBackgroundTaskStore` 一样。
- `seq` 与 `TimelineCursor` 的单值序号对齐，是唯一的排序键。
- `at_ms` 是写入时的墙上时间，不参与排序和游标，只用于渲染和排查。`agent_steps` 和 `background_tasks` 也是序号和毫秒时间都留。
- `(from_agent, type)` 索引给「持有者名下的子代理 id」查询用。
- 新表加进 `openDatabase` 的 `SchemaUtils.create` 列表；`SchemaMigrator` 只迁移旧结构，不用动。

子代理的 id 是 `sa-{task 消息的主键}`。写入时 `to_agent` 还写不出来（号就在这一行上），所以先插占位行，拿到主键后回填 `to_agent`，两步在同一个事务里，这就是 `AgentMailboxStore.insertTask`。占位行里 `to_agent` 写空串，同一事务里回填，外面读不到占位值。号来自持久化的自增主键，所以重启后不会撞上旧任务：journal 按 agent id 落盘，同一个 id 会直接继承旧任务的历史。

消息进入上下文时渲染成一条 user 消息：

```text
<agent-message from="sa-417" type="result" at="2026-12-17T19:22:48+08:00">…</agent-message>
```

`from` 是 `parent`（发送方是收信人的父代理）或发送方的 id（`sa-417`）；`at` 是消息的墙上时间，按系统时区写成绝对时间。内容走 `escapeXmlText`，属性走 `escapeXmlAttr`。收件箱时间线要拿到收信人的 `parentId` 才能做这个判断，见「信箱」。

`at` 不用相对时间（「3 分钟前」）：那会让历史消息的文本每次 `snapshot()` 都变，前缀缓存从那条消息往后全部失效。

## 信箱

收件箱按 `to_agent` 读，是表的性质。每个 agent 恰好一个收件箱：

```kotlin
interface AgentMailboxStore {
    /** 写一行并返回；seq 由全局时钟在同一事务里发放。 */
    suspend fun insert(from: String, to: String, type: AgentMessageType, content: String): AgentMessage

    /** 写 task 行：先插占位行拿到主键，回填 to_agent，同一事务；返回新子代理的 id。 */
    suspend fun insertTask(from: String, content: String): String

    /** 某个 agent 的收件箱时间线；parentId 是它的父代理，渲染 from 时用。 */
    fun inbox(agentId: String, parentId: String?): CompactableTimeline

    /** 某个持有者名下的子代理 id：from_agent = ownerId 且 type = task 的那些 to_agent。 */
    suspend fun childIds(ownerId: String): Set<String>
}
```

信箱是往持有者收件箱投信的入口：

```kotlin
class AgentMailbox internal constructor(
    val ownerId: String,
    private val store: AgentMailboxStore,
) {
    /** 发给持有者的新消息，replay = 0；持有者的调度器订阅它。 */
    val arrivals: Flow<AgentMessage>

    /** 持有者名下的子代理 id；第一次调用时读库，之后常驻内存。 */
    suspend fun childIds(): Set<String>

    /** 登记一个新子代理；写在 task 行之后。 */
    fun addChild(childId: String)

    /** 是否有写进来还没被持有者 COMPLETED 运行读完的信；为 true 时持有者不可淘汰。 */
    val hasUnreadArrivals: Boolean

    /** 持有者以 COMPLETED 结算一轮后推进已读水位（闭区间）。 */
    fun markReadUpTo(seq: Long)

    /** 投一封信给持有者；from 必须是持有者的某个子代理。先写表，再发热流。 */
    suspend fun post(from: String, type: AgentMessageType, content: String): AgentMessage
}
```

- **一个 agent 一个收件箱**。时间线从 `AgentMailboxStore` 按 agent id 取，信箱对象不持有收件箱，所以既是子代理又是持有者的 agent 也只有一条收件箱时间线。同一个 `AgentContext` 里两条同 key 的时间线会在构造时直接失败。
- **只认自己这一家**。`post` 校验 `from` 在持有者的子代理 id 集合里，否则拒绝。集合是 `from_agent = ownerId 且 type = 'task'` 的那些 `to_agent`，第一次用到时读一次库，之后常驻内存，创建子代理时由 `addChild` 追加。`getOrCreate` 是同步函数，装配时不能读库，所以集合是惰性加载的。
- **没读过的信**。`post` 写完表后推进 `latestPostedSeq`，持有者以 `COMPLETED` 结算一轮时按该轮已完成 step 见到的收件箱水位推进已读水位。`latestPostedSeq > settledReadSeq` 时持有者不可淘汰：子代理把 result 写进信箱到持有者真正读完并结算之间，持有者不会在间隙里被淘汰，也不会在多步运行顺带读完后永久泄漏未读状态。
- **落盘接口在 `agent` 包**。`AgentMailboxStore` 的实现用 `database` 里的仓库，和 `BackgroundTaskStore` 一样。

**数据面**是 `inbox(agentId, parentId)`：把 `to_agent` 等于这个 id 的行包成 `AppendOnlyTimeline`（key 为 `agent_messages`），作为外部时间线交给 `AgentContext`。它只读，不 flush，也不记「已投递」：`snapshot()` 每次取最新，序号不小于快照占号的消息自然落到下一个 step。游标按 `to_agent` 存在内存里，随压缩检查点推进。

**调度面**分两个方向，责任各归各的：

- **子代理 → 持有者**。发送方只有信箱引用，所以 `post` 写完表就往 `arrivals` 上发；持有者的调度器订阅了它，被唤醒后一定读得到这条消息。持有者正在跑时，调度器把带 `seq` 的原因排进待跑队列：如果本轮后续 step 已经读到并正常结算（`COMPLETED`），结算时按时间线水位清掉该原因，不再空跑一轮；若本轮最后一个 step 没来得及读到（或本轮异常/打断/跑满步数结束），结算后再跑一轮。聊天里的根持有者也一样：来信直接提交运行，绕过防抖，不打断正在跑的那一轮。
- **持有者 → 子代理**。管理器的 `spawn_agent` 和 `message_agent` 走同一条路：给子代理上钉 → 确保常驻并有调度器（不在内存就按配方重建）→ 写表 → `scheduler.requestRun(...)` → 拔钉。钉住的子代理不可淘汰（`addCloseGuard`），所以写表和拉起之间不会被淘汰。

热流是 replay = 0 的，不为后来的订阅者重放。「有人跑」靠的是上面两条责任：

- 子代理只在持有者常驻时运行：持有者被关闭或淘汰时子树一起收；子树里还有东西可能跑、或者有信没读过时，持有者不可淘汰。
- 进程重启后只有根持有者被应用重建，子树是休眠的。根的收件箱在它下一轮被读到；休眠子代理的残留消息在根再发消息、它被重建时读到。不做跨重启恢复：没有人会为残留消息主动拉起谁。

## 两边各自看到什么

子代理的上下文只有它自己的世界：

| 来源 | 表 | 说明 |
| --- | --- | --- |
| 收件箱 | `agent_messages` | `to_agent` 是自己的那些行 |
| step journal | `agent_steps` | 自己的 step |
| 后台任务完成记录 | `background_tasks` | 基类调度器自动 `wakeOn` |
| 压缩摘要 | `agent_compactions` | 子代理必配压缩 |

持有者的上下文多一条自己的收件箱时间线（子代理的来信），与它的业务时间线、自己的 journal 一起做 k 路归并。聊天 agent 的业务时间线是 `chat_events`；子代理没有这一条。

收件箱内部按 `seq` 升序，满足 `ExternalTimeline` 的排序要求；跨时间线的序号由全局时钟统一发放。

子代理的来信在持有者眼里是一次性进入历史的消息，不是每轮重新渲染的提示。模型要知道「有哪些子代理、现在什么状态」，靠的是 `spawn_agent` 返回的 `agent_id` 和来往信件。

## 子代理池

子代理的配方声明 `pool = "subagent"`、`evictable = true`、`persistJournal = true`，压缩配置取 `SubagentSpec.compaction`。池子上限取顶层配置 `agentPoolSize.subagent`。

池子超出上限时，按 `lastActiveAt` 淘汰最久未活跃的、空闲的子代理。还在跑、有后台任务、或者正被管理器投递（钉住）的子代理不会被淘汰；子树里还有东西可能跑、或者有信没读过的持有者也不会，它被淘汰时子树一起收。被淘汰的子代理只是从注册表摘出，持有者的子代理 id 集合里仍然留着它的 id。

淘汰之后还能无损重建，因为子代理的上下文全部在盘上：

| 状态 | 落在哪 | 重建时 |
| --- | --- | --- |
| step journal | `agent_steps` | `PersistentStepJournal.restore()` 按 agentId 读回 |
| 压缩检查点与各时间线游标 | `agent_compactions` | `AgentContext.restore()` 分发给每条时间线 |
| 后台任务记录 | `background_tasks` | `PersistentBackgroundTaskStore` 按 agentId 读回 |
| 收件箱 | `agent_messages` | `mailboxStore.inbox(id, parentId)` 按 `to_agent` 读回 |
| 父子关系 | `agent_messages` 的 `task` 行 | 子代理 id 由持有者的管理器查回；父信箱引用由重建它的管理器传进去 |
| 运行期状态（`tempStates`、调度器、协程作用域） | 不落盘 | 重建时为空 |

配方是静态的（模型、工具、`maxSteps` 取当前配置），所以重建时管理器不用记住任何任务字段；持有者再给这个子代理发消息时，`getOrCreate` 按同一配方重新装配就行。

子代理没有结束状态，`agent_steps` 和 `agent_messages` 里的历史只增不减，不做清理。

两个要注意的语义：

- **上限是软的**。`getOrCreate` 先建后淘汰；池子满了而没有空闲的子代理可淘汰时，新子代理照样建出来，池子暂时超出上限，等下一次创建或 `evictIdle()` 再收。
- **id 不能复用**。发号必须来自持久化的自增主键，理由见「消息与信箱表」。

## 工具

两个工具，没有 finalize。谁拿到哪个由内核决定：持有者两个都有；子代理只有 `message_agent`。

| 工具 | 装配给 | 入参 | 返回 | `stillWorking` |
| --- | --- | --- | --- | --- |
| `spawn_agent` | 持有者 | `task`（必填）、`context`、`expected_output` | `{ agent_id }` | 恒为 `true`，持有者继续本回合 |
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
- **聊天专属工具**：`send_message`、`react_message`、`stay_silent`、`enter_focus`、`sleep`、`download_attachment`、`read_image`、`ask_about_image`。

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
- `STOPPED`：子代理必须配压缩，不会出现。

**再唤醒**。持有者调 `message_agent(to = 子代理 id)`。管理器确认这个 id 在自己的子代理集合里，给子代理上钉，确保它常驻（不在就按配方重建），写表，显式拉起，拔钉。子代理在下一个 `snapshot()` 里看到消息，接着原有上下文继续。

**淘汰与重建**。池子满了就淘汰空闲的；持有者被淘汰时子树一起收；持有者再发消息时按同一配方重建，见「子代理池」。

**再开子代理**。子代理的配方里 `subagents` 取持有者的 `SubagentSpec` 减一层深度；深度用完就是 null，它只有 `message_agent`。于是子代理成为持有者时，信箱和管理器由内核照常装配，它自己的子代理往它的信箱里投信。

## 一次完整流转

![创建、回信与再唤醒](images/subagent-message-flow.svg)

```text
t0    [持有者 step N] 模型调用 spawn_agent(task = "查一下 X 的定价")
      ├─ SubagentManager：持有者正在关闭 → 工具返回错误，结束
      ├─ insertTask(from = chat:C, content = …) → sa-417；mailbox.addChild(sa-417)
      ├─ registry.getOrCreate("sa-417", parentMailbox = 持有者的信箱) { 子代理配方 }
      │     装配 Agent + 基类 AgentScheduler；登记关闭回调
      ├─ scheduler.requestRun(Started)
      └─ 工具返回 { agent_id: "sa-417" }，stillWorking = true → 持有者继续本回合

t0+   [子代理 run #1] snapshot()：收件箱里只有那条 task → 模型调 bash / web_search …

t0+   [持有者] 模型调用 message_agent(to = "sa-417", message = "顺便看下 Y")
      ├─ INSERT agent_messages(type = message, to_agent = sa-417)
      ├─ scheduler.requestRun(MessageArrived(id, seq))；子代理正在跑：原因进待跑队列
      │     （若 run #1 后续 step 的 snapshot 已读到它并 COMPLETED 结算，则按水位去重，不再跑 run #2；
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
