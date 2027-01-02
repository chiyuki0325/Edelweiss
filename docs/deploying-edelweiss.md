# 部署 Edelweiss

本文介绍如何从零构建、配置并启动一个最小可用的 Edelweiss 实例。跑通之后，再前往 [自定义 Edelweiss](customizing-edelweiss.md) 定制人设、提示词、Skills、MCP 工具与隔离工作区。

运行中的 Edelweiss 由以下几部分组成：

```text
聊天平台                                     Edelweiss 主进程（JVM）
├─ Telegram ──► JS Bridge (Node)       ◄──WS──┤
├─ QQ (NapCat) ─────── 反向 WS ──────────────►├──► LLM API（主模型 + 视觉模型）
└─ QQ 官方 Bot ─────── 官方网关 ──────────────►├──► ./data/edelweiss.db（SQLite）
                                              └──► ./data/media_cache/（附件缓存）
```

只有 `config.yaml` 的 `chats` 里实际引用到的平台才会被启动；你可以只接一个平台，也可以同时接多个。

---

## 1. 环境与依赖

目前发行包面向 **Linux（`x64` / `arm64`）**。仓库已预置这两个架构的 SQLite 原生扩展，Skiko 图像运行时也会按目标架构自动打包。

- **运行机器必需**：
  - **Java 21**
  - **`ffmpeg` 与 `ffprobe`**：启用动图、视频贴纸或动态自定义表情描述时必需（静态图与 `.tgs` Lottie 贴纸不依赖 ffmpeg）。
- **接入 Telegram 时额外需要**：
  - **Node.js 22+** 与 **pnpm**（用于运行独立的 `js-bridge/` 进程）。
- **从源码构建发行包时需要**：
  - **JDK 21**、**Node.js** 与 **pnpm**（构建时 Gradle 会自动打包 `inspector/` 前端并打进应用 JAR，运行发行包时无需单独启动前端，也不再需要 Node.js）。

---

## 2. 获取与构建程序

### 方式一：构建 Linux 发行包（推荐用于服务器部署）

在开发机或构建机上，按目标服务器架构传入 `-Ptarget`（`linux-x64` 或 `linux-arm64`）：

```bash
./gradlew distTar -Ptarget=linux-x64
# ARM64 服务器改用：
# ./gradlew distTar -Ptarget=linux-arm64
```

生成的压缩包位于 `build/distributions/` 下。把它传到目标服务器解压：

```bash
tar -xf edelweiss-1.0-SNAPSHOT-linux-x64.tar
cd edelweiss-1.0-SNAPSHOT-linux-x64
```

解压后目录下有 `bin/edelweiss` 和 `lib/`。把配置文件 `config.yaml` 放在你启动程序时的工作目录下（或通过环境变量 `EDELWEISS_CONFIG=/path/to/config.yaml` 指定路径），执行 `./bin/edelweiss` 即可启动。

### 方式二：在本机直接从源码运行

本地调试或单机自用时，可以直接在仓库根目录运行（此时不要传 `-Ptarget`，默认使用本机架构）：

```bash
./gradlew run
```

---

## 3. 编写最小 `config.yaml`

Edelweiss 的大部分配置项（数据库路径、媒体缓存、防抖、拟人化、工具限制、上下文压缩等）都有开箱即用的默认值。要让一个聊天正常工作，最少只需要配置三块：**模型**、**平台连接**、**聊天列表**。

### 为什么需要配视觉模型（多模态）

**Edelweiss 的主聊天模型只接收纯文本上下文。**群聊里收到的图片、贴纸、动图和自定义表情，会在入站阶段由配置的视觉模型先转成文字描述，再放进聊天记录里（与人先看图再读上下文的顺序一致）。

如果不配置 `imageToText` / `animationToText` / `customEmojiToText`，附件只会以元数据形式出现，agent 看不到画面内容。如果你的主模型本身支持识图且不介意共用，也可以只配一个 `primary` 模型，让多模态项全部指向 `primary`。

### 最小配置示例

模型调用仅支持 Responses API。升级前请逐项检查模型端点和 `extraBody`。旧配置省略 `apiFormat` 时默认走 Chat Completions，升级后会请求 `apiBaseUrl` 下的 `/responses`。

升级时请从聊天配置和共享配置档中删除 `interruptInFlight`。旧键会触发严格配置校验。新消息使输出失效时，模型请求仍会执行到结束。

在工作目录下创建 `config.yaml`：

```yaml
# 1. 模型定义
models:
  primary:
    apiBaseUrl: "https://api.openai.com/v1"
    apiKey: "${OPENAI_API_KEY}"
    model: "gpt-6.3-astra"
    # 模型真实的物理上下文窗口（token 数），默认 128_000；大窗口模型务必填写真实值
    contextWindowTokens: 272_000
    # 如需走代理可取消注释（支持 http:// 和 socks5://）
    # proxy: "http://127.0.0.1:7890"

  vision:
    apiBaseUrl: "https://api.openai.com/v1"
    apiKey: "${OPENAI_API_KEY}"
    model: "gpt-6-luna"

# 2. 平台连接（按实际使用的平台保留对应区块即可）
jsBridge:
  wsUrl: "ws://127.0.0.1:13002/"
  key: "${JS_BRIDGE_KEY}"

# onebot:
#   host: "127.0.0.1"
#   port: 13001
#   accessToken: "${ONEBOT_ACCESS_TOKEN}"

# qqbot:
#   appId: "${QQBOT_APP_ID}"
#   appSecret: "${QQBOT_APP_SECRET}"

# 3. 聊天列表（只有这里引用的平台才会启动）
chats:
  "telegram:-1001234567890":
    # OneBot 用 "onebot:群号" 或 "onebot:private:QQ号"
    # QQ 官方用 "qqbot:group:OPENID" 或 "qqbot:c2c:OPENID"
    model: primary
    imageToText:
      model: vision
    animationToText:
      model: vision
    customEmojiToText:             # 仅 Telegram 自定义表情需要，QQ 平台可省略
      model: vision
```

配置文件支持 `${ENV_VAR}` 环境变量占位和数字下划线（如 `400_000`）。完整字段说明可对照仓库根目录的 [config.example.yaml](../config.example.yaml)。

---

## 4. 接入聊天平台

按你实际使用的平台完成对应步骤即可。

### 4.1 Telegram

Telegram 需要接入一个用来发消息的 Bot 和一个用来收消息的 UserBot。

Java / Kotlin 生态完全没有好使的 MTProto 客户端，所以 Edelweiss 的 Telegram 适配器采用单独的 Node.js 桥接端。Kotlin 主程序通过 WebSocket 主动连接桥接端。

**UserBot 不建议采用主力账号 / 太新的账号登录。**

1. **准备桥接端配置**（需要 Node.js 22+ 与 pnpm）：

   ```bash
   cd js-bridge
   pnpm install --frozen-lockfile
   cp .env.example .env
   ```

   编辑 `js-bridge/.env`：

   | 变量 | 说明 |
   |---|---|
   | `TELEGRAM_BOT_TOKEN` | 从 BotFather 获取的 Bot Token |
   | `TELEGRAM_API_ID` / `TELEGRAM_API_HASH` | UserBot 的 MTProto 凭据，从 https://my.telegram.org/apps 获取。 |
   | `JS_BRIDGE_KEY` | 自行生成的随机密钥，需与 Kotlin 侧 `jsBridge.key` 一致 |
   | `TELEGRAM_CHAT_IDS` | 允许接入的 Telegram 原始 chat ID，逗号分隔（如 `-1001234567890`）；未列出的群不会推送也无法访问 |
   | `JS_BRIDGE_HOST` / `JS_BRIDGE_PORT` | 桥接端监听地址，默认 `127.0.0.1:13002` |
   | `TELEGRAM_SESSION_FILE` | UserBot 登录会话文件路径，默认当前目录 `session.txt` |

2. **首次交互登录 UserBot**：

   ```bash
   pnpm login
   ```

   按提示输入手机号、验证码与 2FA 密码（注意当前密码输入在终端可见，不要在录屏或共享终端中操作）。登录成功后会生成 `session.txt`，之后日常启动不再需要交互登录。

3. **启动桥接端**：

   ```bash
   pnpm start
   ```

4. **配置 Kotlin 侧**：
   - 在 `config.yaml` 中配置 `jsBridge` 区块，并在 `chats` 中添加 `"telegram:<原始chat ID>"`（与 `TELEGRAM_CHAT_IDS` 里的 ID 对应）。
   - **Kotlin 进程不会读取 `js-bridge/.env`**，需要在启动 Edelweiss 的环境中单独提供 `JS_BRIDGE_KEY`（或直接填进 `config.yaml`）。
   - 如果希望 agent 收到群里的 emoji 表态（reaction）更新，需要给 Bot 授予群管理员权限。
   - 跨机器部署时，不要把明文 WS/HTTP 暴露到公网；请在桥接端前加一层支持 WebSocket 和 HTTP 文件上传的 TLS 反向代理，Kotlin 侧改填 `wss://...`。

更多 Telegram 适配器的技术细节见 [telegram-adapter.md](telegram-adapter.md)。

### 4.2 QQ UserBot（OneBot 11 / NapCat）

OneBot 11 使用 **Universal 反向 WebSocket**：由 Edelweiss 监听端口，NapCat 主动连入。

1. 在 `config.yaml` 中配置 `onebot` 与 `chats`：

   ```yaml
   onebot:
     host: "127.0.0.1"
     port: 13001
     accessToken: "${ONEBOT_ACCESS_TOKEN}"

   chats:
     "onebot:123456789":             # 群聊：onebot:<群号>
       model: primary
       imageToText: { model: vision }
       animationToText: { model: vision }
     # "onebot:private:987654321":   # 私聊：onebot:private:<QQ号>
   ```

2. 在 NapCat 中新建一个 **WebSocket 客户端（反向 WS）** 连接：
   - 连接地址填 `ws://127.0.0.1:13001/`（与 `host` / `port` 一致）
   - Token 填与 `accessToken` 相同的值
   - **消息格式选择「数组」（Array）**

### 4.3 QQ 官方 Bot

`qqbot` 直接连接 QQ 开放平台的 API v2 WebSocket 网关，不经过 NapCat。

1. 先在 `config.yaml` 中填入 QQ 开放平台申请的 `appId` 和 `appSecret`：

   ```yaml
   qqbot:
     appId: "${QQBOT_APP_ID}"
     appSecret: "${QQBOT_APP_SECRET}"
   ```

2. QQ 官方机器人使用 OpenID 而不是 QQ 号。运行内置工具获取目标群或用户的 OpenID：

   ```bash
   ./gradlew -q qqBotOpenId
   ```

   私聊机器人或在群里 `@` 它，终端会打印出对应的会话 ID（形如 `qqbot:group:<GROUP_OPENID>` 或 `qqbot:c2c:<USER_OPENID>`），直接复制到 `config.yaml` 的 `chats` 下即可。

---

## 5. 启动、验证与常驻运行

### 从 v13 快照迁移

当前版本使用 v17 数据库。已有 v13 数据时，先停机并保留原库。在源码目录运行以下命令，路径以实际部署为准。

```sh
sqlite3 ./data/edelweiss.db ".backup './data/v13-snapshot.db'"
./gradlew migrateV13 --args="./data/v13-snapshot.db ./data/v17.db"
```

迁移器只读打开独立快照，目标文件必须尚未存在。它要求旧库的运行和工具已经结束，信件、聊天和后台完成事件已观察，OneBot 收件箱为空。若检查失败，按报错核对原库的待处理工作，保留原始记录。

迁移会舍弃旧 Chat Completions 的推理内容和 opaque 字段，按旧顺序生成会话条目并恢复压缩切点。迁移器重新打开新库验证历史后才发布目标文件。确认成功后，将部署配置中的 `database.path` 指向新库。若运行目录不同，请使用绝对路径。

### 启动与验证

准备好 `config.yaml` 和环境变量后启动主程序（如果配置了 jsBridge，先确认 `js-bridge` 已经在运行）：

```bash
export OPENAI_API_KEY="sk-..."
export JS_BRIDGE_KEY="..."   # 配置 jsBridge 时
./bin/edelweiss                    # 源码运行用 ./gradlew run
```

观察启动日志：

- 首次启动使用默认路径时会创建 `./data/edelweiss.db` 和当前版本的表，同时在 `./data/media_cache/` 下建立媒体缓存目录（默认保留最近 30 天内访问过的附件）。
- Telegram 连接成功会出现 `Telegram bridge connected`；OneBot 会打印监听端口并在 NapCat 连入后记录连接；QQ 官方机器人会完成网关 `IDENTIFY`。
- 在目标群里发一条消息或 `@` 机器人，确认能收到回复。

### 使用 systemd 常驻运行（参考）

Linux 服务器上建议用 systemd 管理进程，通过 `EnvironmentFile` 注入密钥环境变量（权限设为 `600`）：

```ini
[Unit]
Description=Edelweiss Agent
After=network-online.target
Wants=network-online.target

[Service]
Type=simple
WorkingDirectory=/var/lib/edelweiss
EnvironmentFile=/etc/edelweiss/env
Environment=EDELWEISS_CONFIG=/etc/edelweiss/config.yaml
ExecStart=/opt/edelweiss/current/bin/edelweiss
Restart=on-failure
RestartSec=5

[Install]
WantedBy=multi-user.target
```

如果同时部署了 `js-bridge`，建议把它也做成单独的 systemd 服务，启动时先起桥接端再起主服务，停服时先停主服务再停桥接端。

---

## 6. 下一步

到这里，一个基础的 Edelweiss 实例已经跑起来了。接下来可以前往 [自定义 Edelweiss](customizing-edelweiss.md)，继续配置：

- 给机器人写人设（`identityName`、`IDENTITY.md`）与自定义提示词
- 调整拟人化写作控制、群聊防抖与上下文压缩
- 用 Skills、子代理和 MCP Server 扩展能力
- 把默认本机工作区替换成容器/远程隔离环境（`runtime`）
- 启用并按群开放 Inspector 调试界面
