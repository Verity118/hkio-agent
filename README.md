# Hkio Agent

一个借助 Shizuku 提权的 Android AI Agent 应用：配置自己的模型 API，让模型通过 GUI 自动化完成手机上的各种操作；同时附带命令助手和一个本地多协议模型网关。

- 包名：`com.dsh.agent`
- 版本：1.0.4（versionCode 5）
- minSdk 26 / targetSdk 34
- 纯 Java，**无 Gradle、无 AndroidX、无第三方库**（Shizuku API 除外）
- 应用内选择签名 **Hkio**，APK 使用 v1 + v2 + v3 三档签名

## 功能

| 模块 | 说明 |
| --- | --- |
| **Agent（GUI 自动化）** | 用自然语言描述任务，模型读取屏幕（uiautomator dump）、决定下一步动作（点击/滑动/输入/启动应用…），循环执行直到完成 |
| **命令助手** | 执行 shell 命令，把输出交给 AI 点评风险与含义、给出下一步建议；也可以直接向助手提问。危险命令强制二次确认 |
| **模型配置** | 支持多种「兼容形式」：OpenAI Chat Completions、OpenAI Responses、Anthropic Messages、Gemini、DeepSeek、OpenRouter、Ollama、LM Studio、自定义 BaseURL |
| **本地网关** | 在手机本地启动多协议 HTTP 服务（OpenAI Chat / OpenAI Responses / Anthropic / Gemini），让其他软件也能使用本应用配置的模型（见下文） |
| **设置** | Shizuku 授权状态、权限跳转、日志导出、清除密钥、关于信息 |

## 权限与前置条件

- **Shizuku**：GUI 自动化与高权限命令依赖 Shizuku 服务。请先安装 [Shizuku](https://shizuku.rikka.app/download/) 并通过无线调试或 Root 启动其服务，然后在应用内授权。
- 没有 Shizuku 时会自动回退到 **Root（su）**；两者都不可用时只能执行普通权限命令。
- **中文输入限制**：Android 的 `input text` 只支持 ASCII。输入中文需要安装 ADBKeyboard 并切换为当前输入法。
- 截图/无障碍限制：锁屏、权限弹窗、支付银行类应用、部分游戏禁止截屏，此时 Agent 只能拿到 uiautomator 结构。


## 连接服务器（码空间 DSH WebUI）

设置页有「连接服务器」卡片，两个按钮，点击后都要先通过**三重警告**才会打开：

1. **连接我的码空间（DSH WebUI）**：打开用户 GitHub Codespaces 里 DSH 的 WebUI。
   - 警告 1：码空间存储空间有限；警告 2：GitHub 在国内访问很慢；警告 3：最终确认。
   - 默认 WebUI：`https://stunning-space-meme-gxx7x57pj6q5fvxw5-3080.app.github.dev/?token=...`（端口 3080 的转发地址，`token` 是 DSH 的登录令牌，会自动换成 cookie；DSH 重启后 token 会变，需要在卡片里更新地址）。
2. **连接公共 DSH（WebUI）**：同样三重警告（里面可能有别人的对话记录；服务器存储空间有限），确认后打开 WebUI。

两个地址都可在卡片里「修改 WebUI 地址」修改并保存在本机。

### 码空间里怎么装 DSH

码空间对应仓库（`Verity118/-`）里的 `.devcontainer/devcontainer.json` 会在 Codespace 创建/启动时：

- `postCreateCommand`：`npm install -g @deepseek-ai/dsh`
- `postStartCommand`：`dsh --profile web --host 127.0.0.1 --port 3080 --no-open`（DSH 不接受 `0.0.0.0` 通配绑定，必须绑具体地址，这里绑 `127.0.0.1` 以便端口转发）
- 转发端口 `3080`（`forwardPorts`）

安装完成后，把码空间 Ports 面板里 3080 的转发地址（`https://<codespace>-3080.app.github.dev`）和 DSH 启动时打印的 `?token=` 一起填进 App 的「码空间 WebUI 地址」。

## 本地网关

在「设置 → 本地模型网关」里开启，其他软件把 Base URL 指向本机地址即可。默认只监听 `127.0.0.1`，打开「允许局域网」后监听 `0.0.0.0`。

| 接口 | 路径 |
| --- | --- |
| OpenAI Chat | `POST /v1/chat/completions` |
| OpenAI Responses | `POST /v1/responses` |
| Anthropic Messages | `POST /v1/messages`、`POST /v1/messages/count_tokens` |
| Anthropic 前缀兼容 | `/v1/anthropic/v1/messages`、`/v1/anthropic/messages` 等 |
| Gemini generateContent | `POST /v1beta/models/{model}:generateContent` |
| Gemini streamGenerateContent | `POST /v1beta/models/{model}:streamGenerateContent`（`?alt=sse`） |
| Gemini countTokens | `POST /v1beta/models/{model}:countTokens` |
| Gemini 模型列表 | `GET /v1beta/models` |
| 模型列表 | `GET /v1/models`（带 `anthropic-version` 或 `x-api-key` 头时返回 Anthropic 列表格式） |
| 健康检查 | `GET /health` |

- **OpenAI 兼容客户端**：Base URL 填 `http://127.0.0.1:8080/v1`
- **Anthropic 客户端**：Base URL 填 `http://127.0.0.1:8080`（SDK 会自己拼 `/v1/messages`）
- **Responses 客户端**：Base URL 填 `http://127.0.0.1:8080/v1`
- **Gemini 客户端**：Base URL 填 `http://127.0.0.1:8080/v1beta`；Key 可用 `x-goog-api-key` 头、`?key=` 参数或 `Authorization: Bearer`
- **模型名**：填 `hkio-agent`（指向 App 里的默认模型），或任一已配置模型的 ID / 显示名
- **API Key**：设置页卡片里显示的网关 Key

```bash
# OpenAI Chat
curl http://127.0.0.1:8080/v1/chat/completions \
  -H "Authorization: Bearer <网关 Key>" \
  -H "Content-Type: application/json" \
  -d '{"model":"hkio-agent","messages":[{"role":"user","content":"你好"}]}'

# Anthropic Messages
curl http://127.0.0.1:8080/v1/messages \
  -H "x-api-key: <网关 Key>" -H "anthropic-version: 2023-06-01" \
  -H "Content-Type: application/json" \
  -d '{"model":"hkio-agent","max_tokens":256,"messages":[{"role":"user","content":"你好"}]}'

# OpenAI Responses
curl http://127.0.0.1:8080/v1/responses \
  -H "Authorization: Bearer <网关 Key>" -H "Content-Type: application/json" \
  -d '{"model":"hkio-agent","input":"你好"}'

# Gemini generateContent
curl "http://127.0.0.1:8080/v1beta/models/hkio-agent:generateContent" \
  -H "x-goog-api-key: <网关 Key>" -H "Content-Type: application/json" \
  -d '{"contents":[{"role":"user","parts":[{"text":"你好"}]}]}'
```

支持流式（SSE）与工具调用；请求超时 120 秒。

## 构建

本项目不使用 Gradle，直接调用 Android SDK 工具手工构建。

### 需要

- JDK 17（`JAVA_HOME`）
- Android SDK：`platforms/android-34/android.jar` 与 `build-tools/34.0.0/`（含 d8、apksigner）
- `aapt2` 与 `zipalign`（能运行的 arm64/桌面版本；`AAPT2`、`ZIPALIGN` 环境变量可覆盖路径）

### 命令

```bash
export JAVA_HOME=/path/to/jdk17
export ANDROID_SDK=/path/to/android-sdk

./build.sh debug      # 产出 HkioAgent-debug-<version>.apk
./verify.sh           # 静态自检：结构 / 清单 / 签名 / 组件
```

首次构建时如果没有签名密钥，脚本会在 `keystore/hkio.keystore` 自动生成一个本地密钥（别名 `Hkio`，密码 `android`）；也可以通过 `KEYSTORE`、`KS_ALIAS`、`KS_PASS` 环境变量指定自己的密钥。

构建流程：`aapt2 compile` → `aapt2 link`（生成 R.java）→ `javac`（source/target 8）→ `d8` → 打包 `classes.dex` → `zipalign` → `apksigner`（v1+v2+v3）。

### Shizuku 依赖

`libs/` 下放的是 Shizuku 官方 AAR 解包出的 jar（版本 13.1.5），来源为 Maven Central：

- `dev.rikka.shizuku:api:13.1.5`
- `dev.rikka.shizuku:provider:13.1.5`
- `dev.rikka.shizuku:aidl:13.1.5`
- `dev.rikka.shizuku:shared:13.1.5`

**注意**：`shizuku-aidl` 与 `shizuku-shared` 不能省——缺少 `moe.shizuku.server.*` 会让 Shizuku 在运行时抛 `NoClassDefFoundError`。

## 代码结构

```
app/src/com/dsh/agent/
├── core/          Json（手写解析器）、Log、EventBus、App、Util
├── llm/           Provider/ModelConfig/Message/Tool/ChatClient/ModelStore/LlmFactory
│   ├── openai/    OpenAiClient（Chat Completions + Responses，含工具调用降级）
│   ├── anthropic/ AnthropicClient（messages + tool_use 流式分片）
│   └── gemini/    GeminiClient（streamGenerateContent + functionCall）
├── store/         SecureStore（AndroidKeyStore AES-GCM 加密 API Key）
├── shizuku/       ShizukuGateway（授权/状态/进程）、Shell（三级回退执行）
├── automation/    UiNode/ScreenReader/InputController/Action/Executor/AgentEngine
├── commander/     CommandAssistant/CommandSafety/CommandHistory/CmdPrompt
├── gateway/       GatewayConfig/LocalGateway/GatewayPrompt
└── ui/            MainActivity + 四个页面 + 模型编辑页 + GatewayCard
```

`libs/` 下是 Shizuku 官方 AAR 解包出的 jar；`INTERFACE.md` 是模块之间的接口约定（开发文档）。

## 已知限制

- 手工构建未做 manifest merge，Shizuku 所需的 `moe.shizuku.manager.permission.API_V23` 是手写声明。
- 没有 FileProvider，日志导出走文本分享而非附件。
- 界面使用框架原生控件 + 自绘 drawable 模拟 Material 3（因为无法引入 androidx.material）。
- 网关的 usage token 计数恒为 0（不做假估算），`count_tokens` 按字符数粗估。
- 网关对图片输入只做了忽略处理，不转发多模态。

## License

MIT
