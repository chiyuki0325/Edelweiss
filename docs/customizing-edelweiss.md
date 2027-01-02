# 自定义 Edelweiss

本文假设你已经把 Edelweiss 跑起来，完成了平台接入、模型配置与基础的多模态设置。如果你还没完成部署，请先参考 [部署 Edelweiss](deploying-edelweiss.md) 与 [config.example.yaml](../config.example.yaml)。

在 Edelweiss 里，每个群聊或私聊对应 `config.yaml` 中 `chats` 下的一条配置（下文简称 chat）。定制一个 chat 的行为，改动分布在三个位置：

```text
工作目录
├─ config.yaml                配置文件（也可通过环境变量 EDELWEISS_CONFIG 指定）
│   ├─ models / mcpServers    可复用的模型与 MCP 服务定义
│   └─ chats                  每个 chat 的人设名、拟人化、工具、节奏、工作区与覆盖目录
├─ prompts/                   默认提示词覆盖目录（每个 chat 可用 promptOverrideDir 单独指定）
└─ <workspace>                agent 执行命令和读写文件的工作区（本机或容器/远程环境）
    └─ skills/                工作区内的 Skill 目录（位置由 chat.skills.folders 指定）
```

大多数配置与文件都在启动时读取一次，修改后需要重启 Edelweiss 生效。

---

## 1. 多群复用配置：`profiles`、`entries` 与 `use`

如果你同时接入了多个群，或者要为不同群切换人设、工具集和模型，直接复制整段配置很快就会难以维护。Edelweiss 在 `models`、`chats` 和 `mcpServers` 三个顶层区块都支持 `profiles` / `entries` / `use` 结构：

```yaml
chats:
  profiles:
    base:
      model: primary
      nicknameOverride:
        "10001": 小明
    quiet:
      debounce:
        initialDelayMs: 10_000

  entries:
    "telegram:-1001234567890":
      use: [base, quiet]
      identityName: "雪绒花"
      nicknameOverride:
        "10002": 小红
```

合并规则只有三条：

1. `use` 数组按顺序合并，靠后的 profile 覆盖靠前的；
2. entry 自身写的字段最后合并，覆盖所有 profile；
3. 对象字段（如 `nicknameOverride`、`tools`、`humanLikeness`）会**递归合并**，列表与标量（如 `blockedUserIds`、`mcp_servers`、字符串、数字）会**整体替换**。

不需要复用时，也可以跳过 `profiles` / `entries`，直接把 `chats` 写成平铺的键值映射。配置文件里同时支持环境变量占位（`${ENV_VAR}`）和数字下划线（如 `128_000`、`5_000`）。

---

## 2. 自定义提示词与人设

### 内置了哪些提示词

Edelweiss 的所有内置提示词都打包在仓库的 [src/main/resources/prompts/](../src/main/resources/prompts/) 目录下，使用 [Pebble](https://pebbletemplates.io/) 模板语法编写。动手修改前，先了解系统里有哪些提示词、各自负责什么。

#### 主系统提示词（会话启动时渲染一次）

主系统提示词的入口文件是 `primary-system.peb.md`。它在装配 agent 时渲染一次，整个会话生命周期内保持不变（群名、群 ID 等动态信息放在会话头部，不写死在系统提示词里）。

它开头写着 `You are {{ identityName }}.`，中间通过 `{% include %}` 拼装出几个独立子模块：

| 文件名 | 作用 |
|---|---|
| `primary-system.peb.md` | 主系统提示词入口，包含知识截止日期提醒、聊天 XML 格式说明、工具调用与发言礼仪等 |
| `primary-workspace.peb.md` | 工作区、软件安装与 `scratchpad` 临时目录使用规范 |
| `primary-disclosure.md` | 上下文信息披露边界 |
| `primary-content-policy.md` | 内容策略 |
| `primary-naturalness.peb.md` | 拟人化写作总入口：先引入 `primary-naturalness/shared.peb.md`，再按 `modelName`（小写匹配）引入对应模型家族的专项校准（`Model calibration`） |
| `primary-naturalness/*.peb.md` | 通用与分模型自然度片段：`shared`、`claude`、`deepseek`、`gemini`、`glm`、`gpt`、`kimi`、`minimax` |
| `skills.peb.md` | 可用 Skill 清单的渲染模板（仅当扫描到至少一个 Skill 时引入） |
| `IDENTITY.md` | 角色设定与身份说明（内置版本只有一句占位文本 `To be filled by O.E.M.`，最常被替换） |

`primary-system.peb.md` 及其所有 `include` 子模板可用的变量：

| 变量名 | 类型与说明 |
|---|---|
| `identityName` | 字符串，来自 `chat.identityName`（默认 `"Edelweiss"`） |
| `modelName` | 字符串，该 chat 对应模型的 `models.<key>.model` 名称 |
| `currentChannel` | 字符串，平台前缀（如 `"telegram"`、`"onebot"`、`"qqbot"`） |
| `tools` | `Map<String, Boolean>`，已装配的工具名映射到 `true`，可用 `{% if tools.react_message %}` 判断工具是否启用 |
| `scratchpad` | 字符串，工作区临时目录路径（已去掉末尾 `/`） |
| `skillsRoots` | 列表，按优先级从低到高排列的 skills 根目录在工作区里的绝对路径 |
| `skills` | 列表，每项包含 `name`、`description`、`path` |

#### 其他入口提示词

除了主系统提示词，Edelweiss 还内置了以下几个独立入口模板：

| 文件名 | 渲染时机 | 可用变量 |
|---|---|---|
| `primary-trailing.peb.md` | 主聊天每步请求的尾部提示词，不写入 Session | `timeNow`、`isMentioned`、`isReplied`、`taskCompleted`、`mailReceived` |
| `compaction-trailing.peb.md` | 手动和自动压缩共用的摘要指令 | 无 |
| `subagent-system.peb.md` | 创建子代理时的系统提示词 | `scratchpad`、`skillsRoots`、`skills` |
| `image-to-text-system.peb.md`<br>`static-sticker-to-text-system.peb.md`<br>`static-emoji-to-text-system.peb.md` | 静图、静态贴纸、静态自定义表情的描述提示词 | `detail`（`"low"` / `"high"`）、`stickerSetName`、`fallbackEmoji` |
| `animation-to-text-system.peb.md`<br>`animated-sticker-to-text-system.peb.md`<br>`animated-emoji-to-text-system.peb.md` | 动图、动态贴纸、动态自定义表情的描述提示词 | `frameCount`、`duration`、`frameTimestamps`、`stickerSetName`、`fallbackEmoji` |

### 提示词覆盖机制

上面列出的每一个文件都可以在不改动源码的情况下被替换。（Pebble 渲染时已关闭 HTML 自动转义，Markdown 和 XML 标签会原样输出。）

每个 chat 可以通过 `promptOverrideDir` 指定自己的覆盖目录（相对于工作目录）；不写时默认是 `./prompts`。渲染任何模板时，查找顺序固定为两级：

```text
该 chat 的 promptOverrideDir（未配置时为 ./prompts）  →  内置提示词
```

入口模板通过 `{% include "xxx" %}` 引入的子文件也走同一套顺序。因此你可以只覆盖其中一个片段（比如只放一个 `IDENTITY.md` 或 `primary-workspace.peb.md`），其余部分继续使用内置模板。

> **注意**：`promptOverrideDir` 只有上述两级查找。如果某个 chat 显式配置了 `promptOverrideDir: ./prompts/my-chat`，它**不会**再回退到 `./prompts/`；这个 chat 需要的自定义文件要直接放进 `./prompts/my-chat/` 里。

### 快速定制人设与按群分流

只定制名字和人设，不需要动整个系统提示词：

1. 在 `config.yaml` 的 chat 配置里设置 `identityName`。
2. 在工作目录下创建 `./prompts/IDENTITY.md`，写入角色设定、说话口吻或背景信息。
3. 重启 Edelweiss。

如果需要给不同群设置不同的人设或提示词，用 `promptOverrideDir` 挂载各自的目录即可：

```yaml
chats:
  entries:
    "telegram:-1001111111111":
      use: [default]
      identityName: "Edelweiss"
      promptOverrideDir: ./prompts/group-a

    "telegram:-1002222222222":
      use: [default]
      identityName: "Snowdrop"
      promptOverrideDir: ./prompts/group-b
```

然后在 `./prompts/group-a/IDENTITY.md` 和 `./prompts/group-b/IDENTITY.md` 分别写入各自的人设。

### 处理人设与内置自然度校准的冲突

从前面的主系统提示词结构可以看到，在引入 `IDENTITY.md` 之前，系统会先引入 `primary-naturalness.peb.md`（包括 `shared.peb.md` 与对应模型的 `Model calibration` 片段）。这些内置片段会约束标点使用、语气词、句式收束方式以及人设特征的表现频率。

如果你的 `IDENTITY.md` 里写了明确的说话习惯——例如固定使用某种标点（省略号、句号）、特定语气词、颜文字或更鲜明的角色口吻——它们可能会与内置的 `Model calibration` 规则相互冲突，导致模型「忘掉」人设里的习惯。

遇到这种情况时，利用上面的局部覆盖机制按需调整即可，不需要重写整个 `primary-system.peb.md`：

- **调整单个模型的校准**：把内置的 `primary-naturalness/<模型>.peb.md` 复制到你的提示词覆盖目录（如 `./prompts/primary-naturalness/deepseek.peb.md`），删改与人设冲突的条目。
- **调整通用规则**：覆盖 `primary-naturalness/shared.peb.md`。
- **完全自管或关闭内置校准**：直接覆盖 `primary-naturalness.peb.md`（例如只保留自己需要的规则，或留空）。

同时也要留意下一节的 `humanLikeness` 运行时检测（例如 `trailingPeriod`、`denseClausePunctuation`、`newline` 等），如果和人设习惯冲突，一并关掉对应开关。

---

## 3. 拟人化写作控制与群聊规则

### 拟人化写作控制（`humanLikeness`）

不同模型在群聊里往往带有明显的「AI 腔」或特定口癖。除了在 `primary-naturalness/` 里通过提示词引导，Edelweiss 还提供运行时的写作控制（配置在 `chat.humanLikeness` 下，内置开关默认开启，用户脚本按需选用）：

```yaml
chats:
  profiles:
    default:
      humanLikeness:
        # 发送前硬拦截（不合适会退回草稿让模型改写；本轮有受托工作时跳过，单次运行最多拦截一次）
        rejectDefensiveWriting: true   # 命中关键字时调用顶层 systemOne 审查防御性写作

        # 发送后软反馈（记录最近发言，下次观察末尾以 developer 消息追加 <human-likeness> 提醒）
        trailingPeriod: true           # 句尾句号（。或单个 .，排除省略号）
        denseClausePunctuation: true   # 短句（≤32 字符）内密集分句标点
        multipleMarkdownBold: true     # 单条消息出现多处 **加粗** / __加粗__
        markdownList: true             # Markdown 列表
        markdownHeader: true           # Markdown 标题
        newline: true                  # 换行符

        # 人设词超频提醒：最新消息使用了该词，且近 5 条累计达到指定次数时提醒
        reducePersonaWords:
          棉花: 2
          爪子: 2
```

其中 `rejectDefensiveWriting` 依赖顶层的 `systemOne` 分类接口；如果未配置顶层 `systemOne`，这一项会自动不生效：

```yaml
systemOne:
  apiKey: "${SYSTEM_ONE_API_KEY}"
  endpoint: "https://api.typesafe.ai/v1/systemone"
  model: "jev-latest"
  threshold: 0.55
  timeoutMs: 5_000
  # proxy: "socks5://127.0.0.1:1080"
```

内置软反馈只提醒最近一次成功发送的消息中出现的特征，频次按最近 5 条成功发送的消息统计。例如，发完「晚安。」再发「好」，不会因为上一条的句号再次收到提醒。

如果你的群聊偏技术讨论、经常需要发多行列表或严谨说明，可以把 `markdownList`、`newline`、`multipleMarkdownBold` 等软反馈按需关掉。

### 用 JavaScript 给近期发言提供软反馈

UserScript 是一个定义了 `assess(messages)` 的 JavaScript 文件。每个聊天可单独选择脚本，默认列表为空。启用后，主程序把这个聊天最近 5 条成功发送的文字及附带信息交给 JS Bridge，一次调用执行所选的全部脚本。脚本不触发额外的模型请求。

```text
send_message 成功 → 该聊天的最近发言 → JS Bridge 执行 assess
                                             ↓
下次观察末尾追加 developer 消息 ← human-likeness 收集反馈
```

先配置顶层 `jsBridge` 并启动 [JS Bridge](telegram-adapter.md#运行)。仅使用脚本时无需 Telegram 凭据。启用脚本不会关闭 System One 审查。

从旧版升级时，请从聊天和配置模板的 `humanLikeness` 中删除 `rejectQueshi`、`rejectConcession` 和 `rejectRigidContrast`，即使设为 `false` 也要删除，否则配置校验会失败。若希望继续收到相关提醒，可分别选用以下三个脚本。

```yaml
humanLikeness:
  userScripts: [agreement, concession, rhetorical-contrast]
```

[预置脚本](../js-bridge/userscripts/)只在最新一条发言也命中时提醒，并跳过有受托工作的发言。

| 脚本 | 最近发言中的触发条件 |
|---|---|
| `agreement` | 两次以附和开头的无附件短回复，句中确认事实的「确实」不计 |
| `concession` | 两次独立成句的「我认」「认栽」等让步 |
| `rhetorical-contrast` | 两次使用「这哪是……这是……」「哪里是……分明是……」等对比，跳过部分引号内的引用 |
| `repeated-opening` | 两次相同的常见起手式，或三次相同的中文短开场 |
| `repeated-ending` | 不同正文两次使用相同的常见收尾，或三次以相同的五个汉字结尾 |
| `defensive-writing` | 两条发言在末句追加「但这不代表」「单凭……还分不清」等限定，不同句式可累计 |

`defensive-writing` 只做本地软反馈。若只想用它提醒反复叠甲，可将 `rejectDefensiveWriting` 设为 `false`。这也会关闭 System One 对无人要求的纠正的审查。

#### 编写自己的规则

在桥接端的 `js-bridge/userscripts/` 下创建文件，例如 `example.js`。文件名只用英文字母、数字、下划线和连字符。在 `userScripts` 列表中写 `example`。修改脚本后重启桥接端，修改聊天配置后重启主程序。

```js
function assess(messages) {
    const recent = messages.slice(-3);
    if (recent.length === 3 && recent.every(m => !m.hasAssignedWork && m.text.startsWith("这么一看"))) {
        return "你最近几次开场很相似。看到有趣的内容也可以只贴个表情。";
    }
}
```

`messages` 按从旧到新排列，包含刚发出的消息。每项有原文 `text`、是否有受托工作 `hasAssignedWork`、是否带附件 `hasAttachments` 和回复目标 `replyToMessageId`（没有时为 `null`）。脚本同步返回给模型看的反馈字符串，或返回 `undefined`。最新一次发送产生的脚本反馈随下一步模型请求送出。请求前刷新快照会保留这批反馈。[查询命中和反馈记录](../src/main/kotlin/database/README.md#存储边界)。内置格式提醒仍按原窗口统计。

脚本在同一 Worker 内逐个执行，每次都有新的 `node:vm` 上下文。只加载自己信任且审阅过的本地代码。脚本可以看到消息原文，返回文字会进入模型提示词。脚本超时或报错时查看桥接端日志，已发出的消息仍算发送成功。

### 昵称覆盖与屏蔽用户

- `nicknameOverride`：把指定平台用户 ID 映射为自定义昵称，渲染上下文时优先显示。因为是对象字段，profile 和 entry 里的映射会按用户 ID 自动合并。
- `blockedUserIds`：屏蔽指定平台原始 ID。被屏蔽用户的消息在入站时脱敏成占位，编辑和表态直接丢弃，正在输入状态也不会延长防抖等待。

```yaml
chats:
  entries:
    "telegram:-1001234567890":
      use: [default]
      nicknameOverride:
        "8682431206": 小冰猫
      blockedUserIds:
        - "999999999"
```

### 对话节奏与上下文管理

聊天配置决定何时唤醒 agent，以及压缩时保留多少近期原文。模型配置决定请求的安全输入上限。

| 聊天配置 | 默认值 | 作用 |
| --- | --- | --- |
| `debounce.initialDelayMs` | 5,000 | 收到第一条普通消息后等待的毫秒数 |
| `debounce.typingExtendMs` | 5,000 | 等待期间收到新消息、本批消息的编辑或输入活动时延长等待 |
| `debounce.maxDelayMs` | 30,000 | 这一批消息最多等待的毫秒数 |
| `debounce.typingExemptUsers` | 空列表 | 忽略指定用户的输入状态 |
| `compaction.maxContextTokens` | 200,000 | 整次请求的逻辑窗口，超过时启动后台压缩 |
| `compaction.workingWindowTokens` | 8,000 | 压缩时为近期原文保留的预算 |

在线时，提及机器人、回复机器人和关联频道发帖会直接就绪。防抖控制下一次运行何时开始。新消息一进入调度器就可能使当前推理的输出失效，详见[输出采纳](session.md#输出采纳)。

启用压缩时，模型的 `contextWindowTokens` 乘以 `effectiveContextWindowPercent`（默认 80%）得到安全输入上限。超过上限后，主请求等待压缩完成并重新检查预算。主请求和摘要请求共用这个上限。

例如，物理窗口为 1,000,000、逻辑窗口为 128,000 时，输入达到 150,000 可以边推理边压缩。输入达到 810,000 时则先等待压缩。想提前整理已观察的历史，可以在聊天里发送 [`/compact`](session.md#手动压缩)。

---

## 4. 用 Skills 扩展领域知识与流程

当你想教 agent 记住某项固定流程、某个项目的内部约定，或者某个垂直领域的背景知识时，没必要把大段说明全塞进系统提示词。可以使用 **Skills**。

每个 Skill 都是工作区里的一个目录，入口文件为 `SKILL.md`。主聊天与子代理共享一份清单。默认提示词列出名称、简介和入口文件的绝对路径，模型按需读取正文。

```text
发行包里的 system-skills.zip → 工作区 .edelweiss/skills/ ─┐
                                                         ├→ 清单 → 主聊天、子代理
chat.skills.folders 指定的用户目录 ───────────────────────┘
```

### 内置 Skill

构建时，Gradle 将[仓库的 skills 目录](../skills/)及其附属文件打包到应用 JAR 中。会话启动时，Edelweiss 通过 `runtime.shell` 和 `runtime.writeFile` 将文件安装到工作区。两条命令需要指向同一工作目录。部署者无需在容器里另行检出源码或复制 Skill。

`.edelweiss/skills` 由程序管理。启动时检查 `.marker` 中的版本指纹和内置文件是否齐全。版本变化或文件缺失时，程序先写入临时目录，再替换已安装的版本。多个聊天可以共用同一个工作区。安装失败时，程序记录警告并继续扫描用户目录。

### 自定义 Skill

在聊天配置里指定用户目录。例如，以下配置会先加载内置 Skill，再扫描工作区的 `./skills` 和 `/root/skills-next`。

```yaml
skills:
  folders: ["./skills", "/root/skills-next"]
```

同名 Skill 以靠后的目录为准，名称取自文件头的 `name`，省略时使用目录名。要覆盖内置版本，请把同名 Skill 放进用户目录。修改后重启会话即可生效。

自行覆盖 `primary-system.peb.md` 或 `subagent-system.peb.md` 时，可用 `{% include "skills.peb.md" %}` 引入同一份清单。

---

## 5. 定制内置工具、子代理与 MCP Server

### 内置工具开关与限制

每个 chat 都可以通过 `tools` 调整内置工具的启用状态与运行边界：

```yaml
chats:
  profiles:
    default:
      tools:
        # 通用运行限制
        maxOutputBytes: 10_240       # 单次工具返回的字节上限，超出时保留头尾各 50% 并将完整结果落盘
        backgroundThresholdSec: 10   # 可转后台的工具在前台最多同步等待的秒数
        maxConcurrentCalls: 8        # 同时执行的最大工具调用数（含前台与后台），超出排队

        # 发言与互动策略
        sendMessage:
          maxBytes: 512              # 本轮无受托工作时单条普通消息的字节上限（含代码块/引用块豁免）；设为 null 关闭限制
        reactMessage:
          disabledReactions: ["😁", "🖕"]  # 在平台允许的表态之外额外禁用的 emoji（默认为空）
        staySilent:
          recordReason: true         # 是否为 stay_silent 附带可选 reason 字段，便于观察沉默原因

        # 可选能力（不写即不装配）
        advancedPlatformApi:
          enabled: false             # 设为 true 装配 call_platform_api，允许调用当前平台的原生 API
        webSearch:
          type: Tavily               # 可选 Tavily / DeepSeek
          apiKey: "${TAVILY_API_KEY}"
        webFetch:
          type: Jina                 # 可选 Jina（apiKey 可留空走匿名限流） / DeepSeek
          apiKey: "${JINA_API_KEY}"
```

如果联网搜索、网页抓取或远程 MCP 需要走代理，可以在顶层配置全局 `toolProxy`（支持 `http://host:port` 与 `socks5://host:port`）：

```yaml
toolProxy: "socks5://127.0.0.1:1080"
```

### 子代理（`subagents`）

开启后，主聊天 agent 会获得 `spawn_agent` 和 `message_agent` 工具，可以把耗时的调研或独立任务委派给子代理在独立上下文中完成：

```yaml
chats:
  profiles:
    default:
      subagents:
        enabled: true
        model: primary    # 可选，不写时沿用 chat 自己的 model
        maxSteps: 32      # 子代理单次运行的步数上限
        maxDepth: 1       # 允许的嵌套层数；1 表示只有直接子代理
```

### 接入 MCP Server

通过 [Model Context Protocol (MCP)](https://modelcontextprotocol.io/)，你可以把任意外部工具暴露给指定的 chat。

第一步，在顶层 `mcpServers` 定义服务（同样支持 `profiles` / `entries` / `use`）。只有被至少一个 chat 引用的条目才会实际建立连接；连接参数完全相同的条目会共用同一条连接：

```yaml
mcpServers:
  profiles:
    filesystem:
      type: STDIO                  # STDIO / STREAMABLE_HTTP / SSE
      command: npx
      args: ["-y", "@modelcontextprotocol/server-filesystem", "/data"]
      # env:                       # 追加到子进程的环境变量
      #   API_KEY: "${SOME_KEY}"
      # timeoutSec: 30             # 单次请求超时秒数（可选）
      tools:                       # 写了就是白名单；不写则该 server 的全部工具按原名暴露
        read_file: read_file       # 字符串：改名暴露给模型
        write_file: true           # true：按远端原名暴露

    remote_api:
      type: STREAMABLE_HTTP
      url: "https://example.com/mcp"
      headers:
        Authorization: "Bearer ${MCP_TOKEN}"

  entries:
    filesystem_readonly:
      use: [filesystem]
      tools:
        write_file: false          # false：不暴露该工具
```

第二步，在需要使用它们的 chat 里通过 `mcp_servers` 按条目名引用：

```yaml
chats:
  entries:
    "telegram:-1001234567890":
      use: [default]
      mcp_servers: [filesystem_readonly]
```

---

## 6. 隔离工作区运行时（`runtime`）

agent 的 `bash` 工具、附件落盘、文件读取以及启动时的 Skill 扫描，都通过 chat 的 `runtime` 配置执行。不配置时，Edelweiss 直接在宿主机上运行：

```yaml
chats:
  profiles:
    default:
      runtime:
        shell: ["/bin/bash", "-c"]
        readFile: ["/usr/bin/cat"]
        writeFile: ["/bin/bash", "-c", "mkdir -p -- \"$(dirname -- \"$0\")\" && /usr/bin/cat > \"$0\""]
        scratchpad: "/tmp/edelweiss"
```

如果你希望把 agent 关进 Docker 容器、LXC 容器或另一台机器（通过 SSH），只要把这三个命令前缀数组替换掉即可。Edelweiss 调用它们时的契约如下：

- **`shell`**：把要执行的命令字符串作为**最后一个参数**直接追加到数组末尾（不经额外 shell 拼接），合并采集 stdout/stderr。
- **`readFile`**：把工作区文件路径作为**最后一个参数**追加，从 stdout 读取文件原始字节，退出码非 0 视为失败。
- **`writeFile`**：把工作区文件路径作为**最后一个参数**追加，从 stdin 写入文件原始字节；命令本身需要按需创建父目录。
- **`sessions`**：历史导出目录，默认是工作区里的 `./sessions`。每个 agent 使用独立的子目录，和 `scratchpad` 分开。
- **`scratchpad`**：工作区内供 agent 存放临时文件和超长工具输出的目录路径，同时会作为 `{{ scratchpad }}` 传入系统提示词。

`export_history` 在工作区用 Python 3 标准库校验并发布分片，沿用 `writeFile` 传入内容，无需 sudo。两个命令需要访问相同的目录。请将 `sessions` 留给导出工具使用。目录中的数字文件名（如 `0000000000000000.jsonl`）由工具管理。模型可在两次导出间修改缓存。

共享工作区的 agent 可能通过 Shell 读取彼此导出的历史。需要隔离时，由部署者配置不同的工作区和文件访问权限。内置的 [reading-session](../skills/reading-session/SKILL.md) 提供导出格式和查询说明。

例如，将工作区指向一个已经运行中的 Docker 容器 `edelweiss-sandbox`：

```yaml
chats:
  profiles:
    sandboxed:
      runtime:
        shell: ["docker", "exec", "-i", "edelweiss-sandbox", "/bin/bash", "-c"]
        readFile: ["docker", "exec", "edelweiss-sandbox", "/usr/bin/cat"]
        writeFile:
          - "docker"
          - "exec"
          - "-i"
          - "edelweiss-sandbox"
          - "/bin/bash"
          - "-c"
          - "mkdir -p -- \"$(dirname -- \"$0\")\" && /usr/bin/cat > \"$0\""
        scratchpad: "/tmp/edelweiss"
```

**切换 `runtime` 后，该 chat 的 `skills` 文件夹也会在目标容器/环境内解析。**

---

## 7. 向指定成员开放 Inspector

Inspector 是内置的 Web 调试界面，可以查看聊天上下文、模型请求与工具结果。在顶层开启并设置管理员密码后，可以按群控制哪些成员能用 `/inspect` 获取当前聊天的访问链接：

```yaml
inspector:
  enabled: true
  port: 13003
  publicUrl: "https://inspector.example.com"  # 反向代理部署时填对外访问基地址
  password: "${INSPECTOR_PASSWORD}"

chats:
  entries:
    "telegram:-1001234567890":
      use: [default]
      inspector:
        enabledUsers: ["10001", "10002"]      # 填 ["everyone"] 则允许群内所有人使用 /inspect
```
