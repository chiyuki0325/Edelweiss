# 历史回查

主聊天 agent 通过 `query_history(original_motivation, task_basis, intention, sql)` 执行一条只读 SQLite `SELECT`，查询自己的历史。`original_motivation` 描述发起整件工作的初衷，`task_basis` 区分受托工作与自主调查，`intention` 描述这次查询的直接目的。子代理使用的 `query_history` 不含 `task_basis`。查询始终在前台执行。

工具返回 TSV 文本：第一行是列名，之后每行一条记录，字段用制表符分隔。SQL NULL 写作 `\N`，值里的反斜杠、制表符、CR、LF 分别转义为 `\\`、`\t`、`\r`、`\n`。单次查询默认最多返回 1000 行；还有更多行时，末尾追加一行以 `#` 开头的截断说明。

查询环境只限制行数，不限制结果字节数。结果超过 `toolOutputMaxBytes` 时，由 `ToolOutputLimiter` 保存完整内容到 scratchpad，并返回头尾节选与路径。单次查询默认 5 秒超时；递归 CTE 等死循环会由 SQLite 的进度回调中断。

所有时间线视图共用同一个 `seq` 序列：每条记录在 agent 历史中的位置唯一、递增、不复用，允许出现空洞。不同视图的行可以按 `seq` 比较和排序；时间列只用于展示和过滤。

## 视图

主聊天 agent 可以访问当前群的聊天视图、自己的 agent 历史，以及全文检索函数：

| 视图 / 函数 | 内容 |
|---|---|
| `chat_timeline` | 当前群的时间线条目，按当前屏蔽名单过滤 |
| `chat_users` | 当前群成员，按当前屏蔽名单过滤 |
| `agent_steps` | 自己的已完成 step |
| `agent_messages` | 自己收到的信 |
| `background_tasks` | 自己已完成的后台任务 |
| `search_chat(keyword)` | 当前群正文的全文检索，返回 `(seq, rank)` |

子代理只有 `agent_steps`、`agent_messages`、`background_tasks`，没有聊天视图，也没有 `search_chat`。纯内存 agent 不装配这个工具。

`chat_timeline` 暴露的列：`seq`、`kind`、`occurred_at`、`occurred_at_sec`、`message_id`、`sender_id`、`sender_name`、`sender_username`、`sender_is_bot`、`reply_to_message_id`、`text`、`attachment_count`、`is_deleted`、`ext`。`ext` 是 `ColumnMapping` 提取实体列后剩下的 JSON 差集，包含完整富文本树、附件元数据（如 `altText`、`fileName`）、引用和置顶快照等。`agent_steps` 的 `tool_calls` 是脱敏后的 JSON 数组，包含 `call_id`、`name`、`arguments`、`result`、`image_count`，不含 reasoning、签名和图片 data URL。`agent_messages` 和 `background_tasks` 的字段与对应持久化表一致，时间列同时提供本地 ISO 时间和 Unix 秒。

`search_chat` 的查询表达式由 Kotlin 的 `_ed_fts_query` 生成，模型只传明文关键词。它只搜索当前群，并复用 `chat_timeline_fts` 的 36 进制逐字编码。

## 权限

每个持久化 agent 第一次查询时创建一个长驻只读 SQLite 连接，之后复用，随 `Agent.close()` 关闭。连接上有：

- `PRAGMA query_only = ON` 和只读打开。
- 两层临时视图：外层固定名，内层是随机十六进制名，指向物理底表；内层视图负责群隔离和屏蔽过滤。
- 原生扩展安装的 Authorizer：只允许 `SELECT`、递归 CTE、白名单视图展开、白名单函数和 `search_chat`；直接读物理底表、`chat_timeline_fts`、`sqlite_master`、`sqlite_temp_master`、`PRAGMA`、`ATTACH`、写操作和危险函数都会被拒绝。
- 模型 SQL 在执行前会检查是否出现任何内层视图名，出现就直接拒绝；所有 SQLite 错误消息里的内层视图名都会被替换成外层视图名。
- 查询超时与协程取消通过 `ProgressHandler` 和 `DB.interrupt()` 中断。

## 原生扩展构建

扩展源码在 `src/main/c/edelweiss_sqlite_ext.c`，不交给 Gradle 编译。按目标平台手动编译后放进资源目录：

```bash
# Linux aarch64
cc -shared -fPIC -O2 -I/usr/include \
  -o src/main/resources/native/linux-aarch64/libedelweiss_sqlite_ext.so \
  src/main/c/edelweiss_sqlite_ext.c

# Linux x86_64（在 x86_64 机器上）
cc -shared -fPIC -O2 -I/usr/include \
  -o src/main/resources/native/linux-x86_64/libedelweiss_sqlite_ext.so \
  src/main/c/edelweiss_sqlite_ext.c
```

运行时按 `os.name` 和 `os.arch` 找到对应资源，解包到临时目录后通过 `load_extension` 加载。缺少当前平台的 `.so` 会直接报错。构建需要 `cc` 和 `sqlite3ext.h`。
