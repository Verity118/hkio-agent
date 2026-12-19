package com.dsh.agent.llm.anthropic;

import com.dsh.agent.core.App;
import com.dsh.agent.core.Json;
import com.dsh.agent.core.Log;
import com.dsh.agent.llm.ChatClient;
import com.dsh.agent.llm.Message;
import com.dsh.agent.llm.ModelConfig;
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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Anthropic Messages API 客户端（流式 SSE）。
 *
 * <p>POST {base}/v1/messages；base 已含 /v1 时不重复拼接。
 * 请求体固定 stream=true，解析 message_start / content_block_start / content_block_delta /
 * content_block_stop / message_delta / message_stop，并把 tool_use 的 input_json_delta 分片
 * 拼回完整 JSON 参数。最后一条 assistant 消息放在 {@link #lastMessage()}。</p>
 */
public class AnthropicClient implements ChatClient {

    private static final String TAG = "Anthropic";
    private static final String DEFAULT_BASE = "https://api.anthropic.com";
    private static final String API_VERSION = "2023-06-01";
    /** 单条错误响应最多读多少字符，避免刷屏。 */
    private static final int ERR_LIMIT = 4000;

    private static final ChatClient.StreamCb NOOP = new ChatClient.StreamCb() {
        @Override public void onDelta(String text) {}
        @Override public void onReasoningDelta(String text) {}
        @Override public void onDone(String fullText) {}
        @Override public void onError(Throwable t) {}
    };

    private final ModelConfig cfg;

    private volatile Message lastAssistantMessage;
    private volatile HttpURLConnection conn;
    private volatile Thread worker;
    private volatile InputStream stream;
    private volatile boolean cancelled;
    private volatile boolean busy;

    public AnthropicClient(ModelConfig cfg) {
        this.cfg = cfg == null ? new ModelConfig() : cfg;
    }

    /** 最近一次成功收完的 assistant 消息（可能是 tool_use）。 */
    public Message lastMessage() {
        return lastAssistantMessage;
    }

    @Override
    public boolean isBusy() {
        return busy;
    }

    @Override
    public void chat(final List<Message> msgs, final List<Tool> tools, final ChatClient.StreamCb cb) {
        final ChatClient.StreamCb call = cb == null ? NOOP : cb;
        if (busy) {
            call.onError(new IllegalStateException("AnthropicClient 正在处理上一个请求"));
            return;
        }
        cancelled = false;
        busy = true;
        try {
            App.io().execute(new Runnable() {
                @Override
                public void run() {
                    worker = Thread.currentThread();
                    try {
                        doChat(msgs, tools, call);
                    } catch (Throwable t) {
                        if (cancelled) {
                            Log.d(TAG, "请求已取消");
                        } else {
                            Log.e(TAG, "chat 失败: " + describe(t), t);
                            busy = false;   // 回调里就能直接发下一个请求
                            call.onError(t);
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
            call.onError(t);
        }
    }

    @Override
    public void cancel() {
        cancelled = true;
        Thread w = worker;
        if (w != null) {
            try {
                w.interrupt();
            } catch (Throwable ignored) {}
        }
        abortIo();
    }

    // ------------------------------------------------------------------ HTTP

    private void doChat(List<Message> msgs, List<Tool> tools, ChatClient.StreamCb cb) throws IOException {
        if (cancelled) throw new IOException("cancelled by client");
        final String url = endpoint();
        String payload = buildBody(msgs, tools);
        byte[] bytes = payload.getBytes("UTF-8");
        Log.d(TAG, "POST " + maskKey(url) + " model=" + cfg.model + " bytes=" + bytes.length);

        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        conn = c;
        int timeoutMs = Math.max(5, cfg.timeoutSec <= 0 ? 120 : cfg.timeoutSec) * 1000;
        try {
            c.setConnectTimeout(timeoutMs);
            c.setReadTimeout(timeoutMs);
            c.setRequestMethod("POST");
            c.setDoOutput(true);
            c.setUseCaches(false);
            c.setRequestProperty("content-type", "application/json");
            c.setRequestProperty("accept", "text/event-stream");
            c.setRequestProperty("x-api-key", cfg.apiKey == null ? "" : cfg.apiKey);
            c.setRequestProperty("anthropic-version", API_VERSION);
            if (cfg.extraHeaders != null) {
                for (Map.Entry<String, String> e : cfg.extraHeaders.entrySet()) {
                    if (e.getKey() == null || e.getKey().trim().isEmpty()) continue;
                    c.setRequestProperty(e.getKey().trim(), e.getValue() == null ? "" : e.getValue());
                }
            }
            OutputStream os = c.getOutputStream();
            os.write(bytes);
            os.flush();
            os.close();

            int code = c.getResponseCode();
            if (code < 200 || code >= 300) {
                String err = readAll(code >= 400 ? c.getErrorStream() : c.getInputStream(), ERR_LIMIT);
                throw new IOException("HTTP " + code + " " + safe(c.getResponseMessage()) + " " + brief(err, 800));
            }
            String ct = c.getContentType();
            Log.d(TAG, "HTTP " + code + " content-type=" + (ct == null ? "?" : ct));

            InputStream in = c.getInputStream();
            stream = in;
            BufferedReader br = new BufferedReader(new InputStreamReader(in, "UTF-8"), 8192);
            readSse(br, cb);
        } finally {
            try {
                c.disconnect();
            } catch (Throwable ignored) {}
        }
    }

    /**
     * 逐行读 SSE；顺便容忍「网关把 stream 吞掉、直接回整段 JSON」和 OpenAI 风格 [DONE]。
     */
    private void readSse(BufferedReader br, ChatClient.StreamCb cb) throws IOException {
        AnthropicStream st = new AnthropicStream(cb);
        String eventName = null;
        StringBuilder whole = new StringBuilder();
        boolean jsonMode = false;
        int dataFrames = 0;

        String line;
        while ((line = br.readLine()) != null) {
            if (cancelled) throw new IOException("cancelled by client");
            String t = line.trim();
            if (!jsonMode) {
                if (t.isEmpty()) {
                    eventName = null;
                    continue;
                }
                if (t.startsWith(":")) continue;                 // 心跳 / 注释
                if (t.startsWith("event:")) {
                    eventName = t.substring(6).trim();
                    continue;
                }
                if (t.charAt(0) == '{' || t.charAt(0) == '[') {   // 非 SSE 兜底
                    jsonMode = true;
                    whole.append(line).append('\n');
                    continue;
                }
                if (!t.startsWith("data:")) continue;
                String data = t.substring(5).trim();
                if (data.isEmpty() || "[DONE]".equals(data)) continue;
                dataFrames++;
                st.onFrame(data, eventName);
            } else {
                whole.append(line).append('\n');
            }
        }

        if (jsonMode) {
            Log.d(TAG, "非 SSE 响应，按整段 JSON 解析");
            handleWholeBody(whole.toString(), cb);
            return;
        }
        if (dataFrames == 0) {
            throw new IOException("响应里没有任何 SSE data 行");
        }
        st.finish();
    }

    /** 非流式兜底：解析一次性返回的 message 对象。 */
    private void handleWholeBody(String body, ChatClient.StreamCb cb) throws IOException {
        Map<String, Object> root;
        try {
            root = asObj(Json.parse(body));
        } catch (RuntimeException e) {
            throw new IOException("响应不是合法 JSON: " + brief(body, 400));
        }
        if (root == null) throw new IOException("响应不是 JSON 对象: " + brief(body, 400));
        Map<String, Object> err = asObj(root.get("error"));
        if (err != null) throw new IOException("API 错误: " + asStr(err.get("message")));
        if (root.get("content") == null) throw new IOException("响应缺少 content: " + brief(body, 400));

        StringBuilder text = new StringBuilder();
        List<ToolCall> calls = new ArrayList<>();
        List<Object> content = asList(root.get("content"));
        if (content != null) {
            for (Object o : content) {
                Map<String, Object> b = asObj(o);
                if (b == null) continue;
                String type = asStr(b.get("type"));
                if ("text".equals(type)) {
                    String tx = asStr(b.get("text"));
                    if (tx != null && !tx.isEmpty()) {
                        text.append(tx);
                        cb.onDelta(tx);
                    }
                } else if ("tool_use".equals(type)) {
                    ToolCall tc = new ToolCall();
                    String id = asStr(b.get("id"));
                    tc.id = isEmpty(id) ? ("toolu_" + java.util.UUID.randomUUID().toString()) : id;
                    tc.name = asStr(b.get("name"));
                    tc.argumentsJson = inputJson(b.get("input"));
                    calls.add(tc);
                }
            }
        }
        publish(text.toString(), null, calls, cb);
    }

    // ------------------------------------------------------------- SSE state

    /** 一次流的状态机：文本分片、tool_use 分片、停止原因。 */
    private final class AnthropicStream {
        private final ChatClient.StreamCb cb;
        private final StringBuilder text = new StringBuilder();
        private final StringBuilder reasoning = new StringBuilder();
        private final List<ToolCall> calls = new ArrayList<>();
        private final Map<Integer, Block> blocks = new LinkedHashMap<>();
        private String stopReason;

        AnthropicStream(ChatClient.StreamCb cb) {
            this.cb = cb;
        }

        void onFrame(String data, String eventName) throws IOException {
            Map<String, Object> ev;
            try {
                ev = asObj(Json.parse(data));
            } catch (RuntimeException e) {
                Log.d(TAG, "跳过坏的 data 行: " + brief(data, 200));
                return;
            }
            if (ev == null) return;

            String type = asStr(ev.get("type"));
            if (isEmpty(type)) type = eventName == null ? "" : eventName;

            if ("error".equals(type) || ev.get("error") != null) {
                Map<String, Object> err = asObj(ev.get("error"));
                String msg = err == null ? asStr(ev.get("message")) : asStr(err.get("message"));
                String kind = err == null ? "" : asStr(err.get("type"));
                throw new IOException("Anthropic 流错误"
                        + (isEmpty(kind) ? "" : (" (" + kind + ")"))
                        + ": " + safe(msg));
            }

            if ("message_start".equals(type)) {
                Map<String, Object> m = asObj(ev.get("message"));
                if (m != null) {
                    String mStop = asStr(m.get("stop_reason"));
                    if (!isEmpty(mStop) && !"null".equals(mStop)) stopReason = mStop;
                    List<Object> content = asList(m.get("content"));
                    if (content != null) {
                        for (int i = 0; i < content.size(); i++) {
                            startBlock(i, asObj(content.get(i)));
                        }
                    }
                }
                return;
            }

            if ("content_block_start".equals(type)) {
                startBlock(intOf(ev.get("index"), blocks.size()), asObj(ev.get("content_block")));
                return;
            }

            if ("content_block_delta".equals(type)) {
                int idx = intOf(ev.get("index"), 0);
                Map<String, Object> d = asObj(ev.get("delta"));
                if (d == null) return;
                String dt = asStr(d.get("type"));
                if ("text_delta".equals(dt)) {
                    String piece = asStr(d.get("text"));
                    if (piece != null && !piece.isEmpty()) {
                        block(idx, "text").buf.append(piece);
                        text.append(piece);
                        cb.onDelta(piece);
                    }
                } else if ("input_json_delta".equals(dt)) {
                    String piece = asStr(d.get("partial_json"));
                    if (piece != null && !piece.isEmpty()) {
                        block(idx, "tool_use").buf.append(piece);
                    }
                } else if ("thinking_delta".equals(dt)) {
                    String piece = asStr(d.get("thinking"));
                    if (piece != null && !piece.isEmpty()) {
                        reasoning.append(piece);
                        cb.onReasoningDelta(piece);
                    }
                }
                return;
            }

            if ("content_block_stop".equals(type)) {
                finishBlock(intOf(ev.get("index"), 0));
                return;
            }

            if ("message_delta".equals(type)) {
                Map<String, Object> d = asObj(ev.get("delta"));
                if (d != null) {
                    String sr = asStr(d.get("stop_reason"));
                    if (!isEmpty(sr) && !"null".equals(sr)) stopReason = sr;
                }
                return;
            }

            if ("message_stop".equals(type)) {
                for (Integer key : new ArrayList<Integer>(blocks.keySet())) {
                    finishBlock(key.intValue());
                }
                return;
            }

            if ("ping".equals(type)) return;
            Log.d(TAG, "忽略事件: " + (isEmpty(type) ? brief(data, 120) : type));
        }

        void finish() throws IOException {
            for (Integer key : new ArrayList<Integer>(blocks.keySet())) {
                finishBlock(key.intValue());
            }
            Log.d(TAG, "流结束 stop_reason=" + safe(stopReason)
                    + " textLen=" + text.length() + " toolCalls=" + calls.size());
            publish(text.toString(), reasoning.length() == 0 ? null : reasoning.toString(), calls, cb);
        }

        private Block startBlock(int idx, Map<String, Object> b) {
            Block blk = new Block();
            blk.index = idx;
            blk.type = b == null ? "text" : asStr(b.get("type"));
            if (isEmpty(blk.type)) blk.type = "text";
            if ("tool_use".equals(blk.type)) {
                if (b != null) {
                    String id = asStr(b.get("id"));
                    if (!isEmpty(id)) blk.id = id;
                    String name = asStr(b.get("name"));
                    if (!isEmpty(name)) blk.name = name;
                    Object input = b.get("input");
                    if (input != null) blk.initialInput = Json.write(input);
                }
            } else if ("text".equals(blk.type)) {
                String tx = b == null ? null : asStr(b.get("text"));
                if (tx != null && !tx.isEmpty()) {
                    blk.buf.append(tx);
                    text.append(tx);
                }
            }
            blocks.put(Integer.valueOf(idx), blk);
            return blk;
        }

        private Block block(int idx, String type) {
            Block blk = blocks.get(Integer.valueOf(idx));
            if (blk == null) {
                blk = new Block();
                blk.index = idx;
                blk.type = type;
                blocks.put(Integer.valueOf(idx), blk);
            }
            return blk;
        }

        private void finishBlock(int idx) {
            Block blk = blocks.get(Integer.valueOf(idx));
            if (blk == null || blk.finished) return;
            blk.finished = true;
            if (!"tool_use".equals(blk.type)) return;

            ToolCall tc = new ToolCall();
            tc.id = isEmpty(blk.id) ? ("toolu_" + java.util.UUID.randomUUID().toString()) : blk.id;
            tc.name = blk.name == null ? "" : blk.name;
            String json = blk.buf.length() > 0 ? blk.buf.toString().trim() : null;
            if (isEmpty(json)) json = blk.initialInput;
            if (isEmpty(json)) json = "{}";
            tc.argumentsJson = json;
            calls.add(tc);
            Log.d(TAG, "tool_use 组装完成 name=" + tc.name + " jsonLen=" + json.length());
        }
    }

    private static final class Block {
        int index;
        String type = "text";
        String id;
        String name;
        String initialInput;
        final StringBuilder buf = new StringBuilder();
        boolean finished;
    }

    private void publish(String text, String reasoning, List<ToolCall> calls, ChatClient.StreamCb cb) {
        Message m = new Message();
        m.role = Message.Role.ASSISTANT;
        m.text = text == null ? "" : text;
        if (reasoning != null && !reasoning.isEmpty()) m.reasoning = reasoning;
        if (calls != null && !calls.isEmpty()) m.toolCalls = calls;
        lastAssistantMessage = m;
        busy = false;   // 回调里就能直接发下一个请求
        cb.onDone(m.text);
    }

    // ------------------------------------------------------------ body build

    private String buildBody(List<Message> msgs, List<Tool> tools) {
        Map<String, Object> body = new LinkedHashMap<String, Object>();
        body.put("model", cfg.model == null ? "" : cfg.model);
        body.put("max_tokens", cfg.maxTokens > 0 ? cfg.maxTokens : 1024);
        String system = systemText(msgs);
        if (!system.isEmpty()) body.put("system", system);
        body.put("messages", wireMessages(msgs));
        body.put("temperature", cfg.temperature);
        body.put("stream", Boolean.TRUE);
        if (tools != null && !tools.isEmpty()) {
            List<Object> schemas = toolSchemas(tools);
            if (!schemas.isEmpty()) body.put("tools", schemas);
        }
        if (cfg.extraBody != null) {
            for (Map.Entry<String, String> e : cfg.extraBody.entrySet()) {
                if (e.getKey() == null || e.getKey().trim().isEmpty()) continue;
                body.put(e.getKey().trim(), coerce(e.getValue()));
            }
        }
        return Json.write(body);
    }

    private String systemText(List<Message> msgs) {
        StringBuilder sb = new StringBuilder();
        String pre = cfg.systemPrompt == null ? "" : cfg.systemPrompt.trim();
        if (!pre.isEmpty()) sb.append(pre);
        if (msgs != null) {
            for (Message m : msgs) {
                if (m == null || m.role != Message.Role.SYSTEM) continue;
                String t = m.text == null ? "" : m.text.trim();
                if (t.isEmpty() || t.equals(pre) || sb.indexOf(t) >= 0) continue;
                if (sb.length() > 0) sb.append("\n\n");
                sb.append(t);
            }
        }
        return sb.toString();
    }

    private List<Object> wireMessages(List<Message> msgs) {
        List<Object> out = new ArrayList<Object>();
        if (msgs == null) return out;
        for (Message m : msgs) {
            if (m == null) continue;
            List<Object> blocks = new ArrayList<Object>();
            String role;
            if (m.role == Message.Role.ASSISTANT) {
                role = "assistant";
                if (m.text != null && !m.text.isEmpty()) blocks.add(textBlock(m.text));
                if (m.toolCalls != null) {
                    for (ToolCall tc : m.toolCalls) {
                        if (tc == null) continue;
                        Map<String, Object> b = new LinkedHashMap<String, Object>();
                        b.put("type", "tool_use");
                        b.put("id", isEmpty(tc.id) ? ("toolu_" + java.util.UUID.randomUUID().toString()) : tc.id);
                        b.put("name", tc.name == null ? "" : tc.name);
                        b.put("input", parseObj(tc.argumentsJson));
                        blocks.add(b);
                    }
                }
            } else if (m.role == Message.Role.TOOL) {
                role = "user";
                Map<String, Object> b = new LinkedHashMap<String, Object>();
                b.put("type", "tool_result");
                b.put("tool_use_id", m.toolCallId == null ? "" : m.toolCallId);
                b.put("content", (m.text == null || m.text.isEmpty()) ? "(no output)" : m.text);
                blocks.add(b);
            } else if (m.role == Message.Role.SYSTEM) {
                continue;   // 已并入 system 字段
            } else {
                role = "user";
                String b64 = stripDataUrl(m.imageBase64);
                if (!isEmpty(b64)) {
                    Map<String, Object> src = new LinkedHashMap<String, Object>();
                    src.put("type", "base64");
                    src.put("media_type", sniffMediaType(b64));
                    src.put("data", b64);
                    Map<String, Object> img = new LinkedHashMap<String, Object>();
                    img.put("type", "image");
                    img.put("source", src);
                    blocks.add(img);
                }
                if (m.text != null && !m.text.isEmpty()) blocks.add(textBlock(m.text));
            }
            appendBlocks(out, role, blocks);
        }
        return out;
    }

    /** Anthropic 要求 user/assistant 交替，连续同角色合并成一条。 */
    private static void appendBlocks(List<Object> out, String role, List<Object> blocks) {
        if (blocks.isEmpty()) return;
        if (!out.isEmpty()) {
            Map<String, Object> last = asObj(out.get(out.size() - 1));
            if (last != null && role.equals(asStr(last.get("role")))) {
                List<Object> exist = asList(last.get("content"));
                if (exist != null) {
                    exist.addAll(blocks);
                    return;
                }
            }
        }
        Map<String, Object> msg = new LinkedHashMap<String, Object>();
        msg.put("role", role);
        msg.put("content", blocks);
        out.add(msg);
    }

    private List<Object> toolSchemas(List<Tool> tools) {
        List<Object> out = new ArrayList<Object>();
        for (Tool t : tools) {
            if (t == null || isEmpty(t.name)) continue;
            Map<String, Object> s = new LinkedHashMap<String, Object>();
            s.put("name", t.name);
            s.put("description", t.description == null ? "" : t.description);
            Map<String, Object> params = t.parameters;
            if (params == null || params.isEmpty()) {
                params = new LinkedHashMap<String, Object>();
                params.put("type", "object");
                params.put("properties", new LinkedHashMap<String, Object>());
            }
            s.put("input_schema", params);
            out.add(s);
        }
        return out;
    }

    private static Map<String, Object> textBlock(String text) {
        Map<String, Object> b = new LinkedHashMap<String, Object>();
        b.put("type", "text");
        b.put("text", text);
        return b;
    }

    // ------------------------------------------------------------------ 工具

    private String endpoint() {
        String base = cfg.baseUrl == null ? "" : cfg.baseUrl.trim();
        if (base.isEmpty()) base = DEFAULT_BASE;
        return joinUrl(base, "/v1/messages");
    }

    /** baseUrl + 路径拼接；base 已带 /v1 或完整 /messages 时不重复。 */
    static String joinUrl(String baseIn, String path) {
        String base = baseIn == null ? "" : baseIn.trim();
        while (base.endsWith("/")) base = base.substring(0, base.length() - 1);
        String p = path == null ? "" : path.trim();
        if (p.isEmpty()) return base;
        if (!p.startsWith("/")) p = "/" + p;
        if (base.endsWith("/messages")) return base;
        if (base.endsWith("/v1") && p.startsWith("/v1/")) p = p.substring(3);
        return base + p;
    }

    private static Map<String, Object> parseObj(String json) {
        if (isEmpty(json)) return new LinkedHashMap<String, Object>();
        try {
            Map<String, Object> m = asObj(Json.parse(json.trim()));
            return m == null ? new LinkedHashMap<String, Object>() : m;
        } catch (RuntimeException e) {
            Log.d(TAG, "tool 参数不是 JSON 对象，按空对象发送");
            return new LinkedHashMap<String, Object>();
        }
    }

    private static String inputJson(Object input) {
        if (input == null) return "{}";
        try {
            return Json.write(input);
        } catch (RuntimeException e) {
            return "{}";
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

    private static String asStr(Object o) {
        if (o == null) return null;
        if (o instanceof String) return (String) o;
        if (o instanceof Number || o instanceof Boolean) return String.valueOf(o);
        return null;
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

    private static boolean isEmpty(String s) {
        return s == null || s.trim().isEmpty();
    }

    private static String safe(String s) {
        return s == null ? "" : s;
    }

    /** 日志里遮掉 key（URL 里可能带 key=xxx，或 key 出现在其它位置）。 */
    private String maskKey(String url) {
        String s = url == null ? "" : url;
        int i = s.indexOf("key=");
        if (i >= 0) {
            int end = s.indexOf('&', i);
            s = s.substring(0, i + 4) + "***" + (end >= 0 ? s.substring(end) : "");
        }
        String k = cfg.apiKey;
        if (k != null && k.length() >= 6) s = s.replace(k, "***");
        return s;
    }

    private static String describe(Throwable t) {
        if (t == null) return "unknown";
        String m = t.getMessage();
        return t.getClass().getSimpleName() + (m == null || m.isEmpty() ? "" : (": " + brief(m, 300)));
    }

    private static String brief(String s, int max) {
        if (s == null) return "";
        String t = s.replace('\n', ' ').replace('\r', ' ');
        return t.length() <= max ? t : (t.substring(0, max) + "…");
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

    /**
     * 取消时的断流。故意放到别的线程：部分实现上 close()/disconnect() 会一直等到
     * 挂起的 read 返回，放在调用线程里会把 cancel() 变成阻塞调用（UI 线程会卡住）。
     * 先关流再断连接，两者都要做，任一能生效就能把读线程踢出来。
     */
    private void abortIo() {
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                closeQuietly();
            }
        }, "llm-abort");
        t.setDaemon(true);
        try {
            t.start();
        } catch (Throwable ignored) {
            closeQuietly();
        }
    }

    /**
     * 关流 + 断连接，让阻塞在 readLine 的线程抛异常退出。
     */
    private void closeQuietly() {
        InputStream in = stream;
        stream = null;
        if (in != null) {
            try {
                in.close();
            } catch (Throwable ignored) {}
        }
        HttpURLConnection c = conn;
        conn = null;
        if (c != null) {
            try {
                c.disconnect();
            } catch (Throwable ignored) {}
        }
    }

    /** extraBody 是字符串表，纯数字/布尔/对象尽量还原成 JSON 值。 */
    private static Object coerce(String v) {
        if (v == null) return null;
        String t = v.trim();
        if (t.isEmpty()) return "";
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
