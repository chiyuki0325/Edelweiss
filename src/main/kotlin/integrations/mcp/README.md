# MCP 客户端

只做工具与资源的 MCP 客户端：应用启动时连接配置里的 MCP server，把它们的工具和资源包装成 `AgentTool` 交给 chat agent。协议层与传输用官方 `io.modelcontextprotocol:kotlin-sdk-client`，这里只负责配置、连接与装配。

## 装配

`EdelweissApp.start()`里`McpClientManager.connect()`连接所有被 chat 的`mcp_servers`引用的`mcpServers`条目，每个条目连一次，连接参数相同的条目共用一条连接。连不上的条目只记日志，它的工具缺席。工具清单在启动时一次拉全，之后不再刷新。

每个 chat 的`mcp_servers`决定它能用哪些条目，`chatTools`调`mcpTools`按条目自己的`tools`映射暴露工具。映射里写了 server 上并不存在的工具名会在启动时失败。chat 里最终的工具名互相重名也在装配时失败。

## 传输

- `STDIO`：自己拉起子进程，stdin / stdout 收发 JSON-RPC，stderr 交给 SDK 记日志。关闭时先关 stdin 等它退出，超时 SIGTERM，再不行连同子进程树强杀。
- `STREAMABLE_HTTP`与`SSE`：共用一个装了 SSE 插件的 Ktor 客户端，条目里的`headers`附在每个请求上。

## 工具结果

文本原样保留；图片、音频和二进制资源解码后写进工作区的`scratchpad`，结果里只留一行文件路径。内嵌的文本资源带 uri 内联，resource link 只给 uri。

## 资源

chat 引用的条目里只要有一个声明了 resources 能力，这个 chat 就多出`list_mcp_resources`与`read_mcp_resource`两个工具，内容渲染规则与工具结果一致。
