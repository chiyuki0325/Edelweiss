# MCP 客户端

只做工具与资源的 MCP 客户端：应用启动时连接配置里的 MCP server，把它们的工具和资源包装成 `AgentTool` 交给 chat agent。协议层与传输用官方 `io.modelcontextprotocol:kotlin-sdk-client`，这里只负责配置、连接与装配。

## 装配

`EdelweissApp.start()`里`McpClientManager.connect()`连接所有被 chat 的`mcp_servers`引用的`mcpServers`条目，每个条目连一次，连接参数相同的条目共用一条连接。连不上的条目只记日志，它的工具缺席。工具清单在启动时一次拉全，之后不再刷新。

每个 chat 的`mcp_servers`决定它能用哪些条目，`chatTools`调`mcpTools`按条目自己的`tools`映射暴露工具。映射里写了 server 上并不存在的工具名会在启动时失败。

## 工具暴露方式

默认情况下，每个可见工具都占用一份常驻工具定义。工具较多时，可以给条目设置 `folded: true`，让模型按需读取工具定义。共用连接的条目可以分别选择暴露方式。

```text
chat 引用的条目 → 各条目的 tools 映射 → 直接暴露 → 每个工具各自注册
                                    ↘ 折叠暴露 → 共用 list_mcp_tools 和 call_mcp_tool
```

只有当前 chat 有可见的折叠工具时，才会注册这两个工具。两者的 `server` 参数都列出可选条目名。条目可通过 `description` 在 `list_mcp_tools` 的描述里提供能力简介。

- `list_mcp_tools` 从启动时取得的清单返回条目名、映射后的工具名、描述和输入 schema。传入 `server` 时只列出该条目，省略时列出所有折叠工具。
- `call_mcp_tool` 用 `server` 和映射后的 `name` 定位一个折叠工具，将 `arguments` 对象传给远端。已知工具契约时可以直接调用。

同一个折叠条目内的工具名必须唯一。不同折叠条目之间、折叠工具与直接暴露的工具之间可以重名。直接注册到 chat 的工具名冲突会导致装配失败，包括与上述两个工具的冲突。

## 传输

- `STDIO`：自己拉起子进程，stdin / stdout 收发 JSON-RPC，stderr 交给 SDK 记日志。关闭时先关 stdin 等它退出，超时 SIGTERM，再不行连同子进程树强杀。
- `STREAMABLE_HTTP`与`SSE`：共用一个装了 SSE 插件的 Ktor 客户端，条目里的`headers`附在每个请求上。

部分 Streamable HTTP 服务会拒绝 SDK 自动添加的 `Mcp-Method` 和 `Mcp-Name` 请求头。这类条目可设置 `omitMethodHeaders: true` 移除这两个请求头。默认保留，两种设置各自建立连接。

## 工具结果

文本原样保留；图片、音频和二进制资源解码后写进工作区的`scratchpad`，结果里只留一行文件路径。内嵌的文本资源带 uri 内联，resource link 只给 uri。

## 资源

chat 引用的条目里只要有一个声明了 resources 能力，这个 chat 就多出`list_mcp_resources`与`read_mcp_resource`两个工具，内容渲染规则与工具结果一致。
