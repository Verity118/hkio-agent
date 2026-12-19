package com.dsh.agent.llm.openai;

import com.dsh.agent.core.App;
import com.dsh.agent.core.Json;
import com.dsh.agent.core.Log;
import com.dsh.agent.llm.ChatClient;
import com.dsh.agent.llm.Message;
import com.dsh.agent.llm.ModelConfig;
import com.dsh.agent.llm.Provider;
import com.dsh.agent.llm.Tool;
import com.dsh.agent.llm.ToolCall;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * OpenAI 协议客户端：一份实现同时覆盖 Chat Completions 与 Responses 两种后端形态。
 *
 * <p><b>端点选择</b>（由 {@link ModelConfig#provider} 决定，见 {@link #endpoint()}）：
 * <ul>
 *   <li>{@code OPENAI_CHAT / OPENAI_COMPATIBLE_CHAT / DEEPSEEK_CHAT / OPENROUTER / OLLAMA /
 *       LMSTUDIO / CUSTOM_BASE_URL} → {@code POST {base}/chat/completions}</li>
 *   <li>{@code OPENAI_RESPONSES} → {@code POST {base}/responses}（input 数组、output_text、
 *       function_call 输出项）</li>
 * </ul>
 * 如果 base 只有主机名（没有路径），自动补 {@code /v1}；base 已经写到端点则原样使用。</p>
 *
 * <p><b>流式</b>：{@code Accept: text/event-stream}，逐行解析 {@code data: {...}}，
 * 支持 {@code [DONE]}；同时容忍网关吞掉 stream、直接回整段 JSON（自动降级为非流式解析）。</p>
 *
 * <p><b>工具调用</b>：请求体带 {@code tools:[{type:"function",function:{name,description,
 * parameters}}]} 与 {@code tool_choice:"auto"}；流式按 {@code choices[0].delta.tool_calls[].index}
 * 累加 id / name / arguments 分片，流结束后组装成 {@link ToolCall} 列表放进
 * {@link #lastMessage()}。{@link StreamCb#onDone(String)} 只拿得到正文，所以 AgentEngine 必须在
 * onDone 之后调用 {@link #lastMessage()} 取完整消息（含 toolCalls）。</p>
 *
 * <p><b>思考过程</b>：流里出现 {@code reasoning_content}（DeepSeek）或 {@code reasoning}
 * （OpenRouter 等）时回调 {@link StreamCb#onReasoningDelta(String)}。</p>
 *
 * <p><b>兼容性降级</b>：部分 OpenAI 兼容网关不认识 {@code tools} / {@code tool_choice}，
 * 返回 400 时自动去掉这两个字段、在系统提示后追加「只输出一个 JSON 对象」的约束，重试一次。</p>
 *
 * <p><b>线程</b>：{@link #chat} 立刻返回，请求跑在 {@link App#io()}；
 * {@link #cancel()} 关闭连接中断当前流，取消后不会再回调 onDone / onError。</p>
 */
public class OpenAiClient implements ChatClient {

    private static final String TAG = "OpenAi";

    /** 连接超时固定 20s（握手失败要尽快报错）。 */
    private static final int CONNECT_TIMEOUT_MS = 20000;
    /** 错误响应体最多读这么多字符，避免刷屏。 */
    private static final int ERR_LIMIT = 4000;
    /** 单行 data 最多缓存多少字符，防坏流把内存拖爆。 */
    private static final int MAX_FRAME_CHARS = 512 * 1024;

    /** 降级后追加给模型的约束：没有 tools 字段，只能让它吐 JSON 文本。 */
    static final String NO_TOOLS_HINT = "你必须只输出一个 JSON 对象，不要输出其他文字";

    private static final ChatClient.StreamCb NOOP = new ChatClient.StreamCb() {
        @Override public void onDelta(String text) {}
        @Override public void onReasoningDelta(String text) {}
        @Override public void onDone(String fullText) {}
        @Override public void onError(Throwable t) {}
    };

    private final ModelConfig cfg;
    /** 是否走 Responses API（对象创建时固定，中途不切换）。 */
    private final boolean responsesApi;

    /** 最近一次收完的 assistant 消息（可能只带 toolCalls、正文为空）。 */
    private volatile Message lastAssistantMessage;

    private volatile HttpURLConnection conn;
    private volatile Thread worker;
    private volatile boolean cancelled;
    private volatile boolean busy;

    public OpenAiClient(ModelConfig cfg) {
        ModelConfig c = cfg == null ? new ModelConfig() : cfg;
        if (c.provider == null) c.provider = Provider.CUSTOM_BASE_URL;
        this.cfg = c;
        this.responsesApi = c.provider == Provider.OPENAI_RESPONSES;
    }

    // ==================================================================
    // ChatClient
    // ==================================================================

    /**
     * 最近一次成功完成的 assistant 消息：正文、reasoning、toolCalls 都在里面。
     * 约定 AgentEngine 在 {@code onDone} 之后调用它；每次 {@link #chat} 开始时会清空。
     */
    public Message lastMessage() {
        return lastAssistantMessage;
    }

    /** 本次请求是否走 Responses API（诊断 / 日志用）。 */
    public boolean isResponsesApi() {
        return responsesApi;
    }

    public ModelConfig config() {
        return cfg;
    }

    @Override
    public boolean isBusy() {
        return busy;
    }

    @Override
    public void chat(final List<Message> msgs, final List<Tool> tools, final ChatClient.StreamCb cb) {
        final ChatClient.StreamCb call = cb == null ? NOOP : cb;
        if (busy) {
            call.onError(new IllegalStateException("上一个请求还没结束，请先 cancel() 或等 onDone"));
            return;
        }
        if (msgs == null || msgs.isEmpty()) {
            call.onError(new IllegalArgumentException("消息列表为空"));
            return;
        }
        cancelled = false;
        busy = true;
        lastAssistantMessage = null;
        try {
            App.io().execute(new Runnable() {
                @Override
                public void run() {
                    worker = Thread.currentThread();
                    try {
                        doChat(msgs, tools, call);
                    } catch (Throwable t) {
                        if (cancelled) {
                            Log.d(TAG, "请求已取消，不回调 onError");
                        } else {
                            Log.e(TAG, "chat 失败: " + describe(t), t);
                            safeOnError(call, t);
                        }
                    } finally {
                        busy = false;
                        worker = null;
                        closeQuietly();
                    }
                }
            });
        } catch (Throwable t) {
            busy = false;
            safeOnError(call, t);
        }
    }

    @Override
    public void cancel() {
        cancelled = true;
        closeQuietly();
        Thread w = worker;
        if (w != null) {
            try {
                w.interrupt();
            } catch (Throwable ignored) {}
        }
    }

    // ==================================================================
    // 主流程
    // ==================================================================

    private void doChat(List<Message> msgs, List<Tool> tools, ChatClient.StreamCb cb) throws IOException {
        final String url = endpoint();
        final boolean hasTools = tools != null && !tools.isEmpty();
        boolean degraded = false;

        for (int attempt = 1; attempt <= 2; attempt++) {
            if (cancelled) throw new IOException("cancelled by client");
            if (attempt == 2 && !degraded) break; // 只会因为降级才重试

            String payload = responsesApi
                    ? buildResponsesBody(msgs, tools, degraded)
                    : buildChatBody(msgs, tools, degraded);
            byte[] bytes = payload.getBytes("UTF-8");
            Log.d(TAG, "POST " + maskKey(url)
                    + " model=" + safe(cfg.model)
                    + " stream=" + cfg.stream
                    + " msgs=" + msgs.size()
                    + " tools=" + (degraded ? 0 : (hasTools ? tools.size() : 0))
                    + (degraded ? " [已降级:去掉 tools]" : "")
                    + " bytes=" + bytes.length);

            try {
                streamRequest(url, bytes, cb);
                return;
            } catch (HttpError e) {
                if (!degraded && hasTools && shouldDegrade(e)) {
                    degraded = true;
                    Log.d(TAG, "服务端不支持 tools/tool_choice（HTTP " + e.code + "），"
                            + "去掉 tools 后再试一次；错误: " + brief(e.detail, 240));
                    continue;
                }
                throw e;
            }
        }
        throw new IOException("请求重试后仍失败");
    }

    /**
     * 只有「400/422 + 错误文本提到 tools」才降级。
     * 别的 400（模型名错、参数错）直接抛，避免掩盖真实配置问题。
     */
    private static boolean shouldDegrade(HttpError e) {
        if (e == null) return false;
        if (e.code != 400 && e.code != 422) return false;
        String low = e.detail == null ? "" : e.detail.toLowerCase(java.util.Locale.US);
        if (low.length() == 0) return false;
        return low.indexOf("tools") >= 0 || low.indexOf("tool_choice") >= 0
                || low.indexOf("tool choice") >= 0 || low.indexOf("function calling") >= 0;
    }

    // ==================================================================
    // HTTP
    // ==================================================================

    private void streamRequest(String url, byte[] bytes, ChatClient.StreamCb cb) throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        conn = c;
        try {
            c.setConnectTimeout(CONNECT_TIMEOUT_MS);
            c.setReadTimeout(readTimeoutMs());
            c.setRequestMethod("POST");
            c.setDoOutput(true);
            c.setDoInput(true);
            c.setUseCaches(false);
            c.setRequestProperty("Content-Type", "application/json; charset=utf-8");
            c.setRequestProperty("Accept", "text/event-stream");
            // 显式关掉压缩：有些实现会为了 gzip 攒包，SSE 会整段迟到
            c.setRequestProperty("Accept-Encoding", "identity");
            String key = cfg.apiKey == null ? "" : cfg.apiKey.trim();
            if (key.length() > 0) c.setRequestProperty("Authorization", "Bearer " + key);
            applyExtraHeaders(c);

            OutputStream os = c.getOutputStream();
            try {
                os.write(bytes);
                os.flush();
            } finally {
                try {
                    os.close();
                } catch (Throwable ignored) {}
            }

            int code = c.getResponseCode();
            if (code < 200 || code >= 300) {
                // 先读错误流；个别服务端把错误也发在正常流上，再兜底读一次
                String body = readAll(c.getErrorStream(), ERR_LIMIT);
                if (body.length() == 0) {
                    try {
                        body = readAll(c.getInputStream(), ERR_LIMIT);
                    } catch (Throwable ignored) {}
                }
                throw new HttpError(code, safe(c.getResponseMessage()), scrub(body));
            }

            Log.d(TAG, "HTTP " + code + " content-type=" + safe(c.getContentType()));
            InputStream in = c.getInputStream();
            if (in == null) throw new IOException("响应没有内容");
            consume(in, cb);
        } finally {
            conn = null;
            try {
                c.disconnect();
            } catch (Throwable ignored) {}
        }
    }

    private void applyExtraHeaders(HttpURLConnection c) {
        if (cfg.extraHeaders == null || cfg.extraHeaders.isEmpty()) return;
        for (Map.Entry<String, String> e : cfg.extraHeaders.entrySet()) {
            if (e == null) continue;
            String k = e.getKey() == null ? "" : e.getKey().trim();
            if (k.length() == 0) continue;
            String v = e.getValue() == null ? "" : e.getValue();
            try {
                c.setRequestProperty(k, v);
            } catch (Throwable t) {
                // Android 对少数受限头会抛 IllegalArgumentException，跳过而不是整单失败
                Log.d(TAG, "忽略无法设置的请求头: " + k);
            }
        }
    }

    private int readTimeoutMs() {
        int sec = cfg.timeoutSec;
        if (sec < 5) sec = 5;
        if (sec > 900) sec = 900;
        return sec * 1000;
    }

    // ==================================================================
    // 响应读取（SSE / 整段 JSON）
    // ==================================================================

    /**
     * 读响应：优先按 SSE 逐帧分发；如果第一行不是 {@code data:} 而是 JSON 本体，
     * 说明网关忽略了 stream，按整段 JSON 解析。
     */
    private void consume(InputStream in, ChatClient.StreamCb cb) throws IOException {
        BufferedReader br = new BufferedReader(new InputStreamReader(in, "UTF-8"), 8192);
        ChatStream chat = responsesApi ? null : new ChatStream(cb);
        ResponsesStream resp = responsesApi ? new ResponsesStream(cb) : null;

        StringBuilder whole = new StringBuilder();
        boolean jsonMode = false;
        int frames = 0;
        String line;
        while ((line = br.readLine()) != null) {
            if (cancelled) throw new IOException("cancelled by client");
            if (jsonMode) {
                whole.append(line).append('\n');
                continue;
            }
            String t = line.trim();
            if (t.length() == 0 || t.startsWith(":")) continue;   // 心跳 / 空行
            if (!t.startsWith("data:")) {
                // 非 SSE 的整段 JSON（有的网关会无视 stream:true）
                if (t.charAt(0) == '{' || t.charAt(0) == '[') {
                    jsonMode = true;
                    whole.append(line).append('\n');
                }
                // event: / id: / retry: 这类字段直接忽略，事件类型在 data JSON 里都有
                continue;
            }
            String data = t.substring(5).trim();
            if (data.toLowerCase(java.util.Locale.US).startsWith("data:")) {
                data = data.substring(5).trim();                  // 容错双 data: 前缀
            }
            if ("[DONE]".equals(data)) {
                Log.d(TAG, "收到 [DONE]");
                break;
            }
            if (data.length() == 0) continue;
            if (data.length() > MAX_FRAME_CHARS) {
                Log.e(TAG, "跳过超大 SSE 帧（" + data.length() + " 字符）", null);
                continue;
            }
            frames++;
            dispatchFrame(data, chat, resp);
        }

        if (jsonMode) {
            Log.d(TAG, "非 SSE 响应，按整段 JSON 解析");
            String body = whole.toString();
            handleWholeBody(body, cb);
            return;
        }
        if (frames == 0) throw new IOException("响应里没有任何 SSE data 行");
        if (chat != null) chat.finish();
        if (resp != null) resp.finish();
    }

    /** 一帧 data：解析成对象后交给对应状态机；坏帧只记日志，不中断整条流。 */
    private void dispatchFrame(String data, ChatStream chat, ResponsesStream resp) throws IOException {
        Map<String, Object> root;
        try {
            root = asObj(Json.parse(data));
        } catch (RuntimeException e) {
            Log.d(TAG, "跳过无法解析的 data 帧: " + brief(data, 200));
            return;
        }
        if (root == null) return;
        if (resp != null) resp.onEvent(root);
        else if (chat != null) chat.onFrame(root);
    }

    /** 非流式兜底：解析一次性返回的完整对象。 */
    private void handleWholeBody(String body, ChatClient.StreamCb cb) throws IOException {
        Map<String, Object> root;
        try {
            root = asObj(Json.parse(body));
        } catch (RuntimeException e) {
            throw new IOException("响应不是合法 JSON: " + brief(body, 300));
        }
        if (root == null) throw new IOException("响应不是 JSON 对象: " + brief(body, 300));
        if (responsesApi) parseWholeResponses(root, body, cb);
        else parseWholeChat(root, body, cb);
    }

    // ------------------------------------------------------------ Chat 整段

    private void parseWholeChat(Map<String, Object> root, String body, ChatClient.StreamCb cb)
            throws IOException {
        Map<String, Object> err = asObj(root.get("error"));
        if (err != null) throw new IOException("API 错误: " + errorText(err));

        List<Object> choices = asList(root.get("choices"));
        if (choices == null || choices.isEmpty()) {
            String msg = asStr(root.get("message"));
            if (!isEmpty(msg)) throw new IOException("API 错误: " + scrub(msg));
            throw new IOException("响应缺少 choices: " + brief(body, 300));
        }
        Map<String, Object> choice = asObj(choices.get(0));
        if (choice == null) throw new IOException("响应里 choices[0] 不是对象");

        String text = "";
        String reasoning = "";
        List<ToolCall> calls = new ArrayList<ToolCall>();

        Map<String, Object> message = asObj(choice.get("message"));
        if (message == null) message = asObj(choice.get("delta"));
        if (message != null) {
            String c = contentText(message.get("content"));
            if (c != null) text = c;
            reasoning = firstNonEmpty(asStr(message.get("reasoning_content")),
                    asStr(message.get("reasoning")));
            calls.addAll(parseCalls(message.get("tool_calls"), message.get("function_call")));
        }
        String finish = asStr(choice.get("finish_reason"));
        publish(text, reasoning, calls, finish, cb, true);
    }

    // ------------------------------------------------------------ Responses 整段

    private void parseWholeResponses(Map<String, Object> root, String body, ChatClient.StreamCb cb)
            throws IOException {
        Map<String, Object> err = asObj(root.get("error"));
        if (err != null) throw new IOException("API 错误: " + errorText(err));
        String status = asStr(root.get("status"));
        if ("failed".equals(status)) {
            Map<String, Object> e2 = asObj(root.get("error"));
            throw new IOException("Responses 失败"
                    + (e2 == null ? ": " + brief(body, 300) : ": " + errorText(e2)));
        }

        String text = asStr(root.get("output_text"));
        if (text == null) text = "";
        String reasoning = "";
        List<ToolCall> calls = new ArrayList<ToolCall>();

        List<Object> output = asList(root.get("output"));
        if (output != null) {
            for (int i = 0; i < output.size(); i++) {
                Map<String, Object> item = asObj(output.get(i));
                if (item == null) continue;
                String type = asStr(item.get("type"));
                if ("message".equals(type)) {
                    List<Object> parts = asList(item.get("content"));
                    if (parts == null) continue;
                    for (int k = 0; k < parts.size(); k++) {
                        Map<String, Object> p = asObj(parts.get(k));
                        if (p == null) continue;
                        String pt = asStr(p.get("type"));
                        if ("output_text".equals(pt) || "text".equals(pt)) {
                            String tx = asStr(p.get("text"));
                            if (!isEmpty(tx)) text = text + tx;
                        } else if ("refusal".equals(pt)) {
                            String rf = asStr(p.get("refusal"));
                            if (!isEmpty(rf)) text = text + rf;
                        }
                    }
                } else if ("reasoning".equals(type)) {
                    List<Object> parts = asList(item.get("summary"));
                    reasoning = reasoning + joinTexts(parts);
                } else if ("function_call".equals(type)) {
                    calls.add(buildCall(asStr(item.get("call_id")), asStr(item.get("id")),
                            asStr(item.get("name")), argText(item.get("arguments"))));
                }
            }
        }
        publish(text, reasoning, calls, status, cb, true);
    }

    // ==================================================================
    // Chat Completions 流状态机
    // ==================================================================

    private final class ChatStream {
        private final ChatClient.StreamCb cb;
        private final StringBuilder text = new StringBuilder();
        private final StringBuilder reasoning = new StringBuilder();
        private final Map<Integer, ToolAcc> calls = new LinkedHashMap<Integer, ToolAcc>();
        private String finishReason;

        ChatStream(ChatClient.StreamCb cb) {
            this.cb = cb;
        }

        void onFrame(Map<String, Object> root) throws IOException {
            Map<String, Object> err = asObj(root.get("error"));
            if (err != null) throw new IOException("API 错误: " + errorText(err));

            List<Object> choices = asList(root.get("choices"));
            if (choices == null || choices.isEmpty()) {
                // 有些网关在流末尾单独发一帧 usage / 顶层 message，这里只记日志
                if (root.get("usage") == null && root.get("message") != null) {
                    Log.d(TAG, "忽略无 choices 的帧: " + brief(Json.write(root), 160));
                }
                return;
            }
            Map<String, Object> choice = asObj(choices.get(0));
            if (choice == null) return;

            String fr = asStr(choice.get("finish_reason"));
            if (!isEmpty(fr)) finishReason = fr;

            Map<String, Object> delta = asObj(choice.get("delta"));
            if (delta == null) delta = asObj(choice.get("message"));   // 非流式帧兜底
            if (delta != null) applyDelta(delta);
        }

        private void applyDelta(Map<String, Object> d) {
            String piece = contentText(d.get("content"));
            if (!isEmpty(piece)) {
                text.append(piece);
                cb.onDelta(piece);
            }

            String r = asStr(d.get("reasoning_content"));
            if (isEmpty(r)) r = asStr(d.get("reasoning"));
            if (!isEmpty(r)) {
                reasoning.append(r);
                cb.onReasoningDelta(r);
            }

            List<Object> tcs = asList(d.get("tool_calls"));
            if (tcs != null) {
                for (int k = 0; k < tcs.size(); k++) {
                    Map<String, Object> pieceObj = asObj(tcs.get(k));
                    if (pieceObj == null) continue;
                    int idx = intOf(pieceObj.get("index"), k);
                    ToolAcc acc = acc(idx);
                    acc.mergeId(asStr(pieceObj.get("id")));
                    Map<String, Object> fn = asObj(pieceObj.get("function"));
                    if (fn != null) {
                        acc.mergeName(asStr(fn.get("name")));
                        acc.addArgs(argText(fn.get("arguments")));
                    } else {
                        acc.mergeName(asStr(pieceObj.get("name")));
                        acc.addArgs(argText(pieceObj.get("arguments")));
                    }
                }
            }

            // 老式 function_call（旧版 OpenAI / 部分自建网关）
            Map<String, Object> legacy = asObj(d.get("function_call"));
            if (legacy != null) {
                ToolAcc acc = acc(-1);
                acc.mergeName(asStr(legacy.get("name")));
                acc.addArgs(argText(legacy.get("arguments")));
            }
        }

        private ToolAcc acc(int idx) {
            Integer key = Integer.valueOf(idx);
            ToolAcc a = calls.get(key);
            if (a == null) {
                a = new ToolAcc();
                calls.put(key, a);
            }
            return a;
        }

        void finish() {
            List<ToolCall> out = new ArrayList<ToolCall>();
            List<Integer> keys = new ArrayList<Integer>(calls.keySet());
            Collections.sort(keys);
            for (int i = 0; i < keys.size(); i++) {
                ToolAcc a = calls.get(keys.get(i));
                if (a == null) continue;
                if (isEmpty(a.name) && a.args.length() == 0) continue;
                out.add(a.build());
            }
            publish(text.toString(), reasoning.toString(), out, finishReason, cb, false);
        }
    }

    // ==================================================================
    // Responses API 流状态机
    // ==================================================================

    private final class ResponsesStream {
        private final ChatClient.StreamCb cb;
        private final StringBuilder text = new StringBuilder();
        private final StringBuilder reasoning = new StringBuilder();
        /** 插入顺序就是模型给出的调用顺序。 */
        private final Map<String, ToolAcc> calls = new LinkedHashMap<String, ToolAcc>();
        /** output_index -> 规范 key（有了 item_id 之后就不再按 index 记）。 */
        private final Map<String, String> alias = new LinkedHashMap<String, String>();
        private String status;

        ResponsesStream(ChatClient.StreamCb cb) {
            this.cb = cb;
        }

        void onEvent(Map<String, Object> ev) throws IOException {
            String type = asStr(ev.get("type"));
            if (type == null) type = "";

            if ("error".equals(type)) {
                Map<String, Object> err = asObj(ev.get("error"));
                if (err == null) err = ev;
                throw new IOException("Responses 流错误: " + errorText(err));
            }
            if ("response.failed".equals(type)) {
                Map<String, Object> resp = asObj(ev.get("response"));
                Map<String, Object> err = resp == null ? null : asObj(resp.get("error"));
                throw new IOException("Responses 失败: "
                        + (err == null ? brief(Json.write(ev), 300) : errorText(err)));
            }

            if ("response.output_text.delta".equals(type)) {
                String piece = asStr(ev.get("delta"));
                if (!isEmpty(piece)) {
                    text.append(piece);
                    cb.onDelta(piece);
                }
                return;
            }
            if ("response.reasoning_summary_text.delta".equals(type)
                    || "response.reasoning_text.delta".equals(type)
                    || "response.reasoning.delta".equals(type)) {
                String piece = asStr(ev.get("delta"));
                if (!isEmpty(piece)) {
                    reasoning.append(piece);
                    cb.onReasoningDelta(piece);
                }
                return;
            }
            if ("response.output_item.added".equals(type)) {
                Map<String, Object> item = asObj(ev.get("item"));
                if (item != null) absorbItem(item, ev, false);
                return;
            }
            if ("response.output_item.done".equals(type)) {
                Map<String, Object> item = asObj(ev.get("item"));
                if (item != null) absorbItem(item, ev, true);
                return;
            }
            if ("response.function_call_arguments.delta".equals(type)) {
                String piece = asStr(ev.get("delta"));
                if (!isEmpty(piece)) acc(canon(ev, null)).addArgs(piece);
                return;
            }
            if ("response.function_call_arguments.done".equals(type)) {
                ToolAcc a = acc(canon(ev, null));
                String args = asStr(ev.get("arguments"));
                if (a.args.length() == 0 && !isEmpty(args)) a.addArgs(args);
                return;
            }
            if ("response.completed".equals(type) || "response.incomplete".equals(type)) {
                Map<String, Object> resp = asObj(ev.get("response"));
                if (resp != null) {
                    String st = asStr(resp.get("status"));
                    if (!isEmpty(st)) status = st;
                    // 有的网关只给 completed 里的完整 output，不逐 delta 发
                    if (text.length() == 0 && calls.isEmpty()) absorbOutput(resp.get("output"));
                }
                return;
            }
            // response.created / in_progress / content_part.* / output_text.done 等一律忽略
        }

        /** 从 output item 里吸收 function_call 的元信息（id / call_id / name / 完整 arguments）。 */
        private void absorbItem(Map<String, Object> item, Map<String, Object> ev, boolean done) {
            String type = asStr(item.get("type"));
            if (!"function_call".equals(type)) return;
            String key = canon(ev, asStr(item.get("id")));
            ToolAcc a = acc(key);
            a.mergeId(asStr(item.get("call_id")));
            if (isEmpty(a.id)) a.mergeId(asStr(item.get("id")));
            a.mergeName(asStr(item.get("name")));
            String args = argText(item.get("arguments"));
            if (done && a.args.length() == 0 && !isEmpty(args)) a.addArgs(args);
        }

        /** response.completed 里的 response.output 兜底解析。 */
        private void absorbOutput(Object outputObj) {
            List<Object> output = asList(outputObj);
            if (output == null) return;
            for (int i = 0; i < output.size(); i++) {
                Map<String, Object> item = asObj(output.get(i));
                if (item == null) continue;
                String type = asStr(item.get("type"));
                if ("function_call".equals(type)) {
                    ToolAcc a = acc("out-" + i);
                    a.mergeId(asStr(item.get("call_id")));
                    a.mergeName(asStr(item.get("name")));
                    a.addArgs(argText(item.get("arguments")));
                } else if ("message".equals(type)) {
                    String t = joinTexts(asList(item.get("content")));
                    if (!isEmpty(t)) text.append(t);
                } else if ("reasoning".equals(type)) {
                    String r = joinTexts(asList(item.get("summary")));
                    if (!isEmpty(r)) reasoning.append(r);
                }
            }
        }

        /**
         * 同一次调用在不同事件里带的标识不一样：output_item.added 往往只有 output_index，
         * 而 arguments.delta 只带 item_id。这里把两套标识归一，避免同一次调用被拆成两条。
         */
        private String canon(Map<String, Object> ev, String itemId) {
            String idx = asStr(ev.get("output_index"));
            String item = isEmpty(itemId) ? asStr(ev.get("item_id")) : itemId;
            String idxKey = isEmpty(idx) ? null : ("idx:" + idx);
            if (!isEmpty(item)) {
                if (idxKey != null) {
                    String prev = alias.put(idxKey, item);
                    if (!isEmpty(prev) && !prev.equals(item)) mergeAcc(prev, item);
                }
                return item;
            }
            if (idxKey != null) {
                String mapped = alias.get(idxKey);
                if (!isEmpty(mapped)) return mapped;
                return idxKey;
            }
            return "anon-" + calls.size();
        }

        /** 把旧 key 下的分片并进新 key（先到先得，缺什么补什么）。 */
        private void mergeAcc(String from, String to) {
            ToolAcc src = calls.remove(from);
            if (src == null) return;
            ToolAcc dst = acc(to);
            dst.mergeId(src.id);
            dst.mergeName(src.name);
            if (src.args.length() > 0) dst.addArgs(src.args.toString());
        }

        private ToolAcc acc(String key) {
            String k = key == null ? "" : key;
            ToolAcc a = calls.get(k);
            if (a == null) {
                a = new ToolAcc();
                calls.put(k, a);
            }
            return a;
        }

        void finish() {
            List<ToolCall> out = new ArrayList<ToolCall>();
            for (ToolAcc a : calls.values()) {
                if (a == null) continue;
                if (isEmpty(a.name) && a.args.length() == 0) continue;
                out.add(a.build());
            }
            publish(text.toString(), reasoning.toString(), out, status, cb, false);
        }
    }

    // ==================================================================
    // 请求体：Chat Completions
    // ==================================================================

    private String buildChatBody(List<Message> msgs, List<Tool> tools, boolean degraded)
            throws IOException {
        Map<String, Object> body = new LinkedHashMap<String, Object>();
        body.put("model", modelId());
        body.put("messages", chatMessages(msgs, degraded));
        body.put("stream", Boolean.valueOf(cfg.stream));
        body.put("temperature", Double.valueOf(saneTemperature()));
        body.put("max_tokens", Integer.valueOf(saneMaxTokens()));

        if (!degraded && tools != null && !tools.isEmpty()) {
            List<Object> schemas = toolSchemas(tools, Provider.OPENAI_CHAT);
            if (!schemas.isEmpty()) {
                body.put("tools", schemas);
                body.put("tool_choice", "auto");
            }
        }
        mergeExtraBody(body);
        return Json.write(body);
    }

    private List<Object> chatMessages(List<Message> msgs, boolean degraded) {
        List<Object> out = new ArrayList<Object>();
        String sys = systemText(msgs, degraded);
        if (sys.length() > 0) {
            Map<String, Object> m = new LinkedHashMap<String, Object>();
            m.put("role", "system");
            m.put("content", sys);
            out.add(m);
        }
        for (int i = 0; i < msgs.size(); i++) {
            Message m = msgs.get(i);
            if (m == null || m.role == Message.Role.SYSTEM) continue;   // 已并入 system
            out.add(m.toWire(Provider.OPENAI_CHAT));
        }
        return out;
    }

    // ==================================================================
    // 请求体：Responses API
    // ==================================================================

    private String buildResponsesBody(List<Message> msgs, List<Tool> tools, boolean degraded)
            throws IOException {
        Map<String, Object> body = new LinkedHashMap<String, Object>();
        body.put("model", modelId());
        String sys = systemText(msgs, degraded);
        if (sys.length() > 0) body.put("instructions", sys);
        body.put("input", responsesInput(msgs));
        body.put("stream", Boolean.valueOf(cfg.stream));
        body.put("temperature", Double.valueOf(saneTemperature()));
        body.put("max_output_tokens", Integer.valueOf(saneMaxTokens()));

        if (!degraded && tools != null && !tools.isEmpty()) {
            List<Object> schemas = toolSchemas(tools, Provider.OPENAI_RESPONSES);
            if (!schemas.isEmpty()) {
                body.put("tools", schemas);
                body.put("tool_choice", "auto");
            }
        }
        mergeExtraBody(body);
        return Json.write(body);
    }

    /**
     * Responses 的 input 数组是「扁平条目」：普通消息一条，
     * function_call / function_call_output 各自是顶层条目（不能像 Chat 那样塞进 message）。
     */
    private List<Object> responsesInput(List<Message> msgs) {
        List<Object> out = new ArrayList<Object>();
        for (int i = 0; i < msgs.size(); i++) {
            Message m = msgs.get(i);
            if (m == null || m.role == Message.Role.SYSTEM) continue;

            if (m.role == Message.Role.TOOL) {
                Map<String, Object> item = new LinkedHashMap<String, Object>();
                item.put("type", "function_call_output");
                item.put("call_id", m.toolCallId == null ? "" : m.toolCallId);
                String content = m.text == null ? "" : m.text;
                item.put("output", content.length() == 0 ? "(no output)" : content);
                out.add(item);
                continue;
            }

            if (m.role == Message.Role.ASSISTANT) {
                if (m.text != null && m.text.length() > 0) {
                    Map<String, Object> item = new LinkedHashMap<String, Object>();
                    item.put("role", "assistant");
                    List<Object> parts = new ArrayList<Object>();
                    parts.add(textPart("output_text", m.text));
                    item.put("content", parts);
                    out.add(item);
                }
                if (m.hasToolCalls()) {
                    for (int k = 0; k < m.toolCalls.size(); k++) {
                        ToolCall c = m.toolCalls.get(k);
                        if (c == null) continue;
                        Map<String, Object> item = new LinkedHashMap<String, Object>();
                        item.put("type", "function_call");
                        item.put("call_id", c.id == null ? "" : c.id);
                        item.put("name", c.name == null ? "" : c.name);
                        item.put("arguments", c.argumentsJson == null ? "{}" : c.argumentsJson);
                        out.add(item);
                    }
                }
                continue;
            }

            // USER
            List<Object> parts = new ArrayList<Object>();
            String b64 = stripDataUrl(m.imageBase64);
            if (!isEmpty(b64)) {
                Map<String, Object> im = new LinkedHashMap<String, Object>();
                im.put("type", "input_image");
                im.put("image_url", "data:" + sniffMediaType(b64) + ";base64," + b64);
                parts.add(im);
            }
            if (m.text != null && m.text.length() > 0) parts.add(textPart("input_text", m.text));
            if (parts.isEmpty()) continue;
            Map<String, Object> item = new LinkedHashMap<String, Object>();
            item.put("role", "user");
            item.put("content", parts);
            out.add(item);
        }
        return out;
    }

    // ==================================================================
    // 公共请求体片段
    // ==================================================================

    private String modelId() throws IOException {
        String m = cfg.model == null ? "" : cfg.model.trim();
        if (m.length() == 0) throw new IOException("未填写模型 id（模型页的 Model 字段）");
        return m;
    }

    private double saneTemperature() {
        double t = cfg.temperature;
        if (Double.isNaN(t) || Double.isInfinite(t)) return 0.7;
        if (t < 0) return 0;
        if (t > 2) return 2;
        return t;
    }

    private int saneMaxTokens() {
        int n = cfg.maxTokens;
        if (n <= 0) return 2048;
        if (n > 200000) return 200000;
        return n;
    }

    /**
     * 合并系统提示：cfg.systemPrompt + 消息列表里的 SYSTEM 消息（去重），
     * 降级时再追加「只输出一个 JSON 对象」的约束。
     */
    private String systemText(List<Message> msgs, boolean degraded) {
        StringBuilder sb = new StringBuilder();
        String pre = cfg.systemPrompt == null ? "" : cfg.systemPrompt.trim();
        if (pre.length() > 0) sb.append(pre);
        if (msgs != null) {
            for (int i = 0; i < msgs.size(); i++) {
                Message m = msgs.get(i);
                if (m == null || m.role != Message.Role.SYSTEM) continue;
                String t = m.text == null ? "" : m.text.trim();
                if (t.length() == 0 || t.equals(pre) || sb.indexOf(t) >= 0) continue;
                if (sb.length() > 0) sb.append("\n\n");
                sb.append(t);
            }
        }
        if (degraded) {
            if (sb.length() > 0 && sb.indexOf(NO_TOOLS_HINT) < 0) sb.append("\n\n");
            if (sb.indexOf(NO_TOOLS_HINT) < 0) sb.append(NO_TOOLS_HINT);
        }
        return sb.toString();
    }

    // ------------------------------------------------------------ 小工具

    private static Map<String, Object> textPart(String type, String text) {
        Map<String, Object> p = new LinkedHashMap<String, Object>();
        p.put("type", type);
        p.put("text", text == null ? "" : text);
        return p;
    }

    private List<Object> toolSchemas(List<Tool> tools, Provider p) {
        List<Object> out = new ArrayList<Object>();
        for (int i = 0; i < tools.size(); i++) {
            Tool t = tools.get(i);
            if (t == null || isEmpty(t.name)) continue;
            Map<String, Object> schema = t.toSchema(p);
            if (schema == null) continue;
            if (t.description != null && t.description.length() > 0) {
                // toSchema 已经放好 description；缺了就补
                if (!schema.containsKey("description")) schema.put("description", t.description);
            }
            out.add(schema);
        }
        return out;
    }

    private void mergeExtraBody(Map<String, Object> body) {
        if (cfg.extraBody == null || cfg.extraBody.isEmpty()) return;
        for (Map.Entry<String, String> e : cfg.extraBody.entrySet()) {
            if (e == null) continue;
            String k = e.getKey() == null ? "" : e.getKey().trim();
            if (k.length() == 0) continue;
            String v = e.getValue();
            Object val = coerce(v);
            if ("authorization".equalsIgnoreCase(k) || "api-key".equalsIgnoreCase(k)) {
                // 不把密钥塞进 body
                Log.d(TAG, "已忽略 extraBody 里的凭据字段: " + k);
                continue;
            }
            body.put(k, val);
        }
    }

    /** extraBody 是字符串表，纯数字/布尔/对象尽量还原成 JSON 值。 */
    private static Object coerce(String v) {
        if (v == null) return null;
        String t = v.trim();
        if (t.length() == 0) return "";
        char c = t.charAt(0);
        boolean maybeJson = c == '{' || c == '[' || c == '-' || (c >= '0' && c <= '9')
                || "true".equals(t) || "false".equals(t) || "null".equals(t);
        if (maybeJson) {
            try {
                return Json.parse(t);
            } catch (RuntimeException ignored) {}
        }
        return v;
    }

    // ==================================================================
    // 端点
    // ==================================================================

    private String endpoint() throws IOException {
        String base = cfg.baseUrl == null ? "" : cfg.baseUrl.trim();
        if (base.length() == 0) base = com.dsh.agent.llm.LlmFactory.defaultBaseUrl(cfg.provider);
        while (base.endsWith("/")) base = base.substring(0, base.length() - 1);
        if (base.length() == 0) throw new IOException("未填写 BaseURL");
        String path = responsesApi ? "/responses" : "/chat/completions";
        return joinUrl(base, path);
    }

    /**
     * base + 端点。
     * <ul>
     *   <li>base 已经包含该端点 → 原样返回；</li>
     *   <li>base 只有主机名（如 https://api.openai.com）→ 补 /v1；</li>
     *   <li>其余（https://api.deepseek.com/v1、http://localhost:11434/v1、自定义前缀）→ 直接拼。</li>
     * </ul>
     */
    static String joinUrl(String baseIn, String path) {
        String base = baseIn == null ? "" : baseIn.trim();
        while (base.endsWith("/")) base = base.substring(0, base.length() - 1);
        String p = path == null ? "" : path.trim();
        if (p.length() == 0) return base;
        if (!p.startsWith("/")) p = "/" + p;
        if (base.endsWith(p)) return base;
        if (base.endsWith("/chat/completions") || base.endsWith("/responses")) return base;
        if (!hasPath(base)) base = base + "/v1";
        return base + p;
    }

    /** base 是否已经带了路径（"https://host" 算没有）。 */
    private static boolean hasPath(String base) {
        int i = base.indexOf("://");
        String rest = i >= 0 ? base.substring(i + 3) : base;
        return rest.indexOf('/') >= 0;
    }

    // ==================================================================
    // 结果发布
    // ==================================================================

    /**
     * 收尾：组装 Message → 记录 lastMessage → 回调 onDone。
     *
     * @param replayToDelta 非流式路径用：把整段文本补发一次 onDelta / onReasoningDelta，
     *                      让只认增量回调的 UI 也能显示出来（与 AnthropicClient 行为一致）。
     */
    private void publish(String text, String reasoning, List<ToolCall> calls,
                         String finishReason, ChatClient.StreamCb cb, boolean replayToDelta) {
        Message m = new Message();
        m.role = Message.Role.ASSISTANT;
        m.text = text == null ? "" : text;
        if (!isEmpty(reasoning)) m.reasoning = reasoning;
        if (calls != null && !calls.isEmpty()) m.toolCalls = calls;

        int callCount = m.hasToolCalls() ? m.toolCalls.size() : 0;
        Log.d(TAG, "流结束 finish=" + (isEmpty(finishReason) ? "-" : finishReason)
                + " textLen=" + m.text.length()
                + " reasoningLen=" + (m.reasoning == null ? 0 : m.reasoning.length())
                + " toolCalls=" + callCount);

        boolean empty = m.text.length() == 0 && callCount == 0
                && (m.reasoning == null || m.reasoning.length() == 0);
        if (empty) {
            cb.onError(new IOException("模型返回了空内容"
                    + (isEmpty(finishReason) ? "" : ("（finish_reason=" + finishReason + "）"))));
            return;
        }
        lastAssistantMessage = m;
        if (replayToDelta) {
            if (m.text.length() > 0) cb.onDelta(m.text);
            if (!isEmpty(m.reasoning)) cb.onReasoningDelta(m.reasoning);
        }
        // 没有正文但有 toolCalls 时，这里传的就是空串；完整消息走 lastMessage()
        cb.onDone(m.text);
    }

    private static void safeOnError(ChatClient.StreamCb cb, Throwable t) {
        try {
            cb.onError(t);
        } catch (Throwable ignored) {
            Log.d(TAG, "onError 回调自身抛异常，已忽略");
        }
    }

    // ==================================================================
    // 工具调用累加
    // ==================================================================

    /** 一次工具调用的分片累加器。 */
    private static final class ToolAcc {
        String id = "";
        String name = "";
        final StringBuilder args = new StringBuilder();

        void mergeId(String v) {
            if (isEmpty(v) || !isEmpty(id)) return;
            id = v;
        }

        /** 名字可能整段下发、也可能分片；兼容「重复下发完整名字」。 */
        void mergeName(String v) {
            if (isEmpty(v)) return;
            if (isEmpty(name)) {
                name = v;
                return;
            }
            if (v.equals(name)) return;
            if (v.startsWith(name)) {
                name = v;               // 服务端每片都给完整名字，后有前无
                return;
            }
            if (name.startsWith(v)) return;   // 重复的前缀，忽略
            name = name + v;
        }

        void addArgs(String v) {
            if (v == null || v.length() == 0) return;
            args.append(v);
        }

        ToolCall build() {
            ToolCall tc = new ToolCall();
            tc.id = isEmpty(id) ? ("call_" + shortUuid()) : id;
            tc.name = name == null ? "" : name;
            String a = args.toString().trim();
            tc.argumentsJson = a.length() == 0 ? "{}" : a;
            return tc;
        }
    }

    private static ToolCall buildCall(String callId, String itemId, String name, String args) {
        ToolCall tc = new ToolCall();
        String id = isEmpty(callId) ? itemId : callId;
        tc.id = isEmpty(id) ? ("call_" + shortUuid()) : id;
        tc.name = name == null ? "" : name;
        String a = args == null ? "" : args.trim();
        tc.argumentsJson = a.length() == 0 ? "{}" : a;
        return tc;
    }

    private List<ToolCall> parseCalls(Object toolCalls, Object legacyFunctionCall) {
        List<ToolCall> out = new ArrayList<ToolCall>();
        List<Object> tcs = asList(toolCalls);
        if (tcs != null) {
            for (int i = 0; i < tcs.size(); i++) {
                Map<String, Object> tc = asObj(tcs.get(i));
                if (tc == null) continue;
                Map<String, Object> fn = asObj(tc.get("function"));
                String name = fn == null ? asStr(tc.get("name")) : asStr(fn.get("name"));
                Object argObj = fn == null ? tc.get("arguments") : fn.get("arguments");
                out.add(buildCall(asStr(tc.get("id")), null, name, argText(argObj)));
            }
        }
        Map<String, Object> legacy = asObj(legacyFunctionCall);
        if (legacy != null) {
            out.add(buildCall(null, null, asStr(legacy.get("name")),
                    argText(legacy.get("arguments"))));
        }
        return out;
    }

    private static String shortUuid() {
        String s = UUID.randomUUID().toString().replace("-", "");
        return s.length() > 20 ? s.substring(0, 20) : s;
    }

    // ==================================================================
    // JSON / 字符串小工具
    // ==================================================================

    private static final class HttpError extends IOException {
        private static final long serialVersionUID = 1L;

        final int code;
        final String detail;

        HttpError(int code, String msg, String body) {
            super("HTTP " + code + (isEmpty(msg) ? "" : (" " + msg))
                    + (isEmpty(body) ? "" : (": " + brief(body, 800))));
            this.code = code;
            this.detail = (msg == null ? "" : msg) + "\n" + (body == null ? "" : body);
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> asObj(Object o) {
        return (o instanceof Map) ? (Map<String, Object>) o : null;
    }

    @SuppressWarnings("unchecked")
    private static List<Object> asList(Object o) {
        return (o instanceof List) ? (List<Object>) o : null;
    }

    /** 标量 → 字符串；对象/数组 → null（避免把 JSON 文本当成普通字段）。 */
    private static String asStr(Object o) {
        if (o == null) return null;
        if (o instanceof String) return (String) o;
        if (o instanceof Number || o instanceof Boolean) return String.valueOf(o);
        return null;
    }

    /** arguments 可能是字符串，也可能是已经解析好的对象。 */
    private static String argText(Object o) {
        if (o == null) return null;
        if (o instanceof String) return (String) o;
        try {
            return Json.write(o);
        } catch (RuntimeException e) {
            return null;
        }
    }

    /** content 可能是字符串，也可能是 [{type:"text",text}] 分块。 */
    private static String contentText(Object o) {
        if (o == null) return null;
        if (o instanceof String) return (String) o;
        List<Object> parts = asList(o);
        if (parts == null) {
            Map<String, Object> m = asObj(o);
            return m == null ? null : asStr(m.get("text"));
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < parts.size(); i++) {
            Object p = parts.get(i);
            if (p instanceof String) {
                sb.append((String) p);
                continue;
            }
            Map<String, Object> pm = asObj(p);
            if (pm == null) continue;
            String t = asStr(pm.get("text"));
            if (t == null) t = asStr(pm.get("content"));
            if (t != null) sb.append(t);
        }
        return sb.toString();
    }

    private static String joinTexts(List<Object> parts) {
        if (parts == null || parts.isEmpty()) return "";
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < parts.size(); i++) {
            Map<String, Object> p = asObj(parts.get(i));
            if (p == null) continue;
            String t = asStr(p.get("text"));
            if (!isEmpty(t)) sb.append(t);
        }
        return sb.toString();
    }

    private static String errorText(Map<String, Object> err) {
        if (err == null) return "unknown";
        String msg = asStr(err.get("message"));
        if (isEmpty(msg)) msg = asStr(err.get("detail"));
        if (isEmpty(msg)) msg = asStr(err.get("error"));
        if (isEmpty(msg)) msg = brief(Json.write(err), 300);
        String type = asStr(err.get("type"));
        String code = asStr(err.get("code"));
        StringBuilder sb = new StringBuilder(msg == null ? "unknown" : msg);
        if (!isEmpty(type)) sb.append(" (type=").append(type).append(')');
        if (!isEmpty(code)) sb.append(" (code=").append(code).append(')');
        return sb.toString();
    }

    private static int intOf(Object o, int def) {
        if (o instanceof Number) return ((Number) o).intValue();
        if (o instanceof String) {
            try {
                return Integer.parseInt(((String) o).trim());
            } catch (NumberFormatException ignored) {}
        }
        return def;
    }

    private static String firstNonEmpty(String a, String b) {
        if (!isEmpty(a)) return a;
        if (!isEmpty(b)) return b;
        return "";
    }

    private static boolean isEmpty(String s) {
        return s == null || s.trim().length() == 0;
    }

    private static String safe(String s) {
        return s == null ? "" : s;
    }

    private static String brief(String s, int max) {
        if (s == null) return "";
        String t = s.replace('\n', ' ').replace('\r', ' ');
        return t.length() <= max ? t : (t.substring(0, max) + "…");
    }

    /** 错误文本里也不留 key。 */
    private String scrub(String s) {
        if (s == null) return "";
        String out = s;
        String k = cfg.apiKey == null ? "" : cfg.apiKey.trim();
        if (k.length() >= 4) out = out.replace(k, "***");
        return out;
    }

    /** 日志里的 URL 打码（万一 base 里被用户塞了 key）。 */
    private String maskKey(String url) {
        String s = url == null ? "" : url;
        int i = s.indexOf("key=");
        if (i >= 0) {
            int end = s.indexOf('&', i);
            s = s.substring(0, i + 4) + "***" + (end >= 0 ? s.substring(end) : "");
        }
        return scrub(s);
    }

    private static String describe(Throwable t) {
        if (t == null) return "unknown";
        String m = t.getMessage();
        return t.getClass().getSimpleName() + (isEmpty(m) ? "" : (": " + brief(m, 300)));
    }

    private static String readAll(InputStream in, int max) {
        if (in == null) return "";
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        byte[] buf = new byte[4096];
        try {
            int n;
            while ((n = in.read(buf)) > 0) {
                bos.write(buf, 0, n);
                if (bos.size() >= max) break;
            }
        } catch (IOException ignored) {
        } finally {
            try {
                in.close();
            } catch (Throwable ignored) {}
        }
        try {
            return new String(bos.toByteArray(), "UTF-8");
        } catch (Exception e) {
            return "";
        }
    }

    private void closeQuietly() {
        HttpURLConnection c = conn;
        conn = null;
        if (c != null) {
            try {
                c.disconnect();
            } catch (Throwable ignored) {}
        }
    }

    private static String stripDataUrl(String b64) {
        if (b64 == null) return null;
        String s = b64.trim();
        if (s.startsWith("data:")) {
            int i = s.indexOf("base64,");
            if (i > 0) return s.substring(i + 7);
        }
        return s;
    }

    private static String sniffMediaType(String b64) {
        if (b64 == null) return "image/jpeg";
        if (b64.startsWith("/9j/")) return "image/jpeg";
        if (b64.startsWith("iVBOR")) return "image/png";
        if (b64.startsWith("R0lGOD")) return "image/gif";
        if (b64.startsWith("UklGR")) return "image/webp";
        return "image/jpeg";
    }
}
