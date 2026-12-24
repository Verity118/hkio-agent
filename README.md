# Hkio Agent

一个借助 Shizuku 提权的 Android AI Agent 应用：配置自己的模型 API，让模型通过 GUI 自动化完成手机上的各种操作；同时附带命令助手和一个本地多协议模型网关。

- 包名：`com.dsh.agent`
- 版本：1.0.10（versionCode 11）
- minSdk 26 / targetSdk 34
- 纯 Java，**无 Gradle、无 AndroidX、无第三方库**（Shizuku API 除外）
- 安装包内置 Android 可执行的 `gh` / `ssh` 运行时（arm64-v8a，约 18MB），APK 约 19MB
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


## 连接公共 DSH

设置页的「连接公共 DSH」卡片只有一个入口 **「连接公共 DSH（WebUI）」**；点击后先通过**三重警告**：

1. **可能有别人的对话记录**：公共 DSH 是共享实例，里面可能包含别人的对话记录、文件和工作区；看到的内容不一定属于你，请勿删除或修改别人的东西。
2. **服务器存储空间有限**：共享资源，上传大文件或保存太多对话可能把空间用满、导致服务不可用。
3. **最终确认**：点「继续连接」后，App 会用**自带的** `gh` / `ssh`（随 APK 安装）执行 `gh codespace ssh` 在码空间里运行启动脚本并显示输出；不需要 Termux、Shizuku 或 Root。

确认后 App 用内置运行时执行：

```bash
gh codespace ssh -c <码空间> -- bash -lc "echo <base64> | base64 -d | bash"
```

启动脚本在码空间里运行：

- 先检查 `http://127.0.0.1:3080/`，返回 `200/302/303/401` 就认为 DSH 已在运行：优先从当前日志（`/tmp/dsh-web.log`）取最新的带 `token` 地址，没有则用上次保存在 `~/.dsh-web-url` 的地址；校验通过后输出 `DSH_ALREADY_RUNNING` 和 `DSH_URL=`，**不重启**，App 直接打开 WebUI。地址无效时才会重启 DSH 获取新地址。
- 没在运行：确认 `dsh` 已安装后，后台启动
  `dsh --profile web --host 127.0.0.1 --port 3080 --no-open --public-url https://<码空间>-3080.app.github.dev --trusted-host <码空间>-3080.app.github.dev`，
  轮询日志（最多约 2 分钟）拿到带 token 的地址并校验可访问，保存到 `~/.dsh-web-url`，输出 `DSH_STARTED` 和 `DSH_URL=`。
- 启动失败输出 `DSH_START_FAILED` 和日志尾部；码空间里没有 `dsh` 时输出 `DSH_NOT_INSTALLED`。

App 用深色输出对话框实时显示命令输出。成功后自动打开脚本返回的最新 `DSH_URL`（App 不会自己拼地址）。失败时留在对话框展示退出码和输出，可点「取消」或「仍然打开网页」（打开 App 里已保存的公共 DSH 地址）。启动期间不能重复点击；离开设置页或取消会终止命令，旧回调会被丢弃。`gh codespace ssh` 偶发连接超时/中断（如 `context deadline exceeded`）时，App 会自动重试一次，仍失败则提示再点一次。

### 依赖与权限

- **内置运行时**：APK 的 `lib/arm64-v8a/` 里带了这个 App 使用的 `gh`、`ssh`、`ssh-keygen` 和它们所需的 OpenSSL/Kerberos/ldns 等库（来自 Termux 的 Android aarch64 构建，已用 `patchelf` 改成 `$ORIGIN` 依赖并改名，避免与系统库冲突）。安装时由系统解压到 `nativeLibraryDir`；App 首次连接时在应用私有目录 `files/runtime/bin` 建 `gh` / `ssh` / `ssh-keygen` 链接，并把该目录放到 `PATH` 最前面，因此 `gh` 内部调用 `ssh` / `ssh-keygen` 也会用内置版本。
- 运行时由 App **以自身权限**执行（`Shell.execAsyncDirect`），不调用 Shizuku / Root；`HOME` 是应用私有的 `files/gh-home`，`TMPDIR` 是 `files/runtime/tmp`。**不需要 Termux、Shizuku、Root，也不写入 `/data/local`。**
- 只有 **arm64-v8a** 设备可用；APK 里没有 armeabi-v7a/x86 版本。内置运行时缺失（例如被系统剥离）或跑不起来时会明确报 `BUNDLED_RUNTIME_MISSING` / `BUNDLED_RUNTIME_BROKEN`，不会假装成功。
- 首次连接会先跑 `gh --version` 和 `ssh -V` 自检；找不到 `gh`/`ssh` 会报 `GH_NOT_FOUND` / `SSH_NOT_FOUND`（正常不应出现）。
- **GitHub 凭据**：优先级为「设置 → 更新 → GitHub 令牌」里你填的第一个令牌 → **安装包内置令牌**（只授予 `codespace` 权限）→ 内置 `$HOME` 里的 `gh hosts.yml`（不继承 Termux 的 `gh auth login`）。使用内置令牌时，日志只显示「使用安装包内置的 GitHub 令牌（仅 codespace 权限）」，不显示令牌本身。三者都没有时会在连接前直接报 `GH_AUTH_MISSING`。
  - 内置令牌在构建期用「签名证书 SHA-256 + 固定串」经 PBKDF2 派生的 AES-256-GCM 密钥加密，密文作为 `assets/builtin_token.bin` 打进 APK；运行时 App 读取自己的签名证书重新推导密钥解密，缓存在应用私有的加密存储里。**代码仓库里没有任何明文令牌**，只有密文。
  - **这不是保密手段**：解密逻辑和证书都在 APK 里，拿到安装包的人仍可解出令牌。因此内置令牌只授予 `codespace` scope；APK 一旦被下载，这个令牌就等于半公开，需要时请到 GitHub 吊销并换新（换 `secrets/builtin_gh_token.txt` 后重新构建即可）。
  - 未配置自己的令牌时，检查更新也会用内置令牌（它能读公开的 Releases API）提高限额。
- `gh` 需要访问 Codespaces 的权限：优先使用「设置 → 更新 → GitHub 令牌」里配置的第一个令牌（作为 `GH_TOKEN` 传给根 App 内置的 `gh`），该令牌要有 `codespace` 权限。
- 手机浏览器打开 `https://<码空间>-3080.app.github.dev` 时，码空间转发的 3080 端口默认是 **private**：浏览器需要先登录 GitHub 并完成回跳；如果还是打不开，在码空间 Ports 面板把 3080 设为 public（或改用 `gh` 配置里的转发地址）。

### 配置项

卡片里的「连接设置」打开「公共 DSH 连接设置」弹窗，两项保存在本机：

- **公共 DSH WebUI 地址**：例如 `https://<码空间>-3080.app.github.dev/?token=...`；`token` 是 DSH 的登录令牌（会自动换成 cookie，DSH 重启后 token 会变）。也可以粘贴最新地址。
- **码空间名称（可选，留空则从地址推导）**：留给 `gh codespace ssh -c` 使用；留空时从地址主机名推导（`https://<名称>-3080.app.github.dev` → `<名称>`）。

### 码空间里怎么装 DSH

码空间对应仓库（`Verity118/-`）里的 `.devcontainer/devcontainer.json` 会在 Codespace 创建/启动时：

- `postCreateCommand`：`npm install -g @deepseek-ai/dsh`
- `postStartCommand`：`dsh --profile web --host 127.0.0.1 --port 3080 --no-open`（DSH 不接受 `0.0.0.0` 通配绑定，必须绑具体地址，这里绑 `127.0.0.1` 以便端口转发）
- 转发端口 `3080`（`forwardPorts`）

码空间里没有 `dsh` 时启动脚本会报 `DSH_NOT_INSTALLED`，在码空间终端执行 `npm install -g @deepseek-ai/dsh` 即可。也可以在码空间 Ports 面板拿到 3080 的转发地址和 `?token=` 后填入「公共 DSH WebUI 地址」。

### 常见失败排查

- `GH_NOT_FOUND` / `SSH_NOT_FOUND`：内置运行时的命令链接没有出现在 `PATH` 里（正常不应出现，除非运行时准备失败）。重启 App 再试；仍失败请把输出发给开发者。
- `BUNDLED_RUNTIME_MISSING`：APK 里没有 arm64 运行时，或系统安装时剥离了 native 库（此 APK 只支持 arm64-v8a）。
- `BUNDLED_RUNTIME_BROKEN`：内置 `gh`/`ssh` 在这台手机上跑不起来，输出里会有各自的版本报错。这不是令牌或码空间的问题，请把输出发给开发者。
- `GH_AUTH_MISSING`：没有配置 GitHub 令牌，安装包里的内置令牌也解不开/已失效，内置 `gh` 也没有登录配置（例如安装包被换过签名）。到「设置 → 更新 → GitHub 令牌」添加一个有 `codespace` 权限的令牌即可。
- `DSH_NOT_INSTALLED`：码空间里没有安装 `dsh`，在码空间终端执行 `npm install -g @deepseek-ai/dsh`。
- 令牌问题：检查「设置 → 更新 → GitHub 令牌」里第一个令牌是否有 `codespace` 权限；同时确认码空间名称是否正确。
- `DSH_START_FAILED`：对话框里有 DSH 日志尾部，常见原因是 3080 端口占用、启动报错或码空间存储空间满；排查后可点「仍然打开网页」用已保存地址。
- 取消 / 超时：取消、离开设置页会终止命令并丢弃旧回调，重新点「连接公共 DSH」即可；脚本轮询地址最多约 2 分钟，整个命令约 7 分钟超时（连接阶段偶发超时会自动重试一次），超时或连接慢时先确认 GitHub 网络可达再重试。码空间 30 分钟无活动会自动 Shutdown，下次连接会先唤醒它。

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

构建流程：`aapt2 compile` → `aapt2 link`（生成 R.java）→ `javac`（source/target 8）→ `d8` → 打包 `classes.dex` + `native/arm64-v8a/*.so` → `zipalign` → `apksigner`（v1+v2+v3）。

内置运行时放在仓库的 `native/arm64-v8a/`（由 `build.sh` 打进 APK 的 `lib/arm64-v8a/`）。
内置令牌：构建时若存在 `secrets/builtin_gh_token.txt`（被 `.gitignore` 忽略，命令 `./build.sh` 自动检测），会用 `tools/SealToken.java` 把它加密成 `assets/builtin_token.bin` 打进 APK（明文从不进 APK、不进源码）；没有该文件时构建出的 APK 不含内置令牌。安装包里的令牌为**最小权限**（只授予 `codespace` scope）。生成密文用的密钥来自签名证书 SHA-256，App 运行时用自己的签名证书解密，换签名后旧密文解不开。

这些文件来自 Termux 的 `gh 2.108.0` 与 `openssh 10.6p2-1`（aarch64），处理方式：

1. 把 `gh` / `ssh` / `ssh-keygen` 改名为 `libgh.so` / `libssh.so` / `libsshkeygen.so`（Android 安装到 `lib/` 下的文件才能被执行）；
2. 把依赖库改成不冲突的名字（`libcrypto.so.4` → `libghio_crypto.so` 等）；
3. 对每个 ELF 用 `patchelf --set-rpath '$ORIGIN'`，并给改名后的库设置 `SONAME`；主程序的 `NEEDED` 指向新名字。

Android 安装/更新 APK 时会把 `lib/arm64-v8a/` 下的文件解压到 `nativeLibraryDir`（权限 755），App 用自己的 uid 直接执行；APK manifest 里设置了 `android:extractNativeLibs="true"`。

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
