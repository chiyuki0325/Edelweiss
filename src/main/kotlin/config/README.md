# 配置与装配入口

将配置文件加载为应用模型，供`EdelweissApp`确定启用的平台与chat配置。

## 加载规则

`AppConfig.load()`优先使用环境变量`EDELWEISS_CONFIG`指定的文件，该文件必须存在；未指定时读取工作目录下可选的`config.yaml`。Hoplite使用严格模式加载，并允许空配置文件。

`ProfileNodeTransformer`将`profiles`、`entries`和`use`展开成具名配置。`use`中的profile按顺序合并，后者覆盖前者，entry自身字段最后覆盖；对象递归合并，其他值整体替换。`JsonObjectDecoder`保留模型`extraBody`需要的原始JSON结构。

`mcpServers`定义MCP server（`STDIO` / `STREAMABLE_HTTP` / `SSE`三种传输，连接字段按`type`平铺），`chats`通过`mcp_servers`按名引用；只有被引用的条目才会连接。条目的`tools`是工具映射：写了就是白名单，值是暴露给模型的名字、`true`（原名）或`false`（不暴露），不写则全部工具按原名暴露。

条目默认直接暴露工具。设置 `folded: true` 后，模型通过 `list_mcp_tools` 查看工具定义，通过 `call_mcp_tool` 调用工具。可选的 `description` 向模型介绍该条目的能力。详见 [MCP 工具暴露方式](../integrations/mcp/README.md#工具暴露方式)。

## 应用装配

`Main.kt`通过`AppConfig.load()`加载`AppConfig`，交给`EdelweissApp`自底向上构造全部单例。`chats`的key是完整chat ID，同时决定启用哪些平台、创建哪些chat级Adapter。仅填写平台连接参数不会自动创建chat。每个chat通过`model`引用`models`里的配置项，默认是`primary`；引用不存在的模型会在`AppConfig`初始化时失败。

`EdelweissApp`按`config.models`通过`LlmApi.from(...)`构造模型实例映射，并按启用的平台构造`PlatformClient`与各chat的`Adapter`。模型配置描述API格式、模型名称、鉴权、并发和请求参数；数据库配置指定SQLite路径。配置模型中存在的选项不一定都已经被执行层消费，例如`maxImagesAllowed`目前只保存在配置里，尚未接入发送前的图片数量限制。

主聊天模型只处理文本。chat配置里的`imageToText.model`和`animationToText.model`分别引用识图和动图描述用的模型；配置对象存在即启用，不配置时附件只保留元数据。识图在入站阶段同步完成，消息进入投影前已经带上描述。

`mediaCache`是全局媒体缓存配置，不按chat区分：`dir`指定本地缓存目录（默认`./data/media_cache`），按媒体内容hash分桶存放原文件；`ttlDays`控制最近访问超过该天数的文件会被清理。

完整配置示例见[config.example.yaml](../../../../config.example.yaml)，IM装配边界见[adapter](../adapter/README.md)。

## 提示词覆盖文件夹

每个 chat 可以用 `promptOverrideDir` 指定自己的提示词覆盖文件夹（相对工作目录），不配置时默认是 `./prompts`。该 chat 的系统提示词、尾部提示词、压缩提示词、子代理提示词与媒体描述提示词都按「chat 覆盖文件夹 → classpath `prompts/`」查找同名文件；入口模板 `include` 的文件也走同一顺序。
