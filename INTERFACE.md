# AgentAPK 共享接口契约（所有子代理必须遵守）

包名 `com.dsh.agent`。纯 Java（无 Kotlin、无 Gradle、无第三方库，除已放入 libs 的 Shizuku AAR）。
编译：javac -source 8 -target 8 -bootclasspath android.jar:core-lambda-stubs.jar。
**不要使用** Java 8 之后再新的语言特性（无 var、无 switch 表达式、无 text block、无 record）。
可以用 lambda、try-with-resources、java.util、java.util.concurrent、org.json 的替代（**自行写 JSON 工具**，见 core/Json.java 契约）。
不要在代码里用 android 的 org.json（API 34 有，但为了统一，本项目自带 core/Json.java，全部用它）。

## 共享基类/工具（由 core 子代理实现，其他人只调用）

### core/Json.java
```java
package com.dsh.agent.core;
public final class Json {
  public static final class JsonException extends RuntimeException { public JsonException(String m){super(m);} }
  // 值类型：null / Boolean / Number(Double or Long) / String / List<Object> / Map<String,Object>
  public static Object parse(String s);
  public static String write(Object o);              // 紧凑
  public static String writePretty(Object o);
  public static Map<String,Object> obj(Object o);    // 强转，失败抛 JsonException
  public static java.util.List<Object> arr(Object o);
  public static String str(Map<String,Object> m, String k, String def);
  public static int i(Map<String,Object> m, String k, int def);
  public static boolean b(Map<String,Object> m, String k, boolean def);
  public static long l(Map<String,Object> m, String k, long def);
}
```

### core/Log.java
```java
package com.dsh.agent.core;
public final class Log {
  public static final int MAX = 3000;          // 环形缓冲条数
  public interface Sink { void onLog(String line); }
  public static void add(Sink sink, String tag, String msg);
  public static void d(String tag, String msg);
  public static void e(String tag, String msg, Throwable t);
  public static String dump();                 // 全量导出（给「导出日志」用）
  public static void clear();
  public static java.util.List<String> recent(int n);
}
```

### core/EventBus.java
```java
package com.dsh.agent.core;
public final class EventBus {
  public interface Listener { void onEvent(String type, Object payload); }
  public static void register(Listener l);
  public static void unregister(Listener l);
  public static void post(String type, Object payload);   // 主线程回调
  public static final String RUN_UPDATE="run.update", RUN_CHAT="run.chat", CMD_OUTPUT="cmd.output",
      STATUS="status", CONFIG_CHANGED="config.changed", TOAST="toast";
}
```

### core/App.java
```java
package com.dsh.agent.core;
public final class App extends android.app.Application {
  public static App get();
  public static android.content.Context ctx();
  public static boolean ready();               // 全局初始化完成（异步）
  public interface ReadyCb { void onReady(); }
  public static void whenReady(ReadyCb cb);
  // 全局任务执行器
  public static java.util.concurrent.ExecutorService io();     // 有界：核心线程 4，最大 32
  public static void ui(Runnable r);
}
```

## llm 层（llm 子代理实现）

### llm/Provider.java
```java
package com.dsh.agent.llm;
public enum Provider { OPENAI_CHAT, OPENAI_COMPATIBLE_CHAT, OPENAI_RESPONSES, ANTHROPIC_MESSAGES,
  GEMINI_GENERATE_CONTENT, DEEPSEEK_CHAT, OPENROUTER, OLLAMA, LMSTUDIO, CUSTOM_BASE_URL }
```
兼容形式（用户可选）：**OpenAI Chat Completions（及所有 OpenAI 兼容网关）/ OpenAI Responses / Anthropic Messages / Gemini generateContent / Ollama 本地 / 自定义 BaseURL**。

### llm/ModelConfig.java（可变 POJO，字段公开，方便表单绑定）
```java
package com.dsh.agent.llm;
public class ModelConfig {
  public String id = "";            // uuid
  public String name = "";          // 显示名，如 "GPT-4o"
  public Provider provider = Provider.OPENAI_CHAT;
  public String baseUrl = "";       // 如 https://api.openai.com/v1
  public String apiKey = "";
  public String model = "";         // 模型 id，如 gpt-4o
  public String systemPrompt = "";
  public double temperature = 0.7;
  public int maxTokens = 2048;
  public boolean stream = true;
  public java.util.Map<String,String> extraHeaders = new java.util.LinkedHashMap<>();
  public java.util.Map<String,String> extraBody = new java.util.LinkedHashMap<>();
  public int timeoutSec = 120;
  public String toJson();                 // 用 Json.write
  public static ModelConfig fromJson(String);
  public ModelConfig copy();
  public String describe();               // "name · provider · model"
}
```

### llm/ChatClient.java
```java
package com.dsh.agent.llm;
public interface ChatClient {
  interface StreamCb {
    void onDelta(String text);
    void onReasoningDelta(String text);   // 可空实现
    void onDone(String fullText);
    void onError(Throwable t);
  }
  void chat(java.util.List<Message> msgs, java.util.List<Tool> tools, StreamCb cb); // 异步，自己用 App.io()
  void cancel();
  boolean isBusy();
}
```

### llm/Message.java
```java
package com.dsh.agent.llm;
public class Message {
  public enum Role { SYSTEM, USER, ASSISTANT, TOOL }
  public Role role; public String text; public String reasoning;
  public String toolCallId; public String toolName;
  public java.util.List<ToolCall> toolCalls;   // assistant 发起
  public String imageBase64;                   // 可选多模态
  public static Message sys(String s); public static Message user(String s);
  public static Message assistant(String s); public static Message tool(String callId, String name, String content);
  public java.util.Map<String,Object> toWire(Provider p);
}
```

### llm/Tool.java
```java
package com.dsh.agent.llm;
public class Tool {
  public String name, description;
  public java.util.Map<String,Object> parameters;   // JSON Schema
  public Tool(String name, String description, java.util.Map<String,Object> params);
  public java.util.Map<String,Object> toSchema(Provider p);
}
```

### llm/ToolCall.java
```java
package com.dsh.agent.llm;
public class ToolCall { public String id, name; public String argumentsJson; }
```

### llm/LlmFactory.java
```java
package com.dsh.agent.llm;
public final class LlmFactory {
  public static ChatClient create(ModelConfig cfg);
  public static String defaultBaseUrl(Provider p);
  public static java.util.List<Provider> all();
  public static String label(Provider p);            // 中文显示名
}
```
要求：HTTP 用 `HttpURLConnection`，SSE 流式解析；**必须支持 tool calling**（OpenAI tools / Anthropic tools / Gemini functionDeclarations），OpenAI 兼容网关要容忍 `tools` 不被支持（降级为纯文本 JSON 指令）。
所有网络调用必须设置超时，并且在 Android 上传文件用 base64；不要引入 okhttp。

### llm/ModelStore.java
```java
package com.dsh.agent.llm;
public final class ModelStore {   // 存 SharedPreferences("models")
  public static java.util.List<ModelConfig> list();
  public static ModelConfig get(String id);
  public static void save(ModelConfig c);       // 有 id 则更新，无则新增并生成 uuid
  public static void delete(String id);
  public static String activeId();               // Agent 用的主模型
  public static void setActiveId(String id);
}
```

## store 层（会用到 Android Keystore 加密 API key）
### store/SecureStore.java
```java
package com.dsh.agent.store;
public final class SecureStore {   // AES/GCM + AndroidKeyStore，明文永不落盘
  public static void put(String k, String v);
  public static String get(String k, String def);
  public static void remove(String k);
  public static java.util.Set<String> keys();
}
```

## shizuku 层
### shizuku/ShizukuGateway.java
```java
package com.dsh.agent.shizuku;
public final class ShizukuGateway {
  public enum Mode { NONE, SHIZUKU, ROOT, ADB_LOCAL }
  public static Mode mode();
  public static boolean isAlive();
  public static int uid();                      // 服务端 uid
  public static void refresh();                 // 重新探测 + 申请权限
  public static void requestPermission();
  public static String statusText();            // 给 UI 展示
  public interface Cb { void onResult(boolean ok, String msg); }
  public static void ensure(Cb cb);             // 无权限则自动弹授权
  public static void release();
}
```
必须以 Binder 方式调用 Shizuku（`Shizuku.checkSelfPermission` / `requestPermission` / `ShizukuBinderWrapper` + `SystemServiceHelper.getSystemService(android.os.IBinder, "android.app.IActivityManager")` 等）。**不要用反射拿 hidden API 之外的东西**；允许用 reflection 调 IActivityManager/IAccessibilityManager 的 AIDL stub：
- `android.app.IActivityManager$Stub.asInterface(IBinder)`
- `android.view.accessibility.IAccessibilityManager$Stub` 不存在于 SDK 接口，**用 `ShizukuBinderWrapper(IBinder).wrap()`**
统一放在 `shizuku/SystemApi.java`，方法签名用反射或 `android.app.IActivityManager` 真接口（SDK 里有 IActivityManager 吗？没有——所以全部反射 + AIDL 接口通过 `Class.forName("android.app.IActivityManager$Stub")`）。

### shizuku/Shell.java
```java
package com.dsh.agent.shizuku;
public final class Shell {
  public static final class Result { public int code; public String out; public String err;
    public String all(){return out + (err.isEmpty()?"":("\n"+err));} }
  public interface Cb { void onLine(String line, boolean isErr); void onDone(Shell.Result r); }
  public static Result exec(String cmd, int timeoutSec);              // 同步（自己别在 UI 线程调）
  public static void execAsync(String cmd, Cb cb);                    // 流式
  /** 在指定 uid 下执行：1=shell? 用 --user / run-as */
  public static Result execAs(int uid, String cmd, int timeoutSec);
  public static void cancelAll();
}
```
实现：Shizuku.newProcess(String[] cmd,String[] env,String dir)（Shizuku 13 提供 `Shizuku.newProcess`），或 `ShizukuBinderWrapper` 包 `IApplicationThread` 太复杂，**优先 `Shizuku.newProcess`**。

## automation 层
### automation/Action.java
```java
package com.dsh.agent.automation;
public class Action {
  public enum Kind { CLICK, LONG_CLICK, SWIPE, TAP_XY, TYPE, KEY, LAUNCH_APP, KILL_APP,
    OPEN_URL, WAIT, WAIT_TEXT, SCREENSHOT, DUMP_UI, SCROLL, BACK, HOME, RECENTS, NOTIFICATIONS,
    SHELL, SET_TEXT, READ_CLIPBOARD, WRITE_CLIPBOARD, UNKNOWN }
  public Kind kind; public java.util.Map<String,Object> args; public String raw;
  public static Action parse(com.dsh.agent.core.Json-like Map)   // 从模型返回的 JSON 解析
}
```

### automation/UiNode.java
```java
package com.dsh.agent.automation;
public class UiNode {
  public int index; public String text, desc, viewId, cls, pkg; public String bounds; // [x1,y1][x2,y2]
  public boolean clickable, editable, scrollable, enabled, checked, focused, selected;
  public int depth; public java.util.List<UiNode> children;
  public int cx(); public int cy();
  public String oneLine();          // "12 text=确定 desc=… id=com.x:id/ok clickable"
  public static String flatten(java.util.List<UiNode> nodes);  // 每行一个，带编号
}
```

### automation/ScreenReader.java（Shizuku uiautomator dump）
```java
package com.dsh.agent.automation;
public final class ScreenReader {
  public static java.util.List<UiNode> dump(int timeoutSec);   // 解析 /data/local/tmp/window_dump.xml
  public static String dumpRaw(int timeoutSec);
  public static UiNode find(java.util.List<UiNode> roots, int index);
  public static java.util.List<UiNode> search(java.util.List<UiNode> roots, String textOrDesc, boolean exact);
}
```

### automation.InputController.java（Shizuku 执行 input / am 命令）
```java
package com.dsh.agent.automation;
public final class InputController {
  public static boolean click(int x,int y);
  public static boolean longClick(int x,int y,int ms);
  public static boolean swipe(int x1,int y1,int x2,int y2,int ms);
  public static boolean tapNode(UiNode n);
  public static boolean type(String text);                 // 走 clipboard + paste 兜底
  public static boolean setText(UiNode n, String text);
  public static boolean key(String keyName);               // back/home/recents/enter/delete…
  public static boolean launch(String pkg, String activity);
  public static boolean forceStop(String pkg);
  public static boolean openUrl(String url);
  public static boolean scroll(int direction);
  public static java.lang.String screenshotTo(String path);
}
```

### automation/AgentEngine.java  ← **核心：GUI Agent 循环**
```java
package com.dsh.agent.automation;
public class AgentEngine {
  public static final class Options {
    public ModelConfig model;
    public String userTask = "";
    public int maxSteps = 25;
    public boolean useVision = false;       // 截图给多模态模型
    public boolean confirmBeforeTap = false;
    public boolean autoDump = true;
    public long stepDelayMs = 400;
  }
  public interface Listener {
    void onStep(int i, String thought);        // 模型的思考（step 标题）
    void onAction(Action a, String result);    // 已执行
    void onChat(Message m);                    // 完整对话流（UI 渲染）
    void onFinish(boolean ok, String summary);
    void onError(Throwable t);
  }
  public AgentEngine(Options o, Listener l);
  public void start();      // 后台线程跑
  public void stop();
  public boolean isRunning();
  public static java.util.List<com.dsh.agent.llm.Tool> tools();   // 暴露给模型的工具 schema
}
```
Agent 工具集（JSON schema，给模型）：`ui_dump` / `tap` / `tap_index` / `long_press` / `swipe` / `type_text` / `press_key` / `launch_app` / `open_url` / `screenshot` / `wait` / `shell` / `ask_user` / `finish`。
循环：dump 屏幕 → 把「屏幕摘要 + 任务 + 历史动作」给模型 → 模型调用工具 → 执行 → 再 dump，最多 maxSteps 步。

## commander 层（命令助手）
### commander/CommandAssistant.java
```java
package com.dsh.agent.commander;
public final class CommandAssistant {
  public static final class Turn { public String role, text; public long ts; }
  public static java.util.List<Turn> history();
  public static void clear();
  /** 执行命令（Shizuku shell），并把输出交给模型点评；返回原文 */
  public static void runAndReview(String cmd, ModelConfig m, Cb cb);
  public static void ask(String question, String attachedOutput, ModelConfig m, Cb cb);
  public interface Cb { void onChunk(String text); void onDone(String full); void onError(Throwable t); }
}
```
命令助手要有：命令历史、危险命令确认（rm -rf /、dd、mkfs、> /dev/block 等）、输出截断到 N 字符再喂模型、一键复制、一键「让 AI 解释这条输出」。

## ui 层
### ui/MainActivity.java — 底部导航（Material 3 风格：MaterialToolbar + BottomNavigationView + 页面 Fragment 或纯 View 切换）
页面：
1. **Agent**：任务输入、模型选择、运行/停止、步骤时间线（RecyclerView 卡片）、屏幕预览
2. **命令**：命令输入框、执行、流式输出、AI 点评气泡、提问输入
3. **模型**：模型列表 + 新增/编辑（Provider 下拉「兼容形式」、BaseUrl、Key、Model、温度、maxTokens、system prompt、测试连接）
4. **设置**：Shizuku 状态与授权、权限、日志导出、关于

### ui/AgentFragment.java, ui/CommandFragment.java, ui/ModelsFragment.java, ui/SettingsFragment.java
### ui/ModelEditActivity.java （兼容形式下拉 + 表单）
### ui/ChatAdapter.java, ui/StepAdapter.java （RecyclerView 适配器）
### ui/Theme：`@android:style/Theme.Material.Light.NoActionBar`（Material 但免第三方库）。用 CardView？没有 support lib →
**不要用 androidx / material 库**（没有 aar）。全部用原生 View + 自绘 drawable（res/drawable 里写 shape XML 做出 Material 卡片圆角/阴影效果）。

## 重要约束
- 无 Jetpack/AndroidX：Activity/Fragment 用 android.app.*，RecyclerView 不存在 → 用 ListView + 自定义 Adapter，或 ScrollView+LinearLayout 动态加卡片。
- 无 OkHttp：用 HttpURLConnection。
- 无 Gson：用自带 core/Json。
- 图标：用 res/drawable 的 vector drawable（XML 手写 path）或 emoji 文本，不要图片资源。
- 所有长任务在 App.io() 执行，UI 回调 App.ui()。
- 不要在代码里写 `System.out`；用 core/Log。
